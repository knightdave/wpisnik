package pl.rycerz.wpisnik.devicetest

import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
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
        }) { "missing UI: $label" }
        return requireNotNull(match)
    }

    fun waitText(text: String, ms: Long = 10_000) = find(ms, text) { it.text?.toString() == text }
    fun waitResText(tag: String, ms: Long = 10_000): String =
        find(ms, tag) { it.viewIdResourceName == tag }.text?.toString().orEmpty()

    fun hasText(text: String) = nodes().any { it.text?.toString() == text }
    fun hasRes(tag: String) = nodes().any { it.viewIdResourceName == tag }

    fun rowTitles(): List<String> = nodes().filter { it.viewIdResourceName == "post-row" }
        .sortedBy { Rect().also(it::getBoundsInScreen).top }
        .map { it.text?.toString().orEmpty() }
        .toList()

    fun typeInto(tag: String, text: String) {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        check(await(10_000) {
            nodes().firstOrNull { it.viewIdResourceName == tag }
                ?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) == true
        }) { "missing editable field: $tag" }
    }

    private fun click(node: AccessibilityNodeInfo) {
        val target = generateSequence(node) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }
        requireNotNull(target) { "no enabled clickable ancestor" }
        val bounds = Rect().also(target::getBoundsInScreen)
        check(!bounds.isEmpty)
        device.executeShellCommand("input tap ${bounds.centerX()} ${bounds.centerY()}")
    }

    fun tap(text: String) = click(waitText(text))
    fun tapDesc(description: String) = click(find(10_000, description) { it.contentDescription?.toString() == description })

    fun scrollUntil(text: String): Boolean {
        repeat(15) {
            if (text in rowTitles()) return true
            val x = device.displayWidth / 2
            val height = device.displayHeight
            device.executeShellCommand("input swipe $x ${height * 3 / 4} $x ${height / 3} 320")
            device.waitForIdle(500)
        }
        return text in rowTitles()
    }
}
