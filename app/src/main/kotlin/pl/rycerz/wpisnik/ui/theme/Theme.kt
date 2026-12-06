package pl.rycerz.wpisnik.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

internal val AppBarHeight = 56.dp

/** The static palette, or [dynamic] with the four error roles put back: errors never follow the wallpaper. */
fun wpisnikColors(dark: Boolean, dynamic: ColorScheme?): ColorScheme {
    val static = if (dark) DarkPalette else LightPalette
    return dynamic?.copy(
        error = static.error,
        onError = static.onError,
        errorContainer = static.errorContainer,
        onErrorContainer = static.onErrorContainer,
    ) ?: static
}

@Composable
fun WpisnikTheme(dark: Boolean = isSystemInDarkTheme(), dynamicColor: Boolean = false, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dynamic = if (!dynamicColor) null else if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    // Only the colours follow the wallpaper: type and shapes are the same with Dynamic color on.
    MaterialTheme(colorScheme = wpisnikColors(dark, dynamic), shapes = WpisnikShapes, typography = WpisnikTypography, content = content)
}
