package dev.nostos.tools

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.os.CancellationSignal
import android.provider.CalendarContract.Instances
import dev.nostos.core.obj
import dev.nostos.net.Problem
import dev.nostos.net.requireSafe
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** Only visible calendars. The default projection never requests titles from Android. */
internal object Agenda {
    fun permission(context: Context) {
        requireSafe(context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED,
            "Calendar permission is off. Review tools in Nostos settings.")
    }

    private fun utc(day: java.time.LocalDate) = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    fun columns(titles: Boolean) = buildList {
        add(Instances.BEGIN)
        add(Instances.END)
        add(Instances.ALL_DAY)
        add(Instances.AVAILABILITY)
        if (titles) add(Instances.TITLE)
    }.toTypedArray()

    @SuppressLint("MissingPermission")
    suspend fun read(context: Context, range: AgendaRange): JSONObject = withContext(Dispatchers.IO) {
        permission(context)
        // Android stores all-day boundaries at midnight UTC, timed events as instants.
        val uri = Instances.CONTENT_URI.buildUpon().apply {
            ContentUris.appendId(this, minOf(range.start, utc(range.first)))
            ContentUris.appendId(this, maxOf(range.end, utc(range.until)))
        }.build()
        val signal = CancellationSignal()
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { signal.cancel() }
            continuation.resumeWith(runCatching {
                context.contentResolver.query(uri, columns(range.titles),
                    "${Instances.VISIBLE}=1 AND (${Instances.STATUS} IS NULL OR ${Instances.STATUS}<>?) " +
                        "AND (${Instances.SELF_ATTENDEE_STATUS} IS NULL OR ${Instances.SELF_ATTENDEE_STATUS}<>?)",
                    arrayOf(Instances.STATUS_CANCELED.toString(), android.provider.CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED.toString()),
                    "${Instances.BEGIN} ASC", signal)?.use { rows -> extract(rows, range) }
                    ?: throw Problem("Calendar data is unavailable on this device.")
            })
        }
    }

    internal fun extract(rows: Cursor, range: AgendaRange): JSONObject {
        val events = JSONArray()
        var more = false
        var scanned = 0
        while (rows.moveToNext()) {
            if (++scanned > 512) { more = true; break }
            val start = rows.getLong(0)
            val end = rows.getLong(1)
            val allDay = rows.getInt(2) != 0
            val from = if (allDay) utc(range.first) else range.start
            val until = if (allDay) utc(range.until) else range.end
            if (start >= until || end < start || end <= from && start < from) continue
            if (events.length() == 16) { more = true; break }
            fun format(ms: Long): String {
                val instant = Instant.ofEpochMilli(ms)
                return if (allDay) instant.atZone(ZoneOffset.UTC).toLocalDate().toString()
                else instant.atZone(range.zone).toOffsetDateTime().toString()
            }
            events.put(obj("start" to format(start), "end_exclusive" to format(end), "all_day" to allDay,
                "availability" to when (rows.getInt(3)) {
                    Instances.AVAILABILITY_FREE -> "free"
                    Instances.AVAILABILITY_TENTATIVE -> "tentative"
                    else -> "busy"
                }, "title" to if (range.titles && !rows.isNull(4)) rows.getString(4).clean(100) else null))
        }
        return obj("scope" to "Visible device calendars", "zone" to range.zone.id,
            "from" to range.first.toString(), "until_exclusive" to range.until.toString(),
            "titles" to range.titles, "untrusted_events" to events, "incomplete" to more)
    }
}
