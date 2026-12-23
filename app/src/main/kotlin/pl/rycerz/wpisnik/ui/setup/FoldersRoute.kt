package pl.rycerz.wpisnik.ui.setup

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.only
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.AppContainer
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.WpisnikApp
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.FolderScan
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.mapping
import pl.rycerz.wpisnik.data.scanFolders
import pl.rycerz.wpisnik.outbox.Attention
import pl.rycerz.wpisnik.outbox.FolderRepair
import pl.rycerz.wpisnik.ui.NavState
import pl.rycerz.wpisnik.ui.Route

/** What "Where posts go" starts from: the site to edit, its post counts and the photo folder choices. */
private data class FoldersStart(
    val site: Site, val counts: Map<String, Int>, val mediaChoices: List<String>, val repositories: FolderRepositories,
)

/**
 * The storage side of one "Where posts go" entry. From setup it starts from the route's own [ready]; from Settings it reads
 * the stored site and the local repository once, on IO. Done writes on IO, and only while this entry is still open.
 */
private class FoldersEntry(
    private val container: AppContainer, private val ready: ConnectOutcome.Ready?, private val process: CoroutineScope,
) : ViewModel() {
    private val store = container.siteStore
    private val staged = mutableListOf<ConnectOutcome.Ready>()
    private var inspected = false

    fun inspectOnce(issue: FolderRepair, site: Site) {
        if (inspected || issue.root == null || site.destination != issue.destination) return
        inspected = true
        inspect(issue.root, media = false, nested = false)
    }

    fun recheck(issue: FolderRepair, original: Site) {
        val root = issue.root
        val confirmed = staged.mapNotNull { it.child }.lastOrNull { it.path == root }
        if (confirmed == null && issue.reason != Attention.OtherDestination) return
        process.launch(Dispatchers.IO) {
            val saved = store.load() ?: return@launch
            if (saved.generation != original.generation || confirmed != null && confirmed !in saved.children) return@launch
            container.outboxActions.retryAfterRepair(issue, saved)
        }
    }
    val check = MutableStateFlow<FolderCheck?>(null)
    val resumeMedia = MutableStateFlow<Boolean?>(null)
    private val loaded = MutableStateFlow(ready?.let { fromSetup(it) })
    val start: StateFlow<FoldersStart?> = loaded.asStateFlow()
    private val missing = MutableStateFlow(false)
    val siteMissing: StateFlow<Boolean> = missing.asStateFlow()
    private val leaving = AtomicBoolean(false)

    init {
        if (ready == null) {
            viewModelScope.launch {
                val stored = withContext(Dispatchers.IO) { fromStore() }
                if (stored == null) missing.value = true else loaded.value = stored
            }
        }
    }

    private fun fromSetup(ready: ConnectOutcome.Ready) = FoldersStart(
        Site(ready.address.url, null, ready.profile, resolvedBranch = ready.branch, generation = ready.generation,
            credentialId = ready.credentialId),
        ready.counts,
        mediaChoices(ready.profile.media, ready.mediaDirs),
        FolderRepositories(roots = ready.links),
    )

    /** Blocking: the site record and the local repository, never the network. */
    private fun fromStore(): FoldersStart? {
        val site = container.siteStore.load() ?: return null
        val scan = try {
            container.openPublisher()?.use { scanFolders(it.list(""), site.profile) }
        } catch (_: Exception) {
            // No key, an unreadable key or a damaged local repository: the rows show no counts.
            null
        } ?: FolderScan(emptyMap(), emptyList())
        val repositories = try {
            store.folderRepositories(site, scan)
        } catch (_: SiteStore.StaleGeneration) {
            return null
        }
        return FoldersStart(site, scan.counts, mediaChoices(site.profile.media, scan.mediaDirs), repositories)
    }

    fun inspect(path: String, media: Boolean, nested: Boolean) {
        if (check.value != null || leaving.get()) return
        val site = start.value?.site ?: return
        val loading = FolderCheck(path, media, reading = !nested, nested = nested)
        check.value = loading
        if (!nested) viewModelScope.launch {
            val module = withContext(Dispatchers.IO) {
                runCatching { store.mapping(site, path) }.getOrNull()
            }
            check.compareAndSet(loading, FolderCheck(path, media, module))
        }
    }

    fun remember(connected: ConnectOutcome.Ready, media: Boolean) {
        staged += connected
        resumeMedia.value = media
    }

    override fun onCleared() {
        // Already adopted generations and their secrets are protected by the store.
        val discard = staged + listOfNotNull(ready)
        if (discard.isNotEmpty()) process.launch(Dispatchers.IO) {
            discard.forEach(store::discardStaged)
        }
    }

    // Back and the writer compete for this entry. Back never waits for the store or disk.
    fun back(pop: () -> Unit) {
        if (leaving.compareAndSet(false, true)) pop()
    }

    private fun write(operation: (SiteStore) -> Boolean): Boolean {
        val store = container.siteStore
        return synchronized(store) {
            if (!viewModelScope.isActive || !leaving.compareAndSet(false, true)) return false
            operation(store).also { saved -> if (!saved) leaving.set(false) }
        }
    }

    fun adopt(site: Site) = if (site.children.isEmpty()) write { it.create(site) } else save(site)

    fun update(site: Site) = if (site.children.isEmpty() && start.value?.site?.children.isNullOrEmpty()) write { target ->
        target.update { stored -> stored.copy(profile = site.profile) }
    } else save(site)

    private fun save(site: Site): Boolean {
        val original = if (ready == null) checkNotNull(start.value).site else null
        var claimed = false
        val saved = store.adoptFolders(original, site) {
            (viewModelScope.isActive && leaving.compareAndSet(false, true)).also { claimed = it }
        }
        if (claimed && !saved) leaving.set(false)
        return saved
    }
}

