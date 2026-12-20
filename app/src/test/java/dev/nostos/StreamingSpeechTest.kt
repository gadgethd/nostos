package dev.nostos

import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.voice.*
import kotlinx.coroutines.*
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.*
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StreamingSpeechTest {
    private val settings = VoiceSettings(ttsModel = "Synth", ttsVoice = "Brook", streamSpeech = true)
    private fun start(seq: Int, rate: Int = 48000) = obj("type" to "start", "seq" to seq,
        "format" to "pcm_s16le", "sample_rate" to rate, "channels" to 1, "sample_width" to 2).toString()

    @Test fun phrasesReuseOneAnonymousSocketAndPlayBeforeDone() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile().let { it.copy(base = it.base.substringBefore("/nested") + "/v1") }
            val first = CompletableDeferred<Unit>()
            val requests = mutableListOf<JSONObject>()
            val frames = mutableListOf<Pcm>()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    requests.add(JSONObject(text))
                    val seq = requests.size
                    webSocket.send(start(seq))
                    webSocket.send(ByteArray(96).toByteString())
                    runBlocking { withTimeout(3000) { first.await() } }
                    webSocket.send(obj("type" to "done", "bytes" to 96, "seq" to seq).toString())
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            }))
            val speech = Speech(Transport { _, _ -> error("No key lookup allowed") })
            val reply = "a".repeat(4095) + "🌊 ending"
            speech.synthesize(p, settings, reply) { format, _ -> frames.add(format); first.complete(Unit) }
            assertEquals(listOf(Pcm(48000), Pcm(48000)), frames)
            assertEquals(reply, requests.joinToString("") { it.getString("text") })
            assertTrue(requests.all { it.str("voice") == "Brook" && it.str("model") == "Synth" })
            assertEquals(1, server.requestCount)
            val request = server.takeRequest()
            assertEquals("/api/tts/stream", request.path)
            assertNull(request.getHeader("Authorization"))
        }
    }

    @Test fun invalidStreamFailsWithoutFallback() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile().let { it.copy(base = it.base.substringBefore("/nested") + "/v1") }
            val frames = listOf(start(1, 8000), start(3), "{}", """{"type":"error","seq":1}""",
                """{"type":"done","bytes":0,"seq":1}""")
            for (event in frames) {
                server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) { webSocket.send(event) }
                }))
                try {
                    Speech(Transport()).synthesize(p, settings, "Hello") { _, _ -> fail() }
                    fail("Expected rejection")
                } catch (_: Problem) {}
            }
            assertEquals(frames.size, server.requestCount)
        }
    }

    @Test fun streamingIsOptInAndScopedToTheSpeechServer() {
        assertFalse(VoiceSettings.read(JSONObject()).streamSpeech)
        assertEquals(settings, VoiceSettings.read(settings.json()))
        assertFalse(settings.selectSpeech("new").streamSpeech)
        MockWebServer().use { server ->
            val p = server.profile()
            assertThrows(Problem::class.java) {
                runBlocking { Speech(Transport()).synthesize(p, settings, "Hello") { _, _ -> fail() } }
            }
            assertEquals(0, server.requestCount)
        }
    }
}
