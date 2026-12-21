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
                db.save(p.withVoice(VoiceSettings(stt = p.id, sttModel = "Listen", tts = p.id, ttsModel = "Synth")))
                db.create(chat)
                db.preferences(Preferences(welcomeDone = true, selected = p.id, lastChat = chat.id))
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
                db.save(p.withVoice(VoiceSettings(stt = p.id, sttModel = "Listen", tts = p.id, ttsModel = "Synth")))
                db.create(c)
                db.preferences(Preferences(welcomeDone = true, selected = p.id, lastChat = c.id))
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
                ui.onNodeWithContentDescription("Microphone controls").performClick()
                ui.onNodeWithText("Voice settings").performScrollTo().performClick()
                ui.onNode(toggle).performScrollTo().assert(SemanticsMatcher.expectValue(
                    androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "Off")).performClick()
                ui.onNodeWithText("Save").performClick()
                ui.waitUntil(5_000) { db.profiles().single().settings.voice.prewarms(c) }
                ui.onNodeWithContentDescription("Microphone controls").performClick()
                ui.onNodeWithText("Model pre-warm on", substring = true).assertExists()
                ui.runOnIdle { w.choose(p, "Cirrus") }
                ui.onNodeWithText("Model pre-warm on", substring = true).assertDoesNotExist()
                ui.onNodeWithText("Voice settings").performScrollTo().performClick()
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
                db.save(service.withVoice(VoiceSettings(
                    handsFree = false, mode = VoiceMode.Realtime, realtime = service.id, realtimeModel = "Call")))
                db.preferences(Preferences(welcomeDone = true, selected = service.id))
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
                ui.onNodeWithContentDescription("Voice mode").performClick()
                ui.onNodeWithContentDescription("Start call").assertIsEnabled()
                ui.onNodeWithText("Push to talk · Microphone off").assertIsDisplayed()
                ui.runOnIdle {
                    assertEquals("", w.chat?.model)
                    assertTrue(w.voiceReady())
                    w.beginAssistant()
                }
                ui.onNodeWithContentDescription("Start voice call").assertIsEnabled()
                ui.onNodeWithContentDescription("Assistant options").performClick()
                ui.onNodeWithText("Type a message").performClick()
                ui.onNodeWithContentDescription("Message").performTextInput("Hold this for later")
                assertFalse(w.canSend)
                assertFalse(w.voice.active)
                ui.onNodeWithContentDescription("Close assistant").performClick()
                ui.onNodeWithContentDescription("Start call").assertIsEnabled()
                assertEquals(0,server.requestCount)
            } finally {
                db.close()
                app.deleteDatabase(name)
            }
        }
    }
}
