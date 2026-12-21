package dev.nostos.data

import android.content.ContentValues
import android.content.Context
import androidx.core.database.sqlite.transaction
import dev.nostos.core.*
import dev.nostos.net.requireSafe
import dev.nostos.tools.ReminderTime
import java.time.Clock
import org.json.JSONObject

internal data class Reminder(val id: Int, val text: String, val due: Long)

/** Notifications are scheduled and delivered locally. Android gets one wake-up, with no user data. */
internal interface AlertPlatform {
    fun enabled(): Boolean
    fun next(at: Long?)
    fun post(item: Reminder): Boolean
    fun dismiss(id: Int)
}

/**
 * All entry points, including the system receiver, serialize lookup, scheduling and delivery.
 * Never trust text or a timestamp from an alarm. Resolve the current row from SQLite.
 */
internal class Reminders(private val db: History, private val alerts: AlertPlatform) {
    constructor(context: Context, db: History) : this(db, AndroidAlerts(context.applicationContext))

    private val pending = "remindAt>0 AND done=0 AND alerted=0"
    private fun upcoming(): Long? = db.readableDatabase.rawQuery(
        "SELECT remindAt FROM notebook WHERE $pending ORDER BY remindAt LIMIT 1", null
    ).use { if (it.moveToFirst()) it.getLong(0) else null }

    fun create(profile: String, text: String, list: String, due: Long, clock: Clock = Clock.systemDefaultZone()): Int =
        synchronized(lock) {
            requireSafe(due > clock.millis() && due <= clock.instant().atZone(clock.zone).plusYears(1).toInstant().toEpochMilli(),
                "Choose a future reminder within a year.")
            requireSafe(alerts.enabled(), "Notifications are off. Enable them for Nostos before setting a reminder.")
            db.writableDatabase.transaction {
                val id = db.addEntry(profile, true, text, list, due)
                alerts.next(upcoming())
                id
            }
        }

    fun tool(profile: String, ability: Ability, args: JSONObject, clock: Clock = Clock.systemDefaultZone()): JSONObject =
        synchronized(lock) {
            when (ability) {
                Ability.Reminder -> {
                    val due = ReminderTime.at(args, clock)
                    val id = create(profile, args.getString("task"), args.str("list"), due.toInstant().toEpochMilli(), clock)
                    obj("scheduled" to true, "id" to id, "time" to due.toOffsetDateTime().toString(),
                        "delivery" to "Local notification. Android may delay delivery.")
                }
                Ability.CompleteTask -> {
                    val result = db.notebook(profile, ability, args)
                    clear(result.getInt("id"))
                    result
                }
                else -> db.notebook(profile, ability, args)
            }
        }

    fun change(profile: String, item: NotebookEntry, delete: Boolean) = synchronized(lock) {
        val changed = if (delete) db.deleteEntry(profile, item.id) else db.setDone(profile, item.id, item.body, !item.done)
        requireSafe(changed, "This item has changed. Reopen the notebook.")
        if (item.remindAt > 0) clear(item.id)
    }

    fun removeProfile(profile: String) = synchronized(lock) {
        val ids = db.readableDatabase.rawQuery("SELECT id FROM notebook WHERE profile=? AND remindAt>0",
            arrayOf(profile)).use { rows -> buildList { while (rows.moveToNext()) add(rows.getInt(0)) } }
        db.deleteProfile(profile)
        // Any obsolete alarm would find no task, even if Android refuses cancellation.
        if (ids.isNotEmpty()) {
            for (id in ids) runCatching { alerts.dismiss(id) }
            runCatching { alerts.next(upcoming()) }
        }
    }

    private fun clear(id: Int) {
        runCatching { alerts.dismiss(id) }
        runCatching { alerts.next(upcoming()) }
    }

    fun deliver(now: Long = dev.nostos.core.now()) = synchronized(lock) {
        val first = upcoming() ?: return@synchronized
        if (first <= now) {
            val due = db.readableDatabase.rawQuery(
                "SELECT id,body,remindAt FROM notebook WHERE $pending AND remindAt<=? ORDER BY remindAt LIMIT 24",
                arrayOf(now.toString())
            ).use { rows -> buildList {
                while (rows.moveToNext()) add(Reminder(rows.getInt(0), rows.getString(1), rows.getLong(2)))
            } }
            for (item in due) {
                // A crash after posting may update the same notification, never make a second ID.
                val posted = runCatching { alerts.enabled() && alerts.post(item) }.getOrDefault(false)
                db.writableDatabase.update("notebook", ContentValues().apply { put("alerted", if (posted) 1 else -1) },
                    "id=? AND remindAt=? AND $pending", arrayOf(item.id.toString(), item.due.toString()))
            }
        }
        alerts.next(upcoming())
    }

    /** Only the immutable notification intent can open the internal activity. Stale taps do nothing. */
    fun active(id: Int): Reminder? = synchronized(lock) {
        db.readableDatabase.rawQuery(
            "SELECT body,remindAt FROM notebook WHERE id=? AND remindAt>0 AND done=0 AND alerted=1",
            arrayOf(id.toString())
        ).use { if (it.moveToFirst()) Reminder(id, it.getString(0), it.getLong(1)) else null }
    }

    fun respond(item: Reminder, snooze: Boolean, time: Long = now()) = synchronized(lock) {
        val due = if (snooze) time + 600_000L else 0L
        if (snooze) requireSafe(alerts.enabled(), "Enable notifications before snoozing.")
        db.writableDatabase.transaction {
            val changed = update("notebook", ContentValues().apply {
                put("remindAt", due)
                put("done", !snooze)
                put("alerted", 0)
            }, "id=? AND remindAt=? AND done=0 AND alerted=1", arrayOf(item.id.toString(), item.due.toString()))
            requireSafe(changed == 1, "This reminder is no longer active.")
            if (snooze) alerts.next(upcoming())
        }
        runCatching { alerts.dismiss(item.id) }
        Unit
    }

    private companion object { val lock = Any() }
}
