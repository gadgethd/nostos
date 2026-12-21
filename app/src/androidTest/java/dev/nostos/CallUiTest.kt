package dev.nostos

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.voice.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean

/** No hardware recording or external server. Activity, network, storage and controls are the application's. */
@RunWith(AndroidJUnit4::class)
class CallUiTest {
    private val server = deviceServer()
    private val audio = ManualAudio()
    private val owner = Profile(name = "Studio", model = "Orion", trusted = true, stream = false, base = server.base())
    private val turns = VoiceSettings(stt = owner.id, sttModel = "Listen", tts = owner.id, ttsModel = "Synth",
        realtime = owner.id, realtimeModel = "Call", pauseMs = 200, listeningPreset = "Custom")
    @get:Rule(order = 0) val fixture = FixtureState({ audio }) { db ->
        db.save(owner.withVoice(turns))
        db.preferences(Preferences(welcomeDone = true, selected = owner.id))
    }
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private val w get() = fixture.w
    private fun button(name: String) = ui.onNodeWithContentDescription(name)
    private fun tap(name: String) = ui.onNode(hasText(name) and hasClickAction()).performScrollTo().performClick()
    private fun waitFor(predicate: () -> Boolean) = ui.waitUntil(timeoutMillis = 15_000, condition = predicate)
    private fun text(name: String) = ui.onNodeWithText(name)
    private fun reply(json: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(json)
    private fun answer(text: String) = reply("""{"choices":[{"message":{"content":"$text"},"finish_reason":"stop"}]}""")
    private fun enqueueTurn(text: String) {
        server.enqueue(reply("""{"text":"A short request"}"""))
        server.enqueue(answer(text))
        server.enqueue(MockResponse().setHeader("Content-Type", "audio/wav")
            .setChunkedBody(Buffer().write(Wave.wrap(ByteArray(9_600) { 20 }, Pcm(48_000))), 791))
    }

    @Before fun ready() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Assume.assumeTrue("Voice permission tests require a disposable emulator or an existing grant.",
                Build.HARDWARE in listOf("ranchu", "goldfish") && context.packageName.endsWith(".debug"))
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        }
        waitFor { w.ready && w.chat != null }
        ui.waitForIdle()
    }

    @After fun close() {
        ui.runOnIdle { w.pauseAudio(); w.stop() }
        server.shutdown()
    }

    @Test fun twoHandsFreeTurnsRearmAndTypingStopsTheSession() {
        enqueueTurn("A short answer.")
        val long = "A longer reply stays visible below Beacon and remains readable after playback ends."
        enqueueTurn(long)
        val chat = w.chat!!.id
        button("Voice mode").performClick()
        waitFor { w.voice.hasMic }
        assertEquals(0, server.requestCount)
        repeat(2) { n ->
            ui.runOnIdle { audio.speak() }
            waitFor { w.voice.phase == Phase.Speaking }
            assertFalse(w.voice.hasMic)
            assertEquals(48_000, audio.player.rate)
            if (n == 1) text(long).assertExists()
            audio.player.done.complete(Unit)
            waitFor { w.voice.hasMic && w.voice.turns == n + 1 }
        }
        assertEquals(6, server.requestCount)
        repeat(2) {
            assertEquals("/demo/v1/audio/transcriptions", server.takeRequest().path)
            assertEquals("/demo/v1/chat/completions", server.takeRequest().path)
            assertEquals("/demo/v1/audio/speech", server.takeRequest().path)
        }
        ui.onAllNodesWithContentDescription("Mute").onLast().performClick()
        assertFalse(w.voice.hasMic)
        ui.onAllNodesWithContentDescription("Unmute").onLast().performClick()
        waitFor { w.voice.hasMic }
        text("Type a message").performClick()
        waitFor { !w.voice.active && w.page == Page.Chat }
        val field = ui.onNodeWithTag("draft")
        field.assertIsFocused().performTextInput("An editable follow-up")
        assertFalse(audio.listening)
        assertEquals(chat, w.chat?.id)
        assertEquals(4, w.messages.size)
        waitFor { w.recordings.size == 2 }
        assertTrue(w.recordings.all { it.format == Pcm(48_000) && !it.partial })
        server.enqueue(answer("Now we are typing."))
        button("Send message").performClick()
        waitFor { !w.sending && w.messages.size == 6 }
        assertEquals(7, server.requestCount)
        assertTrue(long in server.takeRequest().body.readUtf8())
        assertFalse(w.voice.active || audio.listening)
    }

    @Test fun rejectedRealtimeStartsNoMicAndRetryIsAlwaysExplicit() {
        ui.runOnIdle { w.saveVoice(owner, turns.copy(mode = VoiceMode.Realtime)) }
        repeat(2) { server.enqueue(MockResponse().setResponseCode(403).setBody("private diagnostic body")) }
        button("Voice mode").performClick()
        waitFor { w.voice.failure != null }
        text("Realtime connection refused").assertExists()
        text("HTTP 403").assertExists()
        tap("Technical details")
        text("Realtime connection").assertExists()
        text("private diagnostic body").assertDoesNotExist()
        assertFalse(audio.listening || w.voice.active)
        assertEquals(1, server.requestCount)
        tap("Retry")
        waitFor { server.requestCount == 2 && w.voice.failure != null }
        assertEquals(0, audio.opens)
        assertEquals(2, audio.releases)
        repeat(2) { assertEquals("/demo/v1/realtime?model=Call", server.takeRequest().path) }
        tap("Check settings")
        waitFor { w.page == Page.Editor }
        assertEquals(Service.Realtime, w.editorRole)
        assertEquals(VoiceMode.Realtime, w.voiceSettings.mode)
        assertTrue(w.messages.isEmpty())
    }

    @Test fun holdCancelQuietReleaseAndRejectedTranscriptionKeepTheThread() {
        ui.runOnIdle { w.saveVoice(owner, turns.copy(handsFree = false)) }
        server.enqueue(MockResponse().setResponseCode(403))
        val id = w.chat!!.id
        button("Voice mode").performClick()
        button("Start call").performClick()
        waitFor { w.voice.phase == Phase.Ready }
        repeat(3) { turn ->
            button("Hold to talk").performTouchInput { down(center) }
            waitFor { audio.listening }
            ui.runOnIdle { audio.speak(silence = turn == 1, trailing = 0) }
            button("Finish speaking").performTouchInput { if (turn == 0) cancel() else up() }
            waitFor { !audio.listening }
            if (turn < 2) {
                assertEquals(0, server.requestCount)
                assertEquals(Phase.Ready, w.voice.phase)
            }
        }
        waitFor { w.voice.failure != null }
        text("Transcription refused").assertExists()
        tap("Dismiss")
        assertFalse(w.voice.active || audio.listening)
        assertEquals(1, server.requestCount)
        assertEquals(id, w.chat?.id)
        assertTrue(w.messages.isEmpty())
        assertTrue(w.recordings.isEmpty())
    }

    @Test fun dictationEditsOnlyTheDraftAndCalibrationCannotTransmit() {
        ui.runOnIdle { w.saveVoice(owner, turns.copy(serverDictation = true)) }
        server.enqueue(reply("""{"text":"a second phrase"}"""))
        val field = ui.onNodeWithTag("draft")
        field.performTextInput("Keep this")
        // Dictation is available before a new draft is composed.
        field.performTextClearance()
        button("Dictate message").performClick()
        waitFor { audio.listening }
        ui.runOnIdle { audio.speak() }
        waitFor { !w.dictation.active && w.chat?.draft == "a second phrase" }
        assertTrue(w.messages.isEmpty())
        field.performTextReplacement("a corrected phrase")
        assertEquals(1, server.requestCount)
        assertEquals("/demo/v1/audio/transcriptions", server.takeRequest().path)
        ui.runOnIdle { w.navigate(Page.VoiceSetup) }
        tap("Pause & sensitivity")
        for (preset in listOf("Quick", "Balanced", "Relaxed", "Custom")) tap(preset)
        ui.onNodeWithContentDescription("Pause before sending").performSemanticsAction(
            androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(400f) }
        tap("Test listening")
        waitFor { audio.listening }
        ui.runOnIdle { audio.speak(trailing = 23) }
        waitFor { !w.dictation.active }
        assertTrue(w.dictation.label.contains("400 ms"))
        assertFalse(audio.listening)
        assertEquals(1, server.requestCount)
        assertEquals("a corrected phrase", w.chat?.draft)
    }
}

