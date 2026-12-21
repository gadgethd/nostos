package dev.nostos

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.data.*
import dev.nostos.net.Problem
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real SQLite and wall-clock decisions, with no notification posted to a developer’s device. */
@RunWith(AndroidJUnit4::class)
class ReminderTest {
    private val clock = Clock.fixed(Instant.parse("2027-02-12T12:00:00Z"), ZoneOffset.UTC)
    private val now = clock.millis()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val profile = Profile(name = "Personal")
    private val other = Profile(name = "Work")
    private class Signals : AlertPlatform {
        var allowed = true
        var fail = false
        var armed: Long? = null
        val notices = mutableListOf<Reminder>()
        val dismissed = mutableListOf<Int>()
        override fun enabled() = allowed
        override fun next(at: Long?) {
            if (fail) throw Problem("Android refused the alarm")
            armed = at
        }
        override fun post(item: Reminder): Boolean { notices += item; return true }
        override fun dismiss(id: Int) { dismissed += id }
    }

    private fun database(block: (History, Signals, Reminders) -> Unit) {
        val name = "reminders-${uid()}.db"
        val signals = Signals()
        try {
            History(context, name).use { db ->
                db.save(profile)
                db.save(other)
                block(db, signals, Reminders(db, signals))
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun permissionOrSchedulingFailureNeverCreatesAPhantomTask() = database { db, alerts, manager ->
        alerts.allowed = false
        assertThrows(Problem::class.java) { manager.create(profile.id, "Lunch", "", now + 1, clock) }
        alerts.allowed = true
        alerts.fail = true
        assertThrows(Problem::class.java) { manager.create(profile.id, "Lunch", "", now + 1, clock) }
        assertTrue(db.entries(profile.id).isEmpty())
        assertNull(alerts.armed)
    }

    @Test fun deliveryRechecksSQLiteAndSupportsSnoozeCompletionAndStaleTapProtection() = database { db, alerts, manager ->
        val request = obj("task" to "Water plants", "in_minutes" to 5)
        val first = manager.tool(profile.id, Ability.Reminder, request, clock).getInt("id")
        val later = manager.create(other.id, "Lunch", "", now + 1800_000, clock)
        val due = now + 300_000
        assertEquals(due, alerts.armed)
        db.close()
        alerts.armed = null
        val restored = Reminders(db, alerts)
        restored.deliver(due - 1)
        assertTrue(alerts.notices.isEmpty())
        assertEquals(due, alerts.armed)
        restored.deliver(due)
        manager.deliver(due)
        val notice = alerts.notices.single()
        assertEquals(first, notice.id)
        assertEquals(notice, restored.active(first))
        assertEquals(now + 1800_000, alerts.armed)
        restored.respond(notice, snooze = true, time = due)
        assertEquals(due + 600_000, alerts.armed)
        assertNull(manager.active(first))
        restored.deliver(due + 600_000)
        assertThrows(Problem::class.java) { manager.respond(notice, snooze = false) }
        val latest = requireNotNull(restored.active(first))
        restored.respond(latest, snooze = false)
        assertTrue(db.entries(profile.id).single().done)
        assertNull(restored.active(first))
        assertEquals(listOf(first, first), alerts.dismissed)
        assertEquals(now + 1800_000, alerts.armed)
        restored.deliver(now + 2000_000)
        assertEquals(later, alerts.notices.last().id)
        assertNull(alerts.armed)
    }

    @Test fun ownerRemovalPermissionRevocationAndCompletedTasksNeverFire() = database { db, alerts, manager ->
        val one = manager.create(profile.id, "Walk", "", now + 10, clock)
        val two = manager.create(other.id, "Tea", "", now + 20, clock)
        val three = manager.create(profile.id, "Train", "", now + 30, clock)
        val body = obj("id" to one, "task" to "Walk")
        assertThrows(Problem::class.java) { manager.tool(other.id, Ability.CompleteTask, body, clock) }
        assertEquals(now + 10, alerts.armed)
        manager.tool(profile.id, Ability.CompleteTask, body, clock)
        assertEquals(now + 20, alerts.armed)
        manager.removeProfile(other.id)
        assertTrue(two in alerts.dismissed)
        assertEquals(now + 30, alerts.armed)
        alerts.allowed = false
        manager.deliver(now + 31)
        assertNull(alerts.armed)
        assertEquals(-1, db.entries(profile.id).single { it.id == three }.alerted)
        alerts.allowed = true
        manager.deliver(now + 41)
        assertTrue(alerts.notices.isEmpty())
        assertEquals(0L, db.entries(profile.id).single { it.id == one }.remindAt)
    }
}
