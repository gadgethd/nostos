package dev.nostos

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.data.History
import dev.nostos.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceOnlyTest {
    @get:Rule val ui = createComposeRule()

    @Test fun handsFreeLaunchIsConsumedOnceAndOnlyForConfiguredVoiceOrShortcut() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Nostos
        val name = "entry-${uid()}.db"
        deviceServer().use { server ->
            val db = History(app, name)
            try {
                val p = Profile(name = "Studio", base = server.base(), trusted = true, model = "Orion")
                val chat = Chat(profileId = p.id, model = p.model)
                db.save(p)
                db.create(chat)
                db.preferences(Preferences(welcomeDone = true, selected = p.id, lastChat = chat.id,
                    voice = VoiceSettings(stt = p.id, tts = p.id, ttsModel = "Synth")))
                val w = Workspace(app, db)
                ui.waitUntil(5_000) { w.ready }
                ui.runOnIdle {
                    assertFalse(w.consumeVoiceEntry())
                    w.navigate(Page.Voice)
                    assertTrue(w.consumeVoiceEntry())
                    assertFalse(w.consumeVoiceEntry())
                    w.back()
                    w.navigate(Page.Voice)
                    w.endVoice()
                    assertFalse(w.consumeVoiceEntry())
                    w.back()
                    w.beginAssistant()
                    assertFalse(w.consumeVoiceEntry())
                    w.closeAssistant(false)
                    w.beginAssistant(fromShortcut = true)
                    assertTrue(w.consumeVoiceEntry())
                    assertFalse(w.consumeVoiceEntry())
                    w.closeAssistant(false)
                    w.toggleHands()
                    w.navigate(Page.Voice)
                    assertFalse(w.consumeVoiceEntry())
                    w.back()
                    w.beginAssistant(fromShortcut = true)
                    assertFalse(w.consumeVoiceEntry())
                    w.closeAssistant(false)
                }
                assertEquals(0, server.requestCount)
            } finally {
                db.close()
                app.deleteDatabase(name)
            }
        }
    }

    @Test fun prewarmTogglePersistsPerModelWithoutContactingServer() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Nostos
        val name = "prewarm-${uid()}.db"
        deviceServer().use { server ->
            val db = History(app, name)
            try {
                val p = Profile(name = "Desk", base = server.base(), trusted = true, model = "Orion")
                val c = Chat(profileId = p.id, model = p.model)
                db.save(p)
                db.create(c)
                db.preferences(Preferences(welcomeDone = true, selected = p.id, lastChat = c.id,
                    voice = VoiceSettings(stt = p.id, tts = p.id, ttsModel = "Synth")))
                val w = Workspace(app, db)
                ui.setContent {
                    NostosTheme(w.prefs) {
                        if (w.ready) when (w.page) {
                            Page.VoiceSetup -> VoiceSetup(w)
                            else -> VoiceScreen(w)
                        }
                    }
                }
                ui.waitUntil(5_000) { w.ready }
                val toggle = hasText("Pre-warm chat model")
                ui.onNodeWithContentDescription("Voice settings").performClick()
                ui.onNode(toggle).performScrollTo().assert(SemanticsMatcher.expectValue(
                    androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "Off")).performClick()
                ui.onNodeWithText("Save").performClick()
                ui.onNodeWithText("Model pre-warm on", substring = true).assertExists()
                ui.waitUntil(5_000) { db.preferences().voice.prewarms(c) }
                ui.runOnIdle { w.choose(p, "Cirrus") }
                ui.onNodeWithText("Model pre-warm on", substring = true).assertDoesNotExist()
                ui.onNodeWithContentDescription("Voice settings").performClick()
                ui.onNode(toggle).performScrollTo().assert(SemanticsMatcher.expectValue(
                    androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "Off"))
                ui.onNodeWithText("Realtime").performScrollTo().performClick()
                ui.onNode(toggle).assertDoesNotExist()
                assertEquals(0, server.requestCount)
            } finally {
                db.close()
                app.deleteDatabase(name)
            }
        }
    }

    @Test fun pushToTalkRealtimeWorksWithoutTextProfileAndNeverConnectsOnOpen() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Nostos
        val name = "voice-${uid()}.db"
        deviceServer().use { server ->
            val db = History(app, name)
            try {
                val service = Profile(name = "Studio", base = server.base(), trusted = true)
                db.save(service)
                db.preferences(Preferences(welcomeDone = true, voice = VoiceSettings(
                    handsFree = false, mode = VoiceMode.Realtime, realtime = service.id, realtimeModel = "Call")))
                val w = Workspace(app, db)
                ui.setContent {
                    NostosTheme(w.prefs) {
                        if (w.ready) when {
                            w.inAssistant -> AssistantOverlay(w, { w.closeAssistant(false) }, { w.closeAssistant(true) })
                            w.page == Page.Voice -> VoiceScreen(w)
                            else -> ChatScreen(w)
                        }
                    }
                }
                ui.waitUntil(5_000) { w.ready }
                ui.onNodeWithText("New voice session").performClick()
                ui.onNodeWithText("Realtime · WebSocket").assertIsDisplayed()
                ui.onNodeWithText("Start call").assertIsEnabled()
                ui.runOnIdle {
                    assertNull(w.chat)
                    w.beginAssistant()
                }
                ui.onNodeWithContentDescription("Start voice call").assertIsEnabled()
                ui.onNodeWithText("Realtime · Call", substring = true).assertIsDisplayed()
                ui.onNodeWithContentDescription("Assistant options").performClick()
                ui.onNodeWithText("Type a message").assertDoesNotExist()
                ui.onNodeWithContentDescription("Close assistant").performClick()
                ui.onNodeWithText("Start call").assertIsEnabled()
                assertEquals(0,server.requestCount)
            } finally {
                db.close()
                app.deleteDatabase(name)
            }
        }
    }
}
