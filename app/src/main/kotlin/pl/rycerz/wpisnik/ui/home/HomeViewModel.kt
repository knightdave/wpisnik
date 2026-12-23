package pl.rycerz.wpisnik.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.time.delay
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.GitTransfer
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.git.HostKeyOffer
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.git.Publisher
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.git.SyncResult
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.data.CredentialsUnreadable
import pl.rycerz.wpisnik.data.HostKeyStore
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.PostMeta
import pl.rycerz.wpisnik.data.PostChanged
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.RebuildWork
import pl.rycerz.wpisnik.outbox.SendOutcome
import pl.rycerz.wpisnik.data.failedLocally
import pl.rycerz.wpisnik.data.isTlsHandshakeFailure
import pl.rycerz.wpisnik.data.redirectHost
import pl.rycerz.wpisnik.data.ChildChanged
import pl.rycerz.wpisnik.data.syncSaved
import pl.rycerz.wpisnik.outbox.Attention
import pl.rycerz.wpisnik.outbox.Destination
import pl.rycerz.wpisnik.outbox.EditResult
import pl.rycerz.wpisnik.outbox.FolderRepair
import pl.rycerz.wpisnik.outbox.OutboxActions
import pl.rycerz.wpisnik.outbox.OutboxItem
import pl.rycerz.wpisnik.outbox.OutboxState
import pl.rycerz.wpisnik.outbox.SentEntry
import pl.rycerz.wpisnik.outbox.eachCured
import pl.rycerz.wpisnik.outbox.forEachThenThrow
import pl.rycerz.wpisnik.ui.LocalAccess
import pl.rycerz.wpisnik.ui.composer.AuthorAsk

private val PROJECTION = CoroutineName("HomeProjection")

sealed interface HomeProblem {
    data class KeyChanged(val pinned: HostKeyOffer?, val offered: HostKeyOffer) : HomeProblem
    data object ServerNotTrusted : HomeProblem
    data object KeyUnreadable : HomeProblem
    data object SignInRefused : HomeProblem
    data object SecureConnectionFailed : HomeProblem
    data object NoFilter : HomeProblem
    data object CheckFolder : HomeProblem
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
    val undo: UndoOffer? = null,             // the Undo bar (E.4), while the newest post sent is inside its Undo period
    val actionMessage: Int? = null,
    val failedCopy: CopyFailure? = null,
    val sentPaths: Set<String> = emptySet(), // the site rows marked Sent: delivered from this phone to this site in the last day
)

/** The Undo Home offers for the item [id] until [until], its Undo deadline on `OutboxActions.elapsed()`. */
data class UndoOffer(val id: String, val until: Long, val deleting: Boolean = false, val scheduled: Boolean = false)

data class CopyFailure(val id: String, val conflict: Attention.Stale)

enum class Resolution { KeepAsNew, DropMine, Overwrite }

// Saving the author must not resume a destructive action. Ask the writer to choose Delete again.
private const val DELETE_AUTHOR = "author:delete"
private const val COPY_AUTHOR = "author:copy"

internal fun PostMeta.deleteKey() = "delete:$path"

