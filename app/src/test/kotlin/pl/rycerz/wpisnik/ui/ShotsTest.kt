package pl.rycerz.wpisnik.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37])
class ShotsTest {
    @get:Rule val rule = createComposeRule()

    @Test fun anEmptyScreenStaysAFailure() {
        val failure = assertThrows(AssertionError::class.java) { rule.shot("nothing") { Box(Modifier.fillMaxSize()) } }
        assertTrue(failure.message, failure.message.orEmpty().endsWith("A second picture is blank too."))
        assertFalse(File("src/test/screenshots/nothing.png").exists())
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
