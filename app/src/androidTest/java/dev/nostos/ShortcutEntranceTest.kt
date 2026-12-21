package dev.nostos

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.data.History
import dev.nostos.ui.AssistantOverlay
import dev.nostos.ui.NostosTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShortcutEntranceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun coldEntryKeepsTheDockAnchoredAndNeverShowsAnIntermediateSetupButton() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Nostos
        val name = "shortcut-${uid()}.db"
        deviceServer().use { server ->
            val db = History(app, name)
            try {
                val profile = Profile(name = "Studio", base = server.base(), trusted = true, model = "Orion")
                db.save(profile.withVoice(VoiceSettings(stt = profile.id, sttModel = "Listen",
                    tts = profile.id, ttsModel = "Synth", handsFree = false)))
                val old = Chat(profileId = profile.id, model = "Orion", draft = "Private draft from before")
                db.create(old)
                db.preferences(Preferences(welcomeDone = true, selected = profile.id, lastChat = old.id))
                val w = Workspace(app, db)
                ui.waitUntil(10_000) { w.ready }
                val opening = mutableStateOf(true)
                ui.setContent {
                    NostosTheme(w.prefs, overlay = true) {
                        AssistantOverlay(w, { w.closeAssistant(false) }, {}, opening.value)
                    }
                }
                fun checkFrame() {
                    ui.onNodeWithText("Continue in Nostos").assertDoesNotExist()
                    ui.onNodeWithText("Open Nostos").assertDoesNotExist()
                    ui.onNodeWithText(old.draft).assertDoesNotExist()
                    ui.onNodeWithContentDescription("Close assistant").assertIsDisplayed().assertHasClickAction()
                }
                fun centre() = ui.onNodeWithTag("assistant-beacon", useUnmergedTree = true)
                    .fetchSemanticsNode().boundsInRoot.center
                checkFrame()
                ui.onNodeWithText("Opening Nostos").assertIsDisplayed()
                val before = centre()
                ui.runOnIdle {
                    w.beginAssistant(fromShortcut = true)
                    opening.value = false
                }
                checkFrame()
                ui.onNodeWithContentDescription("Start voice call").assertIsDisplayed()
                ui.onNodeWithContentDescription("Assistant options").assertHasClickAction()
                val after = centre()
                assertEquals(before.x, after.x, 1f)
                assertEquals(before.y, after.y, 1f)
                assertFalse(w.voice.active)
                assertEquals(0, server.requestCount)
                ui.onNodeWithContentDescription("Close assistant").performClick()
                ui.waitUntil(5_000) { !w.inAssistant }
                assertEquals(old.draft, w.chat?.draft)
            } finally {
                db.close()
                app.deleteDatabase(name)
            }
        }
    }
}
