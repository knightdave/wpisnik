package pl.rycerz.wpisnik.ui.theme

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.ui.shot

/** The adaptive icon as a round launcher mask shows it: the middle 72 dp of its 108 dp canvas, on the page colour. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class IconScreenshotTest {
    @get:Rule
    val rule = createComposeRule()

    @Test fun launcher() = rule.shot("icon-launcher") {
        Masked(colorResource(R.color.ic_launcher_background)) {
            Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null, Modifier.fillMaxSize())
        }
    }

    @Test fun monochrome() = rule.shot("icon-monochrome") {
        val scheme = MaterialTheme.colorScheme
        Masked(scheme.surface) {
            Image(
                painterResource(R.drawable.ic_launcher_monochrome),
                contentDescription = null,
                Modifier.fillMaxSize(),
                colorFilter = ColorFilter.tint(scheme.onSurface),
            )
        }
    }

    @Test fun applicationUsesTheIconAndTheme() {
        val info = ApplicationProvider.getApplicationContext<Context>().applicationInfo
        assertEquals(R.mipmap.ic_launcher, info.icon)
        assertEquals(R.style.Theme_Wpisnik, info.theme)
    }

    /** A 108 dp box in [ground] holding [layer], clipped to a centred 72 dp circle; outside the circle is the page. */
    @Composable
    private fun Masked(ground: Color, layer: @Composable () -> Unit) {
        Box(
            Modifier.background(MaterialTheme.colorScheme.surface).padding(18.dp).size(72.dp).clip(CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.requiredSize(108.dp).background(ground)) { layer() }
        }
    }
}
