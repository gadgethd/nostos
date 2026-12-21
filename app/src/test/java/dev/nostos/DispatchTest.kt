package dev.nostos

import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.voice.Speech
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test

class DispatchTest {
    @Test fun aRecordingAfterAnIdlePauseUsesAFreshConnection() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            val transport = Transport()
            // Simulate a server closing a previously reusable HTTP/1.1 socket.
            // The next turn must succeed even inside the client's health-check interval.
            server.enqueue(mockJson("""{"data":[{"id":"Brook"}]}""")
                .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
            server.enqueue(mockJson("""{"text":"Morning"}"""))
            assertEquals("Brook", transport.models(p).single().id)
            delay(2_200)
            assertEquals("Morning", Speech(transport).transcribe(p, "Listen", ByteArray(24_000)))
            assertEquals(2, server.requestCount)
            assertEquals("GET", server.takeRequest().method)
            val sent = server.takeRequest()
            assertEquals("POST", sent.method)
            assertEquals(0, sent.sequenceNumber)
        }
    }

    @Test fun losingTheReplyAfterUploadingAudioNeverResendsTheRecording() {
        MockWebServer().use { server ->
            val p = server.profile()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(mockJson("""{"text":"unexpected retry"}"""))
            assertThrows(IOException::class.java) {
                runBlocking { Speech(Transport()).transcribe(p, "Listen", ByteArray(24_000)) }
            }
            assertEquals(1, server.requestCount)
            assertTrue(server.takeRequest().bodySize > 24_000)
        }
    }

    @Test fun cancellationAndFirstWriteCannotBothClaimASelection() {
        val before = TurnDispatch()
        assertTrue(before.reclaimUnsent())
        assertThrows(Problem::class.java) { before.begin() }
        val sent = TurnDispatch()
        sent.begin()
        assertFalse(sent.reclaimUnsent())
        assertThrows(Problem::class.java) { sent.begin() }
    }

    @Test fun unsentUserContentNeverBecomesHistoryInLaterRequests() {
        val draft = Message(role = Role.User, text = "private unsent text", status = Status.Failed)
        val next = Message(role = Role.User, text = "next request")
        for (protocol in Protocol.entries) {
            val profile = Profile(protocol = protocol)
            val chat = Chat(profileId = profile.id, model = "M")
            val request = Requests.build(profile, chat, listOf(draft, next), emptyList()).toString()
            assertFalse("private unsent" in request)
            assertTrue("next request" in request)
        }
        assertEquals(1, dev.nostos.voice.Realtime.dialogue(listOf(draft, next)).size)
    }
}