internal class ManualAudio : VoiceDevice {
    private var receiver: ((ByteArray) -> Unit)? = null
    val listening get() = receiver != null
    var opens = 0
    var releases = 0
    lateinit var player: ManualPlayer
    override fun begin(onLoss: () -> Unit, routes: (List<Route>, Int?) -> Unit) {
        routes(listOf(Route(1, "Speaker"), Route(2, "Headset")), 1)
    }
    override fun select(id: Int) = id in 1..2
    override fun listen(scope: CoroutineScope, onFrame: (ByteArray) -> Unit) {
        check(!listening)
        opens++
        receiver = onFrame
    }
    fun speak(silence: Boolean = false, trailing: Int = 16) {
        val target = checkNotNull(receiver)
        repeat(18 + trailing) { frame ->
            target(ByteArray(FRAME_SIZE) { index ->
                if (frame >= 18 || silence || index % 2 == 0) 0 else if (index % 100 > 50) 10 else -10
            })
        }
    }
    override fun silence() { receiver = null }
    override fun playback(scope: CoroutineScope, firstFrame: () -> Unit) = ManualPlayer(firstFrame).also { player = it }
    override fun release() { releases++; silence() }
}

internal class ManualPlayer(private val first: () -> Unit) : Playback {
    val done = CompletableDeferred<Unit>()
    private val started = AtomicBoolean()
    override val playedMs get() = if (started.get()) 20 else 0
    var rate = 0
    override fun enqueue(format: Pcm, bytes: ByteArray) {
        rate = format.rate
        if (started.compareAndSet(false, true)) first()
    }
    override suspend fun drain() { done.await() }
    override fun interrupt(): Int { done.complete(Unit); return playedMs }
}
