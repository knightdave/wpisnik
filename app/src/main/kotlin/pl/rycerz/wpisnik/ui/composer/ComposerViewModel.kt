package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.input.then
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.post.AmbiguousEditTags
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PictureLine
import pl.rycerz.wpisnik.core.post.PictureSpot
import pl.rycerz.wpisnik.core.post.PostEdit
import pl.rycerz.wpisnik.core.post.StripPhoto
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.post.PostFile.Problem
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.core.post.PostPictures
import pl.rycerz.wpisnik.core.post.PostRules
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.PostFiles
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.data.DEFAULT_PHOTO_COUNT
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.outbox.SendOutcome
import pl.rycerz.wpisnik.photos.PhotoBatch
import pl.rycerz.wpisnik.photos.PhotoFailure
import pl.rycerz.wpisnik.ui.enoughTimeFrom
import java.time.Instant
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
    data object InvalidTime : ComposerMessage
    data object CannotFormat : ComposerMessage
    data object DraftTimeRemoved : ComposerMessage
    data object ChooseTimeAgain : ComposerMessage
    data object NoFreeName : ComposerMessage
    data object SendFailed : ComposerMessage
    data object SaveFailed : ComposerMessage   // shown with the action home_retry
}

enum class Busy { Saving, Sending, Closing }

data class AuthorAsk(val editId: Long, val saving: Boolean, val failed: Boolean)

sealed interface PhotoIssue {
    data object Read : PhotoIssue
    data object Limit : PhotoIssue
    data object Folder : PhotoIssue
    data object Placement : PhotoIssue
    data class Skipped(val reasons: Map<Int, PhotoFailure>, val selected: Int) : PhotoIssue
}

data class PickerRequest(
    val draftId: String?, val camera: Boolean, val room: Int, val chosenTime: OffsetDateTime? = null,
    val cursor: Int? = null,             // where the photos go in the text, else to the end of the post
)

enum class UpdateIssue { AmbiguousTags, Unsupported }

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
    val messageId: Long = 0L,            // names the message's presentation; changes when another message, or one in an empty slot, comes
    val photos: List<DraftPhoto> = emptyList(),
    val missingPhoto: Int? = null,
    val takenPhoto: String? = null,
    val missingInText: Boolean = false,
    val unusedPhotos: Set<Int> = emptySet(),
    val importing: Boolean = false,
    val photoIssue: PhotoIssue? = null,
    val picker: PickerRequest? = null,
    val removalId: Long? = null,
    val updating: Boolean = false,
    val updateIssue: UpdateIssue? = null,
    val hasTitle: Boolean = true,
    val literalTags: Boolean = false,
    val originals: List<StripPhoto> = emptyList(),
    val originalCount: Int = 0,
    val dueAt: OffsetDateTime? = null,
    val formatted: Boolean = false,
    val formattingAvailable: Boolean = true,
    val photoLimit: Int = DEFAULT_PHOTO_COUNT,
    /** What the text can show by its address. Only these image lines are drawn as pictures. */
    val pictures: Map<String, TextPicture> = emptyMap(),
    val folderWarning: List<String> = emptyList(),
)

/**
 * One composer entry (E.2). The editor's fields live here, so a configuration change keeps them and the draft's id.
 * The fields are the truth: every outbox write goes through one [DraftSession], which looks at them itself whenever it
 * decides or writes. The outbox calls, the site and [cure] run on [io] (by default the process's one draft lane); the
 * live check runs off the main thread outside it, and the author is handed to [saveAuthor], whose write runs elsewhere.
 * The state changes only on the main thread.
 */
