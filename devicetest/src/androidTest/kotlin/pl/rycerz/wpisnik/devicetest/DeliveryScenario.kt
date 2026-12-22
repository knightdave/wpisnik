package pl.rycerz.wpisnik.devicetest

import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/** Only the isolated test site's scheduler and the system pickers are involved. */
@RunWith(AndroidJUnit4::class)
class DeliveryScenario {
    private val device by lazy { UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()) }
    private val ui by lazy { AppDriver(device) }

    private fun phase(name: String, checks: CheckLog.() -> Unit) {
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("nonce"))
        require(nonce.matches(Regex("[0-9A-Za-z-]{1,64}")))
        val log = CheckLog { Log.i("WpisnikCheck", it) }
        log.line("WPISNIK-START scenario-$name pid=${Process.myPid()} nonce=$nonce")
        log.checks()
        log.done()
        assertEquals("failed checks in $name", log.total, log.passed)
    }

    private fun expect(ms: Long = 15_000, until: () -> Boolean) {
        require(ui.await(ms, until)) { "unexpected screen ${ui.screen()}" }
    }

    private fun open(text: String) {
        ui.openTimeline()
        ui.tapDesc("New post")
        ui.waitText("Write your post")
        ui.typeInto("composer-text", text)
        expect { ui.hasText(text) }
    }

    private fun ahead(minutes: Long) = ZonedDateTime.now().truncatedTo(ChronoUnit.MINUTES).plusMinutes(minutes)

    private fun schedule(text: String, time: ZonedDateTime) {
        open(text)
        val day = time.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(Locale.US))
        val label = "$day around " + time.format(DateTimeFormatter.ofPattern("HH:mm", Locale.US))
        ui.tapEnabled("composer-time")
        ui.tap("Pick date and time")
        val initial = ZonedDateTime.now().plusHours(1).toLocalDate()
        if (initial != time.toLocalDate()) {
            if (initial.month != time.month) ui.tapResource("android:id/prev")
            ui.selectDay(time.dayOfMonth)
        }
        ui.tapResource("android:id/button1")
        ui.tapResource("android:id/toggle_mode")
        ui.typeInto("android:id/input_hour", time.hour.toString())
        ui.typeInto("android:id/input_minute", time.minute.toString())
        ui.tapResource("android:id/button1")
        ui.waitText(label)
        ui.tapEnabled("composer-send")
        ui.waitText("Scheduled for later")
        val pattern = if (time.year == ZonedDateTime.now().year) "d MMM" else "d MMM yyyy"
        val rowDay = time.format(DateTimeFormatter.ofPattern(pattern, Locale.US))
        val rowLabel = "$rowDay around " + time.format(DateTimeFormatter.ofPattern("HH:mm", Locale.US))
        ui.openPhone()
        expect { ui.hasText("Undo") && ui.cardRowWords(text).any { rowLabel in it } }
    }

    private fun keepDraft(text: String) {
        ui.waitText("Time removed. Choose a new time to send later.")
        require(ui.waitResText("composer-text").trim() == text)
        require(ui.hasText("Send") && !ui.hasDesc("Remove time"))
        ui.tapDesc("Close")
        expect { "Unfinished" in ui.cardRowWords(text) }
    }

    @Test fun keyboard() = phase("keyboard") {
        val keys = SoftwareKeyboard(device, ui)
        var word = ""
        check(1, "software-keys") {
            ui.launch()
            ui.waitResText("post-row", 20_000)
            ui.tapDesc("New post")
            ui.waitText("Write your post")
            val ime = keys.identify(firstOpen = true)
            for ((i, letter) in "wave".withIndex()) {
                keys.tap(letter)
                word = keys.assertText("wave".take(i + 1), ignoreCase = true)
            }
            "$ime tapped=$word"
        }
        check(2, "style-word") {
            ui.tapEnabled("composer-format")
            expect { ui.hasRes("format-controls") }
            keys.select(0, word.length)
            ui.tapDesc("Bold")
            val text = keys.assertText("**$word**")
            "selection through Android accessibility, Bold on screen, source=$text"
        }
        check(3, "correct-word") {
            keys.select(2 + word.length)
            keys.tap('\b')
            word = word.dropLast(1)
            keys.assertText("**$word**")
            keys.tap('y')
            word += "y"
            val text = keys.assertText("**$word**")
            "keyboard backspace and y, source=$text"
        }
        check(4, "delete-mark") {
            keys.select(4 + word.length)
            keys.tap('\b')
            val text = keys.assertText("**$word*")
            "keyboard backspace removed one closing star, source=$text"
        }
        check(5, "move-cursor") {
            val text = "**$word*"
            for (at in text.length downTo 0) keys.select(at)
            for (at in 1..text.length) keys.select(at)
            keys.assertText(text)
            keys.select(0, text.length)
            keys.tap('\b')
            ui.waitText("Write your post")
            "all source offsets both ways via accessibility, keyboard deleted selection"
        }
        check(6, "edit-link") {
            keys.tap('w')
            val label = keys.assertText("w", ignoreCase = true)
            keys.select(0, 1)
            ui.tapDesc("Link")
            keys.assertText("[$label]()")
            keys.assertSelection(4)
            keys.tap('a')
            val link = keys.assertText("[$label](a)", ignoreCase = true)
            keys.select(1)
            ui.tapDesc("Link")
            keys.assertSelection(4, 5)
            keys.tap('b')
            word = keys.assertText("[$label](b)", ignoreCase = true)
            "replaced address in $link, source=$word"
        }
        check(7, "arrow-keys") {
            keys.select(word.length)
            require(device.pressDPadLeft())
            keys.assertSelection(word.lastIndex)
            require(device.pressDPadRight())
            keys.assertSelection(word.length)
            keys.assertText(word)
            "D-pad events crossed the closing parenthesis in both directions"
        }
        check(8, "wide-keyboard") {
            val size = try {
                device.setOrientationLeft()
                expect { device.displayWidth > device.displayHeight && ui.hasText(word) }
                ui.tapResource("composer-text")
                val geometry = keys.landscape()
                keys.assertText(word)
                geometry
            } finally {
                device.setOrientationNatural()
                device.unfreezeRotation()
            }
            expect { device.displayHeight > device.displayWidth && ui.hasText(word) }
            ui.tapResource("composer-text")
            keys.identify()
            keys.select(0, word.length)
            keys.tap('\b')
            ui.waitText("Write your post")
            ui.tapDesc("Close")
            expect { ui.hasRes("post-row") && ui.queueEmpty() }
            size
        }
    }

    @Test fun withdraw() = phase("withdraw") {
        val cancelled = "River crossing. This must not reach the site."
        val edited = "River bend. This must stay on the phone."
        check(1, "undo-time") {
            ui.launch()
            val due = ahead(3)
            schedule(cancelled, due)
            ui.tap("Undo")
            keepDraft(cancelled)
            "cancelled=${due.toEpochSecond()}"
        }
        val due = ahead(3)
        check(2, "edit-time") {
            schedule(edited, due)
            // The test can only wait for old jobs to drain if it can see registered work.
            require(registeredJobs().isNotEmpty()) { "no scheduled work visible after setting a time" }
            expect { !ui.hasText("Undo") }
            // The Undo bar can disappear before the scheduled row accepts Edit.
            ui.tapReady(edited)
            ui.tap("Keep scheduled")
            expect { !ui.hasText("Keep scheduled") && ui.cardRowWords(edited).any { "around" in it } }
            ui.tapReady(edited)
            ui.tap("Remove time and edit")
            keepDraft(edited)
            "edited=${due.toEpochSecond()}"
        }
        check(3, "still-drafts") {
            val until = due.toEpochSecond() + 15
            expect(220_000) { System.currentTimeMillis() / 1000 >= until }
            val drafts = listOf(cancelled, edited)
            require(drafts.all { "Unfinished" in ui.cardRowWords(it) }) { ui.screen() }
            val observed = System.currentTimeMillis() / 1000
            // Clear only the throwaway fixture drafts after proving they are still editable.
            for (text in drafts) {
                ui.tap(text)
                require(ui.waitResText("composer-text") == text)
                require(ui.hasText("Send") && !ui.hasDesc("Remove time"))
                ui.typeInto("composer-text", "")
                ui.waitText("Write your post")
                ui.tapDesc("Close")
                expect { ui.hasText("On this phone") && ui.cardRowWords(text).isEmpty() }
            }
            expect { ui.queueEmpty() }
            "retained=$observed"
        }
    }

    @Test fun schedule() = phase("schedule") {
        val later = ahead(6)
        val earlier = later.minusMinutes(1)
        check(1, "later-first") {
            ui.launch()
            schedule(LIGHTS, later)
            expect { !ui.hasText("Undo") }
            "later=${later.toEpochSecond()}"
        }
        check(2, "earlier-second") {
            schedule(WATER, earlier)
            expect { !ui.hasText("Undo") }
            "earlier=${earlier.toEpochSecond()}"
        }
    }

    @Test fun resume() = phase("resume") {
        check(1, "timed-restart") {
            ui.launch()
            ui.openPhone()
            expect { listOf(LIGHTS, WATER).all { text -> ui.cardRowWords(text).any { "around" in it } } }
            "both times survived a force-stop and offline restart"
        }
        check(2, "send-now") {
            open(BREAD)
            ui.tapEnabled("composer-send")
            ui.openPhone()
            expect { ui.cardRowWords(BREAD).isNotEmpty() && !ui.hasRes("composer-text") }
            "immediate post queued after both scheduled posts"
        }
    }

    @Test fun immediate() = phase("immediate") {
        check(1, "now-sent") {
            ui.launch()
            expect(90_000) { ui.siteRowContains(BREAD, "Sent") }
            "immediate post delivered before either time"
        }
        check(2, "times-still-queued") {
            ui.openPhone()
            expect { listOf(LIGHTS, WATER).all { text -> ui.cardRowWords(text).any { "around" in it } } }
            "both scheduled posts still on the phone"
        }
    }

    @Test fun together() = phase("together") {
        check(1, "both-sent") {
            ui.launch()
            expect(120_000) { ui.queueEmpty() && ui.siteRowContains(LIGHTS, "Sent") &&
                ui.siteRowContains(WATER, "Sent") }
            "both posts delivered after reconnecting"
        }
        check(2, "immediate-kept") {
            require(BREAD in ui.rowTitles()) { ui.screen() }
            require(ui.await(240_000) { registeredJobs().isEmpty() }) {
                "workers still scheduled after reconnect: ${registeredJobs()}"
            }
            "immediate post still visible after queued work finished"
        }
    }

    // A force-stop during the preceding offline journey can leave retry jobs.
    // Wait for that work to finish before starting the independent timer case.
    private fun registeredJobs() = appJobs(ui.sh("dumpsys jobscheduler"))

    @Test fun natural() = phase("natural") {
        check(1, "timed-wake") {
            ui.launch()
            ui.waitResText("post-row", 20_000)
            require(ui.await(240_000) { registeredJobs().isEmpty() }) {
                "pending work before scheduling: ${registeredJobs()}"
            }
            val time = ahead(14)
            schedule(LIGHT, time)
            expect { !ui.hasText("Undo") }
            val jobs = registeredJobs()
            require(jobs.size == 1) { "expected one registered timer: $jobs" }
            Log.i("DeliveryTimer", "Single job after scheduling: ${jobs.single()}")
            require(time.toEpochSecond() - System.currentTimeMillis() / 1000 >= 720)
            "wake=${time.toEpochSecond()}"
        }
        check(2, "app-background") {
            require(device.pressHome())
            expect { device.currentPackageName != APP_PACKAGE }
            "left the post to the system scheduler"
        }
    }

    // Only after the independent observer saw the commit may the app be opened again.
    @Test fun arrived() = phase("arrived") {
        check(1, "wake-sent") {
            ui.launch()
            // The system can restore the queue that was open when we left the scheduled post.
            ui.openTimeline()
            expect(30_000) { ui.siteRowContains(LIGHT, "Sent") && ui.queueEmpty() }
            "the scheduled post is marked Sent"
        }
        check(2, "wake-single") {
            require(ui.rowTitles().count { it == LIGHT } == 1) { ui.screen() }
            "one copy on the site"
        }
    }

    private companion object {
        const val BREAD = "Fresh bread. The shop opened."
        const val LIGHTS = "Harbour lights. A ferry passed."
        const val WATER = "Low water. The rocks appeared."
        const val LIGHT = "First light. The gulls woke."
    }
}
