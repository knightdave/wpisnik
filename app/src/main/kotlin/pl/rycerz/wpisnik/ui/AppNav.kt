package pl.rycerz.wpisnik.ui

import android.content.ActivityNotFoundException
import android.net.Uri
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.TextButton
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.AppContainer
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons
import pl.rycerz.wpisnik.WpisnikApp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.data.ChildRequest
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.mapping
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.outbox.Attention
import pl.rycerz.wpisnik.outbox.Destination
import pl.rycerz.wpisnik.outbox.FolderRepair
import pl.rycerz.wpisnik.outbox.retryAccess
import pl.rycerz.wpisnik.outbox.retryCured
import pl.rycerz.wpisnik.outbox.retryDownload
import pl.rycerz.wpisnik.photos.ShareInbox
import pl.rycerz.wpisnik.ui.composer.ComposerScreen
import pl.rycerz.wpisnik.ui.composer.ComposerViewModel
import pl.rycerz.wpisnik.ui.composer.HandlePhotoResult
import pl.rycerz.wpisnik.ui.composer.HomePhoto
import pl.rycerz.wpisnik.ui.composer.HomePostPhoto
import pl.rycerz.wpisnik.ui.composer.LocalPhoto
import pl.rycerz.wpisnik.ui.composer.PhotoActions
import pl.rycerz.wpisnik.ui.composer.PhotoPicker
import pl.rycerz.wpisnik.ui.composer.PhotoRequestState
import pl.rycerz.wpisnik.ui.composer.cardPreview
import pl.rycerz.wpisnik.ui.composer.RemoveTimeQuestion
import pl.rycerz.wpisnik.ui.composer.EditorEntry
import pl.rycerz.wpisnik.ui.composer.OpenNotice
import pl.rycerz.wpisnik.ui.composer.OpenPost
import pl.rycerz.wpisnik.ui.composer.rememberPhotoPicker
import pl.rycerz.wpisnik.ui.home.CopyQuestion
import pl.rycerz.wpisnik.ui.home.HomeProblem
import pl.rycerz.wpisnik.ui.home.HomeScreen
import pl.rycerz.wpisnik.ui.home.homeColors
import pl.rycerz.wpisnik.ui.home.HomeState
import pl.rycerz.wpisnik.ui.home.HomeViewModel
import pl.rycerz.wpisnik.ui.home.PhotoAccessDialog
import pl.rycerz.wpisnik.ui.home.PostCopyRoute
import pl.rycerz.wpisnik.ui.home.ReservedQuestion
import pl.rycerz.wpisnik.ui.home.RowAction
import pl.rycerz.wpisnik.ui.home.deleteKey
import pl.rycerz.wpisnik.ui.home.UndoOffer
import pl.rycerz.wpisnik.ui.settings.SavedCopiesScreen
import pl.rycerz.wpisnik.ui.settings.currentSite
import pl.rycerz.wpisnik.ui.settings.SettingsScreen
import pl.rycerz.wpisnik.ui.settings.SettingsViewModel
import pl.rycerz.wpisnik.ui.setup.AddSiteScreen
import pl.rycerz.wpisnik.ui.setup.AddSiteViewModel
import pl.rycerz.wpisnik.ui.setup.AheadQuestion
import pl.rycerz.wpisnik.ui.setup.ChildAccess
import pl.rycerz.wpisnik.ui.setup.FolderCheck
import pl.rycerz.wpisnik.ui.setup.FolderRepositories
import pl.rycerz.wpisnik.ui.setup.FolderScan
import pl.rycerz.wpisnik.ui.setup.folderRepositories
import pl.rycerz.wpisnik.ui.setup.FoldersScreen
import pl.rycerz.wpisnik.ui.setup.FoldersViewModel
import pl.rycerz.wpisnik.ui.setup.KeyImportDialog
import pl.rycerz.wpisnik.ui.setup.generatorName
import pl.rycerz.wpisnik.ui.setup.mediaChoices
import pl.rycerz.wpisnik.ui.setup.scanFolders
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicBoolean

sealed interface Route {
    data object AddSite : Route
    data object Repair : Route
    data class PostAccess(val generation: String, val issue: FolderRepair, val reuse: Boolean) : Route
    class Child internal constructor(val request: ChildRequest, val connected: (ConnectOutcome.Ready) -> Unit) : Route
    data class Download(val generation: String, val destination: Destination, val row: String? = null) : Route
    data object Home : Route
    data class Folders(val ready: ConnectOutcome.Ready? = null, val recheck: FolderRepair? = null) : Route
    data class Composer(
        val id: String? = null, val photoConflict: String? = null, val revision: String? = null,
        val timeRemoved: Boolean = false,
        val restoredTime: OffsetDateTime? = null,
    ) : Route
    data object Settings : Route
    data object SavedCopies : Route
    data class ReadPost(val id: String) : Route
}

/** An activity's in-memory back stack. Access and mutate it on the main thread. */
class NavState(start: Route, private val onPop: (Route) -> Unit = {}) {
    private class Entry(val route: Route) {
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        var returned = false
    }

