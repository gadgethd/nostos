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

    @Test fun separateRealtimeServiceWorksWithoutTextProfileAndNeverConnectsOnOpen() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Nostos
        val name = "voice-${uid()}.db"
        deviceServer().use { server ->
            val db = History(app, name)
            try {
                val service = Profile(name = "Studio", base = server.base(), trusted = true)
                db.save(service)
                db.preferences(Preferences(welcomeDone = true, voice = VoiceSettings(
                    mode = VoiceMode.Realtime, realtime = service.id, realtimeModel = "Call")))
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
