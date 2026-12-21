package dev.nostos

import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.voice.*
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import org.json.*
import org.junit.Assert.*
import org.junit.Test

class RoutesTest {
    @Test fun acceptingAnOmittedLimitIsBoundToOneRealtimeModelAndRoute() {
        val p = Profile(base = "https://voice.example/v1")
        val v = VoiceSettings(realtime = p.id, realtimeModel = "Call")
        val allowed = VoiceSettings.read(v.copy(unconfirmedLimitScope = p.realtimeScope(v)).json())
        assertFalse(p.acceptsMissingLimit(v))
        assertTrue(p.acceptsMissingLimit(allowed))
        assertFalse(p.acceptsMissingLimit(allowed.copy(realtimeModel = "Other")))
        assertFalse(p.copy(id = "another").acceptsMissingLimit(allowed))
        assertFalse(p.copy(base = "https://other.example/v1").acceptsMissingLimit(allowed))
        val changed = p.copy(settings = ProfileSettings(overrides = mapOf(Service.Realtime to RouteOverride("/calls"))))
        assertFalse(changed.acceptsMissingLimit(allowed))
        assertNotEquals(p.binding(Service.Realtime, v), p.binding(Service.Realtime, allowed))
    }

    @Test fun cancelOnlyRequiresIndependentConsentForOneProfileRouteAndModel() {
        val p = Profile(base = "https://voice.example/v1")
        val v = VoiceSettings(realtime = p.id, realtimeModel = "Call")
        val scope = p.realtimeScope(v)
        val allowed = VoiceSettings.read(v.copy(cancelOnlyScope = scope).json())
        assertTrue(p.cancelsWithoutTrim(allowed))
        assertFalse(p.acceptsMissingLimit(allowed))
        assertFalse(p.cancelsWithoutTrim(v.copy(unconfirmedLimitScope = scope)))
        assertFalse(p.cancelsWithoutTrim(VoiceSettings.read(allowed.json().apply { remove("cancelOnlyScope") })))
        assertFalse(p.cancelsWithoutTrim(allowed.copy(realtimeModel = "Other")))
        assertFalse(p.copy(id = "another").cancelsWithoutTrim(allowed))
        assertTrue(allowed.selectRealtime("other").cancelOnlyScope.isEmpty())
        assertFalse(p.copy(base = "https://other.example/v1").cancelsWithoutTrim(allowed))
        val changed = p.copy(settings = ProfileSettings(overrides = mapOf(Service.Realtime to RouteOverride("/calls"))))
        assertFalse(changed.cancelsWithoutTrim(allowed))
        assertNotEquals(p.binding(Service.Realtime, v), p.binding(Service.Realtime, allowed))
    }

    @Test fun credentialsAndCatalogAreScopedToExactRoute() = runBlocking {
        MockWebServer().use { primary -> MockWebServer().use { secondary ->
            val base = primary.profile().copy(credential = "main", gatewayCatalogs = true)
            val override = secondary.profile().base + "list"
            val edited = base.copy(settings = ProfileSettings(overrides = mapOf(
                Service.Models to RouteOverride(override, true, "list"),
                Service.Speech to RouteOverride("/speak", true),
                Service.Realtime to RouteOverride("wss://calls.example/connect")
            )))
            secondary.enqueue(mockJson("""{"data":[
                {"id":"A","gateway":{"managed":true,"endpoints":["/v1/chat/completions"]}},
                {"id":"B","gateway":{"managed":true,"preferred":true,"endpoints":["/v1/chat/completions","/v1/realtime"]}},
                {"id":"C","type":"speech","voices":["River"]}]}"""))
            val result = Transport { url, ref ->
                assertEquals(override, url)
                assertEquals("list", ref)
                "synthetic"
            }.discover(edited)
            val request = secondary.takeRequest()
            assertEquals("/nested/test/v1/list", request.path)
            assertEquals("Bearer synthetic", request.getHeader("Authorization"))
            assertEquals(1, secondary.requestCount)
            assertEquals(0, primary.requestCount)
            assertEquals("B", result.suggestion(Service.Chat))
            assertEquals("B", result.suggestedVoice().realtimeModel)
            assertEquals("River", result.suggestedVoice().ttsVoice)
            assertEquals("", result.resolve(Service.Speech).credential)
            assertEquals("/speak", result.resolve(Service.Speech).url.encodedPath)
            assertEquals("main", result.resolve(Service.Chat).credential)
            assertEquals("wss://calls.example/connect", result.resolve(Service.Realtime).address(true))
            assertEquals(result, Profile.read(JSONObject(result.json().toString())))
            for (role in routes) {
                val restored = result.copy(settings = result.settings.copy(overrides = result.settings.overrides - role))
                assertEquals(base.resolve(role).url, restored.resolve(role).url)
                assertEquals("main", restored.resolve(role).credential)
                for (other in routes - role) assertEquals(result.resolve(other).url, restored.resolve(other).url)
            }
        } }
    }

