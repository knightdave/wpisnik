package pl.rycerz.wpisnik.data

import android.content.Context
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.MainActivity

@RunWith(RobolectricTestRunner::class) @Config(sdk = [37])
class AppPrefsTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    @Test fun writingDefaultsAndPersistence() {
        val p = AppPrefs(ctx)
        assertFalse(p.startFormatted.value)
        assertNull(p.defaultLanguage.value)
        assertEquals(2048, p.photoSize.value)
        assertEquals(50, p.photoCount.value)

        assertTrue(p.setStartFormatted(true))
        assertTrue(p.setDefaultLanguage("pl"))
        assertTrue(p.setPhotoSize(1280))
        assertTrue(p.setPhotoCount(20))

        val q = AppPrefs(ctx)
        assertTrue(q.startFormatted.value)
        assertEquals("pl", q.defaultLanguage.value)
        assertEquals(1280, q.photoSize.value)
        assertThrows(IllegalArgumentException::class.java) { q.setPhotoSize(1000) }

        val disk = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val restored = SettingsStore(disk)
        assertTrue(restored.startFormatted.value)
        assertEquals("pl", restored.defaultLanguage.value)
        assertEquals(1280, restored.photoSize.value)
        assertEquals(20, restored.photoCount.value)
        disk.edit().putInt("photo_count", 7).commit()
        assertEquals(50, SettingsStore(disk).photoCount.value)
        assertTrue(q.setDefaultLanguage(null))
        assertFalse(disk.contains("default_language"))
        assertNull(p.defaultLanguage.value)
    }

    @Test fun dynamicColorIsOffByDefaultAndPersists() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(AppPrefs(ctx).dynamicColor.value)
        assertTrue(AppPrefs(ctx).setDynamicColor(true))
        assertTrue(ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("dynamic_color", false))
        assertTrue(AppPrefs(ctx).dynamicColor.value)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-notnight-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ActivityPaletteTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private fun background(): Int = rule.onRoot().captureToImage().asAndroidBitmap().let {
        it.getPixel(it.width / 2, it.height / 2)
    }

    @Test fun changingTheSettingRecolorsTheRunningActivity() {
        val activity = rule.activity
        val app = activity.applicationContext
        val paper = 0xfff1f7f7.toInt()
        val wallpaper = dynamicLightColorScheme(app).background.toArgb()
        assertNotEquals(paper, wallpaper)
        assertEquals(paper, background())
        val writer = AppPrefs(app)
        assertTrue(writer.setDynamicColor(true))
        rule.waitForIdle()
        assertSame(activity, rule.activity)
        assertEquals(wallpaper, background())
        assertTrue(writer.setDynamicColor(false))
        rule.waitForIdle()
        assertSame(activity, rule.activity)
        assertEquals(paper, background())
    }
}
