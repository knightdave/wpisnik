package pl.rycerz.wpisnik.ui

import androidx.annotation.StringRes
import pl.rycerz.wpisnik.R
import pl.rycerz.wpisnik.outbox.Outbox
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

internal data class DeliveryChoice(@StringRes val title: Int, val time: OffsetDateTime)
internal data class DeliveryLabel(val day: String, val time: String, val original: String?)

/** A gap offers no instant. During an overlap the writer chooses which offset to keep. */
internal fun deliveryTimes(local: LocalDateTime, zone: ZoneId): List<OffsetDateTime> =
    zone.rules.getValidOffsets(local).map { local.atOffset(it) }

internal fun OffsetDateTime.enoughTimeFrom(now: Instant): Boolean =
    !toInstant().isBefore(now.plus(Outbox.MIN_LEAD))

internal fun deliveryShortcuts(now: ZonedDateTime): List<DeliveryChoice> = buildList {
    val hour = now.plusHours(1).truncatedTo(ChronoUnit.MINUTES)
    add(DeliveryChoice(R.string.send_in_hour, hour.toOffsetDateTime()))
    fun local(title: Int, at: LocalDateTime) {
        for (choice in deliveryTimes(at, now.zone)) {
            if (choice.enoughTimeFrom(now.toInstant())) add(DeliveryChoice(title, choice))
        }
    }
    local(R.string.send_evening, now.toLocalDate().atTime(20, 0))
    local(R.string.send_morning, now.toLocalDate().plusDays(1).atTime(9, 0))
}

internal fun OffsetDateTime.deliveryLabel(zone: ZoneId, locale: Locale, hour24: Boolean): DeliveryLabel {
    val local = atZoneSameInstant(zone)
    val day = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
    val clock = DateTimeFormatter.ofPattern(if (hour24) "HH:mm" else "h:mm a", locale)
    fun utc(at: OffsetDateTime) = if (at.offset.totalSeconds == 0) "UTC" else "UTC${at.offset}"
    val repeated = zone.rules.getValidOffsets(local.toLocalDateTime()).size > 1
    val time = clock.format(local) + if (repeated) " ${utc(local.toOffsetDateTime())}" else ""
    val original = if (local.offset == offset) null else "${day.format(this)} ${clock.format(this)} ${utc(this)}"
    return DeliveryLabel(day.format(local), time, original)
}
