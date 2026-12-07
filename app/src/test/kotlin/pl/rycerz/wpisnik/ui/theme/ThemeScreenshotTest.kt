package pl.rycerz.wpisnik.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.ui.assertTarget48
import pl.rycerz.wpisnik.ui.shot
import pl.rycerz.wpisnik.ui.target

/** Swatches of every Material role the palette sets, three goldens per theme, so the palette can be judged against the mockups. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [37], qualifiers = "w360dp-h760dp-xhdpi")
class ThemeScreenshotTest {
    @get:Rule
    val rule = createComposeRule()

    private val surfaces: List<Pair<String, (ColorScheme) -> Color>> = listOf(
        "background" to { it.background }, "onBackground" to { it.onBackground },
        "surface" to { it.surface }, "onSurface" to { it.onSurface },
        "surfaceVariant" to { it.surfaceVariant }, "onSurfaceVariant" to { it.onSurfaceVariant },
        "surfaceBright" to { it.surfaceBright }, "surfaceDim" to { it.surfaceDim },
        "surfaceContainerLowest" to { it.surfaceContainerLowest }, "surfaceContainerLow" to { it.surfaceContainerLow },
        "surfaceContainer" to { it.surfaceContainer }, "surfaceContainerHigh" to { it.surfaceContainerHigh },
        "surfaceContainerHighest" to { it.surfaceContainerHighest },
    )

    private val accents: List<Pair<String, (ColorScheme) -> Color>> = listOf(
        "primary" to { it.primary }, "onPrimary" to { it.onPrimary },
        "primaryContainer" to { it.primaryContainer }, "onPrimaryContainer" to { it.onPrimaryContainer },
        "secondary" to { it.secondary }, "onSecondary" to { it.onSecondary },
        "secondaryContainer" to { it.secondaryContainer }, "onSecondaryContainer" to { it.onSecondaryContainer },
        "tertiary" to { it.tertiary }, "onTertiary" to { it.onTertiary },
        "tertiaryContainer" to { it.tertiaryContainer }, "onTertiaryContainer" to { it.onTertiaryContainer },
        "inversePrimary" to { it.inversePrimary },
    )

    private val lines: List<Pair<String, (ColorScheme) -> Color>> = listOf(
        "outline" to { it.outline }, "outlineVariant" to { it.outlineVariant },
        "inverseSurface" to { it.inverseSurface }, "inverseOnSurface" to { it.inverseOnSurface },
        "error" to { it.error }, "onError" to { it.onError },
        "errorContainer" to { it.errorContainer }, "onErrorContainer" to { it.onErrorContainer },
        "scrim" to { it.scrim },
    )

    @Test fun surfacesLight() = rule.shot("theme-surfaces-light") { Swatches(surfaces) }
    @Test fun surfacesDark() = rule.shot("theme-surfaces-dark", dark = true) { Swatches(surfaces) }
    @Test fun accentsLight() = rule.shot("theme-accents-light") { Swatches(accents) }
    @Test fun accentsDark() = rule.shot("theme-accents-dark", dark = true) { Swatches(accents) }
    @Test fun linesLight() = lines(dark = false)
    @Test fun linesDark() = lines(dark = true)
    @Test fun typeLight() = rule.shot("theme-type-light") { TypeScale() }
    @Test fun typeDark() = rule.shot("theme-type-dark", dark = true) { TypeScale() }
    @Test fun shapesLight() = rule.shot("theme-shapes-light") { ShapeScale() }

    @Test fun touchTargetRequiresAllocatedWidthAndHeight() {
        rule.setContent {
            Row {
                val sizes = listOf("Narrow" to DpSize(20.dp, 48.dp), "Short" to DpSize(48.dp, 20.dp))
                for ((label, size) in sizes) {
                    Box(Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                        Box(
                            Modifier.size(size)
                                .clickable(onClick = {})
                                .semantics { contentDescription = label },
                        )
                    }
                }
                IconButton(onClick = {}) { Text("Action") }
            }
        }
        for (label in listOf("Narrow", "Short")) {
            val control = rule.target(label).assertExists()
            assertThrows(AssertionError::class.java) { control.assertTarget48() }
        }
        rule.target("Action").assertTarget48()
    }

    @Test
    @Config(qualifiers = "w360dp-h760dp-392dpi")
    fun touchTargetAtFractionalDensity() {
        rule.setContent {
            Row {
                IconButton(onClick = {}) { Text("Action") }
                Box(Modifier.graphicsLayer { scaleX = 0.5f }) {
                    IconButton(onClick = {}) { Text("Scaled") }
                }
            }
        }
        rule.target("Action").assertTarget48()
        val scaled = rule.target("Scaled").assertExists()
        assertThrows(AssertionError::class.java) { scaled.assertTarget48() }
    }

    private fun lines(dark: Boolean) {
        rule.shot(if (dark) "theme-lines-dark" else "theme-lines-light", dark = dark) { Swatches(lines) { Controls() } }
        rule.target(SEND).assertTarget48()
        rule.target(NEW_POST_EN).assertTarget48()
    }

    @Composable
    private fun Swatches(roles: List<Pair<String, (ColorScheme) -> Color>>, extra: @Composable () -> Unit = {}) {
        val scheme = MaterialTheme.colorScheme
        Surface(Modifier.fillMaxWidth(), color = scheme.background, contentColor = scheme.onBackground) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                for ((name, role) in roles) SwatchRow(name, role(scheme))
                extra()
            }
        }
    }

    @Composable
    private fun SwatchRow(name: String, color: Color) {
        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.width(48.dp).height(40.dp)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                    .padding(1.dp)
                    .background(color, RoundedCornerShape(7.dp)),
            )
            Text(name, Modifier.weight(1f).padding(horizontal = 8.dp), style = MaterialTheme.typography.bodyLarge)
            Text(hex(color), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    /** Every style of the type scale, its name set in that style: the ten Material roles, then the post styles. */
    @Composable
    private fun TypeScale() {
        val t = MaterialTheme.typography
        val styles = listOf(
            "headlineSmall" to t.headlineSmall, "titleLarge" to t.titleLarge, "titleMedium" to t.titleMedium,
            "titleSmall" to t.titleSmall, "bodyLarge" to t.bodyLarge, "bodyMedium" to t.bodyMedium, "bodySmall" to t.bodySmall,
            "labelLarge" to t.labelLarge, "labelMedium" to t.labelMedium, "labelSmall" to t.labelSmall,
            "PostType.title" to PostType.title, "PostType.text" to PostType.text, "PostType.note" to PostType.note,
            "PostType.excerpt" to PostType.excerpt, "PostType.code" to PostType.code, "PostType.codeSmall" to PostType.codeSmall,
        )
        val scheme = MaterialTheme.colorScheme
        Surface(Modifier.fillMaxWidth(), color = scheme.background, contentColor = scheme.onBackground) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for ((name, style) in styles) Text(name, style = style)
            }
        }
    }

    /** One outlined box per corner of the shape scale, each with its token and corner. */
    @Composable
    private fun ShapeScale() {
        val s = MaterialTheme.shapes
        val shapes = listOf("extraSmall, 8 dp" to s.extraSmall, "small, 16 dp" to s.small, "medium, 16 dp" to s.medium, "extraLarge, 28 dp" to s.extraLarge)
        val scheme = MaterialTheme.colorScheme
        Surface(Modifier.fillMaxWidth(), color = scheme.background, contentColor = scheme.onBackground) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                for ((name, shape) in shapes) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.width(120.dp).height(80.dp).background(scheme.surfaceContainerLowest, shape).border(1.dp, scheme.outline, shape))
                        Text(name, Modifier.padding(start = 16.dp), style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }

    /** The filled primary button, the mockups' new-post button (an icon-only FAB in tertiaryContainer) and an error text. */
    @Composable
    private fun Controls() {
        val scheme = MaterialTheme.colorScheme
        Row(
            Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(onClick = {}) { Text(SEND) }
            FloatingActionButton(
                onClick = {},
                shape = CircleShape,
                containerColor = scheme.tertiaryContainer,
                contentColor = scheme.onTertiaryContainer,
            ) { Icon(Pen, contentDescription = stringResource(R.string.new_post), Modifier.size(22.dp)) }
        }
        Text(
            "Could not reach git.example.org",
            Modifier.padding(top = 12.dp),
            color = scheme.error,
            style = MaterialTheme.typography.bodyMedium,
        )
    }

    private companion object {
        const val SEND = "Send"
        const val NEW_POST_EN = "New post"

        fun hex(c: Color) = "#%08X".format(c.toArgb()).let { if (it.startsWith("#FF")) "#" + it.substring(3) else it }

        /** The mockups' pen (`#i-pen`): a 24 unit outline drawn at stroke 1.8 with round ends. */
        val Pen: ImageVector = ImageVector.Builder("pen", 24.dp, 24.dp, 24f, 24f).addPath(
            pathData = PathParser().parsePathString("M4 20h4L19.5 8.5l-4-4L4 16zM13.5 6.5l4 4").toNodes(),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ).build()
    }
}
