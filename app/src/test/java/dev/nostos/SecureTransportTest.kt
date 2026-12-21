package dev.nostos

import dev.nostos.net.Problem
import dev.nostos.net.Transport
import dev.nostos.net.failure
import java.net.InetAddress
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SecureTransportTest {
    @get:Rule val temp = TemporaryFolder()
    private val loopback = InetAddress.getLoopbackAddress()
    private val identity = HeldCertificate.Builder()
        .commonName("test.example")
        .addSubjectAlternativeName(loopback.hostAddress!!)
        .build()

    private fun peer() = MockWebServer().apply {
        val server = HandshakeCertificates.Builder().heldCertificate(identity).build()
        useHttps(server.sslSocketFactory(), false)
        start(loopback, 0)
    }

    // The client uses the real platform trust manager. Supply only this public
    // certificate to the test JVM, restoring its settings even on assertion failure.
    private fun withLoopbackCA(block: () -> Unit) {
        val file = temp.newFile()
        val store = KeyStore.getInstance("JKS")
        store.load(null, null)
        store.setCertificateEntry("loopback", identity.certificate)
        file.outputStream().use { store.store(it, charArrayOf()) }
        val props = mapOf(
            "javax.net.ssl.trustStore" to file.absolutePath,
            "javax.net.ssl.trustStoreType" to "JKS",
            "javax.net.ssl.trustStorePassword" to ""
        )
        val previous = props.keys.associateWith(System::getProperty)
        try {
            props.forEach { (key, value) -> System.setProperty(key, value) }
            block()
        } finally {
            previous.forEach { (key, value) ->
                if (value == null) System.clearProperty(key) else System.setProperty(key, value)
            }
        }
    }

    @Test fun lanOptInDoesNotTrustASelfSignedCertificate() {
        peer().use { server ->
            val profile = server.profile().copy(trusted = true)
            val error = assertThrows(SSLException::class.java) {
                runBlocking { Transport().models(profile, "fixture") }
            }
            assertTrue(failure(error).contains("certificate"))
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun httpsModelsAndSecureRealtimeStayOnTheChosenPrefix() = withLoopbackCA {
        peer().use { server ->
            val profile = server.profile().copy(trusted = false, credential = "local")
            val transport = Transport { _, key -> check(key == "local"); "fixture" }
            server.enqueue(mockJson("""{"data":[{"id":"Brook"}]}"""))
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                }
            }))
            val closed = CompletableDeferred<Int>()
            runBlocking {
                assertEquals("Brook", transport.models(profile).single().id)
                val socket = transport.realtime(profile, "Call", object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.close(1000, null)
                    }
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        closed.complete(code)
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        closed.completeExceptionally(t)
                    }
                })
                try {
                    assertEquals(1000, withTimeout(6000) { closed.await() })
                } finally {
                    socket.cancel()
                }
            }
            listOf("models", "realtime?model=Call").forEach { path ->
                val req = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                assertNotNull(req.handshake)
                assertEquals("/nested/test/v1/$path", req.path)
                assertEquals("Bearer fixture", req.getHeader("Authorization"))
            }
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/other"))
            val error = assertThrows(Problem::class.java) {
                runBlocking { transport.models(profile) }
            }
            assertEquals(307, error.status)
            assertEquals(3, server.requestCount)
        }
    }
}
