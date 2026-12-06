package pl.rycerz.wpisnik.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
)

class HomeViewModel(
    private val profile: () -> SiteProfile?,
    private val cache: PostCache,
    private val hostKeys: HostKeyStore,
    private val open: () -> Publisher?,
    siteName: String,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val mutableState = MutableStateFlow(HomeState(siteName, emptyList()))
    val state: StateFlow<HomeState> = mutableState.asStateFlow()
    private var allPosts = emptyList<PostMeta>()
    private var allPostsChange = -1L // The cache change allPosts came from.
    private var searchJob: Job? = null

    // Serialize writes to this generation's cache. A return during sync still queues one reload.
    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)

    // The newest cache change whose rows for the current query are in the state. Only the collector below publishes cached rows.
    private val shown = MutableStateFlow(-1L)

    init {
        viewModelScope.launch {
            for (request in refreshRequests) refreshOnce()
        }
        viewModelScope.launch {
            // Other writers share this cache. Each new snapshot, the first included, reaches the list and an active search.
            cache.changes.collect { change -> showPosts(withContext(io) { cache.posts() }, change) }
        }
        refresh()
    }

    fun refresh() {
        refreshRequests.trySend(Unit)
    }

    fun reload() = refresh()

    fun openSearch() {
        mutableState.update { current ->
            if (current.searching) current
            else current.copy(searching = true, searchSessionId = UUID.randomUUID().toString())
        }
    }

    fun closeSearch() {
        searchJob?.cancel()
        mutableState.update { it.copy(searching = false, query = "", posts = allPosts, searchSessionId = "") }
        committed(allPostsChange)
    }

    fun onQuery(text: String) {
        if (!state.value.searching) return
        mutableState.update { it.copy(query = text) }
        filterCurrentPosts()
    }

    private fun filterCurrentPosts() {
        searchJob?.cancel()
        val snapshot = state.value
        val change = allPostsChange
        if (!snapshot.searching || snapshot.query.isBlank()) {
            mutableState.update { it.copy(posts = allPosts) }
            committed(change)
        } else {
            searchJob = viewModelScope.launch {
                val matches = withContext(io) { cache.search(snapshot.query) }
                mutableState.update { it.copy(posts = matches) }
                committed(change)
            }
        }
    }

    private fun committed(change: Long) {
        shown.update { maxOf(it, change) }
    }

    private suspend fun showPosts(posts: List<PostMeta>, change: Long) = withContext(Dispatchers.Main.immediate) {
        allPosts = posts
        allPostsChange = change
        filterCurrentPosts()
    }

    // Local rows reach the screen before any network: wait until the state holds the current query's rows of the cache's
    // current snapshot.
    private suspend fun awaitShown() {
        val change = cache.changes.value
        shown.first { it >= change }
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
