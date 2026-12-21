package dev.nostos

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.data.History
import dev.nostos.data.Vault
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UpgradeTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "upgrade-${uid()}.db"
    private val desk = Profile(name = "Desk", base = "https://desk.example/api/v1", model = "Orion")
    private val sound = Profile(name = "Studio", base = "https://speech.example/v1")
    private val voice = VoiceSettings(handsFree = false, stt = sound.id, sttModel = "Transcribe", tts = sound.id,
        ttsModel = "Synth", ttsVoice = "Low", realtime = sound.id, realtimeModel = "Dialogue", streamSpeech = true)

    private fun seed(prefs: Preferences, vararg profiles: Profile) {
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            History.createV1(db)
            History(context, name).use { it.onUpgrade(db, 1, 2) }
            for (profile in profiles) {
                val original = profile.json().apply { remove("settings") }
                db.execSQL("INSERT INTO profiles VALUES(?,?)", arrayOf(profile.id, original.toString()))
            }
            db.execSQL("INSERT INTO preferences VALUES(1,?)", arrayOf(prefs.json().toString()))
            db.version = 2
        }
    }

    @Test fun realTimeOnlyKeepsPushToTalkAndIdentityWithoutATextDefault() {
        try {
            val standalone = voice.copy(mode = VoiceMode.Realtime)
            seed(Preferences(welcomeDone = true, voice = standalone), sound)
            repeat(2) {
                History(context, name).use { db ->
                    assertEquals(sound.id, db.preferences().selected)
                    assertEquals(standalone, db.profiles().single().settings.voice)
                    assertEquals(History.VERSION, db.readableDatabase.version)
                }
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun legacySplitServicesRetainCredentialsAndDoNotGrantOtherServersAccess() {
        val vault = Vault(context)
        val ref = vault.put(desk.base, "sample-credential")
        val other = desk.copy(id = uid(), base = "https://other.example/v1")
        val original = desk.copy(credential = ref, catalog = listOf(ModelInfo(desk.model, observed = setOf("Old test"))))
        try {
            val prefs = Preferences(welcomeDone = true, selected = desk.id, voice = voice,
                defaultDevice = DeviceAccess(clock = true), defaultCalc = Permission.Off)
            seed(prefs, original, other, sound)
            repeat(2) {
                History(context, name).use { db ->
                    val servers = db.profiles().associateBy { it.id }
                    val current = servers.getValue(desk.id)
                    assertEquals(voice, current.settings.voice)
                    assertFalse(current.settings.tools.calculator)
                    assertTrue(current.settings.tools.device.clock)
                    assertFalse(current.settings.tools.yolo)
                    assertTrue(current.catalog.single().observed.isEmpty())
                    assertTrue(current.settings.checks.isEmpty())
                    assertEquals("sample-credential", vault.get(current.base, current.credential))
                    assertThrows(Exception::class.java) { vault.get(other.base, current.credential) }
                    assertEquals(VoiceSettings(), servers.getValue(other.id).settings.voice)
                    assertFalse(servers.getValue(other.id).settings.tools.device.clock)
                    assertEquals("Low", servers.getValue(sound.id).settings.voice.ttsVoice)
                }
            }
        } finally {
            vault.delete(ref)
            context.deleteDatabase(name)
        }
    }

    @Test fun failedUpgradeRollsBackAndCanBeRetriedWithAllProfiles() {
        try {
            seed(Preferences(welcomeDone = true, selected = desk.id, voice = voice), desk, sound)
            val valid = sound.json().apply { remove("settings") }.toString()
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                db.execSQL("UPDATE profiles SET data='{' WHERE id=?", arrayOf(sound.id))
            }
            assertThrows(Exception::class.java) { History(context, name).use { it.profiles() } }
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                assertEquals(2, db.version)
                db.rawQuery("SELECT * FROM chats", null).use { assertEquals(-1, it.getColumnIndex("panel")) }
                db.execSQL("UPDATE profiles SET data=? WHERE id=?", arrayOf(valid, sound.id))
            }
            History(context, name).use { db ->
                assertEquals(2, db.profiles().size)
                assertEquals(voice, db.profiles().single { it.id == desk.id }.settings.voice)
            }
        } finally { context.deleteDatabase(name) }
    }
}
