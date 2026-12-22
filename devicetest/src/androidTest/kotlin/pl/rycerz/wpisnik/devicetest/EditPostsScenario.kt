package pl.rycerz.wpisnik.devicetest

import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Each phase starts after the driver has stopped the app and checked the previous server tip. */
@RunWith(AndroidJUnit4::class)
class EditPostsScenario {
    private val ui by lazy { AppDriver(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())) }

    private fun phase(name: String, checks: CheckLog.() -> Unit) {
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("nonce"))
        require(nonce.matches(Regex("[0-9A-Za-z-]{1,64}")))
        val log = CheckLog { Log.i("WpisnikCheck", it) }
        log.line("WPISNIK-START scenario-$name pid=${Process.myPid()} nonce=$nonce")
        log.checks()
        log.done()
        assertEquals("failed checks in $name", log.total, log.passed)
    }

    private fun await(ms: Long = 20_000, matches: () -> Boolean) {
        require(ui.await(ms, matches)) { "unexpected screen: ${ui.screen()}" }
    }

    private fun fields(title: String) {
        ui.waitText("Update")
        require(ui.waitResText("composer-text").contains("This is a fixture post."))
        await { ui.hasRes("original-edit-0") && ui.hasRes("original-edit-1") }
        if (!ui.hasRes("composer-title")) ui.tapEnabled("composer-title-line")
        assertEquals(title, ui.waitResText("composer-title"))
        assertEquals("Entry 12", ui.waitResText("composer-description"))
    }

    @Test fun edit() = phase("edit") {
        check(1, "opened-original") {
            ui.launch()
            ui.tap("Post 12")
            fields("Post 12")
            ui.tapDesc("Close")
            await { "Post 12" in ui.rowTitles() && ui.queueEmpty() }
            ui.tap("Post 12")
            fields("Post 12")
            "opened both photos offline and closed without leaving a draft"
        }
        check(2, "saved-edit") {
            ui.typeInto("composer-title", TITLE)
            await { ui.hasText(TITLE) }
            ui.tapDesc("Close")
            await { "Post 12" in ui.rowTitles() }
            ui.openPhone()
            await { "Unfinished" in ui.cardRowWords(TITLE) }
            "unfinished change and original post both visible"
        }
    }

    @Test fun reopen() = phase("reopen") {
        check(1, "restored-edit") {
            ui.launch()
            ui.openPhone()
            ui.tap(TITLE)
            fields(TITLE)
            "saved edit reopened with its original description and body"
        }
        check(2, "queued-update") {
            ui.tapEnabled("composer-send")
            await { "Waiting for connection" in ui.cardRowWords(TITLE) && ui.hasText("Undo") }
            "update queued offline with Undo"
        }
    }

    @Test fun conflict() = phase("conflict") {
        check(1, "conflict-held") {
            ui.launch()
            ui.openPhone()
            await(120_000) { "Changed on site" in ui.cardRowWords(TITLE) && ui.hasText("Resolve") }
            "the update stopped at the changed version"
        }
        check(2, "conflict-choices") {
            ui.tap("Resolve")
            ui.waitText("Post changed on the site")
            ui.waitText("Keep as a new post")
            ui.waitText("Drop my changes")
            ui.waitText("Overwrite the site version")
            "all choices offered before any replacement"
        }
    }

    @Test fun overwrite() = phase("overwrite") {
        check(1, "confirm-overwrite") {
            ui.launch()
            ui.openPhone()
            ui.tap("Resolve")
            ui.waitText("Choose what to do with your version of “$TITLE”.")
            ui.tapReady("Overwrite the site version")
            ui.openTimeline()
            "confirmed replacement of the conflicting version"
        }
        check(2, "site-updated") {
            await(120_000) {
                ui.siteRowContains(TITLE, "Sent") && ui.queueEmpty() && "Post 12" !in ui.rowTitles()
            }
            "site row has its new title and Sent mark"
        }
    }

    @Test fun delete() = phase("delete") {
        check(1, "confirm-delete") {
            ui.launch()
            ui.tapDesc("Options for $TITLE")
            ui.tap("Delete")
            ui.waitText("Delete this post?")
            ui.waitText("This will remove “$TITLE” from the site and may remove photos no other post uses.")
            ui.tapReady("Delete")
            ui.openPhone()
            await { "Deleting" in ui.cardRowWords(TITLE) && ui.hasText("Undo") }
            ui.openTimeline()
            "named deletion queued with Undo"
        }
        check(2, "site-deleted") {
            await(120_000) {
                ui.queueEmpty() && !ui.hasText(TITLE) && "Post 11" in ui.rowTitles() &&
                    "Ferry at dawn. The harbour was quiet." in ui.rowTitles()
            }
            "the edited post disappeared and the adjacent site posts remain"
        }
    }

    private companion object {
        const val TITLE = "Low tide"
    }
}
