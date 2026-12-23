package pl.rycerz.wpisnik.outbox

import kotlinx.coroutines.flow.StateFlow
import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.LfsProblem
import pl.rycerz.wpisnik.core.git.TreeEntry
import pl.rycerz.wpisnik.core.post.DraftPhoto
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.post.PostPhotos
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.data.canChoose
import pl.rycerz.wpisnik.data.unconnectedLinks
import java.time.Duration
import java.time.OffsetDateTime

/**
 * What part B's screens call. Call every function off the main thread: they block on disk, and Send, Retry and Send
 * again also until WorkManager confirms the run, which is always enqueued before a record that needs it is written.
 * An immediate send asks again after the write in case the first run already finished. The next delayed check
 * is scheduled under the same lock as the write. Opening the app recovers outstanding work in either case.
 */
class OutboxActions(
    private val outbox: Outbox,
    private val sites: SiteStore,
    private val postCache: (Site) -> PostCache,
    private val scheduler: OutboxScheduler,
    private val clock: () -> OffsetDateTime,
) {
    /** Every readable item, ascending seq; see [Outbox.items]. */
    val items: StateFlow<List<OutboxItem>> = outbox.items

    /** Records kept on disk that could not be read. */
    val unreadable: StateFlow<Int> = outbox.unreadable

    /** What this phone delivered in the last 24 hours, oldest first; see [Outbox.sent]. */
    val sent: StateFlow<List<SentEntry>> = outbox.sent

    /** The clock `OutboxState.Waiting.undoUntil` is on. It only reads the monotonic clock: any thread may call it. */
    fun elapsed(): Long = outbox.elapsed()

    /** A null [id] creates a draft; null result: not saved. Call off the main thread. */
    fun saveDraft(id: String?, draft: PostDraft): String? {
        // Check a new destination once. Never prevent saving more words in an existing draft.
        val before = id?.let { items.value.singleOrNull { it.id == id }?.draft }
        if (!draft.awaitingSetup && (before?.folder != draft.folder || before.photos.isEmpty() && draft.photos.isNotEmpty())) {
            val site = sites.load()
            if (site != null && !canDraftIn(site, draft.folder, draft.photos.isNotEmpty())) return null
        }
        return outbox.saveDraft(id, draft)
    }

    internal fun canDraftIn(site: Site, folder: String, withPhotos: Boolean, originalMedia: String? = null): Boolean {
        val paths = if (withPhotos) listOfNotNull(folder, site.profile.media.folder, originalMedia) else listOf(folder)
        return sites.canChoose(site, paths, savingDraft = true)
    }

    /** Check once when opening a draft. Send verifies the bytes again before queueing. */
    internal fun missingPhotos(photos: List<DraftPhoto>): Set<String> =
        photos.distinctBy { it.sha256 }.filter { outbox.photos.read(it) == null }.mapTo(HashSet()) { it.sha256 }

    /**
     * A future choice fixes the date used for the path and the post. The next wake must be confirmed before
     * the draft is queued. Immediate sends keep the connected chain and the run after the write.
     */
    fun send(id: String, draft: PostDraft, dueAt: OffsetDateTime? = null): SendOutcome {
        if (dueAt != null && (draft.draft || draft.awaitingSetup || !outbox.canSchedule(dueAt)))
            return SendOutcome.InvalidTime
        val time = dueAt ?: clock()
        val site = sites.load() ?: return SendOutcome.NoSite
        val branch = site.branch ?: site.resolvedBranch ?: return SendOutcome.NoSite
        if (site.author == null) return SendOutcome.NoAuthor
        val unconnected = sites.unconnectedLinks(site) ?: return SendOutcome.WriteFailed
        if (unconnected.blocksPath(draft.folder) ||
            draft.photos.isNotEmpty() && unconnected.blocksPath(site.profile.media.folder)) return SendOutcome.WriteFailed
        val problems = PostFile.validate(site.profile, draft, time)
        if (problems.isNotEmpty()) return SendOutcome.Refused(problems)
        if (dueAt == null && !scheduler.afterSend(Outbox.UNDO_WINDOW)) return SendOutcome.NotScheduled
        val cache = postCache(site)
        val taken = if (draft.photos.isEmpty()) cache.posts().map { it.path } else cache.knownPaths()
        val queued = synchronized(outbox) {
            val used = if (draft.photos.isEmpty()) emptySet() else taken.toSet() + outbox.photoReservations(id)
            val prepared = try {
                PostFile.prepare(site.profile, draft, time, used)
            } catch (_: IllegalArgumentException) {
                return SendOutcome.NoFreeName
            }
            if (dueAt != null) {
                // A wake cannot inspect the draft between confirmation and the durable transition.
                val item = items.value.firstOrNull { it.id == id } ?: return SendOutcome.NotADraft
                if (item.editing || item.queued != null) return SendOutcome.NotADraft
                val delay = outbox.delayUntil(dueAt)
                if (delay < Outbox.MIN_LEAD) return SendOutcome.InvalidTime
                if (!outbox.armTimer(scheduler, dueAt)) return SendOutcome.NotScheduled
            }
            outbox.queue(id, draft, prepared, time, Destination(site.repository, branch), taken, scheduled = dueAt != null,
                unconnected = unconnected, children = site.children)
        }
        return afterQueue(id, queued, immediate = dueAt == null)
    }

    /** Freeze the saved version of an existing post. The outbox binds it to the original branch and path. */
    internal fun sendEdit(id: String, delete: Boolean = false): SendOutcome {
        val site = sites.load() ?: return SendOutcome.NoSite
        val branch = site.branch ?: site.resolvedBranch ?: return SendOutcome.NoSite
        if (site.author == null) return SendOutcome.NoAuthor
        val unconnected = sites.unconnectedLinks(site) ?: return SendOutcome.WriteFailed
        if (!scheduler.afterSend(Outbox.UNDO_WINDOW)) return SendOutcome.NotScheduled
        val taken = if (delete) emptySet() else postCache(site).knownPaths().toSet()
        val queued = outbox.queueEdit(id, clock(), Destination(site.repository, branch), delete, taken, unconnected, site.children)
        return afterQueue(id, queued)
    }

    internal fun deletePost(revision: String): SendOutcome {
        val site = sites.load() ?: return SendOutcome.NoSite
        val branch = site.branch ?: site.resolvedBranch ?: return SendOutcome.NoSite
        if (site.author == null) return SendOutcome.NoAuthor
        val unconnected = sites.unconnectedLinks(site) ?: return SendOutcome.WriteFailed
        if (!scheduler.afterSend(Outbox.UNDO_WINDOW)) return SendOutcome.NotScheduled
        val destination = Destination(site.repository, branch)
        val time = clock()
        val sent = synchronized(outbox) {
            when (val queued = outbox.queueDelete(revision, time, destination, unconnected, site.children)) {
                is QueueResult.Queued -> SendOutcome.Queued(checkNotNull(outbox.editId(destination, queued.path)), queued.path)
                QueueResult.NotADraft -> return SendOutcome.NotADraft
                else -> return SendOutcome.WriteFailed
            }
        }
        runAfterTheWrite()
        return sent
    }

    private fun afterQueue(id: String, queued: QueueResult, immediate: Boolean = true): SendOutcome {
        return when (queued) {
            is QueueResult.Queued -> {
                if (immediate) runAfterTheWrite()
                SendOutcome.Queued(id, queued.path)
            }
            QueueResult.InvalidTime -> SendOutcome.InvalidTime
            QueueResult.NotADraft -> SendOutcome.NotADraft
            QueueResult.NoFreeName -> SendOutcome.NoFreeName
            QueueResult.WriteFailed -> SendOutcome.WriteFailed
        }
    }

    internal fun place(site: Site, id: String?, draft: PostDraft, index: Int, cursor: Int): PostPhotos.Placed {
        val used = postCache(site).knownPaths() + outbox.photoReservations(id)
        return PostPhotos.place(site.profile, draft, index, cursor, used)
    }

    /** Restore a draft or cancel a direct deletion. Null means nothing was undone. Call off the main thread. */
    fun undo(id: String): PostDraft? = removingTime(id) { outbox.undo(id) }

    /**
     * Clears an attention other than Uncertain of this item only, after WorkManager confirmed a run.
     * False when the run was not confirmed (nothing changes) or the outbox refused, and
     * false at once, with no scheduler call and no store write, while a Retry or Send again of [id] is in flight,
     * whoever asked for it. Call off the main thread.
     */
    fun retry(id: String, expected: Attention): Boolean = alone(id) { scheduled { outbox.retry(id, expected) } }

    /** One read per Home projection, only if a paired post needs access. */
    internal fun repairedAccess(): (FolderRepair) -> Boolean {
        val saved by lazy(LazyThreadSafetyMode.NONE) { sites.load() }
        return { repair -> saved?.let { outbox.repaired(repair, it) } == true }
    }

    internal fun retryAfterRepair(repair: FolderRepair, saved: Site? = sites.load()): Boolean = alone(repair.id) {
        if (saved == null || saved.repository != repair.destination.address ||
            (saved.branch ?: saved.resolvedBranch) != repair.destination.branch) return@alone false
        scheduled { sites.load() == saved && outbox.retry(repair, saved.children) }
    }

    /** A stopped post can authorize only the destination it displayed. Lock order is site, then queue. */
    internal fun allowPhotos(id: String, expected: Attention.PhotoUpload, login: Auth.Password?): Boolean {
        val request = expected.request ?: return false
        if (expected.problem != (if (login == null) LfsProblem.Consent else LfsProblem.Access)) return false
        return alone(id) {
            var ready = false
            // Reserve the site before asking for a run so that run cannot take the permit first.
            val saved = sites.allowPhotos(request, login, schedule = { scheduler.afterSend(Duration.ZERO) }) confirm@{ commit ->
                val site = sites.load() ?: return@confirm false
                val branch = site.branch ?: site.resolvedBranch ?: return@confirm false
                synchronized(outbox) {
                    outbox.approvePhoto(id, expected, Destination(site.repository, branch), commit)
                        .also { if (it) ready = outbox.retry(id, expected) }
                }
            }
            if (saved && ready) runAfterTheWrite()
            saved && ready
        }
    }

    /** Like [retry], for Uncertain only: the item is sent as new. Call off the main thread. */
    fun sendAgain(id: String): Boolean = alone(id) { scheduled { outbox.sendAgain(id) } }

    internal fun overwrite(id: String, expected: Attention.Stale): Boolean =
        alone(id) { scheduled { outbox.overwrite(id, expected) } }

    internal fun keepAsNew(id: String, expected: Attention.Stale, shared: (Site) -> Map<String, TreeEntry>,
        fetch: (Site, TreeEntry) -> ByteArray?): SendOutcome {
        val site = sites.load() ?: return SendOutcome.NoSite
        val branch = site.branch ?: site.resolvedBranch ?: return SendOutcome.NoSite
        if (site.author == null) return SendOutcome.NoAuthor
        val unconnected = sites.unconnectedLinks(site) ?: return SendOutcome.WriteFailed
        if (!scheduler.afterSend(Outbox.UNDO_WINDOW)) return SendOutcome.NotScheduled
        val paths = postCache(site).knownPaths().toSet()
        val result = outbox.keepAsNew(id, expected, clock(), Destination(site.repository, branch), paths, { shared(site) },
            unconnected, site.children) { fetch(site, it) }
        return afterQueue(id, result)
    }

    internal fun dropMine(id: String, expected: Attention.Stale): Boolean =
        alone(id) { outbox.dropMine(id, expected) }

    /**
     * Opens a queued item for editing: it becomes Unfinished under the same id, or nothing changes and the answer says
     * why (see [Outbox.edit]). No run is asked for: the item has left the queue. Call off the main thread.
     */
    fun edit(id: String, expected: Attention.Stale? = null): EditResult = removingTime(id) { outbox.edit(id, expected) }

    /** Deletes an unclaimed item in any state. Call off the main thread. */
    fun discard(id: String): Boolean = removingTime(id) { outbox.discard(id) }

    internal fun keepCopy(post: SavedPost, blobs: List<String>): Boolean {
        if (!removingTime(post.id) { outbox.keepCopy(post, blobs) }) return false
        // An interrupted update can be the only thing holding the next post back.
        if (outbox.hasReady()) runAfterTheWrite()
        return true
    }

    // If renewal fails, the previous, earlier timer will still recheck the durable queue.
    private inline fun <T> removingTime(id: String, change: () -> T): T = synchronized(outbox) {
        val scheduled = items.value.any { it.id == id && it.queued?.dueAt != null }
        val result = change()
        if (scheduled && items.value.none { it.id == id && it.queued?.dueAt != null }) outbox.armTimer(scheduler)
        result
    }

    // The items whose Retry or Send again is in flight, whoever asked for it: a row on Home, Home's cure, or a cure on
    // the process's scope after Settings or a repair. Any thread may call, so under its own lock.
    private val inFlight = HashSet<String>()

    /** [call] unless a Retry or Send again of [id] is in flight already; then false at once. */
    private inline fun alone(id: String, call: () -> Boolean): Boolean {
        if (!synchronized(inFlight) { inFlight.add(id) }) return false
        try {
            return call()
        } finally {
            synchronized(inFlight) { inFlight.remove(id) }
        }
    }

    /** A confirmed run, then [change]; when it changed the record, one more run. */
    private inline fun scheduled(change: () -> Boolean): Boolean {
        if (!scheduler.afterSend(Duration.ZERO) || !change()) return false
        runAfterTheWrite()
        return true
    }

    // Appended behind any live run or started fresh, so some run begins after the record is visible. Its answer is
    // ignored: if it failed, a run still pending or the check at the next app open picks the item up.
    private fun runAfterTheWrite() {
        scheduler.afterWrite()
    }
}

/** The answer of [OutboxActions.send]. */
sealed interface SendOutcome {
    data class Queued(val id: String, val path: String) : SendOutcome
    data class Refused(val problems: List<PostFile.Problem>) : SendOutcome
    data object NoSite : SendOutcome            // no site, or a record without a known branch
    data object NoAuthor : SendOutcome
    data object NotADraft : SendOutcome         // unknown id, or already queued
    data object NoFreeName : SendOutcome
    data object NotScheduled : SendOutcome      // WorkManager did not confirm; the draft stays unfinished
    data object InvalidTime : SendOutcome
    data object WriteFailed : SendOutcome
}
