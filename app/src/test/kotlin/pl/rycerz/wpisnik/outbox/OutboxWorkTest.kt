package pl.rycerz.wpisnik.outbox

import android.annotation.SuppressLint
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import androidx.work.BackoffPolicy
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.impl.model.WorkSpec
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.rycerz.wpisnik.AppContainer
import pl.rycerz.wpisnik.RecordingScheduler
import pl.rycerz.wpisnik.TestWpisnikApp
import pl.rycerz.wpisnik.core.git.GitError
import pl.rycerz.wpisnik.core.git.Identity
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.data.PostCache
import pl.rycerz.wpisnik.data.SITE_DIR
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.outbox.OutboxState.NeedsAttention
import pl.rycerz.wpisnik.outbox.OutboxState.Unfinished
import pl.rycerz.wpisnik.workedExample
import java.io.File
import java.io.InterruptedIOException
import java.time.Duration
import java.time.OffsetDateTime
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import kotlin.concurrent.thread

/** An enqueue answer the test completes, fails or leaves pending. */
private class TestOperation : Operation {
    val done = CompletableFuture<Operation.State.SUCCESS>()

    override fun getState(): LiveData<Operation.State> = MutableLiveData(Operation.IN_PROGRESS)

    override fun getResult(): ListenableFuture<Operation.State.SUCCESS> =
        object : ListenableFuture<Operation.State.SUCCESS>, Future<Operation.State.SUCCESS> by done {
            override fun addListener(listener: Runnable, executor: Executor) {
                done.whenComplete { _, _ -> executor.execute(listener) }
            }
        }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = TestWpisnikApp::class)
class OutboxWorkTest {
    private val app = ApplicationProvider.getApplicationContext<TestWpisnikApp>()
    private val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
    private val address = "git@git.example.org:ola/blog.git"
    private val draft = PostDraft("Rain over the old bridge. The square was empty.\n\n#Bridge\n", "src/content/post", language = "en")
    private val second = 1_000_000_000L
    private var now = 7L * 24 * 3600 * second // the test outbox's elapsed clock

    // A store set of the test's own for the actions; the worker's runOutbox is stubbed and never reads it.
    private val outbox by lazy { Outbox(File(app.filesDir, "actions/outbox")) { now } }
    private val sites by lazy {
        SiteStore(File(app.filesDir, "actions/site")).also {
            assertTrue(it.create(Site(address, null, workedExample, Identity("Ola Nowak", "ola@example.org"), resolvedBranch = "main")))
        }
    }
    private val cache by lazy { PostCache(File(app.filesDir, "actions/post-cache.json")) }

