package dev.nostos

import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.tools.*
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal fun MockWebServer.profile(protocol: Protocol = Protocol.Chat): Profile {
    val endpoint = url("/nested/test/v1/").newBuilder().host(InetAddress.getLoopbackAddress().hostAddress!!).build()
    return Profile(name = "Test", model = "Orion", base = endpoint.toString(), protocol = protocol, trusted = true)
}
internal fun mockJson(data: Any) = MockResponse().setHeader("Content-Type", "application/json").setBody(data.toString())
internal fun mockStream(vararg events: Any) = MockResponse().setHeader("Content-Type", "text/event-stream")
    .setChunkedBody(events.joinToString("") { "data: $it\r\n\r\n" }, 3)
internal fun kit(
    transport: Transport, controls: Controls = Controls(), connection: McpConnection? = null,
    claim: (String, String) -> Boolean = { _, _ -> error("Unexpected external action") },
    approve: Approve = { true },
) = ToolKit(controls, connection, McpClient(transport), approve, claim)

class EngineTest {
    private val transport = Transport()
    private val engine = ChatEngine(transport)
    private fun calculator(id: String = "op-1", a: Int = 6, b: Int = 7) = obj(
        "id" to id, "type" to "function", "function" to obj("name" to "calculator",
            "arguments" to obj("a" to a, "b" to b, "operation" to "multiply").toString()))

    private fun classic(calls: List<JSONObject>) = mockStream(obj("choices" to JSONArray().put(
        obj("delta" to obj("tool_calls" to JSONArray(calls)), "finish_reason" to "tool_calls"))), "[DONE]")

    private fun finalChat() = mockStream(
        """{"choices":[{"delta":{"content":"Answer "}}]}""",
        """{"choices":[{"delta":{"content":"42"},"finish_reason":"stop"}]}""",
        """{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":2}}""", "[DONE]")

    private suspend fun ask(
        p: Profile, tools: ToolKit = kit(transport),
        progress: (Progress) -> Unit = {},
    ) = engine.generate(p, Chat(profileId = p.id, model = p.model),
        listOf(Message(role = Role.User, text = "Calculate this")),
        Message(role = Role.Assistant, status = Status.Writing), tools, progress)

