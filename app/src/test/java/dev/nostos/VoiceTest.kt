package dev.nostos

import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.tools.*
import dev.nostos.voice.*
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.*
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

private fun frame(level: Int) = Buffer().apply { repeat(FRAME_SIZE/2) { writeShortLe(level) } }.readByteArray()

private class AudioProbe : VoiceDevice {
    var input: ((ByteArray) -> Unit)? = null
    lateinit var focusLost: () -> Unit
    var released = false
    var played = 0
    val players = mutableListOf<Player>()
    var autoDrain = true
    inner class Player(val firstFrame: () -> Unit) : Playback {
        val gate = CompletableDeferred<Unit>()
        var stopped = false
        var size = 0
        var heard: Pcm? = null
        override fun enqueue(format: Pcm, bytes: ByteArray) {
            if (size == 0) firstFrame()
            size += bytes.size
            heard = format
        }
        override suspend fun drain() { if (!autoDrain) gate.await() }
        override fun interrupt(): Int {
            stopped = true
            gate.complete(Unit)
            return playedMs
        }
        override val playedMs get() = played
    }
    override fun begin(onLoss: () -> Unit, routes: (List<Route>, Int?) -> Unit) {
        focusLost = onLoss
        routes(listOf(Route(1,"Speaker"),Route(2,"Bluetooth")),1)
    }
    override fun select(id: Int) = id in 1..2
    override fun listen(scope: CoroutineScope, onFrame: (ByteArray) -> Unit) { input = onFrame }
    override fun silence() { input = null }
    override fun playback(scope: CoroutineScope, firstFrame: () -> Unit) = Player(firstFrame).also { players.add(it) }
    override fun release() { released = true; silence() }
    suspend fun audio(n: Int = 18, level: Int = 1800) {
        val bytes = frame(level)
        repeat(n) { requireNotNull(input).invoke(bytes) }
        yield()
    }
}

private class Journal(private val ask: suspend (String) -> Message = { error("Unexpected generation") }) : VoiceJournal {
    val entries = linkedMapOf<String,Message>()
    override fun write(message: Message) { entries[message.id] = message }
    override suspend fun generate(text: String) = ask(text)
}

private suspend fun eventually(condition: () -> Boolean) = withTimeout(6000) {
    while (!condition()) delay(5)
}

class VoiceTest {
    private val transport = Transport()
    private val stateLog = mutableListOf<VoiceUi>()
    private val latest get() = stateLog.last()
    private val audio = AudioProbe()


    @Test fun realtimeRefusesFormatVadAndSilentTruncationChanges() {
        val f = obj("type" to "audio/pcm","rate" to RATE)
        val input = obj("format" to f, "turn_detection" to JSONObject.NULL)
        val session = obj("audio" to obj("input" to input,"output" to obj("format" to f)), "truncation" to "disabled")
        Realtime.confirm(session)
        f.put("channels",2)
        assertThrows(Problem::class.java) { Realtime.confirm(session) }
        f.put("channels",1).put("rate",16000)
        assertThrows(Problem::class.java) { Realtime.confirm(session) }
        f.put("rate",RATE)
        input.put("turn_detection",obj("type" to "server_vad"))
        assertThrows(Problem::class.java) { Realtime.confirm(session) }
        input.put("turn_detection",JSONObject.NULL)
        session.put("truncation","auto")
        assertThrows(Problem::class.java) { Realtime.confirm(session) }
        session.remove("truncation")
        assertThrows(Problem::class.java) { Realtime.confirm(session) }
    }

