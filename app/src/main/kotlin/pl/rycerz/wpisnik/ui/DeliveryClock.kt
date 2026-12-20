package pl.rycerz.wpisnik.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import pl.rycerz.wpisnik.R
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** Invalidate a visible choice when the phone clock changes, including while the screen was stopped. */
@Composable
internal fun deliveryClock(
    read: () -> ZonedDateTime = ZonedDateTime::now,
    onChange: () -> Unit = {},
): ZonedDateTime {
    val context = LocalContext.current
    val clock by rememberUpdatedState(read)
    var now by remember { mutableStateOf(clock()) }
    val changed by rememberUpdatedState(onChange)
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { now = clock() }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                now = clock()
                if (intent.action != Intent.ACTION_TIME_TICK) changed()
            }
        }
        val filter = IntentFilter(Intent.ACTION_TIME_TICK).apply {
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    return now
}

@Composable
internal fun OffsetDateTime.onPhone(zone: ZoneId, homeYear: Int? = null): DeliveryLabel =
    deliveryLabel(zone, LocalConfiguration.current.locales[0], DateFormat.is24HourFormat(LocalContext.current), homeYear)

@Composable
internal fun DeliveryLabel.around(): String {
    val local = stringResource(R.string.send_around, day, time)
    return if (original == null) local else local + "\n" + stringResource(R.string.send_original, original)
}
