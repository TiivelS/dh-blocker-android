package net.kollnig.reddblockandroid.schedule

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

internal data class CalendarEventWindow(val start: Long, val end: Long) {
    companion object {
        fun fromInstance(start: Long, end: Long, allDay: Boolean, zone: ZoneId): CalendarEventWindow {
            if (!allDay) return CalendarEventWindow(start, end)

            // The provider encodes all-day event dates as midnight UTC.
            fun localMidnight(millis: Long): Long = Instant.ofEpochMilli(millis)
                .atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()

            return CalendarEventWindow(localMidnight(start), localMidnight(end))
        }
    }
}

internal class CalendarEventWindows(private val byCalendar: Map<String, List<CalendarEventWindow>>) {
    fun activeEventStart(calendarKey: String, now: Long): Long? = byCalendar[calendarKey].orEmpty()
        .asSequence()
        .filter { it.start <= now && now < it.end }
        .minOfOrNull { it.start }

    fun nextBoundary(now: Long, refreshBy: Long): Long = byCalendar.values.asSequence().flatten()
        .filter { it.start < it.end && it.end > now }
        .minOfOrNull { if (it.start > now) it.start else it.end }
        ?.coerceAtMost(refreshBy) ?: refreshBy
}
