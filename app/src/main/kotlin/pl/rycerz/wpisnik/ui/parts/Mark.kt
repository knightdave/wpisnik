package pl.rycerz.wpisnik.ui.parts

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The launcher icon drawn from theme roles (D.7): the lines in onPrimary and the sun in tertiaryContainer on a primary
 * disc, both at the disc's full size. Decoration only: it has no accessible name.
 */
@Composable
fun Mark(size: Dp, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.size(size).background(colors.primary, CircleShape), contentAlignment = Alignment.Center) {
        Icon(WpisnikIcons.MarkLines, contentDescription = null, modifier = Modifier.size(size), tint = colors.onPrimary)
        Icon(WpisnikIcons.MarkSun, contentDescription = null, modifier = Modifier.size(size), tint = colors.tertiaryContainer)
    }
}

/**
 * A centred column with 24 dp side padding (D.7): the 96 dp mark if [mark], 16 dp, the headline, 8 dp, one or two
 * sentences; headline and sentences at most 272 dp wide.
 */
@Composable
fun EmptyState(headline: String, text: String?, mark: Boolean, modifier: Modifier = Modifier, headlineModifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Top) {
            if (mark) {
                Mark(96.dp)
                Spacer(Modifier.height(16.dp))
            }
            Text(headline, modifier = headlineModifier.widthIn(max = 272.dp), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            if (text != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text,
                    modifier = Modifier.widthIn(max = 272.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
