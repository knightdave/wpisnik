package pl.rycerz.wpisnik.outbox

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.WpisnikApp
import java.time.Duration
import java.util.concurrent.CancellationException

/** The unique work that sends the outbox. */
const val OUTBOX_WORK = "pl.rycerz.wpisnik.outbox"

/** Asks WorkManager for a run of [OutboxWorker]: one connected run, retried with exponential backoff from 1 minute. */
interface OutboxScheduler {
    /** Appends a run after [delay] to the unique work. Blocks until WorkManager confirms it; false when it did not. */
    fun afterSend(delay: Duration): Boolean

    /** A run without delay, unless one is already pending. */
    fun onAppOpened()
}

/**
 * Gets WorkManager only when a member is called, so creating it never starts WorkManager. No member throws an
 * Exception: every such failure, from starting WorkManager to the enqueue's answer, is a refusal.
 */
class WorkOutboxScheduler internal constructor(
    // Gets WorkManager and submits the request; tests replace it. Always called inside the refusal boundary.
    private val enqueue: (String, ExistingWorkPolicy, OneTimeWorkRequest) -> Operation,
) : OutboxScheduler {
    constructor(context: Context) : this(workManagerEnqueue(context.applicationContext))

    override fun afterSend(delay: Duration): Boolean = try {
        enqueue(OUTBOX_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request(delay)).result.get()
        true
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    } catch (_: Exception) {
        false
    }

    override fun onAppOpened() {
        try {
            enqueue(OUTBOX_WORK, ExistingWorkPolicy.KEEP, request(Duration.ZERO))
        } catch (_: Exception) {
            // Nothing to tell: the next start of the screen, a Send or a Retry asks again.
        }
    }

    private fun request(delay: Duration): OneTimeWorkRequest = OneTimeWorkRequest.Builder(OutboxWorker::class.java)
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, Duration.ofMinutes(1))
        .setInitialDelay(delay)
        .build()
}

/** Holds only the application context; WorkManager is fetched on each call. */
private fun workManagerEnqueue(app: Context): (String, ExistingWorkPolicy, OneTimeWorkRequest) -> Operation =
    { name, policy, request -> WorkManager.getInstance(app).enqueueUniqueWork(name, policy, request) }

/** One run of the sender: Finished is success; Retry and any failure other than cancellation retry with backoff. */
class OutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        // Not interrupted on stop, since a push cut off midway may land without its answer reaching the run: a stopped
        // worker's run goes on to its end or its budget and its answer is dropped, and a run started meanwhile answers
        // Retry because one run is active.
        val run = withContext(Dispatchers.IO) { (applicationContext as WpisnikApp).container.runOutbox() }
        when (run) {
            SendRun.Finished -> Result.success()
            SendRun.Retry -> Result.retry()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        Result.retry()
    }
}