    @Before fun startWorkManager() {
        val configuration = Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, configuration)
    }

    @After fun closeWorkManager() {
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    private fun work(): List<WorkInfo> = WorkManager.getInstance(app).getWorkInfosForUniqueWork(OUTBOX_WORK).get()

    private fun opportunities(): List<WorkInfo> =
        WorkManager.getInstance(app).getWorkInfosForUniqueWork("$OUTBOX_WORK.opportunity").get()

    // OutboxWorker switches to IO even with the synchronous test executor. Wait for the worker to finish before
    // inspecting its effects or closing the database. Leave the original request's constraints unmet.
    private fun finishOpportunity(request: WorkInfo) {
        WorkManagerTestInitHelper.getTestDriver(app)!!.setAllConstraintsMet(request.id)
        awaitSuccess(request)
    }

    private fun awaitSuccess(request: WorkInfo) {
        val deadline = System.nanoTime() + 30 * second
        while (true) {
            val info = WorkManager.getInstance(app).getWorkInfoById(request.id).get()!!
            if (info.state == WorkInfo.State.SUCCEEDED) return
            check(!info.state.isFinished && info.runAttemptCount <= 1 && System.nanoTime() - deadline < 0) {
                "Expected one successful attempt, got $info"
            }
            Thread.sleep(10)
        }
    }

    private fun <T> duringAttempt(request: WorkInfo, checkRunning: () -> T): T {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        app.runOutbox = {
            entered.countDown()
            check(finish.await(30, TimeUnit.SECONDS))
            SendRun.Finished
        }
        try {
            WorkManagerTestInitHelper.getTestDriver(app)!!.setAllConstraintsMet(request.id)
            assertTrue(entered.await(30, TimeUnit.SECONDS))
            return checkRunning()
        } finally {
            finish.countDown()
            awaitSuccess(request)
        }
    }

    /** A connected but unreachable server has already cost this request seven attempts. */
    @SuppressLint("RestrictedApi")
    private fun delayedRequest(): WorkInfo {
        val request = OneTimeWorkRequest.Builder(OutboxWorker::class.java)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, Duration.ofMinutes(1))
            .build()
        request.spec().runAttemptCount = 7
        WorkManager.getInstance(app).enqueueUniqueWork(OUTBOX_WORK, ExistingWorkPolicy.KEEP, request).result.get()
        return work().single().also {
            assertEquals(7, it.runAttemptCount)
            assertEquals(WorkInfo.State.ENQUEUED, it.state)
        }
    }

    // The spec a request carries into WorkManager; WorkInfo does not show the backoff.
    @SuppressLint("RestrictedApi")
    private fun OneTimeWorkRequest.spec(): WorkSpec = workSpec

    private fun outcome(run: (AppContainer) -> SendRun): ListenableWorker.Result {
        app.runOutbox = run
        val worker = TestListenableWorkerBuilder<OutboxWorker>(app).build()
        return runBlocking { worker.doWork() }
    }

    private fun actions(scheduler: OutboxScheduler) = OutboxActions(outbox, sites, { cache }, scheduler) { time }

    private fun state(id: String) = outbox.items.value.single { it.id == id }.state

    /** A queued item past its grace period that a run left with [reason]. */
    private fun held(reason: (String) -> Attention): String {
        val id = outbox.saveDraft(null, draft)!!
        val queued = outbox.queue(id, draft, PostFile.prepare(workedExample, draft, time), time, Destination(address, "main"),
            emptyList())
        now += 5 * second
        val run = outbox.beginRun()!!
        try {
            assertTrue(outbox.claim(run, 10, Long.MAX_VALUE).any { it.id == id })
            val attention = reason((queued as QueueResult.Queued).path)
            assertTrue(outbox.attention(run, id, attention, clearMark = attention !is Attention.Uncertain))
        } finally {
            outbox.endRun(run)
        }
        return id
    }

    /** Drives every unfinished outbox work to its end with the test driver, as a connected device would. */
    private fun finishAll() {
        val driver = WorkManagerTestInitHelper.getTestDriver(app)!!
        val deadline = System.nanoTime() + 30 * second
        while (true) {
            val open = work().filter { !it.state.isFinished }
            if (open.isEmpty()) return
            check(System.nanoTime() - deadline < 0) { "The outbox work did not finish: $open" }
            for (run in open.filter { it.state == WorkInfo.State.ENQUEUED }) {
                driver.setInitialDelayMet(run.id)
                driver.setAllConstraintsMet(run.id)
            }
            Thread.sleep(10)
        }
    }

    /** The real scheduler, which lets the whole chain finish right after its first confirmation. */
    private inner class FinishingFirst : OutboxScheduler {
        private val real = WorkOutboxScheduler(app)
        private var calls = 0

        override fun afterSend(delay: Duration): Boolean = real.afterSend(delay).also { if (++calls == 1) finishAll() }

        override fun wake(delay: Duration, early: Boolean) = real.wake(delay, early)

        override fun cancelTimer() = real.cancelTimer()

        override fun onAppOpened() = real.onAppOpened()
        override fun keepConnected() = real.keepConnected()
    }

    @Test fun afterSendConfirmsOneConnectedRunWithItsDelay() {
        val requests = mutableListOf<OneTimeWorkRequest>()
        val scheduler = WorkOutboxScheduler { name, policy, request ->
            requests += request
            WorkManager.getInstance(app).enqueueUniqueWork(name, policy, request)
        }
        assertTrue(scheduler.afterSend(Duration.ofSeconds(5)))
        val run = work().single()
        assertEquals(NetworkType.CONNECTED, run.constraints.requiredNetworkType)
        assertEquals(5000L, run.initialDelayMillis)
        assertEquals(WorkInfo.State.ENQUEUED, run.state)
        assertEquals(OutboxWorker::class.java.name, run.workerClassName)
        assertEquals(run.id, requests.single().id)
        assertEquals(BackoffPolicy.EXPONENTIAL, requests.single().spec().backoffPolicy)
        assertEquals(60_000L, requests.single().spec().backoffDelayDuration)
    }

    @Test fun appOpenedKeepsAnExistingRun() {
        val scheduler = WorkOutboxScheduler(app)
        scheduler.onAppOpened()
        val first = work().single()
        assertEquals(0L, first.initialDelayMillis)
        assertEquals(NetworkType.CONNECTED, first.constraints.requiredNetworkType)
        assertEquals(WorkInfo.State.ENQUEUED, first.state)
        scheduler.onAppOpened()
        assertEquals(listOf(first.id), work().map { it.id })

        // A Send appends to that chain, and opening the app again keeps it.
        assertTrue(scheduler.afterSend(Duration.ofSeconds(5)))
        val chain = work()
        assertEquals(2, chain.size)
        assertEquals(WorkInfo.State.ENQUEUED, chain.single { it.id == first.id }.state)
        assertEquals(WorkInfo.State.BLOCKED, chain.single { it.id != first.id }.state)
        scheduler.onAppOpened()
        assertEquals(chain.map { it.id }.toSet(), work().map { it.id }.toSet())
        assertTrue(opportunities().isEmpty())
    }

    @Test fun openingDuringBackoffTriesOnceWithoutCancellingTheRetry() {
        val original = delayedRequest()
        val scheduler = WorkOutboxScheduler(app)
        scheduler.onAppOpened()
        scheduler.onAppOpened()
        val now = opportunities().single()
        assertEquals(0L, now.initialDelayMillis)
        assertEquals(0, now.runAttemptCount)
        assertEquals(NetworkType.CONNECTED, now.constraints.requiredNetworkType)
        assertEquals(WorkInfo.State.ENQUEUED, now.state)
        var calls = 0
        app.runOutbox = { calls++; SendRun.Retry }
        finishOpportunity(now)
        assertEquals(1, calls)
        assertEquals(WorkInfo.State.SUCCEEDED, opportunities().single().state)
        assertEquals(original, work().single())
        scheduler.onAppOpened()
        assertTrue(opportunities().any { it.id != now.id && it.state == WorkInfo.State.ENQUEUED })
    }

    @Test fun aHandoverDuringAnAttemptOnTheOldNetworkLeavesAFreshAttempt() {
        val scheduler = WorkOutboxScheduler(app)
        assertTrue(scheduler.afterSend(Duration.ZERO))
        duringAttempt(work().single()) {
            scheduler.onAppOpened()
            assertEquals(WorkInfo.State.RUNNING, work().single().state)
            assertEquals(listOf(WorkInfo.State.ENQUEUED), opportunities().map { it.state })
        }
    }

    @Test fun aHandoverDuringAnOpportunityGetsOneFollowUpEvenForRepeatedSignals() {
        val scheduler = WorkOutboxScheduler(app)
        delayedRequest()
        scheduler.onAppOpened()
        val active = opportunities().single()
        duringAttempt(active) {
            scheduler.onAppOpened()
            scheduler.onAppOpened()
            val requests = opportunities()
            assertEquals(WorkInfo.State.RUNNING, requests.single { it.id == active.id }.state)
            assertEquals(listOf(WorkInfo.State.BLOCKED), requests.filter { it.id != active.id }.map { it.state })
        }
    }

    @Test fun aDurableRunWaitsForAnOpportunityInsteadOfBackingOffFromContention() = runBlocking {
        delayedRequest()
        WorkOutboxScheduler(app).onAppOpened()
        val worker = TestListenableWorkerBuilder<OutboxWorker>(app).build()
        val entered = CountDownLatch(1)
        val durable = duringAttempt(opportunities().single()) {
            app.runOutbox = {
                entered.countDown()
                SendRun.Finished
            }
            val result = async(start = CoroutineStart.UNDISPATCHED) { worker.doWork() }
            assertFalse(entered.await(500, TimeUnit.MILLISECONDS))
            result
        }
        assertEquals(ListenableWorker.Result.success(), durable.await())
        assertEquals(0L, entered.count)
    }

    @Test fun sendDuringBackoffCanRunWithTheNewRecordAlreadyVisible() {
        val original = delayedRequest()
        val actions = actions(WorkOutboxScheduler(app))
        val id = actions.saveDraft(null, draft)!!
        assertTrue(actions.send(id, draft) is SendOutcome.Queued)
        val now = opportunities().single()
        assertEquals(WorkInfo.State.ENQUEUED, now.state)
        var visible = false
        app.runOutbox = { visible = outbox.hasWaiting(); SendRun.Finished }
        finishOpportunity(now)
        assertTrue(visible)
        assertEquals(original, work().single { it.id == original.id })
        assertEquals(draft, actions.undo(id))
    }

    @Test fun retryAndSendAgainDuringBackoffAskForAFreshAttemptOnlyAfterTheChange() {
        val scheduler = WorkOutboxScheduler(app)
        val actions = actions(scheduler)
        val refused = held { Attention.PushRefused("closed") }
        val uncertain = held { Attention.Uncertain(it) }
        delayedRequest()
        assertFalse(actions.retry(refused, Attention.PushRefused("a stale reason")))
        assertTrue(opportunities().isEmpty())
        assertTrue(actions.retry(refused, Attention.PushRefused("closed")))
        val first = opportunities().single()
        app.runOutbox = { SendRun.Retry }
        finishOpportunity(first)
        assertTrue(actions.sendAgain(uncertain))
        assertTrue(opportunities().any { it.id != first.id && it.state == WorkInfo.State.ENQUEUED })
    }

    @Test fun retryWaitsBehindAnExistingRun() {
        val scheduler = WorkOutboxScheduler(app)
        assertTrue(scheduler.afterSend(Duration.ofSeconds(5)))
        val first = work().single().id
        assertTrue(scheduler.afterSend(Duration.ZERO))
        val runs = work()
        assertEquals(2, runs.size)
        assertEquals(WorkInfo.State.ENQUEUED, runs.single { it.id == first }.state)
        val second = runs.single { it.id != first }
        assertEquals(WorkInfo.State.BLOCKED, second.state)
        assertEquals(0L, second.initialDelayMillis)
        assertEquals(NetworkType.CONNECTED, second.constraints.requiredNetworkType)
    }

    @Test fun afterACancelledRunSendStartsAFreshOne() {
        val scheduler = WorkOutboxScheduler(app)
        assertTrue(scheduler.afterSend(Duration.ofSeconds(5)))
        val cancelled = work().single().id
        WorkManager.getInstance(app).cancelUniqueWork(OUTBOX_WORK).result.get()
        assertEquals(WorkInfo.State.CANCELLED, work().single().state)
        assertTrue(scheduler.afterSend(Duration.ZERO))
        val fresh = work().single()
        assertNotEquals(cancelled, fresh.id)
        assertEquals(WorkInfo.State.ENQUEUED, fresh.state)
    }

    @Test fun afterSendWaitsForItsOperationAndRefusesOnFailure() {
        val operations = ArrayDeque<TestOperation>()
        val asked = Collections.synchronizedList(mutableListOf<String>())
        val scheduler = WorkOutboxScheduler { name, policy, _ ->
            asked += "$name $policy"
            synchronized(operations) { operations.removeFirst() }
        }

        // Pending: the caller blocks until the operation completes, then confirms.
        val pending = TestOperation()
        operations += pending
        val answer = AtomicReference<Boolean>()
        val caller = thread { answer.set(scheduler.afterSend(Duration.ofSeconds(5))) }
        val deadline = System.nanoTime() + 30 * second
        while (caller.state != Thread.State.WAITING && caller.state != Thread.State.TIMED_WAITING) {
            check(caller.isAlive && System.nanoTime() - deadline < 0) { "afterSend returned without waiting" }
            Thread.sleep(5)
        }
        assertNull(answer.get())
        pending.done.complete(Operation.SUCCESS)
        caller.join(30_000)
        assertEquals(true, answer.get())
        assertEquals(listOf("$OUTBOX_WORK ${ExistingWorkPolicy.APPEND_OR_REPLACE}"), asked)

        // A failed operation refuses.
        val failed = TestOperation()
        failed.done.completeExceptionally(IllegalStateException("the work store is full"))
        operations += failed
        assertFalse(scheduler.afterSend(Duration.ZERO))

        // A seam that throws refuses, and opening the app does not throw either.
        val broken = WorkOutboxScheduler { _, _, _ -> throw IllegalStateException("WorkManager could not start") }
        assertFalse(broken.afterSend(Duration.ofSeconds(5)))
        broken.onAppOpened()

        // The actions then write nothing.
        val confirming = RecordingScheduler()
        val retried = held { Attention.PushRefused("Posts are closed today") }
        val id = actions(confirming).saveDraft(null, draft)!!
        val brokenActions = actions(broken)
        assertEquals(SendOutcome.NotScheduled, brokenActions.send(id, draft))
        assertEquals(Unfinished, state(id))
        assertFalse(brokenActions.retry(retried, Attention.PushRefused("Posts are closed today")))
        assertEquals(NeedsAttention(Attention.PushRefused("Posts are closed today")), state(retried))
    }

    @Test fun aRunStartsAfterTheRecordIsVisible() {
        app.runOutbox = { SendRun.Finished }
        fun assertAWorkIsLeft() = assertTrue(work().toString(), work().any { !it.state.isFinished })

        val id = outbox.saveDraft(null, draft)!!
        val send = actions(FinishingFirst()).send(id, draft)
        assertTrue(send.toString(), send is SendOutcome.Queued)
        assertAWorkIsLeft()

        val refused = held { Attention.PushRefused("Posts are closed today") }
        assertTrue(actions(FinishingFirst()).retry(refused, Attention.PushRefused("Posts are closed today")))
        assertAWorkIsLeft()

        val uncertain = held { Attention.Uncertain(it) }
        assertTrue(actions(FinishingFirst()).sendAgain(uncertain))
        assertAWorkIsLeft()
    }

    @Test fun workerMapsTheRunOutcome() {
        assertEquals(ListenableWorker.Result.success(), outcome { SendRun.Finished })
        assertEquals(ListenableWorker.Result.retry(), outcome { SendRun.Retry })
        assertEquals(ListenableWorker.Result.retry(), outcome { throw IllegalStateException("the store broke") })
        assertEquals(ListenableWorker.Result.retry(), outcome { throw GitError.Unexpected(InterruptedIOException()) })
        assertThrows(CancellationException::class.java) { outcome { throw CancellationException("the run was stopped") } }
    }

    @Test fun appOpenedSchedulesOnlyWithWaitingItems() {
        val container = app.container
        container.onAppOpened()
        assertEquals(emptyList<String>(), app.scheduler.calls)
        val id = container.outbox.saveDraft(null, draft)!!
        container.onAppOpened()
        assertEquals(emptyList<String>(), app.scheduler.calls)
        val prepared = PostFile.prepare(workedExample, draft, time)
        val destination = Destination(address, "main")
        assertTrue(container.outbox.queue(id, draft, prepared, time, destination, emptyList()) is QueueResult.Queued)
        container.onAppOpened()
        assertEquals(listOf("onAppOpened"), app.scheduler.calls)
    }

    @Test fun containerCreationDoesNotCreateTheScheduler() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var created = 0
        val container = object : AppContainer(app, { key }) {
            override fun createOutboxScheduler(): OutboxScheduler {
                created++
                return RecordingScheduler()
            }
        }
        assertEquals(0, created)
        container.onAppOpened()
        assertEquals(0, created)
    }

    @Test fun anEarlyTimerLeavesANewTimerEvenWhileRunningAndNeverBlocksAnotherPost() {
        app.useWorkManager = true
        val box = app.container.outbox
        val actions = OutboxActions(box, sites, { cache }, app.container.outboxScheduler) { time }
        val due = OffsetDateTime.now().plusHours(2)
        fun schedule(at: OffsetDateTime): String {
            val id = actions.saveDraft(null, draft)!!
            assertTrue(actions.send(id, draft, at) is SendOutcome.Queued)
            return id
        }
        fun timers() = WorkManager.getInstance(app).getWorkInfosForUniqueWork("$OUTBOX_WORK.wake")
            .get().filterNot { it.state.isFinished }
        fun fire(request: WorkInfo) {
            WorkManagerTestInitHelper.getTestDriver(app)!!.setInitialDelayMet(request.id)
            awaitSuccess(request)
        }

        val later = schedule(due.plusYears(20))
        val far = timers().single()
        assertTrue(far.initialDelayMillis > Duration.ofDays(7000).toMillis())
        val earlier = schedule(due)
        val first = timers().single()
        assertEquals(WorkInfo.State.ENQUEUED, first.state)
        assertEquals(NetworkType.NOT_REQUIRED, first.constraints.requiredNetworkType)
        assertTrue(first.initialDelayMillis in 7_000_000L..7_200_000L)
        fire(first)
        val next = timers().single()
        assertNotEquals(first.id, next.id)
        assertEquals(WorkInfo.State.ENQUEUED, next.state)
        assertTrue(next.initialDelayMillis in 7_000_000L..7_200_000L)
        assertEquals(EditResult.Opened(draft), box.edit(earlier))
        fire(next)
        assertTrue(timers().single().initialDelayMillis > Duration.ofDays(7000).toMillis())
        assertTrue(actions.discard(later))
        assertTrue(timers().isEmpty())
        assertTrue(work().isEmpty())
        assertTrue(opportunities().isEmpty())
    }

    @Test fun dueWorkCanStartDuringBackoffWithoutCancellingTheRetry() {
        app.useWorkManager = true
        val past = OffsetDateTime.now().minusHours(1)
        val old = Outbox(File(app.filesDir, "$SITE_DIR/outbox"), { now }, now = {
            past.minusMinutes(2).toInstant().toEpochMilli()
        })
        val api = OutboxActions(old, sites, { cache }, WorkOutboxScheduler(app)) { time }
        val id = api.saveDraft(null, draft)!!
        assertTrue(api.send(id, draft, past) is SendOutcome.Queued)
        val original = delayedRequest()
        // The timer has to find the persisted request in a new container.
        val timer = WorkManager.getInstance(app).getWorkInfosForUniqueWork("$OUTBOX_WORK.wake").get().single()
        WorkManagerTestInitHelper.getTestDriver(app)!!.setInitialDelayMet(timer.id)
        awaitSuccess(timer)
        assertTrue(app.container.outbox.hasReady())
        assertEquals(original, work().single { it.id == original.id })
        assertEquals(WorkInfo.State.BLOCKED, work().single { it.id != original.id }.state)
        val fresh = opportunities().single()
        assertEquals(WorkInfo.State.ENQUEUED, fresh.state)
        assertEquals(0L, fresh.initialDelayMillis)
        assertEquals(NetworkType.CONNECTED, fresh.constraints.requiredNetworkType)
    }

    @Test fun aTimerFiringDuringAPushLeavesWorkAfterIt() {
        val scheduler = WorkOutboxScheduler(app)
        assertTrue(scheduler.afterSend(Duration.ZERO))
        val original = work().single()
        duringAttempt(original) {
            assertTrue(scheduler.onDue())
            assertEquals(WorkInfo.State.RUNNING, work().single { it.id == original.id }.state)
            assertEquals(WorkInfo.State.BLOCKED, work().single { it.id != original.id }.state)
            assertEquals(WorkInfo.State.ENQUEUED, opportunities().single().state)
        }
        assertEquals(WorkInfo.State.ENQUEUED, work().single { it.id != original.id }.state)
    }

    @Test fun farFuturePostsCannotExhaustTheSystemSlotsForNearerOrImmediateWork() {
        app.useWorkManager = true
        val box = app.container.outbox
        val actions = OutboxActions(box, sites, { cache }, app.container.outboxScheduler) { time }
        val origin = OffsetDateTime.now()
        fun schedule(hours: Long): String {
            val id = actions.saveDraft(null, draft)!!
            assertTrue(actions.send(id, draft, origin.plusHours(hours)) is SendOutcome.Queued)
            return id
        }
        fun timers() = WorkManager.getInstance(app).getWorkInfosByTag(OutboxWakeWorker::class.java.name)
            .get().filterNot { it.state.isFinished }
        val far = (24L..48L).map { schedule(it) }
        val closest = schedule(1)
        val middle = schedule(2)
        assertEquals(1, timers().size)
        assertTrue(timers().single().initialDelayMillis in 3_500_000L..3_600_000L)
        val immediate = actions.saveDraft(null, draft)!!
        assertTrue(actions.send(immediate, draft) is SendOutcome.Queued)
        assertTrue(work().any { it.state == WorkInfo.State.ENQUEUED })
        assertTrue(actions.discard(closest))
        assertTrue(timers().single().initialDelayMillis in 7_000_000L..7_200_000L)
        assertEquals(EditResult.Opened(draft), actions.edit(middle))
        assertTrue(timers().single().initialDelayMillis in 86_000_000L..86_400_000L)
        for (id in far.reversed()) assertTrue(actions.discard(id))
        assertTrue(timers().isEmpty())
    }

    @Test fun connectedWorkerRearmsAPostThatHasBecomeFutureAgainAfterHandoff() {
        val box = app.container.outbox
        val api = OutboxActions(box, sites, { cache }, app.scheduler) { time }
        val id = api.saveDraft(null, draft)!!
        val due = OffsetDateTime.now().plusHours(2)
        assertTrue(api.send(id, draft, due) is SendOutcome.Queued)
        app.scheduler.calls.clear()
        // The timer already handed off, but the wall clock now puts the post two hours ahead.
        assertEquals(ListenableWorker.Result.success(), outcome { SendRun.Finished })
        assertTrue(app.scheduler.calls.single().startsWith("wake "))
        app.scheduler.confirms = false
        assertEquals(ListenableWorker.Result.retry(), outcome { SendRun.Finished })
        assertFalse(box.hasReady())
    }

    @Test fun anOpportunityThatOutlivesTheDurableChainLeavesOneRetryOnFailure() {
        app.useWorkManager = true
        val manager = WorkManager.getInstance(app)
        val name = "$OUTBOX_WORK.opportunity"
        repeat(2) { index ->
            if (index == 0) app.runOutbox = { error("the store broke") } else app.runOutbox = { SendRun.Retry }
            val request = OneTimeWorkRequest.Builder(OutboxWorker::class.java).addTag(name)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            manager.enqueueUniqueWork(name, ExistingWorkPolicy.APPEND_OR_REPLACE, request).result.get()
            finishOpportunity(opportunities().single { it.id == request.id })
            assertEquals(WorkInfo.State.ENQUEUED, work().single().state)
        }
        assertTrue(opportunities().all { it.state == WorkInfo.State.SUCCEEDED })
    }

    @Test fun openingsWithOverdueAndLaterPostsCoalesceEvenDuringBackoff() {
        var wall = time.toInstant().toEpochMilli()
        val box = Outbox(File(app.filesDir, "mixed"), { now }, now = { wall })
        val scheduler = WorkOutboxScheduler(app)
        val api = OutboxActions(box, sites, { cache }, scheduler) { time }
        for (hours in 1L..2L) {
            val id = api.saveDraft(null, draft)!!
            assertTrue(api.send(id, draft, time.plusHours(hours)) is SendOutcome.Queued)
        }
        wall += 3_600_000L
        val original = delayedRequest()
        repeat(10) { box.recoverDelivery { scheduler } }
        assertEquals(listOf(original), work())
        assertEquals(WorkInfo.State.ENQUEUED, opportunities().single().state)
        val timers = WorkManager.getInstance(app).getWorkInfosForUniqueWork("$OUTBOX_WORK.wake").get()
        assertEquals(3_600_000L, timers.single { !it.state.isFinished }.initialDelayMillis)
    }
}
