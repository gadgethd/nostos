package dev.nostos

import dev.nostos.core.*
import dev.nostos.data.KeyEdits
import dev.nostos.net.*
import dev.nostos.ui.resultDetail
import dev.nostos.voice.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class ServerFormTest {
    private val base = Profile(name = "Example", base = "https://one.example/ai/v1", credential = "base",
        model = "Orion", settings = ProfileSettings(overrides = mapOf(
            Service.Models to RouteOverride("/list", credential = "index"))))

    @Test fun testResultsKeepTheObservationAndShowEachStatusOnce() {
        val check = Check(Service.Models, 1, "binding", true, "3 models returned")
        assertEquals("Passed · 3 models returned", check.resultDetail())
        for (note in listOf("", "Passed", " passed ")) {
            assertEquals("Passed", check.copy(note = note).resultDetail())
        }
        for (status in listOf(401, 403, 413, 500)) {
            val explanation = apiError(status).reason
            assertEquals(explanation, check.copy(passed = false, status = status, note = explanation).resultDetail())
        }
        val unavailable = check.copy(passed = false, status = 404, note = apiError(404).reason)
        assertEquals("Failed (404) · ${apiError(404).reason}", unavailable.resultDetail())
        assertEquals("Refused (403)", unavailable.copy(status = 403, note = "").resultDetail())
    }

    @Test fun rootPathsApplyToBareHostsAndNeverCarryAnEditedCredentialAcrossPaths() {
        for (host in listOf("one.example", "one.example/", "https://one.example", "https://one.example/")) {
            val f = ServerForm(null, null, "Home", false)
            f.editAddress(host)
            f.editedKey("test-value")
            f.useRoot(true)
            assertEquals("https://one.example/models", f.profile.copy(base = f.effectiveBase)
                .resolve(Service.Models).url.toString())
            assertTrue(f.addressKey.isEmpty() && !f.keys.dirty)
            assertTrue(f.error.contains("Re-enter"))
            f.useRoot(false)
            assertEquals("https://one.example/v1", f.effectiveBase)
        }
        val f = ServerForm(null, null, "Home", false)
        f.editAddress("one.example")
        f.profile = f.profile.copy(gatewayCatalogs = true)
        f.useRoot(true)
        assertFalse(f.bareRoot)
        assertEquals("https://one.example/v1", f.effectiveBase)
    }

    @Test fun changingConsentOnlyKeepsKeysForTheExactSameDestination() {
        val host = java.net.InetAddress.getLoopbackAddress().hostAddress
        val f = ServerForm(null, null, "Home", false)
        f.editAddress("http://$host/demo")
        f.editedKey("test-value")
        f.editTrust(true)
        assertEquals("test-value", f.addressKey)
        f.editedKey("", remove = true)
        f.editTrust(false)
        assertTrue(f.clearKey)
        f.editAddress("$host/demo")
        f.editedKey("test-value")
        assertEquals("https://$host/demo", f.effectiveBase)
        f.editTrust(true)
        assertEquals("http://$host/demo", f.effectiveBase)
        assertTrue(f.addressKey.isEmpty() && !f.keys.dirty)
        assertTrue(f.error.contains("Re-enter"))
    }

    @Test fun reopeningAPendingOverrideKeepsTestEvidenceOnlyForTheSameRequest() {
        val role = Service.Models
        val keys = KeyEdits().change(base, role, "index-edit")
        val initial = keys.prepare(base, base).binding(role)
        assertEquals(initial, keys.change(base, role, "index-edit").prepare(base, base).binding(role))
        assertNotEquals(initial, keys.change(base, role, "different").prepare(base, base).binding(role))
        assertNotEquals(initial, keys.without(role).prepare(base, base).binding(role))
        val other = base.copy(settings = base.settings.copy(overrides = mapOf(role to RouteOverride("/other"))))
        assertThrows(Problem::class.java) { keys.prepare(other, base) }
        val changed = keys.change(other, role, "index-edit").prepare(other, base)
        assertNotEquals(keys.prepare(base, base).resolve(role).credential, changed.resolve(role).credential)
        assertEquals(base.credential, changed.resolve(Service.Speech).credential)
    }

    @Test fun temporaryKeysAreScopedAndNeverSerialized() {
        val pair = KeyEdits().change(base, null, "example-main-value").change(base, Service.Models, "example-catalog-value")
        val preview = pair.prepare(base, base)
        assertFalse(preview.json().toString().contains("example-"))
        assertNotEquals(preview.credential, preview.resolve(Service.Models).credential)
        assertNotEquals("base", preview.credential)
        assertEquals(preview.credential, preview.resolve(Service.Speech).credential)
        val changed = base.copy(base = "https://two.example/v1")
        assertThrows(Problem::class.java) { pair.prepare(changed, base) }
        val safe = KeyEdits().prepare(changed, base)
        assertEquals("", safe.resolve(Service.Models).credential)
        assertEquals("", safe.credential)
        val index = base.copy(settings = ProfileSettings(overrides = mapOf(Service.Models to RouteOverride("/new"))))
        assertThrows(Problem::class.java) { pair.prepare(index, base) }
        assertEquals("", KeyEdits().prepare(index, base).resolve(Service.Models).credential)
        val removed = KeyEdits().change(base, Service.Models, "").prepare(base, base)
        assertEquals("base", removed.credential)
        assertEquals("", removed.resolve(Service.Models).credential)
    }

    @Test fun oneAddressPreservesProxyAndDoesNotInventRoles() {
        val entry = ServerForm(null, null, "Home", false)
        for (address in listOf("one.example", "one.example/", "https://one.example", "https://one.example/")) {
            entry.editAddress(address)
            assertEquals("https://one.example/v1", entry.effectiveBase)
        }
        entry.editAddress("https://one.example/gateway/v1/")
        assertEquals("https://one.example/gateway/v1/", entry.effectiveBase)
        entry.discovered(entry.profile.copy(catalog = listOf(ModelInfo("Orion"))), true)
        assertEquals("", entry.profile.model)
        assertEquals(listOf(Service.Models), entry.profile.checkRoles())
        val suggested = listOf(ModelInfo("Alt", services = setOf(Service.Chat)),
            ModelInfo("Text", preferred = true, services = setOf(Service.Chat, Service.Realtime)),
            ModelInfo("Dictate", services = setOf(Service.Transcription)))
        entry.discovered(entry.profile.copy(catalog = suggested), true)
        assertEquals("Text", entry.profile.model)
        assertEquals("Text", entry.profile.settings.voice.realtimeModel)
        assertEquals("Dictate", entry.profile.settings.voice.sttModel)
        assertTrue(entry.profile.settings.voice.tts.isBlank())
        entry.discovered(entry.profile.copy(model = "Manual").withVoice(VoiceSettings()), false)
        assertEquals("Manual", entry.profile.model)
        assertTrue(entry.profile.settings.voice.stt.isEmpty())
    }

    @Test fun cancellationClosesSingleTestWithoutRecordingALateResult() = runBlocking {
        MockWebServer().use { peer ->
            peer.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val p = peer.profile()
            var late: Check? = null
            val test = launch(Dispatchers.IO) { late = ServiceChecks(Transport()).check(p, listOf(p), Service.Models) }
            assertNotNull(peer.takeRequest(5, TimeUnit.SECONDS))
            withTimeout(3_000) { test.cancelAndJoin() }
            assertNull(late)
            assertEquals(1, peer.requestCount)
        }
    }

    @Test fun handoffExcludesMissingSpeechAndInterruptedContent() {
        val turns = listOf(Message(role = Role.User, text = "Voice message", note = "Missing", voice = true),
            Message(role = Role.Assistant, text = "Unheard", status = Status.Interrupted, voice = true),
            Message(role = Role.User, text = "Which one?"),
            Message(role = Role.Assistant, text = "The second"))
        val restored = Realtime.dialogue(turns)
        assertEquals(2, restored.size)
        assertEquals("user", restored[0].getJSONObject("item").str("role"))
        assertTrue(restored[1].toString().contains("The second"))
        val chat = Chat(profileId = base.id, model = base.model)
        val request = Requests.build(base, chat, turns, emptyList()).toString()
        assertFalse(request.contains("Voice message") || request.contains("Unheard"))
    }
}
