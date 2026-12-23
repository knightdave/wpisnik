package pl.rycerz.wpisnik.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    @Test fun containersAndSnackbarActionUseTheNewValues() {
        val l = wpisnikColors(dark = false, dynamic = null); val d = wpisnikColors(dark = true, dynamic = null)
        assertEquals(Color(0xFFD3E9ED), l.primaryContainer); assertEquals(Color(0xFF163F49), d.primaryContainer)
        assertEquals(Color(0xFFD3E9ED), l.secondaryContainer); assertEquals(Color(0xFF163F49), d.secondaryContainer)
        assertEquals(Color(0xFF0C3B45), l.onPrimaryContainer); assertEquals(Color(0xFFC4E8EF), d.onPrimaryContainer)
        assertEquals(Color(0xFF0C3B45), l.onSecondaryContainer); assertEquals(Color(0xFFC4E8EF), d.onSecondaryContainer)
        assertEquals(Color(0xFF176879), d.inversePrimary)
        assertEquals(Color(0xFF86CCDA), l.inversePrimary)
    }

    @Test fun contrastIsTheWcagRatio() {
        assertEquals(21.0, contrast(Color.Black, Color.White), 0.001)
        assertEquals(21.0, contrast(Color.White, Color.Black), 0.001)
        assertEquals(1.0, contrast(Color(0xFF1C7486), Color(0xFF1C7486)), 0.001)
        // The brief's figures for two pairs, light: onSurface on surface 13.2, primary on surface 5.0.
        assertEquals(13.2, contrast(Color(0xFF1E2C34), Color(0xFFF1F7F7)), 0.05)
        assertEquals(5.0, contrast(Color(0xFF1C7486), Color(0xFFF1F7F7)), 0.05)
    }

    @Test fun everyTextPairOfTheTableReachesFourPointFive() {
        val pairs: List<Triple<String, (ColorScheme) -> Color, (ColorScheme) -> Color>> = listOf(
            Triple("onSurface on surface", { it.onSurface }, { it.surface }),
            Triple("onSurfaceVariant on surface", { it.onSurfaceVariant }, { it.surface }),
            Triple("onSurfaceVariant on the fill", { it.onSurfaceVariant }, { it.surfaceContainerHigh }),
            Triple("primary on surface", { it.primary }, { it.surface }),
            Triple("onPrimary on primary", { it.onPrimary }, { it.primary }),
            Triple("onPrimaryContainer on primaryContainer", { it.onPrimaryContainer }, { it.primaryContainer }),
            Triple("onError on error", { it.onError }, { it.error }),
            Triple("onErrorContainer on errorContainer", { it.onErrorContainer }, { it.errorContainer }),
            Triple("inversePrimary on inverseSurface", { it.inversePrimary }, { it.inverseSurface }),
        )
        for (dark in listOf(false, true)) {
            val scheme = wpisnikColors(dark = dark, dynamic = null)
            for ((name, text, ground) in pairs) {
                val ratio = contrast(text(scheme), ground(scheme))
                assertTrue("$name, dark=$dark: $ratio", ratio >= 4.5)
            }
        }
    }

    @Test fun typeScaleMatchesTheTable() {
        val t = WpisnikTypography
        val sans = FontFamily.Default; val mono = FontFamily.Monospace
        val table: List<Pair<String, Pair<TextStyle, Spec>>> = listOf(
            "headlineSmall" to (t.headlineSmall to Spec(FontFamily.SansSerif, 24, 32, 400, 0f)),
            "titleLarge" to (t.titleLarge to Spec(FontFamily.SansSerif, 20, 28, 700, 0f)),
            "titleMedium" to (t.titleMedium to Spec(sans, 16, 24, 500, 0.1f)),
            "titleSmall" to (t.titleSmall to Spec(sans, 14, 20, 500, 0.1f)),
            "bodyLarge" to (t.bodyLarge to Spec(sans, 16, 24, 400, 0f)),
            "bodyMedium" to (t.bodyMedium to Spec(sans, 14, 20, 400, 0f)),
            "bodySmall" to (t.bodySmall to Spec(sans, 12, 16, 400, 0.1f)),
            "labelLarge" to (t.labelLarge to Spec(sans, 14, 20, 500, 0.1f)),
            "labelMedium" to (t.labelMedium to Spec(sans, 12, 16, 500, 0.2f)),
            "labelSmall" to (t.labelSmall to Spec(sans, 11, 16, 500, 0.2f)),
            "PostType.title" to (PostType.title to Spec(FontFamily.SansSerif, 16, 22, 500, 0f)),
            "PostType.text" to (PostType.text to Spec(FontFamily.SansSerif, 16, 24, 400, 0f)),
            "PostType.note" to (PostType.note to Spec(FontFamily.SansSerif, 16, 24, 400, 0f)),
            "PostType.excerpt" to (PostType.excerpt to Spec(FontFamily.SansSerif, 14, 20, 400, 0f)),
            "PostType.code" to (PostType.code to Spec(mono, 13, 20, 400, 0f)),
            "PostType.codeSmall" to (PostType.codeSmall to Spec(mono, 12, 18, 400, 0f)),
        )
        for ((name, row) in table) {
            val (style, spec) = row
            assertEquals("$name family", spec.family, style.fontFamily)
            assertEquals("$name size", spec.size.sp, style.fontSize)
            assertEquals("$name line height", spec.line.sp, style.lineHeight)
            assertEquals("$name weight", FontWeight(spec.weight), style.fontWeight)
            assertEquals("$name letter spacing", spec.spacing.sp, style.letterSpacing)
        }
        // Roles the table does not list keep Material's values.
        val m = Typography()
        assertEquals(m.displayLarge, t.displayLarge); assertEquals(m.displayMedium, t.displayMedium)
        assertEquals(m.displaySmall, t.displaySmall); assertEquals(m.headlineLarge, t.headlineLarge)
        assertEquals(m.headlineMedium, t.headlineMedium)
    }

    @Test fun shapesMatchTheTable() {
        assertEquals(RoundedCornerShape(8.dp), WpisnikShapes.extraSmall)
        assertEquals(RoundedCornerShape(16.dp), WpisnikShapes.small)
        assertEquals(RoundedCornerShape(16.dp), WpisnikShapes.medium)
        assertEquals(RoundedCornerShape(16.dp), WpisnikShapes.large)
        assertEquals(RoundedCornerShape(28.dp), WpisnikShapes.extraLarge)
    }

    private data class Spec(val family: FontFamily, val size: Int, val line: Int, val weight: Int, val spacing: Float)
}

/** The WCAG 2 contrast ratio of [a] and [b], from 1 (equal) to 21 (black on white); the order does not matter. */
private fun contrast(a: Color, b: Color): Double {
    val la = a.luminance() + 0.05
    val lb = b.luminance() + 0.05
    return maxOf(la, lb).toDouble() / minOf(la, lb)
}
