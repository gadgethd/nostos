package dev.nostos.net

import dev.nostos.core.*
import dev.nostos.voice.*
import kotlinx.coroutines.*
import kotlin.math.*

/** Runs only on a user's explicit Test. Never consumes a draft, enables tools or opens a mic. */
class ServiceChecks(private val transport: Transport) {
    suspend fun check(owner: Profile, peers: List<Profile>, role: Service): Check = withContext(Dispatchers.IO) {
        val voice = owner.settings.voice
        val provider = owner.provider(role, peers) ?: throw Problem("Choose a server for ${role.label}.")
        val binding = provider.binding(role, voice)
        val started = System.nanoTime()
        try {
            val result = withTimeoutOrNull(45_000) {
                when (role) {
                    Service.Models -> "${modelCount(transport.discover(provider).catalog.size)} returned"
                    Service.Chat, Service.Responses -> {
                        val protocol = if (role == Service.Chat) Protocol.Chat else Protocol.Responses
                        val p = provider.copy(protocol = protocol)
                        requireSafe(p.model.validId(), "Choose a chat model first.")
                        val route = p.resolve(role)
                        val sample = Message(role = Role.User, text = "Reply with just the word hello.")
                        val c = Chat(profileId = p.id, model = p.model, controls = Controls(maxOutput = 120))
                        val request = Requests.build(p, c, listOf(sample), emptyList())
                        val reply = transport.exchange(route.scope, route.credential, route.url, request.postBody(),
                            read = Stream(protocol)::read)
                        requireSafe(reply.text.isNotBlank() && reply.calls.isEmpty(), "No text reply received.")
                        if (reply.streamed) "Received text over SSE" else "Received text · no stream"
                    }
                    Service.Transcription, Service.ChatAudio -> {
                        val text = Speech(transport).transcribe(provider, voice.sttModel, sample(), role == Service.ChatAudio)
                        requireSafe(text.isNotBlank(), "No transcript returned.")
                        "Transcript received · accuracy unchecked"
                    }
                    Service.Speech -> {
                        var first = 0L
                        var rate = 0
                        Speech(transport).synthesize(provider, voice, "Hello from Nostos.") { format, bytes ->
                            if (rate == 0 && bytes.isNotEmpty()) {
                                first = (System.nanoTime() - started) / 1_000_000
                                rate = format.rate
                            }
                        }
                        requireSafe(rate > 0, "No speech audio received.")
                        val mode = if (voice.streamSpeech) "Speech socket" else "HTTP"
                        "$mode · $rate Hz · first data $first ms"
                    }
                    Service.Realtime -> realtime(provider, voice)
                    Service.Other -> throw Problem("Choose a supported service.")
                }
            } ?: throw Problem("Test timed out. No request was repeated.")
            Check(role, now(), binding, true, result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Check(role, now(), binding, false, failure(e), (e as? Problem)?.status)
        }
    }

    private suspend fun realtime(provider: Profile, voice: VoiceSettings): String {
        requireSafe(voice.realtimeModel.validId(), "Choose a Realtime model first.")
        val connection = Realtime(transport)
        try {
            connection.connect(provider, voice, "Reply briefly to this synthetic audio check.", emptyList())
            val pcm = sample()
            for (offset in pcm.indices step 4800) {
                currentCoroutineContext().ensureActive()
                connection.append(pcm.copyOfRange(offset, minOf(offset + 4800, pcm.size)))
            }
            connection.commit()
            var responseId = ""
            var received = 0
            var committed = false
            repeat(1200) {
                val event = connection.next()
                when (event.str("type")) {
                    "input_audio_buffer.committed" -> committed = true
                    "response.created" -> responseId = event.getJSONObject("response").str("id")
                    "response.output_audio.delta" -> {
                        requireSafe(responseId.isNotEmpty() && responseId == event.str("response_id"), "Unexpected audio event.")
                        received += java.util.Base64.getDecoder().decode(event.str("delta")).size
                        requireSafe(received <= 18_000_000, "Audio check exceeded the safety limit.")
                    }
                    "response.done" -> {
                        val response = event.getJSONObject("response")
                        requireSafe(committed && received > 0 && received % 2 == 0 &&
                            response.str("status") == "completed" && response.str("id") == responseId,
                            "The session did not complete a two-way audio turn.")
                        return "Two-way audio · $RATE Hz"
                    }
                }
            }
            throw Problem("Too many events during Realtime check.")
        } finally { connection.close() }
    }

    /** A short synthetic two-syllable vocalisation. No bundled recording or external speech engine. */
    internal fun sample(): ByteArray {
        val data = ByteArray(RATE * 2 * 2)
        var phase = 0.0
        repeat(RATE * 2) { frame ->
            val t = frame / RATE.toDouble()
            val k = (t % 1.0) - .1
            if (k !in 0.0..0.76) return@repeat
            val hz = 138.0 + 17 * sin(k * 5) - 24 * k
            phase += 2 * PI * hz / RATE
            val vowel = ((k - .26) * 8).coerceIn(0.0, 1.0)
            val first = 580 - 140 * vowel
            val second = 1810 - 950 * vowel
            val gain = minOf(1.0, k * 12, (.76 - k) * 9) * (1.0 - .7 * exp(-((k - .29) * 25).pow(2)))
            var signal = 0.0
            for (n in 1..24) {
                val f = hz * n
                val weight = .42 / n + exp(-((f - first) / 110).pow(2)) +
                    .36 * exp(-((f - second) / 160).pow(2))
                signal += sin(phase * n) * weight
            }
            val value = (signal * gain * 6500).roundToInt().coerceIn(-32768, 32767)
            data[frame * 2] = value.toByte()
            data[frame * 2 + 1] = (value shr 8).toByte()
        }
        return data
    }
}
