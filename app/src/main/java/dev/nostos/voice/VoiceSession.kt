package dev.nostos.voice

import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.tools.ToolKit
import dev.nostos.tools.SearchOutage
import dev.nostos.tools.Approval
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
    val failure: CallFailure? = null, val playbackLevel: Float = 0f,
    val approval: String = "",
) {
    val canInterrupt get() = phase in listOf(Phase.Transcribing, Phase.Thinking, Phase.Rendering, Phase.Speaking, Phase.Tool)
}
data class VoiceConfig(
    val settings: VoiceSettings, val chat: Chat, val profile: Profile,
    val stt: Profile? = null, val tts: Profile? = null,
    val history: List<Message> = emptyList()
)

/** A voice session owns the entire audio lifetime. Only text and tool records cross this port. */
interface VoiceJournal {
    fun write(message: Message)
    fun pendingChoice(): String = ""
    fun consumeChoice() {}
    fun audio(id: String, format: Pcm, chunks: List<ByteArray>, partial: Boolean) {}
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
    private val gate = VoiceGate(settings.vadThreshold, settings.pauseMs)
    private var warmed = false
    private var capturedSpeech = false
    private var replyAudio: ReplyAudio? = null
    private var approvalFrame: ((ByteArray) -> Unit)? = null
    private var approvalPlayer: Playback? = null
    private var energyJob: Job? = null
    private val preroll = ArrayDeque<ByteArray>()
    private var recording = Buffer()
    private var frameCount = 0
    private var levelClock = 0
    private var capture = false
    private var micGeneration = 0
    private data class MicFrame(val generation: Int, val bytes: ByteArray, val level: Int, val echo: Boolean)
    // AudioRecord can run ahead while Android draws a cold assistant overlay.
    // Bound the queue to four seconds of mono PCM (192 kB) without dropping the first words.
    private val frames = Channel<MicFrame>(4_000 / FRAME_MS)
    private var warming: Job? = null
    private var working: Job? = null
    @Volatile private var playback: Playback? = null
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
    private var budget = ToolBudget()
    private var wantsResponse = false
    private var generating = false
    private var responseId = ""
    private var itemId = ""
    private var contentIndex = 0
    private var truncating = ""
    // Null means no cancellation. An empty ID means response.created is still in flight.
    private var cancelling: String? = null
    private val interruptionPending get() = cancelling != null || truncating.isNotEmpty()
    private var interruptionTimer: Job? = null
    private val cancelOnly = rtMode && config.profile.cancelsWithoutTrim(config.settings)
    private var speechPrefix = ""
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
        device.begin({ end("Audio focus or output lost. Start a new call to resume.") }) { routes, selected ->
            if (state.active) emit(state.copy(routes = routes, selectedRoute = selected))
        }
        scope.launch {
            for (frame in frames) if (frame.generation == micGeneration && state.hasMic && !state.muted) {
                val listener = approvalFrame
                if (listener == null) accept(frame) else listener(frame.bytes)
            }
        }
        if (rtMode) {
            val realtime = Realtime(transport)
            wire = realtime
            scope.launch {
                val request = config.chat.forVoiceRequest(settings)
                realtime.connect(config.profile, settings, request.controls.instructions, tools.specs)
                realtime.restore(config.history)
                connected = true
                ready()
                while (isActive) receive(realtime.next())
            }
        } else {
            requireSafe(config.stt != null && config.tts != null, "Select transcription and speech endpoints.")
            connected = true
            ready()
        }
    }

    /** One attempt per call, separate from the recording and the real turn. */
    private fun startPrewarm() {
        val chat = config.chat
        if (warmed || !state.active || config.profile.id != chat.profileId || !settings.prewarms(chat)) return
        warmed = true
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
        microphone(hands)
        phase(if (hands) Phase.Listening else Phase.Ready, note)
        if (hands) startPrewarm()
    }

    private fun microphone(on: Boolean) {
        if (state.hasMic == on) return
        val generation = ++micGeneration
        if (on) {
            device.listen(scope, onBlocked = {
                if (generation == micGeneration) disconnect(Problem(MIC_BLOCKED, stage = MIC_ACCESS))
            }) { bytes ->
                // Measure against the playback head at capture time, on the recorder's IO
                // worker. A busy UI can consume these frames several hundred ms later.
                val level = Wave.rms(bytes)
                val echo = settings.handsFree && settings.voiceInterruptions &&
                    level > settings.vadThreshold && playback?.isEcho(bytes) == true
                if (frames.trySend(MicFrame(generation, bytes, level, echo)).isFailure && lifetime.isActive)
                    throw Problem("Microphone buffer overflow.")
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
        startPrewarm()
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

    /** Spoken input and touch race to complete the same single-use deferred.
     * Neither the prompt nor its answer is appended to the conversation. */
    suspend fun ask(request: Approval, choice: CompletableDeferred<Boolean>) = coroutineScope {
        val version = turnVersion
        microphone(false)
        val prompt = launch {
            try {
                val speaker = config.tts
                val listener = config.stt
                if (state.muted) {
                    emit(state.copy(approval = "Microphone muted. Choose on screen."))
                    return@launch
                }
                if (speaker == null || listener == null || !settings.hasSpeechModel) {
                    emit(state.copy(approval = "Choose on screen. Spoken decisions need speech and transcription."))
                    return@launch
                }
                emit(state.copy(approval = "After the question, the mic will listen for up to 8 seconds."))
                val player = device.playback(scope) {}
                approvalPlayer = player
                withContext(Dispatchers.IO) {
                    speech.synthesize(speaker, settings, request.prompt(), player::enqueue)
                }
                player.drain()
                ensureActive()
                if (!state.active || state.muted || version != turnVersion || choice.isCompleted) return@launch
                // The approval turn has its own VAD and buffer. It never enters
                // the live socket, the conversational gate or the tool stream.
                val stopped = CompletableDeferred<Unit>()
                val samples = Buffer()
                val approvalGate = VoiceGate(settings.vadThreshold, 560)
                approvalFrame = { frame ->
                    if (samples.size < RATE * 2 * 8) samples.write(frame)
                    if (approvalGate.accept(Wave.rms(frame)) == VoiceGate.Edge.End) stopped.complete(Unit)
                }
                microphone(true)
                emit(state.copy(approval = "Microphone on. Say yes or no."))
                val heard = withTimeoutOrNull(8000) { stopped.await(); true }
                microphone(false)
                approvalFrame = null
                if (heard == true && samples.size >= RATE / 2) {
                    emit(state.copy(approval = "Microphone off. Checking your answer…"))
                    val input = samples.readByteArray()
                    val text = try {
                        withContext(Dispatchers.IO) { speech.transcribe(listener, settings.sttModel, input, settings.chatAudio) }
                    } finally { input.fill(0) }
                    ensureActive()
                    if (state.active && !state.muted && version == turnVersion) {
                        spokenDecision(text)?.let { choice.complete(it) }
                    }
                }
                if (!choice.isCompleted) emit(state.copy(approval = "No clear decision. Choose on screen."))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (state.active) emit(state.copy(approval = "Spoken approval unavailable. Choose on screen."))
            } finally {
                approvalPlayer?.interrupt()
                approvalPlayer = null
                if (approvalFrame != null && state.active) microphone(false)
                approvalFrame = null
            }
        }
        try { choice.await() } finally {
            withContext(NonCancellable) {
                prompt.cancelAndJoin()
                if (state.active && version == turnVersion) {
                    emit(state.copy(approval = ""))
                    if (settings.voiceInterruptions && state.handsFree && !state.muted) microphone(true)
                }
            }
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
        capturedSpeech = false
        frameCount = 0
        recording = Buffer()
        phase(Phase.Capturing)
        while (preroll.isNotEmpty()) append(preroll.removeFirst())
    }

    private fun accept(input: MicFrame) {
        // Only veto high-confidence echo before an optional spoken interruption.
        // Silence in the pre-roll preserves timing without forwarding the echoed reply.
        val echo = !capture && input.echo
        val frame = if (echo) ByteArray(input.bytes.size) else input.bytes
        val rms = if (echo) 0 else input.level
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
        if (!capturedSpeech && Wave.rms(frame) >= 40) capturedSpeech = true
        // Keep the first words of a barge-in local until the previous turn is settled.
        if (rtMode && !interruptionPending) {
            flushHeldAudio()
            requireNotNull(wire).append(frame)
        } else recording.write(frame)
    }
    private fun flushHeldAudio() {
        while (recording.size > 0) requireNotNull(wire).append(recording.readByteArray(minOf(recording.size, 4800L)))
    }
    private fun discard() {
        stopPrewarm()
        if (capture && rtMode && !interruptionPending) wire?.discard()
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
        throw Problem("$stage failed. ${failure(e)}", status = (e as? Problem)?.status, stage = stage)
    }

    private fun finishCapture() {
        // Pause capture before committing the turn. ready() reopens it after playback drains.
        if (!state.handsFree || !settings.voiceInterruptions) microphone(false)
        if (frameCount < 13 || !capturedSpeech) {
            discard()
            ready(if (frameCount < 13) "Hold a little longer to speak." else "No speech detected. Try again.")
            return
        }
        capture = false
        if (rtMode) {
            if (interruptionPending) throw unconfirmedInterruption()
            flushHeldAudio()
        }
        turnStart = System.nanoTime()
        activeTurn = uid()
        speechPrefix = ""
        lastSpeech = ""
        val version = ++turnVersion
        emit(state.copy(turns = state.turns + 1, turnId = activeTurn, firstAudioMs = null, level = 0f))
        if (rtMode) {
            budget = ToolBudget()
            calls = RealtimeCalls()
            val user = Message(role = Role.User, voice = true, text = "Voice message", turnId = activeTurn,
                note = "No transcript available. Microphone audio isn’t saved.")
            requireSafe(pendingUsers.size < 16, "Server is not confirming voice turns.")
            pendingUsers.add(user)
            journal.write(user)
            output = Message(role = Role.Assistant, status = Status.Writing, voice = true, turnId = activeTurn)
            journal.write(requireNotNull(output))
            wantsResponse = true
            responseId = ""
            itemId = ""
            val choice = journal.pendingChoice()
            requireNotNull(wire).commit(choice)
            if (choice.isNotEmpty()) journal.consumeChoice()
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
                val recording = replyAudio
                voiceRequest("Speech synthesis") {
                    withContext(Dispatchers.IO) {
                        speech.synthesize(requireNotNull(config.tts), settings, speakable(reply.text)) { format, bytes ->
                            recording?.append(format, bytes)
                            player.enqueue(format, bytes)
                        }
                    }
                }
                player.drain()
                if (version == turnVersion) complete()
            }
        }
    }

    private fun newPlayback(version: Int): Playback {
        // A single Realtime turn may have spoken segments on either side of a tool.
        if (!config.chat.temporary && replyAudio == null) replyAudio = ReplyAudio()
        val player = device.playback(scope, duplex = state.handsFree && settings.voiceInterruptions) {
            // Record the playback head event here. A busy UI dispatcher may not
            // process it until after the socket has delivered a tool proposal.
            val started = System.nanoTime()
            scope.launch {
                if (turnVersion == version && output != null) {
                    emit(state.copy(phase = if (state.phase == Phase.Tool) Phase.Tool else Phase.Speaking,
                        firstAudioMs = state.firstAudioMs ?: (started - turnStart) / 1_000_000))
                    energyJob?.cancel()
                    energyJob = launch {
                        while (turnVersion == version && output != null && isActive) {
                            emit(state.copy(playbackLevel = playback?.energy ?: 0f))
                            delay(32)
                        }
                    }
                }
            }
        }
        playback = player
        return player
    }

    /** A spoken permission prompt owns a separate player. Never overwrite an undrained reply. */
    private suspend fun finishSegment() {
        val current = playback ?: return
        current.drain()
        currentCoroutineContext().ensureActive()
        playback = null
        itemId = ""
        energyJob?.cancel()
        emit(state.copy(phase = Phase.Tool, playbackLevel = 0f))
    }

    private fun saveAudio(partial: Boolean) {
        val id = output?.id
        replyAudio?.finish { pcm, chunks -> if (id != null) journal.audio(id, pcm, chunks, partial) }
        replyAudio = null
        energyJob?.cancel()
        if (state.playbackLevel != 0f) emit(state.copy(playbackLevel = 0f))
    }

    /** The socket already received the failed tool output. Do not request a speculative
     * answer. A same-profile speech service can say the fixed notice without any query data. */
    private suspend fun searchNotice(message: Message, text: String, version: Int) {
        save(message.copy(text = text, status = Status.Playing))
        val speaker = config.tts
        if (speaker != null && speaker.id == config.profile.id && settings.hasSpeechModel && !state.muted) {
            phase(Phase.Rendering, text)
            // A Realtime preamble can use a different sample rate. Record only the notice.
            replyAudio = null
            val player = newPlayback(version)
            val recording = replyAudio
            try {
                withContext(Dispatchers.IO) {
                    speech.synthesize(speaker, settings, text) { format, bytes ->
                        recording?.append(format, bytes)
                        player.enqueue(format, bytes)
                    }
                }
                player.drain()
            } catch (e: CancellationException) { throw e }
            catch (_: IOException) {
                player.interrupt()
                replyAudio = null
            }
        }
        currentCoroutineContext().ensureActive()
        if (turnVersion == version) complete(text)
    }

    private fun complete(note: String = "") {
        if (rtMode) journal.used(config.profile, Service.Realtime, settings.realtimeModel, settings.realtimeVoice)
        else if (!settings.streamSpeech) journal.used(requireNotNull(config.tts), Service.Speech, settings.ttsModel, settings.ttsVoice)
        output?.let { m -> journal.write(m.copy(status = Status.Complete,
            note = if (m.text.isBlank()) "Spoken reply · no transcript provided" else "")) }
        saveAudio(false)
        output = null
        itemId = ""
        playback = null
        ready(note)
    }

    private fun markInterrupted() {
        output?.let {
            journal.write(it.copy(status = Status.Interrupted, note = if (cancelOnly)
                "Interrupted. The server may remember words you didn’t hear."
            else "Audio interrupted. The full reply may not have played.",
                cards = it.cards.map { c -> if (c.result.isEmpty() && !c.server) c.copy(stage = "Interrupted") else c }))
        }
        saveAudio(true)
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
            cancelling = if (generating || wantsResponse) responseId else null
            truncating = if (cancelOnly) "" else itemId
            wire?.interrupt(cancelling != null, truncating, contentIndex, heard)
            interruptionTimer?.cancel()
            if (interruptionPending) interruptionTimer = scope.launch {
                delay(5_000)
                if (interruptionPending) disconnect(unconfirmedInterruption())
            }
            wantsResponse = false
            generating = false
            itemId = ""
            responseId = ""
        }
        markInterrupted()
    }
    private fun unconfirmedInterruption() = Problem(
        "The server didn’t confirm the interruption. No follow-up was sent. Start a fresh session.",
        stage = "Realtime interruption")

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
        // A response can cross a local stop, even before its creation event arrives.
        // Never let a delayed creation or completion attach to the next utterance.
        if (cancelling != null && (type == "response.created" || type == "response.done")) {
            val response = j.getJSONObject("response")
            val id = response.getString("id")
            if (cancelling == "" && type == "response.created") cancelling = id
            if (type == "response.done" && id == cancelling) {
                if (response.str("status") !in setOf("cancelled", "completed")) throw unconfirmedInterruption()
                cancelling = null
            }
            return
        }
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
                requireSafe(bytes.size % 2 == 0, "Incomplete Realtime samples.")
                replyAudio?.append(Pcm(), bytes)
                player.enqueue(Pcm(), bytes)
            }
            "response.output_audio_transcript.delta", "response.output_text.delta" -> {
                lastSpeech += j.str("delta")
                save(m.copy(text = speechPrefix + lastSpeech, status = Status.Playing))
            }
            "response.output_audio_transcript.done" -> {
                lastSpeech = j.str("transcript", lastSpeech)
                save(m.copy(text = speechPrefix + lastSpeech, status = Status.Playing))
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
                    budget.accept(actions.map { it.name })
                    requireSafe(actions.all { seenCalls.add(it.id) },
                        "Repeated or excessive Realtime tool call blocked.")
                    phase(Phase.Tool)
                    watchdog?.cancel()
                    speechPrefix = m.text.trimEnd().let { if (it.isEmpty()) "" else "$it " }
                    lastSpeech = ""
                    working = scope.launch {
                        for (action in actions) {
                            if (action.name != dev.nostos.tools.ShowPanel.NAME) finishSegment()
                            val prev = requireNotNull(output)
                            val card = ToolCard(action.id, action.name, action.arguments, round = budget.rounds)
                            save(prev.copy(cards = prev.cards + card))
                            val result = withContext(Dispatchers.IO) { tools.execute(activeTurn, card) }
                            ensureActive()
                            save(prev.copy(cards = prev.cards + result.forHistory()))
                            requireNotNull(wire).toolResult(result)
                        }
                        // Display-only tools render at once, even when the introduction is still playing.
                        finishSegment()
                        // The tool's response is complete. Cancellation now belongs to the new reply,
                        // including the interval before response.created assigns its ID.
                        responseId = ""
                        val result = requireNotNull(output)
                        val notice = SearchOutage.notice(result.cards, voice = true)
                        if (notice != null) {
                            searchNotice(result, notice, version)
                            return@launch
                        }
                        wantsResponse = true
                        requireNotNull(wire).requestResponse(finish = budget.finished)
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
        val reason = failure(error)
        val problem = error as? Problem
        val stage = problem?.stage?.takeIf { it.isNotEmpty() } ?: when {
            rtMode && !connected && state.phase == Phase.Connecting && wire != null -> "Realtime connection"
            state.phase == Phase.Connecting -> "Audio setup"
            state.phase in listOf(Phase.Listening, Phase.Capturing, Phase.Ready) && !rtMode -> "Microphone"
            rtMode -> "Realtime session"
            state.phase in listOf(Phase.Speaking, Phase.Rendering) -> "Audio playback"
            else -> "Voice call"
        }
        val role = when {
            stage.startsWith("Realtime") -> Service.Realtime
            stage.startsWith("Transcription") -> Service.Transcription
            stage.startsWith("Chat audio") -> Service.ChatAudio
            stage.startsWith("Chat reply") -> config.profile.protocol.service
            stage.startsWith("Speech") -> Service.Speech
            else -> null
        }
        val retry = if (role == Service.Speech && !rtMode && state.firstAudioMs == null)
            config.tts?.speechRetry(settings, output, problem?.status) else null
        val review = if (rtMode && !connected && problem?.missingContextConfirmation == true) {
            config.profile.realtimeScope(settings).takeIf { it.isNotEmpty() }?.let { ContextReview(config.chat.id, it) }
        } else null
        end(reason, disconnected = true, issue = CallFailure(stage, problem?.status,
            reason.removePrefix("$stage failed. "), role, retry, review))
    }
    fun end(note: String = "", disconnected: Boolean = false, issue: CallFailure? = null) {
        if (!lifetime.isActive) return
        ++turnVersion
        lifetime.cancel()
        frames.cancel()
        wire?.close()
        wire = null
        connected = false
        playback?.interrupt()
        playback = null
        approvalPlayer?.interrupt()
        approvalFrame = null
        device.release()
        recording.clear()
        preroll.clear()
        markInterrupted()
        emit(state.copy(active = false, hasMic = false, muted = false, level = 0f, reviewText = "", prewarm = "",
            phase = if (disconnected) Phase.Disconnected else Phase.Ended, note = note, failure = issue,
            playbackLevel = 0f, approval = ""))
    }
}
