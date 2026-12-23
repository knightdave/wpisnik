package pl.rycerz.wpisnik.core.post

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZoneOffset.UTC
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale

object PostDate {
    data class Parsed(val instant: Instant, val format: String)

    private const val ISO_MILLIS = "iso-millis-z"
    private const val ISO_UTC = "iso-z"
    private const val ISO_OFFSET = "iso-offset"
    private const val DATE = "date"
    private const val LONG_MONTH = "d-mmmm-yyyy"
    private const val SHORT_MONTH = "d-mmm-yyyy"
    private const val JEKYLL = "ymd-hms-offset"
    private const val ISO_TIME = "uuuu-MM-dd'T'HH:mm:ss"

    private fun formatter(pattern: String, englishMonth: Boolean = false): DateTimeFormatter {
        val builder = DateTimeFormatterBuilder()
        if (englishMonth) builder.parseCaseInsensitive()
        return builder.appendPattern(pattern).toFormatter(Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT)
    }

    private val formatters = mapOf(
        ISO_MILLIS to formatter("${ISO_TIME}.SSS'Z'"),
        ISO_UTC to formatter("${ISO_TIME}'Z'"),
        ISO_OFFSET to formatter("${ISO_TIME}xxx"),
        DATE to formatter("uuuu-MM-dd"),
        LONG_MONTH to formatter("d MMMM uuuu", englishMonth = true),
        SHORT_MONTH to formatter("d MMM uuuu", englishMonth = true),
        JEKYLL to formatter("uuuu-MM-dd HH:mm:ss xx"),
    )
    val FORMATS: List<String> get() = formatters.keys.toList()

    fun hasTime(format: String): Boolean = format != DATE && format != LONG_MONTH && format != SHORT_MONTH

    // uuuu writes a four-digit magnitude or a signed, unpadded magnitude of five to nine digits.
    private val englishDate = Regex("""[0-9]{1,2} ([a-zA-Z]+) (?:-?[0-9]{4}|[+-][1-9][0-9]{4,8})""")

    fun parse(text: String): Parsed? {
        try {
            if (text.endsWith('Z')) {
                val dot = text.indexOf('.')
                val whole = if (dot < 0) text else text.substring(0, dot) + "Z"
                val seconds = LocalDateTime.parse(whole, formatters.getValue(ISO_UTC)).toInstant(UTC)
                if (dot < 0) return Parsed(seconds, ISO_UTC)
                val digits = text.substring(dot + 1, text.lastIndex)
                if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return null
                // Instant stores nanoseconds even when the source has finer precision.
                val nanos = digits.take(9).padEnd(9, '0').toLong()
                return Parsed(seconds.plusNanos(nanos), ISO_MILLIS)
            }
            if (':' in text) {
                val format = if ('T' in text) ISO_OFFSET else JEKYLL
                return Parsed(OffsetDateTime.parse(text, formatters.getValue(format)).toInstant(), format)
            }
            val month = englishDate.matchEntire(text)?.groupValues?.get(1)
            val format = when {
                month == null -> DATE
                month.length == 3 -> SHORT_MONTH // May has identical long and short forms.
                else -> LONG_MONTH
            }
            val date = LocalDate.parse(text, formatters.getValue(format))
            return Parsed(date.atStartOfDay().toInstant(UTC), format)
        } catch (_: DateTimeParseException) {
            return null
        }
    }

    /** The day written in the source, before converting the timestamp to an instant. */
    fun localDate(text: String): LocalDate? {
        val parsed = parse(text) ?: return null
        return when (parsed.format) {
            ISO_OFFSET, JEKYLL -> OffsetDateTime.parse(text, formatters.getValue(parsed.format)).toLocalDate()
            else -> parsed.instant.atOffset(UTC).toLocalDate()
        }
    }

    fun format(time: OffsetDateTime, format: String): String {
        val formatter = requireNotNull(formatters[format]) { "Unknown post date format: $format" }
        val value = when (format) {
            ISO_MILLIS, ISO_UTC -> time.withOffsetSameInstant(UTC)
            ISO_OFFSET, JEKYLL -> atWholeMinuteOffset(time)
            else -> time
        }
        return formatter.format(value)
    }

    private fun atWholeMinuteOffset(time: OffsetDateTime): OffsetDateTime {
        val seconds = time.offset.totalSeconds
        val wholeMinutes = seconds / 60
        fun atMinute(minutes: Int) = time.withOffsetSameInstant(ZoneOffset.ofTotalSeconds(minutes * 60))
        return try {
            atMinute(wholeMinutes)
        } catch (_: DateTimeException) {
            // At a date limit, truncating can cross into an unrepresentable day. The other minute stays in range.
            atMinute(wholeMinutes + if (seconds > 0) 1 else -1)
        }
    }
}
