package dev.nostos.voice

import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.tools.ToolKit
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okio.Buffer
import org.json.JSONObject

enum class Phase(val label: String) {
    Idle("Ready to talk"), Connecting("Connecting"), Ready("Hold to speak"),
    Listening("Listening"), Capturing("Hearing you"), Transcribing("Transcribing"), Reviewing("Review transcript"),
    Thinking("Thinking"), Rendering("Preparing audio"), Speaking("Speaking"),
    Tool("Using a tool"), Disconnected("Disconnected"), Ended("Call ended")
}
data class VoiceUi(
    val active: Boolean = false, val phase: Phase = Phase.Idle, val muted: Boolean = false,
    val handsFree: Boolean = false, val level: Float = 0f, val routes: List<Route> = emptyList(),
    val selectedRoute: Int? = null, val note: String = "", val firstAudioMs: Long? = null,
    val turns: Int = 0, val turnId: String = "", val hasMic: Boolean = false, val reviewText: String = "",
    val prewarm: String = "", val needsMicrophonePermission: Boolean = false,
) {
    val canInterrupt get() = phase in listOf(Phase.Transcribing, Phase.Thinking, Phase.Rendering, Phase.Speaking, Phase.Tool)
}
data class VoiceConfig(
    val settings: VoiceSettings, val chat: Chat, val profile: Profile,
    val stt: Profile? = null, val tts: Profile? = null
)

/** A voice session owns the entire audio lifetime. Only text and tool records cross this port. */
interface VoiceJournal {
    fun write(message: Message)
    suspend fun generate(text: String): Message
    fun used(server: Profile, service: Service, model: String, voice: String = "") {}
}

