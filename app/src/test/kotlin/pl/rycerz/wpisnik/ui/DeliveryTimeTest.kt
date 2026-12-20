package pl.rycerz.wpisnik.ui

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Locale

class DeliveryTimeTest {
    private val zone = ZoneId.of("Europe/Warsaw")

    @Test fun skippedMinutesHaveNoChoiceAndRepeatedMinutesOfferBothOffsets() {
        assertTrue(deliveryTimes(LocalDateTime.parse("2028-03-26T02:30"), zone).isEmpty())
        val choices = deliveryTimes(LocalDateTime.parse("2028-10-29T02:30"), zone)
        assertEquals(listOf("2028-10-29T02:30+02:00", "2028-10-29T02:30+01:00"), choices.map { it.toString() })
        assertEquals(listOf("02:30 UTC+02:00", "02:30 UTC+01:00"), choices.map {
            it.deliveryLabel(zone, Locale.UK, true).time
        })
    }

    @Test fun oneHourUsesElapsedTimeAndMorningAndEveningUseTheCalendar() {
        fun options(local: String) = deliveryShortcuts(LocalDateTime.parse(local).atZone(zone)).map { it.time.toString() }
        assertEquals(listOf("2028-03-26T03:20+02:00", "2028-03-26T09:00+02:00", "2028-03-26T20:00+02:00", "2028-03-27T09:00+02:00"),
            options("2028-03-26T01:20"))
        assertEquals(listOf("2028-10-29T00:45+02:00", "2028-10-29T09:00+01:00"), options("2028-10-28T23:45"))
        assertEquals(3, options("2028-03-25T08:00:00").size) // In an hour already offers 09:00.
        assertEquals(3, options("2028-03-25T08:59:01").size)
        assertEquals(2, options("2028-03-25T19:59:01").size)
        assertEquals(3, options("2028-03-25T19:59:00").size)
    }

    @Test fun theOriginalDayAndOffsetStayVisibleAfterTravel() {
        val choice = OffsetDateTime.parse("2028-03-26T00:15+01:00")
        val local = choice.deliveryLabel(zone, Locale.UK, true)
        assertEquals("00:15", local.time)
        assertEquals("26 Mar 2028", local.day)
        assertNull(local.original)
        val away = choice.deliveryLabel(ZoneId.of("America/New_York"), Locale.US, false)
        assertEquals("7:15 PM", away.time)
        assertEquals("Mar 25, 2028", away.day)
        assertEquals("26 Mar", choice.deliveryLabel(zone, Locale.US, false, homeYear = 2028).day)
        assertEquals("26 Mar 2028", choice.deliveryLabel(zone, Locale.US, false, homeYear = 2027).day)
        assertEquals("Mar 26, 2028 12:15 AM UTC+01:00", away.original)
        assertEquals("26 mar 2028", choice.deliveryLabel(zone, Locale.forLanguageTag("pl"), true).day)
    }
}
