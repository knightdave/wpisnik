package pl.rycerz.wpisnik.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import pl.rycerz.wpisnik.ui.theme.WpisnikTheme

// Goldens are recorded on one fixed SDK and device (the test class's @Config) so they are byte-stable; change both
// only together with a re-record. The small threshold absorbs antialiasing noise between machines, not layout changes.
private const val DEFAULT_CHANGE_THRESHOLD = 0.01f
private fun options(changeThreshold: Float = DEFAULT_CHANGE_THRESHOLD) =
    RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = changeThreshold))

/** The static palette, never the wallpaper: goldens do not depend on the machine that records them. */
@Composable
private fun GoldenTheme(dark: Boolean, content: @Composable () -> Unit) = WpisnikTheme(dark = dark, dynamicColor = false, content = content)

/**
 * Shows [content] as its picture would, and runs [then] while it stands. Without a picture it is for checks of texts and
 * labels. With [atMillis] above zero the clock is manual until [then] has run, so an endless animation stands still.
 */
fun ComposeContentTestRule.show(
    dark: Boolean = false, atMillis: Long = 0, then: () -> Unit = {}, content: @Composable () -> Unit,
) {
    val autoAdvance = mainClock.autoAdvance
    if (atMillis > 0) mainClock.autoAdvance = false
    try {
        setContent { GoldenTheme(dark) { Box(Modifier.testTag(GOLDEN)) { content() } } }
        if (atMillis > 0) mainClock.advanceTimeBy(atMillis)
        waitForIdle()
        then()
    } finally {
        mainClock.autoAdvance = autoAdvance // later assertions of the same test wait for frames as usual
    }
}

/**
 * Captures [content] alone. The rule owns the activity, the composition and the clock: frames run until idle and a frame
 * is drawn before the capture, so a golden never shows content that has not been composed or drawn yet.
 * With [atMillis] above zero the clock is manual from the start and is advanced by that time before the capture, so an
 * endless animation (a progress indicator) is recorded at that moment and not at its first frame.
 */
fun ComposeContentTestRule.shot(
    name: String, dark: Boolean = false, atMillis: Long = 0,
    changeThreshold: Float = DEFAULT_CHANGE_THRESHOLD, content: @Composable () -> Unit,
) = show(dark, atMillis, then = {
    // Roborazzi's own view capture sometimes read nothing Compose had drawn (a page-colored golden, in long runs), so
    // the golden is Compose's bitmap.
    val image = picture()
    checkPicture(image, name)
    image.captureRoboImage("src/test/screenshots/$name.png", options(changeThreshold))
}, content = content)

private fun ComposeContentTestRule.picture() = onNodeWithTag(GOLDEN).captureToImage().asAndroidBitmap()

/**
 * Fails when [image] is blank. That happens about once in 60 hosted runs and the cause is unknown, so the failure tells
 * what it can: how a second picture looks, or the error that drawing kept aside.
 */
internal fun ComposeContentTestRule.checkPicture(image: android.graphics.Bitmap, name: String) = try {
    checkDrawn(image, name)
} catch (blank: AssertionError) {
    // Taking a picture waits for idle first, and that throws a kept error, once.
    val second = runCatching { checkDrawn(picture(), name) }.exceptionOrNull()
    throw AssertionError("${blank.message}. A second picture: ${second ?: "drawn"}", second)
}

/** Waits until the screen has a node that matches, for screens an activity opens by itself. */
fun ComposeTestRule.waitFor(matcher: SemanticsMatcher) = waitUntil(10_000) { onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

// A solid window has no UI. Fail before Roborazzi can save that frame as a reference.
internal fun checkDrawn(image: android.graphics.Bitmap, name: String) {
    val first = image.getPixel(0, 0)
    val row = IntArray(image.width)
    for (y in 0 until image.height) {
        image.getPixels(row, 0, image.width, 0, y, image.width, 1)
        if (row.any { it != first }) return
    }
    // The failed frame must never reach the reference writer. Identify it in the test report instead.
    val bytes = java.io.ByteArrayOutputStream()
    image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bytes)
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray())
        .joinToString("") { "%02x".format(it) }
    throw AssertionError("$name captured a solid window of ${image.width} by ${image.height} pixels, " +
        "argb=${first.toUInt().toString(16)}, png=$digest")
}

private const val GOLDEN = "golden"

/**
 * Captures every window, so dialogs and bottom sheets are in the image. The rule owns the activity, the composition and
 * the clock: frames run until idle (enter animations end), then [shown], a node only the modal has, must be displayed
 * before the capture, so a modal that is missing or still hidden fails the test instead of becoming a baseline.
 */
fun ComposeContentTestRule.windowShot(name: String, shown: SemanticsMatcher, dark: Boolean = false, content: @Composable () -> Unit) {
    setContent { GoldenTheme(dark, content = content) }
    waitForIdle()
    onNode(shown).assertIsDisplayed()
    captureWindows(name)
}

fun ComposeContentTestRule.captureWindows(name: String, changeThreshold: Float = DEFAULT_CHANGE_THRESHOLD) {
    waitForIdle()
    val roots = onAllNodes(isRoot())
    roots.fetchSemanticsNodes().forEachIndexed { i, root ->
        if (root.size.width > 0 && root.size.height > 0) roots[i].captureToImage() // every window drawn before the capture
    }
    captureScreenRoboImage("src/test/screenshots/$name.png", options(changeThreshold))
}

/** The one node with a click action whose text or content description is [label]. */
fun ComposeTestRule.target(label: String): SemanticsNodeInteraction =
    onNode(hasClickAction() and (hasText(label) or hasContentDescription(label)))

/** Require the clickable node to reserve 48 dp in each direction and have that much touchable area. */
fun SemanticsNodeInteraction.assertTarget48(): SemanticsNodeInteraction {
    val node = fetchSemanticsNode("the target is not in the tree")
    val layout = node.layoutInfo
    val minimumLayoutPx = with(layout.density) { 48.dp.roundToPx() }
    // Layout snaps to whole pixels. Root-space touch bounds can remain fractional.
    val minimumTouchPx = with(layout.density) { 48.dp.toPx() } - 0.5f
    // Compose can expand a small control's hit area into neighbouring space.
    val touch = node.touchBoundsInRoot
    if (layout.width < minimumLayoutPx || layout.height < minimumLayoutPx ||
        touch.width < minimumTouchPx || touch.height < minimumTouchPx
    ) {
        throw AssertionError(
            "Expected at least 48 dp per side. " +
                "Layout is ${layout.width}x${layout.height}px, touch area is ${touch.width}x${touch.height}px.",
        )
    }
    return this
}