    @Test fun realtimeReconnectStartsFreshAndTruncatesUsingPlayedSamples() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            val v = VoiceSettings(mode = VoiceMode.Realtime, realtime = p.id, realtimeModel = "Live test",
                transcription = "Listen")
            server.enqueue(MockResponse().setResponseCode(403))
            val rejected = create(v,p)
            try {
                rejected.start()
                eventually { latest.phase == Phase.Disconnected }
                assertNull(audio.input)
                assertTrue(audio.released)
                assertEquals(1,server.requestCount)
            } finally { rejected.end() }
            val sent = CopyOnWriteArrayList<JSONObject>()
            val peer = object : WebSocketListener() {
                var turn = 0
                var n = 0
                var answer = false
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"type":"session.created"}""")
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val j = JSONObject(text)
                    sent.add(j)
                    fun send(type: String, vararg fields: Pair<String,Any?>) {
                        webSocket.send(obj("type" to type,*fields).toString())
                    }
                    when (j.str("type")) {
                        "session.update" -> send("session.updated","session" to j.getJSONObject("session"))
                        "input_audio_buffer.commit" -> {
                            turn++
                            answer = turn > 1
                            send("input_audio_buffer.committed","item_id" to "q$turn")
                            send("conversation.item.input_audio_transcription.completed","item_id" to "q$turn",
                                "transcript" to "Request $turn")
                        }
                        "conversation.item.create" -> answer = true
                        "response.create" -> {
                            val id = "r${++n}"
                            send("response.created","response" to obj("id" to id))
                            if (!answer) {
                                val call = obj("type" to "function_call","id" to "item","call_id" to "live-action",
                                    "name" to "calculator","arguments" to "")
                                send("response.output_item.added","response_id" to id,"item" to call)
                                val raw = """{"operation":"multiply","a":7,"b":6}"""
                                raw.chunked(3).forEach {
                                    send("response.function_call_arguments.delta","response_id" to id,
                                        "call_id" to "live-action","delta" to it)
                                }
                                send("response.done","response" to obj("id" to id, "status" to "completed", "output" to JSONArray().put(call)))
                            } else {
                                send("response.output_audio_transcript.delta","response_id" to id,"delta" to "Forty two")
                                send("response.output_audio.delta","response_id" to id,"item_id" to "a$turn",
                                    "content_index" to 0, "delta" to Base64.getEncoder().encodeToString(ByteArray(48000)))
                                if (turn == 1) send("response.done","response" to obj("id" to id,"status" to "completed","output" to JSONArray()))
                            }
                        }
                        "conversation.item.truncate" -> send("conversation.item.truncated","item_id" to j.str("item_id"))
                    }
                }
            }
            server.enqueue(MockResponse().withWebSocketUpgrade(peer))
            val journal = Journal()
            val session = create(v,p,journal = journal)
            try {
                session.start()
                eventually { latest.phase == Phase.Ready }
                assertEquals(listOf("session.update"),sent.map { it.str("type") })
                session.push()
                audio.audio()
                session.releasePush()
                eventually { latest.phase == Phase.Ready && latest.turns == 1 }
                val item = sent.single { it.str("type") == "conversation.item.create" }.getJSONObject("item")
                assertEquals("function_call_output",item.str("type"))
                assertEquals("live-action",item.str("call_id"))
                assertEquals("42",item.str("output"))
                assertEquals("Request 1",journal.entries.values.first().text)
                assertEquals(latest.turnId,journal.entries.values.first().turnId)
                assertEquals(latest.turnId,journal.entries.values.last().turnId)
                assertTrue(latest.turnId.isNotBlank())
                assertEquals("Forty two",journal.entries.values.last().text)
                assertEquals(Status.Complete,journal.entries.values.last().status)
                audio.autoDrain = false
                audio.played = 173
                session.push()
                audio.audio()
                session.releasePush()
                eventually { latest.phase == Phase.Speaking && latest.turns == 2 }
                session.interrupt()
                assertEquals(Phase.Ready,latest.phase)
                assertTrue(audio.players.last().stopped)
                assertEquals(Status.Interrupted,journal.entries.values.last().status)
                eventually { sent.any { it.str("type") == "conversation.item.truncate" } }
                val truncate = sent.single { it.str("type") == "conversation.item.truncate" }
                assertEquals("a2", truncate.str("item_id"))
                assertEquals(173,truncate.getInt("audio_end_ms"))
                assertEquals(1,sent.count { it.str("type") == "response.cancel" })
                assertEquals(2,sent.count { it.str("type") == "input_audio_buffer.commit" })
                assertEquals(2,server.requestCount)
                val handshakes = List(2) { server.takeRequest() }
                assertTrue(handshakes.all { it.path == "/nested/test/v1/realtime?model=Live%20test" })
            } finally { session.end() }
            assertNull(audio.input)
            assertFalse(latest.active)
            assertTrue(audio.released)
        }
    }

    @Test fun waveHeaderAlignmentLevelsAndSpeakableText() {
        for (format in listOf(Pcm(48000), Pcm(16000,2), Pcm())) {
            val data = frame(-1333)
            assertEquals(1333,Wave.rms(data))
            val source = Buffer().write(Wave.wrap(data,format))
            val (decoded,length) = Wave.header(source)
            assertEquals(format, decoded)
            assertEquals(data.size.toLong(),length)
            assertArrayEquals(data, source.readByteArray())
        }
        val invalid = Wave.wrap(frame(500))
        invalid[34] = 8
        assertThrows(Problem::class.java) { Wave.header(Buffer().write(invalid)) }
        assertThrows(Problem::class.java) { Wave.header(Buffer().write(Wave.wrap(frame(1),Pcm(96000)))) }
        assertEquals("42", speakable("**42**"))
        assertFalse("program" in speakable("```dev\nprogram\n```"))
    }

    @Test fun noiseFloorIgnoresShortBurstsAndRequiresTrailingQuiet() {
        val gate = VoiceGate(800)
        repeat(120) { assertEquals(VoiceGate.Edge.None,gate.accept(740)) }
        repeat(5) { assertEquals(VoiceGate.Edge.None,gate.accept(3200)) }
        assertEquals(VoiceGate.Edge.None,gate.accept(640))
        repeat(5) { assertEquals(VoiceGate.Edge.None,gate.accept(2800)) }
        assertEquals(VoiceGate.Edge.Start,gate.accept(2800))
        repeat(35) { assertEquals(VoiceGate.Edge.None,gate.accept(0)) }
        assertEquals(VoiceGate.Edge.End,gate.accept(0))
        assertFalse(gate.speaking)
    }

    private fun CoroutineScope.create(
        settings: VoiceSettings, p: Profile, stt: Profile? = null, tts: Profile? = null,
        journal: VoiceJournal = Journal(), tools: ToolKit = kit(transport),
    ) = VoiceSession(this,VoiceConfig(settings,Chat(profileId = p.id, model = p.model),p,stt,tts),
        audio,transport,tools,journal) { stateLog.add(it) }

    @Test fun mutedCancelledTooShortAndLostFocusDoNotSend() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            val call = create(VoiceSettings(), p,p,p)
            try {
                call.start()
                assertEquals(Phase.Ready,latest.phase)
                assertNull(audio.input)
                call.push()
                audio.audio(2)
                call.releasePush()
                assertFalse(latest.hasMic)
                call.push()
                audio.audio()
                call.cancelPush()
                assertFalse(latest.hasMic)
                call.push()
                audio.audio()
                call.mute()
                call.releasePush()
                assertTrue(latest.muted)
                call.push()
                assertNull(audio.input)
                call.mute()
                call.selectRoute(77)
                assertTrue("unavailable" in latest.note)
                call.push()
                assertNotNull(audio.input)
                audio.focusLost()
                assertTrue(audio.released)
                assertFalse(latest.active)
                assertNull(audio.input)
                assertEquals(0,server.requestCount)
            } finally { call.end() }
        }
    }

    private fun wave() = MockResponse().setHeader("Content-Type","audio/wav")
        .setChunkedBody(Buffer().write(Wave.wrap(ByteArray(23040), Pcm(48000))),731)

    @Test fun separateTranscriptionChatAndSpeechTwoTurnsWithToolAndBargeIn() = runBlocking {
        MockWebServer().use { mic ->
            MockWebServer().use { model ->
                MockWebServer().use { speech ->
                    val p = model.profile()
                    val stt = mic.profile()
                    val tts = speech.profile()
                    mic.enqueue(mockJson("""{"text":"Calculate six times seven"}"""))
                    mic.enqueue(mockJson("""{"text":"Repeat it"}"""))
                    val args = """{"operation":"multiply","a":6,"b":7}"""
                    val action = obj("index" to 0,"function" to obj("name" to "calculator","arguments" to args),
                        "id" to "calc", "type" to "function")
                    model.enqueue(mockStream(obj("choices" to JSONArray().put(obj("delta" to obj("tool_calls" to JSONArray().put(action)),
                        "finish_reason" to "tool_calls"))),"[DONE]"))
                    repeat(2) {
                        model.enqueue(mockStream("""{"choices":[{"delta":{"content":"**42**"},"finish_reason":"stop"}]}""","[DONE]"))
                        speech.enqueue(wave())
                    }
                    val v = VoiceSettings(stt = stt.id, tts = tts.id, ttsModel = "Synth", sttModel = "Listen")
                    val tools = kit(transport)
                    val chat = Chat(profileId = p.id, model = p.model)
                    val history = mutableListOf<Message>()
                    val journal = Journal { text ->
                        history.add(Message(role = Role.User,text = text))
                        ChatEngine(transport).generate(p,chat,history,Message(role = Role.Assistant,voice = true),tools) {}
                            .message.copy(status = Status.Playing).also { history.add(it) }
                    }
                    val call = create(v,p,stt,tts,journal,tools)
                    try {
                        call.start()
                        call.push()
                        audio.audio()
                        call.releasePush()
                        eventually { latest.phase == Phase.Ready && latest.turns == 1 }
                        val complete = journal.entries.values.single()
                        assertEquals("42",complete.cards.single().result)
                        assertEquals(Status.Complete, complete.status)
                        assertEquals(23040,audio.players.single().size)
                        assertEquals(Pcm(48000),audio.players.single().heard)
                        assertNotNull(latest.firstAudioMs)
                        audio.autoDrain = false
                        call.push()
                        audio.audio()
                        call.releasePush()
                        eventually { latest.phase == Phase.Speaking && latest.turns == 2 }
                        call.push()
                        assertTrue(audio.players.last().stopped)
                        assertEquals(Phase.Capturing,latest.phase)
                        assertEquals(Status.Interrupted,journal.entries.values.last().status)
                        call.cancelPush()
                        assertEquals(2,mic.requestCount)
                        assertEquals(3,model.requestCount)
                        assertEquals(2,speech.requestCount)
                        val recognition = mic.takeRequest()
                        assertEquals("/nested/test/v1/audio/transcriptions",recognition.path)
                        assertTrue("RIFF" in recognition.body.readUtf8())
                        val spoken = speech.takeRequest()
                        assertEquals("/nested/test/v1/audio/speech",spoken.path)
                        val body = JSONObject(spoken.body.readUtf8())
                        assertEquals("42",body.str("input"))
                        assertEquals("Synth",body.str("model"))
                        assertEquals("wav",body.str("response_format"))
                        val first = JSONObject(model.takeRequest().body.readUtf8()).toString()
                        assertTrue("Calculate six" in first)
                        assertFalse("audio" in first)
                        assertTrue("tool_call_id" in model.takeRequest().body.readUtf8())
                    } finally { call.end() }
                    assertTrue(audio.released)
                    assertNull(audio.input)
                }
            }
        }
    }


    @Test fun reviewedTranscriptCanBeDiscardedOrCorrectedBeforeAgentSeesIt() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            repeat(2) { server.enqueue(mockJson("""{"text":"uncertain transcript"}""")) }
            server.enqueue(wave())
            val received = mutableListOf<String>()
            val journal = Journal {
                received.add(it)
                Message(role = Role.Assistant,text = "Ready",voice = true,status = Status.Playing)
            }
            val settings = VoiceSettings(reviewTranscript = true, ttsModel = "Synth")
            val session = create(settings,p,p,p,journal)
            try {
                session.start()
                repeat(2) { n ->
                    session.push()
                    audio.audio()
                    session.releasePush()
                    eventually { latest.phase == Phase.Reviewing }
                    assertNull(audio.input)
                    assertEquals("uncertain transcript",latest.reviewText)
                    assertTrue(received.isEmpty())
                    session.reviewTranscript(if (n == 0) null else "Corrected request")
                    eventually { latest.phase == Phase.Ready }
                    assertTrue(latest.reviewText.isEmpty())
                }
                assertEquals(listOf("Corrected request"),received)
                assertEquals(3,server.requestCount)
            } finally { session.end() }
        }
    }

    @Test fun noImplicitSynthesisModel() {
        MockWebServer().use { server ->
            val p = server.profile()
            assertThrows(Problem::class.java) {
                runBlocking { Speech(transport).synthesize(p,VoiceSettings(),"Test") { _, _ -> fail() } }
            }
            assertEquals(0,server.requestCount)
        }
    }

    @Test fun handsFreeEndsAtSilenceAndTranscriptionFailureNeverFallsBack() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            server.enqueue(MockResponse().setResponseCode(401))
            val call = create(VoiceSettings(handsFree = true),p,p,p)
            try {
                call.start()
                assertEquals(Phase.Listening,latest.phase)
                call.mute()
                assertNull(audio.input)
                call.mute()
                audio.audio(10)
                assertEquals(Phase.Capturing,latest.phase)
                audio.audio(36,0)
                eventually { latest.phase == Phase.Disconnected }
                assertTrue(latest.note.contains("401"))
                assertTrue(audio.released)
                assertNull(audio.input)
                assertEquals(1,server.requestCount)
            } finally { call.end() }
        }
    }

    @Test fun optInChatAudioUsesWavAndRawSpeechChecksAlignment() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            server.enqueue(mockJson("""{"choices":[{"message":{"content":"Transcribed"}}]}"""))
            val speech = Speech(transport)
            assertEquals("Transcribed",speech.transcribe(p,"Listen",ByteArray(16000),chatAudio = true))
            val r = server.takeRequest()
            assertEquals("/nested/test/v1/chat/completions",r.path)
            val parts = JSONObject(r.body.readUtf8()).getJSONArray("messages").getJSONObject(0).getJSONArray("content")
            val encoded = parts.getJSONObject(1).getJSONObject("input_audio")
            assertEquals("wav",encoded.str("format"))
            assertEquals(16044,Base64.getDecoder().decode(encoded.str("data")).size)
            server.enqueue(MockResponse().setHeader("Content-Type","audio/pcm").setBody(Buffer().write(frame(7))))
            val v = VoiceSettings(rawPcm = true, defaultSpeech = true)
            speech.synthesize(p,v,"Test") { format, bytes -> assertEquals(Pcm(),format); assertEquals(7,Wave.rms(bytes)) }
            server.enqueue(MockResponse().setHeader("Content-Type","audio/pcm").setBody("odd"))
            assertThrows(Problem::class.java) { runBlocking { speech.synthesize(p,v,"Test") { _, _ -> fail() } } }
            Unit
        }
    }
}
