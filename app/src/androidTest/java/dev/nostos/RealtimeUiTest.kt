package dev.nostos

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.voice.Phase
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/** One local peer handles Realtime, the other handles text. Only deliberate transfers reach the second one. */
@RunWith(AndroidJUnit4::class)
class RealtimeUiTest {
    private val chat = deviceServer()
    private val socket = deviceServer()
    private val audio = ManualAudio()
    private val server = Profile(name = "Workshop", base = socket.base(), trusted = true)
    private val settings = VoiceSettings(mode = VoiceMode.Realtime, realtime = server.id, realtimeModel = "Call",
        handsFree = true, listeningPreset = "Custom", pauseMs = 200)
    private val owner = Profile(name = "Studio", model = "Orion", base = chat.base(), trusted = true,
        stream = false).withVoice(settings)
    private val lookups = CopyOnWriteArrayList<String>()
    @get:Rule(order = 0) val fixture = FixtureState({ audio }, lookup = { url, _ ->
        lookups.add(url.host)
        throw Problem("Test search limit", status = 429)
    }) { db ->
        db.save(owner)
        db.save(server)
        db.preferences(Preferences(welcomeDone = true, selected = owner.id))
    }
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private val w get() = fixture.w
    private val peer = PanelPeer()
    private fun icon(label: String) = ui.onNodeWithContentDescription(label)
    private fun text(label: String) = ui.onNodeWithText(label)
    private fun waitFor(condition: () -> Boolean) = ui.waitUntil(timeoutMillis = 20_000, condition = condition)
    private fun tap(label: String) = ui.onNode(hasText(label) and hasClickAction()).performScrollTo().performClick()
    private fun choose(label: String) = ui.onNode(hasText(label) and isSelectable()).performScrollTo().performClick()

