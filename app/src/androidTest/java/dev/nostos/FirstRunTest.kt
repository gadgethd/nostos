package dev.nostos

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nostos.core.Service
import dev.nostos.net.currentChecks
import dev.nostos.net.resolve
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FirstRunTest {
    @get:Rule(order = 0) val fixture = FixtureState()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private val w get() = fixture.w
    private val server = deviceServer()
    private fun waitFor(test: () -> Boolean) = ui.waitUntil(timeoutMillis = 15_000, condition = test)
    private fun field(label: String) = ui.onNode(hasSetTextAction() and hasText(label))
    private fun tap(label: String) = ui.onNodeWithText(label).performScrollTo().performClick()
    // Trust reveals the resolved route, matching a model inserts details, and Android
    // may still be resizing the window for the keyboard after Compose becomes idle.
    // Only scroll again if needed. Never repeat the action or the network request.
    private fun activateAfterEdit(label: String) {
        val button = ui.onNode(hasText(label) and hasClickAction()).performScrollTo()
        var previous: Rect? = null
        waitFor {
            if (!button.isDisplayed()) {
                previous = null
                button.performScrollTo()
                false
            } else {
                val bounds = button.fetchSemanticsNode().boundsInRoot
                val settled = !bounds.isEmpty && bounds == previous
                previous = bounds
                settled
            }
        }
        button.assertIsDisplayed().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    @Before fun start() {
        waitFor { w.ready && w.page == Page.Welcome }
        field("Server address").performTextReplacement(server.base())
        field("Server address").assertTextContains(server.base())
        activateAfterEdit("Trust unencrypted LAN")
        ui.onNode(hasText("Trust unencrypted LAN") and isToggleable()).assertIsOn()
        ui.onNodeWithText("Model list · GET", substring = true).assertExists()
        assertEquals(0, server.requestCount)
    }

    @After fun close() = server.shutdown()

    private fun finishChatOnly(model: String) {
        tap("Chat")
        waitFor { w.editor().screen == FormPage.Service }
        field("Chat model").performTextReplacement(model)
        field("Chat model").assertTextContains(model)
        if (w.editor().profile.catalog.any { it.id == model }) {
            ui.onNodeWithText("Model details").performScrollTo().assertIsDisplayed()
        }
        activateAfterEdit("Done")
        waitFor { w.editor().screen == FormPage.Review }
        assertEquals(model, w.editor().profile.model)
        activateAfterEdit("Continue")
        waitFor { w.page == Page.Assistant && w.setupOffer && !w.pendingEditor }
        ui.onNodeWithText("Skip").performClick()
        waitFor { w.page == Page.Chat && w.chat?.model == model }
        ui.onNodeWithTag("draft").performTextReplacement("Keep this draft")
        ui.onNodeWithContentDescription("Voice mode").performClick()
        waitFor { w.page == Page.Voice }
        ui.onNodeWithText("Choose transcription and speech output to use this mode.").assertExists()
        ui.onNodeWithContentDescription("Start call").assertDoesNotExist()
        tap("Voice settings")
        waitFor { w.page == Page.VoiceSetup }
        assertEquals("Keep this draft", w.chat?.draft)
        assertFalse(w.voice.active || w.dictation.active || w.inAssistant)
        assertEquals(model, fixture.db.profiles().single().model)
    }

    @Test fun namesOnlyAreLabelledAndChatCanStartWithoutTestingOrSpeech() {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"data":[{"id":"Orion"},{"id":"North"}]}"""))
        activateAfterEdit("Find models")
        waitFor { w.editor().screen == FormPage.Review }
        val note = ui.onAllNodesWithText("Your server lists names only. Model roles are unknown.")
        waitFor { note.fetchSemanticsNodes().isNotEmpty() }
        assertTrue(w.editor().profile.settings.voice.realtimeModel.isEmpty())
        finishChatOnly("North")
        assertEquals(1, server.requestCount)
        assertEquals("/demo/v1/models", server.takeRequest().path)
    }

    @Test fun manualSetupAndVisitingVoiceSettingsMakeNoRequests() {
        activateAfterEdit("Enter models manually")
        ui.onNodeWithText("Choose your models").assertExists()
        finishChatOnly("Manual")
        assertEquals(0, server.requestCount)
    }

    @Test fun overridePreviewTestAndRestoreUseOnlyTheCredentialShown() {
        deviceServer().use { other ->
            fun catalog() = MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"data":[{"id":"Orion","mode":"chat"}]}""")
            other.enqueue(catalog())
            server.enqueue(catalog())
            field("API key (optional)").performTextReplacement("main-example")
            activateAfterEdit("Enter models manually")
            tap("Advanced routes")
            tap("Model discovery")
            val alternate = "${other.base()}/index"
            field("Request path or full URL").performTextReplacement(alternate)
            tap("Trust this unencrypted route")
            ui.onNodeWithText("None sent").assertExists()
            field("Route key (optional)").performTextReplacement("index-example")
            ui.onNodeWithText("Edited route key").assertExists()
            assertEquals(0, server.requestCount + other.requestCount)
            tap("Test this route")
            waitFor { ui.onAllNodesWithText("Test complete").fetchSemanticsNodes().isNotEmpty() }
            val request = checkNotNull(other.takeRequest(3, TimeUnit.SECONDS))
            assertEquals("/demo/v1/index", request.path)
            assertTrue(request.getHeader("Authorization") == "Bearer index-example")
            assertEquals(0, server.requestCount)
            tap("Save override")
            waitFor { ui.onAllNodesWithText("Save override").fetchSemanticsNodes().isEmpty() }
            val profile = w.editor().profile
            assertTrue(profile.currentChecks(w.profiles).single().passed)
            assertEquals("${server.base()}/audio/speech", profile.resolve(Service.Speech).url.toString())
            assertEquals(profile.credential, profile.resolve(Service.Speech).credential)
            tap("Model discovery")
            ui.onNodeWithText("Passed · ", substring = true).assertExists()
            field("Route key (optional)").performTextReplacement("changed")
            ui.onNodeWithText("Passed · ", substring = true).assertDoesNotExist()
            tap("Restore /demo/v1/models")
            ui.onNodeWithText("Server key").assertExists()
            ui.onNodeWithText("${server.base()}/models").assertExists()
            tap("Test this route")
            waitFor { ui.onAllNodesWithText("Test complete").fetchSemanticsNodes().isNotEmpty() }
            val restored = checkNotNull(server.takeRequest(3, TimeUnit.SECONDS))
            assertEquals("/demo/v1/models", restored.path)
            assertTrue(restored.getHeader("Authorization") == "Bearer main-example")
            tap("Use server default")
            waitFor { w.editor().profile.settings.overrides.isEmpty() }
            assertNull(w.editor().keys.value(Service.Models))
            assertEquals(1, other.requestCount)
            assertEquals(1, server.requestCount)
            assertTrue(fixture.db.profiles().isEmpty())
        }
    }
}
