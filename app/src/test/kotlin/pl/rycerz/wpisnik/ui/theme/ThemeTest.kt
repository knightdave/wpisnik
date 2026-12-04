package pl.rycerz.wpisnik.ui.theme

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

class ThemeTest {
    @Test fun lightAndDarkUseTheMockupPalette() {
        val l = wpisnikColors(dark = false, dynamic = null); val d = wpisnikColors(dark = true, dynamic = null)
        assertEquals(Color(0xFFF1F7F7), l.surface); assertEquals(Color(0xFF0F171B), d.surface)
        assertEquals(Color(0xFFFFFFFF), l.surfaceContainerLow); assertEquals(Color(0xFF162027), d.surfaceContainerLow)
        assertEquals(Color(0xFF1E2C34), l.onSurface); assertEquals(Color(0xFFE1EAEC), d.onSurface)
        assertEquals(Color(0xFF52636B), l.onSurfaceVariant); assertEquals(Color(0xFF6C7B82), l.outline)
        assertEquals(Color(0xFF1C7486), l.primary); assertEquals(Color(0xFF86CCDA), d.primary)
        assertEquals(Color(0xFF05343E), d.onPrimary)
        assertEquals(Color(0xFFFFD8C2), l.tertiaryContainer); assertEquals(Color(0xFF6B3410), l.onTertiaryContainer)
        assertEquals(Color(0xFFA3352D), l.error); assertEquals(Color(0xFFFFB4AB), d.error); assertEquals(Color(0xFFFBE6E3), l.errorContainer)
        assertEquals(Color(0xFF2D3439), l.inverseSurface); assertEquals(Color(0xFF86CCDA), l.inversePrimary)
    }
    @Test fun dynamicColorReplacesEverythingButErrors() {
        val wallpaper = lightColorScheme(primary = Color(0xFF884400), surface = Color(0xFFFFF0E0), error = Color(0xFF00FF00))
        val c = wpisnikColors(dark = false, dynamic = wallpaper)
        assertEquals(Color(0xFF884400), c.primary); assertEquals(Color(0xFFFFF0E0), c.surface)
        assertEquals(Color(0xFFA3352D), c.error); assertEquals(Color(0xFFFFFFFF), c.onError)
        assertEquals(Color(0xFFFBE6E3), c.errorContainer); assertEquals(Color(0xFFA3352D), c.onErrorContainer)
    }
}
