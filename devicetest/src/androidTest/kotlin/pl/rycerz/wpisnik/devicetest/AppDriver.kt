package pl.rycerz.wpisnik.devicetest

import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.descendants

internal class AppDriver(private val device: UiDevice) {
    fun sh(script: String): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val (output, input) = automation.executeShellCommandRw("sh")
        return ParcelFileDescriptor.AutoCloseInputStream(output).use { stdout ->
            ParcelFileDescriptor.AutoCloseOutputStream(input).use { stdin ->
                stdin.write((script + "\n").toByteArray())
            }
            stdout.readBytes().decodeToString()
        }
    }

    fun launch() {
        device.executeShellCommand("am start -W -n $APP_PACKAGE/.MainActivity")
        check(await(20_000) { device.currentPackageName == APP_PACKAGE }) { "launcher did not reach Wpisnik" }
    }

    fun await(ms: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + ms
        do {
            if (condition()) return true
            SystemClock.sleep(250)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    // UiObject2 initializes a gesture injector that reflects on MotionEvent on API 33.
    // Read visible nodes directly and send gestures through Android's input command.
    private fun nodes(): Sequence<AccessibilityNodeInfo> =
        device.windowRoots.asSequence()
            .filter { it.packageName?.toString() == APP_PACKAGE }
            .flatMap { it.descendants().asSequence() }
            .filter { it.isVisibleToUser }

    private fun find(ms: Long, label: String, matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        var match: AccessibilityNodeInfo? = null
        check(await(ms) {
            match = nodes().firstOrNull(matches)
            match != null
        }) { "missing UI: $label; on screen: ${screen()}" }
        return requireNotNull(match)
    }

    /** What the app shows, for a failure message: each visible node's text or description, once, in tree order. */
    fun screen(): String = nodes()
        .mapNotNull { node -> (node.text ?: node.contentDescription)?.toString()?.takeIf { it.isNotBlank() } }
        .distinct()
        .joinToString(" | ")
        .take(900)
        .ifEmpty { "nothing of Wpisnik" }

    /** Waits until [condition] no longer holds; false when it still does at the deadline. */
    fun waitGone(ms: Long, condition: () -> Boolean): Boolean = await(ms) { !condition() }

    fun waitText(text: String, ms: Long = 10_000) = find(ms, text) { it.text?.toString() == text }
    fun waitResText(tag: String, ms: Long = 10_000): String =
        find(ms, tag) { it.viewIdResourceName == tag }.text?.toString().orEmpty()

    fun hasText(text: String) = nodes().any { it.text?.toString() == text }
    fun hasRes(tag: String) = nodes().any { it.viewIdResourceName == tag }

    fun hasDesc(description: String) = nodes().any { it.contentDescription?.toString() == description }
    fun openPhone() {
        openTab("nav-phone")
        waitText("On this phone")
    }

    fun openTimeline() {
        openTab("nav-home")
        waitResText("post-row", 20_000)
    }

    /** Android drops a tap while a closing dialog still covers the page. Compose offers no click on the tab already open. */
    private fun openTab(tag: String) {
        fun tab() = find(10_000, tag) { it.viewIdResourceName == tag }
        repeat(2) { round ->
            val tab = tab()
            if (tab.isSelected) return
            if (round > 0) Log.i("AppDriver", "$tag did not open. Tapping it again.")
            click(tab)
            if (await(3_000) { tab().isSelected }) return
        }
    }

    // Only the queue destination shows local rows. Its badge remains available on Home.
    fun queueEmpty() = nodes().any { it.viewIdResourceName == "nav-phone" && it.stateDescription.isNullOrEmpty() }

    fun isFocused(tag: String) = nodes().any { it.viewIdResourceName == tag && it.isFocused }

    /**
     * Whether the site row whose text is [text] carries [word]. A site row speaks its text, its chips, the Sent mark and
     * its meta line as one description, joined by commas; the drawn words themselves are hidden from accessibility.
     */
    fun siteRowContains(text: String, word: String): Boolean = nodes().any { node ->
        node.viewIdResourceName == "post-row" && node.text?.toString() == text &&
            node.contentDescription?.toString().orEmpty().split(", ").contains(word)
    }

    /**
     * The words of the card row whose text is [text]: the texts and descriptions under the row's own node, the topmost
     * node under the card "On this phone"; empty when no such row is shown.
     */
    fun cardRowWords(text: String): List<String> {
        val row = nodes().firstOrNull { it.viewIdResourceName == "outbox-row" && it.text?.toString() == text } ?: return emptyList()
        val top = generateSequence(row) { it.parent }
            .takeWhile { it.viewIdResourceName != "outbox-card" }
            .last()
        return (sequenceOf(top) + top.descendants().asSequence())
            .flatMap { sequenceOf(it.text, it.contentDescription, it.stateDescription) }
            .mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }
            .toList()
    }

    /**
     * The composer's Send while it is busy, or null: one button that says Sending, holds its label and has no
     * separate progress node of its own.
     */
    fun busySend(): String? {
        val send = nodes().firstOrNull {
            it.viewIdResourceName == "composer-send" && it.stateDescription?.toString() == "Sending"
        } ?: return null
        val inside = send.descendants().toList()
        val progress = inside.count { it.rangeInfo != null } + if (send.rangeInfo != null) 1 else 0
        val buttons = nodes().count { it.viewIdResourceName == "composer-send" }
        val label = (inside.mapNotNull { it.text?.toString() } + listOfNotNull(send.text?.toString())).joinToString(" ")
        return "busy Send: $buttons button(s) saying Sending, label \"$label\", $progress separate progress node(s)"
    }

    /** Taps the control tagged [tag] once it is enabled. */
    fun tapEnabled(tag: String, ms: Long = 10_000) =
        click(find(ms, "enabled $tag") { it.viewIdResourceName == tag && it.isEnabled })

    /** Taps the control labelled [text] once the control itself, its nearest clickable node, is enabled. */
    fun tapReady(text: String, ms: Long = 10_000) = click(find(ms, "enabled $text") { node ->
        node.text?.toString() == text && generateSequence(node) { it.parent }.firstOrNull { it.isClickable }?.isEnabled == true
    })

    /** A refresh banner can offer a second Retry above the outbox. */
    fun tapOutbox(text: String) = click(find(10_000, "outbox $text") { node ->
        node.text?.toString() == text &&
            generateSequence(node) { it.parent }.any { it.viewIdResourceName == "outbox-card" }
    })

    fun rowTitles(): List<String> = nodes().filter { it.viewIdResourceName == "post-row" }
        .sortedBy { Rect().also(it::getBoundsInScreen).top }
        .map { it.text?.toString().orEmpty() }
        .toList()

    fun tapResource(id: String) = click(find(10_000, id) { it.viewIdResourceName == id })

    fun selectDay(day: Int) = click(find(10_000, "day $day") {
        it.text?.toString()?.toIntOrNull() == day && it.isClickable && it.isEnabled
    })

    fun typeInto(tag: String, text: String) = typeInto(text, tag) { it.viewIdResourceName == tag }

    // The modal photo sheet has its own window, outside the activity's test-tag semantics.
    fun describePhoto(text: String) = typeInto(text, "photo description") {
        it.isEditable && it.viewIdResourceName != "composer-text"
    }

    private fun typeInto(text: String, label: String, matches: (AccessibilityNodeInfo) -> Boolean) {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        check(await(10_000) {
            nodes().firstOrNull(matches)
                ?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) == true
        }) { "missing editable field: $label" }
    }

    private fun clickTarget(node: AccessibilityNodeInfo) =
        requireNotNull(generateSequence(node) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }) {
            "no enabled clickable ancestor"
        }

    private fun click(node: AccessibilityNodeInfo) {
        val target = clickTarget(node)
        val bounds = Rect().also(target::getBoundsInScreen)
        check(!bounds.isEmpty)
        device.executeShellCommand("input tap ${bounds.centerX()} ${bounds.centerY()}")
    }

    /** Holds the middle of [from], then moves the finger to the right half of [to]. */
    fun drag(from: String, to: String) {
        fun bounds(tag: String) = Rect().also { find(10_000, tag) { node -> node.viewIdResourceName == tag }.getBoundsInScreen(it) }
        val start = bounds(from)
        val end = bounds(to)
        check(!start.isEmpty && !end.isEmpty)
        finger(start.centerX(), start.centerY(), end.centerX() + end.width() / 4, end.centerY(), hold = "sleep 0.9; ")
    }

    /**
     * Sends every move by itself. Android's own `draganddrop` holds for exactly a long press, so one late event makes it
     * a scroll. Its `swipe` skips the moves when the app takes longer than that for the first touch, and that is a tap.
     */
    private fun finger(x: Int, y: Int, toX: Int, toY: Int, hold: String = "") {
        val moves = (1..8).joinToString("; ") {
            "input touchscreen motionevent MOVE ${x + (toX - x) * it / 8} ${y + (toY - y) * it / 8}"
        }
        sh("input touchscreen motionevent DOWN $x $y; $hold$moves; input touchscreen motionevent UP $toX $toY")
    }

    fun tapSystem(component: String, text: String? = null, button: String? = null) {
        var match: AccessibilityNodeInfo? = null
        check(await(8_000) {
            match = device.windowRoots.asSequence()
                .filter { it.packageName?.toString()?.endsWith(".$component") == true }
                .flatMap { it.descendants().asSequence() }
                .firstOrNull {
                    it.isVisibleToUser && if (button != null) {
                        it.viewIdResourceName?.endsWith(":id/$button") == true
                    } else it.text?.toString() == text
                }
            match != null
        }) { "missing system control in $component" }
        val node = checkNotNull(match)
        if (component == "documentsui") {
            // The picker can expose its rows before the opening animation settles.
            check(clickTarget(node).performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                "document row refused selection"
            }
        } else {
            click(node)
        }
    }

    fun waitForReceivedBytes(): String {
        val count = Regex("[1-9][0-9,]* bytes received")
        val progress = find(8_000, "positive transfer count") { count.matches(it.text?.toString().orEmpty()) }
        return progress.text.toString()
    }

    fun tap(text: String) = click(waitText(text))
    fun tapDesc(description: String) = click(find(10_000, description) { it.contentDescription?.toString() == description })

    fun scrollUntil(text: String): Boolean {
        repeat(15) {
            if (text in rowTitles()) return true
            val x = device.displayWidth / 2
            val height = device.displayHeight
            finger(x, height * 3 / 4, x, height / 3)
            device.waitForIdle(500)
        }
        return text in rowTitles()
    }
}