@Composable
internal fun FoldersRoute(container: AppContainer, nav: NavState, owner: ViewModelStoreOwner,
    ready: ConnectOutcome.Ready?, recheck: FolderRepair?) {
    val process = (LocalContext.current.applicationContext as WpisnikApp).processScope
    val entry = viewModel { FoldersEntry(container, ready, process) }
    val back: () -> Unit = { if (nav.isTop(owner) && nav.canGoBack) entry.back { nav.back() } }
    BackHandler(enabled = nav.canGoBack, onBack = back)
    val missing by entry.siteMissing.collectAsState()
    LaunchedEffect(missing) {
        // The record went missing or unreadable after Settings opened: nothing to edit.
        if (missing && nav.isTop(owner) && !nav.back()) nav.replaceAll(Route.Home)
    }
    val start = entry.start.collectAsState().value ?: return

    val title = stringResource(R.string.preview_sample_title)
    val text = stringResource(R.string.preview_sample_text)
    val tag = stringResource(R.string.preview_sample_tag)
    val plain = stringResource(R.string.folders_plain_markdown)
    val previewNote = stringResource(R.string.folders_preview_note, generatorName(start.site.profile.generator) ?: plain)
    val sample: (Folder) -> PostFile.NewPost = remember(container, title, text, tag) {
        { folder: Folder ->
            PostFile.NewPost(title, text, listOf(tag), folder.languages.firstOrNull(), draft = false, time = container.clock(), body = text + "\n")
        }
    }
    val note: (String) -> String = remember(previewNote) { { _: String -> previewNote } }
    val model = viewModel {
        FoldersViewModel(
            start = start.site,
            counts = start.counts,
            sample = sample,
            note = note,
            save = if (ready != null) entry::adopt else entry::update,
        ).apply { useRepositories(start.repositories) }
    }
    SideEffect { model.bindPreview(sample, note) }
    val state by model.state.collectAsState()
    val saving by model.saving.collectAsState()
    val resume by entry.resumeMedia.collectAsState()
    LaunchedEffect(entry, recheck) { if (recheck != null) entry.inspectOnce(recheck, start.site) }
    val prompt by entry.check.collectAsState()
    prompt?.let { shown ->
        ChildAccess(start.site, shown, { entry.check.compareAndSet(shown, null) }) { request ->
            if (nav.isTop(owner) && !saving && entry.check.compareAndSet(shown, null)) {
                nav.go(Route.Child(request) { result ->
                    entry.remember(result, shown.media)
                    model.connected(result, shown.media)
                })
            }
        }
    }
    FoldersScreen(
        onCheck = { path, media -> entry.inspect(path, media, path in state.repositories.nested) },
        resumeMedia = resume,
        onResumed = { entry.resumeMedia.value = null },
        state = state,
        mediaChoices = start.mediaChoices,
        onBack = back,
        editingEnabled = !saving,
        onDefault = model::setDefault,
        onMedia = model::setMedia,
        onMediaPrefix = model::setMediaPrefix,
        onListed = model::setListed,
        onDone = {
            model.finish {
                if (nav.isTop(owner)) {
                    // Setup ends on Home, which reads the local repository first. Settings reloads when it returns.
                    if (recheck != null) entry.recheck(recheck, start.site)
                    if (ready != null) nav.replaceAll(Route.Home) else nav.back()
                }
            }
        },
        onDraftSwitch = model::setDraftSwitch,
        onSiteUrl = model::setSiteUrl,
        onPermalink = model::setPermalink,
    )
}
