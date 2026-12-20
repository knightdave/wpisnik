package pl.rycerz.wpisnik.ui.composer

import android.app.DatePickerDialog
import android.app.Dialog
import android.app.TimePickerDialog
import android.os.Bundle
import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.ui.around
import pl.rycerz.wpisnik.ui.deliveryShortcuts
import pl.rycerz.wpisnik.ui.deliveryTimes
import pl.rycerz.wpisnik.ui.enoughTimeFrom
import pl.rycerz.wpisnik.ui.onPhone
import pl.rycerz.wpisnik.ui.parts.DialogButton
import pl.rycerz.wpisnik.ui.parts.WpisnikDialog
import pl.rycerz.wpisnik.ui.parts.WpisnikIcons
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZonedDateTime

@Composable
internal fun RemoveTimeQuestion(stay: () -> Unit, leave: () -> Unit) {
    val title = stringResource(R.string.send_leave_title)
    WpisnikDialog(stay) {
        Column(Modifier.semantics { paneTitle = title }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            Text(
                stringResource(R.string.send_leave_help), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                DialogButton(R.string.send_stay, stay)
                DialogButton(R.string.send_leave, leave)
            }
        }
    }
}

@Composable
internal fun ScheduleButton(enabled: Boolean, draft: Boolean, selected: Boolean, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val reason = if (draft) stringResource(R.string.send_later_draft) else null
    IconButton(
        onClick = open,
        enabled = enabled,
        modifier = Modifier.testTag("composer-time").semantics { if (reason != null) stateDescription = reason },
        colors = if (selected) IconButtonDefaults.iconButtonColors(
            containerColor = colors.tertiaryContainer, contentColor = colors.onTertiaryContainer,
        ) else IconButtonDefaults.iconButtonColors(contentColor = colors.primary),
    ) {
        Icon(WpisnikIcons.Later, stringResource(if (selected) R.string.send_change else R.string.send_later))
    }
}

@Composable
internal fun ScheduleBand(
    due: OffsetDateTime, now: ZonedDateTime, expired: Boolean, enabled: Boolean, compact: Boolean, remove: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        color = if (expired) colors.surfaceContainerLowest else colors.tertiaryContainer,
        contentColor = if (expired) colors.error else colors.onTertiaryContainer,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(WpisnikIcons.Clock, null, Modifier.size(18.dp))
            Text(
                if (expired) stringResource(R.string.composer_invalid_time) else due.onPhone(now.zone).around(),
                (if (compact) Modifier else Modifier.weight(1f)).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
            )
            IconButton(onClick = remove, enabled = enabled) {
                Icon(WpisnikIcons.Close, stringResource(R.string.send_remove))
            }
        }
    }
}

@Composable
internal fun ScheduleSheet(now: ZonedDateTime, chosen: OffsetDateTime?, close: () -> Unit, choose: (OffsetDateTime) -> Unit) {
    val initial = chosen?.atZoneSameInstant(now.zone) ?: now.plusHours(1)
    var step by rememberSaveable { mutableStateOf(PickStep.Options) }
    var day by rememberSaveable { mutableStateOf(initial.toLocalDate()) }
    var time by rememberSaveable { mutableStateOf(initial.toLocalTime().withSecond(0).withNano(0)) }
    val choices = deliveryTimes(day.atTime(time), now.zone)
    val error = when (step) {
        PickStep.Check -> when {
            choices.isEmpty() -> R.string.send_nonexistent
            choices.none { it.enoughTimeFrom(now.toInstant()) } -> R.string.composer_invalid_time
            else -> R.string.send_twice
        }
        else -> null
    }
    ComposerSheet(close) {
        Text(
            stringResource(R.string.send_later), Modifier.padding(vertical = 8.dp).semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
        )
        Text(
            stringResource(R.string.send_later_help), Modifier.padding(bottom = 12.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (error != null) {
            Text(
                stringResource(error), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                color = if (error == R.string.send_twice) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
            )
            if (error == R.string.send_twice) {
                for (choice in choices) {
                    if (choice.enoughTimeFrom(now.toInstant())) {
                        val label = choice.onPhone(now.zone)
                        TimeOption(label.day, label.time) { choose(choice) }
                    }
                }
                HorizontalDivider()
            }
        }
        for (choice in deliveryShortcuts(now)) {
            val label = choice.time.onPhone(now.zone)
            TimeOption(stringResource(choice.title), label.day + ", " + label.time) { choose(choice.time) }
        }
        HorizontalDivider()
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button) { step = PickStep.Day }
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(WpisnikIcons.Calendar, null)
            Text(stringResource(R.string.send_pick), style = MaterialTheme.typography.bodyLarge)
        }
    }
    val context = LocalContext.current
    val currentTime by rememberUpdatedState(now)
    val select by rememberUpdatedState(choose)
    when (step) {
        PickStep.Day -> PickerDialog({ step = PickStep.Options }) {
            DatePickerDialog(context, { _, year, month, date ->
                day = LocalDate.of(year, month + 1, date)
                step = PickStep.Hour
            }, day.year, day.monthValue - 1, day.dayOfMonth).apply {
                // DatePicker takes midnight in the device zone, including in a restored picker.
                datePicker.minDate = now.toLocalDate().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            }
        }
        PickStep.Hour -> PickerDialog({ step = PickStep.Options }) {
            TimePickerDialog(context, { _, hour, minute ->
                time = java.time.LocalTime.of(hour, minute)
                val candidate = deliveryTimes(day.atTime(time), currentTime.zone).singleOrNull()
                if (candidate == null || !candidate.enoughTimeFrom(currentTime.toInstant())) {
                    step = PickStep.Check
                } else select(candidate)
            }, time.hour, time.minute, DateFormat.is24HourFormat(context))
        }
        else -> Unit
    }
}

private enum class PickStep { Options, Day, Hour, Check }

@Composable
private fun TimeOption(title: String, time: String, choose: () -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = choose)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.Center,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.weight(1f))
        Text(time, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
    }
}

/** Save the platform picker's in-progress selection, including changes before the writer presses OK. */
private class PickerState(val saved: Bundle? = null) {
    var dialog: Dialog? = null
}

private val pickerSaver = Saver<PickerState, Bundle>(
    save = { it.dialog?.onSaveInstanceState() ?: it.saved },
    restore = { PickerState(it) },
)

@Composable
private fun PickerDialog(cancel: () -> Unit, create: () -> Dialog) {
    val state = rememberSaveable(saver = pickerSaver) { PickerState() }
    DisposableEffect(state) {
        val dialog = create()
        state.dialog = dialog
        dialog.setOnCancelListener { cancel() }
        state.saved?.let(dialog::onRestoreInstanceState)
        dialog.show()
        onDispose {
            dialog.dismiss()
            state.dialog = null
        }
    }
}