/** Public entry points and message reduction run on the caller's main dispatcher. */
class VoiceSession(
    parent: CoroutineScope,
    private val config: VoiceConfig,
    private val device: VoiceDevice,
    private val transport: Transport,
    private val tools: ToolKit,
    private val journal: VoiceJournal,
    private val onState: (VoiceUi) -> Unit,
) {
    private val settings get() = config.settings
    private val rtMode = settings.mode == VoiceMode.Realtime
    private var state = VoiceUi(handsFree = settings.handsFree)
    private val lifetime = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + lifetime + CoroutineExceptionHandler { _, error ->
        if (lifetime.isActive) parent.launch { disconnect(error) }
    })
    private val speech = Speech(transport)
    private val gate = VoiceGate(settings.vadThreshold)
    private val preroll = ArrayDeque<ByteArray>()
    private var recording = Buffer()
    private var frameCount = 0
    private var levelClock = 0
    private var capture = false
    private var micGeneration = 0
    private val frames = Channel<Pair<Int, ByteArray>>(80)
    private var warming: Job? = null
    private var working: Job? = null
    private var playback: Playback? = null
    private var output: Message? = null
    private var turnStart = 0L
    private var activeTurn = ""
    private var turnVersion = 0
    private var watchdog: Job? = null
    private var review: CompletableDeferred<String?>? = null

    private var wire: Realtime? = null
    private var connected = false
    private var calls = RealtimeCalls()
    private val seenCalls = mutableSetOf<String>()
    private var round = 0
    private var turnCalls = 0
    private var wantsResponse = false
    private var generating = false
    private var responseId = ""
    private var itemId = ""
    private var contentIndex = 0
    private var truncating = ""
    private var lastSpeech = ""
    private val pendingUsers = ArrayDeque<Message>()
    private val transcripts = mutableMapOf<String, Message>()

    private fun emit(next: VoiceUi) {
        state = next
        onState(next)
    }
    private fun phase(p: Phase, note: String = "") = emit(state.copy(phase = p, note = note))
    private fun safely(block: () -> Unit) {
        if (!lifetime.isActive) return
        try { block() } catch (e: Exception) { disconnect(e) }
    }

    fun start() = safely {
        check(!state.active)
        emit(VoiceUi(active = true, phase = Phase.Connecting, handsFree = settings.handsFree))
        device.begin({ end("Audio focus lost. Start a new call to resume.") }) { routes, selected ->
            if (state.active) emit(state.copy(routes = routes, selectedRoute = selected))
        }
        scope.launch {
            for ((generation, frame) in frames) if (generation == micGeneration && state.hasMic && !state.muted) accept(frame)
        }
        if (rtMode) {
            val realtime = Realtime(transport)
            wire = realtime
            scope.launch {
                realtime.connect(config.profile, settings, config.chat.controls.instructions, tools.specs)
                connected = true
                ready()
                while (isActive) receive(realtime.next())
            }
        } else {
            requireSafe(config.stt != null && config.tts != null, "Select transcription and speech endpoints.")
            connected = true
            ready()
            startPrewarm()
        }
    }

    /** One attempt per call, separate from the recording and the real turn. */
    private fun startPrewarm() {
        val chat = config.chat
        if (!state.active || config.profile.id != chat.profileId || !settings.prewarms(chat)) return
        emit(state.copy(prewarm = "Pre-warming chat model…"))
        warming = scope.launch {
            val started = System.nanoTime()
            val answered = try {
                withTimeoutOrNull(30_000) {
                    withContext(Dispatchers.IO) { transport.prewarm(config.profile, chat.model) }
                    true
                } == true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            ensureActive()
            val elapsed = (System.nanoTime() - started) / 1_000_000
            emit(state.copy(prewarm = if (answered) "Pre-warm reply · $elapsed ms" else "Pre-warm unavailable"))
        }
    }

    private fun stopPrewarm() {
        warming?.cancel()
        warming = null
        if (state.prewarm.isNotEmpty()) emit(state.copy(prewarm = ""))
    }

    private fun ready(note: String = "") {
        if (!state.active) return
        watchdog?.cancel()
        val hands = state.handsFree && !state.muted
        phase(if (hands) Phase.Listening else Phase.Ready, note)
        if (hands) microphone(true) else microphone(false)
    }

    private fun microphone(on: Boolean) {
        if (state.hasMic == on) return
        val generation = ++micGeneration
        if (on) {
            device.listen(scope) { bytes ->
                if (frames.trySend(generation to bytes).isFailure && lifetime.isActive) throw Problem("Microphone buffer overflow.")
            }
        } else {
            device.silence()
            preroll.clear()
            gate.reset()
        }
        emit(state.copy(hasMic = on, level = 0f))
    }

    fun selectRoute(id: Int) = safely {
        if (!state.active || !device.select(id)) emit(state.copy(note = "Route unavailable. Check the connected device."))
    }
    fun mute() = safely {
        if (!state.active || review != null) return@safely
        emit(state.copy(muted = !state.muted))
        if (state.muted) {
            discard()
            microphone(false)
            if (connected && !state.canInterrupt) ready()
        } else if (state.handsFree && connected) {
            if (!state.canInterrupt) ready() else if (settings.voiceInterruptions) microphone(true)
        }
    }
    fun push() = safely {
        if (!connected || state.muted || state.handsFree || capture || review != null) return@safely
        if (state.canInterrupt) interruptCurrent()
        if (!state.active) return@safely
        microphone(true)
        beginCapture()
    }
    fun releasePush() = safely {
        if (capture && !state.handsFree) finishCapture()
    }
    fun cancelPush() = safely {
        if (capture && !state.handsFree) {
            discard()
            ready("Recording cancelled.")
        }
    }
    fun reviewTranscript(value: String?) {
        if (value == null || value.isNotBlank() && value.length <= 16_000) review?.complete(value?.trim())
    }

    /** Pause local VAD and clear pre-roll while the user checks an uncertain transcript. */
    private suspend fun reviewed(text: String): String? {
        if (!settings.reviewTranscript) return text
        microphone(false)
        val answer = CompletableDeferred<String?>()
        review = answer
        emit(state.copy(phase = Phase.Reviewing, reviewText = text))
        return try { answer.await() } finally {
            review = null
            if (state.active) emit(state.copy(reviewText = ""))
        }
    }

    fun interrupt() = safely {
        if (state.canInterrupt) {
            interruptCurrent()
            ready("Interrupted.")
        }
    }

    private fun beginCapture() {
        capture = true
        frameCount = 0
        recording = Buffer()
        phase(Phase.Capturing)
        while (preroll.isNotEmpty()) append(preroll.removeFirst())
    }

    private fun accept(frame: ByteArray) {
        val rms = Wave.rms(frame)
        if (++levelClock % 3 == 0) emit(state.copy(level = (rms / 5000f).coerceIn(0f, 1f)))
        if (!state.handsFree) {
            if (capture) append(frame)
        } else {
            val edge = gate.accept(rms)
            if (!capture) {
                preroll.addLast(frame)
                while (preroll.size > 14) preroll.removeFirst()
                if (edge == VoiceGate.Edge.Start) {
                    if (state.canInterrupt) interruptCurrent()
                    if (state.active) beginCapture()
                }
            } else {
                append(frame)
                if (edge == VoiceGate.Edge.End) finishCapture()
            }
        }
        if (capture && frameCount * FRAME_MS >= MAX_TURN_MS) {
            discard()
            ready("Turn reached 30 seconds. Audio discarded. Try a shorter turn.")
        }
    }
    private fun append(frame: ByteArray) {
        frameCount++
        if (rtMode) requireNotNull(wire).append(frame) else recording.write(frame)
    }
    private fun discard() {
        stopPrewarm()
        if (capture && rtMode) wire?.discard()
        capture = false
        recording.clear()
        preroll.clear()
        gate.reset()
    }
    // Label the request that actually failed. A later UI phase may already be visible.
    private suspend fun <T> voiceRequest(stage: String, request: suspend () -> T): T = try {
        request()
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        throw Problem("$stage failed. ${failure(e)}")
    }

    private fun finishCapture() {
        // Pause capture before committing the turn. ready() reopens it after playback drains.
        if (!state.handsFree || !settings.voiceInterruptions) microphone(false)
        if (frameCount < 13) {
            discard()
            ready("Hold a little longer to speak.")
            return
        }
        capture = false
        turnStart = System.nanoTime()
        activeTurn = uid()
        lastSpeech = ""
        val version = ++turnVersion
        emit(state.copy(turns = state.turns + 1, turnId = activeTurn, firstAudioMs = null, level = 0f))
        if (rtMode) {
            requireSafe(truncating.isEmpty(), "Server did not confirm the interruption. Start a fresh session.")
            round = 0
            turnCalls = 0
            calls = RealtimeCalls()
            val user = Message(role = Role.User, voice = true, text = "Voice message", turnId = activeTurn,
                note = "Audio was not saved.")
            requireSafe(pendingUsers.size < 16, "Server is not confirming voice turns.")
            pendingUsers.add(user)
            journal.write(user)
            output = Message(role = Role.Assistant, status = Status.Writing, voice = true, turnId = activeTurn)
            journal.write(requireNotNull(output))
            wantsResponse = true
            responseId = ""
            itemId = ""
            requireNotNull(wire).commit()
            phase(Phase.Thinking)
            timeout()
        } else {
            val samples = recording.readByteArray()
            phase(Phase.Transcribing)
            working = scope.launch {
                val text = try {
                    voiceRequest(if (settings.chatAudio) "Chat audio transcription" else "Transcription") {
                        withContext(Dispatchers.IO) {
                            speech.transcribe(requireNotNull(config.stt), settings.sttModel, samples, settings.chatAudio)
                        }
                    }
                } finally { samples.fill(0) }
                ensureActive()
                journal.used(requireNotNull(config.stt), if (settings.chatAudio) Service.ChatAudio else Service.Transcription, settings.sttModel)
                val confirmed = reviewed(text)
                ensureActive()
                stopPrewarm()
                if (confirmed == null) {
                    ready("Transcript discarded. Your words were not sent to chat.")
                    return@launch
                }
                if (state.handsFree && settings.voiceInterruptions && !state.muted) microphone(true)
                phase(Phase.Thinking)
                val reply = voiceRequest("Chat reply") { journal.generate(confirmed) }
                ensureActive()
                output = reply
                phase(Phase.Rendering)
                val player = newPlayback(version)
                voiceRequest("Speech synthesis") {
                    withContext(Dispatchers.IO) {
                        speech.synthesize(requireNotNull(config.tts), settings, speakable(reply.text)) { format, bytes ->
                            player.enqueue(format, bytes)
                        }
                    }
                }
                player.drain()
                if (version == turnVersion) complete()
            }
        }
    }

    private fun newPlayback(version: Int): Playback = device.playback(scope) {
        scope.launch {
            if (turnVersion == version && output != null) emit(state.copy(phase = Phase.Speaking,
                firstAudioMs = (System.nanoTime() - turnStart) / 1_000_000))
        }
    }.also { playback = it }

    private fun complete() {
        if (rtMode) journal.used(config.profile, Service.Realtime, settings.realtimeModel, settings.realtimeVoice)
        else journal.used(requireNotNull(config.tts), Service.Speech, settings.ttsModel, settings.ttsVoice)
        output?.let { m -> journal.write(m.copy(status = Status.Complete,
            note = if (m.text.isBlank()) "Spoken reply · no transcript provided" else "")) }
        output = null
        itemId = ""
        playback = null
        ready()
    }

    private fun markInterrupted() {
        output?.let {
            journal.write(it.copy(status = Status.Interrupted, note = "Audio interrupted. The full reply may not have played.",
                cards = it.cards.map { c -> if (c.result.isEmpty() && !c.server) c.copy(stage = "Interrupted") else c }))
        }
        output = null
    }

    private fun interruptCurrent() {
        stopPrewarm()
        ++turnVersion
        watchdog?.cancel()
        working?.cancel()
        val heard = playback?.interrupt() ?: 0
        playback = null
        if (rtMode) {
            if (state.phase == Phase.Tool) {
                end("Tool interrupted. Start a new session to avoid repeating it.")
                return
            }
            truncating = itemId
            wire?.interrupt(generating || wantsResponse, itemId, contentIndex, heard)
            wantsResponse = false
            generating = false
            itemId = ""
            responseId = ""
        }
        markInterrupted()
    }
    private fun timeout() {
        watchdog?.cancel()
        watchdog = scope.launch {
            delay(90_000)
            disconnect(Problem("Realtime response timed out. No turn was replayed."))
        }
    }

    private fun save(next: Message) {
        requireSafe(next.text.length <= 100_000, "Voice transcript too long.")
        output = next
        journal.write(next)
    }

    private fun receive(j: JSONObject) {
        val type = j.str("type")
        when (type) {
            "input_audio_buffer.committed" -> {
                if (pendingUsers.isNotEmpty()) {
                    if (transcripts.size >= 64) transcripts.remove(transcripts.keys.first())
                    transcripts[j.str("item_id")] = pendingUsers.removeFirst()
                }
                return
            }
            "conversation.item.input_audio_transcription.delta",
            "conversation.item.input_audio_transcription.completed" -> {
                val id = j.str("item_id")
                val original = transcripts[id] ?: return
                val text = j.str("transcript").ifBlank {
                    (if (original.note.isNotEmpty()) "" else original.text) + j.str("delta")
                }
                if (text.isNotBlank() && text.length <= 32_000) {
                    val updated = original.copy(text = text, note = "")
                    transcripts[id] = updated
                    journal.write(updated)
                }
                if (type.endsWith("completed")) transcripts.remove(id)
                return
            }
            "conversation.item.truncated" -> {
                if (j.str("item_id") == truncating) truncating = ""
                return
            }
            "response.created" -> {
                if (!wantsResponse) return
                responseId = j.getJSONObject("response").getString("id")
                wantsResponse = false
                generating = true
                return
            }
        }
        val m = output ?: return
        if (!generating) return
        val id = j.str("response_id", j.optJSONObject("response")?.str("id").orEmpty())
        if (id != responseId) return
        timeout()
        when (type) {
            "response.output_audio.delta" -> {
                itemId = j.getString("item_id")
                contentIndex = j.optInt("content_index")
                val player = playback ?: newPlayback(turnVersion)
                val bytes = Base64.getDecoder().decode(j.getString("delta"))
                requireSafe(bytes.isNotEmpty(), "Empty Realtime audio packet.")
                player.enqueue(Pcm(), bytes)
            }
            "response.output_audio_transcript.delta", "response.output_text.delta" -> {
                lastSpeech += j.str("delta")
                save(m.copy(text = lastSpeech, status = Status.Playing))
            }
            "response.output_audio_transcript.done" -> {
                lastSpeech = j.str("transcript", lastSpeech)
                save(m.copy(text = lastSpeech, status = Status.Playing))
            }
            "response.done" -> {
                generating = false
                val r = j.getJSONObject("response")
                requireSafe(r.str("status") == "completed", "Realtime reply incomplete. Start a fresh session.")
                val usage = r.optJSONObject("usage")?.let(Usage::fromApi) ?: Usage()
                save(m.copy(usage = m.usage + usage))
                val actions = calls.finish(r)
                val version = turnVersion
                if (actions.isNotEmpty()) {
                    turnCalls += actions.size
                    requireSafe(++round <= 4 && turnCalls <= 8 && actions.all { seenCalls.add(it.id) },
                        "Repeated or excessive Realtime tool call blocked.")
                    phase(Phase.Tool)
                    watchdog?.cancel()
                    working = scope.launch {
                        for (action in actions) {
                            val prev = requireNotNull(output)
                            val card = ToolCard(action.id, action.name, action.arguments, round = round)
                            save(prev.copy(cards = prev.cards + card))
                            val result = withContext(Dispatchers.IO) { tools.execute(activeTurn, card) }
                            ensureActive()
                            save(prev.copy(cards = prev.cards + result))
                            requireNotNull(wire).toolResult(result)
                        }
                        wantsResponse = true
                        requireNotNull(wire).requestResponse()
                        phase(Phase.Thinking)
                        timeout()
                    }
                } else {
                    val player = playback ?: throw Problem("Realtime returned no audio. Check server support.")
                    working = scope.launch {
                        player.drain()
                        if (version == turnVersion) complete()
                    }
                }
            }
            else -> calls.event(j)
        }
    }

    private fun disconnect(error: Throwable) {
        if (!lifetime.isActive) return
        end(failure(error), disconnected = true)
    }
    fun end(note: String = "", disconnected: Boolean = false) {
        if (!lifetime.isActive) return
        ++turnVersion
        lifetime.cancel()
        frames.cancel()
        wire?.close()
        wire = null
        connected = false
        playback?.interrupt()
        playback = null
        device.release()
        recording.clear()
        preroll.clear()
        markInterrupted()
        emit(state.copy(active = false, hasMic = false, muted = false, level = 0f, reviewText = "", prewarm = "",
            phase = if (disconnected) Phase.Disconnected else Phase.Ended, note = note))
    }
}
