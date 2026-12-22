package pl.rycerz.wpisnik.ui.setup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.PostDate
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.post.PostLinks
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.PostFiles
import pl.rycerz.wpisnik.core.site.Presets
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.core.site.mediaUrlPrefix
import pl.rycerz.wpisnik.core.site.valid
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.previewFacts

data class FolderLink(
    val path: String,
    val pattern: String,
    val valid: Boolean,
    val day: String?,
    val address: String?,
)

data class FoldersState(
    val profile: SiteProfile,
    val counts: Map<String, Int>,
    val previewPath: String,
    val previewLines: String, // Front matter of the sample post without its delimiter lines.
    val previewNote: String?, // Set when the default folder has no posts yet.
    val noneFound: Boolean, // No folder in profile.folders is detected.
    val canFinish: Boolean,
    // Listed folders where the Draft switch is offered (draftSwitch || draft == null): the default folder first, then by path.
    val switchable: List<String> = emptyList(),
    // The front matter lines a Draft post of the default folder writes and a public one does not; null without a draft rule.
    val previewDraft: String? = null,
    val links: List<FolderLink> = emptyList(),
    val siteUrlValid: Boolean = true,
    val repositories: FolderRepositories = FolderRepositories(),
    val failed: Boolean = false,
)

/**
 * The edits of "Where posts go". [save] writes the edited site; it may block, so call [done] off the main thread.
 * [note] makes the preview note from a generator id, in the user's language.
 */
