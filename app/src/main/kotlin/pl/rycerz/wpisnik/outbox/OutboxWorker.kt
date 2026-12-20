package pl.rycerz.wpisnik.outbox

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.WpisnikApp
import java.time.Duration
import java.util.concurrent.CancellationException

/** The unique work that sends the outbox. */
const val OUTBOX_WORK = "pl.rycerz.wpisnik.outbox"
private const val OPPORTUNITY = "$OUTBOX_WORK.opportunity"
private const val WAKE = "$OUTBOX_WORK.wake"

/** Asks WorkManager for a run of [OutboxWorker]: one connected run, retried with exponential backoff from 1 minute. */
interface OutboxScheduler {
    /** Appends a run after [delay] to the unique work. Blocks until WorkManager confirms it; false when it did not. */
    fun afterSend(delay: Duration): Boolean

    /** Arm a delayed check, independent of all connected work. An early wake must leave a successor. */
    fun wake(delay: Duration, early: Boolean = false): Boolean
    fun cancelTimer(): Boolean

    /** Transfer a due wake to the durable sender. */
    fun onDue(): Boolean = afterSend(Duration.ZERO)

    /** A second request after the queued record is visible, even if the first run already finished. */
    fun afterWrite() {
        afterSend(Duration.ZERO)
    }

    /** Check for pending work when the screen starts or a default network becomes available. */
    fun onAppOpened(): Boolean

    /** Leave one connected run after an unsuccessful opportunity without starting another opportunity. */
    fun keepConnected(): Boolean
}

/**
 * Gets WorkManager only when a member is called, so creating it never starts WorkManager. No member throws an
 * Exception: every such failure, from starting WorkManager to the enqueue's answer, is a refusal.
 */
class WorkOutboxScheduler internal constructor(
    private val cancel: () -> Operation = { error("No timer") },
    private val opportunityPolicy: (afterWrite: Boolean) -> ExistingWorkPolicy? = { null },
    // Gets WorkManager and submits the request; tests replace it. Always called inside the refusal boundary.
    private val enqueue: (String, ExistingWorkPolicy, OneTimeWorkRequest) -> Operation,
) : OutboxScheduler {
    constructor(context: Context) : this(
        workManagerCancel(context.applicationContext), workManagerOpportunity(context.applicationContext),
        workManagerEnqueue(context.applicationContext),
    )

    override fun afterSend(delay: Duration): Boolean = confirm {
        enqueue(OUTBOX_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request(delay))
    }

    override fun cancelTimer(): Boolean = confirm(cancel)

    override fun wake(delay: Duration, early: Boolean): Boolean = confirm {
        // Only a timer can be replaced. A push is always on a different chain. When this timer itself
        // is running, append so its completion cannot swallow the request after a clock rollback.
        val policy = if (early) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE
        val timer = OneTimeWorkRequest.Builder(OutboxWakeWorker::class.java)
            .setInitialDelay(delay.coerceAtLeast(Duration.ofMillis(1)))
            .build()
        enqueue(WAKE, policy, timer)
    }

    override fun onDue(): Boolean {
        if (!afterSend(Duration.ZERO)) return false
        tryOpportunity(afterWrite = true)
        return true
    }

    private inline fun confirm(start: () -> Operation): Boolean = try {
        start().result.get()
        true
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    } catch (_: Exception) {
        false
    }

    override fun afterWrite() {
        afterSend(Duration.ZERO)
        // A previous attempt could already have read the queue before this write.
        tryOpportunity(afterWrite = true)
    }

    override fun keepConnected(): Boolean = confirm {
        enqueue(OUTBOX_WORK, ExistingWorkPolicy.KEEP, request(Duration.ZERO))
    }

    override fun onAppOpened(): Boolean {
        val confirmed = keepConnected()
        tryOpportunity(afterWrite = false)
        return confirmed
    }

    // A connected network can still fail DNS or lose the server. Appending to the durable chain alone can then leave
    // a new post behind hours of backoff. Try once alongside it, without replacing work that could be mid-push by
    // now. Both requests go through the same Outbox.beginRun and Undo deadline. Only the durable chain retries.
    private fun tryOpportunity(afterWrite: Boolean) {
        try {
            val policy = opportunityPolicy(afterWrite) ?: return
            enqueue(OPPORTUNITY, policy, request(Duration.ZERO, opportunity = true))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            // The original retry is still scheduled.
        }
    }

    private fun request(delay: Duration, opportunity: Boolean = false) = OneTimeWorkRequest.Builder(OutboxWorker::class.java)
        .apply { if (opportunity) addTag(OPPORTUNITY) }
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, Duration.ofMinutes(1))
        .setInitialDelay(delay)
        .build()
}

private fun workManagerCancel(app: Context): () -> Operation =
    { WorkManager.getInstance(app).cancelUniqueWork(WAKE) }

private fun workManagerOpportunity(app: Context): (Boolean) -> ExistingWorkPolicy? = { afterWrite ->
    val manager = WorkManager.getInstance(app)
    val delayedOrRunning = manager.getWorkInfosForUniqueWork(OUTBOX_WORK).get().any {
        it.state == WorkInfo.State.RUNNING || (it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > 0)
    }
    when {
        !delayedOrRunning -> null
        afterWrite -> ExistingWorkPolicy.APPEND_OR_REPLACE
        else -> {
            // A running attempt can still be using the old network. Leave one behind it for the new connection.
            val attempts = manager.getWorkInfosForUniqueWork(OPPORTUNITY).get()
            val running = attempts.any { it.state == WorkInfo.State.RUNNING }
            val followUp = attempts.any { it.state == WorkInfo.State.BLOCKED }
            if (running && !followUp) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP
        }
    }
}

/** Holds only the application context; WorkManager is fetched on each call. */
private fun workManagerEnqueue(app: Context): (String, ExistingWorkPolicy, OneTimeWorkRequest) -> Operation =
    { name, policy, request -> WorkManager.getInstance(app).enqueueUniqueWork(name, policy, request) }

/** Only retry a failed handoff. The connected worker owns all network work and its backoff. */
class OutboxWakeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        val ok = withContext(Dispatchers.IO) {
            val container = (applicationContext as WpisnikApp).container
            container.outbox.onWake(container.outboxScheduler)
        }
        if (ok) Result.success() else Result.retry()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        Result.retry()
    }
}

// WorkManager can start both chains together. Wait for the previous push to settle so a collision alone can
// neither spend the fresh attempt nor increase the durable retry delay. A cancelled waiter never starts a send.
private val sending = Mutex()

/** Only the original work owns retries. A one-off opportunity must never build up a second backoff. */
class OutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private fun retryLater() = if (OPPORTUNITY in tags) Result.success() else Result.retry()

    override suspend fun doWork(): Result = try {
        // A stopped worker's push may already be on the server. Let it finish without interrupting it.
        val run = sending.withLock {
            withContext(Dispatchers.IO) {
                val container = (applicationContext as WpisnikApp).container
                val start = container.outbox.wallTime()
                val result = try {
                    val sent = container.runOutbox()
                    // The wall clock may have gone back between the wake and this connected run.
                    if (container.outbox.restoreAfterRun(start) { container.outboxScheduler }) sent else SendRun.Retry
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    SendRun.Retry
                }
                if (OPPORTUNITY in tags && result == SendRun.Retry) {
                    // This attempt can outlive the durable worker. Never spend the last retry on a one-off.
                    container.outboxScheduler.keepConnected()
                }
                result
            }
        }
        when (run) {
            SendRun.Finished -> Result.success()
            SendRun.Retry -> retryLater()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        retryLater()
    }
}
