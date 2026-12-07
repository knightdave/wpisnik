package pl.rycerz.wpisnik

import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.rycerz.wpisnik.core.post.PostDraft
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.outbox.Destination
import pl.rycerz.wpisnik.outbox.QueueResult
import java.time.OffsetDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = TestWpisnikApp::class)
class AppOpenedTest {
    private val app = ApplicationProvider.getApplicationContext<TestWpisnikApp>()

    /** Every start of the screen, then the check it handed to the process: the scheduler calls so far. */
    private fun ActivityScenario<MainActivity>.calls(): List<String> {
        app.awaitProcessWork()
        return app.scheduler.calls.toList()
    }

    @Test fun everyStartOfTheScreenChecksAWaitingOutbox() {
        val draft = PostDraft("Rain over the old bridge. The square was empty.\n\n#Bridge\n", "src/content/post", language = "en")
        val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
        val outbox = app.container.outbox
        val id = outbox.saveDraft(null, draft)!!
        val queued = outbox.queue(id, draft, PostFile.prepare(workedExample, draft, time), time,
            Destination("git@git.example.org:ola/blog.git", "main"), emptyList())
        assertTrue(queued is QueueResult.Queued)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertEquals(listOf("onAppOpened"), scenario.calls())
            scenario.moveToState(Lifecycle.State.CREATED)        // stopped, in the background
            assertEquals(listOf("onAppOpened"), scenario.calls())
            scenario.moveToState(Lifecycle.State.RESUMED)        // back in the foreground
            assertEquals(List(2) { "onAppOpened" }, scenario.calls())
            scenario.recreate()
            assertEquals(List(3) { "onAppOpened" }, scenario.calls())
        }
    }

    @Test fun anEmptyOutboxSchedulesNothing() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.recreate()
            assertEquals(emptyList<String>(), scenario.calls())
        }
    }
}
