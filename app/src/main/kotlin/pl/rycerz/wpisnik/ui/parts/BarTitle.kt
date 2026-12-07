package pl.rycerz.wpisnik.ui.parts

import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp

/**
 * The title of every top bar (D.1): one line that shrinks step by step before it is cut. The floor is 11 sp, not 12:
 * at font scale 2.0 a site name like blog.example.org needs 211 dp at 12 sp and gets 200 dp beside three bar buttons.
 */
@Composable
fun BarTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier,
        style = MaterialTheme.typography.titleLarge,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = 20.sp, stepSize = 1.sp),
    )
}
