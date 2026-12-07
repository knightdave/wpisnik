package pl.rycerz.wpisnik.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.time.delay
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.data.CredentialsUnreadable
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.PostMeta
import pl.rycerz.wpisnik.data.redirectHost
import pl.rycerz.wpisnik.outbox.OutboxActions
import pl.rycerz.wpisnik.outbox.OutboxItem
import pl.rycerz.wpisnik.outbox.OutboxState

private val PROJECTION = CoroutineName("HomeProjection")

sealed interface HomeProblem {
    data class KeyChanged(val pinned: HostKeyOffer?, val offered: HostKeyOffer) : HomeProblem
    data object ServerNotTrusted : HomeProblem
    data object KeyUnreadable : HomeProblem
    data object SignInRefused : HomeProblem
    data class Redirected(val host: String?) : HomeProblem
    data object Failed : HomeProblem
}

data class HomeState(
    val siteName: String,
    val posts: List<PostMeta>,
    val searching: Boolean = false,
    val query: String = "",
    val refreshing: Boolean = false,
    val problem: HomeProblem? = null,
    val searchSessionId: String = "",
    val outbox: List<OnPhoneRow> = emptyList(),
    val unreadable: Int = 0,
    val online: Boolean = true,
)

class HomeViewModel(
    private val profile: () -> SiteProfile?,
    private val cache: PostCache,
    private val hostKeys: HostKeyStore,
    private val open: () -> Publisher?,
    siteName: String,
    private val actions: OutboxActions,
    private val online: StateFlow<Boolean>,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val mutableState = MutableStateFlow(HomeState(siteName, emptyList()))
    val state: StateFlow<HomeState> = mutableState.asStateFlow()
    private var allPosts = emptyList<PostMeta>()
    private var allPostsChange = -1L // The cache change allPosts came from.
    @Volatile private var queryChanges = 0L // Search text changes and closes. Written on the main thread.
    private var searchJob: Job? = null

    // Serialize writes to this generation's cache. A return during sync still queues one reload.
    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)

    // The rows in the state: the cache change they came from and the query changes they were filtered for, kept apart so
    // that neither can stand in for the other. Only the collector below publishes cached rows.
    private val shown = MutableStateFlow(-1L to -1L)

    /** What a projection maps: the latest value collected from each source ([keyChanges] only marks a new one). */
    private data class Inputs(
        val items: List<OutboxItem>, val unreadable: Int, val online: Boolean, val problem: HomeProblem?, val keyChanges: Long,
    )

    // One projection of the outbox at a time, in order; requests made while one runs conflate into the next. The inputs
    // and the timer for the nearest Undo deadline, which every projection replaces, are touched on the main thread only.
    private val projectRequests = Channel<Unit>(Channel.CONFLATED)
    private var inputs: Inputs? = null
    private var deadlineTimer: Job? = null

    init {
        viewModelScope.launch {
            for (request in refreshRequests) refreshOnce()
        }
        viewModelScope.launch {
            // Other writers share this cache. Each new snapshot, the first included, reaches the list and an active search.
            cache.changes.collect { change -> showPosts(withContext(io) { cache.posts() }, change) }
        }
        viewModelScope.launch {
            for (request in projectRequests) inputs?.let { projectOnce(it) }
        }
        viewModelScope.launch {
            // Each new combination, the first included, is kept and asks for a projection. A projection maps only what
            // was collected here, never a value read again elsewhere, which might be one this collector skipped.
            val problem = state.map { it.problem }.distinctUntilChanged()
            combine(actions.items, actions.unreadable, online, problem, hostKeys.changes, ::Inputs).collect {
                inputs = it
                project()
            }
        }
        refresh()
    }

    fun refresh() {
        refreshRequests.trySend(Unit)
    }

    fun reload() = refresh()

    /** Projects the outbox at once: the clock may have run while no timer could fire (Decision 18). */
    fun onResume() = project()

    private fun project() {
        projectRequests.trySend(Unit)
    }

    // Maps the collected [inputs] off the main thread, where the elapsed clock and the host-key store's mismatch files
    // are read. Results are published in the order computed, so an older one never replaces a newer one.
    private suspend fun projectOnce(inputs: Inputs) {
        deadlineTimer?.cancel()
        val (rows, deadline) = withContext(io + PROJECTION) {
            val elapsed = actions.elapsed()
            val mismatch = { host: String, port: Int -> hostKeys.mismatch(host, port) != null }
            onPhoneRows(inputs.items, inputs.online, inputs.problem, mismatch, elapsed) to nearestDeadline(inputs.items, elapsed)
        }
        mutableState.update { it.copy(outbox = rows, unreadable = inputs.unreadable, online = inputs.online) }
        if (deadline != null) {
            deadlineTimer = viewModelScope.launch {
                awaitElapsed(deadline)
                project()
            }
        }
    }

    // Waits until the elapsed clock reaches [deadline], measured when armed: at once if it has passed during the
    // projection. The clock is read on the dispatcher the delay runs on, right before it, so time spent waiting for that
    // dispatcher is never waited again. The delay is cut to whole milliseconds, so the clock is read again after each
    // one. The clock is the system's monotonic clock, not a disk read.
    private suspend fun awaitElapsed(deadline: Long) {
        while (true) {
            val left = deadline - actions.elapsed()
            if (left <= 0) return
            delay(Duration.ofNanos(left))
        }
    }

    // The nearest Undo deadline still ahead of [elapsed]; the row of that item gains its tap and menu when it passes.
    private fun nearestDeadline(items: List<OutboxItem>, elapsed: Long): Long? = items
        .mapNotNull { (it.state as? OutboxState.Waiting)?.undoUntil }
        .filter { it - elapsed > 0 }
        .minOrNull()

    fun openSearch() {
        mutableState.update { current ->
            if (current.searching) current
            else current.copy(searching = true, searchSessionId = UUID.randomUUID().toString())
        }
    }

    fun closeSearch() {
        searchJob?.cancel()
        queryChanges++
        mutableState.update { it.copy(searching = false, query = "", posts = allPosts, searchSessionId = "") }
        committed(allPostsChange, queryChanges)
    }

    fun onQuery(text: String) {
        if (!state.value.searching) return
        queryChanges++
        mutableState.update { it.copy(query = text) }
        filterCurrentPosts()
    }

    // A filter replaced by a newer one is cancelled before it commits; the newer one commits.
    private fun filterCurrentPosts() {
        searchJob?.cancel()
        val snapshot = state.value
        val change = allPostsChange
        val queries = queryChanges
        if (!snapshot.searching || snapshot.query.isBlank()) {
            mutableState.update { it.copy(posts = allPosts) }
            committed(change, queries)
        } else {
            searchJob = viewModelScope.launch {
                val matches = withContext(io) { cache.search(snapshot.query) }
                mutableState.update { it.copy(posts = matches) }
                committed(change, queries)
            }
        }
    }

    private fun committed(change: Long, queries: Long) {
        shown.update { (shownChange, shownQueries) -> maxOf(shownChange, change) to maxOf(shownQueries, queries) }
    }

    private suspend fun showPosts(posts: List<PostMeta>, change: Long) = withContext(Dispatchers.Main.immediate) {
        allPosts = posts
        allPostsChange = change
        filterCurrentPosts()
    }

    // Local rows for the current query reach the screen before the repository opens and before any network. The cache's
    // current change counts even before the collector has seen it, so a refresh's own local update is waited for too.
    private suspend fun awaitShown() {
        val change = cache.changes.value
        val queries = queryChanges
        shown.first { (shownChange, shownQueries) -> shownChange >= change && shownQueries >= queries }
    }

    private suspend fun refreshOnce() {
        mutableState.update { it.copy(refreshing = true) }
        try {
            val problem = withContext(io) {
                try {
                    awaitShown()
                    val publisher = open() ?: return@withContext state.value.problem
                    publisher.use { p ->
                        // A Home cleared while it waited for the repository leaves the cache alone.
                        currentCoroutineContext().ensureActive()
                        val current = profile() ?: return@withContext state.value.problem
                        cache.update(p, current)
                        awaitShown()
                        p.sync()
                        // The sync call may finish after this navigation entry has been discarded.
                        currentCoroutineContext().ensureActive()
                        profile()?.let { cache.update(p, it) }
                    }
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: GitError) {
                    problemFor(error)
                } catch (_: CredentialsUnreadable) {
                    HomeProblem.KeyUnreadable
                } catch (_: Throwable) {
                    HomeProblem.Failed
                }
            }
            mutableState.update { it.copy(problem = problem) }
        } finally {
            mutableState.update { it.copy(refreshing = false) }
        }
    }

    private fun problemFor(error: GitError): HomeProblem? = when (error) {
        is GitError.NoConnection -> null
        is GitError.HostKeyRejected -> when (val verdict = hostKeys.verdict(error.offer)) {
            is HostKeyStore.Verdict.Changed -> HomeProblem.KeyChanged(verdict.pinned, error.offer)
            HostKeyStore.Verdict.Unknown -> HomeProblem.ServerNotTrusted
            HostKeyStore.Verdict.Trusted -> HomeProblem.Failed
        }
        is GitError.AuthRefused -> HomeProblem.SignInRefused
        is GitError.Redirected -> HomeProblem.Redirected(redirectHost(error.target))
        is GitError.NoSuchRepository, is GitError.NoFilter, is GitError.NotLocal,
        is GitError.PushRefused, is GitError.Unexpected -> HomeProblem.Failed
    }
}
