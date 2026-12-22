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
import kotlin.math.sin

private fun frame(level: Int) = Buffer().apply { repeat(FRAME_SIZE/2) { writeShortLe(level) } }.readByteArray()

private class AudioProbe : VoiceDevice {
    var input: ((ByteArray) -> Unit)? = null
    lateinit var focusLost: () -> Unit
    lateinit var blocked: () -> Unit
    var released = false
    var played = 0
    val players = mutableListOf<Player>()
    var autoDrain = true
    inner class Player(duplex: Boolean, val firstFrame: () -> Unit) : Playback {
        private val reference = if (duplex) SpeakerReference() else null
        override fun isEcho(frame: ByteArray) = reference?.matches(frame, playedMs) == true
        val gate = CompletableDeferred<Unit>()
        var stopped = false
        var size = 0
        var heard: Pcm? = null
        override fun enqueue(format: Pcm, bytes: ByteArray) {
            if (size == 0) firstFrame()
            reference?.append(format, bytes, 0, bytes.size)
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
    override fun listen(scope: CoroutineScope, onBlocked: () -> Unit, onFrame: (ByteArray) -> Unit) {
        blocked = onBlocked
        input = onFrame
    }
    override fun silence() { input = null }
    override fun playback(scope: CoroutineScope, duplex: Boolean, firstFrame: () -> Unit) =
        Player(duplex, firstFrame).also { players.add(it) }
    override fun release() { released = true; silence() }
    suspend fun audio(n: Int = 18, level: Int = 1800) {
        val bytes = frame(level)
        repeat(n) { requireNotNull(input).invoke(bytes) }
        yield()
    }
}

private class Journal(private val ask: suspend (String) -> Message = { error("Unexpected generation") }) : VoiceJournal {
    val entries = linkedMapOf<String,Message>()
    val recordings = linkedMapOf<String, Pair<Int, Boolean>>()
    override fun audio(id: String, format: Pcm, chunks: List<ByteArray>, partial: Boolean) {
        recordings[id] = chunks.sumOf { it.size } to partial
    }
    val used = mutableListOf<Triple<String, Service, String>>()
    override fun used(server: Profile, service: Service, model: String, voice: String) {
        used.add(Triple(server.id, service, model))
    }
    override fun write(message: Message) { entries[message.id] = message }
    override suspend fun generate(text: String) = ask(text)
}

private suspend fun eventually(condition: () -> Boolean) = withTimeout(6000) {
    while (!condition()) delay(5)
}

/** A controllable peer. No event is acknowledged on a timer. */
private class InterruptionPeer(
    val completeFirst: Boolean = false,
    val delayCreation: Boolean = false,
    val toolBeforeDelay: Boolean = false,
    val search: Boolean = false,
) : WebSocketListener() {
    private lateinit var socket: WebSocket
    val requests = CopyOnWriteArrayList<JSONObject>()
    fun count(type: String) = requests.count { it.str("type") == type }
    private fun send(type: String, vararg fields: Pair<String, Any?>) {
        socket.send(obj("type" to type, *fields).toString())
    }
    override fun onOpen(webSocket: WebSocket, response: Response) {
        socket = webSocket
        send("session.created")
    }
    fun created(id: String) = send("response.created", "response" to obj("id" to id))
    fun done(id: String, state: String) = send("response.done", "response" to
        obj("id" to id, "status" to state, "output" to JSONArray()))
    fun delta(id: String) = send("response.output_audio.delta", "response_id" to id, "item_id" to "audio-$id",
        "content_index" to 0, "delta" to Base64.getEncoder().encodeToString(ByteArray(9_600)))
    // A transcript following an acknowledgement lets the test know it reached the session.
    fun transcript() = send("conversation.item.input_audio_transcription.completed",
        "item_id" to "user-1", "transcript" to "First question")
    override fun onMessage(webSocket: WebSocket, text: String) {
        val event = JSONObject(text)
        requests.add(event)
        when (val type = event.str("type")) {
            "session.update" -> send("session.updated", "session" to event.getJSONObject("session"))
            "input_audio_buffer.commit" -> send("input_audio_buffer.committed", "item_id" to "user-${count(type)}")
            "response.create" -> {
                val n = count(type)
                if (search && n == 1) {
                    created("r1")
                    val action = obj("type" to "function_call", "call_id" to "web1", "name" to "web_search",
                        "arguments" to """{"query":"postal train"}""")
                    send("response.done", "response" to obj("id" to "r1", "status" to "completed",
                        "output" to JSONArray().put(action)))
                    return
                }
                if (toolBeforeDelay && n == 1) {
                    created("r1")
                    val action = obj("type" to "function_call", "call_id" to "calc1", "name" to "calculator",
                        "arguments" to """{"operation":"multiply","a":7,"b":6}""")
                    send("response.done", "response" to obj("id" to "r1", "status" to "completed",
                        "output" to JSONArray().put(action)))
                    return
                }
                if (toolBeforeDelay && n == 2) return
                if (n == 1 && delayCreation) return
                created("r$n")
                delta("r$n")
                if (n > 1 || completeFirst) {
                    done("r$n", "completed")
                    if (n == 1) transcript()
                }
            }
            "conversation.item.truncate" -> send("error", "error" to obj("code" to "invalid_request",
                "event_id" to event.getString("event_id"), "message" to "Unknown event. Private details."))
        }
    }
}

class VoiceTest {
    private val transport = Transport()
    private val stateLog = mutableListOf<VoiceUi>()
    private val latest get() = stateLog.last()
    private val audio = AudioProbe()

    private suspend fun CoroutineScope.interruptedCall(
        peer: InterruptionPeer = InterruptionPeer(),
        cancelOnly: Boolean = true,
        check: suspend (VoiceSession, InterruptionPeer, Journal) -> Unit,
    ) {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().withWebSocketUpgrade(peer))
            val profile = server.profile()
            val voice = VoiceSettings(mode = VoiceMode.Realtime, realtime = profile.id, realtimeModel = "Live",
                handsFree = false, transcription = "Listen")
            val journal = Journal()
            val settings = if (cancelOnly) voice.copy(cancelOnlyScope = profile.realtimeScope(voice)) else voice
            val call = create(settings, profile, journal = journal)
            try {
                call.start()
                eventually { latest.phase == Phase.Ready }
                audio.autoDrain = false
                call.push()
                audio.audio()
                call.releasePush()
                eventually {
                    when {
                        peer.toolBeforeDelay -> peer.count("response.create") == 2
                        peer.delayCreation -> peer.count("response.create") == 1
                        peer.completeFirst -> journal.entries.values.first().text == "First question" && latest.phase == Phase.Speaking
                        else -> latest.phase == Phase.Speaking
                    }
                }
                call.interrupt()
                assertEquals(Status.Interrupted, journal.entries.values.last().status)
                audio.autoDrain = true
                check(call, peer, journal)
                assertEquals(1, server.requestCount)
            } finally { call.end() }
        }
    }

