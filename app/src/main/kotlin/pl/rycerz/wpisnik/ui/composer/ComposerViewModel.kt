package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.post.PostFile.Problem
import pl.rycerz.wpisnik.core.post.PostRules
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.outbox.SendOutcome
import java.time.OffsetDateTime

/** The live check runs this long after the last edit and belongs to the revision it checked (Decision 3). */
internal const val CHECK_DELAY_MS = 300L

/** The lowest title limit a folder may store; below it the site's rules cannot make a title (part A). */
private const val MIN_TITLE_LIMIT = 4

enum class ComposerField { Title, Description, Language }

sealed interface FieldError {
    data class TitleTooLong(val limit: Int, val length: Int) : FieldError   // shown with plural composer_title_limit
    data object Required : FieldError                                       // shown with composer_required
}

sealed interface ComposerMessage {
    data object CannotSendHere : ComposerMessage
    data object NoFreeName : ComposerMessage
    data object SendFailed : ComposerMessage
    data object SaveFailed : ComposerMessage   // shown with the action home_retry
}

enum class Busy { Saving, Sending, Closing }

data class AuthorAsk(val editId: Long, val saving: Boolean, val failed: Boolean)

data class ComposerState(
    val loaded: Boolean,
    val folders: List<String>,
    val folder: String,
    val folderKnown: Boolean,            // false: the draft's folder is not in the profile
    val languageShown: Boolean,          // the folder has a language key
    val languages: List<String>,
    val language: String?,
    val visibilityShown: Boolean,
    val draftAllowed: Boolean,
    val draft: Boolean,
    val titleLimit: Int?,
    val hasDescription: Boolean,
    val autoTitle: String,
    val autoDescription: String,
    val fieldsOpen: Boolean,
    val errors: Map<ComposerField, FieldError>,
    val canSend: Boolean,
    val busy: Busy?,
    val suggestions: List<String>,       // filled from Task 10b
    val author: AuthorAsk?,
    val message: ComposerMessage?,
    val closed: Boolean,
)

/**
 * One composer entry (E.2). The editor's fields live here, so a configuration change keeps them and the draft's id.
 * Every outbox write goes through one [DraftSession]; the outbox, the site, the author write and [cure] run on [io],
 * never on the main thread. The state changes only on the main thread.
 */
