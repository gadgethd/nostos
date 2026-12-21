package dev.nostos

import dev.nostos.core.VoiceSettings
import dev.nostos.net.Problem
import dev.nostos.net.Transport
import dev.nostos.voice.*
import kotlinx.coroutines.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Test

class VoiceBufferTest {
    private fun inbox() = VoiceInbox<String>(1000, "Too much audio.") { it.length * 2L }

    @Test fun byteBudgetFreesSpaceOnReadAndRefusesBurstsBeforeTheMessageLimit() {
        val queue = inbox()
        repeat(20) {
            val event = "x".repeat(500)
            assertTrue(queue.offer(event))
            assertEquals(event, runBlocking { queue.receive() })
        }
        assertTrue(queue.offer("y".repeat(400)))
        assertFalse(queue.offer("z".repeat(101)))
        // Do not play data from a turn we already know is incomplete.
        assertEquals("Too much audio.", assertThrows(Problem::class.java) {
            runBlocking { queue.receive() }
        }.reason)
        assertFalse(queue.offer("late"))
    }

    @Test fun tinyEventsStillHaveACountLimitAndCancellationUnblocksWaitingReaders() = runBlocking {
        val queue = inbox()
        repeat(256) { assertTrue(queue.offer("a")) }
        assertFalse(queue.offer("b"))
        val waiting = inbox()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { waiting.receive(); fail() }
        waiting.cancel()
        withTimeout(1_000) { job.join() }
        assertTrue(job.isCancelled)
    }

    @Test fun unexpectedBinaryHandshakeEndsRealtimeImmediately() {
        MockWebServer().use { server ->
            val p = server.profile()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(ByteArray(16).toByteString())
                }
            }))
            val rt = Realtime(Transport())
            try {
                val problem = assertThrows(Problem::class.java) {
                    runBlocking {
                        withTimeout(5000) { rt.connect(p, VoiceSettings(realtimeModel = "Talk"), "", emptyList()) }
                    }
                }
                assertTrue(problem.reason.contains("binary"))
                assertEquals(1, server.requestCount)
            } finally {
                rt.close()
            }
        }
    }

    @Test fun shortHeaderOddFramesAndOversizedDeclarationsNeverReachPlayback() {
        MockWebServer().use { server ->
            val p = server.profile()
            val speech = Speech(Transport())
            val settings = VoiceSettings(ttsModel = "Bell")
            val valid = Wave.wrap(ByteArray(100), Pcm(48_000))
            val huge = Buffer().write(valid, 0, 40).writeIntLe(19_000_000).readByteArray()
            val odd = Buffer().write(valid, 0, 40).writeIntLe(99).write(ByteArray(99)).readByteArray()
            for (bytes in listOf(valid.take(22).toByteArray(), huge, odd)) {
                server.enqueue(MockResponse().setHeader("Content-Type", "audio/wav").setBody(Buffer().write(bytes)))
                assertThrows(java.io.IOException::class.java) {
                    runBlocking { speech.synthesize(p, settings, "Hello") { _, _ -> fail() } }
                }
            }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun stalledSocketIsCancellableWhileWaitingForFirstFrame() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile().let { it.copy(base = it.base.substringBefore("/nested") + "/v1") }
            val sent = CompletableDeferred<Unit>()
            val ended = CompletableDeferred<Unit>()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) { sent.complete(Unit) }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { ended.complete(Unit) }
            }))
            val job = launch {
                Speech(Transport()).synthesize(p, VoiceSettings(ttsModel = "Bell", streamSpeech = true), "Hello") { _, _ -> fail() }
            }
            withTimeout(5000) {
                sent.await()
                job.cancelAndJoin()
                ended.await()
            }
            assertEquals(1, server.requestCount)
        }
    }
}
