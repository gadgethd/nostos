package dev.nostos.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.*
import dev.nostos.core.Profile
import dev.nostos.core.VoiceSettings
import dev.nostos.net.*
import kotlinx.coroutines.*
import okio.Buffer

/** One foreground capture, isolated from the conversation and conversational VAD. */
class Dictation(
    private val context: Context,
    private val owner: CoroutineScope,
    private val transport: Transport,
    private val input: () -> VoiceDevice = { AudioDevice(context) },
    private val result: (String, String) -> Unit,
) {
    var active by mutableStateOf(false)
        private set
    var label by mutableStateOf("")
        private set
    var level by mutableFloatStateOf(0f)
        private set
    var error by mutableStateOf("")
        private set
    private var generation = 0
    private var recognizer: SpeechRecognizer? = null
    private var device: VoiceDevice? = null
    private var job: Job? = null
    private var stopSignal: CompletableDeferred<Unit>? = null

    fun dismissError() { error = "" }
    fun finish() {
        stopSignal?.complete(Unit)
        runCatching { recognizer?.stopListening() }
    }
    fun cancel() {
        ++generation
        job?.cancel()
        job = null
        stopSignal = null
        recognizer?.let { runCatching { it.cancel() }; it.destroy() }
        recognizer = null
        device?.release()
        device = null
        active = false
        level = 0f
        label = ""
    }
    private fun fail(id: Int, message: String) {
        if (generation != id) return
        cancel()
        error = message
    }
    private fun accept(id: Int, chat: String, words: String) {
        if (generation != id) return
        cancel()
        if (words.isNotBlank()) result(chat, words.trim()) else error = "No speech recognized. Try dictating again."
    }
    fun start(chat: String, voice: VoiceSettings, server: Profile?, localTest: Boolean = false) {
        cancel()
        error = ""
        val id = generation
        active = true
        if (!localTest && !voice.serverDictation) {
            try { onDevice(id, chat) } catch (_: Exception) {
                fail(id, "On-device recognition couldn’t start. Check the installed language and microphone access.")
            }
            return
        }
        if (!localTest && server == null) {
            fail(id, "Select a transcription service under Voice & dictation.")
            return
        }
        val stop = CompletableDeferred<Unit>()
        stopSignal = stop
        val mic = input()
        device = mic
        val samples = Buffer()
        val gate = VoiceGate(voice.vadThreshold, voice.pauseMs)
        job = owner.launch {
            try {
                mic.begin({ fail(id, "Recording stopped because audio focus changed.") }) { _, _ -> }
                var heard = false
                var autoStopped = false
                coroutineScope {
                    val capture = this
                    try {
                        mic.listen(capture, onBlocked = { fail(id, MIC_BLOCKED) }) { frame ->
                            capture.launch(Dispatchers.Main.immediate) {
                                if (generation != id || stop.isCompleted) return@launch
                                val volume = Wave.rms(frame)
                                if (!localTest && samples.size < 30 * RATE * 2) samples.write(frame)
                                level = (volume / 5000f).coerceIn(0f, 1f)
                                when (gate.accept(volume)) {
                                    VoiceGate.Edge.Start -> { heard = true; label = "Hearing you" }
                                    VoiceGate.Edge.End -> { autoStopped = true; stop.complete(Unit) }
                                    else -> Unit
                                }
                            }
                        }
                        label = if (localTest) "Listening on this phone" else "Dictating"
                        withTimeoutOrNull(30_000) { stop.await() }
                    } finally {
                        stop.complete(Unit)
                        mic.silence()
                        if (device === mic) {
                            mic.release()
                            device = null
                            stopSignal = null
                        }
                    }
                }
                ensureActive()
                if (!heard) {
                    fail(id, "No speech detected. Try again or adjust speech sensitivity.")
                } else if (localTest) {
                    this@Dictation.cancel()
                    label = if (autoStopped) "Speech detected · stopped after ${voice.pauseMs} ms of quiet" else "Speech detected · test ended"
                } else {
                    label = "Transcribing"
                    val bytes = samples.readByteArray()
                    try {
                        val text = withContext(Dispatchers.IO) {
                            Speech(transport).transcribe(requireNotNull(server), voice.sttModel, bytes, voice.chatAudio)
                        }
                        accept(id, chat, text)
                    } finally { bytes.fill(0) }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { fail(id, failure(e)) }
            finally { samples.clear() }
        }
    }

    private fun onDevice(id: Int, chat: String) {
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            fail(id, "This phone has no on-device recognizer. Install an offline language engine or select your transcription server in Voice & dictation.")
            return
        }
        val speech = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        recognizer = speech
        label = "Starting dictation"
        speech.setRecognitionListener(object : RecognitionListener {
            private fun state(text: String) { if (id == generation) label = text }
            override fun onReadyForSpeech(params: Bundle?) = state("Dictating on device")
            override fun onBeginningOfSpeech() = state("Hearing you")
            override fun onEndOfSpeech() = state("Transcribing on device")
            override fun onRmsChanged(rmsdB: Float) {
                if (generation == id && rmsdB.isFinite()) level = (rmsdB / 12f).coerceIn(0f, 1f)
            }
            override fun onError(error: Int) = fail(id, when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Allow microphone access to dictate."
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I didn’t catch that. Try again."
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                    "This language isn’t available offline. Install it or choose your transcription server in Voice & dictation."
                else -> "On-device recognition stopped. Check the offline speech engine. Nothing was sent."
            })
            override fun onResults(results: Bundle?) = accept(id, chat,
                results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty())
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {}
        })
        speech.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true))
        job = owner.launch {
            delay(35_000)
            fail(id, "Dictation timed out. Nothing was sent.")
        }
    }
}
