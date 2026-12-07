package net.kollnig.reddblockandroid.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class CalendarEventWindowsTest {
    @Test
    fun `selected calendar blocks from the start up to but excluding the end`() {
        val windows = CalendarEventWindows(mapOf(
            "work" to listOf(CalendarEventWindow(100L, 200L)),
            "personal" to listOf(CalendarEventWindow(50L, 300L))
        ))

        assertNull(windows.activeEventStart("work", 99L))
        assertEquals(100L, windows.activeEventStart("work", 100L))
        assertEquals(100L, windows.activeEventStart("work", 199L))
        assertNull(windows.activeEventStart("work", 200L))
        assertNull(windows.activeEventStart("removed", 150L))
    }

    @Test
    fun `overlapping events keep the calendar active and expose their boundaries`() {
        val windows = CalendarEventWindows(mapOf(
            "work" to listOf(CalendarEventWindow(100L, 150L), CalendarEventWindow(120L, 200L)),
            "personal" to listOf(CalendarEventWindow(110L, 110L), CalendarEventWindow(300L, 350L))
        ))

        assertEquals(100L, windows.nextBoundary(99L, 250L))
        assertEquals(120L, windows.nextBoundary(100L, 250L))
        assertEquals(100L, windows.activeEventStart("work", 120L))
        assertEquals(150L, windows.nextBoundary(120L, 250L))
        assertEquals(120L, windows.activeEventStart("work", 150L))
        assertEquals(200L, windows.nextBoundary(150L, 250L))
        assertEquals(250L, windows.nextBoundary(200L, 250L))
    }

    @Test
    fun `all day events use local midnights across a daylight saving transition`() {
        val zone = ZoneId.of("Europe/Tallinn")
        val start = Instant.parse("2026-03-29T00:00:00Z").toEpochMilli()
        val end = Instant.parse("2026-03-30T00:00:00Z").toEpochMilli()

        val allDay = CalendarEventWindow.fromInstance(start, end, allDay = true, zone)
        assertEquals(Instant.parse("2026-03-28T22:00:00Z").toEpochMilli(), allDay.start)
        assertEquals(Instant.parse("2026-03-29T21:00:00Z").toEpochMilli(), allDay.end)
        assertEquals(CalendarEventWindow(start, end), CalendarEventWindow.fromInstance(start, end, allDay = false, zone))
    }
}