    @Test fun rejectionOfAnUnsentTokenFieldDoesNotCauseAProtocolSwitchOrRetry() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile(Protocol.Responses)
            val body = obj("error" to obj("code" to "unknown_parameter", "param" to "max_tokens",
                "message" to "Private server detail"))
            server.enqueue(mockJson(body).setResponseCode(400))
            val issue = runCatching { ask(p) }.exceptionOrNull() as Problem
            assertEquals(400, issue.status)
            assertEquals("The server rejected max_tokens (HTTP 400). Check which protocol this model supports.",
                failure(issue))
            assertEquals(1, server.requestCount)
            val request = server.takeRequest()
            assertEquals("/nested/test/v1/responses", request.path)
            val sent = JSONObject(request.body.readUtf8())
            assertFalse(sent.has("max_tokens") || sent.has("max_output_tokens"))
            assertFalse(sent.getBoolean("store"))
            assertTrue(sent.has("input"))
            val untrusted = obj("error" to obj("code" to "unknown_parameter", "param" to "max_tokens private"))
            assertFalse(apiError(400, untrusted).reason.contains("private"))
        }
    }

    @Test fun chatToolRoundTripKeepsSequenceWithMixedApprovalAndSparseIndices() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            val first = calculator().put("index", 257)
            val second = calculator("op-2", 2, 3).put("index", 400)
            server.enqueue(classic(listOf(first, second)))
            server.enqueue(finalChat())
            val approvals = mutableListOf<String>()
            val tools = kit(transport) { approvals.add(it.card.id); it.card.id == "op-1" }
            val progress = mutableListOf<Progress>()
            val result = ask(p, tools) { progress.add(it) }
            assertEquals(listOf("op-1","op-2"), approvals)
            assertEquals(listOf("Completed", "Denied"), result.message.cards.map { it.stage })
            assertEquals("Answer 42", result.message.text)
            assertEquals(Status.Complete, result.message.status)
            assertEquals(10, result.message.usage.input)
            assertNotNull(result.message.firstTokenMs)
            assertTrue(progress.any { it.message.text == "Answer " })
            assertTrue(result.observed.containsAll(listOf("Tool round trip", "Text stream", "Usage")))
            assertEquals(2, server.requestCount)
            val start = server.takeRequest()
            assertEquals("/nested/test/v1/chat/completions", start.path)
            assertTrue(JSONObject(start.body.readUtf8()).getBoolean("stream"))
            val follow = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages").objects()
            assertEquals(listOf("system","user","assistant","tool","tool"), follow.map { it.str("role") })
            assertTrue(follow.first().str("content").contains("consent"))
            assertEquals("op-1", follow[3].str("tool_call_id"))
            assertEquals("42", follow[3].str("content"))
            assertEquals("op-2", follow[4].str("tool_call_id"))
            assertTrue("denied" in follow[4].str("content"))
        }
    }

    @Test fun responsesUsesNativeOutputsAndOnlyDisplaysApprovedPanels() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile(Protocol.Responses)
            val call = obj("id" to "item-1", "call_id" to "action-1", "type" to "function_call",
                "name" to "show_panel", "arguments" to """{"title":"Walks","markdown":"Two routes"}""")
            val second = obj("call_id" to "action-2", "type" to "function_call", "name" to "calculator",
                "arguments" to calculator().getJSONObject("function").str("arguments"))
            val response = obj("status" to "completed", "output" to JSONArray().put(call).put(second),
                "usage" to obj("input_tokens" to 8))
            server.enqueue(mockStream(obj("type" to "response.completed", "response" to response)))
            server.enqueue(mockStream("""{"type":"response.output_text.delta","delta":"Ready"}""",
                """{"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":20}}}"""))
            val result = ask(p)
            assertEquals("Ready", result.message.text)
            assertEquals(28, result.message.usage.input)
            val panel = result.message.cards.first()
            assertEquals("Walks", ShowPanel.from(panel)?.title)
            assertNull(ShowPanel.from(panel.copy(stage = "Denied")))
            assertEquals("/nested/test/v1/responses", server.takeRequest().path)
            val next = JSONObject(server.takeRequest().body.readUtf8())
            val entries = next.getJSONArray("input").objects()
            assertEquals(listOf("message","function_call","function_call","function_call_output","function_call_output"),
                entries.map { it.str("type") })
            assertEquals("action-1", entries[3].str("call_id"))
            assertTrue(JSONObject(entries[3].str("output")).getBoolean("displayed"))
            assertEquals("42", entries[4].str("output"))
            assertFalse(next.has("previous_response_id"))
        }
    }

    @Test fun cannotInvokeOnTruncatedStreamOrDuplicateCall() {
        val tool = calculator()
        val noFinish = Stream(Protocol.Chat)
        noFinish.event(obj("choices" to JSONArray().put(obj("delta" to obj("tool_calls" to JSONArray().put(tool))))).toString())
        noFinish.event("[DONE]")
        assertThrows(Problem::class.java) { noFinish.result() }
        val approved = AtomicInteger()
        MockWebServer().use { server ->
            val p = server.profile()
            repeat(2) { server.enqueue(classic(listOf(tool))) }
            assertThrows(Problem::class.java) {
                runBlocking { ask(p, kit(transport) { approved.incrementAndGet(); true }) }
            }
            assertEquals(1, approved.get())
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun abruptEndPublishesEvenTheLastBufferedDeltasWithoutExecutingPendingTools() = runBlocking {
        MockWebServer().use { server ->
            val profile = server.profile()
            val calls = JSONArray().put(calculator().put("index", 0))
            server.enqueue(mockStream(
                """{"choices":[{"delta":{"content":"Part "}}]}""",
                """{"choices":[{"delta":{"content":"of the "}}]}""",
                obj("choices" to JSONArray().put(obj("delta" to obj("content" to "route", "tool_calls" to calls))))
            ))
            var last: Message? = null
            val issue = runCatching {
                ask(profile, kit(transport) { error("An incomplete call must not reach approval") }) {
                    last = it.message
                }
            }.exceptionOrNull()
            assertTrue(issue is Problem && issue.reason.startsWith("Stream ended before completion"))
            assertEquals("Part of the route", last?.text)
            assertTrue(requireNotNull(last).cards.isEmpty())
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun userStopActuallyCancelsStreamAndNextTurnIsExplicit() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            val start = CompletableDeferred<Unit>()
            val data = "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n"
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody(data.repeat(1600)).throttleBody(8192L, 250, TimeUnit.MILLISECONDS))
            server.enqueue(finalChat())
            val job = launch { ask(p) { if (it.message.text.isNotBlank()) start.complete(Unit) } }
            withTimeout(5000) { start.await(); job.cancelAndJoin() }
            assertEquals(1, server.requestCount)
            assertTrue(job.isCancelled)
            assertEquals("Answer 42", ask(p).message.text)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun noFallbackOnRedirectDowngradeOrErrorEnvelope() = runBlocking {
        MockWebServer().use { origin ->
            MockWebServer().use { trap ->
                val profile = origin.profile()
                val outside = trap.profile().base
                trap.enqueue(mockJson("""{"data":[{"id":"unwanted"}]}"""))
                origin.enqueue(MockResponse().setResponseCode(307).setHeader("Location", outside))
                origin.enqueue(mockJson("""{"error":{"message":"unexpected endpoint"}}"""))
                origin.enqueue(mockJson("""{"data":[{"id":"manual"}]}"""))
                val keyReads = AtomicInteger()
                val net = Transport { base, _ ->
                    assertEquals(profile.base, base)
                    keyReads.incrementAndGet()
                    "test-marker"
                }
                assertThrows(Problem::class.java) { runBlocking { net.models(profile.copy(trusted = false)) } }
                assertEquals(0, keyReads.get())
                assertEquals(0, origin.requestCount)
                repeat(2) { assertThrows(Problem::class.java) { runBlocking { net.models(profile) } } }
                assertEquals("manual", net.models(profile).single().id)
                assertEquals(0, trap.requestCount)
                assertEquals(3, origin.requestCount)
                assertEquals("Bearer test-marker", origin.takeRequest().getHeader("Authorization"))
            }
        }
    }

    @Test fun failureAtApprovalDoesNotRequestAContinuation() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            server.enqueue(classic(listOf(calculator())))
            val ready = CompletableDeferred<Unit>()
            val job = launch {
                ask(p, kit(transport) { ready.complete(Unit); awaitCancellation() })
            }
            withTimeout(3000) { ready.await(); job.cancelAndJoin() }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun explicitJsonModeWorksAndStatefulPostsDoNotRetry() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile().copy(stream = false)
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.enqueue(mockJson("""{"choices":[{"message":{"content":"Ready"},"finish_reason":"stop"}]}"""))
            assertThrows(Problem::class.java) { runBlocking { ask(p) } }
            assertEquals(1, server.requestCount)
            val final = ask(p)
            assertEquals("Ready", final.message.text)
            assertFalse("Text stream" in final.observed)
            assertFalse(JSONObject(server.takeRequest().body.readUtf8()).getBoolean("stream"))
        }
    }

    @Test fun interruptedSpeechWithToolDoesNotEraseReceiptOrReplayUnheardText() {
        val card = ToolCard("x", "calculator", "{}", "42", "Completed")
        val partial = Message(role = Role.Assistant, text = "Unheard ending",
            voice = true, status = Status.Interrupted, cards = listOf(card))
        Protocol.entries.forEach { protocol ->
            val p = Profile(protocol = protocol)
            val body = Requests.build(p, Chat(profileId = p.id, model = "Test"), listOf(partial), emptyList()).toString()
            assertTrue("interrupted" in body)
            assertTrue("42" in body)
            assertFalse("Unheard ending" in body)
        }
    }
}
