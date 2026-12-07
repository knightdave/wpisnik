package pl.rycerz.wpisnik.ui.parts

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** The label of a group of rows (D.16): a heading in primary, 20 dp above it, 8 dp for the first of a screen. */
@Composable
fun GroupLabel(@StringRes text: Int, first: Boolean = false) {
    Text(
        stringResource(text),
        modifier = Modifier.fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = if (first) 8.dp else 20.dp, bottom = 4.dp)
            .semantics { heading() },
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.titleSmall,
    )
}

/** The rule between two groups (D.16): 8 dp, then a hairline that stops 16 dp short of both edges. */
@Composable
fun GroupRule() {
    HorizontalDivider(
        Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
        thickness = 1.dp,
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}
