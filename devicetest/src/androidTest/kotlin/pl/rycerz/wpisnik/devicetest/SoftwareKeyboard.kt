package pl.rycerz.wpisnik.devicetest

import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.descendants

/** Tap real keys on the installed English keyboard. Never inject text or a key event. */
internal class SoftwareKeyboard(private val device: UiDevice, private val ui: AppDriver) {
    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val keyboard by lazy {
        ui.sh("settings get secure default_input_method").trim().substringBefore('/').also {
            require(Regex("[a-zA-Z0-9._]+").matches(it))
        }
    }

    private fun root(): AccessibilityNodeInfo? = automation.windows.firstOrNull {
        it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.root?.packageName?.toString() == keyboard
    }?.root

    private fun field() = device.windowRoots.asSequence()
        .filter { it.packageName?.toString() == APP_PACKAGE }
        .flatMap { it.descendants().asSequence() }
        .firstOrNull { it.viewIdResourceName == "composer-text" && it.isFocused && it.isVisibleToUser }

    private fun stableFor(duration: Long, timeout: Long, condition: () -> Boolean): Boolean {
        var since: Long? = null
        return ui.await(timeout) {
            val ready = condition()
            val now = SystemClock.elapsedRealtime()
            since = if (ready) since ?: now else null
            now - (since ?: now) >= duration
        }
    }

    fun identify(firstOpen: Boolean = false): String {
        require(ui.await(10_000) { field() != null && root() != null }) { "no focused post and keyboard for $keyboard" }
        // On these images LatinIME rebuilds its keys six to seven seconds after
        // first opening. Let it finish before taking coordinates or typing.
        if (firstOpen) {
            require(stableFor(8_000, 20_000) { field() != null && root() != null }) {
                "keyboard did not settle on the focused post"
            }
        }
        val version = ui.sh("dumpsys package $keyboard")
        val name = Regex("versionName=(\\S+)").find(version)?.groupValues?.get(1)
        val code = Regex("versionCode=(\\d+)").find(version)?.groupValues?.get(1)
        require(!name.isNullOrEmpty() && !code.isNullOrEmpty())
        return "ime=$keyboard version=$name code=$code"
    }

    private fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)

    fun tap(value: Char) {
        val view = requireNotNull(root()) { "software keyboard closed" }
        val nodes = view.descendants().filter { it.isVisibleToUser }.toList()
        // A suggestion labelled "A" can replace a composing word. Never treat
        // text elsewhere in the input window as one of the letter keys.
        // LatinIME exposes virtual keys under a plain View on some releases.
        val keys = nodes.filter { it.className.toString().endsWith(".Key") }
        val layout = keys.firstOrNull()?.parent
            ?: nodes.firstOrNull { it.className.toString().endsWith("KeyboardView") }
        requireNotNull(layout) {
            "no keyboard view in $keyboard " + nodes.take(20).joinToString { "${it.className}=${bounds(it)}" }
        }
        val key = keys.firstOrNull { node ->
            val label = (node.contentDescription ?: node.text)?.toString()?.lowercase()
            if (value == '\b') label == "delete" || label == "backspace" else label == value.toString()
        }
        val (x, y) = if (key != null) {
            val rect = bounds(key)
            rect.centerX() to rect.centerY()
        } else {
            // The stock keyboard can expose a single view instead of individual keys.
            val rect = bounds(layout)
            val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
            val row = if (value == '\b') 2 else rows.indexOfFirst { value in it }
            val column = if (value == '\b') 9.25 else rows[row].indexOf(value) + (11 - rows[row].length) / 2.0
            (rect.left + rect.width() * column / 10).toInt() to rect.top + rect.height() * (2 * row + 1) / 8
        }
        val post = requireNotNull(field())
        require(bounds(layout).contains(x, y))
        Log.i("KeyboardTest", "Tap key ${value.code} within ${bounds(layout)} at $x,$y " +
            "with selection ${post.textSelectionStart}..${post.textSelectionEnd}")
        device.executeShellCommand("input tap $x $y")
    }

    fun assertText(expected: String, ignoreCase: Boolean = false): String {
        var actual = ""
        require(ui.await(3_000) {
            actual = field()?.text?.toString().orEmpty()
            actual.equals(expected, ignoreCase)
        }) { "expected '$expected', got '$actual' from $keyboard" }
        return actual
    }

    fun assertSelection(start: Int, end: Int = start) {
        fun matches(): Boolean {
            val node = field()
            return node?.textSelectionStart == start && node.textSelectionEnd == end
        }
        // An old accessibility event can make waitForIdle return immediately.
        // Measure the interval from the first observation of this selection.
        require(stableFor(300, 5_000) { matches() && root() != null }) {
            "expected stable selection $start..$end"
        }
    }

    /** Measure the visible editor against the keys on this image after rotation. */
    fun landscape(): String {
        val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        var sizes = "missing input window"
        require(ui.await(10_000) {
            val visible = root()?.descendants()?.filter { it.isVisibleToUser }?.toList().orEmpty()
            val keyTop = visible.filter { it.className.toString().endsWith(".Key") }.map { bounds(it) }
                .filterNot { it.isEmpty }.minOfOrNull { it.top }
            val body = field()?.let(::bounds)
            val bold = device.windowRoots.asSequence().filter { it.packageName?.toString() == APP_PACKAGE }
                .flatMap { it.descendants().asSequence() }
                .firstOrNull { it.isVisibleToUser && it.contentDescription?.toString() == "Bold" }
                ?.let(::bounds)
            val height = device.displayHeight
            if (keyTop == null || body == null || bold == null || device.displayWidth <= height) {
                sizes = "screen=$height first key=$keyTop focused post=$body bold=$bold"
                return@await false
            }
            val dump = ui.sh("dumpsys window displays")
            val top = keyboardTop(dump, height, keyTop)
            if (top == null) {
                val sources = keyboardSources(dump)
                    .map { it.trim().take(180) }.distinct().take(3).toList()
                sizes = "no single visible keyboard frame for height=$height first key=$keyTop sources=$sources"
                return@await false
            }
            val source = keyboardSources(dump).first().trim().take(180)
            Log.i("KeyboardTest", "Keyboard top $top, first visible key $keyTop, source $source")
            sizes = "screen=$height keys=$top body=${body.top}..${body.bottom} bold=${bold.top}..${bold.bottom} density=$density"
            device.displayWidth > height && body.height() >= 28 * density - 1 &&
                body.bottom <= bold.top && bold.height() > 0 && bold.bottom <= top && top < height
        }) { sizes }
        return sizes
    }

    /** Exercise Android's selection interface separately from the software key taps. */
    fun select(start: Int, end: Int = start) {
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        }
        require(field()?.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args) == true)
        assertSelection(start, end)
    }
}
