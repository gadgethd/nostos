package dev.nostos

import dev.nostos.core.*
import dev.nostos.net.*
import java.net.InetAddress
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GatewayTest {
    private val index = """{"data":[
        {"id":"Harbor","input":["text"],"fast_input_modalities":["text","audio"],
         "gateway":{"managed":true,"preferred":true,"loaded":false}},
        {"id":"test-embedding","gateway":{"managed":false,"protected":true}}
    ]}"""

    private val media = """{
        "tts":{"available":true,"default_model":"Bell","default_voice":"River",
          "models":[{"key":"Bell"}],"voices":[{"id":"River","model":"Bell"},
            {"id":"Lake","model":"Bell"},{"id":"River","model":"Bell"},
            {"id":"Ignore","model":"Absent"},{"id":"Unbound"},{"id":"bad\nid","model":"Bell"}]},
        "stt":{"available":true,"inference_ready":true,"model":"Listener","device":"Private"},
        "music_generation":{"models":[{"key":"Skip"}]}
    }"""

    private val ref = """{"openapi":"3.1.0","endpoints":[
        {"method":"POST","path":"/v1/chat/completions"},
        {"method":"POST","path":"/v1/audio/speech","behavior":"Untrusted prose","example":{"model":"IgnoreMe"}},
        {"method":"POST","path":"/v1/audio/transcriptions"},
        {"method":"ANY","path":"/v1/{path:path}"},
        {"method":"GET","path":"/v1/responses"},
        {"method":"POST","path":"/api/tts/stream","operation":{"requestBody":{"content":{
          "application/json":{"schema":{"${'$'}ref":"#/components/schemas/TTSStreamRequest"}}}}}}
    ],"schemas":{"TTSStreamRequest":{"properties":{"model":{"enum":["Bell","Breeze","Another","Breeze",false,"","bad\nid"]}}}}}"""

    private fun MockWebServer.setup(
        first: String = index,
        extra: (String) -> MockResponse = { path ->
            when (path) {
                "/api/media-catalog" -> mockJson(media)
                "/api/docs/reference" -> mockJson(ref)
                else -> MockResponse().setResponseCode(404)
            }
        },
    ): Profile {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = requireNotNull(request.path)
                return if (path.endsWith("/models") && !path.contains("audio") && !path.contains("realtime"))
                    mockJson(first) else extra(path)
            }
        }
        val p = profile()
        return p.copy(base = p.base.substringBefore("/nested") + "/v1", credential = "vault", gatewayCatalogs = true)
    }

    @Test fun gatewayLayoutIsConstrainedAndUserVisible() {
        val host = InetAddress.getLoopbackAddress().hostAddress!!.let { if (':' in it) "[$it]" else it }
        for (address in listOf("$host:9090", "http://$host:9090/", "$host:9090/", "http://$host:9090")) {
            assertTrue(suggestGateway(address))
            assertTrue(gatewayAddress(address))
            assertEquals("http://$host:9090/v1", Profile(base = address, trusted = true, gatewayCatalogs = true).resolvedApi())
        }
        for (p in listOf("https://service.example/ai/v1", "https://service.example/v2", "https://service.example/v1//")) {
            assertFalse(gatewayAddress(p))
            assertFalse(suggestGateway(p))
            assertEquals(p, Profile(base = p, gatewayCatalogs = true).resolvedApi())
        }
        assertFalse(suggestGateway("https://service.example/"))
        assertFalse(suggestGateway("http://$host:9090/v1"))
        assertTrue(gatewayAddress("http://$host:9090/v1/"))
        assertFalse(Profile.read(JSONObject()).gatewayCatalogs)
        assertFalse(Profile(gatewayCatalogs = true).withAddress("other.example").gatewayCatalogs)
    }

    @Test fun threeReadDiscoverySeparatesModelsAliasesAndVoiceBindings() = runBlocking {
        MockWebServer().use { server ->
            val p = server.setup()
            val calls = mutableListOf<String>()
            val result = Transport { base, cred -> calls.add(base); check(cred == "vault"); "synthetic" }.discover(p)
            assertEquals(listOf(p.base), calls)
            assertEquals(3, server.requestCount)
            val gets = List(3) { server.takeRequest() }
            assertTrue(gets.all { it.method == "GET" && it.bodySize == 0L })
            assertEquals("/v1/models", gets.first().path)
            assertEquals("Bearer synthetic", gets.first().getHeader("Authorization"))
            assertEquals(setOf("/api/media-catalog","/api/docs/reference"), gets.drop(1).map { it.path }.toSet())
            assertTrue(gets.drop(1).all { it.getHeader("Authorization") == null })
            assertEquals(setOf(Service.Chat, Service.Speech, Service.Transcription), result.directory.reported)
            assertEquals(listOf("Harbor"), result.catalog.filter { it.matches(Service.Chat) }.map { it.id })
            assertEquals(Evidence.Alternate, result.info("Harbor").evidence(Service.ChatAudio))
            assertEquals(Evidence.Reported, result.info("Bell").evidence(Service.Speech))
            assertEquals(GatewayHints("Harbor","Listener",true,true,"Bell","River",listOf("Breeze","Another")),
                result.directory.gateway)
            assertEquals(listOf("River","Lake"), result.voicesFor(Service.Speech,"Bell").map { it.id })
            assertTrue(result.voicesFor(Service.Speech,"Breeze").isEmpty())
            assertEquals("", result.suggestion(Service.Transcription))
            assertEquals("", result.suggestion(Service.Speech))
            assertTrue(result.directory.used.isEmpty())
            val encoded = result.json().toString()
            for (value in listOf("Untrusted","Ignore","Private","Skip","synthetic")) assertFalse(encoded.contains(value))
            assertEquals(result, Profile.read(JSONObject(encoded)))
            val refreshed = Transport().discover(result.recordUse("Breeze", Service.Speech,"Dawn"))
            assertEquals("Breeze", refreshed.suggestion(Service.Speech))
            assertEquals("Dawn", refreshed.voicesFor(Service.Speech,"Breeze").single().id)
        }
    }

    @Test fun catalogSurvivesMissingRouteDocumentationWithoutClaimingSpeechSupport() = runBlocking {
        MockWebServer().use { server ->
            val p = server.setup { path ->
                if (path.endsWith("catalog")) mockJson(media)
                else MockResponse().setResponseCode(503)
            }
            val r = Transport().discover(p, "ephemeral")
            assertEquals(listOf("Bell"),r.directory.gateway?.candidates(Service.Speech))
            assertTrue(Service.Speech !in r.directory.reported)
            assertTrue(r.directory.used.isEmpty())
            assertEquals("",r.suggestion(Service.Speech))
            assertEquals(listOf("River","Lake"), r.voicesFor(Service.Speech,"Bell").map { it.id })
            assertTrue(r.voicesFor(Service.Speech,"Other").isEmpty())
            assertEquals(r, Profile.read(JSONObject(r.json().toString())))
            assertEquals(3,server.requestCount)
            assertEquals(1,List(3) { server.takeRequest() }.count { it.getHeader("Authorization") != null })
            server.setup()
            val refreshed = Transport().discover(r)
            assertTrue(refreshed.directory.gateway!!.catalogIds.isEmpty())
            assertTrue(Service.Speech in refreshed.directory.reported)
            assertEquals(2,refreshed.voicesFor(Service.Speech,"Bell").size)
        }
    }

    @Test fun onlyMissingMediaCatalogAllowsAnAnonymousCapabilitiesFallback() = runBlocking {
        MockWebServer().use { server ->
            val p = server.setup { path ->
                when (path) {
                    "/api/media-catalog" -> MockResponse().setResponseCode(404)
                    "/api/capabilities" -> mockJson("""{"models":{"media":$media}}""")
                    else -> mockJson(ref)
                }
            }
            val result = Transport().discover(p, "ephemeral")
            assertEquals("Bell", result.directory.gateway?.defaultSpeech)
            assertEquals(4,server.requestCount)
            assertEquals(1,List(4) { server.takeRequest() }.count { it.getHeader("Authorization") != null })
        }
    }

    @Test fun noCatalogScopeGrowthByDefaultForCustomPathsOrUnrelatedServers() = runBlocking {
        MockWebServer().use { server ->
            val p = server.setup()
            val cases = listOf(p.copy(gatewayCatalogs = false) to index,
                server.profile().copy(gatewayCatalogs = true) to index,
                p to """{"data":[{"id":"Plain"}]}""")
            for ((c, first) in cases) {
                server.setup(first)
                val r = Transport().discover(c)
                assertNull(r.directory.gateway)
                repeat(metadataPaths.size + 1) {
                    val root = Destination.parse(c.base, true).url.encodedPath.trimEnd('/')
                    assertTrue(server.takeRequest().path!!.startsWith("$root/"))
                }
            }
        }
    }

    @Test fun denialAndRedirectNeverSendTheKeyOrFollowSchemaLinks() = runBlocking {
        MockWebServer().use { external -> MockWebServer().use { server ->
            val target = external.url("/tempting")
            val p = server.setup { path ->
                if (path == "/api/docs/reference") mockJson(ref.replace("#/components/schemas/TTSStreamRequest",target.toString()))
                else MockResponse().setResponseCode(307).setHeader("Location", target)
            }
            val result = Transport().discover(p,"key")
            assertTrue(result.directory.gateway!!.streamIds.isEmpty())
            assertEquals(3,server.requestCount)
            assertEquals(0,external.requestCount)
            for (status in listOf(401,403,429,503)) {
                val before = server.requestCount
                server.setup { MockResponse().setResponseCode(status) }
                val denied = Transport().discover(p,"key")
                assertEquals(3,server.requestCount - before)
                assertTrue(denied.directory.reported.isEmpty())
                assertTrue(denied.directory.voices.isEmpty())
                assertEquals(2,denied.catalog.size)
            }
        } }
    }

    @Test fun unavailableOrMalformedMetadataCannotSupplyWorkingModelEvidence() = runBlocking {
        MockWebServer().use { server ->
            val p = server.setup { path ->
                if (path.endsWith("catalog")) mockJson(media.replace("\"available\":true", "\"available\":false"))
                else mockJson(ref)
            }
            val r = Transport().discover(p)
            val hints = r.directory.gateway!!
            assertEquals(false, hints.transcriptionReady)
            assertEquals(false, hints.speechAvailable)
            assertEquals("",hints.defaultSpeech)
            assertTrue(r.directory.voices.isEmpty())
            assertTrue(r.directory.used.isEmpty())
            server.setup { path ->
                if (path.endsWith("catalog")) mockJson("""{"error":"invalid","tts":{"available":true}}""")
                else mockJson("""{"openapi":"3.1.0","endpoints":[],"endpoints":[]}""")
            }
            val failed = Transport().discover(p)
            assertTrue(failed.directory.reported.isEmpty())
            assertNull(failed.directory.gateway?.speechAvailable)
            assertEquals(6,server.requestCount)
        }
    }
}