    @Test fun noTrustInheritanceOrKeyInUrl() {
        for (url in listOf("http://127.0.0.1/x", "//elsewhere.example/v1", "/v1/../test",
                "https://secret@x.example/v1", "https://x.example/route?key=test", "wss://x.example/route")) {
            val p = Profile(base = "https://a.example/base", trusted = true,
                settings = ProfileSettings(overrides = mapOf(Service.Chat to RouteOverride(url))))
            assertThrows(Problem::class.java) { p.resolve(Service.Chat) }
        }
    }

    @Test fun explicitEvidenceUsesExactConfigurationAndCredential() {
        val server = Profile(base = "https://one.example/base")
        val v = VoiceSettings(tts = server.id, ttsModel = "One", ttsVoice = "V")
        val proof = Check(Service.Speech, now(), server.binding(Service.Speech, v), true, "WAV")
        val p = server.copy(settings = ProfileSettings(v, checks = listOf(proof)))
        assertEquals(listOf(proof), p.currentChecks(listOf(p)))
        for (changed in listOf(p.copy(base = "https://one.example/another"), p.copy(credential = "changed"),
            p.withVoice(v.copy(ttsModel = "Two")), p.withVoice(v.copy(ttsVoice = "W")),
            p.withVoice(v.copy(rawPcm = true)), p.withVoice(v.copy(streamSpeech = true)),
            p.copy(settings = p.settings.copy(overrides = mapOf(Service.Speech to RouteOverride("/synth")))))) {
            assertTrue(changed.currentChecks(listOf(changed)).isEmpty())
        }
    }

    @Test fun unknownReasoningIsOmittedAndEffortIsProtocolSpecific() {
        val item = ModelInfo.discover(JSONObject("""{"id":"Test","reasoning_efforts":["low","medium","invalid",0,"low"]}"""))
        assertEquals(listOf("low", "medium"), item.efforts)
        for (protocol in Protocol.entries) {
            val p = Profile(protocol = protocol, catalog = listOf(item))
            fun body(level: String) = Requests.build(p, Chat(profileId = p.id, model = item.id,
                controls = Controls(effort = level, thinking = true)), emptyList(), emptyList())
            for (level in listOf("", "auto", "high")) {
                val request = body(level)
                assertFalse(request.has("reasoning_effort") || request.has("reasoning") || request.has("chat_template_kwargs"))
            }
            val sent = body("low")
            assertEquals("low", if (protocol == Protocol.Chat) sent.str("reasoning_effort") else sent.getJSONObject("reasoning").str("effort"))
        }
    }

    @Test fun refusalAndProseCannotBecomeAllocationFailures() {
        for (status in listOf(200, 401, 403, 404, 429, 500, 503)) {
            val problem = apiError(status, obj("error" to obj("message" to "Model says GPU out of memory in a quote"),
                "detail" to "out of memory"))
            assertFalse(problem.reason.contains("allocation"))
            if (status == 403) assertTrue(problem.reason.contains("refused") && !problem.reason.contains("key"))
            if (status >= 400) assertEquals(status, problem.status)
        }
    }

    @Test fun optInOnlyCoversMissingLimitConfirmationNotWrongFormatsOrSilentTruncation() {
        val f = obj("type" to "audio/pcm", "rate" to 24000)
        val session = obj("audio" to obj("input" to obj("format" to f, "turn_detection" to JSONObject.NULL),
            "output" to obj("format" to f)))
        assertTrue(assertThrows(Problem::class.java) { Realtime.confirm(session) }.missingContextConfirmation)
        Realtime.confirm(session, true)
        for (key in listOf("auto", "enabled", JSONObject.NULL)) {
            val blocked = assertThrows(Problem::class.java) { Realtime.confirm(session.put("truncation", key), true) }
            assertFalse(blocked.missingContextConfirmation)
        }
        assertFalse(apiError(400, obj("error" to obj("message" to "missing truncation"))).missingContextConfirmation)
        session.remove("truncation")
        assertThrows(Problem::class.java) { Realtime.confirm(session.put("type", "transcription"), true) }
    }
}
