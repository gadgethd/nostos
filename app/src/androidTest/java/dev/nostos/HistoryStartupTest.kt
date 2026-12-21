package dev.nostos

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.voice.Pcm
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Break and restore only this test's closed, synthetic database. */
@RunWith(AndroidJUnit4::class)
class HistoryStartupTest {
    private val profile = Profile(name = "Studio", base = "https://studio.example/v1", model = "Orion")
    private val chat = Chat(profileId = profile.id, model = profile.model, draft = "Offline draft")
    private val reply = Message(role = Role.Assistant, text = "A saved answer.", voice = true)
    private val samples = ByteArray(4_800) { (it % 11).toByte() }
    private val damaged = ByteArray(8192) { 67 }
    private lateinit var original: ByteArray
    private lateinit var path: File
    private lateinit var clip: File
    @get:Rule(order = 0) val fixture = FixtureState { db ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = checkNotNull(db.databaseName)
        check(name.startsWith("fixture-"))
        path = context.getDatabasePath(name)
        clip = File(context.noBackupFilesDir, "speech-$name/${reply.id}.pcm")
        db.save(profile)
        db.create(chat, listOf(reply))
        db.preferences(Preferences(welcomeDone = true, selected = profile.id, lastChat = chat.id))
        check(db.audio.save(reply.id, Pcm(), listOf(samples), false, 1_048_576))
        db.close()
        original = path.readBytes()
        path.writeBytes(damaged)
    }
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    @Test fun damagedFileDoesNotResetHistoryAndRetryCanReopenItOffline() {
        val w = fixture.w
        ui.waitUntil(15_000) { w.ready }
        ui.onNodeWithText("Can’t open local history").assertIsDisplayed()
        ui.onNodeWithText("Android reported damage", substring = true).assertExists()
        ui.onNodeWithText("Storage settings").assertHasClickAction()
        ui.onNodeWithText("Server address").assertDoesNotExist()
        assertFalse(w.voice.active)
        assertArrayEquals(damaged, path.readBytes())
        assertArrayEquals(samples, clip.readBytes())
        path.writeBytes(original)
        ui.onNodeWithText("Try again").performScrollTo().performClick()
        ui.waitUntil(15_000) { w.ready && w.startupError.isEmpty() }
        ui.onNodeWithTag("draft").assertTextEquals("Offline draft")
        assertEquals(listOf(reply), w.messages)
        assertArrayEquals(samples, fixture.db.audio.read(w.recordings.single()))
        assertFalse(w.voice.active)
    }
}
