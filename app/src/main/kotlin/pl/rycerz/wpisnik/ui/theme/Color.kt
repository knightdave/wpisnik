package pl.rycerz.wpisnik.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

// Mockup tokens (mock/mock.css), light and dark.
private val PaperL = Color(0xFFF1F7F7); private val PaperD = Color(0xFF0F171B)
private val SurfaceL = Color(0xFFFFFFFF); private val SurfaceD = Color(0xFF162027)
private val FillL = Color(0xFFE6EDED); private val FillD = Color(0xFF1F2B32)
private val SealSoftL = Color(0xFFD3E9ED); private val SealSoftD = Color(0xFF163F49)
private val OnSealSoftL = Color(0xFF0C3B45); private val OnSealSoftD = Color(0xFFC4E8EF)
private val InkL = Color(0xFF1E2C34); private val InkD = Color(0xFFE1EAEC)
private val Ink2L = Color(0xFF52636B); private val Ink2D = Color(0xFFA5B4BA)
private val Ink3L = Color(0xFF6C7B82); private val Ink3D = Color(0xFF7F9097)
private val LineL = Color(0xFFDCE5E6); private val LineD = Color(0xFF25323A)
private val SealL = Color(0xFF1C7486); private val SealD = Color(0xFF86CCDA)
private val OnSealL = Color(0xFFFFFFFF); private val OnSealD = Color(0xFF05343E)
private val FabL = Color(0xFFFFD8C2); private val FabD = Color(0xFF5C2F14)
private val OnFabL = Color(0xFF6B3410); private val OnFabD = Color(0xFFFFD8C2)
private val FailL = Color(0xFFA3352D); private val FailD = Color(0xFFFFB4AB)
private val OnFailL = Color(0xFFFFFFFF); private val OnFailD = Color(0xFF4A1E1A)
private val FailSoftL = Color(0xFFFBE6E3); private val FailSoftD = Color(0xFF4A1E1A)
private val SnackL = Color(0xFF2D3439); private val OnSnackL = Color(0xFFF1F3F4); private val SnackActL = Color(0xFF86CCDA)
private val SnackD = Color(0xFFE1EAEC); private val OnSnackD = Color(0xFF1E2C34); private val SnackActD = Color(0xFF176879)

internal val LightPalette: ColorScheme = lightColorScheme(
    primary = SealL, onPrimary = OnSealL, primaryContainer = SealSoftL, onPrimaryContainer = OnSealSoftL,
    secondary = SealL, onSecondary = OnSealL, secondaryContainer = SealSoftL, onSecondaryContainer = OnSealSoftL,
    tertiary = OnFabL, onTertiary = FabL, tertiaryContainer = FabL, onTertiaryContainer = OnFabL,
    error = FailL, onError = OnFailL, errorContainer = FailSoftL, onErrorContainer = FailL,
    background = PaperL, onBackground = InkL,
    surface = PaperL, onSurface = InkL, surfaceVariant = FillL, onSurfaceVariant = Ink2L,
    outline = Ink3L, outlineVariant = LineL, scrim = Color(0xFF121A1F),
    inverseSurface = SnackL, inverseOnSurface = OnSnackL, inversePrimary = SnackActL,
    surfaceBright = SurfaceL, surfaceDim = FillL,
    surfaceContainerLowest = SurfaceL, surfaceContainerLow = SurfaceL, surfaceContainer = SurfaceL,
    surfaceContainerHigh = FillL, surfaceContainerHighest = FillL,
)

internal val DarkPalette: ColorScheme = darkColorScheme(
    primary = SealD, onPrimary = OnSealD, primaryContainer = SealSoftD, onPrimaryContainer = OnSealSoftD,
    secondary = SealD, onSecondary = OnSealD, secondaryContainer = SealSoftD, onSecondaryContainer = OnSealSoftD,
    tertiary = OnFabD, onTertiary = FabD, tertiaryContainer = FabD, onTertiaryContainer = OnFabD,
    error = FailD, onError = OnFailD, errorContainer = FailSoftD, onErrorContainer = FailD,
    background = PaperD, onBackground = InkD,
    surface = PaperD, onSurface = InkD, surfaceVariant = FillD, onSurfaceVariant = Ink2D,
    outline = Ink3D, outlineVariant = LineD, scrim = Color.Black,
    inverseSurface = SnackD, inverseOnSurface = OnSnackD, inversePrimary = SnackActD,
    surfaceBright = SurfaceD, surfaceDim = FillD,
    surfaceContainerLowest = SurfaceD, surfaceContainerLow = SurfaceD, surfaceContainer = SurfaceD,
    surfaceContainerHigh = FillD, surfaceContainerHighest = FillD,
)

/** The WCAG 2 contrast ratio of [a] and [b], from 1 (equal) to 21 (black on white); the order does not matter. */
fun contrast(a: Color, b: Color): Double {
    val la = a.luminance() + 0.05
    val lb = b.luminance() + 0.05
    return maxOf(la, lb).toDouble() / minOf(la, lb)
}
