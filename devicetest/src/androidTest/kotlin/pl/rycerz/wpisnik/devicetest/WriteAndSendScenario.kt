package pl.rycerz.wpisnik.devicetest

import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The write-send scenario's three instrumented phases. The driver runs them in order on one emulator, after
 * SetupAndReadScenario's key and read phases: `send` online, `queued` with the emulator's default network gone, and
 * `delivered` once it is back. Between the phases the driver reads the fixture's site.git itself. Every wait has a
 * deadline; a failed check says what was on screen.
 */
@RunWith(AndroidJUnit4::class)
class WriteAndSendScenario {
    private val args get() = InstrumentationRegistry.getArguments()
    private val ui by lazy { AppDriver(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())) }

    private fun phase(name: String, checks: CheckLog.() -> Unit) {
        val nonce = args.getString("nonce")?.takeIf { it.matches(Regex("[0-9A-Za-z-]{1,64}")) } ?: "invalid"
        val log = CheckLog { Log.i("WpisnikCheck", it) }
        log.line("WPISNIK-START scenario-$name pid=${Process.myPid()} nonce=$nonce")
        log.checks()
        log.done()
        assertEquals("failed checks in $name", log.total, log.passed)
    }

    private fun onScreen() = "on screen: ${ui.screen()}"

    private fun freshLaunch() {
        check(ui.sh("am force-stop $APP_PACKAGE").isBlank())
        ui.launch()
    }

    /** Home with its site rows, then the new-post button and the empty composer with its placeholder. */
    private fun openComposer() {
        ui.waitResText("post-row", 20_000)
        ui.tapDesc(NEW_POST)
        ui.waitText(PLACEHOLDER, 10_000)
    }

    /** Types [text] into the composer and taps Send once the live check has enabled it for this text. */
    private fun writeAndSend(text: String) {
        ui.typeInto("composer-text", text)
        require(ui.await(10_000) { ui.hasText(text) }) { "typed text not shown; ${onScreen()}" }
        ui.tapEnabled("composer-send")
    }

    /**
     * Watches the composer until it closes. While Send is busy it is one accessible button: the control that says
     * Sending, with its label and no separate node for its ring. Returns what was seen of the busy Send.
     */
    private fun busySendUntilClosed(): String {
        var seen = "busy Send not observed"
        val closed = ui.await(20_000) {
            ui.busySend()?.let { seen = it }
            !ui.hasRes("composer-text")
        }
        require(closed) { "composer did not close; ${onScreen()}" }
        return seen
    }

    @Test fun send() = phase("send") {
        check(1, "composer-open") {
            freshLaunch()
            openComposer()
            "composer open, placeholder shown"
        }
        check(2, "author-asked") {
            writeAndSend(FERRY)
            ui.waitText(AUTHOR_HELP, 20_000)
            val focused = ui.await(5_000) { ui.isFocused("author-name") }
            "author dialog with its help sentence; Name field focused: $focused"
        }
        check(3, "queued-with-undo") {
            ui.typeInto("author-name", AUTHOR)
            ui.typeInto("author-email", EMAIL)
            ui.tapReady(SAVE)
            val busy = busySendUntilClosed()
            // The bar's time is 5 seconds from Send.
            require(ui.await(5_000) { SENDING in ui.cardRowWords(FERRY) && ui.hasText(UNDO) }) {
                "card row ${ui.cardRowWords(FERRY)} and the Undo bar not seen together; ${onScreen()}"
            }
            "card row says Sending, the bar offers Undo; $busy"
        }
        check(4, "sent-row") {
            require(ui.await(120_000) { ui.siteRowContains(FERRY, SENT) && !ui.hasText(ON_PHONE) }) {
                "no site row marked Sent for the post, or the card is still there; ${onScreen()}"
            }
            "site row marked Sent, the card gone"
        }
    }

    @Test fun queued() = phase("queued") {
        check(1, "composer-offline") {
            freshLaunch()
            openComposer()
            writeAndSend(RAIN)
            // The author is known now: Send goes straight back to Home.
            require(ui.await(20_000) {
                check(!ui.hasText(AUTHOR_HELP)) { "the author dialog opened; ${onScreen()}" }
                !ui.hasRes("composer-text")
            }) { "composer did not close; ${onScreen()}" }
            "sent without the author dialog"
        }
        check(2, "waiting-snackbar") {
            require(ui.await(5_000) { ui.hasText(WILL_SEND) && ui.hasText(UNDO) }) {
                "no bar saying it will send when online, with Undo; ${onScreen()}"
            }
            "the bar says it will send when online and offers Undo"
        }
        check(3, "waiting-chip") {
            require(ui.waitGone(15_000) { ui.hasText(UNDO) }) { "the Undo bar stayed; ${onScreen()}" }
            require(WAITING in ui.cardRowWords(RAIN) && !ui.hasText(UNDO)) {
                "card row ${ui.cardRowWords(RAIN)}; ${onScreen()}"
            }
            "card row waiting for connection, no Undo; after locking and unlocking: ${lockedAndUnlocked()}"
        }
    }

    /** Locks and unlocks the screen, then reads the card row again: the pending post is still shown as waiting. */
    private fun lockedAndUnlocked(): String {
        ui.sh("input keyevent KEYCODE_SLEEP")
        if (!ui.await(10_000) { "mWakefulness=Asleep" in ui.sh("dumpsys power") }) return "screen did not lock"
        ui.sh("input keyevent KEYCODE_WAKEUP && wm dismiss-keyguard")
        if (!ui.await(10_000) { "mWakefulness=Awake" in ui.sh("dumpsys power") }) return "screen did not wake"
        val shown = ui.await(10_000) { WAITING in ui.cardRowWords(RAIN) && !ui.hasText(UNDO) }
        return if (shown) "still waiting, no Undo" else "not shown as waiting (${ui.cardRowWords(RAIN)}); ${onScreen()}"
    }

    /**
     * Only for a failed delivery: what the screen shows then, and whether a second relaunch lists the post. The check
     * has failed already; this tells a post that never left the phone from one Home did not show.
     */
    private fun afterTimeout(): String {
        val card = if (ui.hasText(ON_PHONE)) "card shown ${ui.cardRowWords(RAIN)}" else "card gone"
        val row = when {
            ui.siteRowContains(RAIN, SENT) -> "row marked Sent"
            RAIN in ui.rowTitles() -> "row without Sent"
            else -> "no row"
        }
        freshLaunch()
        val again = ui.await(30_000) { ui.siteRowContains(RAIN, SENT) }
        return "at the deadline: $card, $row; after a second relaunch the row marked Sent is ${if (again) "shown" else "not shown"}"
    }

    @Test fun delivered() = phase("delivered") {
        check(1, "sent-after-reconnect") {
            freshLaunch()
            val started = SystemClock.elapsedRealtime()
            val shown = ui.await(180_000) { !ui.hasText(ON_PHONE) && ui.siteRowContains(RAIN, SENT) }
            require(shown) { "the card is still there or the post has no site row marked Sent; ${onScreen()}; ${afterTimeout()}" }
            "card gone, site row marked Sent after ${(SystemClock.elapsedRealtime() - started) / 1000} s"
        }
        check(2, "both-rows") {
            val rows = ui.rowTitles()
            require(rows.take(2) == listOf(RAIN, FERRY)) { "first site rows: $rows; ${onScreen()}" }
            "the second post above the first"
        }
    }

    private companion object {
        const val FERRY = "Ferry at dawn. The harbour was quiet."
        const val RAIN = "Rain on the pier. Nobody fished."
        const val AUTHOR = "Ola Example"
        const val EMAIL = "ola@example.org"
        const val NEW_POST = "New post"
        const val PLACEHOLDER = "Write your post"
        const val AUTHOR_HELP = "Every post is saved under a name. Set yours once."
        const val SAVE = "Save"
        const val SENDING = "Sending"
        const val UNDO = "Undo"
        const val SENT = "Sent"
        const val WILL_SEND = "Will send when you are online"
        const val WAITING = "Waiting for connection"
        const val ON_PHONE = "On this phone"
    }
}
