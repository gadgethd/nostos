package dev.nostos

import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.voice.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class SpeechPartsTest {
    private val list = (1..20).joinToString(", ") + "."
    private val ordinary = "Meet at 12:30 near platform 8. The ticket costs €12.50."

    @Test fun shortAnswersKeepOneRequestAndListsKeepEveryItemInOrder() {
        assertEquals(listOf(ordinary), SpeechParts.split(ordinary))
        assertEquals(listOf((1..10).joinToString(", ") + ",", (11..20).joinToString(", ") + "."),
            SpeechParts.split(list))
        val sentence = "Watch the tide come in as you walk along the shore past the lighthouse."
        assertEquals(listOf(sentence, sentence), SpeechParts.split("$sentence\n$sentence"))
        for (text in listOf(("海岸沿いを散歩します。").repeat(30), "🌊 café ".repeat(1800),
            "١٢٫٣٤، مسار واحد. ".repeat(150), "A\t\n👩‍🚀 ".repeat(200), "字".repeat(320))) {
            val parts = SpeechParts.split(text)
            assertTrue(parts.size in 1..8)
            assertTrue(parts.none { it.isBlank() || it.last().isHighSurrogate() || it.first().isLowSurrogate() })
            assertEquals(text.filterNot(Char::isWhitespace), parts.joinToString("").filterNot(Char::isWhitespace))
        }
        assertEquals(8, SpeechParts.split("Near the coast. ".repeat(120)).size)
    }

    private fun options(p: Profile): VoiceSettings {
        val voice = VoiceSettings(tts = p.id, ttsModel = "Speaker", ttsVoice = "Fern")
        return voice.copy(splitSpeechScope = p.speechScope(voice))
    }

    @Test fun offeringShorterPlaybackIsBoundToOneReplyAndItsOriginalSpeechService() {
        val server = Profile(name = "Studio", base = "https://example.org/v1")
        val split = options(server)
        val normal = split.copy(splitSpeechScope = "")
        val message = Message(role = Role.Assistant, voice = true, text = list)
        val offer = SpeechRetry(message.id, server.speechScope(normal), 2)
        assertEquals(offer, server.speechRetry(normal, message, 413))
        assertEquals(offer, server.speechRetry(normal, message, 500))
        for (status in listOf(null, 400, 403, 404, 429, 503)) {
            assertNull(server.speechRetry(normal, message, status))
        }
        assertNull(server.speechRetry(split, message, 500))
        assertNull(server.speechRetry(normal.copy(streamSpeech = true), message, 500))
        assertNull(server.speechRetry(normal.copy(tts = "another"), message, 500))
        assertNull(server.speechRetry(normal, null, 500))
        assertNull(server.speechRetry(normal, message.copy(text = ordinary), 500))
        assertNull(server.speechRetry(normal, message.copy(text = "\u0060\u0060\u0060$list\u0060\u0060\u0060"), 500))
        assertNotEquals(offer, server.speechRetry(normal, message.copy(id = uid()), 500))
        assertNotEquals(offer, server.speechRetry(normal.copy(ttsVoice = "Harbour"), message, 500))
        assertNotEquals(offer, server.copy(credential = "another").speechRetry(normal, message, 500))
    }

    @Test fun consentAndTestsFollowTheExactPaidSpeechDestination() {
        val p = Profile(base = "https://speech.example/v1")
        val enabled = VoiceSettings.read(options(p).json())
        val normal = VoiceSettings.read(enabled.json().apply { remove("splitSpeechScope") })
        assertTrue(p.splitsSpeech(enabled))
        assertFalse(p.splitsSpeech(normal))
        assertNotEquals(p.binding(Service.Speech, enabled), p.binding(Service.Speech, normal))
        assertEquals(p.binding(Service.Chat, enabled), p.binding(Service.Chat, normal))
        for (v in listOf(enabled.copy(ttsModel = "Other"), enabled.copy(ttsVoice = "Leaf"),
            enabled.copy(rawPcm = true), enabled.copy(streamSpeech = true),
            enabled.copy(ttsModel = "", defaultSpeech = true), enabled.selectSpeech("other"))) {
            assertFalse(p.splitsSpeech(v))
        }
        assertFalse(p.copy(credential = "another").splitsSpeech(enabled))
        assertFalse(p.copy(base = "https://other.example/v1").splitsSpeech(enabled))
        assertFalse(p.copy(settings = ProfileSettings(overrides = mapOf(Service.Speech to
            RouteOverride("/another")))).splitsSpeech(enabled))
    }

    private fun audio(rate: Int = 48_000, value: Int = 1) = MockResponse().setHeader("Content-Type", "audio/wav")
        .setChunkedBody(Buffer().write(Wave.wrap(ByteArray(480) { value.toByte() }, Pcm(rate))), 137)

    private fun MockWebServer.request(): String {
        val request = checkNotNull(takeRequest(2, TimeUnit.SECONDS))
        assertEquals("/nested/test/v1/audio/speech", request.path)
        val body = JSONObject(request.body.readUtf8())
        assertEquals("Speaker", body.getString("model"))
        assertEquals("Fern", body.getString("voice"))
        assertEquals("wav", body.getString("response_format"))
        return body.getString("input")
    }

    @Test fun ordinaryModeIsUnchangedAndOptInStreamsSameFormatInOrder() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            val settings = options(p)
            val speech = Speech(Transport())
            server.enqueue(audio())
            speech.synthesize(p, settings.copy(splitSpeechScope = ""), list) { _, _ -> }
            assertEquals(list, server.request())
            server.enqueue(audio())
            server.enqueue(audio(value = 2))
            val output = Buffer()
            speech.synthesize(p, settings, list) { pcm, bytes ->
                assertEquals(Pcm(48_000), pcm)
                output.write(bytes)
            }
            assertEquals(list, server.request() + " " + server.request())
            assertEquals(3, server.requestCount)
            assertArrayEquals(ByteArray(480) { 1 } + ByteArray(480) { 2 }, output.readByteArray())
        }
    }

    @Test fun serverFailureAndFormatChangeStopBeforeTheNextPartWithoutRetry() = runBlocking {
        for (failure in listOf(audio(24_000), MockResponse().setResponseCode(500).setBody("Private reason"))) {
            MockWebServer().use { server ->
                val p = server.profile()
                server.enqueue(audio())
                server.enqueue(failure)
                server.enqueue(audio())
                val output = Buffer()
                val error = runCatching {
                    Speech(Transport()).synthesize(p, options(p), list.repeat(5)) { _, bytes -> output.write(bytes) }
                }.exceptionOrNull() as Problem
                assertFalse(error.reason.contains("Private"))
                assertTrue(error.status == 500 || error.reason.contains("format changed"))
                assertEquals(2, server.requestCount)
                assertEquals(480L, output.size)
            }
        }
    }

    @Test fun onlySuggestSplittingOnEligibleErrorsAndNeverResend() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            val v = options(p).copy(splitSpeechScope = "")
            val speech = Speech(Transport())
            for ((status, text, suggest) in listOf(Triple(500, list, true), Triple(413, list, true),
                Triple(403, list, false), Triple(500, ordinary, false))) {
                server.enqueue(MockResponse().setResponseCode(status).setBody("Private reason"))
                val error = runCatching { speech.synthesize(p, v, text) { _, _ -> } }.exceptionOrNull() as Problem
                assertEquals(status, error.status)
                assertEquals(suggest, error.reason.contains("Split long replies"))
                assertFalse(error.reason.contains("Private"))
                assertEquals(text, server.request())
            }
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun interruptingFirstPartDoesNotStartAnotherUpload() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            server.enqueue(audio())
            server.enqueue(audio())
            val job = launch {
                Speech(Transport()).synthesize(p, options(p), list) { _, _ -> cancel() }
            }
            withTimeout(5000) { job.join() }
            assertTrue(job.isCancelled)
            assertEquals(1, server.requestCount)
        }
    }
}