    @Test fun cancelOnlyWaitsForTheMatchingTurnAndKeepsEarlyWordsLocal() = runBlocking {
        interruptedCall { call, peer, journal ->
            eventually { peer.count("response.cancel") == 1 }
            val first = peer.count("input_audio_buffer.append")
            peer.done("unrelated", "cancelled")
            call.push()
            audio.audio(17)
            peer.delta("r1")
            peer.done("r1", "cancelled")
            peer.transcript()
            eventually { journal.entries.values.first().text == "First question" }
            assertEquals(first, peer.count("input_audio_buffer.append"))
            call.releasePush()
            eventually { latest.turns == 2 && latest.phase == Phase.Ready }
            val followup = peer.requests.filter { it.str("type") == "input_audio_buffer.append" }.drop(first)
            assertEquals(17 * FRAME_SIZE, followup.sumOf { Base64.getDecoder().decode(it.str("audio")).size })
            assertEquals(2, peer.count("input_audio_buffer.commit"))
            assertEquals(0, peer.count("conversation.item.truncate"))
            assertEquals(2, audio.players.size)
            assertEquals(Status.Complete, journal.entries.values.last().status)
            assertTrue(journal.entries.values.elementAt(1).note.contains("didn’t hear"))
        }
    }

    @Test fun failedRealtimeSearchUsesAFixedNoticeAndTheNextQuestionStillWorks() = runBlocking {
        for (speak in listOf(false, true)) MockWebServer().use { server ->
            val peer = InterruptionPeer(search = true)
            server.enqueue(MockResponse().withWebSocketUpgrade(peer))
            if (speak) server.enqueue(MockResponse().setHeader("Content-Type", "audio/pcm").setBody(Buffer().write(frame(7))))
            val p = server.profile()
            val v = VoiceSettings(mode = VoiceMode.Realtime, realtime = p.id, realtimeModel = "Live", handsFree = false,
                tts = p.id, ttsModel = "Narrate", rawPcm = true)
            val journal = Journal()
            val call = create(v, p, tts = if (speak) p else null, journal = journal, tools = unavailableSearch(transport))
            try {
                call.start()
                eventually { latest.phase == Phase.Ready }
                call.push()
                audio.audio()
                call.releasePush()
                eventually { latest.phase == Phase.Ready && latest.turns == 1 && peer.count("conversation.item.create") == 1 }
                val reply = journal.entries.values.last()
                assertEquals("Rate limited", reply.cards.single().stage)
                assertTrue("couldn’t verify" in latest.note)
                assertEquals(reply.text, latest.note)
                assertEquals(Status.Complete, reply.status)
                assertEquals(1, peer.count("response.create"))
                server.takeRequest()
                if (speak) {
                    val body = JSONObject(server.takeRequest().body.readUtf8())
                    assertEquals(reply.text, body.str("input"))
                    assertFalse("postal train" in body.toString())
                    assertTrue(reply.id in journal.recordings)
                } else assertEquals(1, server.requestCount)
                call.push()
                audio.audio()
                call.releasePush()
                eventually { latest.phase == Phase.Ready && latest.turns == 2 }
                assertEquals(2, peer.count("response.create"))
                assertTrue(latest.note.isEmpty())
            } finally { call.end() }
        }
    }