    private var stack by mutableStateOf(listOf(Entry(start)))
    val top: Route get() = stack.last().route
    val topOwner: ViewModelStoreOwner get() = stack.last().owner
    internal val canGoBack: Boolean get() = stack.size > 1

    /** The routes from the root to the top, for tests. */
    internal val routes: List<Route> get() = stack.map { it.route }

    /**
     * Advances with every push and pop, never with an activity recreation (this state outlives the activity): a request
     * made on one screen can tell, when its answer arrives, whether the user has navigated since. Main thread only.
     */
    internal var revision = 0L
        private set

    fun go(route: Route) {
        stack = stack + Entry(route)
        revision++
    }

    fun back(): Boolean {
        if (!canGoBack) return false
        val removed = stack.last()
        stack[stack.lastIndex - 1].returned = true
        stack = stack.dropLast(1)
        revision++
        dispose(removed)
        return true
    }

    fun replaceAll(route: Route) {
        val removed = stack
        stack = listOf(Entry(route))
        revision++
        removed.asReversed().forEach(::dispose)
    }

    /** Called by the activity-scoped holder when this stack is no longer in use. */
    fun clear() {
        val removed = stack
        stack = emptyList()
        revision++
        removed.asReversed().forEach(::dispose)
    }

    internal fun isTop(owner: ViewModelStoreOwner): Boolean = stack.lastOrNull()?.owner === owner

    /** Consume a return once for the current entry, including across activity recreation. */
    internal fun consumeReturn(owner: ViewModelStoreOwner): Boolean {
        val entry = stack.lastOrNull() ?: return false
        if (entry.owner !== owner || !entry.returned) return false
        entry.returned = false
        return true
    }

    private fun dispose(entry: Entry) {
        entry.owner.viewModelStore.clear()
        onPop(entry.route)
    }
}

class NavHolder : ViewModel() {
    var nav: NavState? = null

    override fun onCleared() {
        val previous = nav
        nav = null
        previous?.clear()
    }
}

/**
 * Stores the author through the settings storage queue Settings writes it through, so the writes of Home, the composer
 * and Settings land in the order the user made them. Called on the main thread in a Save handler, so the write takes
 * its place in the queue at the tap; the answer to wait for is false when the author was not stored.
 */
private fun AppContainer.saveAuthor(author: Identity): Deferred<Boolean> =
    settingsStorage.submit { siteStore.update { it.copy(author = author) } }

