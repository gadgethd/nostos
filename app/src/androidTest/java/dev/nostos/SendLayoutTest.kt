package dev.nostos

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import dev.nostos.core.*
import dev.nostos.ui.ChatScreen
import dev.nostos.ui.NostosTheme
import okhttp3.mockwebserver.MockResponse
import org.junit.*
import org.junit.Assert.*

class SendLayoutTest {
    private val server = deviceServer()
    private val profile = Profile(name = "Studio", base = server.base(), model = "Orion", trusted = true, stream = false)
    private val chat = Chat(profileId = profile.id, model = profile.model, draft = "Which trail?")
    private val w get() = fixture.w
    @get:Rule(order = 0) val fixture = FixtureState { db ->
        db.save(profile)
        db.create(chat, emptyList())
        db.preferences(Preferences(welcomeDone = true, selected = profile.id, lastChat = chat.id))
    }
    @get:Rule(order = 1) val ui = createComposeRule()

    @After fun close() = server.shutdown()

    @Test fun resizingWithAnOpenDraftMovesTheSendTargetAndOneTapSendsOnce() {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"choices":[{"message":{"content":"North."},"finish_reason":"stop"}]}"""))
        ui.waitUntil(10_000) { w.ready && w.chat?.id == chat.id }
        val height = mutableFloatStateOf(1f)
        ui.setContent {
            NostosTheme(w.prefs) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxHeight(height.floatValue)) { ChatScreen(w) }
                }
            }
        }
        fun target() = ui.onNodeWithContentDescription("Send message").assertIsDisplayed().assertIsEnabled()
            .fetchSemanticsNode().boundsInRoot
        val original = target()
        ui.runOnIdle { height.floatValue = .65f }
        assertTrue("Send did not move above its old position", target().bottom < original.top)

        // The old location is now outside the app viewport. Touching that spot must be harmless.
        ui.onRoot().performTouchInput { click(original.center) }
        ui.onNodeWithTag("draft").assertTextEquals(chat.draft)
        assertEquals(0, server.requestCount)
        ui.tapSend(afterTyping = false)
        ui.waitUntil(10_000) { !w.sending && w.messages.lastOrNull()?.text == "North." }
        assertEquals(listOf(chat.draft, "North."), w.messages.map { it.text })
        assertEquals("", w.chat?.draft)
        assertEquals(1, server.requestCount)
    }
}
