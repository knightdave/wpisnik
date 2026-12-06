package pl.rycerz.wpisnik.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

// The type scale of the look: serif for the owner's words, sans for the app's, monospace for paths and keys.
// All three families are the platform's; the app bundles no font. Monospace has one weight: never set it bold.

private val Material = Typography()

private fun TextStyle.set(family: FontFamily, size: Int, line: Int, weight: Int, spacing: TextUnit) = copy(
    fontFamily = family,
    fontSize = size.sp,
    lineHeight = line.sp,
    fontWeight = FontWeight(weight),
    letterSpacing = spacing,
)

/** Material's typography with the ten roles the app uses replaced; the roles it does not use keep Material's values. */
val WpisnikTypography: Typography = Material.copy(
    // Balanced lines: a wrapped headline does not leave one word alone on its last line.
    headlineSmall = Material.headlineSmall.set(FontFamily.Serif, 24, 32, 400, 0.sp).copy(lineBreak = LineBreak.Heading),
    titleLarge = Material.titleLarge.set(FontFamily.Serif, 20, 28, 700, 0.sp),
    titleMedium = Material.titleMedium.set(FontFamily.Default, 16, 24, 500, 0.1.sp),
    titleSmall = Material.titleSmall.set(FontFamily.Default, 14, 20, 500, 0.1.sp),
    bodyLarge = Material.bodyLarge.set(FontFamily.Default, 16, 24, 400, 0.sp),
    bodyMedium = Material.bodyMedium.set(FontFamily.Default, 14, 20, 400, 0.sp),
    bodySmall = Material.bodySmall.set(FontFamily.Default, 12, 16, 400, 0.1.sp),
    labelLarge = Material.labelLarge.set(FontFamily.Default, 14, 20, 500, 0.1.sp),
    labelMedium = Material.labelMedium.set(FontFamily.Default, 12, 16, 500, 0.2.sp),
    labelSmall = Material.labelSmall.set(FontFamily.Default, 11, 16, 500, 0.2.sp),
)

/** The app's own styles, for what the owner wrote and for paths and keys. */
object PostType {
    /** Home row: a post with a title of its own. */
    val title: TextStyle = Material.bodyLarge.set(FontFamily.Serif, 17, 24, 700, 0.sp)

    /** The text in the composer. */
    val text: TextStyle = Material.bodyLarge.set(FontFamily.Serif, 17, 28, 400, 0.sp)

    /** Home row: a short note; the title preview line in the composer. */
    val note: TextStyle = Material.bodyLarge.set(FontFamily.Serif, 17, 24, 400, 0.sp)

    /** Home row: one line of a titled post's text; the description field. */
    val excerpt: TextStyle = Material.bodyLarge.set(FontFamily.Serif, 14, 20, 400, 0.sp)

    /** Paths, folder names, the repository address. */
    val code: TextStyle = Material.bodyLarge.set(FontFamily.Monospace, 13, 20, 400, 0.sp)

    /** Keys, fingerprints, the new-post preview, the server's words. */
    val codeSmall: TextStyle = Material.bodyLarge.set(FontFamily.Monospace, 12, 18, 400, 0.sp)
}