fun guard(top: Route, hasSite: Boolean): Route = when (top) {
    Route.AddSite, is Route.Child, Route.SavedCopies, is Route.ReadPost -> top
    is Route.Folders -> if (top.ready != null || hasSite) top else Route.AddSite
    Route.Repair, is Route.PostAccess, is Route.Download, Route.Home, is Route.Composer, Route.Settings -> if (hasSite) top else Route.AddSite
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun AppNav(container: AppContainer) {
    val holder = viewModel<NavHolder>()
    val homeState = rememberSaveableStateHolder()
    val photoRequest = viewModel<PhotoRequestState>()
    val picker = rememberPhotoPicker(container.photoInputs, photoRequest)
    val hasSite by container.siteStore.hasSite.collectAsState()
    val nav = holder.nav ?: NavState(if (hasSite) Route.Home else Route.AddSite)
        .also {
            if (hasSite && photoRequest.waiting) {
                it.go(Route.Composer(photoRequest.draftId, restoredTime = photoRequest.chosenTime))
            }
            holder.nav = it
        }
    val route = nav.top
    val owner = nav.topOwner
    val allowed = guard(route, hasSite)
    val inbox = (LocalContext.current.applicationContext as WpisnikApp).shares
    val shares by inbox.results.collectAsState()
    val copying by inbox.inProgress.collectAsState()
    val incoming = shares.firstOrNull { it.draftId != null }
    val failure = shares.firstOrNull { it.draftId == null }
    // Setup can take longer than the read grant. The processed draft is already on disk.
    // Wait for adoption and avoid stacking two editors, including while editing folder settings.
    LaunchedEffect(incoming, owner, hasSite) {
        val id = incoming?.draftId ?: return@LaunchedEffect
        if (hasSite && nav.isTop(owner) && route != Route.AddSite && route !is Route.Folders && route !is Route.Child &&
            nav.routes.none { it is Route.Composer }) {
            inbox.consume(incoming)
            nav.go(Route.Composer(id))
        }
    }
    LaunchedEffect(nav, owner, allowed) {
        if (allowed != route && nav.isTop(owner)) nav.replaceAll(allowed)
    }
    // Where posts go and the composer handle Back themselves.
    BackHandler(enabled = nav.canGoBack && route !is Route.Folders && route !is Route.Composer) { nav.back() }

    Scaffold(
        modifier = Modifier.fillMaxSize().semantics { testTagsAsResourceId = true },
        // Home paints the status bar with the feed. Its bottom bar handles the gesture inset itself.
        containerColor = if (route == Route.Home) homeColors().background else MaterialTheme.colorScheme.background,
        contentWindowInsets = if (route == Route.Home) {
            WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
        } else WindowInsets.safeDrawing,
        snackbarHost = {
            if (failure != null || copying > 0) {
                // Shares are hosted outside Home, so they need its bottom inset too.
                val bottom = if (route == Route.Home) {
                    Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                } else Modifier
                Box(bottom) {
                    if (failure != null) ShareFailure(failure, failure.problem) { inbox.consume(failure) }
                    else ShareProgress()
                }
            }
        },
    ) { padding ->
        if (allowed == route) {
            key(owner) {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                    val name = routeName(route)
                    val entryModifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
                    val routeTag = if (route == Route.Home) Modifier else Modifier.testTag("route-$name")
                    Box(entryModifier.then(routeTag)) {
                        when (route) {
                            is Route.Child -> SetupRoute(container, nav, owner, repair = false, child = route)
                            is Route.PostAccess -> SetupRoute(container, nav, owner, repair = true, access = route)
                            is Route.Download -> SetupRoute(container, nav, owner, repair = true, download = route)
                            Route.AddSite, Route.Repair -> SetupRoute(container, nav, owner, repair = route == Route.Repair)
                            Route.Home -> homeState.SaveableStateProvider("home") { HomeRoute(container, nav, owner) }
                            is Route.Composer -> ComposerRoute(container, nav, owner, route, picker, inbox, incoming)
                            Route.Settings -> SettingsRoute(container, nav, owner)
                            Route.SavedCopies -> {
                                val copies by container.outbox.posts.collectAsState()
                                SavedCopiesScreen(copies.values.filter { it.savedAt != null }, container.currentSite(),
                                    onBack = { if (nav.isTop(owner)) nav.back() },
                                    onRead = { if (nav.isTop(owner)) nav.go(Route.ReadPost(it)) })
                            }
                            is Route.ReadPost -> {
                                val context = LocalContext.current
                                PostCopyRoute(container, route.id,
                                    back = { if (nav.isTop(owner)) nav.back() },
                                    finished = {
                                        if (nav.isTop(owner)) {
                                            nav.back()
                                            android.widget.Toast.makeText(context, R.string.copy_sent_note,
                                                android.widget.Toast.LENGTH_LONG).show()
                                        }
                                    },
                                    edit = { id ->
                                        if (nav.isTop(owner)) {
                                            // A separate draft returns to Home, including the usual Undo after Send.
                                            nav.replaceAll(Route.Home)
                                            nav.go(Route.Composer(id))
                                        }
                                    },
                                )
                            }
                            is Route.Folders -> FoldersRoute(container, nav, owner, route.ready, route.recheck)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeRoute(container: AppContainer, nav: NavState, owner: ViewModelStoreOwner) {
    val stored by produceState<Triple<Site, PostCache, StateFlow<Boolean>>?>(null, container, owner) {
        value = withContext(Dispatchers.IO) {
            // The first read of online registers the network callback, here off the main thread.
            container.siteStore.load()?.let { Triple(it, container.postCache(it), container.online) }
        }
        if (value == null && nav.isTop(owner)) nav.replaceAll(Route.AddSite)
    }
    val (site, cache, online) = stored ?: return
    fun generation() = cache.rebuiltGeneration ?: site.generation
    val app = LocalContext.current.applicationContext as WpisnikApp
    val model = viewModel {
        HomeViewModel(
            profile = { container.siteStore.load()?.takeIf { it.generation == generation() }?.profile },
            prepareRebuild = { container.prepareRebuild(cache, it) },
            cache = cache,
            hostKeys = container.hostKeys,
            open = container::openPublisher,
            siteName = container.siteName(site),
            actions = container.outboxActions,
            online = online,
            needsLocalAccess = app::needsLocalAccess,
            recover = app::checkOutbox,
            destination = (site.branch ?: site.resolvedBranch)?.let { Destination(site.repository, it) },
            address = site.address,
            saveAuthor = container::saveAuthor,
        )
    }
    LocalAccessPrompt(model.localAccess)
    var started by remember { mutableStateOf(false) }
    val unmetered by container.previewNetwork.collectAsState()
    LifecycleStartEffect(model) {
        started = true
        model.setHomeActive(true)
        onStopOrDispose {
            started = false
            model.setHomeActive(false)
        }
    }
    // The clock may have run while no timer could fire.
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) { model.onResume() }
    LaunchedEffect(nav, owner, model) {
        // The pin the user just approved must reach disk before another SSH observation.
        // Consume the return after waiting so recreation cannot lose the reload.
        container.settingsStorage.awaitPending()
        if (nav.isTop(owner) && nav.consumeReturn(owner)) model.reload(container.siteName(site))
    }
    val state by model.state.collectAsState()
    val photoPrompt by model.photoPrompt.collectAsState()
    photoPrompt?.let { ask ->
        PhotoAccessDialog(ask, state.siteName,
            onClose = { model.closePhotos(ask) },
            onRefresh = { model.closePhotos(ask, checkAgain = true) },
            onConfirm = { if (nav.isTop(owner)) model.confirmPhotos(ask) },
        )
    }
    // Edit asks the store; its answer Opened opens the composer, once, and only while the navigation is still the one the
    // request was made in (no push or pop since, see NavState.revision) and this Home is the top entry. The model calls
    // the opener when its edit answers, from its own scope: the navigation state, its revision and this entry outlive a
    // recreation, so an answer that arrives after a rotation still opens one composer. One that arrives after the user
    // left, came back, or opened a composer meanwhile (another answer, or a new post) opens nothing.
    val context = LocalContext.current
    if (state.outbox.any { it.dueAt != null }) {
        deliveryClock {
            model.onResume()
            (context.applicationContext as WpisnikApp).checkOutbox()
        }
    }
    fun download(row: String? = null) {
        val branch = site.branch ?: site.resolvedBranch
        if (branch == null) model.message(R.string.setup_failed)
        else nav.go(Route.Download(generation(), Destination(site.repository, branch), row))
    }
    val savePhoto = rememberSavePhoto(container.outbox)
    val opener = viewModel { OpenPost(container) }
    val copies by container.outbox.posts.collectAsState()
    val destination = (site.branch ?: site.resolvedBranch)?.let { Destination(site.repository, it) }
    var reservedPath by rememberSaveable(destination) { mutableStateOf<String?>(null) }

    fun reserved(path: String): Boolean {
        if (!nav.isTop(owner)) return true
        val post = container.outbox.posts.value.values.firstOrNull {
            it.reserves(destination, path)
        } ?: return false
        opener.clear()
        if (post.savedAt != null) reservedPath = path else nav.go(Route.ReadPost(post.id))
        return true
    }

    reservedPath?.let { path ->
        val post = copies.values.firstOrNull {
            it.savedAt != null && it.reserves(destination, path)
        }
        if (post != null) ReservedQuestion(path, { reservedPath = null }) {
            reservedPath = null
            if (nav.isTop(owner) && container.outbox.posts.value[post.id] == post) nav.go(Route.ReadPost(post.id))
        }
    }
    fun current(repair: FolderRepair): Boolean {
        if (repair.destination != destination) {
            model.message(R.string.pair_destination)
            return false
        }
        return container.outbox.items.value.any {
            it.id == repair.id && it.queued?.folders?.revision === repair.revision
        }
    }

    val version = nav.revision
    // A rotation keeps the same Home entry. Leaving it retires the request and its Retry action.
    DisposableEffect(opener, version) {
        onDispose { if (nav.revision != version) opener.clear() }
    }
    val show: (String?, String) -> Unit = { id, revision ->
        if (nav.isTop(owner) && nav.revision == version) nav.go(Route.Composer(id = id, revision = revision))
    }

    fun edit(id: String, expected: Attention.Stale? = null) {
        val asked = nav.revision
        val row = state.outbox.firstOrNull { it.id == id }
        val refusal = row?.reason as? Attention.Stale
        val conflict = refusal?.takeIf { it.photo && !it.missingFromPost }?.path
        model.edit(id, expected ?: refusal?.takeIf { it.existing }) { opened ->
            if (nav.revision == asked && nav.isTop(owner)) nav.go(Route.Composer(opened, conflict, timeRemoved = row?.dueAt != null))
        }
    }
    // Undo (E.4) opens the same way: a returned draft opens the composer under the same id, once, and only while the
    // navigation is still the one the tap was made in and this Home is the top entry.
    val undo: (UndoOffer) -> Unit = { offer ->
        val asked = nav.revision
        model.undo(offer) { opened ->
            if (nav.revision == asked && nav.isTop(owner)) nav.go(Route.Composer(opened, timeRemoved = offer.scheduled))
        }
    }
    var phone by rememberSaveable { mutableStateOf(false) }
    val folders = remember(site.profile) { site.profile.folders.filter { it.listed }.map { it.path } }
    Box(Modifier.fillMaxSize().testTag("route-Home")) {
        HomeScreen(
            state = state,
            onRefresh = model::userRefresh,
            listedFolders = folders,
            phone = phone,
            onPhone = {
                opener.clear()
                phone = it
            },
            onSearch = {
                opener.clear()
                model.openSearch()
            },
            onCloseSearch = model::closeSearch,
            onQuery = model::onQuery,
            onSettings = { if (nav.isTop(owner)) nav.go(Route.Settings) },
            onFix = {
                if (nav.isTop(owner)) {
                    when (state.problem) {
                        HomeProblem.NoFilter -> download()
                        HomeProblem.CheckFolder -> nav.go(Route.Folders())
                        else -> nav.go(Route.Repair)
                    }
                }
            },
            onNewPost = { if (nav.isTop(owner)) nav.go(Route.Composer()) },
            onPost = {
                if (nav.isTop(owner) && !model.isWorking(it.deleteKey())) {
                    model.message(null)
                    if (!reserved(it.path)) opener.open(site, it, show)
                }
            },
            address = { it.publicAddress(site.profile) },
            onVisit = { address ->
                if (nav.isTop(owner)) {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)).addCategory(Intent.CATEGORY_BROWSABLE))
                    } catch (_: ActivityNotFoundException) {
                        model.message(R.string.home_no_browser)
                    } catch (_: SecurityException) {
                        model.message(R.string.home_no_browser)
                    }
                }
            },
            onReserved = { reserved(it.path) },
            onDelete = { post ->
                if (!reserved(post.path)) {
                    opener.clear()
                    model.delete(post) { container.postReader.open(site, post.path, post.blobId) }
                }
            },
            onResolve = { row, choice ->
                if (nav.isTop(owner)) {
                    opener.clear()
                    model.resolve(row, choice) { current, image -> container.postReader.image(current, image) }
                }
            },
            today = container.clock().toLocalDate(),
            onOutboxTap = { row -> edit(row.id) },
            onOutboxAction = { row ->
                when (row.action) {
                    // Like every other entry of a row, these two do nothing while a call holds it: a second input can
                    // reach the drawn control before the frame that disables it.
                    RowAction.Read -> if (nav.isTop(owner) && row.id in container.outbox.posts.value) {
                        nav.go(Route.ReadPost(row.id))
                    }
                    RowAction.Fix -> if (!model.isWorking(row.id) && nav.isTop(owner)) {
                        val issue = row.repair
                        if (issue != null) {
                            if (current(issue)) nav.go(Route.PostAccess(generation(), issue, issue.reason == Attention.NoFilter))
                        } else if (row.reason != Attention.NoFilter) nav.go(Route.Repair)
                        else if (model.needsDownload(row.id)) download(row.id)
                    }
                    RowAction.CheckFolder -> if (!model.isWorking(row.id) && nav.isTop(owner)) {
                        row.repair?.takeIf(::current)?.let { nav.go(Route.Folders(recheck = it)) }
                    }
                    RowAction.Settings -> if (!model.isWorking(row.id) && nav.isTop(owner)) nav.go(Route.Settings)
                    RowAction.Author -> model.openAuthor(row.id)
                    RowAction.AllowPhotos, RowAction.PhotoLogin -> if (nav.isTop(owner)) model.askForPhotos(row)
                    RowAction.Retry -> model.retry(row.id, row.reason, row.repair)
                    RowAction.SendAgain -> model.sendAgain(row.id)
                    RowAction.Edit -> edit(row.id)
                    RowAction.SavePhoto -> if (nav.isTop(owner)) savePhoto(row)
                    RowAction.Resolve, null -> Unit // Home asks for a decision first.
                }
            },
            onOutboxEdit = { edit(it) },
            onOutboxDiscard = model::discard,
            onAuthorSave = model::saveAuthor,
            onAuthorDismiss = model::dismissAuthor,
            onUndo = undo,
            preview = { photo, modifier -> HomePhoto(container.photoInputs::homePreview, photo, modifier) },
            postPreview = { post, modifier, visible ->
                key(generation()) {
                    HomePostPhoto(post, modifier, started && visible && unmetered) { download ->
                        container.cardPreview(site, post, download)
                    }
                }
            },
            postNotice = {
                if (opener.notice == null) {
                    ActionMessage(state, edit = { id, expected ->
                        if (nav.isTop(owner)) edit(id, expected)
                    }) { model.message(null) }
                }
                opener.notice?.let { notice ->
                    OpenMessage(notice, opener::clear) {
                        if (notice == OpenNotice.Changed) {
                            opener.clear()
                            model.refresh()
                        } else opener.retry(site, show)
                    }
                }
            },
        )
        BackHandler(enabled = opener.notice != null, onBack = opener::clear)
    }
}

@Composable
private fun SettingsRoute(container: AppContainer, nav: NavState, owner: ViewModelStoreOwner) {
    val process = (LocalContext.current.applicationContext as WpisnikApp).processScope
    val model = viewModel {
        SettingsViewModel(
            container.prefs, container.siteStore, container.hostKeys, container.settingsStorage, { container.outboxActions.retryCured() },
            process, container::siteName,
        )
    }
    LaunchedEffect(nav, owner, model) {
        if (nav.consumeReturn(owner)) model.reload()
    }
    val siteUnavailable by model.siteUnavailable.collectAsState()
    LaunchedEffect(nav, owner, siteUnavailable) {
        if (siteUnavailable && nav.isTop(owner)) nav.replaceAll(Route.AddSite)
    }
    val state by model.state.collectAsState()
    SettingsScreen(
        state = state ?: return,
        onSavedCopies = savedCopiesAction(container, nav, owner),
        onBack = { if (nav.isTop(owner)) nav.back() },
        onSignIn = { if (nav.isTop(owner)) nav.go(Route.Repair) },
        onFolders = { if (nav.isTop(owner)) nav.go(Route.Folders()) },
        onTrustNewKey = { model.trustNewKey(it) },
        onToggleStartFormatted = model::toggleStartFormatted,
        onLanguage = model::setDefaultLanguage,
        onOpenAuthor = model::openAuthor,
        onCancelAuthor = model::cancelAuthor,
        onSaveAuthor = model::saveAuthor,
        onToggleDynamicColor = model::toggleDynamicColor,
        onPhotoSize = model::setPhotoSize,
        onForgetPhotos = model::forgetPhotos,
    )
}

@Composable
private fun savedCopiesAction(
    container: AppContainer, nav: NavState, owner: ViewModelStoreOwner, available: () -> Boolean = { true },
): (() -> Unit)? {
    val copies by container.outbox.posts.collectAsState()
    if (copies.values.none { it.savedAt != null }) return null
    return { if (nav.isTop(owner) && available()) nav.go(Route.SavedCopies) }
}

@Composable
private fun SetupRoute(
    container: AppContainer, nav: NavState, owner: ViewModelStoreOwner, repair: Boolean, download: Route.Download? = null,
    child: Route.Child? = null, access: Route.PostAccess? = null,
) {
    val reuseSite = download != null || access?.reuse == true
    val repairSite = if (repair) {
        val stored by produceState<Site?>(null, container, owner) {
            val site = withContext(Dispatchers.IO) { container.siteStore.load() }
            when {
                site == null && nav.isTop(owner) -> nav.replaceAll(Route.AddSite)
                access != null && (site?.generation != access.generation ||
                    site.repository != access.issue.destination.address ||
                    (site.branch ?: site.resolvedBranch) != access.issue.destination.branch) -> {
                    if (nav.isTop(owner)) nav.replaceAll(Route.Home)
                }
                download != null && (site?.generation != download.generation ||
                    site.repository != download.destination.address ||
                    (site.branch ?: site.resolvedBranch) != download.destination.branch) -> {
                    if (nav.isTop(owner)) nav.replaceAll(Route.Home)
                }
                else -> value = site
            }
        }
        stored ?: return
    } else null

    // Work of the process: a cure started at an adoption outlives this entry, which the adoption replaces.
    val app = LocalContext.current.applicationContext as WpisnikApp
    val process = app.processScope
    val model = viewModel {
        AddSiteViewModel(
            needsLocalAccess = app::needsLocalAccess,
            credentials = container.credentials,
            hostKeys = container.hostKeys,
            setup = container::siteSetup,
            onReady = { ready ->
                when {
                    !nav.isTop(owner) -> process.launch(Dispatchers.IO) { container.siteStore.discardStaged(ready) }
                    child == null -> nav.go(Route.Folders(ready))
                    else -> {
                        child.connected(ready)
                        nav.back()
                    }
                }
            },
            child = child?.request,
            repairSite = repairSite,
            reuseAccess = reuseSite || child?.request?.reuse == true,
            repaired = { ready, base ->
                val adopted = nav.isTop(owner) && withContext(Dispatchers.IO) {
                    val stored = if (reuseSite) {
                        container.siteStore.adoptDownload(checkNotNull(repairSite), ready) { isActive }
                    } else container.siteStore.update {
                        // The store lock can outlive a Back press. Recheck at the adoption boundary.
                        if (isActive && it.generation == base && it.address == repairSite?.address &&
                            it.branch == repairSite?.branch && it.credentialId == repairSite?.credentialId) {
                            it.movedTo(ready.address.url)
                                .copy(generation = ready.generation, resolvedBranch = ready.branch, credentialId = ready.credentialId)
                        } else null
                    }
                    // Only retry the cause this repair can clear.
                    // Handed to the process as soon as the adoption is stored (not in the transform, which can run twice),
                    // so a Back that clears this entry before the return cannot lose it.
                    if (stored) process.launch {
                        val destination = Destination(checkNotNull(repairSite).repository, ready.branch)
                        if (access != null) {
                            val saved = container.siteStore.load() ?: return@launch
                            if (saved.generation != ready.generation) return@launch
                            container.outboxActions.retryAfterRepair(access.issue, saved)
                        }
                        // A site repair also covers ordinary posts at this destination.
                        // Other folder posts still need their own confirmation.
                        if (reuseSite) container.outboxActions.retryDownload(destination, download?.row)
                        else container.outboxActions.retryAccess(destination, moved = ready.address.url != repairSite.address)
                    }
                    stored
                }
                if (adopted && nav.isTop(owner)) nav.replaceAll(Route.Home)
                adopted
            },
        )
    }
    LaunchedEffect(nav, owner, model) {
        if (repair) model.reconcileHostKey(container.settingsStorage::awaitPending)
    }
    val state by model.state.collectAsState()
    val context = LocalContext.current
    val clipLabel = stringResource(R.string.app_name)
    LocalAccessPrompt(model.localAccess, child?.request?.remote?.url)
    AddSiteScreen(
        state = state,
        onSavedCopies = if (!repair && child == null) {
            savedCopiesAction(container, nav, owner) { model.state.value.busy == null }
        } else null,
        onBack = if (repair || child != null) ({ if (nav.isTop(owner)) nav.back() }) else null,
        onAddress = model::onAddress,
        onConnect = model::connect,
        onApproveDownload = model::approveDownload,
        onCancelDownload = model::cancelDownload,
        onTrust = model::trust,
        onCancelTrust = model::dismissTrust,
        onCopy = { text ->
            val clip = ClipData.newPlainText(clipLabel, text)
            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
        },
        onShare = { publicLine ->
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, publicLine)
            context.startActivity(Intent.createChooser(send, null))
        },
        onNewKey = model::newKey,
        onRetryKey = model::retryKey,
        onImportKey = model::importKey,
        onSignIn = {
            // Back from sign-in returns to Home without retrying the failed download.
            if (nav.isTop(owner) && model.state.value.canRepairAccess && nav.back()) {
                if (access != null) nav.go(access.copy(reuse = false))
                else if (child == null) nav.go(Route.Repair)
                else {
                    val request = child.request
                    nav.go(Route.Child(ChildRequest(request.parent, request.module, request.remote, false), child.connected))
                }
            }
        },
        onOpenSettings = { nav.go(Route.Settings) },
    )
    state.keyPrompt?.let { KeyImportDialog(it, model.keyImport, state.repair) }
}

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
        if (inspected || issue.root == null || site.repository != issue.destination.address ||
            (site.branch ?: site.resolvedBranch) != issue.destination.branch) return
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
        FolderRepositories(roots = ready.links, enabled = store.childFolders),
    )

    /** Blocking: the site record and the local repository, never the network. */
    private fun fromStore(): FoldersStart? {
        val site = container.siteStore.load() ?: return null
        val scan = try {
            container.openPublisher()?.use { scanFolders(it, site.profile) }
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
        if (!store.childFolders || check.value != null || leaving.get()) return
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
private fun FoldersRoute(container: AppContainer, nav: NavState, owner: ViewModelStoreOwner,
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

@Composable
internal fun ActionMessage(state: HomeState, edit: (String, Attention.Stale) -> Unit, close: () -> Unit) {
    val message = state.actionMessage ?: return
    val failure = state.failedCopy
    if (failure != null) {
        val current = state.outbox.any { row ->
            row.id == failure.id && row.reason == failure.conflict &&
                row.action == RowAction.Resolve && !row.deleting && row.id !in state.working
        }
        if (current) CopyQuestion(close, offline = message == R.string.home_copy_offline) {
            close()
            edit(failure.id, failure.conflict)
        }
        return
    }
    Snackbar(
        modifier = Modifier.padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite },
        actionOnNewLine = LocalDensity.current.fontScale > 1.3f,
        action = {
            TextButton(
                onClick = close,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.inversePrimary),
            ) { Text(stringResource(R.string.new_post_close)) }
        },
    ) { Text(stringResource(message)) }
}

@Composable
internal fun OpenMessage(notice: OpenNotice, close: () -> Unit, retry: () -> Unit) {
    val message = when (notice) {
        OpenNotice.Reading -> R.string.home_open_reading
        OpenNotice.Unavailable -> R.string.home_open_failed
        OpenNotice.Changed -> R.string.home_open_changed
        OpenNotice.Pending -> R.string.home_open_pending
    }
    val action = when (notice) {
        OpenNotice.Reading -> R.string.setup_cancel
        OpenNotice.Pending -> R.string.new_post_close
        OpenNotice.Changed -> R.string.home_refresh_posts
        OpenNotice.Unavailable -> R.string.home_retry
    }
    val dismiss = notice == OpenNotice.Reading || notice == OpenNotice.Pending
    Snackbar(
        modifier = Modifier.padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite },
        // Refresh and Close together can leave only one letter per line on a narrow phone.
        actionOnNewLine = notice == OpenNotice.Changed || LocalDensity.current.fontScale > 1.3f,
        dismissAction = if (dismiss) null else ({
            IconButton(onClick = close) {
                Icon(WpisnikIcons.Close, stringResource(R.string.new_post_close))
            }
        }),
        action = {
            TextButton(
                onClick = if (dismiss) close else retry,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.inversePrimary),
            ) { Text(stringResource(action)) }
        },
    ) { Text(stringResource(message)) }
}