class ComposerViewModel(
    private val outbox: ComposerOutbox,
    private val site: () -> Site?,
    // Hands the author to the application's settings queue and returns its answer to wait for. Called on the main
    // thread, in the Save handler, so the write takes its place in the queue at the tap.
    private val saveAuthor: (Identity) -> Deferred<Boolean>,
    private val cure: () -> Unit,
    private val usedTags: () -> List<String>,   // the cached posts' tags, one entry per use; read on the main thread
    private val defaultLanguage: String?,
    private val id: String?,
    private val io: CoroutineDispatcher = draftLane,
    private val photoConflict: String? = null,
    private val clock: () -> Instant = Instant::now,
    timeRemoved: Boolean = false,
    restoredTime: OffsetDateTime? = null,
    startFormatted: Boolean = false,
    private val photoLimit: Int = DEFAULT_PHOTO_COUNT,  // limits what is added, never what a post already has
) : ViewModel() {
    val text = TextFieldState()
    val title = TextFieldState()
    val description = TextFieldState()

    /**
     * The input transformation of all three fields (Task 10c). It refuses every edit while the editor is frozen: until
     * the session is loaded (a new draft too), while busy, while the author dialog is shown and once closed. Nothing is
     * rolled back later; an edit either gets through here or never happens. The keyboard's Undo and Redo change a field
     * without passing an input transformation, so the screen also makes the three fields read-only while frozen.
     */
    val gate: InputTransformation = object : InputTransformation {
        override fun TextFieldBuffer.transformInput() {
            if (frozen()) revertAllChanges()
        }
    }

    private val pictureGuard = PictureGuard({ pictures().keys }) { line ->
        // The field is still in the middle of its edit.
        viewModelScope.launch {
            yield()
            removeInText(line)
        }
    }

    /** The text's own filter: the [gate], then the rules around drawn pictures. */
    val bodyGate: InputTransformation = gate.then(pictureGuard)

    /**
     * Whether the editor is frozen at this moment: the test [gate] uses. The screen asks it when a hardware Undo or Redo
     * arrives, which does not pass the gate and can come before the fields are read-only.
     */
    fun frozenNow(): Boolean = frozen()

    private val _state = MutableStateFlow(
        ComposerState(loaded = false, folders = emptyList(), folder = "", folderKnown = false, languageShown = false,
            languages = emptyList(), language = null, visibilityShown = false, draftAllowed = false, draft = false,
            titleLimit = null, hasDescription = false, autoTitle = "", autoDescription = "", fieldsOpen = false,
            errors = emptyMap(), canSend = false, busy = null, suggestions = emptyList(), author = null, message = null,
            closed = false),
    )
    val state: StateFlow<ComposerState> = _state.asStateFlow()

    // Not the view model's scope: what the session accepted is written also after onCleared, then the writer stops.
    private val writer = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    // Blocking work that is not a draft write: the live check. The author write goes through the settings queue.
    private val plain = (io as? DraftLane)?.plain ?: io
    private val opened = outbox.opened
    private val formattingAvailable = opened?.entry?.path?.endsWith(".mdx", ignoreCase = true) != true
    private var formatted = startFormatted && formattingAvailable
    private var originals = emptyList<StripPhoto>()
    private val session = DraftSession(outbox, writer, io, ::read, ::revised, ::automaticSaveFailed, ::saveRecovered) { originals }

    private enum class Failed { Save, Send, Close }
    private enum class Blocked { Post, Photos }

    /** What the user chose, or the stored draft holds; with the three fields it makes the editor's draft. */
    private data class Choice(val folder: String, val language: String?, val draft: Boolean)

    /** The live check of one revision. */
    private class Check(
        val revision: Long,
        val errors: Map<ComposerField, FieldError>,
        val autoTitle: String,
        val autoDescription: String,
        val bodyBlank: Boolean,
        val languageGone: Boolean,          // the folder shows a language and no longer offers the stored one
        val missingInText: Boolean,
        val unusedPhotos: Set<Int> = emptySet(),
        val photos: List<DraftPhoto> = emptyList(),
        val issue: UpdateIssue? = null,
        val originalCount: Int = 0,
    )

    // Main thread only.
    private var loaded = false
    private var folderSite: Site? = null
    private val profile get() = folderSite?.profile
    private var pendingFolder: String? = null
    private var choice = Choice("", null, false)
    private var check: Check? = null
    private var checking: Job? = null
    private var fieldsOpen = false
    private var busy: Busy? = null
    private var author: AuthorAsk? = null
    private var authorWriting = false
    private var message: ComposerMessage? = ComposerMessage.ChooseTimeAgain.takeIf { timeRemoved }
    private var dueAt: OffsetDateTime? = restoredTime
    private var sendTime: OffsetDateTime? = null
    private var closed = false
    private var failed: Failed? = null          // what retrySave repeats; SaveFailed stays while it is set
    private var sendStrip = emptyList<StripPhoto>()
    private var sendFor: PostDraft? = null      // the snapshot the last Send was for: its author dialog and its retry
    private var nextEditId = 0L
    private var shownMessage: ComposerMessage? = null   // the message last published
    private var messageId = 0L                          // its presentation; see ComposerState.messageId
    private var suggestions = emptyList<String>()
    private var suggestedEditable = false       // the editable state the suggestions were last computed for
    private var photos = emptyList<DraftPhoto>()
    private var missing = emptySet<String>()
    private val missingPhoto get() = photos.indexOfFirst { it.sha256 in missing }.takeIf { it >= 0 }
    private var importing = false
    private var photoIssue: PhotoIssue? = null
    private var picker: PickerRequest? = null
    /** What Undo can still bring back. */
    private sealed interface Removed {
        class New(val index: Int, val photo: DraftPhoto) : Removed
        class Original(val photo: StripPhoto) : Removed
        /** One after another from the text, which is [after] now. They go to the strip if it has moved on since. */
        class Lines(val before: String, val after: String, val pictures: List<Taken>) : Removed
    }
    private class Taken(val photo: IndexedValue<DraftPhoto>?, val original: StripPhoto?)
    private var removed: Removed? = null
    private var removalId = 0L

    init {
        // Loaded once, first in the writer's order (Decision 5: a stored draft is shown as stored).
        // After the accepted writes of every cleared session that drains now, so this one loads what they wrote.
        session.load {
            val edit = if (opened == null) null else if (id == null) opened.initial else withContext(io) { outbox.savedEdit(id) }
            originals = edit?.strip.orEmpty()
            val (current, stored) = withContext(io) {
                site() to if (opened == null) id?.let { outbox.draft(it) } else edit?.draft
            }
            if (stored != null && stored.photos.isNotEmpty()) missing = withContext(io) { outbox.missing(stored.photos) }
            open(current, stored)
        }
        // Only a wake-up: the session reads the fields itself.
        viewModelScope.launch {
            snapshotFlow { listOf(text.text.toString(), title.text.toString(), description.text.toString()) }
                .collect { if (loaded) session.wake() }
        }
        // Suggestions follow every edit of the text and every move of its cursor.
        viewModelScope.launch { snapshotFlow { text.text to text.selection }.collect { suggest() } }
    }

    private fun canChangePhotos() = editable() && !importing && picker == null

    private fun room(): Int {
        if (opened == null) return (photoLimit - photos.size).coerceAtLeast(0)
        session.take()
        val checked = check?.takeIf { it.revision == session.revision }
        // While a new check is pending, count every original as still in use.
        return (photoLimit - photos.size - (checked?.originalCount ?: opened.photos.size)).coerceAtLeast(0)
    }

    private suspend fun photoSite(): Site? {
        val folder = choice.folder
        return withContext(plain) {
            site()?.takeIf { PostPhotos.usable(it.profile.media) && outbox.canDraftIn(it, folder, withPhotos = true) }
        }
    }

    fun preparePicker(camera: Boolean = false, atCursor: Boolean = false) {
        if (!canChangePhotos() || missingPhoto != null) return
        val cursor = if (atCursor) text.selection.end else null
        when {
            room() == 0 -> photoIssue = PhotoIssue.Limit
            profile?.media?.let(PostPhotos::usable) != true -> photoIssue = PhotoIssue.Folder
            else -> {
                photoIssue = null
                busy = Busy.Saving
                viewModelScope.launch {
                    if (photoSite() == null) {
                        busy = null
                        photoIssue = PhotoIssue.Folder
                        publish()
                    } else session.beforePicker { saved ->
                        busy = null
                        if (saved) picker = PickerRequest(session.id, camera, room(), dueAt, cursor) else saveFailed(Failed.Save)
                        publish()
                    }
                }
            }
        }
        publish()
    }

    fun pickerLaunched() {
        picker = null
        publish()
    }

    internal fun ownsPicker(draftId: String?) = session.id == draftId && canChangePhotos()

    /** One batch is installed together. While copying, only the text and posting choices can change. */
    internal fun importPhotos(selected: Int = 0, cursor: Int? = null, read: suspend (List<DraftPhoto>) -> PhotoBatch?) {
        if (!canChangePhotos() || missingPhoto != null) return
        if (selected > room()) {
            photoIssue = PhotoIssue.Limit
            publish()
            return
        }
        importing = true
        photoIssue = null
        removed = null
        val body = text.text.toString()
        publish()
        viewModelScope.launch {
            val added = read(photos)
            // A refresh or process restart can change the destination while the camera is open.
            val blocked = !added?.photos.isNullOrEmpty() && photoSite() == null
            importing = false
            if (closed || busy == Busy.Closing) return@launch
            when {
                added == null || (selected <= 1 && added.skipped[1] == PhotoFailure.Read) -> photoIssue = PhotoIssue.Read
                added.photos.size > room() -> photoIssue = PhotoIssue.Limit
                blocked -> photoIssue = PhotoIssue.Folder
                else -> {
                    val first = photos.size
                    if (added.photos.isNotEmpty()) updatePhotos(photos + added.photos)
                    if (added.skipped.isNotEmpty()) photoIssue = PhotoIssue.Skipped(added.skipped, selected)
                    if (cursor != null && added.photos.isNotEmpty()) {
                        // The writer may have typed while the photos were copied. Follow the cursor then.
                        val at = if (text.text.contentEquals(body)) cursor.coerceAtMost(body.length) else text.selection.end
                        placeNew((first until photos.size).toList(), PictureSpot.Cursor(at), photoIssue)
                    }
                }
            }
            publish()
        }
    }

    fun dismissPhotoIssue() {
        photoIssue = null
        publish()
    }

    fun reloadFolders() {
        if (!loaded || closed) return
        viewModelScope.launch {
            val current = withContext(plain) { site() } ?: return@launch
            folderSite = current
            pendingFolder = null
            if (PostPhotos.usable(current.profile.media)) photoIssue = null
            check = null
            scheduleCheck(0)
            publish()
        }
    }

    fun describePhoto(index: Int, description: String) {
        if (!canEditPhoto(index)) return
        updatePhotos(photos.toMutableList().apply { set(index, get(index).copy(description = description)) })
    }

    /** Clear only an unused assignment. A newly restored image line still owns its name. */
    fun returnPhoto(index: Int) {
        if (!canChangePhotos() || missingPhoto != null || index !in photos.indices) return
        session.take()
        if (index !in unusedPhotos()) return
        updatePhotos(photos.toMutableList().apply { set(index, get(index).copy(placement = null)) })
    }

    fun removePhoto(index: Int) {
        if (canChangePhotos() && index == missingPhoto) {
            if (photos[index].placement != null) {
                session.take()
                if (check?.revision != session.revision || check?.missingInText != false) return
            }
            // Undo cannot restore a file that has already disappeared.
            removed = null
            updatePhotos(photos.toMutableList().apply { removeAt(index) })
            missing = missing.intersect(photos.map { it.sha256 }.toSet())
            return
        }
        if (!canEditPhoto(index)) {
            if (!canChangePhotos() || index !in photos.indices || photos[index].sha256 in missing) return
            // The image line might have been restored since the user saw the Remove button.
            session.take()
            if (index !in unusedPhotos()) return
        }
        removed = Removed.New(index, photos[index])
        removalId++
        updatePhotos(photos.toMutableList().apply { removeAt(index) })
    }

    private fun updateOriginals(strip: List<StripPhoto>) {
        originals = strip
        photoIssue = null
        session.wake()
        session.flush()
        publish()
    }

    fun describeOriginal(index: Int, description: String) {
        if (!canChangePhotos() || index !in originals.indices) return
        updateOriginals(originals.mapIndexed { i, photo -> if (index == i) photo.copy(description = description) else photo })
    }

    fun removeOriginal(index: Int) {
        if (!canChangePhotos() || index !in originals.indices) return
        removed = Removed.Original(originals[index])
        removalId++
        updateOriginals(originals.filterIndexed { i, _ -> i != index })
    }

    fun placeOriginal(index: Int, description: String) {
        describeOriginal(index, description)
        placeOriginal(index, PictureSpot.Cursor(text.selection.end))
    }

    private fun placeOriginal(index: Int, spot: PictureSpot) {
        val post = opened ?: return
        if (!canChangePhotos() || index !in originals.indices) return
        val edit = PostEdit(read(), originals)
        busy = Busy.Saving
        publish()
        session.run {
            val placed = try {
                withContext(plain) { post.place(edit, index, spot) }
            } catch (_: IllegalArgumentException) {
                photoIssue = PhotoIssue.Placement
                null
            }
            busy = null
            if (placed != null && edit == PostEdit(read(), originals)) {
                rewrite(placed.edit.draft.text, placed.cursor)
                text.undoState.clearHistory()   // the keyboard's Undo would leave the picture in neither place
                updateOriginals(placed.edit.strip)
            } else publish()
        }
    }

    fun undoRemoval() {
        val last = removed ?: return
        if (!canChangePhotos()) return
        val (index, photo) = when (last) {
            is Removed.New -> last.index to last.photo
            is Removed.Original -> {
                removed = null
                // Another picture may have moved into the prose since removal.
                updateOriginals((originals + last.photo).sortedBy { it.original })
                return
            }
            is Removed.Lines -> {
                removed = null
                val intact = text.text.contentEquals(last.after)
                photos = photos.toMutableList().apply {
                    for ((index, photo) in last.pictures.mapNotNull { it.photo }.asReversed()) {
                        add(index.coerceAtMost(size), if (intact) photo else photo.copy(placement = null))
                    }
                }
                if (intact) {
                    rewrite(last.before)
                    text.undoState.clearHistory()
                } else for (photo in last.pictures.mapNotNull { it.original }) {
                    if (originals.none { it.original == photo.original }) originals += photo
                }
                updatePhotos(photos)
                return
            }
        }
        // Only the first photo in a new post introduces a destination at draft save.
        // Restoring an attachment does not require a usable public URL until Send.
        val checkFolder = opened == null && photos.isEmpty()
        val folder = choice.folder
        busy = Busy.Saving
        publish()
        viewModelScope.launch {
            val blocked = checkFolder && withContext(plain) {
                val current = site()
                current != null && !outbox.canDraftIn(current, folder, withPhotos = true)
            }
            busy = null
            if (blocked) {
                photoIssue = PhotoIssue.Folder
                publish()
            } else {
                removed = null
                updatePhotos(photos.toMutableList().apply { add(index, photo) })
            }
        }
    }

    fun forgetRemoval(id: Long) {
        if (id != removalId) return
        removed = null
        publish()
    }

    fun placePhoto(index: Int, description: String) {
        describePhoto(index, description)
        placeNew(listOf(index), PictureSpot.Cursor(text.selection.end))
    }

    private fun placeNew(indices: List<Int>, spot: PictureSpot, notice: PhotoIssue? = null) {
        if (!indices.all(::canEditPhoto)) return
        val draft = read()
        busy = Busy.Saving
        publish()
        session.run {
            val target = session.id
            val current = photoSite()
            val placed = if (current == null) {
                photoIssue = PhotoIssue.Folder
                null
            } else try {
                withContext(plain) { outbox.place(current, target, draft, indices, spot) }
            } catch (_: IllegalArgumentException) {
                photoIssue = notice ?: PhotoIssue.Placement
                null
            }
            busy = null
            if (placed != null && read() == draft) {
                rewrite(placed.draft.text, placed.cursor)
                updatePhotos(placed.draft.photos)
                photoIssue = notice
            }
            publish()
        }
    }

    /** Where the writer let go of a picture. Null is the strip at the end. */
    fun dropPicture(source: PictureSource, spot: PictureSpot?) {
        when (source) {
            is PictureSource.InText -> if (spot == null) toEnd(source.line) else move(source.line, spot)
            is PictureSource.New -> if (spot != null) placeNew(listOf(source.index), spot)
            is PictureSource.Original -> if (spot != null) placeOriginal(source.index, spot)
        }
    }

    fun describeInText(line: PictureLine, description: String) {
        val own = current(line) ?: return
        val next = try {
            PostPictures.describe(text.text.toString(), own, description)
        } catch (_: IllegalArgumentException) {
            return   // half of an emoji cannot be saved
        }
        rewrite(next.text)
        session.wake()
    }

    /** One place up or down. Below the last place in the text is the strip. */
    fun stepPicture(line: PictureLine, description: String?, down: Boolean): Int? {
        val own = described(line, description) ?: return null
        val spot = PostPictures.step(text.text.toString(), own, down, pictures().keys::contains)
        if (spot != null) return move(own, spot)
        if (down) toEnd(own)
        return null
    }

    fun toEnd(line: PictureLine, description: String? = null) {
        val own = described(line, description) ?: return
        val edit = PostEdit(read(), originals)
        val back = if (opened == null) PostPhotos.takeBack(edit.draft, own)?.let { edit.copy(draft = it) }
            else opened.takeBack(edit, own)
        if (back == null) {
            // The strip can hold a picture once. A second copy goes below the last paragraph.
            move(own, PictureSpot.Gap(analysis(text.text.toString()).gaps.last()))
            return
        }
        removed = null
        rewrite(back.draft.text)
        text.undoState.clearHistory()
        originals = back.strip
        updatePhotos(back.draft.photos)
    }

    fun removeInText(line: PictureLine) {
        val own = current(line) ?: return
        val before = text.text.toString()
        val after = PostPictures.remove(before, own).text
        val picture = pictures()[own.url]
        // Another line can still show the same photo, unless it was added twice.
        val index = (picture as? TextPicture.New)?.index?.takeIf {
            own.url !in PostPhotos.images(after) || photos.count { it.placement?.address == own.url } > 1
        }
        // Backspace held down takes several. Undo brings back all of them.
        val earlier = (removed as? Removed.Lines)?.takeIf { it.after == before }
        removed = Removed.Lines(earlier?.before ?: before, after, earlier?.pictures.orEmpty() + Taken(
            index?.let { IndexedValue(it, photos[it].copy(description = own.description)) },
            (picture as? TextPicture.Original)?.let { StripPhoto(it.id, own.description) }))
        removalId++
        rewrite(after)
        text.undoState.clearHistory()
        updatePhotos(photos.filterIndexed { i, _ -> i != index })
    }

    /** The picture's line in the text as it is now. Null when it is gone. */
    private fun current(line: PictureLine): PictureLine? = if (!canChangePhotos()) null else
        PostPictures.groups(text.text.toString()).flatMap { it.lines }.firstOrNull { it.start == line.start && it.url == line.url }

    /** The same with the text of its open sheet. */
    private fun described(line: PictureLine, description: String?): PictureLine? {
        if (description != null) describeInText(line, description)
        return current(line)
    }

    /** Where the line starts afterwards. Null when it cannot stand there. */
    private fun move(line: PictureLine, spot: PictureSpot): Int? {
        val own = current(line) ?: return null
        val next = PostPictures.move(text.text.toString(), own, spot)
        photoIssue = if (next == null) PhotoIssue.Placement else null
        if (next != null) {
            rewrite(next.text, next.cursor)
            session.wake()
        }
        publish()
        return next?.line
    }

    /** Only the part that differs, so the keyboard's Undo and the scroll position see a small edit. */
    private fun rewrite(after: String, cursor: Int? = null) {
        val before = text.text.toString()
        val prefix = before.commonPrefixWith(after).length
        val suffix = before.commonSuffixWith(after).length.coerceAtMost(minOf(before.length, after.length) - prefix)
        text.edit {
            if (before != after) replace(prefix, before.length - suffix, after.substring(prefix, after.length - suffix))
            val next = if (cursor == null) selection else TextRange(cursor)
            selection = next.outside(analysis(after).drawn(pictures().keys), after, selection)
        }
    }

    /** A missing or refused photo keeps its line visible, because the writer is asked to delete it. */
    private fun pictures(): Map<String, TextPicture> {
        if (!formattingAvailable) return emptyMap()
        val refused = takenPhoto()
        return buildMap {
            opened?.photos?.forEachIndexed { i, photo -> put(photo.url, TextPicture.Original(i)) }
            photos.forEachIndexed { i, photo ->
                val target = photo.placement
                if (target != null && photo.sha256 !in missing && target.name != refused) put(target.address, TextPicture.New(i))
            }
        }
    }

    private fun canEditPhoto(index: Int) =
        canChangePhotos() && index in photos.indices && photos[index].placement == null && photos[index].sha256 !in missing

    private fun unusedPhotos() = check?.takeIf { it.revision == session.revision }?.unusedPhotos.orEmpty()

    private fun updatePhotos(next: List<DraftPhoto>) {
        // The keyboard's Undo must not bring back a line whose photo has left the text.
        if ((photos - next.toSet()).any { it.placement != null }) text.undoState.clearHistory()
        photos = next
        photoIssue = null
        session.wake()
        session.flush()
        publish()
    }

    fun chooseFolder(path: String) {
        if (!editable() || opened != null || choice.folder == path || folderOf(path) == null) return
        val current = folderSite ?: return
        val known = current.aheadFolders(choice.folder)
        if (current.aheadFolders(path).any { it !in known }) {
            pendingFolder = path
            publish()
        } else changeFolder(path)
    }

    fun answerFolderWarning(use: Boolean) {
        val path = pendingFolder ?: return
        pendingFolder = null
        if (use && editable() && opened == null) changeFolder(path) else publish()
    }

    private fun changeFolder(path: String) {
        val target = folderOf(path) ?: return
        val withPhotos = photos.isNotEmpty()
        busy = Busy.Saving
        publish()
        viewModelScope.launch {
            val refusal = withContext(plain) {
                val current = site()
                when {
                    current == null -> Blocked.Post
                    outbox.canDraftIn(current, path, withPhotos) -> null
                    withPhotos && outbox.canDraftIn(current, path, withPhotos = false) -> Blocked.Photos
                    else -> Blocked.Post
                }
            }
            busy = null
            if (refusal != null) {
                if (refusal == Blocked.Photos) photoIssue = PhotoIssue.Folder
                else message = ComposerMessage.CannotSendHere
                publish()
                return@launch
            }
            val language = choice.language?.takeIf { target.languageKey != null && it in target.languages }
                ?: languageFor(target)
            // A folder without a draft rule sets the visibility back to Public (D.14).
            choose(Choice(path, language, choice.draft && target.draft != null))
        }
    }

    fun chooseLanguage(code: String) {
        if (opened != null && opened.initial.draft.language == null) return
        if (!editable() || choice.language == code || code !in folderOf(choice.folder)?.languages.orEmpty()) return
        choose(choice.copy(language = code))
    }

    fun chooseDraft(draft: Boolean) {
        if (opened != null && !opened.hasHeader) return
        if (!editable() || choice.draft == draft || (draft && folderOf(choice.folder)?.draft == null)) return
        if (draft && dueAt != null) {
            dueAt = null
            message = ComposerMessage.DraftTimeRemoved
        }
        choose(choice.copy(draft = draft))
    }

    // A field losing focus during rotation collapses the selected word to its end. Only a
    // retained editor with the exact same source may restore it. Never replay a text edit.
    private var pausedSelection: Pair<CharSequence, TextRange>? = null

    internal fun rememberSelection() {
        pausedSelection = if (text.selection.collapsed || text.composition != null) null else text.text to text.selection
    }

    internal fun restoreSelection() {
        val (body, range) = pausedSelection ?: return
        pausedSelection = null
        if (editable() && text.composition == null && text.selection == TextRange(range.max) &&
            text.text.contentEquals(body)) {
            text.edit { selection = range }
        }
    }

    fun toggleFormatting() {
        if (!editable() || !formattingAvailable) return
        formatted = !formatted
        publish()
    }

    /** Programmatic edits bypass the typing filter. Check the live gate and the exact field before writing. */
    internal fun format(kind: Format, target: FormatTarget) {
        if (!formatted || !editable() || !target.current(text)) return
        val command = target.parsed.format(kind, target.selection)
        if (command == null || !text.applyFormatting(command, pictureGuard)) {
            message = ComposerMessage.CannotFormat
            publish()
        }
    }

    /** A choice is local to this editor until the writer confirms Send later. */
    fun chooseTime(at: OffsetDateTime?) {
        if (!editable() || opened != null || choice.draft || importing || authorWriting) return
        dueAt = at
        message = if (at != null && !at.enoughTimeFrom(clock())) ComposerMessage.InvalidTime else null
        publish()
    }

    /** A marked title or description keeps the blocks open (D.10). */
    fun toggleFields() {
        if (blocksMarked()) return
        fieldsOpen = !fieldsOpen
        publish()
    }

    /**
     * Writes [tag] over the hashtag being typed ([applyTag]), only while the editor is editable and only where the tag
     * would be offered now. The edit is a revision like typing: the session takes it and its ticker saves it. An exact
     * match before a space only moves the cursor behind the space: no revision.
     */
    fun takeSuggestion(tag: String) {
        if (!editable()) return
        val typed = text.selection
        if (!typed.collapsed) return
        val before = text.text.toString()
        if (!endsTypedHashtag(before, typed.end)) return
        if (tag !in suggestTags(before, typed.end, usedTags())) return
        val (after, cursor) = applyTag(before, typed.end, tag)
        rewrite(after, cursor)
        if (after != before) session.wake()
        suggest()
    }

    /**
     * Sends the editor's draft as it is now (E.2): only when the live check of exactly this revision passed, and never
     * while the editor is frozen or an author write runs. A language the folder no longer offers answers
     * CannotSendHere without asking the outbox.
     */
    fun send() {
        if (!loaded || frozen() || authorWriting || importing || picker != null) return
        session.take()
        val checked = check?.takeIf { it.revision == session.revision }
        if (checked != null && checked.languageGone && !checked.bodyBlank) {
            message = ComposerMessage.CannotSendHere
            publish()
            return
        }
        if (canSend()) beginSend(session.snapshot)
    }

    /**
     * Hands the author to [saveAuthor] at once, in this handler: the write takes its place in the application's
     * settings queue at the tap, outside the draft lane and the draft writer (L3), and lands in the order the user made
     * it, also when the dialog is dismissed or the composer closes before it ran. The model then waits for the answer.
     * On success, while the dialog that asked is still shown and the editor still holds the snapshot its Send was for,
     * the dialog closes, [cure] runs and that snapshot is sent; with other fields the dialog closes and nothing is
     * sent. A failure keeps the dialog and its values.
     */
    fun saveAuthorAndSend(name: String, email: String) {
        val ask = author ?: return
        val snapshot = sendFor ?: return
        val identity = Identity(name.trim(), email.trim())
        if (ask.saving || identity.name.isBlank() || '@' !in identity.email) return
        author = ask.copy(saving = true, failed = false)
        authorWriting = true
        publish()
        val written = saveAuthor(identity)
        viewModelScope.launch {
            val saved = written.await()
            authorWriting = false
            val current = author
            when {
                current == null || current.editId != ask.editId -> Unit   // dismissed: stored, nothing sent or retried
                !saved -> author = current.copy(saving = false, failed = true)
                else -> {
                    author = null
                    session.take()
                    if (busy == null && !closed && session.snapshot == snapshot && session.stripSnapshot == sendStrip) {
                        busy = Busy.Sending             // frozen until the answer
                        session.run { withContext(io) { cure() } }
                        beginSend(snapshot)             // queued behind the cure
                    }
                }
            }
            publish()
        }
    }

    fun dismissAuthor() {
        author = null
        publish()
    }

    /**
     * The message presented as [id] has been on screen for its time: it goes, but only while [id] is still the current
     * presentation, so an acknowledgement meant for a message that was replaced, or that left and came back, clears
     * nothing. SaveFailed stays while saving is stopped; it goes when a write succeeds.
     */
    fun messageShown(id: Long) {
        if (id != messageId) return
        message = null
        publish()
    }

    /**
     * One job: saves the newest fields; after a failed Close it then closes (or discards), after a failed Send it then
     * sends, only while the editor still holds the snapshot that Send was for. SaveFailed goes only when a write
     * succeeds.
     */
    fun retrySave() {
        val op = failed ?: return
        if (!loaded || busy != null || closed || importing || picker != null) return
        val expected = sendFor
        val then = when (op) {
            Failed.Save -> DraftSession.Then.Stay
            Failed.Close -> DraftSession.Then.Close
            Failed.Send -> if (expected != null && sendTime == dueAt) {
                DraftSession.Then.Send(expected, sendStrip, sendTime)
            } else DraftSession.Then.Stay
        }
        busy = Busy.Saving
        publish()
        session.retry(then) { result ->
            busy = null
            when (result) {
                DraftSession.RetryResult.NotSaved -> failed = op
                DraftSession.RetryResult.Saved -> Unit
                DraftSession.RetryResult.Closed -> closed = true
                is DraftSession.RetryResult.Answered -> answer(result.outcome)
            }
            publish()
        }
    }

    /** Saves the newest revision now; nothing after a failed save until the user retries. */
    fun onBackground() {
        if (!closed) session.flush()
    }

    /** Keeps the post as Unfinished, or discards it when nothing is authored (Decision 8); closes once that is done. */
    fun close() {
        if (busy != null || closed) return
        busy = Busy.Closing
        author = null
        message = null
        publish()
        session.close { result ->
            when (result) {
                DraftSession.CloseResult.Closed -> closed = true
                DraftSession.CloseResult.NotSaved -> saveFailed(Failed.Close)
            }
            publish()
        }
    }

    override fun onCleared() {
        session.finish()
    }

    private fun open(current: Site?, stored: PostDraft?) {
        if (id != null && stored == null) {
            // Not an Unfinished item now (or not readable): nothing is written, the screen leaves.
            closed = true
            publish()
            return
        }
        folderSite = current
        // An empty title or description is automatic, as an empty field is.
        val base = when {
            stored == null -> newDraft()
            opened != null -> stored
            stored.awaitingSetup -> newDraft().copy(text = stored.text, photos = stored.photos)
            else -> stored.copy(title = stored.title?.ifEmpty { null }, description = stored.description?.ifEmpty { null })
        }
        choice = Choice(base.folder, base.language, base.draft)
        if (dueAt != null && (choice.draft || opened != null)) {
            dueAt = null
            message = ComposerMessage.ChooseTimeAgain
        }
        photos = base.photos
        if (stored != null) {
            text.setTextAndPlaceCursorAtEnd(base.text)
            title.setTextAndPlaceCursorAtEnd(base.title.orEmpty())
            description.setTextAndPlaceCursorAtEnd(base.description.orEmpty())
            for (field in listOf(text, title, description)) field.undoState.clearHistory()
        }
        session.start(id.takeIf { stored != null }, stored?.takeIf { it.awaitingSetup } ?: base)
        // The gate was shut until now (a new draft too), so the fields hold exactly the baseline when it opens.
        loaded = true
        if (stored?.awaitingSetup == true) session.flush()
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

    /** The editor's draft now: the three fields and the choices. The session calls this whenever it decides. */
    private fun read(): PostDraft {
        val initial = opened?.initial?.draft
        fun value(field: TextFieldState, original: String?) = field.text.toString().ifEmpty { original?.takeIf { it.isEmpty() } }
        return PostDraft(text.text.toString(), choice.folder, value(title, initial?.title),
            value(description, initial?.description), choice.language, choice.draft, photos)
    }

    private fun choose(next: Choice) {
        choice = next
        session.wake()
        publish()
    }

    /** Every new revision passes here (the session took different fields or choices): check it, show it. */
    private fun revised() {
        scheduleCheck(CHECK_DELAY_MS)
        publish()
    }

    private fun frozen() = closed || busy != null || author != null || picker != null || !loaded

    private fun editable() = loaded && !frozen()

    private fun blocksMarked() = check?.errors.orEmpty().keys.any { it != ComposerField.Language }

    private fun needsMediaFolder() =
        photos.any { it.placement == null } && profile?.media?.let(PostPhotos::usable) != true

    // Only the path actually refused by the site is a conflict. An existing file may contain the same bytes.
    private fun takenPhoto(): String? {
        val conflict = photoConflict ?: return null
        val unused = check?.takeIf { it.photos == photos }?.unusedPhotos.orEmpty()
        for ((index, photo) in photos.withIndex()) {
            val target = photo.placement ?: continue
            if (index !in unused && target.rule.naming == "slug-n" &&
                PostFiles.join(target.rule.folder, target.name) == conflict) return target.name
        }
        return null
    }

    private fun canSend(): Boolean {
        val checked = check ?: return false
        return loaded && !frozen() && !authorWriting && !importing && picker == null && missingPhoto == null &&
            checked.revision == session.revision && !checked.bodyBlank && !needsMediaFolder() && takenPhoto() == null &&
            checked.errors.isEmpty() && checked.issue == null
    }

    private fun beginSend(expected: PostDraft) {
        if (dueAt?.enoughTimeFrom(clock()) == false) {
            busy = null
            message = ComposerMessage.InvalidTime
            publish()
            return
        }
        busy = Busy.Sending
        sendTime = dueAt
        sendFor = expected
        sendStrip = session.stripSnapshot
        message = null
        publish()
        session.send(expected, sendTime) { result ->
            when (result) {
                DraftSession.SendResult.NotSaved -> saveFailed(Failed.Send)
                DraftSession.SendResult.Changed -> busy = null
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
            SendOutcome.InvalidTime -> message = ComposerMessage.InvalidTime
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
            bodyBlank = false, languageGone = current?.languageGone == true, missingInText = current?.missingInText == true,
            unusedPhotos = unusedPhotos(), photos = photos)
        if (blocksMarked()) fieldsOpen = true
    }

    private fun saveFailed(op: Failed) {
        busy = null
        failed = op
        message = ComposerMessage.SaveFailed
    }

    private fun automaticSaveFailed() {
        failed = Failed.Save
        message = ComposerMessage.SaveFailed
        publish()
    }

    // Only after a write the store acknowledged. A refusal hidden behind SaveFailed meanwhile is not shown late.
    private fun saveRecovered() {
        failed = null
        message = null
        publish()
    }

    private fun scheduleCheck(wait: Long) {
        checking?.cancel()
        val revision = session.revision
        val draft = session.snapshot
        val strip = session.stripSnapshot
        val profile = profile
        val absent = missingPhoto?.let { photos[it] }?.takeIf { it.placement != null }
        checking = viewModelScope.launch {
            delay(wait)
            val result = withContext(plain) { checkDraft(profile, draft, revision, absent, strip) }
            if (result.revision != session.revision) return@launch
            check = result
            if (blocksMarked()) fieldsOpen = true
            publish()
        }
    }

    /** After a change of the text or its cursor: the suggestions now, published when they changed. */
    private fun suggest() {
        val found = suggestionsNow()
        if (found == suggestions) return
        suggestions = found
        publish()
    }

    /**
     * The tags used before that fit the hashtag the cursor ends (Decision 4): none while frozen, and the used tags are
     * read only when the cursor ends a typed hashtag.
     */
    private fun suggestionsNow(): List<String> {
        suggestedEditable = editable()
        val typed = text.selection
        val now = text.text.toString()
        if (opened?.acceptsTags == false || !suggestedEditable || !typed.collapsed || !endsTypedHashtag(now, typed.end)) return emptyList()
        return suggestTags(now, typed.end, usedTags())
    }

    private fun publish() {
        // A change of the editable state, either way, recomputes the suggestions from the fields as they are now.
        if (editable() != suggestedEditable) suggestions = suggestionsNow()
        val folder = folderOf(choice.folder)
        val listed = profile?.folders.orEmpty().filter { it.listed }
        val checked = check
        val showing = if (failed != null) ComposerMessage.SaveFailed else message   // saving stopped comes first
        // A new presentation: a different message replaces the current one, or a message fills an empty slot.
        if (showing != null && showing != shownMessage) messageId++
        shownMessage = showing
        _state.value = ComposerState(
            loaded = loaded,
            updating = opened != null,
            formatted = formatted,
            formattingAvailable = formattingAvailable,
            updateIssue = checked?.issue,
            originals = originals,
            originalCount = checked?.originalCount ?: originals.size,
            literalTags = opened?.acceptsTags == false,
            hasTitle = opened == null || opened.initial.draft.title != null,
            folders = if (opened == null) listed.map { it.path } else listOf(choice.folder),
            folder = choice.folder,
            folderWarning = pendingFolder?.let { folderSite?.aheadFolders(it) }.orEmpty(),
            folderKnown = folder != null,
            languageShown = folder?.languageKey != null && (opened == null || opened.initial.draft.language != null),
            languages = folder?.languages.orEmpty(),
            language = choice.language,
            visibilityShown = if (opened != null) opened.hasHeader && folder?.draft != null
                else choice.draft || folder?.draft != null || listed.any { it.draft != null },
            draftAllowed = folder?.draft != null,
            draft = choice.draft,
            titleLimit = (if (opened != null) opened.titleLimit else folder?.titleLimit)?.takeIf { it >= MIN_TITLE_LIMIT },
            hasDescription = if (opened != null) opened.initial.draft.description != null
                else folder?.template?.any { it.kind == "description" } ?: description.text.isNotBlank(),
            autoTitle = checked?.autoTitle.orEmpty(),
            autoDescription = checked?.autoDescription.orEmpty(),
            fieldsOpen = fieldsOpen,
            errors = checked?.errors.orEmpty(),
            canSend = canSend(),
            dueAt = dueAt,
            busy = busy,
            suggestions = if (editable()) suggestions else emptyList(),
            author = author,
            message = showing,
            closed = closed,
            messageId = messageId,
            photos = photos,
            missingPhoto = missingPhoto,
            takenPhoto = takenPhoto(),
            // Keep the row during typing. Removal still checks the current text revision.
            unusedPhotos = checked?.takeIf { it.photos == photos }?.unusedPhotos.orEmpty(),
            missingInText = missingPhoto?.let { photos[it].placement != null } == true &&
                (check?.revision != session.revision || check?.missingInText != false),
            importing = importing,
            photoLimit = photoLimit,
            photoIssue = photoIssue ?: PhotoIssue.Folder.takeIf { missingPhoto == null && needsMediaFolder() },
            picker = picker,
            removalId = removalId.takeIf { removed != null },
            pictures = pictures(),
        )
    }

    /**
     * Off the main thread. Marks fields only when the body is not blank; a missing folder, or one whose title limit is
     * below 4, gives empty automatic values instead of an exception. A language the folder no longer offers is marked
     * like a missing one (Decision 5 keeps it; the composer does not send it).
     */
    private fun checkDraft(profile: SiteProfile?, draft: PostDraft, revision: Long, absent: DraftPhoto?,
        strip: List<StripPhoto>): Check {
        if (opened != null) {
            val edit = PostEdit(draft, strip)
            val used = PostPhotos.referenced(draft)
            val unused = draft.photos.indices.filterTo(mutableSetOf()) { draft.photos[it] !in used }
            val limit = opened.titleLimit
            val errors = mutableMapOf<ComposerField, FieldError>()
            if (limit != null && draft.title != opened.initial.draft.title && (draft.title?.length ?: 0) > limit) {
                errors[ComposerField.Title] = FieldError.TitleTooLong(limit, draft.title!!.length)
            }
            var issue: UpdateIssue? = null
            var title = ""
            var description = ""
            val unchanged = try {
                val generated = opened.automatic(draft)
                title = generated.title.orEmpty()
                description = generated.description.orEmpty()
                if (generated.title != null && title.isBlank()) errors[ComposerField.Title] = FieldError.Required
                if (generated.description != null && description.isBlank()) errors[ComposerField.Description] = FieldError.Required
                errors.isNotEmpty() || opened.render(edit) == null
            } catch (_: AmbiguousEditTags) {
                issue = UpdateIssue.AmbiguousTags
                true
            } catch (_: IllegalArgumentException) {
                if (errors.isEmpty()) issue = UpdateIssue.Unsupported
                true
            }
            return Check(revision, errors, title, description, unchanged, false, absent != null && absent in used, unused,
                draft.photos, issue, opened.photoCount(edit) - draft.photos.size)
        }
        val bodyBlank = PostRules.splitHashtags(draft.text).body.isBlank() && draft.photos.none { it.placement == null }
        val time = OffsetDateTime.now()
        val problems = profile?.let { PostFile.validate(it, draft, time) }.orEmpty()
        val folder = profile?.folders?.firstOrNull { it.path == draft.folder }
        val auto = folder?.takeIf { it.titleLimit.let { limit -> limit == null || limit >= MIN_TITLE_LIMIT } }
            ?.let { PostFile.newPost(it, draft.copy(title = null, description = null), time) }
        val language = draft.language
        val languageGone =
            folder != null && folder.languageKey != null && language != null && language !in folder.languages
        val errors = when {
            bodyBlank -> emptyMap()
            languageGone -> fieldErrors(problems) + (ComposerField.Language to FieldError.Required)
            else -> fieldErrors(problems)
        }
        val used = PostPhotos.referenced(draft)
        val unused = draft.photos.indices.filterTo(mutableSetOf()) { draft.photos[it] !in used }
        return Check(revision, errors, auto?.title.orEmpty(), auto?.description.orEmpty(), bodyBlank, languageGone,
            absent != null && absent in used, unused, draft.photos)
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
