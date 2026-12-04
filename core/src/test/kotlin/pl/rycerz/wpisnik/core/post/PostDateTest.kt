package pl.rycerz.wpisnik.core.post

import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class PostDateTest {
    private fun p(text: String) = PostDate.parse(text)

    @Test fun readsTheFourSiteFormatsAndThreeMore() {
        assertEquals(PostDate.Parsed(Instant.parse("2020-03-23T00:00:00Z"), "date"), p("2020-03-23"))
        assertEquals(PostDate.Parsed(Instant.parse("2024-04-02T12:36:26.837Z"), "iso-millis-z"), p("2024-04-02T12:36:26.837Z"))
        assertEquals(PostDate.Parsed(Instant.parse("2026-01-05T10:00:00Z"), "iso-z"), p("2026-01-05T10:00:00Z"))
        assertEquals(PostDate.Parsed(Instant.parse("2026-12-02T13:05:12Z"), "iso-offset"), p("2026-12-02T14:05:12+01:00"))
        assertEquals(PostDate.Parsed(Instant.parse("2026-01-30T00:00:00Z"), "d-mmmm-yyyy"), p("30 January 2026"))
        assertEquals(PostDate.Parsed(Instant.parse("2026-04-02T00:00:00Z"), "d-mmm-yyyy"), p("2 Apr 2026"))
        assertEquals("d-mmm-yyyy", p("2 apr 2026")?.format)
        assertEquals(PostDate.Parsed(Instant.parse("2026-01-30T09:00:00Z"), "ymd-hms-offset"), p("2026-01-30 10:00:00 +0100"))
        assertEquals("d-mmm-yyyy", p("9 May 2026")?.format)
        assertEquals("iso-z", p("2026-07-09T06:00:00Z")?.format)
        listOf("", "tomorrow", "2026-13-40", "32 Jan 2026", "2 Foo 2026", "2026-12-02 14:05").forEach { assertNull(it, p(it)) }
    }

    @Test fun writesEachFormat() {
        val t = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
        assertEquals(
            listOf(
                "2026-12-02T13:05:12.000Z", "2026-12-02T13:05:12Z", "2026-12-02T14:05:12+01:00",
                "2026-12-02", "2 December 2026", "2 Dec 2026", "2026-12-02 14:05:12 +0100",
            ),
            PostDate.FORMATS.map { PostDate.format(t, it) },
        )
        assertEquals("2026-12-03", PostDate.format(OffsetDateTime.parse("2026-12-03T00:30:00+01:00"), "date"))
        val utc = OffsetDateTime.parse("2026-05-09T08:00:00Z")
        assertEquals("2026-05-09T08:00:00+00:00", PostDate.format(utc, "iso-offset"))
        assertEquals("2026-05-09 08:00:00 +0000", PostDate.format(utc, "ymd-hms-offset"))
        assertThrows(IllegalArgumentException::class.java) { PostDate.format(t, "rfc822") }
    }

    @Test fun everyWrittenDateReadsBackInItsFormat() {
        // May has the same short and long name.
        val times = listOf("2026-07-09T08:00:00+02:00", "2026-03-01T00:00:00Z", "2026-11-30T23:59:59-05:00")
        for (time in times.map(OffsetDateTime::parse)) {
            for (format in PostDate.FORMATS) {
                assertEquals("$time $format", format, p(PostDate.format(time, format))?.format)
            }
        }
    }

    @Test fun fractionsUseNanosecondPrecisionAndWriteThreeUtcDigits() {
        val whole = Instant.parse("2024-02-29T23:59:59Z")
        for ((digits, nanos) in listOf("1" to 100_000_000L, "001" to 1_000_000L, "123456789987" to 123_456_789L)) {
            assertEquals(PostDate.Parsed(whole.plusNanos(nanos), "iso-millis-z"), p("2024-02-29T23:59:59.${digits}Z"))
        }
        val time = OffsetDateTime.parse("2024-03-01T00:59:59.789654321+01:00")
        assertEquals("2024-02-29T23:59:59.789Z", PostDate.format(time, "iso-millis-z"))
    }

    @Test fun refusesInvalidCalendarDatesTimesAndOffsets() {
        for (text in listOf(
            "2025-02-29", "31 April 2026", "2024-02-29T24:00:00Z", "2024-02-29T12:00:60Z",
            "2024-02-29T12:00:00.Z", "2024-02-29T12:00:00.123456789xZ", "2024-02-29T12:00:00+19:00",
            "2024-02-29 12:00:00 Z", "2024-02-29T12:00:00", " 2 Apr 2026",
        )) assertNull(text, p(text))
    }

    @Test fun minuteOffsetFormatsPreserveTheInstantForHistoricalOffsets() {
        for (offset in listOf("+00:19:32", "-00:19:32", "-00:00:30")) {
            val time = OffsetDateTime.parse("1900-01-01T00:00:01$offset")
            for (format in listOf("iso-offset", "ymd-hms-offset")) {
                assertEquals("$offset $format", PostDate.Parsed(time.toInstant(), format), p(PostDate.format(time, format)))
            }
            assertEquals("1900-01-01", PostDate.format(time, "date"))
        }
    }

    @Test fun englishDatesReadTheSameYearTheirFormatterWrites() {
        for (year in listOf(-1, 0, 9999, 10000)) {
            val time = OffsetDateTime.parse("2024-02-20T00:00:00Z").withYear(year)
            for (format in listOf("d-mmm-yyyy", "d-mmmm-yyyy")) {
                assertEquals(PostDate.Parsed(time.toInstant(), format), p(PostDate.format(time, format)))
            }
        }
    }

    @Test fun englishDatesRefusePaddedAliasesOfSignedYears() {
        for (year in listOf("+0000002026", "-00001", "+010000", "-09999", "+2026", "10000")) {
            for (month in listOf("Feb", "February")) {
                val text = "20 $month $year"
                assertNull(text, p(text))
            }
        }
    }

    @Test fun numericOffsetsKeepRepresentableInstantsAtBothDateLimits() {
        for (seconds in listOf(1, 59, 1172, 64799)) {
            val positive = ZoneOffset.ofTotalSeconds(seconds)
            val negative = ZoneOffset.ofTotalSeconds(-seconds)
            for (time in listOf(LocalDateTime.MIN.atOffset(positive), LocalDateTime.MAX.atOffset(negative))) {
                val instant = time.toInstant().truncatedTo(ChronoUnit.SECONDS)
                for (format in listOf("iso-offset", "ymd-hms-offset")) {
                    assertEquals("$time $format", PostDate.Parsed(instant, format), p(PostDate.format(time, format)))
                }
            }
        }
    }
}
