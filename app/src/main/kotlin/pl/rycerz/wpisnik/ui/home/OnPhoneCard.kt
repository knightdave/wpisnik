package pl.rycerz.wpisnik.ui.home

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.ui.composer.PhotoPreview
import pl.rycerz.wpisnik.ui.parts.ActionLine
import pl.rycerz.wpisnik.ui.around
import pl.rycerz.wpisnik.ui.onPhone
import pl.rycerz.wpisnik.ui.parts.ChipKind
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.StateChip
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons
import pl.rycerz.wpisnik.ui.parts.WpisnikMenu
import pl.rycerz.wpisnik.ui.theme.PostType

/**
 * The card "On this phone" (D.4): its label, one row per item in the order of [rows], and the line about saved posts that
 * could not be read when [unreadable] is above zero. A row draws what its [OnPhoneRow] says and decides nothing: a tap,
 * a menu entry and an action go out through the callbacks. [onDiscard] asks; the question is Home's [DiscardDialog].
 * A row in [working] has a call running: nothing on it takes a press until the call answers.
 * Under the problem banner ([underBanner]) the card's 4 dp above it fall into the banner's 12 dp below, as drawn.
 */
@Composable
internal fun OnPhoneCard(
    rows: List<OnPhoneRow>,
    preview: PhotoPreview,
    unreadable: Int,
    working: Set<String>,
    underBanner: Boolean,
    onTap: (OnPhoneRow) -> Unit,
    onAction: (OnPhoneRow) -> Unit,
    onEdit: (String) -> Unit,
    onDiscard: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = if (underBanner) 0.dp else 4.dp, bottom = 10.dp)
            .testTag(OUTBOX_CARD_TAG),
        shape = MaterialTheme.shapes.medium,
        color = colors.surfaceContainer,
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        // Inside the border, as drawn; 4 dp under the last row.
        Column(Modifier.padding(1.dp).padding(bottom = 4.dp)) {
            Text(
                stringResource(R.string.home_on_phone),
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp).semantics { heading() },
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.titleSmall,
            )
            rows.forEachIndexed { index, row ->
                if (index > 0) CardRule()
                key(row.id, row.dueAt) { CardRow(row, row.id in working, onTap, onAction, onEdit, onDiscard, preview) }
            }
            if (unreadable > 0) {
                if (rows.isNotEmpty()) CardRule()
                Text(
                    pluralStringResource(R.plurals.home_unreadable, unreadable, unreadable),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

/** The inset hairline between two rows of the card, as between two site rows (D.2). */
@Composable
private fun CardRule() {
    HorizontalDivider(
        Modifier.padding(horizontal = 16.dp).testTag(OUTBOX_RULE_TAG),
        thickness = 1.dp,
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

/**
 * One row (D.4): the text and the three dots, the state line, the sentence, the server's words. For a screen reader the
 * row is one stop that reads its texts in drawn order; the dots and the action are controls of their own inside it.
 * A row whose tap is [RowTap.None] has no click and no click semantics. While [working], the row's tap, its dots and its
 * action are off and the row is spoken as busy (an indeterminate progress); its action shows the ring.
 */
@Composable
private fun CardRow(
    row: OnPhoneRow,
    working: Boolean,
    onTap: (OnPhoneRow) -> Unit,
    onAction: (OnPhoneRow) -> Unit,
    onEdit: (String) -> Unit,
    onDiscard: (String) -> Unit,
    preview: PhotoPreview,
) {
    val colors = MaterialTheme.colorScheme
    // Large text takes more lines, as a site row's text does above the same scale (D.2), so ordinary words stay whole.
    val large = LocalDensity.current.fontScale > 1.3f
    // Both entry points must leave delivery alone until the writer confirms. The question
    // belongs to this scheduled row only and disappears when it becomes due or starts work.
    val question = if (row.chip == ChipKind.Scheduled && row.tap == RowTap.Edit && !working) {
        rememberSaveable { mutableStateOf(false) }
    } else null
    if (question?.value == true) {
        EditScheduledQuestion(keep = { question.value = false }) {
            if (question.value) {
                question.value = false
                onEdit(row.id)
            }
        }
    }
    val busy = Modifier.semantics { if (working) progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate }
    val reach = if (row.tap == RowTap.None) {
        Modifier.semantics(mergeDescendants = true) {}.then(busy)
    } else {
        Modifier.clickable(enabled = !working, onClickLabel = stringResource(R.string.home_edit)) {
            if (question != null) question.value = true else onTap(row)
        }.then(busy)
    }
    // Keep the menu at the outside edge, in the same order as the posts below the card.
    val inline = row.thumbnail?.takeIf { !large && row.menu != RowMenu.None }
    val bounds = Modifier.fillMaxWidth().then(reach).padding(horizontal = 16.dp, vertical = 10.dp)
    WithThumbnail(bounds, if (inline == null) row.thumbnail else null, preview) {
        Row(verticalAlignment = Alignment.Top) {
            Text(
                if (row.text.isBlank() && row.photoCount > 0)
                    pluralStringResource(R.plurals.home_photos, row.photoCount, row.photoCount) else row.text,
                modifier = Modifier.weight(1f).testTag(OUTBOX_ROW_TAG),
                color = colors.onSurface,
                style = if (row.titled) PostType.title else PostType.note,
                maxLines = if (large) 3 else 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (inline != null) {
                preview(inline, Modifier.padding(start = 8.dp).then(homeThumbnail(large = false)))
            }
            if (row.menu != RowMenu.None) {
                Spacer(Modifier.width(4.dp))
                RowMenuButton(row, enabled = !working, onEdit = { id ->
                    if (question != null) question.value = true else onEdit(id)
                }, onDiscard = onDiscard)
            }
        }
        StateLine(row, working, onAction)
        row.warning?.let {
            Text(stringResource(it), modifier = Modifier.padding(top = 6.dp),
                color = colors.onSurface, style = MaterialTheme.typography.bodyMedium)
        }
        row.sentence?.let { sentence ->
            Text(
                if (sentence.args.isEmpty()) stringResource(sentence.id) else stringResource(sentence.id, *sentence.args.toTypedArray()),
                modifier = Modifier.padding(top = 6.dp),
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (row.redirect) {
            Text(stringResource(R.string.pair_redirect), color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
        }
        for (path in row.repositories) {
            Text(stringResource(path.id, *path.args.toTypedArray()), modifier = Modifier.padding(top = 6.dp),
                color = colors.onSurfaceVariant, style = PostType.codeSmall)
        }
        if (row.warning != null) {
            TextButton(
                onClick = { onAction(row.copy(action = RowAction.Read)) },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            ) { Text(stringResource(R.string.copy_read)) }
        }
        row.server?.let { words ->
            Text(
                words,
                modifier = Modifier.padding(top = 8.dp),
                color = colors.onSurfaceVariant,
                style = PostType.codeSmall,
                maxLines = if (large) 6 else 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * The three dots and their menu (D.14): Edit and Discard, or Discard alone. The button is 48 dp to press and is laid out
 * as drawn: its top on the row's top edge, its icon ending on the 16 dp inset. It takes the first line's height, and on a
 * row with an action its whole height, so the action's 48 dp target starts under its own and never covers it.
 * The menu opens under it, at its end. Not [enabled] while the row works: the dots stay drawn as they are and take no
 * press, and a menu that was open closes.
 */
@Composable
private fun RowMenuButton(row: OnPhoneRow, enabled: Boolean, onEdit: (String) -> Unit, onDiscard: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    if (!enabled && open) SideEffect { open = false }
    Box(
        Modifier.layout { measurable, constraints ->
            val button = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
            val top = 10.dp.roundToPx()
            val end = 12.dp.roundToPx()
            val below = if (row.action != null) 0 else 14.dp.roundToPx()
            layout((button.width - end).coerceAtLeast(0), (button.height - top - below).coerceAtLeast(0)) {
                button.placeRelative(0, -top)
            }
        },
    ) {
        IconButton(
            onClick = { open = true },
            modifier = Modifier.size(48.dp),
            enabled = enabled,
            colors = IconButtonDefaults.iconButtonColors(
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        ) {
            Icon(WpisnikIcons.More, contentDescription = stringResource(R.string.setup_more_options))
        }
        WpisnikMenu(expanded = open, onDismiss = { open = false }) {
            if (row.menu == RowMenu.EditDiscard) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.home_edit)) },
                    leadingIcon = { Icon(WpisnikIcons.Pen, contentDescription = null) },
                    onClick = {
                        open = false
                        onEdit(row.id)
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.home_discard)) },
                leadingIcon = { Icon(WpisnikIcons.Close, contentDescription = null) },
                onClick = {
                    open = false
                    onDiscard(row.id)
                },
            )
        }
    }
}

/**
 * The state line, 6 dp under the text. A failed item's line holds its action and is 48 dp high, following the text
 * without a gap: the action's label ends on the 16 dp inset (the button reaches 12 dp past it, the chips do not) and
 * what follows starts 8 dp into the line, as drawn. The shared [ActionLine] moves the action under the chips when they
 * do not fit beside it. While [working], the action keeps its colour, place and width and takes no press: an 18 dp ring
 * stands centred over its label, which keeps its place and stays the button's name but is not drawn (as a busy Send).
 */
@Composable
private fun StateLine(row: OnPhoneRow, working: Boolean, onAction: (OnPhoneRow) -> Unit) {
    val action = row.action
    if (action == null) {
        Box(Modifier.padding(top = 6.dp)) { StateItems(row) }
        return
    }
    Box(
        Modifier.layout { measurable, constraints ->
            val line = measurable.measure(constraints)
            layout(line.width, (line.height - 8.dp.roundToPx()).coerceAtLeast(0)) { line.placeRelative(0, 0) }
        },
    ) {
        ActionLine(
            icon = null,
            message = { StateItems(row) },
            action = {
                Box(
                    Modifier.layout { measurable, constraints ->
                        // The button takes 12 dp less than it is wide, so it reaches past the inset by its padding.
                        val reach = 12.dp.roundToPx()
                        val button = measurable.measure(constraints.offset(horizontal = reach))
                        layout((button.width - reach).coerceAtLeast(0), button.height) { button.placeRelative(0, 0) }
                    },
                ) {
                    TextButton(
                        onClick = { onAction(row) },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            .semantics { if (working) progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate },
                        enabled = !working,
                        colors = ButtonDefaults.textButtonColors(disabledContentColor = MaterialTheme.colorScheme.primary),
                    ) {
                        // A label shorter than the 48 dp target still ends on the inset.
                        Box(Modifier.widthIn(min = 24.dp), contentAlignment = Alignment.CenterEnd) {
                            Box(contentAlignment = Alignment.Center) {
                                // Not alpha: a node drawn fully transparent is left out by accessibility services.
                                Text(stringResource(action.label()), modifier = Modifier.drawWithContent { if (!working) drawContent() })
                                if (working) WorkingRing()
                            }
                        }
                    }
                }
            },
        )
    }
}

/**
 * The state chip, the outline Draft chip when the post will be hidden on the site, and the language in capitals (D.2).
 * The state chip keeps its label on one line beside the action, or the action moves under it: its narrowest width is its
 * one-line width. A label wider than the whole row still wraps inside the chip.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StateItems(row: OnPhoneRow) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(if (row.thumbnail != null) 8.dp else 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        val status = stringResource(row.chipLabel)
        val label = if (row.chip == ChipKind.Scheduled && row.dueAt != null && row.displayZone != null) {
            row.dueAt.onPhone(row.displayZone, row.displayYear).around()
        } else status
        val chip = Modifier.width(IntrinsicSize.Max)
        val icon = when (row.chipLabel) {
            R.string.pair_waiting, R.string.pair_waiting_delete -> WpisnikIcons.Clock
            else -> row.chip.icon()
        }
        StateChip(row.chip, label, icon,
            if (row.chip == ChipKind.Scheduled) chip.semantics { stateDescription = status } else chip)
        if (row.draft) StateChip(ChipKind.Outline, stringResource(R.string.home_draft), WpisnikIcons.Draft)
        row.language?.let {
            Text(it.uppercase(), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (row.photoCount > 0 && row.text.isNotBlank()) {
            Text(pluralStringResource(R.plurals.home_photos, row.photoCount, row.photoCount),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** The 18 dp ring of a working action, in the button's content colour; decoration, with no progress stop of its own. */
@Composable
private fun WorkingRing() {
    CircularProgressIndicator(
        modifier = Modifier.size(18.dp).testTag(OUTBOX_WORKING_TAG).clearAndSetSemantics {},
        color = LocalContentColor.current,
        strokeWidth = 2.dp,
    )
}

/** D.3's icons. In the card the outline state chip is Unfinished; Sending draws its ring instead of an icon. */
private fun ChipKind.icon(): ImageVector? = when (this) {
    ChipKind.Outline -> WpisnikIcons.Pen
    ChipKind.Waiting -> WpisnikIcons.CloudOff
    ChipKind.Scheduled -> WpisnikIcons.Clock
    ChipKind.Sending -> null
    ChipKind.Failed -> WpisnikIcons.Problem
}

/** E.3's actions. Author leads to the author dialog and says Fix. */
@StringRes
private fun RowAction.label(): Int = when (this) {
    RowAction.Fix, RowAction.Author -> R.string.home_fix
    RowAction.Read -> R.string.copy_read
    RowAction.CheckFolder -> R.string.child_refresh
    RowAction.Settings -> R.string.setup_settings
    RowAction.Retry -> R.string.home_retry
    RowAction.SendAgain -> R.string.home_send_again
    RowAction.Edit -> R.string.home_edit
    RowAction.SavePhoto -> R.string.home_photo_save
    RowAction.Resolve -> R.string.home_resolve
    RowAction.AllowPhotos -> R.string.home_lfs_check
    RowAction.PhotoLogin -> R.string.home_lfs_sign_in
}

/**
 * Discard asks first (E.3): the post's [text] in the owner's face, so it is clear which post goes, then Cancel first and
 * Discard last in the error colour (D.15). [phoneOnly]: the post may already be on the site, so the sentence says that
 * only the copy on this phone goes.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DiscardDialog(
    text: String, phoneOnly: Boolean, onCancel: () -> Unit, onDiscard: () -> Unit,
    editing: Boolean = false, deleting: Boolean = false, mayHaveLanded: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val title = stringResource(when {
        deleting -> R.string.home_discard_delete_title
        editing -> R.string.home_discard_edit_title
        else -> R.string.home_discard_title
    })
    WpisnikDialog(onCancel) {
        // Named by its title for accessibility services, as a stock AlertDialog names itself; 12 dp as WpisnikDialog's column.
        Column(Modifier.semantics { paneTitle = title }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            Text(text, color = colors.onSurface, style = PostType.note, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                stringResource(when {
                    deleting && mayHaveLanded -> R.string.home_discard_sent_delete
                    deleting -> R.string.home_discard_delete_text
                    editing && mayHaveLanded -> R.string.home_discard_sent_update
                    editing -> R.string.home_discard_edit_text
                    phoneOnly -> R.string.home_discard_text_phone
                    else -> R.string.home_discard_text
                }),
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                DialogButton(R.string.setup_cancel, onCancel)
                // The shared button, in the error colour: it destroys something.
                MaterialTheme(colorScheme = colors.copy(primary = colors.error)) {
                    DialogButton(R.string.home_discard, onDiscard)
                }
            }
        }
    }
}

/** Tags for tests: the card, a row's text (never a site row's `post-row`), a rule between two rows. */
internal const val OUTBOX_CARD_TAG = "outbox-card"
internal const val OUTBOX_ROW_TAG = "outbox-row"
internal const val OUTBOX_RULE_TAG = "outbox-rule"
internal const val OUTBOX_WORKING_TAG = "outbox-working"