    @Test fun interruptionAfterAToolTargetsItsPendingReplyAndDoesNotRepeatTheAction() = runBlocking {
        interruptedCall(InterruptionPeer(toolBeforeDelay = true)) { call, peer, journal ->
            eventually { peer.count("response.cancel") == 1 }
            assertEquals(1, peer.count("conversation.item.create"))
            assertEquals(1, journal.entries.values.last().cards.size)
            peer.created("r2")
            peer.done("r2", "cancelled")
            peer.transcript()
            eventually { journal.entries.values.first().text == "First question" }
            call.push()
            audio.audio()
            call.releasePush()
            eventually { latest.phase == Phase.Ready || latest.phase == Phase.Disconnected }
            assertEquals(Phase.Ready, latest.phase)
            assertEquals(2, latest.turns)
            assertEquals(3, peer.count("response.create"))
            assertEquals(1, peer.count("conversation.item.create"))
            assertEquals(Status.Complete, journal.entries.values.last().status)
        }
    }

    @Test fun anUnconfirmedCancelCannotReceiveOrCommitAnotherUtterance() = runBlocking {
        interruptedCall(InterruptionPeer(delayCreation = true)) { call, peer, _ ->
            eventually { peer.count("response.cancel") == 1 }
            val frames = peer.count("input_audio_buffer.append")
            call.push()
            peer.created("r1")
            peer.delta("r1")
            audio.audio()
            call.releasePush()
            eventually { latest.phase == Phase.Disconnected }
            assertEquals("Realtime interruption", latest.failure?.stage)
            assertEquals(frames, peer.count("input_audio_buffer.append"))
            assertEquals(1, peer.count("input_audio_buffer.commit"))
            assertTrue(audio.players.isEmpty())
            assertTrue(audio.released)
        }
    }

    @Test fun cancelOnlyAfterGenerationStopsPlaybackWithoutCancellingTheNextRequest() = runBlocking {
        interruptedCall(InterruptionPeer(completeFirst = true)) { call, peer, _ ->
            assertTrue(audio.players.single().stopped)
            call.push()
            audio.audio()
            call.releasePush()
            eventually { latest.turns == 2 && latest.phase == Phase.Ready }
            assertEquals(0, peer.count("response.cancel"))
            assertEquals(0, peer.count("conversation.item.truncate"))
            assertEquals(2, peer.count("response.create"))
        }
    }

