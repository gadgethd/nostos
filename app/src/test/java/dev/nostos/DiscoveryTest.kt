package dev.nostos

import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.voice.Pcm
import dev.nostos.voice.Wave
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DiscoveryTest {
    private fun MockWebServer.routes(respond: (path: String) -> MockResponse) {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                respond(requireNotNull(request.path).removePrefix("/nested/test/v1/"))
        }
    }

    private fun index(vararg records: String) = mockJson("""{"data":[${records.joinToString()}]}""")
    private fun missing() = MockResponse().setResponseCode(404)

    @Test fun discoveryReceiptCountsDistinctModels() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            val checks = ServiceChecks(Transport())
            val first = """{"id":"Atlas"}"""
            server.enqueue(index(first, first))
            server.enqueue(index(first, """{"id":"Cirrus"}"""))
            assertEquals("1 model returned", checks.check(p, listOf(p), Service.Models).note)
            assertEquals("2 models returned", checks.check(p, listOf(p), Service.Models).note)
        }
    }

    @Test fun bareAddressIsSecureAndExplicitPrefixesArePreserved() {
        val host = InetAddress.getLoopbackAddress().hostAddress!!.let { if (':' in it) "[$it]" else it }
        assertEquals("https://$host:8888/v1", apiBase(" $host:8888 ", false))
        assertEquals("http://$host:8888/v1", apiBase("$host:8888", true))
        val v6 = InetAddress.getByAddress(ByteArray(16) { if (it == 15) 1 else 0 }).hostAddress!!
        assertEquals("https://[$v6]/v1", apiBase(v6, false))
        assertEquals("https://ai.example/custom/v1", apiBase("ai.example/custom/v1", false))
        assertEquals("https://ai.example/", apiBase("https://ai.example/", true))
        assertEquals("http://$host:8888/demo/v1", apiBase("http://$host:8888/demo/v1", false))
        assertThrows(Problem::class.java) { Destination.parse(apiBase("ai.example", true), true) }
        assertThrows(Problem::class.java) { Destination.parse(apiBase("key" + '@' + "ai.example", false), false) }
        assertThrows(Problem::class.java) { Destination.parse(apiBase("ai.example/../", false), false) }
    }

    @Test fun oneBaseDiscoversAllRolesKeepsVoiceNamesSeparateAndSendsOnlyScopedGets() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile().copy(credential = "ref")
            server.routes { path ->
                when (path) {
                    "models" -> mockJson(
                        """{"data":[{"id":"Orion","mode":"chat","input":["text"],"context_window":8192},
                        {"id":"Mix","capabilities":{"audio":true}},
                        {"id":"Listen","gateway":{"endpoints":["/v1/audio/transcriptions"]}},
                        {"id":"Sing","type":"tts","voices":["Bay",{"name":"Sea"}]},
                        {"id":"Call","type":"realtime","voices":["Air"]}],"voices":["Oak"]}""")
                    "audio/transcriptions/models" -> mockJson("""["Listen"]""")
                    "audio/speech/models" -> mockJson("""{"models":[{"id":"Sing","voices":["Bay",{"name":"Sea"}]}]}""")
                    "realtime/models" -> index("""{"id":"Call"}""")
                    "audio/voices" -> mockJson("""{"voices":[{"voice_id":"Oak"}]}""")
                    "realtime/voices" -> mockJson("""{"data":["Air"]}""")
                    else -> missing()
                }
            }
            val transport = Transport { url, ref -> if (url == p.base && ref == p.credential) "demo" else "" }
            val result = transport.discover(p)
            assertEquals(listOf("Orion", "Mix", "Listen", "Sing", "Call"), result.catalog.map { it.id })
            assertEquals(listOf("Orion", "Mix"), result.catalog.filter { it.matches(Service.Chat) }.map { it.id })
            assertEquals(8192, result.info("Orion").context)
            assertEquals(Evidence.Reported, result.info("Mix").evidence(Service.ChatAudio))
            assertFalse(result.info("Mix").matches(Service.Transcription))
            assertEquals(setOf("Oak", "Bay", "Sea"), result.voicesFor(Service.Speech, "Sing").map { it.id }.toSet())
            assertEquals("Oak", result.voicesFor(Service.Speech, "Other").single().id)
            assertEquals("Air", result.voicesFor(Service.Realtime, "Call").single().id)
            val form = VoiceSettings().suggest(result)
            assertEquals(listOf(p.id, p.id, p.id), listOf(form.stt, form.tts, form.realtime))
            assertEquals(listOf("Listen", "Sing", "Call"), listOf(form.sttModel, form.ttsModel, form.realtimeModel))
            assertEquals(result, Profile.read(JSONObject(result.json().toString())))
            val requests = List(server.requestCount) { server.takeRequest() }
            assertEquals(1, requests.size)
            assertEquals("/nested/test/v1/models", requests.first().path)
            assertTrue(requests.all { it.method == "GET" && it.bodySize == 0L && it.getHeader("Authorization") == "Bearer demo" })
        }
    }

    @Test fun aWorkingRecognizerOrSpeakerNeverCountsAsBidirectionalVoice() = runBlocking {
        for (service in listOf(Service.Transcription, Service.Speech)) {
            MockWebServer().use { server ->
                val transport = Transport()
                val p = server.profile().copy(model = "")
                val index = index("""{"id":"Solo","supported_endpoints":["/v1/${service.route}"]}""")
                server.enqueue(index)
                val discovered = transport.discover(p)
                val voice = VoiceSettings().suggest(discovered).copy(ttsVoice = "Bay")
                val chosen = discovered.withVoice(voice)
                assertEquals("Solo", chosen.selection(service))
                assertEquals(listOf(Service.Models, service), chosen.checkRoles())
                assertEquals("", voice.realtimeModel)
                assertFalse(chosen.info("Solo").matches(Service.Realtime))
                assertEquals(service == Service.Transcription, voice.hasTranscription)
                assertEquals(service == Service.Speech, voice.hasSpeechModel)
                assertEquals(1, server.requestCount)
                if (service == Service.Transcription) {
                    server.enqueue(mockJson("""{"text":"Hello"}"""))
                } else {
                    val wave = Wave.wrap(ByteArray(12_000) { 42 }, Pcm(24_000))
                    server.enqueue(MockResponse().setHeader("Content-Type", "audio/wav")
                        .setChunkedBody(Buffer().write(wave), 501))
                }
                val result = ServiceChecks(transport).check(chosen, listOf(chosen), service)
                assertTrue(result.passed)
                assertEquals(service, result.service)
                assertEquals(chosen.binding(service), result.binding)
                assertEquals(2, server.requestCount)
                assertEquals("/nested/test/v1/models", server.takeRequest().path)
                assertEquals("/nested/test/v1/${service.route}", server.takeRequest().path)
            }
        }
    }

    @Test fun advertisedAndInferredRolesStayDistinctAndNeverSwitchTheSelectedChat() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile().copy(model = "Pinned", protocol = Protocol.Responses)
            server.routes { path ->
                if (path == "models") index(
                    """{"id":"Read","supported_endpoints":["/v1/audio/speech"]}""",
                    """{"id":"Listen","pipeline_tag":"automatic-speech-recognition"}""",
                    """{"id":"Live","capabilities":{"realtime":true}}""",
                    """{"id":"Story","input":["text"],"fast_input_modalities":["text","audio"]}""",
                    """{"id":"Large-whisper-v2"}""",
                    """{"id":"demo-tts"}""",
                    """{"id":"Vec","mode":"embedding"}""",
                    """{"id":"Generic","input":["audio","text"],"output":["audio","text"]}"""
                ) else mockJson("""{"error":{"message":"invalid route"}}""")
            }
            val result = Transport().discover(p)
            assertEquals("Pinned", result.model)
            assertEquals(Protocol.Responses, result.protocol)
            assertEquals("Read", result.suggestion(Service.Speech))
            assertEquals("Listen", result.suggestion(Service.Transcription))
            assertEquals("Live", result.suggestion(Service.Realtime))
            assertEquals(Evidence.Hint, result.info("Large-whisper-v2").evidence(Service.Transcription))
            assertEquals(Evidence.Hint, result.info("demo-tts").evidence(Service.Speech))
            assertEquals(Evidence.Alternate, result.info("Story").evidence(Service.ChatAudio))
            assertFalse(result.info("Vec").matches(Service.Chat))
            assertFalse(result.info("Generic").matches(Service.Realtime))
            assertTrue(result.directory.used.isEmpty())
        }
    }

    @Test fun noOpenApiScanOrFollowingServerUrls() = runBlocking {
        MockWebServer().use { other -> MockWebServer().use { server ->
            val external = other.url("/neither-ref-nor-redirect")
            server.routes { path ->
                when (path) {
                    "models" -> index("""{"id":"Orion","context_length":1024}""")
                    "openapi.json" -> mockJson("""
                        {"openapi":"3.1.0","servers":[{"url":"$external"}],"paths":{
                            "/nested/test/v1/chat/completions":{"post":{}},
                            "/audio/speech":{"post":{"requestBody":{"content":{"application/json":
                                {"schema":{"${'$'}ref":"#/components/schemas/Output"}}}}}},
                            "/audio/transcriptions":{"post":{"requestBody":{"${'$'}ref":"$external"}}},
                            "/realtime":{"get":{"parameters":[{"in":"query","name":"model","schema":{"enum":["Now"]}}]}},
                            "/other/v1/responses":{"post":{}}
                        },"components":{"schemas":{"Output":{"properties":{
                            "model":{"enum":["Echo"]},"voice":{"${'$'}ref":"#/components/schemas/Voice"}
                        }},"Voice":{"enum":["Oak","Reed"]}}}}
                    """)
                    "voices" -> MockResponse().setResponseCode(307).setHeader("Location", external)
                    else -> missing()
                }
            }
            val result = Transport().discover(server.profile(), "demo")
            assertTrue(result.directory.reported.isEmpty())
            assertTrue(result.directory.voices.isEmpty())
            assertEquals(1, server.requestCount)
            assertEquals("/nested/test/v1/models", server.takeRequest().path)
            assertEquals(0, other.requestCount)
        } }
    }

    @Test fun voiceOnlyMissingIndexStaysManualWithoutProbes() = runBlocking {
        MockWebServer().use { server ->
            server.routes { path ->
                when (path) {
                    "models" -> missing()
                    "audio/models" -> mockJson("""{"stt":["Ear"],"tts":{"models":["Voice"],"voices":["Chime"]}}""")
                    else -> mockJson("<html>missing</html>")
                }
            }
            assertThrows(Problem::class.java) { runBlocking { Transport().discover(server.profile().copy(model = "")) } }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun identicalIndexesAndSuccessStatusErrorsAreNotServiceEvidence() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            server.routes { index("""{"id":"Orion"}""") }
            val result = Transport().discover(p)
            assertTrue(result.directory.checked)
            assertTrue(result.directory.voices.isEmpty())
            assertTrue(result.directory.reported.isEmpty())
            assertEquals("", VoiceSettings().suggest(result).ttsModel)
            server.routes { mockJson("""{"error":"Unexpected endpoint","data":[{"id":"Bad"}]}""") }
            assertThrows(Problem::class.java) { runBlocking { Transport().discover(p) } }
            Unit
        }
    }

    @Test fun noDiscoveryForUntrustedLanNoFanoutOnDeniedRedirectOrMalformedCatalog() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            val net = Transport()
            assertThrows(Problem::class.java) { runBlocking { net.discover(p.copy(trusted = false)) } }
            assertEquals(0, server.requestCount)
            val replies = listOf(401, 403, 429, 503, 302).map {
                MockResponse().setResponseCode(it).addHeader("Location", "/other")
            } + listOf(mockJson("""{"data":[],"data":[]}"""), mockJson("""{"error":"not authorized"}"""))
            replies.forEachIndexed { i, response ->
                server.enqueue(response)
                assertThrows(Problem::class.java) { runBlocking { net.discover(p, "temporary") } }
                assertEquals(i + 1, server.requestCount)
            }
        }
    }

    @Test fun partialFailuresDoNotInvalidateMainCatalogOrAssignTextIdsToVoices() = runBlocking {
        MockWebServer().use { server ->
            server.routes { path ->
                when (path) {
                    "models" -> index("""{"id":"Orion"}""", """{"id":"Cirrus"}""")
                    "audio/voices" -> mockJson("""{"data":["Cirrus","Orion"],"timestamp":3}""")
                    "audio/transcriptions/models" -> mockJson("""{"data":["Cirrus","Orion"],"timestamp":2}""")
                    "realtime/models" -> MockResponse().setResponseCode(503)
                    "audio/speech/models" -> mockJson("""{"models":["New","New","bad\nname",null,"",{}]}""")
                    else -> mockJson("""{"data":["bad"],"error":{"message":"bad reply"}}""")
                }
            }
            val result = Transport().discover(server.profile())
            assertEquals(listOf("Orion", "Cirrus"), result.catalog.map { it.id })
            assertTrue(result.directory.reported.isEmpty())
            assertEquals(1, server.requestCount)
            assertTrue(result.directory.voices.isEmpty())
        }
    }

    @Test fun oversizedOrUnframedIndexFailsBeforeOptionalRequests() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            server.enqueue(mockJson("""["Orion"],"services":{"speech":["bad"]}"""))
            server.enqueue(mockJson((0..2_000).joinToString(",", "[", "]") { "\"M$it\"" }))
            repeat(2) {
                assertThrows(Problem::class.java) { runBlocking { Transport().discover(p) } }
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun globalVoiceCountsOnceAndPlaybackHistoryStaysModelSpecific() {
        val p = Profile(directory = Directory(voices = listOf(VoiceId("Sea", Service.Speech))))
        val heard = p.recordUse("First", Service.Speech, "Sea")
        assertEquals(1, heard.directory.voiceCount)
        assertTrue(heard.voicesFor(Service.Speech, "First").single().used)
        assertFalse(heard.voicesFor(Service.Speech, "Other").single().used)
        val refreshed = p.retainUsage(heard)
        assertEquals(1, refreshed.directory.voiceCount)
        assertEquals(heard, refreshed)
    }

    @Test fun roleHintsCannotSilentlyFillHiddenSpeechSettingsOrMoveToAnotherKey() {
        val base = Profile(base = "https://ai.example/v1", model = "Orion", credential = "old",
            catalog = listOf(ModelInfo("demo-tts"), ModelInfo("demo-whisper"), ModelInfo("demo-realtime")))
        val form = VoiceSettings().suggest(base)
        assertEquals(listOf("", "", ""), listOf(form.sttModel, form.ttsModel, form.realtimeModel))
        val preview = base.recordUse("Unlisted", Service.Speech, "Cove")
        val fresh = base.retainUsage(preview)
        assertTrue(fresh.used(Service.Speech))
        assertEquals("Unlisted", fresh.suggestion(Service.Speech))
        val changedKey = base.copy(credential = "new")
        assertEquals(changedKey, changedKey.retainUsage(preview))
        assertEquals(base, base.retainUsage(preview.copy(id = uid())))
    }

    @Test fun nestedModalitiesAndDisabledServicesStaySeparate() = runBlocking {
        MockWebServer().use { server ->
            server.routes { path ->
                if (path == "models") mockJson("""
                    {"data":[
                        {"id":"One","architecture":{"input_modalities":["audio"],"output_modalities":["text"]}},
                        {"id":"Two","type":"tts","capabilities":{"audio":true}}
                    ],"endpoints":{"/nested/test/v1/realtime":{"enabled":false,"models":["Ignored"]}},
                    "services":{"chat":{"models":["Three"]}}}
                """) else missing()
            }
            val result = Transport().discover(server.profile())
            assertEquals("One", result.suggestion(Service.Transcription))
            assertEquals("Two", result.suggestion(Service.Speech))
            assertEquals("Three", result.suggestion(Service.Chat))
            assertEquals("", result.suggestion(Service.ChatAudio))
            assertEquals("", result.suggestion(Service.Realtime))
        }
    }

    @Test fun cancelDuringIndexRequestDoesNotQueueAnyMoreChecks() = runBlocking {
        MockWebServer().use { server ->
            val p = server.profile()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val job = async(Dispatchers.IO) { Transport().discover(p) }
            assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun oldProfilesKeepConfiguredIdsAndUnlistedSuccessesSurviveRefreshOnlyAtThisServer() = runBlocking {
        MockWebServer().use { server ->
            val previous = server.profile()
            val oldJson = previous.json().apply { remove("directory") }
            val p = Profile.read(oldJson)
            assertFalse(p.directory.checked)
            assertEquals(previous, p)
            val old = VoiceSettings(stt = p.id, sttModel = "", tts = p.id, ttsModel = "Unlisted", ttsVoice = "Cove",
                realtime = "another", realtimeModel = "Keep", prewarm = setOf(PrewarmTarget(p.id, p.model)))
            val observed = p.recordUse("Unlisted", Service.Speech, "Cove")
                .recordUse("Orion", Service.ChatAudio)
                .recordUse("", Service.Transcription)
            server.routes { path ->
                when (path) {
                    "models" -> index("""{"id":"Orion","context_window":2048}""")
                    "audio/speech/models" -> index("""{"id":"Other"}""")
                    else -> missing()
                }
            }
            val fresh = Transport().discover(observed)
            assertEquals(old, old.suggest(fresh))
            assertEquals(Evidence.Used, fresh.info("Unlisted").evidence(Service.Speech))
            assertEquals(Evidence.Used, fresh.info("Orion").evidence(Service.ChatAudio))
            assertTrue(fresh.used(Service.Transcription))
            assertEquals("Unlisted", fresh.suggestion(Service.Speech))
            assertEquals(2048, fresh.info("Orion").context)
            assertEquals("Cove", fresh.voicesFor(Service.Speech, "Unlisted").single().id)
            assertTrue(fresh.voicesFor(Service.Speech, "Other").isEmpty())
            assertFalse(fresh.info("Unlisted").matches(Service.Chat))
            val other = fresh.copy(credential = "ref").withAddress("https://another.example/v1")
            assertTrue(other.catalog.isEmpty() && other.credential.isEmpty() && !other.trusted)
            assertEquals(Directory(), other.directory)
        }
    }
}
