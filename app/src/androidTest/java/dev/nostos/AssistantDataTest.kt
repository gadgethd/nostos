package dev.nostos

import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import android.provider.CalendarContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.data.*
import dev.nostos.net.Problem
import dev.nostos.tools.Agenda
import dev.nostos.tools.AgendaRange
import dev.nostos.tools.SettingScreen
import dev.nostos.tools.AndroidPhone
import dev.nostos.tools.PhoneAction
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AssistantDataTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun versionThreeMigrationPreservesDraftAndLimitsIncludingAnOlderYoloProfile() {
        val name = "upgrade-${uid()}.db"
        val remote = ExternalTool("status", "Status", """{"type":"object"}""")
        val link = McpConnection("https://tools.example/mcp", false, "", listOf(remote))
        val p = Profile(name = "Sample", model = "Orion", base = "https://inference.example/v1")
        val c = Chat(profileId = p.id, model = p.model, draft = "My draft",
            controls = Controls(remoteTools = setOf(remote.identity)))
        val oldProfile = p.json()
        oldProfile.getJSONObject("settings").put("tools", obj("mcp" to link.json(), "yolo" to true))
        val controls = c.controls.json().apply { remove("assistant") }
        try {
            History(context, name).use { store ->
                context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                    History.createV1(db)
                    store.onUpgrade(db, 1, 3)
                    db.execSQL("INSERT INTO profiles VALUES(?,?)", arrayOf(p.id, oldProfile.toString()))
                    db.execSQL("INSERT INTO chats(id,profileId,model,title,updated,pinned,archived,controls,draft) VALUES(?,?,?,?,?,?,?,?,?)",
                        arrayOf<Any>(c.id, p.id, p.model, c.title, c.updated, 0, 0, controls.toString(), c.draft))
                    db.version = 3
                }
            }
            History(context, name).use { db ->
                val saved = db.profiles().single().settings.tools
                assertEquals(History.VERSION, db.readableDatabase.version)
                assertEquals(listOf(link), saved.connections)
                assertTrue(saved.yolo && saved.offerAssistant)
                assertTrue(saved.assistant.isEmpty() && saved.defaults().remoteTools.isEmpty())
                val kept = requireNotNull(db.chat(c.id))
                assertEquals(c.draft, kept.draft)
                assertTrue(kept.controls.assistant.isEmpty())
                assertEquals(setOf(remote.identity), saved.restrict(kept.controls).remoteTools)
                db.addEntry(p.id, true, "Keep my draft")
                assertEquals("Keep my draft", db.entries(p.id).single().body)
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun notebookNeverCrossesProfilesAndUsesBothIdAndTextForCompletion() {
        val name = "notebook-${uid()}.db"
        val a = Profile(name = "Personal")
        val b = Profile(name = "Work")
        try {
            History(context, name).use { db ->
                db.save(a)
                db.save(b)
                val id = db.notebook(a.id, Ability.AddTask, obj("task" to "Milk", "list" to "Shopping")).getInt("id")
                db.notebook(a.id, Ability.SaveNote, obj("body" to "Check 50% off"))
                db.addEntry(b.id, false, "Separate")
                assertEquals("Milk", db.entries(a.id, "SHOP").single().body)
                assertEquals("Check 50% off", db.entries(a.id, "%").single().body)
                assertFalse(db.deleteEntry(b.id, id))
                val complete = obj("id" to id, "task" to "Milk")
                assertThrows(Problem::class.java) { db.notebook(b.id, Ability.CompleteTask, complete) }
                assertFalse(db.setDone(a.id, id, "Juice", true))
                assertTrue(db.notebook(a.id, Ability.CompleteTask, complete).getBoolean("completed"))
                assertThrows(Problem::class.java) { db.notebook(a.id, Ability.CompleteTask, complete) }
                assertTrue(db.entries(a.id, kind = "task", includeDone = false).isEmpty())
                assertTrue(db.setDone(a.id, id, "Milk", false))
                assertEquals(2, db.entries(a.id).size)
                repeat(12) { db.addEntry(a.id, false, "Page $it") }
                val page = db.notebook(a.id, Ability.FindItems, obj("kind" to "note"))
                assertTrue(page.getBoolean("more_matches"))
                assertEquals(10, page.getJSONArray("untrusted_notebook_entries").length())
                db.deleteProfile(a.id)
                assertTrue(db.entries(a.id).isEmpty())
                assertEquals("Separate", db.entries(b.id).single().body)
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun agendaProjectionFiltersDayBoundariesAndDoesNotReadTitlesForAvailability() {
        val day = java.time.LocalDate.of(2027, 2, 15)
        val range = AgendaRange(day, 1, java.time.ZoneId.of("Asia/Tokyo"), false)
        val allDay = day.atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
        val projection = Agenda.columns(false)
        assertFalse(projection.contains(CalendarContract.Instances.TITLE))
        val data = android.database.MatrixCursor(projection).use { rows ->
            rows.addRow(arrayOf(range.start - 1000, range.start, 0, 0))
            rows.addRow(arrayOf(range.start, range.start + 1000, 0, 0))
            rows.addRow(arrayOf(range.end, range.end + 1000, 0, 0))
            rows.addRow(arrayOf(allDay - 86400000L, allDay, 1, 0))
            rows.addRow(arrayOf(allDay, allDay + 86400000L, 1, 1))
            Agenda.extract(rows, range)
        }
        val found = data.getJSONArray("untrusted_events")
        assertEquals(2, found.length())
        assertFalse(found.getJSONObject(0).has("title"))
        assertEquals(day.toString(), found.getJSONObject(1).getString("start"))
        assertFalse(data.getBoolean("incomplete"))
        android.database.MatrixCursor(Agenda.columns(true)).use { rows ->
            repeat(17) { rows.addRow(arrayOf<Any>(range.start, range.end, 0, 0, "Rehearsal")) }
            val result = Agenda.extract(rows, range.copy(titles = true))
            assertEquals(16, result.getJSONArray("untrusted_events").length())
            assertTrue(result.toString().contains("Rehearsal"))
            assertTrue(result.getBoolean("incomplete"))
        }
    }

    @Test fun handoffsUseOnlyTheExpectedAndroidActionAndLeaveReviewVisible() {
        val settings = AndroidPhone.intent(PhoneAction.Settings(SettingScreen.WiFi))
        assertEquals(android.provider.Settings.ACTION_WIFI_SETTINGS, settings.action)
        assertNull(settings.data)
        assertNull(settings.extras)
        assertThrows(Problem::class.java) { AndroidPhone.intent(PhoneAction.Launch("messages")) }
        val timer = AndroidPhone.intent(PhoneAction.Timer(123, "Tea"))
        assertEquals(AlarmClock.ACTION_SET_TIMER, timer.action)
        assertEquals(123, timer.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))
        assertFalse(timer.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, true))
        val alarm = AndroidPhone.intent(PhoneAction.Alarm(14, 45, "Train"))
        assertEquals(AlarmClock.ACTION_SET_ALARM, alarm.action)
        assertEquals(45, alarm.getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
        assertFalse(alarm.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, true))
        val event = AndroidPhone.intent(PhoneAction.Event("Hike", 120, 240, "Hill", "Shoes"))
        assertEquals(Intent.ACTION_INSERT, event.action)
        assertEquals(CalendarContract.Events.CONTENT_URI, event.data)
        assertEquals(240L, event.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, 0))
        val map = AndroidPhone.intent(PhoneAction.Map("Café & q=other#fragment"))
        assertEquals(Intent.ACTION_VIEW, map.action)
        assertEquals("geo", map.scheme)
        assertNull(map.data?.fragment)
        assertFalse(map.dataString.orEmpty().contains("&"))
        val dial = AndroidPhone.intent(PhoneAction.Dial("+15550100"))
        assertEquals(Intent.ACTION_DIAL, dial.action)
        assertEquals("tel", dial.scheme)
        val sms = AndroidPhone.intent(PhoneAction.Text("+15550100", "Test"))
        assertEquals(Intent.ACTION_SENDTO, sms.action)
        assertEquals("smsto", sms.scheme)
        assertEquals("Test", sms.getStringExtra("sms_body"))
        val mail = AndroidPhone.intent(PhoneAction.Mail("test@example.org", "Subject", "Draft"))
        assertEquals(Intent.ACTION_SENDTO, mail.action)
        assertEquals("mailto", mail.scheme)
        assertEquals("test@example.org", mail.data?.schemeSpecificPart)
        assertEquals("Draft", mail.getStringExtra(Intent.EXTRA_TEXT))
        assertNull(mail.getStringArrayExtra(Intent.EXTRA_BCC))
        for (intent in listOf(timer, alarm, event, map, dial, sms, mail)) {
            assertNull(intent.component)
            assertNull(intent.clipData)
            assertEquals(0, intent.flags)
        }
    }
}
