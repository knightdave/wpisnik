package pl.rycerz.wpisnik.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.view.Choreographer
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37])
class ShotsTest {
    @get:Rule val rule = createComposeRule()

    @Test fun anEmptyScreenStaysAFailure() {
        assertThrows(AssertionError::class.java) { rule.shot("nothing") { Box(Modifier.fillMaxSize()) } }
        assertFalse(File("src/test/screenshots/nothing.png").exists())
    }

    // Asking for another frame while drawing stamps this one a step back. That was before the empty window's frame when
    // the step was longer than the time between them, and the renderer skipped it: a blank picture, by chance.
    @Test fun aFrameStampedBeforeTheLastOneIsDrawn() {
        ShadowChoreographer.setFrameDelay(Duration.ofMinutes(1))
        rule.show {
            Box(Modifier.fillMaxSize().drawBehind {
                Choreographer.getInstance().postFrameCallback { }
                drawRect(ComposeColor.Red)
            })
        }
        assertEquals(Color.RED, rule.onRoot().captureToImage().asAndroidBitmap().getPixel(0, 0))
    }

    @Test fun anEmptyWindowCannotBecomeAGolden() {
        val image = Bitmap.createBitmap(1520, 720, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.rgb(250, 250, 250))
        val failure = assertThrows(AssertionError::class.java) { checkDrawn(image, "landscape") }
        assertTrue(failure.message.orEmpty().contains("landscape"))
        assertTrue(failure.message.orEmpty().contains("fffafafa"))
        assertTrue(Regex("png=[0-9a-f]{64}").containsMatchIn(failure.message.orEmpty()))
        image.setPixel(1519, 719, Color.BLACK)
        checkDrawn(image, "landscape")
    }
}