class FoldersViewModel(
    start: Site,
    counts: Map<String, Int>,
    private var sample: (Folder) -> PostFile.NewPost,
    private var note: (generator: String) -> String,
    private val save: (Site) -> Boolean,
) : ViewModel() {
    constructor(start: Site, counts: Map<String, Int>, sample: (Folder) -> PostFile.NewPost, save: (Site) -> Boolean) :
        this(start, counts, sample, ::englishPreviewNote, save)

    private val site = start
    private var counts = counts.toMap()
    private var repositories = FolderRepositories(connected = start.children)
    private val mutableState = MutableStateFlow(stateOf(start.profile))
    val state: StateFlow<FoldersState> = mutableState.asStateFlow()

    private val mutableSaving = MutableStateFlow(false)
    val saving = mutableSaving.asStateFlow()

    internal fun useRepositories(initial: FolderRepositories) {
        repositories = initial
        mutableState.value = stateOf(state.value.profile)
    }

    internal fun connected(ready: ConnectOutcome.Ready, media: Boolean) {
        val child = checkNotNull(ready.child)
        val profile = state.value.profile.withFolders(ready, media)
        counts = counts.filterKeys { !child.contains(it) } + ready.counts
        repositories = repositories.include(ready)
        mutableState.value = stateOf(profile)
    }

    fun bindPreview(sample: (Folder) -> PostFile.NewPost, note: (String) -> String) {
        if (this.sample === sample && this.note === note) return
        this.sample = sample
        this.note = note
        mutableState.value = stateOf(mutableState.value.profile)
    }

    /** Freeze edits before dispatching the write. A refused write leaves the form editable again. */
    fun finish(saved: () -> Unit) {
        if (saving.value || !state.value.canFinish) return
        mutableSaving.value = true
        viewModelScope.launch {
            try {
                if (withContext(Dispatchers.IO) { done() }) saved()
                else mutableState.value = state.value.copy(failed = true)
            } finally {
                mutableSaving.value = false
            }
        }
    }

    /** Also marks the folder listed. */
    fun setDefault(path: String) = edit { profile ->
        if (repositories.blocked(path) != null) return@edit null
        val folders = if (profile.folders.any { it.path == path }) profile.folders else {
            if (path !in repositories.directories) return@edit null
            val owner = repositories.connected.singleOrNull { it.contains(path) } ?: return@edit null
            val root = profile.folders.firstOrNull { it.path == owner.path } ?: return@edit null
            profile.folders + root.copy(path = path, detected = false, permalink = null)
        }
        profile.copy(defaultFolder = path, folders = folders.map { if (it.path == path) it.copy(listed = true) else it })
    }

    /** A folder in the repository; its public address follows it. Kept even when invalid: [FoldersState.canFinish] says. */
    fun setMedia(folder: String) = edit { profile ->
        val trimmed = folder.trim()
        if (trimmed == profile.media.folder && profile.media.naming != BESIDE_POST) return@edit null
        val naming = profile.media.naming.takeUnless { it == BESIDE_POST } ?: "slug-n"
        profile.copy(media = MediaRule(trimmed, mediaUrlPrefix(trimmed), naming))
    }

    /** The public address of the media folder, edited by hand. Kept even when invalid. */
    fun setMediaPrefix(prefix: String) = edit { profile ->
        if (profile.media.naming == BESIDE_POST) null else profile.copy(media = profile.media.copy(urlPrefix = prefix.trim()))
    }

    fun setSiteUrl(address: String) = edit { it.copy(siteUrl = address.ifEmpty { null }) }

    fun setPermalink(path: String, pattern: String) = edit { profile ->
        if (profile.siteUrl == null || profile.folders.none { it.path == path && it.listed }) null
        else profile.copy(folders = profile.folders.map { if (it.path == path) it.copy(permalink = pattern) else it })
    }

    /** The default folder cannot be unticked. */
    fun setListed(path: String, listed: Boolean) = edit { profile ->
        if (path == profile.defaultFolder || profile.folders.none { it.path == path }) null
        else profile.copy(folders = profile.folders.map { if (it.path == path) it.copy(listed = listed) else it })
    }

    /**
     * The folder's own Draft switch, for a folder the site gives no draft rule. On: the preset's draft key and values.
     * Off: no draft rule. Ignored for a folder whose rule comes from the site.
     */
    fun setDraftSwitch(path: String, on: Boolean) = edit { profile ->
        if (path !in switchable(profile)) null
        else {
            val rule = (Presets.all.firstOrNull { it.generator == profile.generator } ?: Presets.all.last()).draft
            profile.copy(folders = profile.folders.map {
                if (it.path != path) it else if (on) it.copy(draftSwitch = true, draft = rule) else it.copy(draftSwitch = false, draft = null)
            })
        }
    }

    /** False without saving while the screen cannot finish; else whether [save] wrote the site with the edited profile. */
    fun done(): Boolean {
        val current = mutableState.value
        if (!current.canFinish) return false
        // Keep unfinished input while the writer toggles a folder, but never save a hidden error.
        val profile = current.profile
        val folders = profile.folders.map { folder ->
            val pattern = folder.permalink
            if (pattern.isNullOrEmpty() || PostLinks.validPattern(pattern)) folder
            else folder.copy(permalink = site.profile.folders.firstOrNull { it.path == folder.path }?.permalink)
        }
        return save(site.copy(profile = profile.copy(folders = folders), children = current.repositories.selected(profile)))
    }

    // Edits come from the main thread; done() may read the state from a worker.
    private fun edit(change: (SiteProfile) -> SiteProfile?) {
        if (saving.value) return
        val changed = change(mutableState.value.profile) ?: return
        mutableState.value = stateOf(changed)
    }

    private fun stateOf(profile: SiteProfile): FoldersState {
        val folder = profile.folders.firstOrNull { it.path == profile.defaultFolder }
        val post = try {
            folder?.let(sample)?.copy(draft = false)
        } catch (_: IllegalArgumentException) {
            null
        }
        val rendered = if (folder != null && post != null) previewOf(folder, post) else null
        val valid = profile.siteUrl?.let(PostLinks::validSite) ?: true
        val links = if (profile.siteUrl == null) emptyList() else profile.folders
            .filter { it.listed }.sortedBy { it.path != profile.defaultFolder }
            .map { link ->
                val pattern = link.permalink ?: profile.permalink.orEmpty()
                val supported = pattern.isEmpty() || PostLinks.validPattern(pattern)
                val example = if (!valid || !supported || pattern.isEmpty()) null else if (folder == link) rendered else try {
                    previewOf(link, sample(link).copy(draft = false))
                } catch (_: IllegalArgumentException) {
                    null
                }
                val facts = example?.let { previewFacts(link, it.text) }
                FolderLink(
                    link.path, pattern, supported, facts?.date?.let(PostDate::localDate)?.toString(),
                    if (example != null && facts != null) PostLinks.address(profile, example.path, facts, false) else null,
                )
            }
        return FoldersState(
            profile = profile,
            counts = counts,
            previewPath = rendered?.path ?: PostFiles.prefix(profile.defaultFolder),
            previewLines = rendered?.let { frontMatterLines(it.text).joinToString("\n") }.orEmpty(),
            previewNote = if (counts[profile.defaultFolder] == 0) note(profile.generator) else null,
            noneFound = profile.folders.none { it.detected },
            canFinish = profile.media.valid() && valid && links.all { it.valid } && repositories.required(profile) == null,
            repositories = repositories,
            siteUrlValid = valid,
            links = links,
            switchable = switchable(profile),
            previewDraft = if (folder?.draft != null && post != null) draftLines(folder, post, rendered) else null,
        )
    }

    private fun draftLines(folder: Folder, post: PostFile.NewPost, public: PostFile.Rendered?): String? {
        val draft = previewOf(folder, post.copy(draft = true)) ?: return null
        val publicLines = public?.let { frontMatterLines(it.text) }.orEmpty().toSet()
        return frontMatterLines(draft.text).filter { it !in publicLines }.joinToString("\n").ifEmpty { null }
    }

    // The preview shows a public post; the draft render only gives the lines a draft adds.
    private fun previewOf(folder: Folder, post: PostFile.NewPost): PostFile.Rendered? = try {
        PostFile.render(folder, post)
    } catch (_: IllegalArgumentException) {
        null
    }
}

