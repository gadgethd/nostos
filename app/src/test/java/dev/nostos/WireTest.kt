package dev.nostos

import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.tools.Calculator
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import okio.Buffer
import okio.buffer
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WireTest {
    @Test fun addressPolicyAndVersionPrefix() {
        val d = Destination.parse("https://server.example/inference/team/v1/", false)
        assertEquals("/inference/team/v1/chat/completions", d.route("chat/completions").encodedPath)
        assertEquals("/inference/team/v1/responses", d.route("responses").encodedPath)
        assertEquals("/inference/team/v1/realtime", d.route("realtime").encodedPath)
        listOf("https://user@server.example", "file:///input", "https://server.example?key=placeholder",
            "https://server.example/#fragment", "https://server.example/x/../v1", "http://server.example",
            "https://server.example/a/%2e%2E", "https://server.example/a\\\\b", "https://server.example/b%2fc")
            .forEach { bad -> assertThrows(Problem::class.java) { Destination.parse(bad, true) } }
        val loop = InetAddress.getLoopbackAddress().hostAddress
        assertThrows(Problem::class.java) { Destination.parse("http://$loop/service/", false) }
        assertTrue(Destination.parse("http://$loop/service/", true).plain)
        assertThrows(Problem::class.java) { d.verify(d.url.newBuilder().host("other.example").build()) }
        assertThrows(Problem::class.java) { d.verify(d.url.newBuilder().scheme("http").build()) }
        assertThrows(Problem::class.java) { d.verify(d.url.newBuilder().encodedPath("/unrelated").build()) }
        assertThrows(Problem::class.java) { d.route("../responses") }
        fun ip(vararg segments: Int) = segments.joinToString(".")
        listOf(ip(10,1,2,3), ip(192,168,100,240), ip(172,16,0,1), ip(172,31,255,254)).forEach {
            assertTrue(Destination.privateAddress(it))
        }
        listOf(ip(172,32,2,1), ip(192,0,2,4), ip(169,254,1,3), "010.1", "1234",
            ip(192,168,1,334), ip(1,1,1,1), "bad.example").forEach {
            assertFalse(Destination.privateAddress(it))
        }
    }


    @Test fun requireOneStrictJsonObjectBeforeDecodingEitherProtocol() {
        val deep = "{\"key\":"+"[".repeat(1000)+"1"+"]".repeat(1000)+"}"
        for (value in listOf(deep, "{'wrong':1}", "{}", """{"a":1,"a":2}""", """{"a":1,}""", "{} {}")) {
            assertThrows(Problem::class.java) { Stream(Protocol.Chat).event(value) }
        }
        assertThrows(Problem::class.java) {
            Stream(Protocol.Responses).event("""{"type":"response.output_text.delta","delta":"a","delta":"b"}""")
        }
        assertTrue(Destination.parse("https://sample.local/v1",false).localNetwork)
        assertTrue(Destination.parse("https://printer.lan/v1",false).localNetwork)
        assertFalse(Destination.parse("https://sample.example/v1",false).localNetwork)
    }

    @Test fun splitUtf8CommentsAndMultilineEvents() {
        val raw = "\uFEFF: hi\r\nevent: message\r\ndata: {\"text\":\r\ndata: \"café ⛵\"}\r\n\r\ndata: [DONE]\n\n"
        val fragmented = object : ByteArrayInputStream(raw.toByteArray()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(1, len))
        }.source().buffer()
        val events = mutableListOf<String>()
        Events.read(fragmented) { events.add(it); true }
        assertEquals(2, events.size)
        assertEquals("café ⛵", JSONObject(events.first()).str("text"))
        assertEquals("[DONE]", events[1])
        assertThrows(Problem::class.java) { Events.read(Buffer().writeUtf8("data: unexpected")) { true } }
        assertThrows(Problem::class.java) { Events.read(Buffer().writeUtf8("data: {}\n")) { true } }
    }

    @Test fun chatInterleavedFunctionsUsageAndPrivateReasoning() {
        val stream = Stream(Protocol.Chat)
        fun send(delta: JSONObject, finish: String? = null) =
            stream.event(obj("choices" to JSONArray().put(obj("delta" to delta, "finish_reason" to finish))).toString())
        send(obj("reasoning_content" to "private trace"))
        send(obj("content" to "One "))
        send(obj("content" to "moment"))
        fun tc(index: Int, id: String?, name: String?, args: String) = obj("index" to index,
            "id" to id, "function" to obj("name" to name, "arguments" to args))
        send(obj("tool_calls" to JSONArray().put(tc(0, "a", "calcu", "{\"a\":")).put(tc(1, "b", "calculator", "{\"a\":1"))))
        send(obj("tool_calls" to JSONArray().put(tc(1, null, null, "}")).put(tc(0, null, "lator", "2}"))))
        send(obj(), "tool_calls")
        stream.event("""{"choices":[],"usage":{"prompt_tokens":18,"completion_tokens":9,"prompt_tokens_details":{"cached_tokens":13},"completion_tokens_details":{"reasoning_tokens":2}}}""")
        assertFalse(stream.event("[DONE]"))
        val s = stream.result()
        assertEquals(listOf(Invocation("a", "calculator", """{"a":2}"""), Invocation("b", "calculator", """{"a":1}""")), s.calls)
        assertEquals("One moment", s.text)
        assertEquals(Usage(18, 9, 13, 2), s.usage)
        assertFalse(s.toString().contains("private trace"))
        assertEquals(2, s.deltas)
    }

    @Test fun responsesMissingIndicesReconcilesNativeCallAndSummary() {
        val stream = Stream(Protocol.Responses)
        val call = obj("type" to "function_call", "name" to "calculator", "call_id" to "callA", "id" to "itemB")
        val reasoning = obj("type" to "reasoning")
        stream.event(obj("type" to "response.output_item.added", "item" to reasoning).toString())
        stream.event("""{"type":"response.reasoning_text.delta","delta":"hidden"}""")
        stream.event("""{"type":"response.reasoning_summary_text.delta","delta":"Checked."}""")
        stream.event(obj("type" to "response.output_item.added", "item" to call).toString())
        for (piece in listOf("{\"a\":", "12}")) stream.event(obj("type" to "response.function_call_arguments.delta", "delta" to piece).toString())
        stream.event(obj("type" to "response.output_item.done", "item" to call).toString())
        val json = obj("status" to "completed", "output" to JSONArray().put(reasoning).put(call),
            "usage" to obj("input_tokens" to 33, "input_tokens_details" to obj("cached_tokens" to 17)))
        assertFalse(stream.event(obj("type" to "response.completed", "response" to json).toString()))
        val result = stream.result()
        assertEquals(listOf(Invocation("callA", "calculator", """{"a":12}""")), result.calls)
        assertEquals("Checked.", result.summary)
        assertEquals(17, result.usage.cached)
        assertFalse(result.toString().contains("hidden"))
    }

    @Test fun responsesRemoteToolsAreReportedWithoutExecutionOrDoubleText() {
        val stream = Stream(Protocol.Responses)
        stream.event("""{"type":"response.output_item.added","item":{"type":"web_search_call","id":"search"}}""")
        stream.event("""{"type":"response.output_text.delta","delta":"Answer"}""")
        stream.event("""{"type":"response.completed","response":{"output":[{"type":"web_search_call","id":"search","status":"completed"},{"type":"message","content":[{"type":"output_text","text":"Answer"}]}]}}""")
        val s = stream.result()
        assertEquals("Answer", s.text)
        assertTrue(s.server.single().server)
        assertTrue(s.calls.isEmpty())
    }

    @Test fun truncatedEmptyErrorAndLengthAreNotSilentSuccess() {
        assertThrows(Exception::class.java) { Stream(Protocol.Chat).event("not json") }
        val empty = Stream(Protocol.Chat)
        empty.event("[DONE]")
        assertThrows(Problem::class.java) { empty.result() }
        val partial = Stream(Protocol.Chat)
        partial.event("""{"choices":[{"delta":{"content":"unfinished"}}]}""")
        assertThrows(Problem::class.java) { partial.result() }
        val limited = Stream(Protocol.Chat)
        limited.event("""{"choices":[{"delta":{"content":"partial"},"finish_reason":"length"}]}""")
        assertThrows(Problem::class.java) { limited.result() }
        val incomplete = Stream(Protocol.Responses)
        incomplete.event("""{"type":"response.incomplete","response":{"status":"incomplete"}}""")
        assertThrows(Problem::class.java) { incomplete.result() }
        assertThrows(Problem::class.java) { Stream(Protocol.Responses).event("""{"type":"error","error":{"message":"no"}}""") }
        val raw = "sensitive private address"
        assertFalse(failure(IOException(raw)).contains(raw))
        assertFalse(apiError(401, obj("error" to raw)).reason.contains(raw))
        assertTrue(apiError(400, obj("error" to "maximum context length")).reason.contains("Context limit"))
    }

    @Test fun uploadSizeAloneDoesNotDiagnoseAContextOrMemoryProblem() {
        for (error in listOf(null, obj("error" to "File is larger than allowed"),
            obj("error" to obj("message" to "payload too large", "request" to "out of memory")))) {
            val rejected = apiError(413, error)
            assertEquals(413, rejected.status)
            assertTrue(rejected.reason.startsWith("Request too large"))
            assertFalse(rejected.reason.contains("memory") || rejected.reason.contains("Context"))
        }
        assertTrue(apiError(413, obj("error" to obj("code" to "context_length_exceeded")))
            .reason.startsWith("Context limit"))
    }

    @Test fun memoryErrorsIgnoreEchoedDataAndRedactDiagnostics() {
        val details = obj("message" to "Worker unavailable", "request" to "GPU out of memory")
        assertEquals("Server error (500). Check service availability.", apiError(500, obj("error" to details)).reason)
        assertEquals("The service reported a GPU memory allocation failure.",
            apiError(200, obj("error" to obj("type" to "cuda_out_of_memory"))).reason)
        assertTrue(apiError(403, obj("detail" to "out of memory")).reason.contains("403"))
    }

    @Test fun requestsKeepNativeIdsHistoryOptionsAndAttachmentBoundaries() {
        val options = Controls(instructions = "Be concise", temperature = .4, maxOutput = 180, summary = true,
            effort = "low", schema = """{"type":"object"}""", thinking = false)
        val c = Chat(profileId = "home", model = "manual", controls = options)
        val key = "secret-reference"
        val p = Profile(id = "home", credential = key)
        val messages = listOf(
            Message(role = Role.User, text = "First", file = Attachment(Kind.Image, "name", "image/jpeg", "AAAA")),
            Message(role = Role.Assistant, text = "Reply", cards = listOf(
                ToolCard("native_1", "calculator", "{}", "3"), ToolCard("native_2", "calculator", "{}", "4"))),
            Message(role = Role.User, text = "Second"),
            Message(role = Role.Assistant, voice = true, text = "Not heard", status = Status.Interrupted)
        )
        val chat = Requests.build(p, c, messages, listOf(Calculator.spec))
        val r = Requests.build(p.copy(protocol = Protocol.Responses), c, messages, listOf(Calculator.spec))
        assertEquals("manual", chat.str("model"))
        assertEquals(180, chat.getInt("max_tokens"))
        assertEquals(180, r.getInt("max_output_tokens"))
        assertTrue(r.getJSONObject("text").getJSONObject("format").getBoolean("strict"))
        assertFalse(r.getBoolean("store"))
        assertEquals("system", chat.getJSONArray("messages").getJSONObject(0).str("role"))
        val calls = r.getJSONArray("input").objects()
        assertEquals(listOf("native_1", "native_2"), calls.filter { it.str("type") == "function_call_output" }.map { it.str("call_id") })
        assertEquals(listOf("native_1", "native_2"), chat.getJSONArray("messages").objects()
            .filter { it.str("role") == "tool" }.map { it.str("tool_call_id") })
        assertEquals("input_image", calls.first().getJSONArray("content").getJSONObject(1).str("type"))
        for (body in listOf(chat, r)) {
            assertTrue("First" in body.toString() && "Second" in body.toString())
            assertFalse(body.toString().contains(key))
            assertFalse(body.toString().contains("Not heard"))
        }
    }

    @Test fun switchingDestinationsClearsOnlyTheirPrivateModelSettings() {
        val endpoint = Profile(base = "https://ai.example/lab/v1", model = "Orion", catalog = listOf(ModelInfo("Orion")))
        val edited = endpoint.withAddress("https://another.example/v1")
        assertTrue(edited.catalog.isEmpty() && edited.model.isBlank() && !edited.trusted)
        assertEquals("Orion", endpoint.withAddress(endpoint.base + "/").model)
        val v = VoiceSettings(stt = "first", sttModel = "Listen", tts = "second", ttsModel = "Synth",
            ttsVoice = "Dawn", rawPcm = true, realtime = "third", realtimeVoice = "Dusk",
            realtimeModel = "Call", transcription = "Captions")
        assertEquals(v, v.selectTranscription("first").selectSpeech("second").selectRealtime("third"))
        assertEquals(v.copy(stt = "third", sttModel = ""), v.selectTranscription("third"))
        assertEquals(v.copy(tts = "third", ttsModel = "", ttsVoice = "", rawPcm = false), v.selectSpeech("third"))
        assertFalse(v.copy(ttsModel = "", defaultSpeech = true).selectSpeech("first").hasSpeechModel)
        assertEquals(v.copy(realtime = "first", realtimeModel = "", realtimeVoice = "", transcription = ""),
            v.selectRealtime("first"))
    }

    @Test fun roundTripDomainAndCatalogDoNotInferUnsupportedFeatures() {
        val model = ModelInfo.discover(JSONObject("""{"id":"sample","input":["text"],"fast_input_modalities":["text","image","audio"]}"""))
        assertEquals(false, model.image)
        assertEquals(false, model.audio)
        assertNull(model.tools)
        assertEquals(listOf("image","audio"), model.alternate)
        val p = Profile(model = "sample", catalog = listOf(model))
        assertEquals(p, Profile.read(p.json()))
        val v = Preferences(voice = VoiceSettings(chatAudio = true, sttModel = "test"), hideHosts = true)
        assertEquals(v, Preferences.read(v.json()))
        val m = Message(role = Role.Assistant, usage = Usage(10,11,0,3), cards = listOf(ToolCard("a","test","{}")), firstTokenMs = 8)
        assertEquals(m, Message.read(m.json()))
    }
}