    @Test fun aRejectedTrimStopsTheCallAndIdentifiesTheSettingWithoutChangingIt() = runBlocking {
        interruptedCall(cancelOnly = false) { _, peer, _ ->
            eventually { latest.phase == Phase.Disconnected }
            val issue = requireNotNull(latest.failure)
            assertEquals("Realtime interruption", issue.stage)
            assertEquals(Service.Realtime, issue.service)
            assertTrue(issue.explanation.contains("Cancel without trimming"))
            assertFalse(issue.explanation.contains("Private details"))
            assertEquals(1, peer.count("response.cancel"))
            assertEquals(1, peer.count("conversation.item.truncate"))
            assertEquals(1, peer.count("response.create"))
            assertTrue(audio.released)
        }
    }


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
            val v = VoiceSettings(handsFree = false, mode = VoiceMode.Realtime, realtime = p.id, realtimeModel = "Live test",
                transcription = "Listen", prewarm = setOf(PrewarmTarget(p.id, p.model)))
            server.enqueue(MockResponse().setResponseCode(403))
            val rejected = create(v,p)
            try {
                rejected.start()
                eventually { latest.phase == Phase.Disconnected }
                assertNull(audio.input)
                assertTrue(audio.released)
                assertEquals(1,server.requestCount)
                assertEquals(Service.Realtime, latest.failure?.service)
                assertEquals(403, latest.failure?.status)
                assertEquals("Realtime connection", latest.failure?.stage)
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
                                send("response.output_audio_transcript.done","response_id" to id,"transcript" to "Checking.")
                                send("response.output_audio.delta","response_id" to id,"item_id" to "intro",
                                    "content_index" to 0, "delta" to Base64.getEncoder().encodeToString(ByteArray(9600)))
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
                                send("response.output_audio_transcript.done","response_id" to id,"transcript" to "Forty two")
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
                assertTrue(sent.single().getJSONObject("session").str("instructions").contains("one short sentence"))
                audio.autoDrain = false
                session.push()
                audio.audio()
                session.releasePush()
                // Socket and playback callbacks are independent. The first
                // player must have actually reported onset before we drain it.
                eventually { latest.phase == Phase.Tool && audio.players.size == 1 && latest.firstAudioMs != null }
                assertFalse(sent.any { it.str("type") == "conversation.item.create" })
                val onset = checkNotNull(latest.firstAudioMs)
                audio.autoDrain = true
                audio.players.single().gate.complete(Unit)
                eventually { latest.phase == Phase.Ready && latest.turns == 1 }
                val item = sent.single { it.str("type") == "conversation.item.create" }.getJSONObject("item")
                assertEquals("function_call_output",item.str("type"))
                assertEquals("live-action",item.str("call_id"))
                assertEquals("42",item.str("output"))
                assertEquals("Request 1",journal.entries.values.first().text)
                assertEquals(latest.turnId,journal.entries.values.first().turnId)
                assertEquals(latest.turnId,journal.entries.values.last().turnId)
                assertTrue(latest.turnId.isNotBlank())
                assertEquals(listOf(Triple(p.id, Service.Realtime, v.realtimeModel)), journal.used)
                assertEquals(2, audio.players.size)
                assertEquals(onset, latest.firstAudioMs)
                assertEquals("Checking. Forty two", journal.entries.values.last().text)
                assertEquals(57_600 to false, journal.recordings[journal.entries.values.last().id])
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
                assertEquals(48_000 to true, journal.recordings[journal.entries.values.last().id])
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
        val gate = VoiceGate(800, 720)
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

    @Test fun approvalAcceptsOnlyACompleteUnambiguousPhrase() {
        for (answer in listOf("yes", " YES! ", "Yes please.", "Yes, please.", "Allow once.")) {
            assertEquals(answer, true, spokenDecision(answer))
        }
        for (answer in listOf("No!", "No, thanks.", "No thanks", "DENY", "Cancel.")) {
            assertEquals(answer, false, spokenDecision(answer))
        }
    }

    @Test fun questionsInterruptedSentencesAndQuotedInstructionsDoNotGrantConsent() {
        for (answer in listOf("", "Yes?", "yes...", "yes,", "not yes", "No, yes", "yes, no",
            "Yes, but wait.", "Say yes", "“Yes”", "Allow once?", "yes\nno", "yes, please deny it")) {
            assertNull(answer, spokenDecision(answer))
        }
    }

    @Test fun prewarmRequiresOptInForThisEndpointAndModel() {
        val chat = Chat(profileId = "desk", model = "Orion")
        val defaults = VoiceSettings.read(obj("reviewTranscript" to true))
        assertFalse(defaults.prewarms(chat))
        val selected = defaults.withPrewarm(chat, true)
        val restored = VoiceSettings.read(JSONObject(selected.json().toString()))
        assertTrue(restored.prewarms(chat.copy(id = uid())))
        assertFalse(restored.prewarms(chat.copy(model = "Cirrus")))
        assertFalse(restored.prewarms(chat.copy(profileId = "laptop")))
        assertFalse(restored.prewarms(chat.copy(realtime = true)))
        assertFalse(restored.copy(mode = VoiceMode.Realtime).prewarms(chat))
        assertEquals(defaults, restored.withPrewarm(chat, false))
    }

    @Test fun prewarmAtStartUsesOnlyCurrentModelAndNeverEntersHistory() = runBlocking {
        MockWebServer().use { server ->
            MockWebServer().use { audioServer ->
                val p = server.profile().copy(credential = "chat-ref")
                val audioProfile = audioServer.profile()
                val chat = Chat(profileId = p.id, model = "Cirrus", draft = "Unsent",
                    controls = Controls(instructions = "Custom directions", maxOutput = 512),
                    attachment = Attachment(Kind.Text, "file", "text/plain", "Unsent file"))
                val v = VoiceSettings(handsFree = false, ttsModel = "Synth").withPrewarm(chat, true)
                val scoped = Transport { base, ref -> if (p.base == base && ref == p.credential) "test" else "" }
                val journal = Journal()
                server.enqueue(mockJson("""{"choices":[{"message":{"content":""},"finish_reason":"length"}]}"""))
                val call = VoiceSession(this, VoiceConfig(v, chat, p, audioProfile, audioProfile), audio, scoped,
                    kit(scoped), journal) { stateLog.add(it) }
                try {
                    assertEquals(0, server.requestCount)
                    call.start()
                    assertEquals(Phase.Ready, latest.phase)
                    assertNull(audio.input)
                    assertEquals(0, server.requestCount)
                    call.push()
                    eventually { latest.prewarm.startsWith("Pre-warm reply") }
                    val request = server.takeRequest()
                    assertEquals("/nested/test/v1/chat/completions", request.path)
                    assertEquals("Bearer test", request.getHeader("Authorization"))
                    val body = JSONObject(request.body.readUtf8())
                    assertEquals(setOf("messages", "model", "stream", "max_tokens"), body.keys().asSequence().toSet())
                    assertEquals("Cirrus", body.str("model"))
                    assertEquals(1, body.getInt("max_tokens"))
                    assertFalse(body.getBoolean("stream"))
                    val only = body.getJSONArray("messages").objects().single()
                    assertEquals(setOf("role", "content"), only.keys().asSequence().toSet())
                    assertEquals("user", only.str("role"))
                    assertEquals("Hi", only.str("content"))
                    assertTrue(journal.entries.isEmpty())
                    assertEquals(0, latest.turns)
                    call.push()
                    audio.audio()
                    call.cancelPush()
                    assertTrue(latest.prewarm.isEmpty())
                    assertEquals(1, server.requestCount)
                    assertEquals(0, audioServer.requestCount)
                } finally { call.end() }
            }
        }
    }

    @Test fun responsesPrewarmIsStatelessAndAcceptsAOneTokenCutoff() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile(Protocol.Responses)
            server.enqueue(mockJson("""{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[]}"""))
            transport.prewarm(p, p.model)
            val request = server.takeRequest()
            assertEquals("/nested/test/v1/responses", request.path)
            val body = JSONObject(request.body.readUtf8())
            assertEquals(setOf("input", "model", "max_output_tokens", "stream", "store"), body.keys().asSequence().toSet())
            assertEquals(1, body.getInt("max_output_tokens"))
            assertFalse(body.getBoolean("store"))
            assertFalse(body.getBoolean("stream"))
            val only = body.getJSONArray("input").objects().single()
            assertEquals("message", only.str("type"))
            assertEquals("user", only.str("role"))
            assertEquals("Hi", only.str("content"))
        }
    }

    @Test fun prewarmRejectionAndUnexpectedToolNeverDisconnectOrRetry() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            val v = VoiceSettings(prewarm = setOf(PrewarmTarget(p.id, p.model)), handsFree = true)
            server.enqueue(MockResponse().setResponseCode(400))
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", server.url("/elsewhere")))
            server.enqueue(mockJson("""{"error":{"message":"test"}}"""))
            server.enqueue(mockJson("""{"choices":[{"message":{"tool_calls":[{}]},"finish_reason":"tool_calls"}]}"""))
            for (i in 1..4) {
                val journal = Journal()
                val session = create(v, p, p, p, journal)
                try {
                    session.start()
                    eventually { latest.prewarm == "Pre-warm unavailable" }
                    assertEquals(Phase.Listening, latest.phase)
                    assertTrue(latest.active && latest.hasMic)
                    assertTrue(journal.entries.isEmpty())
                    assertEquals(i, server.requestCount)
                } finally { session.end() }
            }
            val blocked = create(v, p.copy(trusted = false), p, p)
            try {
                blocked.start()
                eventually { latest.prewarm == "Pre-warm unavailable" }
                assertEquals(4, server.requestCount)
            } finally { blocked.end() }
        }
    }

    @Test fun stalledPrewarmNeverHoldsUpTranscriptionAndDoesNotRepeatBetweenTurns() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            val v = VoiceSettings(handsFree = false, ttsModel = "Synth", prewarm = setOf(PrewarmTarget(p.id, p.model)))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            repeat(2) {
                server.enqueue(mockJson("""{"text":"Hello"}"""))
                server.enqueue(wave())
            }
            val requests = mutableListOf<String>()
            val journal = Journal {
                requests.add(it)
                Message(role = Role.Assistant, text = "Ready", voice = true, status = Status.Playing)
            }
            val session = create(v, p, p, p, journal)
            try {
                session.start()
                assertEquals(0, server.requestCount)
                session.push()
                eventually { server.requestCount == 1 }
                repeat(2) { turn ->
                    session.push()
                    audio.audio()
                    session.releasePush()
                    eventually { latest.phase == Phase.Ready && latest.turns == turn + 1 }
                    assertTrue(latest.prewarm.isEmpty())
                }
                assertEquals(listOf("Hello", "Hello"), requests)
                assertEquals(5, server.requestCount)
                assertEquals(2, audio.players.size)
            } finally { session.end() }
        }
    }

    @Test fun losingFocusCancelsPendingPrewarmWithoutLateUiChanges() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            val v = VoiceSettings(handsFree = false, prewarm = setOf(PrewarmTarget(p.id, p.model)))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val session = create(v, p, p, p)
            try {
                session.start()
                assertEquals(0, server.requestCount)
                session.push()
                eventually { server.requestCount == 1 }
                audio.focusLost()
                yield()
                assertEquals(Phase.Ended, latest.phase)
                assertTrue(latest.prewarm.isEmpty())
                assertFalse(latest.active)
                assertTrue(audio.released)
            } finally { session.end() }
        }
    }

    @Test fun policySilencingDuringAHoldDiscardsSpeechEvenWhenThePointerLifts() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            val call = create(VoiceSettings(handsFree = false), p, p, p)
            try {
                call.start()
                call.push()
                audio.audio()
                val retired = audio.blocked
                call.cancelPush()
                call.push()
                audio.audio()
                retired()
                assertTrue(latest.hasMic)
                assertEquals(Phase.Capturing, latest.phase)
                audio.blocked()
                call.releasePush()
                call.push()
                yield()
                assertEquals(Phase.Disconnected, latest.phase)
                assertEquals("Microphone unavailable", latest.failure?.title)
                assertNull(latest.failure?.service)
                assertTrue(audio.released)
                assertFalse(latest.hasMic || latest.active)
                assertNull(audio.input)
                assertEquals(0, server.requestCount)
            } finally { call.end() }
        }
    }

    @Test fun mutedCancelledTooShortAndLostFocusDoNotSend() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            val call = create(VoiceSettings(handsFree = false), p,p,p)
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

    @Test fun approvedDeviceWebResultReturnsThroughChatAndOnlyTheAnswerIsSpoken() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            val settings = VoiceSettings(handsFree = false, stt = p.id, tts = p.id, ttsModel = "Narrate")
            val controls = Controls(device = DeviceAccess(pages = true))
            val chat = Chat(profileId = p.id, model = p.model, controls = controls)
            val args = obj("url" to "https://example.org/tides")
            val action = obj("index" to 0, "type" to "function", "id" to "article",
                "function" to obj("name" to DeviceMcp.READ, "arguments" to args.toString()))
            server.enqueue(mockJson("""{"text":"Read about tides"}"""))
            server.enqueue(mockStream(obj("choices" to JSONArray().put(obj("delta" to obj("tool_calls" to
                JSONArray().put(action)), "finish_reason" to "tool_calls"))), "[DONE]"))
            server.enqueue(mockStream("""{"choices":[{"delta":{"content":"Tides change."},"finish_reason":"stop"}]}""","[DONE]"))
            server.enqueue(wave())
            var allowed = false
            val device = DeviceMcp(controls, emptyList(), { url ->
                require(allowed && url.host == "example.org")
                PageBody("<main>Tides can rise and fall.</main>", true)
            })
            val tools = ToolKit(controls, null, McpClient(transport), {
                allowed = it.destination == "https://example.org/tides"
                allowed
            }, { _, _ -> true }, device)
            val journal = Journal { text ->
                ChatEngine(transport).generate(p, chat, listOf(Message(role = Role.User, text = text)),
                    Message(role = Role.Assistant, voice = true), tools) {}.message.copy(status = Status.Playing)
            }
            val session = create(settings, p, p, p, journal, tools)
            try {
                session.start()
                session.push()
                audio.audio()
                session.releasePush()
                eventually { latest.phase == Phase.Ready && latest.turns == 1 }
                val receipt = journal.entries.values.single().cards.single()
                assertEquals("Completed", receipt.stage)
                assertEquals("article", receipt.id)
                assertTrue(receipt.result.contains("Tides can rise and fall"))
                assertEquals(4,server.requestCount)
                assertTrue(server.takeRequest().path!!.endsWith("/audio/transcriptions"))
                assertTrue(server.takeRequest().body.readUtf8().contains(DeviceMcp.READ))
                val output = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages").objects().last()
                assertEquals("article", output.str("tool_call_id"))
                assertEquals(receipt.result, output.str("content"))
                assertEquals("Tides change.", JSONObject(server.takeRequest().body.readUtf8()).str("input"))
                assertEquals(23040,audio.players.single().size)
            } finally { session.end() }
        }
    }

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
                    val v = VoiceSettings(handsFree = false, stt = stt.id, tts = tts.id, ttsModel = "Synth", sttModel = "Listen")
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
                        assertEquals(listOf(Triple(stt.id, Service.Transcription, "Listen"),
                            Triple(tts.id, Service.Speech, "Synth")), journal.used)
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
                        assertEquals(1, journal.used.count { it.second == Service.Speech })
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
            val settings = VoiceSettings(handsFree = false, reviewTranscript = true, ttsModel = "Synth")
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

    @Test fun oldDefaultsUpgradeToHandsFreeAndNewManualChoicePersists() {
        val upgraded = VoiceSettings.read(obj("handsFree" to false, "threshold" to 930))
        assertTrue(VoiceSettings().handsFree && upgraded.handsFree)
        assertFalse(upgraded.voiceInterruptions)
        assertEquals(930, upgraded.vadThreshold)
        val manual = upgraded.copy(handsFree = false)
        assertEquals(manual, VoiceSettings.read(manual.json()))
        val interruptible = upgraded.copy(voiceInterruptions = true)
        assertEquals(interruptible, VoiceSettings.read(interruptible.json()))
    }

    @Test fun savedPausesAndSensitivitySurvivePresetChanges() {
        val defaults = VoiceSettings()
        assertEquals(960, defaults.pauseMs)
        assertEquals(defaults, VoiceSettings.read(defaults.json()))
        val old = VoiceSettings.read(obj("threshold" to 700))
        assertEquals(720, old.pauseMs)
        assertEquals("Custom", old.listeningPreset)
        assertEquals(old, VoiceSettings.read(old.json().put("listeningPreset", "Balanced")))
        assertEquals(defaults, old.withPreset(ListeningPreset.Balanced))
        for (preset in ListeningPreset.entries) {
            val chosen = defaults.withPreset(preset)
            assertEquals(chosen, VoiceSettings.read(chosen.json()))
            val custom = chosen.copy(listeningPreset = "Custom")
            assertEquals(custom, VoiceSettings.read(custom.json()))
            assertEquals(custom.copy(vadThreshold = 350), VoiceSettings.read(chosen.json().put("threshold", 350)))
        }
    }

    @Test fun balancedKeepsBothClausesInOneTranscriptionWithInterruptionsOn() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            server.enqueue(mockJson(obj("text" to "A question. One word please.")))
            server.enqueue(wave())
            val journal = Journal { Message(role = Role.Assistant, text = "Blue", status = Status.Playing) }
            val call = create(VoiceSettings(ttsModel = "Speak", voiceInterruptions = true), p, p, p, journal)
            try {
                call.start()
                audio.audio(18, 1800)
                audio.audio(840 / FRAME_MS, 0)
                assertEquals(Phase.Capturing, latest.phase)
                audio.audio(18, 2300)
                audio.audio(960 / FRAME_MS - 1, 0)
                assertEquals(Phase.Capturing, latest.phase)
                assertEquals(0, server.requestCount)
                audio.audio(1, 0)
                eventually { latest.turns == 1 && latest.phase == Phase.Listening }
                assertEquals(2, server.requestCount)
                val wav = server.takeRequest().body
                val first = wav.indexOf(okio.ByteString.of(*frame(1800)))
                assertTrue(first >= 0)
                assertTrue(wav.indexOf(okio.ByteString.of(*frame(2300))) > first)
                assertTrue(latest.hasMic)
                assertNull(latest.failure)
            } finally { call.end() }
        }
    }

    @Test fun coldShortcutPreservesTheOpeningWordsWhileTheUiIsBusy() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            server.enqueue(mockJson(obj("text" to "Hi")))
            server.enqueue(wave())
            val call = create(VoiceSettings(ttsModel = "Speak"), p, p, p, Journal {
                Message(role = Role.Assistant, text = "Hello", status = Status.Playing)
            })
            try {
                call.start()
                // AudioRecord continues on IO during the first composition. Deliver
                // the entire burst without allowing the UI dispatcher to drain it.
                val input = requireNotNull(audio.input)
                repeat(82) { input(frame(3)) }
                val beginning = frame(2345)
                input(beginning)
                repeat(23) { input(frame(1800)) }
                repeat(ListeningPreset.Balanced.pauseMs / FRAME_MS) { input(frame(0)) }
                eventually { latest.turns == 1 && latest.phase == Phase.Listening }
                assertEquals(2, server.requestCount)
                val wav = server.takeRequest().body
                assertTrue(wav.indexOf(okio.ByteString.of(*beginning)) >= 0)
                assertTrue(latest.hasMic)
                assertNull(latest.failure)
            } finally { call.end() }
        }
    }

    @Test fun handsFreeWaitsForPlaybackThenListensAgainWithoutTouch() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            repeat(2) {
                server.enqueue(mockJson(obj("text" to "Hi")))
                server.enqueue(wave())
            }
            audio.autoDrain = false
            val journal = Journal {
                assertNull(audio.input)
                Message(role = Role.Assistant, text = "Hello", status = Status.Playing)
            }
            val call = create(VoiceSettings(ttsModel = "Speak"), p, p, p, journal)
            try {
                call.start()
                repeat(2) { i ->
                    assertEquals(Phase.Listening, latest.phase)
                    assertTrue(latest.hasMic)
                    val priorInput = requireNotNull(audio.input)
                    audio.audio()
                    audio.audio(ListeningPreset.Balanced.pauseMs / FRAME_MS, 0)
                    eventually { latest.phase == Phase.Speaking }
                    assertFalse(latest.hasMic)
                    assertNull(audio.input)
                    call.mute()
                    if (i == 0) call.mute()
                    assertNull(audio.input)
                    repeat(8) { priorInput(frame(2400)) }
                    audio.players.last().gate.complete(Unit)
                    eventually { !latest.canInterrupt }
                    if (i == 1) {
                        assertTrue(latest.muted)
                        assertNull(audio.input)
                        call.mute()
                    }
                    assertEquals(Phase.Listening, latest.phase)
                    assertNotNull(audio.input)
                    assertEquals(i + 1, latest.turns)
                }
                assertEquals(4, server.requestCount)
                audio.focusLost()
                assertNull(audio.input)
                assertFalse(latest.active)
            } finally { call.end() }
        }
    }

    @Test fun delayedSpeakerAudioDoesNotInterruptButIndependentSpeechStillCan() = runBlocking {
        MockWebServer().use { server ->
            val profile = server.profile()
            fun signal(sample: Int) = (11_000 * sin(sample * .08 + sample * .000003 * sample) +
                4_500 * sin(sample * .17)).toInt()
            val output = Buffer().apply { repeat(RATE / 2) { writeShortLe(signal(it)) } }.readByteArray()
            server.enqueue(mockJson(obj("text" to "Which one?")))
            server.enqueue(MockResponse().setHeader("Content-Type", "audio/wav")
                .setBody(Buffer().write(Wave.wrap(output))))
            val journal = Journal { Message(role = Role.Assistant, text = "The first option.") }
            val settings = VoiceSettings(ttsModel = "Speak", voiceInterruptions = true)
            val call = create(settings, profile, profile, profile, journal)
            try {
                audio.autoDrain = false
                call.start()
                audio.audio()
                audio.audio(ListeningPreset.Balanced.pauseMs / FRAME_MS, 0)
                eventually { latest.phase == Phase.Speaking && audio.players.single().size == output.size }
                // Simulate the speaker returning to the mic 80 ms later at a lower level.
                repeat(14) { i ->
                    audio.played = 100 + i * FRAME_MS
                    val delayed = Buffer().apply {
                        repeat(FRAME_SIZE / 2) { j -> writeShortLe(signal(i * FRAME_SIZE / 2 + j) / 4) }
                    }
                    requireNotNull(audio.input)(delayed.readByteArray())
                    yield()
                }
                assertEquals(Phase.Speaking, latest.phase)
                assertFalse(audio.players.single().stopped)
                assertEquals(1, latest.turns)
                audio.audio()
                eventually { latest.phase == Phase.Capturing }
                assertTrue(audio.players.single().stopped)
                assertEquals(Status.Interrupted, journal.entries.values.last().status)
                assertEquals(2, server.requestCount)
            } finally { call.end() }
        }
    }

    @Test fun optionalVoiceInterruptionStopsPlaybackAndStartsAnotherCapture() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            server.enqueue(mockJson(obj("text" to "Hi")))
            server.enqueue(wave())
            audio.autoDrain = false
            val journal = Journal { Message(role = Role.Assistant, text = "Hi") }
            val call = create(VoiceSettings(ttsModel = "Speak", voiceInterruptions = true), p, p, p, journal)
            try {
                call.start()
                audio.audio()
                audio.audio(ListeningPreset.Balanced.pauseMs / FRAME_MS, 0)
                eventually { latest.phase == Phase.Speaking }
                assertTrue(latest.hasMic)
                audio.audio()
                eventually { latest.phase == Phase.Capturing }
                assertTrue(audio.players.single().stopped)
                assertEquals(Status.Interrupted, journal.entries.values.last().status)
                assertEquals(2, server.requestCount)
            } finally { call.end() }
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

    @Test fun pushToTalkReportsTheFailingServiceAndStopsBeforeChat() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            server.enqueue(mockJson(obj("error" to "CUDA allocation failed: out of memory. private detail"))
                .setResponseCode(500))
            val journal = Journal()
            val call = create(VoiceSettings(handsFree = false, sttModel = "Listen", ttsModel = "Speak"), p, p, p, journal)
            try {
                call.start()
                call.push()
                audio.audio()
                call.releasePush()
                eventually { latest.phase == Phase.Disconnected }
                assertEquals("Transcription failed. The service reported a GPU memory allocation failure (HTTP 500).",
                    latest.note)
                assertFalse(latest.needsMicrophonePermission)
                assertTrue(audio.released)
                assertNull(audio.input)
                assertTrue(audio.players.isEmpty())
                assertTrue(journal.entries.isEmpty())
                assertEquals(1, server.requestCount)
                assertTrue(server.takeRequest().path.orEmpty().endsWith("/audio/transcriptions"))
            } finally { call.end() }
        }
    }

    @Test fun voiceDistinguishesChatAndSpeechErrorsAfterSuccessfulTranscription() = runBlocking {
        for (chatFailure in listOf(true, false)) {
            MockWebServer().use { server ->
                val p = server.profile()
                server.enqueue(mockJson(obj("text" to "Hello")))
                val error = obj("error" to obj("code" to "out_of_memory", "message" to "private detail"))
                if (!chatFailure) server.enqueue(mockJson(error).setResponseCode(503))
                val journal = Journal {
                    if (chatFailure) throw apiError(503, error)
                    Message(role = Role.Assistant, text = "Hi")
                }
                val call = create(VoiceSettings(handsFree = false, ttsModel = "Speak"), p, p, p, journal)
                try {
                    call.start()
                    call.push()
                    audio.audio()
                    call.releasePush()
                    eventually { latest.phase == Phase.Disconnected }
                    val stage = if (chatFailure) "Chat reply" else "Speech synthesis"
                    assertEquals("$stage failed. The service reported a memory allocation failure (HTTP 503).", latest.note)
                    assertEquals(if (chatFailure) 1 else 2, server.requestCount)
                    assertNull(audio.input)
                } finally { call.end() }
            }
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
                audio.audio(ListeningPreset.Balanced.pauseMs / FRAME_MS, 0)
                eventually { latest.phase == Phase.Disconnected }
                assertTrue(latest.note.contains("401"))
                assertTrue(latest.note.startsWith("Transcription failed."))
                assertFalse(latest.needsMicrophonePermission)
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