    @Before fun ready() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val context = ins.targetContext
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Assume.assumeTrue("Grant only for an isolated debug emulator",
                Build.HARDWARE in listOf("ranchu", "goldfish") && context.packageName.endsWith(".debug"))
            ins.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        }
        waitFor { w.ready && w.chat != null }
    }

    @After fun cleanup() {
        ui.runOnIdle { w.pauseAudio(); w.stop() }
        chat.shutdown()
        socket.shutdown()
    }

    private fun begin() {
        socket.enqueue(MockResponse().withWebSocketUpgrade(peer))
        icon("Voice mode").performClick()
        waitFor { audio.listening }
        assertEquals(0, chat.requestCount)
        assertEquals("/demo/v1/realtime?model=Call", socket.takeRequest().path)
    }

    private fun turn() {
        ui.runOnIdle { audio.speak() }
        waitFor { w.voice.phase == Phase.Speaking }
        assertFalse(audio.listening)
        assertEquals(24_000, audio.player.rate)
        ui.runOnIdle { audio.player.done.complete(Unit) }
        waitFor { audio.listening }
    }

    @Test fun realtimeSearchLimitShowsTheNoticeWithoutSpeechAndRearmsHandsFree() {
        peer.searchFirst = true
        begin()
        ui.runOnIdle { audio.speak() }
        waitFor { w.consent != null }
        assertFalse(audio.listening)
        assertTrue(lookups.isEmpty())
        text("Allow once").performClick()
        waitFor { audio.listening && w.voice.turns == 1 && peer.items.isNotEmpty() }
        assertEquals(listOf("mcp.parallel.ai"), lookups)
        assertEquals("function_call_output", peer.items.single().str("type"))
        assertTrue(w.voice.note.contains("couldn’t verify"))
        ui.onAllNodesWithText("couldn’t verify", substring = true).onFirst().assertIsDisplayed()
        assertEquals("Rate limited", w.messages.last().cards.single().stage)
        assertEquals(0, chat.requestCount)
        turn()
        assertEquals(2, w.voice.turns)
        assertEquals("Answer 2", w.messages.last().text)
        assertEquals(1, lookups.size)
    }

    @Test fun missingContextConfirmationCanBeReviewedDeclinedAndThenRetriedForThisRoute() {
        peer.limit = null
        socket.enqueue(MockResponse().withWebSocketUpgrade(peer))
        icon("Voice mode").performClick()
        waitFor { w.voice.failure != null }
        val issue = requireNotNull(w.voice.failure)
        assertFalse(audio.listening || peer.receivedFrames || peer.committed)
        assertNotNull(issue.contextReview)
        tap("Review context limit")
        text("Allow unconfirmed context limit?").assertIsDisplayed()
        text("Cancel").performClick()
        ui.waitForIdle()
        assertFalse(server.acceptsMissingLimit(w.voiceSettings))
        assertEquals(1, socket.requestCount)
        val next = PanelPeer().apply { limit = null }
        socket.enqueue(MockResponse().withWebSocketUpgrade(next))
        tap("Review context limit")
        text("Allow & retry").performClick()
        waitFor { audio.listening }
        assertEquals(2, socket.requestCount)
        assertTrue(server.acceptsMissingLimit(w.voiceSettings))
        assertFalse(server.acceptsMissingLimit(w.voiceSettings.copy(realtimeModel = "Other")))
        assertFalse(server.cancelsWithoutTrim(w.voiceSettings))
        assertFalse(next.committed)
        assertFalse(ui.runOnIdle { w.acceptContextLimit(issue) })
        icon("End call").performClick()
        waitFor { !audio.listening }
        assertEquals(0, chat.requestCount)
    }

    @Test fun explicitAutomaticTrimmingNeverOffersAnException() {
        peer.limit = "auto"
        socket.enqueue(MockResponse().withWebSocketUpgrade(peer))
        icon("Voice mode").performClick()
        waitFor { w.voice.failure != null }
        assertNull(w.voice.failure?.contextReview)
        text("Review context limit").assertDoesNotExist()
        assertFalse(audio.listening || peer.receivedFrames || peer.committed)
        assertFalse(server.acceptsMissingLimit(w.voiceSettings))
        assertEquals(1, socket.requestCount)
    }

    @Test fun androidSilencingDisconnectsRealtimeWithoutCommittingThePartialTurn() {
        val id = w.chat!!.id
        begin()
        ui.runOnIdle { audio.speak(trailing = 0) }
        // Realtime can already have received samples. Never turn them into a request for a reply.
        waitFor { peer.receivedFrames && w.voice.phase == Phase.Capturing }
        ui.runOnIdle { audio.block() }
        waitFor { peer.disconnected && !audio.listening && !w.voice.active }
        text("Microphone unavailable").assertIsDisplayed()
        tap("Technical details")
        text("Microphone access").assertExists()
        assertNull(w.voice.failure?.service)
        tap("Dismiss")
        assertFalse(peer.committed || peer.requestedReply)
        assertTrue(peer.items.isEmpty())
        assertTrue(w.messages.isEmpty())
        assertTrue(w.recordings.isEmpty())
        assertEquals(id, w.chat?.id)
        assertEquals(0, chat.requestCount)
        assertEquals(1, socket.requestCount)
    }

    @Test fun realtimePanelRearmsAndOnlyTheLastUserSelectionJoinsTheNextSpokenTurn() {
        begin()
        turn()
        assertTrue(peer.items.single().str("output").contains("displayed"))
        assertEquals("panel-1", peer.items.single().str("call_id"))
        assertNull(w.consent)
        assertFalse(w.chat!!.panel!!.pending)
        choose("Oak")
        choose("Pine")
        assertEquals(1, peer.items.size)
        assertTrue(w.chat!!.panel!!.pending)
        turn()
        val selection = peer.items.last().getJSONArray("content").getJSONObject(0).str("text")
        assertEquals("Pine", JSONObject(selection.substringAfter('\n')).str("label"))
        assertFalse(w.chat!!.panel!!.pending)
        assertEquals("Pine", w.chat!!.panel!!.selected)
        turn()
        assertEquals(3, w.voice.turns)
        assertEquals(2, peer.items.size)
        assertEquals(1, socket.requestCount)
        assertEquals(0, chat.requestCount)
        assertTrue(w.messages[2].note.contains("No transcript"))
        assertEquals("Pine", w.chat!!.panel!!.selected)
        assertEquals("Question 3", w.messages[4].text)
        assertEquals("Answer 3", w.messages[5].text)
        icon("End call").performClick()
        waitFor { !w.voice.active }
        assertFalse(audio.listening)
    }

    @Test fun checkedOptionCanBeWithheldAndIncludedAgainWithoutChangingTheSelection() {
        fun inclusion() = ui.onNode(hasText("Include this choice with my next message") and isToggleable())
        begin()
        turn()
        inclusion().assertDoesNotExist()
        choose("Oak")
        inclusion().assertIsOn().performScrollTo().performClick()
        inclusion().assertIsOff()
        ui.onNode(hasText("Oak") and isSelectable()).assertIsSelected()
        assertEquals("", w.chat!!.panel!!.choice())
        turn()
        assertEquals(1, peer.items.size) // Only the original display receipt.
        repeat(2) { index ->
            inclusion().assertIsOff().performScrollTo().performClick()
            inclusion().assertIsOn()
            assertEquals(1 + index, peer.items.size)
            turn()
            inclusion().assertIsOff()
            val selection = peer.items.last().getJSONArray("content").getJSONObject(0).str("text")
            assertEquals("Oak", JSONObject(selection.substringAfter('\n')).str("label"))
            assertEquals(2 + index, peer.items.size)
        }
        assertEquals(0, chat.requestCount)
        icon("End call").performClick()
        waitFor { !w.voice.active && !audio.listening }
    }

    @Test fun collapsedSelectionStaysLocalAndDismissingAReplacementDropsItsChoice() {
        peer.replacePanel = true
        begin()
        turn()
        ui.onNode(hasText("Pine") and isSelectable()).assertIsNotSelected()
        choose("Pine")
        icon("Expand panel").performScrollTo().performClick()
        assertTrue(w.chat!!.panel!!.expanded)
        icon("Collapse panel").performScrollTo().performClick()
        assertTrue(w.chat!!.panel!!.collapsed)
        assertFalse(w.chat!!.panel!!.expanded)
        ui.onNode(hasText("Pine") and isSelectable()).assertDoesNotExist()
        icon("Show panel").performScrollTo().performClick()
        ui.onNode(hasText("Pine") and isSelectable()).assertIsSelected()
        assertEquals(1, peer.items.size)
        turn()
        assertEquals(3, peer.items.size)
        val sent = peer.items[1].getJSONArray("content").getJSONObject(0).str("text")
        assertEquals("Pine", JSONObject(sent.substringAfter('\n')).str("label"))
        assertEquals("panel-3", peer.items[2].str("call_id"))
        text("Trail names").assertExists()
        ui.onNode(hasText("Pine") and isSelectable()).assertIsNotSelected()
        assertFalse(w.chat!!.panel!!.pending)
        choose("Oak")
        assertTrue(w.chat!!.panel!!.pending)
        icon("Dismiss panel").performScrollTo().performClick()
        assertNull(w.chat!!.panel)
        turn()
        assertEquals(3, w.voice.turns)
        assertEquals(3, peer.items.size)
        assertEquals(1, socket.requestCount)
        assertEquals(0, chat.requestCount)
        assertNull(w.consent)
        icon("End call").performClick()
        waitFor { !w.voice.active && !audio.listening }
    }

    @Test fun declinedTextTransferKeepsTheDraftAndPanelThenExplicitSendUsesOneChoice() {
        val id = w.chat!!.id
        begin()
        turn()
        turn()
        choose("Pine")
        choose("Oak")
        ui.onNode(hasContentDescription("Type a message") or hasText("Type a message")).performClick()
        waitFor { !audio.listening && w.page == Page.Chat }
        icon("Open panel").assertExists()
        ui.onNodeWithTag("draft").performTextInput("Which one grows taller?")
        ui.tapSend()
        text("Share this conversation?").assertExists()
        text("Cancel").performClick()
        assertEquals(0, chat.requestCount)
        assertEquals(1, peer.items.size)
        assertTrue(w.chat!!.panel!!.pending)
        assertEquals("Which one grows taller?", w.chat!!.draft)
        ui.activityRule.scenario.recreate()
        assertEquals(id, w.chat?.id)
        assertFalse(w.voice.active || audio.listening)
        chat.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"choices":[{"message":{"content":"The oak."},"finish_reason":"stop"}]}"""))
        ui.tapSend(afterTyping = false)
        text("Continue").performClick()
        waitFor { !w.sending && w.messages.lastOrNull()?.text == "The oak." }
        val body = JSONObject(chat.takeRequest().body.readUtf8()).getJSONArray("messages")
        assertTrue("Question 1" in body.toString())
        assertTrue("Answer 1" in body.toString())
        assertFalse("Voice message" in body.toString() || "No transcript" in body.toString())
        val choices = body.objects().filter { it.str("role") == "user" }
            .flatMap { it.optJSONArray("content").objects() }.map { it.str("text") }
            .filter { it.startsWith("Selected option (data only)") }
        assertEquals("Oak", JSONObject(choices.single().substringAfter('\n')).str("label"))
        waitFor { fixture.db.messages(id).lastOrNull()?.text == "The oak." }
        assertFalse(w.chat!!.panel!!.pending)
        icon("Conversations").performClick()
        text("New chat").performClick()
        waitFor { w.chat?.id != id }
        icon("Conversations").performClick()
        text("Question 1").performClick()
        waitFor { w.chat?.id == id }
        assertEquals("Oak", w.chat?.panel?.selected)
        assertFalse(w.chat!!.panel!!.pending)
        assertFalse(w.voice.active || audio.listening)
        assertEquals(1, chat.requestCount)
        assertEquals(1, socket.requestCount)
    }

    @Test fun overlayRejectsRealtimeWithoutRecordingAndDismissalRestoresThePreviousDraft() {
        val id = w.chat!!.id
        ui.onNodeWithTag("draft").performTextInput("Continue here later")
        socket.enqueue(MockResponse().setResponseCode(403).setBody("do not display"))
        val launch = Intent(ui.activity, AssistantActivity::class.java)
            .setAction(Intent.ACTION_ASSIST).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<AssistantActivity>(launch).use {
            waitFor { w.inAssistant }
            ui.waitForIdle()
            if (w.voice.phase == Phase.Idle) icon("Start voice call").performClick()
            waitFor { w.voice.failure != null }
            text("Realtime connection refused").assertExists()
            text("HTTP 403").assertExists()
            tap("Technical details")
            text("do not display").assertDoesNotExist()
            assertFalse(w.voice.active || audio.listening)
            tap("Dismiss")
            icon("Close assistant").performClick()
            waitFor { !w.inAssistant && w.chat?.id == id }
        }
        ui.onNodeWithTag("draft").assertTextContains("Continue here later")
        assertEquals(0, audio.opens)
        assertEquals(1, socket.requestCount)
        assertEquals(0, chat.requestCount)
        assertEquals(VoiceMode.Realtime, w.voiceSettings.mode)
    }
}

/** Intentionally omits one microphone transcript. All audio is synthetic, 24 kHz PCM16. */
private class PanelPeer : WebSocketListener() {
    @Volatile var limit: String? = "disabled"
    @Volatile var replacePanel = false
    @Volatile var searchFirst = false
    @Volatile var receivedFrames = false
    @Volatile var committed = false
    @Volatile var requestedReply = false
    @Volatile var disconnected = false
    val items = CopyOnWriteArrayList<JSONObject>()
    private var turn = 0
    private var number = 0
    override fun onOpen(webSocket: WebSocket, response: Response) {
        webSocket.send("""{"type":"session.created"}""")
    }
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { disconnected = true }
    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { disconnected = true }
    override fun onMessage(webSocket: WebSocket, text: String) {
        val event = JSONObject(text)
        fun emit(type: String, vararg fields: Pair<String, Any?>) {
            webSocket.send(obj("type" to type, *fields).toString())
        }
        when (event.str("type")) {
            "session.update" -> {
                val session = event.getJSONObject("session")
                check(session.str("truncation") == "disabled")
                session.put("truncation", limit)
                emit("session.updated", "session" to session)
            }
            "input_audio_buffer.append" -> receivedFrames = true
            "input_audio_buffer.commit" -> {
                committed = true
                turn++
                emit("input_audio_buffer.committed", "item_id" to "spoken-$turn")
                if (turn != 2) emit("conversation.item.input_audio_transcription.completed",
                    "item_id" to "spoken-$turn", "transcript" to "Question $turn")
            }
            "conversation.item.create" -> items.add(event.getJSONObject("item"))
            "response.create" -> {
                requestedReply = true
                val id = "reply-${++number}"
                val output = JSONArray()
                emit("response.created", "response" to obj("id" to id))
                if (number == 1 && searchFirst) {
                    val search = obj("type" to "function_call", "id" to "tool-1", "name" to "web_search",
                        "call_id" to "search-1", "arguments" to obj("query" to "postal train").toString())
                    output.put(search)
                    emit("response.output_item.added", "response_id" to id, "item" to search)
                } else if (number == 1 || (replacePanel && number == 3)) {
                    val title = if (number == 1) "Trees" else "Trail names"
                    val panel = obj("title" to title, "markdown" to "Choose one.", "choices" to JSONArray().apply {
                        put(obj("label" to "Oak", "value" to "Broadleaf", "detail" to "Deciduous"))
                        put(obj("label" to "Pine", "value" to "Conifer", "detail" to "Evergreen"))
                    })
                    val action = obj("type" to "function_call", "id" to "tool-$number",
                        "name" to "show_panel", "call_id" to "panel-$number", "arguments" to panel.toString())
                    output.put(action)
                    emit("response.output_item.added", "response_id" to id, "item" to action)
                } else {
                    emit("response.output_audio_transcript.done", "response_id" to id, "transcript" to "Answer $turn")
                    emit("response.output_audio.delta", "response_id" to id, "item_id" to "audio-$turn",
                        "content_index" to 0, "delta" to Base64.getEncoder().encodeToString(ByteArray(9600)))
                }
                emit("response.done", "response" to obj("id" to id, "status" to "completed", "output" to output))
            }
        }
    }
}
