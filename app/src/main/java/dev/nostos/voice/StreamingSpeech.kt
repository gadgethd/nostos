package dev.nostos.voice

import dev.nostos.core.*
import dev.nostos.net.*
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject

/** One socket per reply. Send the next phrase only after the previous done event. */
internal suspend fun Transport.streamSpeech(
    profile: Profile, settings: VoiceSettings, text: String, output: (Pcm, ByteArray) -> Unit,
) {
    val events = VoiceInbox<Any>(18_000_000, "Speech stream exceeded the playback buffer.") {
        when (it) {
            is String -> it.length * 2L
            is ByteString -> it.size.toLong()
            else -> 0L
        }
    }
    val socket = speechSocket(profile, object : WebSocketListener() {
        private fun offer(ws: WebSocket, value: Any) {
            if (value is String && value.length > 16_384) {
                events.close(Problem("Oversized speech event."))
                ws.cancel()
            } else if (!events.offer(value)) ws.cancel()
        }
        override fun onOpen(webSocket: WebSocket, response: Response) = offer(webSocket, Unit)
        override fun onMessage(webSocket: WebSocket, text: String) = offer(webSocket, text)
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = offer(webSocket, bytes)
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            events.close(response?.let { apiError(it.code) } ?: Problem("Speech connection lost."))
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            events.close(Problem("Speech stream ended early."))
        }
    })
    suspend fun next() = withTimeoutOrNull(60_000) { events.receive() }
        ?: throw Problem("Speech stream timed out.")
    var complete = false
    try {
        requireSafe(next() == Unit, "Speech handshake failed.")
        var remaining = text.trim()
        var total = 0L
        var seq = 0
        var outputFormat: Pcm? = null
        while (remaining.isNotEmpty()) {
            val end = if (remaining.length <= 4096) remaining.length else {
                val space = remaining.lastIndexOfAny(charArrayOf(' ', '\n'), 4095)
                if (space >= 2048) space else if (remaining[4095].isHighSurrogate()) 4095 else 4096
            }
            val phrase = remaining.take(end)
            remaining = remaining.drop(end).trimStart()
            val request = obj("text" to phrase, "model" to settings.ttsModel.takeIf { it.isNotBlank() },
                "voice" to settings.ttsVoice.takeIf { it.isNotBlank() })
            requireSafe(socket.send(request.toString()), "Could not send speech request.")
            seq++
            var started = false
            var received = 0L
            while (true) {
                when (val frame = next()) {
                    is ByteString -> {
                        requireSafe(started && frame.size > 0 && frame.size % 2 == 0, "Invalid speech frame.")
                        received += frame.size
                        total += frame.size
                        requireSafe(total <= 18_000_000, "Speech safety limit reached.")
                        output(requireNotNull(outputFormat), frame.toByteArray())
                    }
                    is String -> {
                        val event = try { JSONObject(frame) } catch (_: Exception) { throw Problem("Invalid speech event.") }
                        requireSafe(event.optInt("seq") == seq, "Unexpected speech sequence.")
                        when (event.str("type")) {
                            "start" -> {
                                val rate = event.optInt("sample_rate")
                                requireSafe(!started && event.str("format") == "pcm_s16le" &&
                                    event.optInt("channels") == 1 && event.optInt("sample_width") == 2 &&
                                    rate in setOf(24_000, 48_000) && (outputFormat == null || outputFormat.rate == rate),
                                    "Unsupported speech stream format.")
                                outputFormat = Pcm(rate)
                                started = true
                            }
                            "done" -> {
                                requireSafe(received > 0 && event.optLong("bytes") == received, "Incomplete speech playback.")
                                break
                            }
                            "error" -> throw Problem("Speech server rejected the phrase. Check the streaming model and voice.")
                            else -> throw Problem("Unexpected speech event.")
                        }
                    }
                    else -> throw Problem("Unexpected speech handshake.")
                }
            }
        }
        complete = true
    } finally {
        events.cancel()
        if (complete) socket.close(1000, null) else socket.cancel()
    }
}
