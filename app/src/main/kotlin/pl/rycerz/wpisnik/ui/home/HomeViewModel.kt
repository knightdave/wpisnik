package pl.rycerz.wpisnik.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Deferred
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
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.data.CredentialsUnreadable
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.PostMeta
import pl.rycerz.wpisnik.data.redirectHost
import pl.rycerz.wpisnik.outbox.Attention
import pl.rycerz.wpisnik.outbox.EditResult
import pl.rycerz.wpisnik.outbox.OutboxActions
import pl.rycerz.wpisnik.outbox.OutboxItem
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.outbox.eachCured
import pl.rycerz.wpisnik.outbox.forEachThenThrow
import pl.rycerz.wpisnik.ui.composer.AuthorAsk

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
    val working: Set<String> = emptySet(),   // the rows whose call runs: their action shows a ring, nothing on them takes a press
    val author: AuthorAsk? = null,           // the author dialog on Home, asked for by a row's action Author
)

class HomeViewModel(
    private val profile: () -> SiteProfile?,
    private val cache: PostCache,
    private val hostKeys: HostKeyStore,
    private val open: () -> Publisher?,
    siteName: String,
    private val actions: OutboxActions,
    private val online: StateFlow<Boolean>,
    // Hands the site's author to the application's settings queue and returns its answer to wait for. Called on the
    // main thread, in the Save handler, so the write takes its place in the queue at the tap.
    private val saveAuthor: (Identity) -> Deferred<Boolean>,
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

    // The card's calls (E.3). Each runs off the main thread. A call reserves every item it acts on when it is asked for
    // and releases each on that item's own answer, or when the call's job ends, however it ends (cancelled before it
    // started included); a call for an item another call holds is not started. The store rechecks every call, so an
    // answer that changed nothing simply leaves the row showing the item's current state. Nothing here catches what the
    // store or the scheduler throws: their expected failures are the answers of the single calls, and an unexpected
    // error is not hidden.

    /** True while a call holds the item [id]: its row takes no press. */
    fun isWorking(id: String): Boolean = synchronized(reserved) { id in reserved }

    /**
     * Opens the item [id] for editing: `OutboxActions.edit` decides, and only its answer Opened calls [open] with the id,
     * on the main thread. Every other answer opens nothing.
     */
    fun edit(id: String, open: (String) -> Unit) = call(id) {
        if (withContext(io) { actions.edit(id) } is EditResult.Opened) open(id)
    }

    /**
     * Retry acts on the cause [shown] on the row of [id], not on one post: that item and every item whose reason equals it
     * (the same kind and the same data) are retried one by one, each released on its own answer. The store clears an item
     * only while its reason still equals [shown], so a cause that changed after the row was drawn stays. An item another
     * call holds is left to that call, and nothing starts while [id] itself is held. Clearing the model starts no further
     * retry; an unexpected error in one item does not keep the others from theirs, and is thrown after them.
     */
    fun retry(id: String, shown: Attention?) {
        if (shown == null) return
        val owner = Any()
        val taken = reserve(actions.items.value.filter { it.id == id || reasonOf(it) == shown }.map { it.id }, owner, id)
        if (taken.isEmpty()) return
        holdUntilDone(taken, owner, viewModelScope.launch {
            withContext(io) {
                taken.forEachThenThrow { each ->
                    ensureActive()
                    try {
                        actions.retry(each, shown)
                    } finally {
                        release(listOf(each), owner)
                    }
                }
            }
        })
    }

    fun sendAgain(id: String) = call(id) { withContext(io) { actions.sendAgain(id) } }

    /** Asked and confirmed on the screen; the store refuses an item a run holds, and then nothing changes. */
    fun discard(id: String) = call(id) { withContext(io) { actions.discard(id) } }

    /** The author dialog for the row [id]'s action Author; one ask at a time. */
    fun openAuthor(id: String) {
        if (state.value.author != null || isWorking(id)) return
        authorRow = id
        mutableState.update { it.copy(author = AuthorAsk(nextEditId++, saving = false, failed = false)) }
    }

    /**
     * Saves the author typed in the ask [editId], as Settings does: it is handed to [saveAuthor] at once, in this
     * handler, so the write lands in the order the user made it, also when the dialog is dismissed or the model is
     * cleared before the answer; the answer is false when the author was not stored. A failure keeps the dialog, which
     * keeps what was typed (it is keyed by the edit id). Once the author is stored the dialog closes and the items it
     * may have cured are retried, each reserved like a Retry's. The asking row works until the write answers. An answer
     * for an ask that was dismissed changes no dialog.
     */
    fun saveAuthor(editId: Long, name: String, email: String) {
        val author = Identity(name.trim(), email.trim())
        val ask = state.value.author ?: return
        val row = authorRow ?: return
        if (ask.editId != editId || ask.saving || author.name.isBlank() || '@' !in author.email) return
        val owner = Any()
        if (reserve(listOf(row), owner, row).isEmpty()) return
        mutableState.update { it.copy(author = ask.copy(saving = true, failed = false)) }
        val written = saveAuthor(author)
        holdUntilDone(listOf(row), owner, viewModelScope.launch {
            val saved = written.await()
            release(listOf(row), owner)
            if (!saved) {
                mutableState.update {
                    if (it.author?.editId == editId) it.copy(author = ask.copy(saving = false, failed = true)) else it
                }
                return@launch
            }
            mutableState.update { if (it.author?.editId == editId) it.copy(author = null) else it }
            withContext(io) {
                actions.eachCured { id, reason ->
                    ensureActive()
                    val each = Any()
                    if (reserve(listOf(id), each, id).isNotEmpty()) {
                        try {
                            actions.retry(id, reason)
                        } finally {
                            release(listOf(id), each)
                        }
                    }
                }
            }
        })
    }

    /** Cancel, Back or a tap outside: always closes the ask [editId], also while it saves. */
    fun dismissAuthor(editId: Long) {
        mutableState.update { if (it.author?.editId == editId) it.copy(author = null) else it }
    }

    private var nextEditId = 0L
    private var authorRow: String? = null

    private fun reasonOf(item: OutboxItem): Attention? = (item.state as? OutboxState.NeedsAttention)?.reason

    // The items the card's calls hold, each with the call that holds it, so that a late release never frees another
    // call's hold. Reserved on the main thread (the cure reserves on io), released wherever an answer or a job ends:
    // under its own lock. The state's working set is published under the same lock, so in the order of the changes.
    private val reserved = HashMap<String, Any>()

    /** Reserves for [owner] the ones of [ids] no call holds, and returns them in order; none while [required] is held. */
    private fun reserve(ids: List<String>, owner: Any, required: String): List<String> = synchronized(reserved) {
        if (required in reserved) return emptyList()
        val taken = ids.filter { it !in reserved }
        for (id in taken) reserved[id] = owner
        if (taken.isNotEmpty()) publishWorking()
        taken
    }

    /** Releases the ones of [ids] that [owner] still holds. */
    private fun release(ids: List<String>, owner: Any) = synchronized(reserved) {
        val mine = ids.filter { reserved[it] === owner }
        for (id in mine) reserved.remove(id)
        if (mine.isNotEmpty()) publishWorking()
    }

    // Under the lock of [reserved].
    private fun publishWorking() {
        val working = reserved.keys.toSet()
        mutableState.update { it.copy(working = working) }
    }

    /** Whatever [owner] still holds of [ids] is released when [job] ends, also when it was cancelled before it started. */
    private fun holdUntilDone(ids: List<String>, owner: Any, job: Job) {
        job.invokeOnCompletion { release(ids, owner) }
    }

    /** Runs [body] for the row [id] unless a call holds it; the row works until [body]'s job ends, however it ends. */
    private fun call(id: String, body: suspend () -> Unit) {
        val owner = Any()
        if (reserve(listOf(id), owner, id).isEmpty()) return
        holdUntilDone(listOf(id), owner, viewModelScope.launch { body() })
    }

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