class HomeViewModel(
    private val profile: () -> SiteProfile?,
    private val cache: PostCache,
    private val hostKeys: HostKeyStore,
    private val open: () -> Publisher?,
    siteName: String,
    private val actions: OutboxActions,
    private val online: StateFlow<Boolean>,
    private val destination: Destination?, // the site's repository and branch; null: no row is marked Sent
    // Hands the site's author to the application's settings queue and returns its answer to wait for. Called on the
    // main thread, in the Save handler, so the write takes its place in the queue at the tap.
    private val saveAuthor: (Identity) -> Deferred<Boolean>,
    private val now: () -> Long = System::currentTimeMillis, // the wall clock the sent history's entries are on
    private val undoPost: (String) -> PostDraft? = actions::undo, // blocking: the store's Undo (E.4)
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val needsLocalAccess: () -> Boolean = { false },
    private val recover: () -> Unit = {},
    private val prepareRebuild: (SyncResult) -> RebuildWork? = { null },
    private val address: String? = destination?.address, // where the site connects, after a move not its destination
) : ViewModel() {
    internal val localAccess = LocalAccess(needsLocalAccess)
    private val mutableState = MutableStateFlow(HomeState(siteName, emptyList()))
    val state: StateFlow<HomeState> = mutableState.asStateFlow()
    private var allPosts = emptyList<PostMeta>()
    private var allPostsChange = -1L // The cache change allPosts came from.
    @Volatile private var queryChanges = 0L // Search text changes and closes. Written on the main thread.
    private var searchJob: Job? = null

    // Serialize writes to this generation's cache. A return during sync still queues one reload.
    private val refreshRequests = Channel<Boolean>(Channel.CONFLATED)

    // The rows in the state: the cache change they came from and the query changes they were filtered for, kept apart so
    // that neither can stand in for the other. Only the collector below publishes cached rows.
    private val shown = MutableStateFlow(-1L to -1L)

    /** What a projection maps: the latest value collected from each source ([keyChanges] only marks a new one). */
    private data class Inputs(
        val items: List<OutboxItem>, val sent: List<SentEntry>, val unreadable: Int, val online: Boolean,
        val problem: HomeProblem?, val keyChanges: Long,
    )

    /**
     * What a projection publishes, and the moments the next one is due: the nearest Undo deadline on the elapsed clock and
     * the nearest scheduled time or Sent expiry on the wall clock. [undoSeq] is the store's sequence of the offered item.
     */
    private class Projection(
        val rows: List<OnPhoneRow>, val undo: UndoOffer?, val undoSeq: Long, val sentPaths: Set<String>, val deadline: Long?,
        val expiry: Long?,
    )

    // One projection of the outbox at a time, in order; requests made while one runs conflate into the next, and one
    // made before a projection starts (two timers due at the same moment) is served by it. The inputs and the timers for
    // the nearest Undo deadline and the nearest wall clock change, which every projection replaces, are touched on the main
    // thread only.
    private val projectRequests = Channel<Unit>(Channel.CONFLATED)
    private var inputs: Inputs? = null
    private var deadlineTimer: Job? = null
    private var expiryTimer: Job? = null

    // The offer in the state, its item's sequence and the timer that withdraws it at its deadline: armed when an offer is
    // published and kept, through the projections that follow, until another one is (main thread only). The Undo requests
    // that run, each with whether a newer offer was shown while it ran.
    private var timedOffer: UndoOffer? = null
    private var offeredSeq = -1L
    private var offerTimer: Job? = null
    private val undoRequests = mutableListOf<UndoRequest>()

    private class UndoRequest(val seq: Long) {
        var superseded = false
    }

    init {
        viewModelScope.launch {
            for (request in refreshRequests) refreshOnce(request)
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
            combine(combine(actions.items, actions.sent, ::Pair), actions.unreadable, online, problem, hostKeys.changes) {
                    (items, sent), unreadable, online, problem, keyChanges ->
                Inputs(items, sent, unreadable, online, problem, keyChanges)
            }.collect {
                inputs = it
                project()
            }
        }
        refresh()
    }

    fun refresh() {
        refreshRequests.trySend(false)
    }

    fun userRefresh() {
        if (!localAccess.before(address?.let(RemoteAddress::parse), ::afterGrant)) {
            refreshRequests.trySend(true)
        }
    }

    private fun afterGrant() {
        viewModelScope.launch {
            if (withContext(io) { profile() != null }) {
                refresh()
                recover()
            }
        }
    }

    fun reload(siteName: String = state.value.siteName) {
        mutableState.update { it.copy(siteName = siteName) }
        refresh()
    }

    /**
     * Projects the outbox at once: the clock may have run while no timer could fire (Decision 18). An offer whose deadline
     * has passed meanwhile goes first, without waiting for the projection.
     */
    fun onResume() {
        state.value.undo?.let { if (it.until - actions.elapsed() <= 0) withdraw(it) }
        project()
    }

    private fun project() {
        projectRequests.trySend(Unit)
    }

    // Maps the collected [inputs] off the main thread, where the two clocks and the host-key store's mismatch files are
    // read. Results are published in the order computed, so an older one never replaces a newer one. Time passing
    // changes three things without any emission (Decision 18): a row gains its tap and menu, the Undo offer ends, a Sent
    // mark ages out. Each projection arms one timer for the nearest Undo deadline and one for the nearest Sent expiry,
    // and the projection they ask for maps the same inputs again; nothing is written. The offer has its own timer (see
    // [offerShown]), and the clock was read before the rows were mapped: the offer is checked against it again when it
    // is published, so one whose deadline passed meanwhile is never shown.
    private suspend fun projectOnce(inputs: Inputs) {
        // A request already waiting was made before this projection reads the inputs and the clocks: it serves that one.
        projectRequests.tryReceive()
        deadlineTimer?.cancel()
        expiryTimer?.cancel()
        val projection = withContext(io + PROJECTION) {
            val elapsed = actions.elapsed()
            val wall = now()
            val mismatch = { host: String, port: Int -> hostKeys.mismatch(host, port) != null }
            val marked = sentHere(inputs.sent, wall)
            val offered = offeredItem(inputs.items, elapsed)
            val rows = onPhoneRows(inputs.items, inputs.online, inputs.problem, mismatch, elapsed, wall, address,
                actions.repairedAccess())
            val due = rows.mapNotNull { it.dueAt?.toInstant()?.toEpochMilli() }.filter { it > wall }.minOrNull()
            Projection(
                rows = rows,
                undo = offered?.let { (item, until) ->
                    UndoOffer(item.id, until, deleting = item.queued?.deleting == true, scheduled = item.queued?.dueAt != null)
                },
                undoSeq = offered?.first?.seq ?: -1L,
                sentPaths = marked.mapTo(HashSet()) { it.path },
                deadline = nearestDeadline(inputs.items, elapsed),
                expiry = listOfNotNull(due, marked.minOfOrNull { it.expiresAt() }).minOrNull(),
            )
        }
        val offer = projection.undo?.takeIf { it.until - actions.elapsed() > 0 }
        mutableState.update {
            it.copy(outbox = projection.rows, unreadable = inputs.unreadable, online = inputs.online, undo = offer,
                sentPaths = projection.sentPaths)
        }
        offerShown(offer, projection.undoSeq)
        projection.deadline?.let { deadline ->
            deadlineTimer = viewModelScope.launch {
                awaitElapsed(deadline)
                project()
            }
        }
        projection.expiry?.let { expiry ->
            expiryTimer = viewModelScope.launch {
                awaitWall(expiry)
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

    // As [awaitElapsed], on the wall clock the sent history is kept on, in milliseconds: until it reaches [expiry].
    private suspend fun awaitWall(expiry: Long) {
        while (true) {
            val left = expiry - now()
            if (left <= 0) return
            delay(Duration.ofMillis(left))
        }
    }

    /**
     * The item the Undo offer (E.4) is for, with its deadline: in the store's order (the sequence, which queueing renews),
     * the newest item whose deadline is still ahead of [elapsed]. None after a process restart, where the store keeps no
     * deadline.
     */
    private fun offeredItem(items: List<OutboxItem>, elapsed: Long): Pair<OutboxItem, Long>? = items
        .mapNotNull { item ->
            (item.state as? OutboxState.Waiting)?.undoUntil?.takeIf { it - elapsed > 0 }?.let { until -> item to until }
        }
        .maxByOrNull { (item, _) -> item.seq }

    /**
     * After the state took [offer] (of the item with the sequence [seq]), on the main thread: an Undo request of an older
     * item that runs is superseded, and the offer's timer is armed once per offer. The timer outlives the projections
     * that follow: at the deadline it withdraws the offer from the state at once, whatever the rows' io is doing, and
     * then asks for a projection.
     */
    private fun offerShown(offer: UndoOffer?, seq: Long) {
        if (offer != null) for (request in undoRequests) if (seq > request.seq) request.superseded = true
        if (offer == timedOffer) return
        offerTimer?.cancel()
        timedOffer = offer
        offeredSeq = seq
        offerTimer = offer?.let {
            viewModelScope.launch {
                awaitElapsed(it.until)
                withdraw(it)
                project()
            }
        }
    }

    /** Takes [offer] out of the state, if it is still the one there. */
    private fun withdraw(offer: UndoOffer) {
        mutableState.update { if (it.undo == offer) it.copy(undo = null) else it }
    }

    /**
     * The entries of the history that mark a row: sent to this site's destination (none without one) and fresh at [wall]
     * by the store's own age rule ([SentEntry.freshAt]). An entry the store has not yet dropped stops marking once it is
     * a day old ([SentEntry.expiresAt]); one dated after [wall] (the clock was moved back) marks nothing.
     */
    private fun sentHere(sent: List<SentEntry>, wall: Long): List<SentEntry> =
        sent.filter { it.destination == destination && it.freshAt(wall) }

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
    fun edit(id: String, expected: Attention.Stale? = null, open: (String) -> Unit) = call(id) {
        if (withContext(io) { actions.edit(id, expected) } is EditResult.Opened) open(id)
    }

    internal fun needsDownload(id: String): Boolean {
        val item = actions.items.value.firstOrNull { it.id == id } ?: return false
        if (reasonOf(item) != Attention.NoFilter || isWorking(id)) return false
        if (destination != null && item.queued?.destination == destination) return true
        message(if (item.queued?.folders != null) R.string.pair_destination else R.string.home_att_other_site_help)
        return false
    }

    /**
     * Retry acts on the cause [shown] on the row of [id], not on one post: that item and every item whose reason equals it
     * (the same kind and the same data) are retried one by one, each released on its own answer. The store clears an item
     * only while its reason still equals [shown], so a cause that changed after the row was drawn stays. An item another
     * call holds is left to that call, and nothing starts while [id] itself is held. Clearing the model starts no further
     * retry; an unexpected error in one item does not keep the others from theirs, and is thrown after them.
     */
    fun retry(id: String, shown: Attention?, repair: FolderRepair? = null) {
        if (shown == null) return
        if (repair != null) {
            if (repair.id == id && repair.reason == shown) call(id) {
                withContext(io) { actions.retryAfterRepair(repair) }
            }
            return
        }
        if (shown is Attention.PhotoUpload && shown.problem == LfsProblem.LocalNetwork && needsLocalAccess()) {
            localAccess.offer { retry(id, shown) }
            return
        }
        val owner = Any()
        val taken = reserve(matchingRows(id, shown), owner, id)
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

    /**
     * The Undo bar's action for [offer], while the state still offers it: the store's Undo ([undoPost]) off the main
     * thread, once while it runs.
     *
     * The store's answer decides, not the bar. A tap inside the window that the store accepts calls [open] with the id, on
     * the main thread, also when the answer arrives at or after the deadline and the bar has gone meanwhile: the user
     * asked for exactly this a moment ago, and not opening would leave the post Unfinished in the card with nothing to
     * show why. The answer opens nothing only when a newer item's offer replaced this one, by the store's order: one that
     * was shown while the request ran (also if that item has left Waiting since), or one the store holds at the answer
     * and the next projection shows. The tapped item's own change to Unfinished is not a newer offer. The opener [open]
     * keeps the other conditions: Home is still the top entry and the navigation has not changed since the tap.
     *
     * A tap that is stale already does nothing: when the collected items hold a newer item still inside its window (the
     * rows that would show its offer are still on their way), the older post is not undone; the bar shows the newer offer
     * at the next projection. A null answer opens nothing: when the period has ended (the tap came as it closed) the
     * offer goes at once; otherwise (the store could not write) it stays, so Undo can be tapped again.
     */
    fun undo(offer: UndoOffer, open: (String) -> Unit) {
        if (state.value.undo != offer || newerOffered(offeredSeq, inputs?.items.orEmpty())) return
        val request = UndoRequest(offeredSeq)
        call(offer.id) {
            undoRequests += request
            try {
                val draft = withContext(io) { undoPost(offer.id) }
                when {
                    draft == null -> if (offer.until - actions.elapsed() <= 0) withdraw(offer)
                    offer.deleting && actions.items.value.none { it.id == offer.id } -> withdraw(offer)
                    !request.superseded && !newerOffered(request.seq, actions.items.value) -> open(offer.id)
                }
            } finally {
                undoRequests -= request
            }
        }
    }

    // Of [items], one newer than the item of sequence [seq] is inside its Undo period: a projection offers it instead.
    private fun newerOffered(seq: Long, items: List<OutboxItem>): Boolean {
        val elapsed = actions.elapsed()
        return items.any { item ->
            item.seq > seq && (item.state as? OutboxState.Waiting)?.undoUntil?.let { it - elapsed > 0 } == true
        }
    }

    fun sendAgain(id: String) = call(id) { withContext(io) { actions.sendAgain(id) } }

    /** Asked and confirmed on the screen; the store refuses an item a run holds, and then nothing changes. */
    fun discard(id: String) = call(id) { withContext(io) { actions.discard(id) } }

    private val prompt = MutableStateFlow<PhotoPrompt?>(null)
    internal val photoPrompt = prompt.asStateFlow()

    internal fun askForPhotos(row: OnPhoneRow) {
        val shown = row.reason as? Attention.PhotoUpload ?: return
        if (shown.request == null || prompt.value != null || isWorking(row.id) ||
            row.action !in setOf(RowAction.AllowPhotos, RowAction.PhotoLogin)) return
        val item = actions.items.value.firstOrNull { it.id == row.id && reasonOf(it) == shown } ?: return
        prompt.value = PhotoPrompt(row.id, shown, folder = item.queued?.folders?.problem?.root)
    }

    internal fun closePhotos(ask: PhotoPrompt, checkAgain: Boolean = false) {
        if (ask.saving || prompt.value !== ask) return
        ask.fields?.clear()
        prompt.value = null
        if (checkAgain) retry(ask.id, ask.reason)
    }

    override fun onCleared() {
        prompt.value?.fields?.clear()
    }

    internal fun confirmPhotos(ask: PhotoPrompt) {
        if (ask.saving || prompt.value !== ask || ask.fields?.complete == false) return
        val owner = Any()
        val rows = matchingRows(ask.id, ask.reason)
        if (ask.id !in rows) {
            closePhotos(ask)
            return
        }
        val taken = reserve(rows, owner, ask.id)
        if (taken.isEmpty()) return
        prompt.value = ask.copy(saving = true)
        val job = viewModelScope.launch {
            val login = ask.fields?.access()
            val saved = try {
                withContext(io) { actions.allowPhotos(ask.id, ask.reason, login) }
            } finally {
                login?.secret?.fill('\u0000')
            }
            if (!saved) {
                prompt.value = ask.copy(failed = true)
                return@launch
            }
            ask.fields?.clear()
            prompt.value = null
            withContext(io) {
                for (id in taken) if (id != ask.id) {
                    ensureActive()
                    actions.retry(id, ask.reason)
                }
            }
        }
        holdUntilDone(taken, owner, job)
    }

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
            mutableState.update {
                if (it.author?.editId != editId) it
                else if (row == DELETE_AUTHOR || row == COPY_AUTHOR) it.copy(
                    author = null, failedCopy = null,
                    actionMessage = if (row == COPY_AUTHOR) R.string.home_copy_author_saved else R.string.home_author_saved,
                )
                else it.copy(author = null)
            }
            withContext(io) {
                actions.eachCured(onlyFolder = row) { id, reason ->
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

    private fun matchingRows(id: String, reason: Attention): List<String> {
        val rows = actions.items.value
        val source = rows.firstOrNull { it.id == id } ?: return emptyList()
        if (source.queued?.folders != null) return if (reasonOf(source) == reason) listOf(id) else emptyList()
        return rows.filter { it.queued?.folders == null && reasonOf(it) == reason }.map { it.id }
    }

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

    fun message(text: Int?) {
        mutableState.update { it.copy(actionMessage = text, failedCopy = null) }
    }

    /** The tap identifies a version. If the cache moved while the question was open, ask the writer to refresh. */
    fun delete(post: PostMeta, readRevision: () -> String) = siteAction(post.deleteKey()) {
        if (state.value.posts.none { it.path == post.path && it.blobId == post.blobId }) return@siteAction R.string.home_open_changed
        when (actions.deletePost(readRevision())) {
            is SendOutcome.Queued -> null
            SendOutcome.NotADraft -> R.string.home_local_edit
            SendOutcome.NoAuthor -> R.string.home_need_author
            else -> R.string.home_action_failed
        }
    }

    internal fun resolve(row: OnPhoneRow, choice: Resolution, photo: (Site, TreeEntry) -> ByteArray?) {
        val expected = row.reason as? Attention.Stale ?: return
        if (!expected.existing || row.action != RowAction.Resolve) return
        if (choice == Resolution.Overwrite && !row.canOverwrite || row.deleting && choice != Resolution.DropMine) return
        val copy = if (choice == Resolution.KeepAsNew) CopyFailure(row.id, expected) else null
        siteAction(row.id, copy) {
            when (choice) {
                Resolution.DropMine -> if (actions.dropMine(row.id, expected)) null else R.string.home_action_failed
                Resolution.Overwrite -> if (actions.overwrite(row.id, expected)) null else R.string.home_action_failed
                Resolution.KeepAsNew -> copyPost(row.id, expected, photo)
            }
        }
    }

    private fun copyPost(id: String, expected: Attention.Stale, photo: (Site, TreeEntry) -> ByteArray?): Int? {
        // The store treats an unreadable original as a failed copy. Keep the connection advice when
        // the read itself failed, and leave the saved text available even if the site stays offline.
        var readProblem: Int? = null
        fun <T> read(block: () -> T): T = try {
            block()
        } catch (e: GitError) {
            readProblem = if (e is GitError.NoConnection) R.string.home_copy_offline else R.string.home_copy_access
            throw e
        } catch (e: PostChanged) {
            readProblem = R.string.home_open_changed
            throw e
        }
        if (profile() == null) return R.string.home_open_changed
        val outcome = actions.keepAsNew(id, expected, shared = {
            read {
                val publisher = open() ?: throw SiteStore.StaleGeneration()
                publisher.use { p ->
                    if (profile() == null) throw SiteStore.StaleGeneration()
                    p.syncSaved()
                    p.list().associateBy { it.path }
                }
            }
        }, fetch = { site, image -> read { photo(site, image) } })
        return when (outcome) {
            is SendOutcome.Queued -> null
            SendOutcome.NoAuthor -> R.string.home_need_author
            SendOutcome.NotADraft, SendOutcome.NoSite -> R.string.home_open_changed
            SendOutcome.WriteFailed -> readProblem ?:
                if (!online.value) R.string.home_copy_offline else R.string.home_conflict_copy
            else -> R.string.home_action_failed
        }
    }

    private fun siteAction(id: String, copy: CopyFailure? = null, perform: () -> Int?) = call(id) {
        message(null)
        val problem = try {
            withContext(io) { perform() }
        } catch (_: PostChanged) {
            R.string.home_open_changed
        } catch (_: SiteStore.StaleGeneration) {
            R.string.home_open_changed
        } catch (_: GitError) {
            R.string.home_action_failed
        } catch (_: IOException) {
            R.string.home_action_failed
        } catch (_: SecurityException) {
            R.string.home_action_failed
        }
        when {
            problem == null -> Unit
            copy != null && (problem == R.string.home_conflict_copy || problem == R.string.home_copy_offline) ->
                mutableState.update { it.copy(actionMessage = problem, failedCopy = copy) }
            problem == R.string.home_need_author && state.value.author == null ->
                openAuthor(if (copy == null) DELETE_AUTHOR else COPY_AUTHOR)
            else -> message(problem)
        }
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

    private var maintenance: Job? = null
    @Volatile private var homeActive = false

    // Home can stay in the back stack while another screen needs the connection.
    internal fun setHomeActive(active: Boolean) {
        homeActive = active
        if (!active) maintenance?.cancel()
    }

    private suspend fun refreshOnce(userRequested: Boolean) {
        maintenance?.cancel()
        var rebuild: RebuildWork? = null
        var localFailure = false
        mutableState.update { it.copy(refreshing = true) }
        try {
            val problem = withContext(io) {
                try {
                    awaitShown()
                    val publisher = open() ?: return@withContext state.value.problem
                    rebuild = publisher.use { p ->
                        // A Home cleared while it waited for the repository leaves the cache alone.
                        currentCoroutineContext().ensureActive()
                        val current = profile() ?: return@withContext state.value.problem
                        try {
                            cache.update(p, current)
                        } catch (_: ChildChanged) {
                            // Keep the last complete projection. A refresh can restore the old mapping.
                            mutableState.update { it.copy(problem = HomeProblem.CheckFolder) }
                        }
                        awaitShown()
                        val result = p.syncSaved()
                        // The sync call may finish after this navigation entry has been discarded.
                        currentCoroutineContext().ensureActive()
                        profile()?.let {
                            cache.update(p, it)
                            if (result.filtered && homeActive) prepareRebuild(result) else null
                        }
                    }
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: GitError) {
                    if (userRequested && needsLocalAccess()) {
                        localFailure = address?.let(RemoteAddress::parse)?.failedLocally(error) == true
                    }
                    problemFor(error)
                } catch (_: ChildChanged) {
                    HomeProblem.CheckFolder
                } catch (_: CredentialsUnreadable) {
                    if (address?.let(RemoteAddress::parse)?.kind == RemoteAddress.Kind.HTTPS) HomeProblem.SignInRefused else HomeProblem.KeyUnreadable
                } catch (_: Throwable) {
                    HomeProblem.Failed
                }
            }
            mutableState.update { it.copy(problem = problem) }
            if (localFailure && needsLocalAccess()) localAccess.offer(::afterGrant)
        } finally {
            mutableState.update { it.copy(refreshing = false) }
        }
        // A new refresh or leaving Home can stop the detached transfer, even during a blocking read.
        val work = rebuild?.takeIf { homeActive } ?: return
        maintenance = viewModelScope.launch(io) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val transfer = GitTransfer()
                continuation.invokeOnCancellation { transfer.cancel() }
                work(transfer)
                continuation.resume(Unit)
            }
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
        is GitError.NoFilter -> HomeProblem.NoFilter
        is GitError.Unexpected -> if (error.isTlsHandshakeFailure()) HomeProblem.SecureConnectionFailed else HomeProblem.Failed
        is GitError.NoSuchRepository, is GitError.NotLocal, is GitError.PushRefused -> HomeProblem.Failed
    }
}