/**
 * One composer entry (E.2). The composer is built once the tags used before are in memory, as Home waits for its site
 * and cache, so its first suggestion already has them. Back and Close only ask the composer to close; the entry leaves
 * once the composer says it is closed (after a confirmed save, a discard, a queued Send, or a draft that could not be
 * opened), and only while it is on top. Going to the background saves the newest edits.
 */
@Composable
private fun ComposerRoute(
    container: AppContainer, nav: NavState, owner: ViewModelStoreOwner, route: Route.Composer, picker: PhotoPicker,
    inbox: ShareInbox, incoming: ShareInbox.Result?,
) {
    val id = route.id
    val entry = viewModel { EditorEntry(container, id, route.revision) }
    val source = entry.source
    if (source == null) {
        val back = { if (nav.isTop(owner) && !nav.back()) nav.replaceAll(Route.Home) }
        BackHandler(onBack = back)
        if (entry.failed) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            OpenMessage(OpenNotice.Unavailable, back, entry::load)
        }
        return
    }
    var accepted by rememberSaveable { mutableStateOf(false) }
    val ahead = source.ahead
    if (!accepted && ahead.isNotEmpty()) {
        AheadQuestion(ahead, {
            if (nav.isTop(owner) && !nav.back()) nav.replaceAll(Route.Home)
        }, { accepted = true })
        return
    }
    val model = viewModel {
        ComposerViewModel(
            outbox = source.outbox,
            site = container.siteStore::load,
            saveAuthor = container::saveAuthor,
            cure = container.outboxActions::retryCured,
            usedTags = { source.tags },
            defaultLanguage = container.prefs.defaultLanguage.value,
            id = id,
            photoConflict = route.photoConflict,
            timeRemoved = route.timeRemoved,
            restoredTime = route.restoredTime,
            startFormatted = container.prefs.startFormatted.value,
        )
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { model.rememberSelection() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.restoreSelection() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { if (nav.isTop(owner)) model.onBackground() }
    val state by model.state.collectAsState()
    HandlePhotoResult(model, state, picker, container.photoInputs)
    if (state.folderWarning.isNotEmpty()) {
        AheadQuestion(state.folderWarning, { model.answerFolderWarning(false) }, {
            if (nav.isTop(owner)) model.answerFolderWarning(true)
        }, choosing = true)
    }
    var confirmingClose by rememberSaveable { mutableStateOf(false) }
    var sharedDraft by rememberSaveable { mutableStateOf<String?>(null) }
    fun close(next: ShareInbox.Result? = null) {
        if (!nav.isTop(owner)) return
        if (next != null) {
            inbox.consume(next)
            entry.nextDraft = next.draftId
        }
        model.close()
    }
    fun askToClose(next: ShareInbox.Result? = null) {
        val current = model.state.value
        if (current.busy != null || current.closed) return
        if (current.dueAt == null) close(next)
        else {
            sharedDraft = next?.draftId
            confirmingClose = true
        }
    }
    BackHandler { askToClose() }
    if (confirmingClose && !state.closed) {
        val stay = { confirmingClose = false }
        RemoveTimeQuestion(stay) {
            stay()
            close(incoming?.takeIf { it.draftId == sharedDraft })
        }
    }
    LaunchedEffect(nav, owner) {
        if (nav.consumeReturn(owner)) model.reloadFolders()
    }
    LaunchedEffect(nav, owner, state.closed) {
        if (state.closed && nav.isTop(owner)) {
            val next = entry.nextDraft
            if (!nav.back()) nav.replaceAll(Route.Home)
            if (next != null) nav.go(Route.Composer(next))
        }
    }
    // Save the current post through the same writer and failure UI as Close. The incoming draft is
    // independent, so either choice leaves it accessible from Home.
    if (!confirmingClose && incoming != null && state.loaded && !state.closed && state.busy == null && !state.importing &&
        state.author == null && state.picker == null && !picker.state.waiting && entry.nextDraft == null) {
        if (incoming.draftId == id) {
            LaunchedEffect(incoming) { inbox.consume(incoming) }
        } else {
            SharePrompt(
                keep = { inbox.consume(incoming) },
                open = { askToClose(incoming) },
            )
        }
    }
    ComposerScreen(
        state = state,
        text = model.text,
        title = model.title,
        description = model.description,
        gate = model.gate,
        frozen = model::frozenNow,
        onClose = { askToClose() },
        onFolder = model::chooseFolder,
        onLanguage = model::chooseLanguage,
        onDraft = model::chooseDraft,
        onTime = model::chooseTime,
        onToggleFormatting = model::toggleFormatting,
        onFormat = model::format,
        onToggleFields = model::toggleFields,
        onSuggestion = model::takeSuggestion,
        onSend = model::send,
        onAuthorSave = model::saveAuthorAndSend,
        onAuthorDismiss = model::dismissAuthor,
        onMessageShown = model::messageShown,
        onRetrySave = model::retrySave,
        photoActions = PhotoActions(
            choose = model::preparePicker,
            describe = model::describePhoto,
            place = model::placePhoto,
            remove = model::removePhoto,
            describeOriginal = model::describeOriginal,
            placeOriginal = model::placeOriginal,
            removeOriginal = model::removeOriginal,
            returnPhoto = model::returnPhoto,
            undo = model::undoRemoval,
            forget = model::forgetRemoval,
            dismiss = model::dismissPhotoIssue,
            folders = {
                if (nav.isTop(owner)) {
                    model.onBackground()
                    nav.go(Route.Folders())
                }
            },
        ),
        preview = { photo, modifier -> LocalPhoto(container.photoInputs, photo, modifier) },
        originalPreview = { index -> remember(entry, index) { entry.image(index) }.collectAsState().value },
    )
}

private fun routeName(route: Route): String = when (route) {
    Route.AddSite -> "AddSite"
    is Route.Child -> "Child"
    Route.Repair -> "Repair"
    is Route.Download -> "Download"
    is Route.PostAccess -> "Repair"
    Route.Home -> "Home"
    is Route.Folders -> "Folders"
    is Route.Composer -> "Composer"
    Route.Settings -> "Settings"
    Route.SavedCopies -> "SavedCopies"
    is Route.ReadPost -> "ReadPost"
}
