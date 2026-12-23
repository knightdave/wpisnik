package pl.rycerz.wpisnik.ui.parts

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.ui.theme.AppBarHeight

/**
 * The title of every top bar (D.1): one line that shrinks step by step to 11 sp, the smallest size of the type scale
 * (labelSmall), before it is cut.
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

/** The top bar of a page opened from another one. Without [onBack] it has no arrow. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BackBar(title: String, onBack: (() -> Unit)?) = TopAppBar(
    title = { BarTitle(title) },
    navigationIcon = {
        if (onBack != null) IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
            Icon(WpisnikIcons.Back, stringResource(R.string.setup_back))
        }
    },
    expandedHeight = AppBarHeight,
    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
)

/** The 18 dp ring of a busy button, in the button's content colour; decoration, with no progress stop of its own. */
@Composable
internal fun BusyRing(tag: String) = CircularProgressIndicator(
    modifier = Modifier.size(18.dp).testTag(tag).clearAndSetSemantics {},
    color = LocalContentColor.current,
    strokeWidth = 2.dp,
)