class ComposerViewModel(
    private val outbox: ComposerOutbox,
    private val site: () -> Site?,
    private val saveAuthor: (Identity) -> Boolean,
    private val cure: () -> Unit,
    private val usedTags: () -> List<String>,   // the cached posts' tags, one entry per use; read on the main thread
    private val defaultLanguage: String?,
    id: String?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    val text = TextFieldState()
    val title = TextFieldState()
    val description = TextFieldState()

    private val _state = MutableStateFlow(
        ComposerState(loaded = false, folders = emptyList(), folder = "", folderKnown = false, languageShown = false,
            languages = emptyList(), language = null, visibilityShown = false, draftAllowed = false, draft = false,
            titleLimit = null, hasDescription = false, autoTitle = "", autoDescription = "", fieldsOpen = false,
            errors = emptyMap(), canSend = false, busy = null, suggestions = emptyList(), author = null, message = null,
            closed = false),
    )
    val state: StateFlow<ComposerState> = _state.asStateFlow()

    private val session = DraftSession(outbox, viewModelScope, io, ::automaticSaveFailed, ::saveRecovered)

    private enum class Failed { Save, Send, Close }

    private data class Fields(val text: String, val title: String, val description: String)

    /** The live check of one revision. */
    private class Check(
        val revision: Long,
        val errors: Map<ComposerField, FieldError>,
        val autoTitle: String,
        val autoDescription: String,
        val bodyBlank: Boolean,
    )

    // Main thread only.
    private var loaded = false
    private var profile: SiteProfile? = null
    private var shown = Fields("", "", "")      // the editor's fields of the session's newest revision
    private var check: Check? = null
    private var checking: Job? = null
    private var fieldsOpen = false
    private var busy: Busy? = null
    private var author: AuthorAsk? = null
    private var message: ComposerMessage? = null
    private var closed = false
    private var failed: Failed? = null          // what retrySave repeats
    private var nextEditId = 0L
    private var suggestions = emptyList<String>()

    init {
        // Loaded once, first in the writer's order (Decision 5: a stored draft is shown as stored).
        session.run {
            val (current, stored) = withContext(io) { site() to id?.let { outbox.draft(it) } }
            open(current, id.takeIf { stored != null }, stored)
        }
        viewModelScope.launch { snapshotFlow { fields() }.collect(::observe) }
        // Suggestions follow every edit of the text and every move of its cursor.
        viewModelScope.launch { snapshotFlow { text.text to text.selection }.collect { suggest() } }
    }

    fun chooseFolder(path: String) {
        if (!editable()) return
        capture()
        val target = folderOf(path) ?: return
        val now = session.snapshot
        if (now.folder == path) return
        val language = now.language?.takeIf { target.languageKey != null && it in target.languages }
            ?: languageFor(target)
        // A folder without a draft rule sets the visibility back to Public (D.14).
        edit(now.copy(folder = path, language = language, draft = now.draft && target.draft != null))
    }

    fun chooseLanguage(code: String) {
        if (!editable()) return
        capture()
        val now = session.snapshot
        if (now.language == code || code !in folderOf(now.folder)?.languages.orEmpty()) return
        edit(now.copy(language = code))
    }

    fun chooseDraft(draft: Boolean) {
        if (!editable()) return
        capture()
        val now = session.snapshot
        if (now.draft == draft || (draft && folderOf(now.folder)?.draft == null)) return
        edit(now.copy(draft = draft))
    }

    /** A marked title or description keeps the blocks open (D.10). */
    fun toggleFields() {
        if (blocksMarked()) return
        fieldsOpen = !fieldsOpen
        publish()
    }

    /** Writes [tag] over the hashtag being typed ([applyTag]): a revision like typing, saved and checked. */
    fun takeSuggestion(tag: String) {
        if (!editable()) return
        val typed = text.selection
        if (!typed.collapsed) return
        val before = text.text.toString()
        if (!endsTypedHashtag(before, typed.end)) return
        if (tag !in suggestTags(before, typed.end, usedTags())) return   // only where it would be offered now
        val (after, cursor) = applyTag(before, typed.end, tag)
        if (after == before) {
            // An exact match before a space completes the token: the cursor moves behind the space, no revision.
            text.edit { selection = TextRange(cursor) }
            suggest()
            return
        }
        val prefix = before.commonPrefixWith(after).length
        val suffix = before.commonSuffixWith(after).length.coerceAtMost(minOf(before.length, after.length) - prefix)
        text.edit {
            replace(prefix, before.length - suffix, after.substring(prefix, after.length - suffix))
            selection = TextRange(cursor)
        }
        capture()
        suggest()
    }

    /** Freezes the editor, saves the newest revision and sends that snapshot (E.2). Does nothing while busy. */
    fun send() {
        capture()
        if (canSend()) beginSend()
    }

    /**
     * Stores the author off the main thread. On success the dialog closes, [cure] runs and the frozen snapshot is sent,
     * but only while the dialog that asked is still shown; after a failure the dialog stays with its values.
     */
    fun saveAuthorAndSend(name: String, email: String) {
        val ask = author ?: return
        val identity = Identity(name.trim(), email.trim())
        if (ask.saving || identity.name.isBlank() || '@' !in identity.email) return
        author = ask.copy(saving = true, failed = false)
        publish()
        session.run {
            val saved = withContext(io) { saveAuthor(identity) }
            val current = author
            when {
                current == null || current.editId != ask.editId -> Unit   // dismissed: stored, nothing sent or retried
                !saved -> author = current.copy(saving = false, failed = true)
                closed || busy != null -> author = null
                else -> {
                    author = null
                    beginSend()                         // queued behind this job, so after the cure
                    withContext(io) { cure() }
                }
            }
            publish()
        }
    }

    fun dismissAuthor() {
        author = null
        publish()
    }

    fun messageShown() {
        message = null
        publish()
    }

    /** Repeats the operation whose save failed, once: an automatic save, Close or Send. */
    fun retrySave() {
        val op = failed ?: return
        if (busy != null || closed) return
        capture()
        failed = null
        if (message == ComposerMessage.SaveFailed) message = null
        when (op) {
            Failed.Close -> close()
            Failed.Send -> if (canSend()) beginSend() else saveAgain()
            Failed.Save -> saveAgain()
        }
    }

    /** Saves the newest revision now; nothing after a failed save until the user retries. */
    fun onBackground() {
        capture()
        if (busy == null && !closed) session.flush()
    }

    /** Keeps the post as Unfinished, or discards it when nothing is authored (Decision 8); closes once that is done. */
    fun close() {
        if (busy != null || closed) return
        capture()
        busy = Busy.Closing
        message = null
        failed = null
        publish()
        session.close { result ->
            when (result) {
                DraftSession.CloseResult.Closed -> closed = true
                DraftSession.CloseResult.NotSaved -> saveFailed(Failed.Close)
            }
            publish()
        }
    }

    private fun open(current: Site?, id: String?, stored: PostDraft?) {
        profile = current?.profile
        val typed = fields()
        if (stored != null) {
            text.setTextAndPlaceCursorAtEnd(stored.text)
            title.setTextAndPlaceCursorAtEnd(stored.title.orEmpty())
            description.setTextAndPlaceCursorAtEnd(stored.description.orEmpty())
            for (field in listOf(text, title, description)) field.undoState.clearHistory()
        }
        val base = stored ?: newDraft()
        session.start(id, base)
        shown = Fields(base.text, base.title.orEmpty(), base.description.orEmpty())
        loaded = true
        if (stored == null) accept(typed)          // a new draft keeps what was typed before it was ready
        scheduleCheck(0)
        publish()
    }

    // Decision 5: the folder's offer decides; a reopened draft is never retargeted.
    private fun newDraft(): PostDraft {
        val folder = profile?.defaultFolder.orEmpty()
        return PostDraft("", folder, language = languageFor(folderOf(folder)))
    }

    private fun languageFor(folder: Folder?): String? {
        if (folder?.languageKey == null) return null
        return defaultLanguage?.takeIf { it in folder.languages } ?: folder.languages.firstOrNull()
    }

    private fun folderOf(path: String): Folder? = profile?.folders?.firstOrNull { it.path == path }

    private fun fields() = Fields(text.text.toString(), title.text.toString(), description.text.toString())

    /** Reads the editor now, also before the snapshot system has told the collector. */
    private fun capture() = observe(fields())

    private fun observe(fields: Fields) {
        if (!loaded || closed || fields == shown) return
        if (busy != null) restore() else accept(fields)
    }

    private fun accept(fields: Fields) {
        if (fields == shown) return
        shown = fields
        edit(session.snapshot.copy(text = fields.text, title = fields.title.ifEmpty { null },
            description = fields.description.ifEmpty { null }))
    }

    /** An edit while busy is refused: the editor shows the frozen snapshot again. */
    private fun restore() {
        if (text.text.toString() != shown.text) text.setTextAndPlaceCursorAtEnd(shown.text)
        if (title.text.toString() != shown.title) title.setTextAndPlaceCursorAtEnd(shown.title)
        if (description.text.toString() != shown.description) description.setTextAndPlaceCursorAtEnd(shown.description)
    }

    private fun edit(draft: PostDraft) {
        session.edit(draft)
        scheduleCheck(CHECK_DELAY_MS)
        publish()
    }

    private fun editable() = loaded && busy == null && !closed

    private fun blocksMarked() = check?.errors.orEmpty().keys.any { it != ComposerField.Language }

    private fun canSend(): Boolean {
        val checked = check ?: return false
        return loaded && !closed && busy == null && checked.revision == session.revision && !checked.bodyBlank &&
            checked.errors.isEmpty()
    }

    private fun beginSend() {
        busy = Busy.Sending
        message = null
        failed = null
        publish()
        session.send { result ->
            when (result) {
                DraftSession.SendResult.NotSaved -> saveFailed(Failed.Send)
                is DraftSession.SendResult.Answered -> answer(result.outcome)
            }
            publish()
        }
    }

    // E.2's table of what Send answers.
    private fun answer(outcome: SendOutcome) {
        when (outcome) {
            is SendOutcome.Queued -> {
                closed = true
                return
            }
            is SendOutcome.Refused -> {
                val marks = fieldErrors(outcome.problems)
                if (marks.isNotEmpty()) mark(marks)
                if (outcome.problems.any { it.waitsForSend() }) message = ComposerMessage.CannotSendHere
            }
            SendOutcome.NoAuthor -> author = AuthorAsk(nextEditId++, saving = false, failed = false)
            SendOutcome.NoFreeName -> message = ComposerMessage.NoFreeName
            SendOutcome.NoSite, SendOutcome.NotADraft, SendOutcome.NotScheduled, SendOutcome.WriteFailed ->
                message = ComposerMessage.SendFailed
        }
        busy = null
    }

    /** Send's refusal marks the fields as the live check does, for the revision it sent. */
    private fun mark(marks: Map<ComposerField, FieldError>) {
        val current = check
        check = Check(session.revision, marks, current?.autoTitle.orEmpty(), current?.autoDescription.orEmpty(),
            bodyBlank = false)
        if (blocksMarked()) fieldsOpen = true
    }

    private fun saveFailed(op: Failed) {
        busy = null
        failed = op
        message = ComposerMessage.SaveFailed
    }

    private fun saveAgain() {
        busy = Busy.Saving
        publish()
        session.retry { saved ->
            busy = null
            if (!saved) {
                failed = Failed.Save
                message = ComposerMessage.SaveFailed
            }
            publish()
        }
    }

    private fun automaticSaveFailed() {
        failed = Failed.Save
        message = ComposerMessage.SaveFailed
        publish()
    }

    private fun saveRecovered() {
        failed = null
        if (message == ComposerMessage.SaveFailed) message = null
        publish()
    }

    private fun scheduleCheck(wait: Long) {
        checking?.cancel()
        val revision = session.revision
        val draft = session.snapshot
        val profile = profile
        checking = viewModelScope.launch {
            delay(wait)
            val result = withContext(io) { checkDraft(profile, draft, revision) }
            if (result.revision != session.revision) return@launch
            check = result
            if (blocksMarked()) fieldsOpen = true
            publish()
        }
    }

    /** The tags used before that fit the hashtag the cursor ends (Decision 4). */
    private fun suggest() {
        val typed = text.selection
        val now = text.text.toString()
        val found = if (!editable() || !typed.collapsed || !endsTypedHashtag(now, typed.end)) emptyList() else
            suggestTags(now, typed.end, usedTags())
        if (found == suggestions) return
        suggestions = found
        publish()
    }

    private fun publish() {
        val draft = session.snapshot
        val folder = folderOf(draft.folder)
        val listed = profile?.folders.orEmpty().filter { it.listed }
        val checked = check
        _state.value = ComposerState(
            loaded = loaded,
            folders = listed.map { it.path },
            folder = draft.folder,
            folderKnown = folder != null,
            languageShown = folder?.languageKey != null,
            languages = folder?.languages.orEmpty(),
            language = draft.language,
            visibilityShown = draft.draft || folder?.draft != null || listed.any { it.draft != null },
            draftAllowed = folder?.draft != null,
            draft = draft.draft,
            titleLimit = folder?.titleLimit?.takeIf { it >= MIN_TITLE_LIMIT },
            hasDescription = folder?.template?.any { it.kind == "description" } ?: !draft.description.isNullOrBlank(),
            autoTitle = checked?.autoTitle.orEmpty(),
            autoDescription = checked?.autoDescription.orEmpty(),
            fieldsOpen = fieldsOpen,
            errors = checked?.errors.orEmpty(),
            canSend = canSend(),
            busy = busy,
            suggestions = if (editable()) suggestions else emptyList(),
            author = author,
            message = message,
            closed = closed,
        )
    }

    /**
     * Off the main thread. Marks fields only when the body is not blank; a missing folder, or one whose title limit is
     * below 4, gives empty automatic values instead of an exception.
     */
    private fun checkDraft(profile: SiteProfile?, draft: PostDraft, revision: Long): Check {
        val bodyBlank = PostRules.splitHashtags(draft.text).body.isBlank()
        val time = OffsetDateTime.now()
        val problems = profile?.let { PostFile.validate(it, draft, time) }.orEmpty()
        val auto = profile?.folders?.firstOrNull { it.path == draft.folder }
            ?.takeIf { folder -> folder.titleLimit.let { it == null || it >= MIN_TITLE_LIMIT } }
            ?.let { PostFile.newPost(it, draft.copy(title = null, description = null), time) }
        return Check(revision, if (bodyBlank) emptyMap() else fieldErrors(problems), auto?.title.orEmpty(),
            auto?.description.orEmpty(), bodyBlank)
    }
}

/** The problems a field can show (E.2); the others wait for Send. */
private fun fieldErrors(problems: List<Problem>): Map<ComposerField, FieldError> = buildMap {
    for (problem in problems) when (problem) {
        is Problem.TitleTooLong -> put(ComposerField.Title, FieldError.TitleTooLong(problem.limit, problem.length))
        is Problem.Missing -> when (problem.kind) {
            "title" -> put(ComposerField.Title, FieldError.Required)
            "description" -> put(ComposerField.Description, FieldError.Required)
            "language" -> put(ComposerField.Language, FieldError.Required)
        }
        Problem.Empty, Problem.BadTitleLimit, Problem.DraftNotOffered, Problem.UnknownFolder,
        Problem.Unrenderable -> Unit
    }
}

/** A refusal Send answers with "cannot be sent to this folder". */
private fun Problem.waitsForSend(): Boolean = when (this) {
    Problem.BadTitleLimit, Problem.DraftNotOffered, Problem.UnknownFolder, Problem.Unrenderable -> true
    Problem.Empty, is Problem.Missing, is Problem.TitleTooLong -> false
}
