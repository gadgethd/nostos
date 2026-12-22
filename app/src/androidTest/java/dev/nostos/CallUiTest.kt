package dev.nostos

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.data.exportChat
import dev.nostos.net.splitsSpeech
import dev.nostos.voice.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.TimeUnit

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
    private fun speech() = MockResponse().setHeader("Content-Type", "audio/wav")
        .setChunkedBody(Buffer().write(Wave.wrap(ByteArray(9_600) { 20 }, Pcm(48_000))), 791)
    private fun enqueueTurn(text: String) {
        server.enqueue(reply("""{"text":"A short request"}"""))
        server.enqueue(answer(text))
        server.enqueue(speech())
    }

    /** Only read this test's synthetic database, sidecars, archive and export. */
    private fun assertNoMicStorage() {
        val name = checkNotNull(fixture.db.databaseName)
        check(name.startsWith("fixture-"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val path = context.getDatabasePath(name)
        val archive = File(context.noBackupFilesDir, "speech-$name")
        val pcm = audio.voicedFrame()
        // Check raw PCM and each possible Base64 alignment inside a longer packet.
        val patterns = listOf(pcm.toByteString(0, 144)) +
            List(3) { pcm.toByteString(it, 144).base64().encodeUtf8() }
        fun verify(bytes: ByteArray) {
            val data = bytes.toByteString()
            assertTrue("Microphone sample was retained", patterns.none { data.indexOf(it) >= 0 })
        }
        assertTrue(path.isFile)
        listOf("", "-wal", "-shm", "-journal").map { File(path.path + it) }
            .filter { it.isFile }.forEach { verify(it.readBytes()) }
        archive.listFiles().orEmpty().filter { it.isFile }.forEach { verify(it.readBytes()) }
        val chat = checkNotNull(w.chat)
        val messages = fixture.db.messages(chat.id)
        val assistantIds = messages.filter { it.role == Role.Assistant }.map { it.id }
        assertTrue(fixture.db.audio.entries().all { it.message in assistantIds })
        val export = ByteArrayOutputStream()
        exportChat(chat, messages, export)
        verify(export.toByteArray())
    }

    private fun propose(id: String) {
        val function = obj("name" to "calculator", "arguments" to """{"operation":"multiply","a":7,"b":6}""")
        val call = obj("type" to "function", "id" to id, "function" to function)
        val message = obj("role" to "assistant", "tool_calls" to JSONArray().put(call))
        server.enqueue(reply("""{"text":"Use the calculator"}"""))
        server.enqueue(reply(obj("choices" to JSONArray().put(obj("message" to message,
            "finish_reason" to "tool_calls"))).toString()))
        server.enqueue(speech())
    }

    private fun askOutLoud(hold: Boolean = false) {
        val previous = audio.currentPlayer
        if (hold) button("Hold to talk").performTouchInput { down(center) }
        waitFor { audio.listening }
        ui.runOnIdle { audio.speak(trailing = if (hold) 0 else 16) }
        if (hold) button("Finish speaking").performTouchInput { up() }
        waitFor { w.consent != null && audio.currentPlayer !== previous && audio.currentPlayer?.rate == 48_000 }
        text("Use calculator?").assertExists()
        text("7 × 6").assertIsDisplayed()
        assertFalse(audio.listening)
        text("After the question, the mic will listen for up to 8 seconds.").assertExists()
        audio.player.done.complete(Unit)
        waitFor { audio.listening && w.voice.hasMic }
        text("Microphone on. Say yes or no.").assertExists()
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

    private fun interceptSettings(label: String): Intent {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val launch = AtomicReference<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
                launch.set(intent)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            tap(label)
            val intent = requireNotNull(launch.get())
            assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            return intent
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    @Test fun returningFromAndroidPermissionsClearsTheWarningWithoutStartingACall() {
        ui.runOnIdle { w.saveVoice(owner, turns.copy(handsFree = false)) }
        button("Voice mode").performClick()
        button("Start voice call").assertIsDisplayed()
        ui.runOnIdle { w.voicePermissionDenied() }
        text("Microphone access is off").assertExists()
        val intent = interceptSettings("Android permissions")
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals("package:${ui.activity.packageName}", intent.dataString)
        // The emulator has a real permission grant. Re-read it when returning to the foreground.
        val activity = ui.activityRule.scenario
        activity.moveToState(Lifecycle.State.CREATED)
        activity.moveToState(Lifecycle.State.RESUMED)
        waitFor { !w.voice.needsMicrophonePermission }
        text("Microphone access is off").assertDoesNotExist()
        text("Start call").assertIsDisplayed()
        assertFalse(audio.listening || w.voice.active)
        assertEquals(0, audio.opens)
        assertEquals(0, server.requestCount)
    }

    @Test fun androidSilencingStopsTheCallUntilAnExplicitRetry() {
        val chat = w.chat!!.id
        button("Voice mode").performClick()
        waitFor { audio.listening && w.voice.hasMic }
        ui.runOnIdle { audio.speak(trailing = 0) }
        waitFor { w.voice.phase == Phase.Capturing }
        ui.runOnIdle { audio.block() }
        waitFor { !audio.listening && !w.voice.active && !w.voice.hasMic }
        text("Microphone unavailable").assertIsDisplayed()
        text(MIC_BLOCKED).assertIsDisplayed()
        assertEquals(Settings.ACTION_PRIVACY_SETTINGS, interceptSettings("Android privacy settings").action)
        val activity = ui.activityRule.scenario
        activity.moveToState(Lifecycle.State.CREATED)
        activity.moveToState(Lifecycle.State.RESUMED)
        ui.waitForIdle()
        assertFalse(audio.listening || w.voice.active)
        assertEquals(1, audio.opens)
        tap("Retry")
        waitFor { audio.listening && w.voice.active && w.voice.failure == null }
        assertEquals(2, audio.opens)
        assertEquals(chat, w.chat?.id)
        button("End call").performClick()
        waitFor { !audio.listening }
        assertTrue(w.messages.isEmpty())
        assertTrue(w.recordings.isEmpty())
        assertEquals(0, server.requestCount)
        assertNoMicStorage()
    }

    @Test fun androidSilencingDuringDictationDiscardsThePartialPhrase() {
        ui.runOnIdle { w.saveVoice(owner, turns.copy(serverDictation = true)) }
        button("Dictate message").performClick()
        waitFor { audio.listening }
        ui.runOnIdle { audio.speak(trailing = 0) }
        waitFor { w.dictation.label == "Hearing you" }
        ui.runOnIdle { audio.block(); w.dictation.finish() }
        waitFor { !w.dictation.active && !audio.listening }
        text(MIC_BLOCKED).assertIsDisplayed()
        tap("Done")
        button("Dictate message").assertIsDisplayed()
        assertEquals("", w.chat?.draft)
        assertEquals(0, server.requestCount)
        assertNoMicStorage()
    }

    @Test fun androidSilencingCancelsAnUnansweredSpokenDecision() {
        propose("blocked")
        button("Voice mode").performClick()
        askOutLoud()
        val choice = requireNotNull(w.consent)
        assertEquals(3, server.requestCount)
        ui.runOnIdle { audio.block() }
        waitFor { w.consent == null && !w.voice.active && !audio.listening }
        text("Microphone unavailable").assertIsDisplayed()
        text("Allow once").assertDoesNotExist()
        tap("Dismiss")
        assertEquals(3, server.requestCount)
        assertTrue("A blocked recorder cannot answer a proposal", choice.decision.isCancelled)
        assertFalse(choice.decision.complete(true))
        assertTrue(w.recordings.isEmpty())
        assertNoMicStorage()
    }

    @Test fun losingOutputAndLeavingTheActivityStopCaptureUntilAnExplicitRestart() {
        val chat = w.chat!!.id
        button("Voice mode").performClick()
        waitFor { audio.listening && w.voice.selectedRoute == 1 }
        button("Microphone controls").performClick()
        tap("Headset")
        waitFor { w.voice.selectedRoute == 2 }
        androidx.test.espresso.Espresso.pressBack()
        ui.runOnIdle {
            audio.speak(trailing = 0)
            audio.loseOutput()
        }
        waitFor { !audio.listening && !w.voice.active }
        assertEquals(1, audio.releases)
        assertEquals(0, server.requestCount)
        assertTrue(w.messages.isEmpty())
        button("Start voice call").performClick()
        waitFor { audio.listening }
        ui.runOnIdle { audio.speak(trailing = 0) }
        val activity = ui.activityRule.scenario
        activity.moveToState(Lifecycle.State.CREATED)
        assertFalse(audio.listening || w.voice.active)
        assertEquals(2, audio.releases)
        activity.moveToState(Lifecycle.State.RESUMED)
        button("Start voice call").assertIsDisplayed()
        assertEquals(2, audio.opens)
        assertFalse(audio.listening || w.voice.active)
        assertEquals(chat, w.chat?.id)
        assertEquals(0, server.requestCount)
        assertNoMicStorage()
    }

    @Test fun backgroundingDuringSpeechDiscardsUnheardAudioAndNeverRearmsOnResume() {
        enqueueTurn("The last part of this sentence has not played.")
        button("Voice mode").performClick()
        waitFor { audio.listening }
        ui.runOnIdle { audio.speak() }
        waitFor { w.voice.phase == Phase.Speaking }
        val activity = ui.activityRule.scenario
        activity.moveToState(Lifecycle.State.CREATED)
        assertTrue(audio.player.done.isCompleted)
        assertEquals(1, audio.releases)
        activity.moveToState(Lifecycle.State.RESUMED)
        waitFor { w.messages.lastOrNull()?.status == Status.Interrupted }
        assertEquals(1, audio.opens)
        assertFalse(w.voice.active || audio.listening)
        assertTrue(w.messages.last().note.isNotBlank())
        assertTrue(w.recordings.none { !it.partial })
        assertEquals(3, server.requestCount)
        assertNoMicStorage()
    }

    @Test fun replayUsesSavedFramesAndRemovingThemRequiresExplicitRegeneration() {
        server.enqueue(reply("""{"text":"My question"}"""))
        server.enqueue(answer("An answer to keep."))
        // Long enough for the real Android media track to expose Stop playback.
        val frames = ByteArray(48_000 * 2 * 4) { 1 }
        server.enqueue(MockResponse().setHeader("Content-Type", "audio/wav")
            .setBody(Buffer().write(Wave.wrap(frames, Pcm(48_000)))))
        button("Voice mode").performClick()
        waitFor { audio.listening }
        ui.runOnIdle { audio.speak() }
        waitFor { w.voice.phase == Phase.Speaking }
        audio.player.done.complete(Unit)
        waitFor { w.recordings.singleOrNull()?.bytes == frames.size.toLong() && audio.listening }
        button("End call").performClick()
        val message = w.messages.last()
        assertEquals(3, server.requestCount)
        button("Replay original audio").performClick()
        waitFor { w.playing == message.id }
        button("Stop playback").performClick()
        ui.runOnIdle {
            // Replaying the same ID while a previous read is cancelling must not
            // lose the new track's stop control.
            w.play(message)
            w.stopPlayback()
            w.play(message)
        }
        button("Stop playback").assertIsDisplayed().performClick()
        waitFor { !w.busy }
        assertEquals(3, server.requestCount)
        button("Conversations").performClick()
        button("Settings").performClick()
        tap("Privacy & data")
        ui.onNode(hasText("Audio limit (MiB)") and hasSetTextAction()).performScrollTo().performTextReplacement("0")
        tap("Apply limit")
        text("Lower audio limit?").assertExists()
        text("Cancel").performClick()
        assertEquals(1, w.recordings.size)
        tap("Apply limit")
        text("Apply and remove").performClick()
        waitFor { w.recordings.isEmpty() && w.audioLimit == 0L }
        button("Back").performClick()
        button("Back").performClick()
        text(message.text).assertExists()
        button("Regenerate speech").performClick()
        text("Cancel").performClick()
        assertEquals(3, server.requestCount)
        server.enqueue(speech())
        button("Regenerate speech").performClick()
        text("Play").performClick()
        waitFor { server.requestCount == 4 && !w.busy }
        repeat(3) { server.takeRequest() }
        val request = server.takeRequest()
        assertEquals("/demo/v1/audio/speech", request.path)
        assertEquals(message.text, JSONObject(request.body.readUtf8()).getString("input"))
        assertTrue(w.recordings.isEmpty())
        assertEquals(message, fixture.db.messages(w.chat!!.id).last())
    }

    @Test fun restoringBalancedSavesItsActualPauseAndKeepsBothClauses() {
        button("Conversations").performClick()
        button("Settings").performClick()
        tap("Voice & dictation")
        text("Custom · 200 ms").performScrollTo().assertIsDisplayed()
        tap("Pause & sensitivity")
        tap("Restore defaults")
        text("Done").performClick()
        text("Balanced · 960 ms").performScrollTo().assertIsDisplayed()
        text("Save").performClick()
        waitFor { w.voiceSettings.pauseMs == 960 && w.voiceSettings.listeningPreset == "Balanced" }
        button("Back").performClick()
        assertEquals(0, server.requestCount)
        enqueueTurn("Together.")
        button("Voice mode").performClick()
        waitFor { audio.listening }
        ui.runOnIdle { audio.speak(trailing = 42) }
        waitFor { w.voice.phase == Phase.Capturing }
        assertEquals(0, server.requestCount)
        ui.runOnIdle { audio.speak(trailing = 48) }
        waitFor { w.voice.phase == Phase.Speaking }
        assertFalse(audio.listening)
        audio.player.done.complete(Unit)
        waitFor { audio.listening && w.voice.turns == 1 }
        button("End call").performClick()
        assertEquals(3, server.requestCount)
    }

    @Test fun optInToShorterSpeechRequestsFromSettingsKeepsOneRecording() {
        button("Conversations").performClick()
        button("Settings").performClick()
        tap("Voice & dictation")
        tap("Speech output")
        val toggle = text("Split long replies")
        toggle.performScrollTo().assertIsOff().performClick().assertIsOn()
        tap("Done")
        text("Streaming WAV · Split").performScrollTo().assertIsDisplayed()
        text("Save").performClick()
        waitFor { owner.splitsSpeech(w.voiceSettings) }
        button("Back").performClick()
        assertEquals(0, server.requestCount)
        val list = (1..20).joinToString(", ") + "."
        enqueueTurn(list)
        server.enqueue(speech())
        button("Voice mode").performClick()
        waitFor { audio.listening }
        ui.runOnIdle { audio.speak() }
        waitFor { server.requestCount == 4 && w.voice.phase == Phase.Speaking }
        assertFalse(audio.listening)
        audio.player.done.complete(Unit)
        waitFor { w.recordings.size == 1 && audio.listening }
        button("End call").performClick()
        val recording = w.recordings.single()
        assertEquals(19_200L, recording.bytes)
        assertFalse(recording.partial)
        assertEquals(w.messages.last().id, recording.message)
        assertEquals(list, w.messages.last().text)
        assertEquals("/demo/v1/audio/transcriptions", server.takeRequest().path)
        assertEquals("/demo/v1/chat/completions", server.takeRequest().path)
        val parts = List(2) {
            val request = server.takeRequest()
            assertEquals("/demo/v1/audio/speech", request.path)
            JSONObject(request.body.readUtf8()).getString("input")
        }
        assertEquals(list, parts.joinToString(" "))
        assertEquals(4, server.requestCount)
    }

    private fun rejectList(): String {
        val list = (1..20).joinToString(", ") + "."
        server.enqueue(reply("""{"text":"Count up to twenty"}"""))
        server.enqueue(answer(list))
        server.enqueue(MockResponse().setResponseCode(500))
        button("Voice mode").performClick()
        waitFor { audio.listening }
        ui.runOnIdle { audio.speak() }
        waitFor { w.voice.failure != null }
        text("HTTP 500").assertExists()
        assertFalse(w.voice.active || audio.listening)
        assertEquals("/demo/v1/audio/transcriptions", server.takeRequest().path)
        assertEquals("/demo/v1/chat/completions", server.takeRequest().path)
        val request = server.takeRequest()
        assertEquals("/demo/v1/audio/speech", request.path)
        assertEquals(list, JSONObject(request.body.readUtf8()).getString("input"))
        return list
    }

    @Test fun failedSpeechCanBeHeardInPartsOnceWithoutResendingTheChatOrRestartingTheMic() {
        val list = rejectList()
        val before = w.messages
        tap("Hear reply in parts")
        ui.onNodeWithText("2 speech requests", substring = true).assertIsDisplayed()
        text("Cancel").performClick()
        assertEquals(3, server.requestCount)
        server.enqueue(speech())
        server.enqueue(speech())
        tap("Hear reply in parts")
        text("Play in parts").performClick()
        waitFor { w.voice.failure == null && !w.busy }
        assertEquals(Phase.Ended, w.voice.phase)
        assertFalse(w.voice.active || audio.listening || owner.splitsSpeech(w.voiceSettings))
        assertEquals(before, w.messages)
        assertTrue(w.recordings.isEmpty())
        assertEquals(5, server.requestCount)
        val sections = List(2) {
            val request = server.takeRequest()
            assertEquals("/demo/v1/audio/speech", request.path)
            JSONObject(request.body.readUtf8()).getString("input")
        }
        assertEquals(list, sections.joinToString(" "))
    }

    @Test fun stopDuringSpeechRecoveryDoesNotStartTheNextPart() {
        rejectList()
        server.enqueue(speech().setBodyDelay(5, TimeUnit.SECONDS))
        tap("Hear reply in parts")
        text("Play in parts").performClick()
        waitFor { server.requestCount == 4 && w.playing.isNotBlank() }
        tap("Stop playback")
        waitFor { w.playing.isEmpty() }
        text("Speech synthesis failed").assertExists()
        text("Restart call").assertExists()
        tap("Dismiss")
        assertFalse(w.voice.active || audio.listening || owner.splitsSpeech(w.voiceSettings))
        assertEquals(4, server.requestCount)
    }

    @Test fun aRefusedSpeechSectionDoesNotRetryOrLoseTheAnswer() {
        val list = rejectList()
        server.enqueue(MockResponse().setResponseCode(403))
        tap("Hear reply in parts")
        text("Play in parts").performClick()
        waitFor { !w.busy && w.voice.failure?.status == 403 }
        text("HTTP 403").assertExists()
        text("Hear reply in parts").assertDoesNotExist()
        tap("Dismiss")
        assertEquals(list, w.messages.last().text)
        assertFalse(w.voice.active || audio.listening || owner.splitsSpeech(w.voiceSettings))
        assertEquals(4, server.requestCount)
    }

    @Test fun turningOffBriefRepliesPersistsAndOmitsTheVoiceInstruction() {
        button("Conversations").performClick()
        button("Settings").performClick()
        tap("Voice & dictation")
        text("Brief spoken replies").performScrollTo().assertIsOn().performClick().assertIsOff()
        text("Save").performClick()
        waitFor { !w.voiceSettings.briefReplies }
        // Saving updates the screen immediately, then commits on the database dispatcher.
        waitFor { !fixture.db.profiles().single().settings.voice.briefReplies }
        button("Back").performClick()
        assertEquals(0, server.requestCount)
        enqueueTurn("Full answer")
        button("Voice mode").performClick()
        waitFor { audio.listening }
        ui.runOnIdle { audio.speak() }
        waitFor { w.voice.phase == Phase.Speaking }
        server.takeRequest()
        val messages = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages").objects()
        assertEquals(listOf("system", "user"), messages.map { it.str("role") })
        // The assistant still needs the enabled tools and consent rules, even for full-length replies.
        val system = messages.first().str("content")
        assertTrue(system.contains("a personal assistant on Android"))
        assertFalse(system.contains("You are in a voice conversation"))
        assertFalse(system.contains("one short sentence"))
        assertEquals("", w.chat?.controls?.instructions)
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
            val upload = server.takeRequest()
            assertEquals("/demo/v1/audio/transcriptions", upload.path)
            assertTrue(upload.body.indexOf(audio.voicedFrame().toByteString()) >= 0)
            val model = server.takeRequest()
            assertEquals("/demo/v1/chat/completions", model.path)
            val messages = JSONObject(model.body.readUtf8()).getJSONArray("messages").objects()
            val system = messages.single { it.str("role") == "system" }
            assertTrue(system.str("content").contains("one short sentence"))
            assertEquals("", w.chat?.controls?.instructions)
            assertEquals("/demo/v1/audio/speech", server.takeRequest().path)
        }
        ui.onAllNodesWithContentDescription("Mute").onLast().performClick()
        assertFalse(w.voice.hasMic)
        ui.onAllNodesWithContentDescription("Unmute").onLast().performClick()
        waitFor { w.voice.hasMic }
        ui.onNode(hasContentDescription("Type a message") or hasText("Type a message")).performClick()
        waitFor { !w.voice.active && w.page == Page.Chat }
        val field = ui.onNodeWithTag("draft")
        field.assertIsFocused().performTextInput("An editable follow-up")
        assertFalse(audio.listening)
        assertEquals(chat, w.chat?.id)
        assertEquals(4, w.messages.size)
        waitFor { w.recordings.size == 2 }
        assertTrue(w.recordings.all { it.format == Pcm(48_000) && !it.partial })
        server.enqueue(answer("Now we are typing."))
        ui.tapSend()
        waitFor { !w.sending && w.messages.size == 6 }
        assertEquals(7, server.requestCount)
        val followUp = server.takeRequest().body.readUtf8()
        assertTrue(long in followUp)
        assertFalse(followUp.contains("one short sentence"))
        assertFalse(w.voice.active || audio.listening)
        assertNoMicStorage()
    }

    @Test fun rejectedRealtimeStartsNoMicAndRetryIsAlwaysExplicit() {
        ui.runOnIdle { w.saveVoice(owner, turns.copy(mode = VoiceMode.Realtime)) }
        repeat(2) { server.enqueue(MockResponse().setResponseCode(403).setBody("private diagnostic body")) }
        button("Voice mode").performClick()
        waitFor { w.voice.failure != null }
        text("Realtime connection refused").assertExists()
        text("HTTP 403").assertExists()
        text("Check that this server allows the selected model and route.").assertExists()
        tap("Technical details")
        text("Realtime connection").assertExists()
        ui.onAllNodesWithText("HTTP 403", substring = true).assertCountEquals(1)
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

    @Test fun handsFreeNeverParsesEchoedSpeechAsAMemoryDiagnostic() {
        server.enqueue(reply("""{"error":{"message":"Worker unavailable","request":"CUDA out of memory"}}""")
            .setResponseCode(503))
        button("Voice mode").performClick()
        waitFor { audio.listening }
        ui.runOnIdle { audio.speak() }
        waitFor { w.voice.failure != null }
        text("Transcription failed").assertExists()
        text("HTTP 503").assertExists()
        text("Server error. Check service availability.").assertExists()
        tap("Technical details")
        text("HTTP · Transcription\nHands-free").assertExists()
        ui.onAllNodesWithText("memory", substring = true).assertCountEquals(0)
        assertFalse(w.voice.active || audio.listening)
        assertTrue(w.messages.isEmpty() && w.recordings.isEmpty())
        assertEquals(1, server.requestCount)
        assertEquals("/demo/v1/audio/transcriptions", server.takeRequest().path)
        tap("Retry")
        waitFor { audio.listening }
        assertEquals(1, server.requestCount)
        button("End call").performClick()
        assertFalse(audio.listening)
    }

    @Test fun pushToTalkReportsAnExplicitSpeechAllocationErrorAndKeepsTheAnswer() {
        ui.runOnIdle { w.saveVoice(owner, turns.copy(handsFree = false)) }
        server.enqueue(reply("""{"text":"Which way?"}"""))
        server.enqueue(answer("Take the path through the garden."))
        server.enqueue(reply("""{"error":{"code":"cuda_out_of_memory","message":"private diagnostic"}}""")
            .setResponseCode(500))
        button("Voice mode").performClick()
        button("Start call").performClick()
        waitFor { w.voice.phase == Phase.Ready }
        button("Hold to talk").performTouchInput { down(center) }
        waitFor { audio.listening }
        ui.runOnIdle { audio.speak(trailing = 0) }
        button("Finish speaking").performTouchInput { up() }
        waitFor { w.voice.failure != null }
        text("Speech synthesis failed").assertExists()
        text("HTTP 500").assertExists()
        text("The service reported a GPU memory allocation failure.").assertExists()
        tap("Technical details")
        ui.onAllNodesWithText("private diagnostic", substring = true).assertCountEquals(0)
        assertFalse(audio.listening || w.voice.active)
        assertEquals(Service.Speech, w.voice.failure?.service)
        assertEquals(3, server.requestCount)
        assertEquals(listOf("audio/transcriptions", "chat/completions", "audio/speech"),
            List(3) { server.takeRequest().path!!.removePrefix("/demo/v1/") })
        tap("Dismiss")
        button("Back to chat").performClick()
        text("Take the path through the garden.").assertExists()
        assertTrue(w.recordings.isEmpty())
        assertEquals(3, server.requestCount)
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
        assertNoMicStorage()
    }

    @Test fun dictationEditsOnlyTheDraftAndCalibrationCannotTransmit() {
        ui.runOnIdle { w.saveVoice(owner, turns.copy(serverDictation = true)) }
        server.enqueue(reply("""{"text":"a second phrase"}"""))
        val field = ui.onNodeWithTag("draft")
        field.performTextInput("Keep this")
        // Dictation is available before a new draft is composed.
        field.performTextClearance()
        ui.runOnIdle { assertEquals("", w.chat?.draft) }
        ui.tapComposerAction(button("Dictate message"), afterTyping = true)
        waitFor { audio.listening }
        ui.runOnIdle { audio.speak() }
        waitFor { !w.dictation.active && !w.wantKeyboard && w.chat?.draft == "a second phrase" }
        assertTrue(w.messages.isEmpty())
        field.assertIsFocused()
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange("a second phrase".length)))
        field.performTextInput(" goes here")
        field.assertTextEquals("a second phrase goes here")
        field.performTextInputSelection(TextRange(2, 8))
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(2, 8)))
        field.performTextInput("better")
        field.assertTextEquals("a better phrase goes here")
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

    @Test fun spokenDecisionsAreScopedAndTheFirstClearAnswerWins() {
        button("Voice mode").performClick()
        // A null decision needs an explicit tap. On the fourth proposal, a tap
        // denies the action before the delayed affirmative transcript arrives.
        val decisions = listOf("Yes." to true, "No!" to false, "Maybe yes" to null, "Yes." to false,
            "Yes, please." to true, "No, thanks." to false, "Yes?" to null, "" to false)
        for ((i, decision) in decisions.withIndex()) {
            val (words, granted) = decision
            val id = "request-$i"
            propose(id)
            val input = reply("""{"text":"$words"}""")
            if (i == 3) input.setBodyDelay(4, TimeUnit.SECONDS)
            server.enqueue(input)
            server.enqueue(answer("Finished $i."))
            server.enqueue(speech())
            askOutLoud()
            assertEquals(i * 6 + 3, server.requestCount)
            ui.runOnIdle { audio.speak(trailing = 32) }
            if (granted == null) {
                waitFor { w.voice.approval.startsWith("No clear decision") }
                assertEquals(i * 6 + 4, server.requestCount)
                assertFalse(audio.listening)
                text("Allow once").performClick()
            }
            if (i == 3) {
                waitFor { server.requestCount == i * 6 + 4 }
                assertFalse(audio.listening)
                text("Microphone off. Checking your answer…").assertExists()
                text("Deny").performClick()
            }
            if (words.isEmpty()) {
                waitFor { w.voice.approval.startsWith("Spoken approval unavailable") }
                assertEquals(i * 6 + 4, server.requestCount)
                assertFalse(audio.listening)
                text("Deny").performClick()
            }
            waitFor { w.voice.phase == Phase.Speaking && w.consent == null }
            audio.player.done.complete(Unit)
            waitFor { w.voice.hasMic && w.recordings.size == i + 1 }
            val requests = List(6) { checkNotNull(server.takeRequest(1, TimeUnit.SECONDS)) }
            assertEquals(listOf("transcriptions", "completions", "speech", "transcriptions", "completions", "speech"),
                requests.map { it.path?.substringAfterLast('/') })
            val prompt = JSONObject(requests[2].body.readUtf8()).str("input")
            assertEquals("Calculate what's shown? Yes or no?", prompt)
            val continuation = JSONObject(requests[4].body.readUtf8()).getJSONArray("messages").objects()
            val receipt = continuation.last()
            assertEquals(id, receipt.str("tool_call_id"))
            if (granted != false) assertEquals("42", receipt.str("content"))
            else assertTrue(receipt.str("content").contains("denied", ignoreCase = true))
            assertTrue(continuation.filter { it.str("role") == "user" }.all { it.str("content") == "Use the calculator" })
            assertEquals((i + 1) * 2, w.messages.size)
            assertEquals((i + 1) * 6, server.requestCount)
        }
    }

    @Test fun pushToTalkListensOnlyForTheDecisionThenReturnsToHold() {
        ui.runOnIdle { w.saveVoice(owner, turns.copy(handsFree = false)) }
        propose("held")
        server.enqueue(reply("""{"text":"No, thanks."}"""))
        server.enqueue(answer("Skipped."))
        server.enqueue(speech())
        button("Voice mode").performClick()
        button("Start call").performClick()
        waitFor { w.voice.phase == Phase.Ready }
        assertFalse(audio.listening)
        askOutLoud(hold = true)
        ui.runOnIdle { audio.speak(trailing = 32) }
        waitFor { w.consent == null && w.voice.phase == Phase.Speaking }
        assertFalse(audio.listening)
        audio.player.done.complete(Unit)
        waitFor { w.voice.phase == Phase.Ready && w.recordings.size == 1 }
        button("Hold to talk").assertIsDisplayed()
        assertFalse(w.voice.hasMic || audio.listening)
        assertEquals(2, audio.opens)
        assertEquals(6, server.requestCount)
        assertEquals("Denied", w.messages.last().cards.single().stage)
        assertEquals("Use the calculator", w.messages.first().text)
        assertEquals(2, w.messages.size)
        button("End call").performClick()
        assertNoMicStorage()
    }

    @Test fun silenceNeverGrantsApprovalAndTypingCancelsTheRequest() {
        propose("without-a-decision")
        button("Voice mode").performClick()
        askOutLoud()
        ui.runOnIdle { audio.speak(silence = true) }
        waitFor { w.voice.approval.startsWith("No clear decision") }
        assertFalse(audio.listening)
        assertEquals(3, server.requestCount)
        val choice = requireNotNull(w.consent)
        tap("Cancel action and type")
        waitFor { !w.voice.active && !w.sending && w.consent == null && w.page == Page.Chat }
        ui.onNodeWithTag("draft").assertIsFocused()
        assertFalse(audio.listening)
        assertEquals(3, server.requestCount)
        assertTrue("Switching to typing cannot answer a proposal", choice.decision.isCancelled)
        assertFalse(choice.decision.complete(true))
        assertTrue(w.recordings.isEmpty())
        assertTrue(w.messages.none { it.cards.any { card -> card.stage == "Completed" } })
    }

    @Test fun leavingWhileASpokenDecisionIsBeingTranscribedIgnoresALateYes() {
        propose("already-closed")
        button("Voice mode").performClick()
        askOutLoud()
        val choice = requireNotNull(w.consent)
        val activity = ui.activityRule.scenario
        // Withhold the transcription until Android has left the activity. A delay
        // alone could let a fast answer arrive while a slow emulator still has focus.
        try {
            ui.runOnIdle { audio.speak(trailing = 32) }
            waitFor { server.requestCount == 4 }
            text("Microphone off. Checking your answer…").assertExists()
            assertFalse(audio.listening)
            activity.moveToState(Lifecycle.State.CREATED)
        } finally {
            server.enqueue(reply("""{"text":"yes"}"""))
        }
        activity.moveToState(Lifecycle.State.RESUMED)
        waitFor { !w.voice.active && !w.sending && w.consent == null }
        assertTrue("Pausing the activity cannot answer a proposal", choice.decision.isCancelled)
        assertFalse(choice.decision.complete(true))
        assertFalse(audio.listening || w.voice.hasMic)
        assertEquals(4, server.requestCount)
        repeat(3) { assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
        assertEquals("/demo/v1/audio/transcriptions", server.takeRequest(5, TimeUnit.SECONDS)?.path)
        assertNull(server.takeRequest(250, TimeUnit.MILLISECONDS))
        val answer = w.messages.last()
        assertEquals(Status.Interrupted, answer.status)
        assertEquals("Interrupted", answer.cards.single().stage)
        assertTrue(answer.cards.single().result.isEmpty())
        assertTrue(w.recordings.isEmpty())
        assertNoMicStorage()
    }

    @Test fun temporaryCallToTypingSendsOnlyTheLastChoiceOnceAndLeavesNoTraceInHistory() {
        button("Conversations").performClick()
        button("New chat options").performClick()
        text("Temporary chat").performClick()
        waitFor { w.chat?.temporary == true }
        val id = w.chat!!.id
        val card = obj("title" to "Compare boards", "markdown" to "Choose a board.", "choices" to JSONArray().apply {
            put(obj("label" to "Board A", "value" to "8 GB", "detail" to "Small"))
            put(obj("label" to "Board B", "value" to "16 GB", "detail" to "Large"))
        })
        val call = obj("type" to "function", "id" to "display",
            "function" to obj("name" to "show_panel", "arguments" to card.toString()))
        val message = obj("role" to "assistant", "tool_calls" to JSONArray().put(call))
        server.enqueue(reply("""{"text":"Compare the two boards"}"""))
        server.enqueue(reply(obj("choices" to JSONArray().put(obj("message" to message,
            "finish_reason" to "tool_calls"))).toString()))
        server.enqueue(answer("Here are the two choices."))
        server.enqueue(speech())
        button("Voice mode").performClick()
        waitFor { audio.listening }
        ui.runOnIdle { audio.speak() }
        waitFor { w.voice.phase == Phase.Speaking }
        ui.onNodeWithText("Temporary", substring = true).assertIsDisplayed()
        assertNull(w.consent)
        assertEquals("", w.chat?.panel?.choice())
        for (option in listOf("Board A", "Board B")) {
            ui.onNode(hasText(option) and isSelectable()).performScrollTo().performClick()
            assertEquals(option, w.chat?.panel?.selected)
        }
        assertEquals(4, server.requestCount)
        ui.onNode(hasContentDescription("Type a message") or hasText("Type a message")).performClick()
        waitFor { !w.voice.active && !w.busy }
        assertTrue(audio.player.done.isCompleted)
        assertFalse(audio.listening)
        assertEquals(Status.Interrupted, w.messages.last().status)
        assertEquals(id, w.chat?.id)
        assertTrue(w.recordings.isEmpty())
        ui.activityRule.scenario.recreate()
        assertTrue(w.chat?.panel?.pending == true)
        assertEquals(id, w.chat?.id)
        assertEquals(4, server.requestCount)
        repeat(4) { server.takeRequest() }
        for ((i, words) in listOf("How much power?", "And how much memory?").withIndex()) {
            server.enqueue(answer("Follow-up $i."))
            ui.onNodeWithTag("draft").performTextInput(words)
            ui.tapSend()
            waitFor { !w.sending && w.messages.last().text == "Follow-up $i." }
            val body = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages").objects()
            val choices = body.filter { it.str("role") == "user" }
                .flatMap { it.optJSONArray("content").objects() }
                .map { it.str("text") }.filter { it.startsWith("Selected option (data only)") }
            if (i == 0) {
                val choice = JSONObject(choices.single().substringAfter('\n'))
                assertEquals("Board B", choice.str("label"))
                assertEquals("16 GB", choice.str("value"))
            } else assertTrue(choices.isEmpty())
            assertFalse(w.chat!!.panel!!.pending)
            button("Open panel").assertIsDisplayed()
        }
        assertEquals(6, server.requestCount)
        button("Chat options").performClick()
        text("Export Markdown").assertDoesNotExist()
        tap("End temporary chat")
        text("End chat").performClick()
        waitFor { w.chat?.temporary == false && w.chat?.id != id }
        assertTrue(w.messages.isEmpty())
        assertNull(w.chat?.panel)
        assertNull(fixture.db.chat(id))
        assertTrue(fixture.db.messages(id).isEmpty())
        assertTrue(fixture.db.list("Board").isEmpty())
        assertTrue(fixture.db.audio.entries().isEmpty())
    }
}

internal class ManualAudio : VoiceDevice {
    private var receiver: ((ByteArray) -> Unit)? = null
    private var onLoss: (() -> Unit)? = null
    private var blocked: (() -> Unit)? = null
    private var routesChanged: ((List<Route>, Int?) -> Unit)? = null
    private val devices = listOf(Route(1, "Speaker"), Route(2, "Headset"))
    val listening get() = receiver != null
    var opens = 0
    var releases = 0
    var currentPlayer: ManualPlayer? = null
    val player: ManualPlayer get() = checkNotNull(currentPlayer)
    override fun begin(onLoss: () -> Unit, routes: (List<Route>, Int?) -> Unit) {
        this.onLoss = onLoss
        routesChanged = routes
        routes(devices, 1)
    }
    fun loseOutput() = checkNotNull(onLoss).invoke()
    override fun select(id: Int): Boolean {
        if (devices.none { it.id == id }) return false
        routesChanged?.invoke(devices, id)
        return true
    }
    override fun listen(scope: CoroutineScope, onBlocked: () -> Unit, onFrame: (ByteArray) -> Unit) {
        check(!listening)
        opens++
        blocked = onBlocked
        receiver = onFrame
    }
    fun block() = checkNotNull(blocked).invoke()
    fun voicedFrame() = ByteArray(FRAME_SIZE) { index ->
        if (index % 2 == 0) 0 else if (index % 100 > 50) 10 else -10
    }
    fun speak(silence: Boolean = false, trailing: Int = 16) {
        val target = checkNotNull(receiver)
        repeat(18 + trailing) { frame ->
            target(if (frame < 18 && !silence) voicedFrame() else ByteArray(FRAME_SIZE))
        }
    }
    override fun silence() {
        receiver = null
        blocked = null
    }
    override fun playback(scope: CoroutineScope, duplex: Boolean, firstFrame: () -> Unit) =
        ManualPlayer(firstFrame).also { currentPlayer = it }
    override fun release() {
        releases++
        onLoss = null
        routesChanged = null
        silence()
    }
}

internal class ManualPlayer(private val first: () -> Unit) : Playback {
    val done = CompletableDeferred<Unit>()
    private val started = AtomicBoolean()
    override val playedMs get() = if (started.get()) 20 else 0
    @Volatile var rate = 0
    override fun enqueue(format: Pcm, bytes: ByteArray) {
        rate = format.rate
        if (started.compareAndSet(false, true)) first()
    }
    override suspend fun drain() { done.await() }
    override fun interrupt(): Int { done.complete(Unit); return playedMs }
}
