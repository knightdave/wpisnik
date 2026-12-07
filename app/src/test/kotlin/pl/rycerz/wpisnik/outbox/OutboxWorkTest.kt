package pl.rycerz.wpisnik.outbox

import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.workedExample
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.CancellationException
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = TestWpisnikApp::class)
class OutboxWorkTest {
    private val app = ApplicationProvider.getApplicationContext<TestWpisnikApp>()
    private val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
    private val draft = PostDraft("Rain over the old bridge. The square was empty.\n\n#Bridge\n", "src/content/post", language = "en")

    @Before fun startWorkManager() {
        val configuration = Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, configuration)
    }

    @After fun closeWorkManager() {
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    private fun work(): List<WorkInfo> = WorkManager.getInstance(app).getWorkInfosForUniqueWork(OUTBOX_WORK).get()

    private fun outcome(run: (AppContainer) -> SendRun): ListenableWorker.Result {
        app.runOutbox = run
        val worker = TestListenableWorkerBuilder<OutboxWorker>(app).build()
        return runBlocking { worker.doWork() }
    }

    @Test fun afterSendConfirmsOneConnectedRunWithItsDelay() {
        assertTrue(WorkOutboxScheduler(app).afterSend(Duration.ofSeconds(5)))
        val run = work().single()
        assertEquals(NetworkType.CONNECTED, run.constraints.requiredNetworkType)
        assertEquals(5000L, run.initialDelayMillis)
        assertEquals(WorkInfo.State.ENQUEUED, run.state)
        assertEquals(OutboxWorker::class.java.name, run.workerClassName)
    }

    @Test fun appOpenedKeepsAnExistingRun() {
        val scheduler = WorkOutboxScheduler(app)
        assertTrue(scheduler.afterSend(Duration.ofSeconds(5)))
        val id = work().single().id
        scheduler.onAppOpened()
        assertEquals(listOf(id), work().map { it.id })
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

    @Test fun workerMapsTheRunOutcome() {
        assertEquals(ListenableWorker.Result.success(), outcome { SendRun.Finished })
        assertEquals(ListenableWorker.Result.retry(), outcome { SendRun.Retry })
        assertEquals(ListenableWorker.Result.retry(), outcome { throw IllegalStateException("the store broke") })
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
        val destination = Destination("git@git.example.org:ola/blog.git", "main")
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
}
