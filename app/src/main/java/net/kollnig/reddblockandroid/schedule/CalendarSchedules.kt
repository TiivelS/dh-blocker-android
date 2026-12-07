package net.kollnig.reddblockandroid.schedule

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.kollnig.reddblockandroid.data.ScheduleTiming.ScheduleType.CALENDAR
import org.json.JSONArray
import java.security.MessageDigest
import java.time.ZoneId

internal object CalendarSchedules {
    private const val TAG = "CalendarSchedules"
    private const val DAY_MS = 24 * 60 * 60 * 1000L
    private const val RETRY_MS = 5 * 60 * 1000L

    data class CalendarOption(val id: Long, val key: String, val name: String, val account: String)

    private lateinit var context: Context
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var refreshJob: Job? = null
    private val refreshTask = Runnable { refresh() }
    private var observing = false
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = schedulesChanged()
    }
    private var windows = CalendarEventWindows(emptyMap())
    private var activeKeys = emptySet<String>()
    private val mutableRevision = MutableStateFlow(0)
    val revision = mutableRevision.asStateFlow()
    var onActiveCalendarsChanged: (() -> Unit)? = null

    fun start(context: Context) {
        this.context = context.applicationContext
        refresh()
    }

    fun hasPermission(context: Context): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.READ_CALENDAR
    ) == PackageManager.PERMISSION_GRANTED

    fun schedulesChanged() {
        if (::context.isInitialized) handler.post(refreshTask)
    }

    fun activeEventStart(key: String): Long? {
        if (!::context.isInitialized || !hasPermission(context)) return null
        return windows.activeEventStart(key, System.currentTimeMillis())
    }

    // Called on the main thread. Provider queries run off the UI and accessibility event paths.
    fun refresh(): Job {
        handler.removeCallbacks(refreshTask)
        refreshJob?.cancel()
        return scope.launch {
            val keys = Schedules.getAll().asSequence()
                .filter { it.isEnabled && it.timing.type == CALENDAR }
                .mapNotNull { it.timing.calendarKey }.toSet()
            val canRead = keys.isNotEmpty() && hasPermission(context) &&
                context.getSystemService(UserManager::class.java).isUserUnlocked
            updateObserver(canRead)
            val now = System.currentTimeMillis()
            val events = if (canRead) withContext(Dispatchers.IO) { readEvents(keys, now) } else null
            windows = events ?: CalendarEventWindows(emptyMap())

            val checkedAt = System.currentTimeMillis()
            val next = when {
                !canRead -> null
                events == null || checkedAt >= now + DAY_MS -> checkedAt + RETRY_MS
                else -> events.nextBoundary(checkedAt, now + DAY_MS)
            }
            scheduleRefresh(next)
            val active = keys.filterTo(mutableSetOf()) { activeEventStart(it) != null }
            if (canRead || activeKeys.isNotEmpty()) mutableRevision.value++
            if (activeKeys != active) {
                activeKeys = active
                onActiveCalendarsChanged?.invoke()
            }
        }.also { refreshJob = it }
    }

    private fun updateObserver(shouldObserve: Boolean) {
        if (shouldObserve == observing) return
        if (shouldObserve) {
            try {
                context.contentResolver.registerContentObserver(
                    "content://${CalendarContract.AUTHORITY}".toUri(), true, observer
                )
            } catch (_: SecurityException) {
                return
            }
        } else {
            context.contentResolver.unregisterContentObserver(observer)
        }
        observing = shouldObserve
    }

    private fun scheduleRefresh(next: Long?) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val alarm = PendingIntent.getBroadcast(
            context, 0, Intent(context, CalendarRefreshReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or if (next == null) PendingIntent.FLAG_NO_CREATE else 0
        )
        if (alarm == null) return
        if (next == null) {
            alarms.cancel(alarm)
            return
        }

        // The handler covers boundaries while the accessibility service is running,
        // even on Android versions that delay alarms without special access.
        handler.postDelayed(refreshTask, (next - System.currentTimeMillis()).coerceAtLeast(0))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()) {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, alarm)
                return
            } catch (_: SecurityException) {
                // Exact alarm access may have changed since the check above.
            }
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, alarm)
    }

    fun listCalendars(context: Context): List<CalendarOption>? = readProvider {
        val projection = arrayOf(
            Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME,
            Calendars.ACCOUNT_NAME, Calendars.ACCOUNT_TYPE, Calendars.NAME, Calendars.OWNER_ACCOUNT
        )
        context.contentResolver.query(Calendars.CONTENT_URI, projection, null, null, null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val name = cursor.getString(1)?.takeIf { it.isNotBlank() } ?: continue
                    val account = cursor.getString(2).orEmpty()
                    val internalName = cursor.getString(4)?.takeIf { it.isNotBlank() }
                    // Calendar row IDs are local to the device. Prefer the account and sync name
                    // so restoring a schedule cannot silently bind it to a reused row ID.
                    val identity = JSONArray(listOf(cursor.getString(3), account, cursor.getString(5)))
                    if (internalName == null) identity.put(id).put(name) else identity.put(internalName)
                    val key = MessageDigest.getInstance("SHA-256")
                        .digest(identity.toString().toByteArray()).joinToString("") { "%02x".format(it) }
                    add(CalendarOption(id, key, name, account))
                }
            }.groupBy { it.key }.values.flatMap { calendars ->
                if (calendars.size == 1) calendars else calendars.map { it.copy(key = "${it.key}:${it.id}") }
            }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        }
    }

    private fun readEvents(keys: Set<String>, now: Long): CalendarEventWindows? = readProvider {
        val calendars = listCalendars(context) ?: return@readProvider null
        val byId = calendars.filter { it.key in keys }.associate { it.id to it.key }
        if (byId.isEmpty()) return@readProvider CalendarEventWindows(emptyMap())

        val zone = ZoneId.systemDefault()
        // Pad the query to include UTC-encoded dates of all-day events in any time zone.
        val uri = Instances.CONTENT_URI.buildUpon()
            .appendPath((now - DAY_MS).toString()).appendPath((now + 2 * DAY_MS).toString()).build()
        val projection = arrayOf(
            Instances.CALENDAR_ID, Instances.BEGIN, Instances.END, Events.ALL_DAY,
            Events.STATUS, Events.AVAILABILITY, Events.SELF_ATTENDEE_STATUS
        )
        val placeholders = byId.keys.joinToString(",") { "?" }
        context.contentResolver.query(
            uri, projection, "${Instances.CALENDAR_ID} IN ($placeholders)",
            byId.keys.map { it.toString() }.toTypedArray(), null
        )?.use { cursor ->
            val events = mutableMapOf<String, MutableList<CalendarEventWindow>>()
            while (cursor.moveToNext()) {
                val key = byId[cursor.getLong(0)] ?: continue
                if (cursor.getInt(4) == Events.STATUS_CANCELED ||
                    cursor.getInt(5) == Events.AVAILABILITY_FREE ||
                    cursor.getInt(6) == Attendees.ATTENDEE_STATUS_DECLINED
                ) continue
                val window = CalendarEventWindow.fromInstance(
                    cursor.getLong(1), cursor.getLong(2), cursor.getInt(3) != 0, zone
                )
                events.getOrPut(key) { mutableListOf() }.add(window)
            }
            CalendarEventWindows(events)
        }
    }

    private fun <T> readProvider(query: () -> T?): T? = try {
        query()
    } catch (error: RuntimeException) {
        Log.w(TAG, "Calendar provider is unavailable", error)
        null
    }
}

class CalendarRefreshReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CalendarSchedules.refresh().invokeOnCompletion { pending.finish() }
    }
}