const val BESIDE_POST = "beside-post"

/** A rule the site gives (native, or learned from a hidden post) is never switchable; a switch the user turned on stays. */
private fun switchable(profile: SiteProfile): List<String> = profile.folders
    .filter { it.listed && (it.draftSwitch || it.draft == null) }
    .sortedWith(compareBy<Folder> { it.path != profile.defaultFolder }.thenBy { it.path })
    .map { it.path }

/** The front matter lines of a rendered post, without its delimiter lines. */
internal fun frontMatterLines(text: String): List<String> {
    val lines = text.lines()
    val delimiter = lines.firstOrNull() ?: return emptyList()
    val end = lines.drop(1).indexOf(delimiter)
    return if (end < 0) emptyList() else lines.subList(1, end + 1)
}

/** The generator's display name. */
fun generatorName(generator: String): String? = when (generator) {
    "astro" -> "Astro"
    "hugo" -> "Hugo"
    "jekyll" -> "Jekyll"
    "zola" -> "Zola"
    else -> null
}

private fun englishPreviewNote(generator: String): String =
    "No posts in this folder yet. The preview uses the ${generatorName(generator) ?: "Plain Markdown"} defaults."

/** What "Where posts go" needs from the local repository: post counts per folder and the photo folder choices. */
data class FolderScan(val counts: Map<String, Int>, val mediaDirs: List<String>, val links: List<String> = emptyList())

/**
 * Reads the synced tree of [publisher], the local repository only. Overlapping folders each count their own files.
 * Blocking: call on a worker thread.
 */
fun scanFolders(publisher: Publisher, profile: SiteProfile): FolderScan {
    val entries = publisher.list("")
    return FolderScan(
        counts = profile.folders.associate { it.path to PostFiles.of(entries, it.path).size },
        mediaDirs = mediaDirs(entries),
        links = entries.filter { it.mode == 0xe000 }.map { it.path },
    )
}

/** Every directory directly under public/ or static/ that appears in the tree. */
internal fun mediaDirs(entries: List<TreeEntry>): List<String> = entries.asSequence().mapNotNull { entry ->
    val parts = entry.path.split('/', limit = 3)
    if (parts.size == 3 && (parts[0] == "public" || parts[0] == "static") && parts[1].isNotEmpty()) "${parts[0]}/${parts[1]}" else null
}.distinct().sorted().toList()

/** The photo folder choices: the profile's own media folder and the tree's directories under public/ and static/, sorted. */
fun mediaChoices(media: MediaRule, mediaDirs: List<String>): List<String> =
    (mediaDirs + media.folder).filter { it.isNotEmpty() }.distinct().sorted()
