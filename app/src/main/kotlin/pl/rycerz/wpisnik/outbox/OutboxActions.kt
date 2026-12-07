package pl.rycerz.wpisnik.outbox

import kotlinx.coroutines.flow.StateFlow
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import java.time.Duration
import java.time.OffsetDateTime

/**
 * What part B's screens call. Call every function off the main thread: they block on disk, and Send, Retry and Send
 * again also until WorkManager confirms the run, which is always enqueued before a record that needs it is written.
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

    /** The clock `OutboxState.Waiting.undoUntil` is on. Call off the main thread. */
    fun elapsed(): Long = outbox.elapsed()

    /** A null [id] creates a draft; null result: not saved. Call off the main thread. */
    fun saveDraft(id: String?, draft: PostDraft): String? = outbox.saveDraft(id, draft)

    /**
     * Queues the draft [id] as [draft], sent now. The run is enqueued and confirmed first; when WorkManager does not
     * confirm it, nothing is written and the draft stays Unfinished. A run enqueued for a queue that then fails finds
     * nothing to send and finishes. Call off the main thread.
     */
    fun send(id: String, draft: PostDraft): SendOutcome {
        val time = clock()
        val site = sites.load() ?: return SendOutcome.NoSite
        val branch = site.branch ?: site.resolvedBranch ?: return SendOutcome.NoSite
        if (site.author == null) return SendOutcome.NoAuthor
        val problems = PostFile.validate(site.profile, draft, time)
        if (problems.isNotEmpty()) return SendOutcome.Refused(problems)
        val prepared = PostFile.prepare(site.profile, draft, time)
        if (!scheduler.afterSend(Outbox.UNDO_WINDOW)) return SendOutcome.NotScheduled
        val taken = postCache(site).posts().map { it.path }
        return when (val queued = outbox.queue(id, draft, prepared, time, Destination(site.address, branch), taken)) {
            is QueueResult.Queued -> SendOutcome.Queued(id, queued.path)
            QueueResult.NotADraft -> SendOutcome.NotADraft
            QueueResult.NoFreeName -> SendOutcome.NoFreeName
            QueueResult.WriteFailed -> SendOutcome.WriteFailed
        }
    }

    /** Before the Undo deadline: back to a draft with the same id. Null: not undone. Call off the main thread. */
    fun undo(id: String): PostDraft? = outbox.undo(id)

    /**
     * Clears an attention other than Uncertain of this item only, after WorkManager confirmed a run, which may wait behind
     * a run that is backing off. False when the run was not confirmed (nothing changes) or the outbox refused. Call off
     * the main thread.
     */
    fun retry(id: String): Boolean = scheduler.afterSend(Duration.ZERO) && outbox.retry(id)

    /** Like [retry], for Uncertain only: the item is sent as new. Call off the main thread. */
    fun sendAgain(id: String): Boolean = scheduler.afterSend(Duration.ZERO) && outbox.sendAgain(id)

    /** Deletes an unclaimed item in any state. Call off the main thread. */
    fun discard(id: String): Boolean = outbox.discard(id)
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
    data object WriteFailed : SendOutcome
}
