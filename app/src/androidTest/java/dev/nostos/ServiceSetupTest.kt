package dev.nostos

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.data.History
import dev.nostos.ui.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ServiceSetupTest {
    @get:Rule val ui = createComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Nostos

    private fun await(label: String) = ui.waitUntil(timeoutMillis = 10_000) {
        ui.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()
    }
    private fun text(label: String) = ui.onNodeWithText(label)
    private fun tap(label: String) = text(label).performScrollTo().performClick()
    private fun option(label: String) = ui.onNode(hasText(label) and hasAnyAncestor(hasScrollToIndexAction()))
    private fun field(label: String) = ui.onNode(hasSetTextAction() and hasText(label))
    private fun browse(label: String) = ui.onNodeWithContentDescription("Browse $label").performScrollTo().performClick()

    @Test fun rootDiscoveryRetainsTheTypedKeyWhenApprovingTheSameHttpAddress() {
        val name = "root-${uid()}.db"
        val db = History(app, name)
        try {
            deviceServer().use { server ->
                val root = server.base().substringBefore("/demo/v1")
                server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(
                    """{"data":[{"id":"Orion","mode":"chat"}]}"""))
                val w = Workspace(app, db)
                ui.waitUntil(10_000) { w.ready }
                ui.runOnIdle { w.editProfile() }
                ui.setContent { NostosTheme(w.prefs) { EndpointEditor(w) } }
                tap("Find models")
                text("Enter the server address first.").assertExists()
                field("Server address").performTextReplacement(root)
                tap("Advanced")
                tap("Use root paths")
                tap("Done")
                field("API key (optional)").performTextReplacement("fixture-only")
                ui.activateAfterEdit("Find models")
                assertEquals(0, server.requestCount)
                tap("Trust unencrypted LAN")
                text("Model list · GET $root/models").assertExists()
                tap("Find models")
                await("1 model found")
                val request = server.takeRequest()
                assertEquals("/models", request.path)
                assertTrue(request.getHeader("Authorization") == "Bearer fixture-only")
                assertEquals(1, server.requestCount)
                assertTrue(db.profiles().isEmpty())
            }
        } finally {
            db.close()
            app.deleteDatabase(name)
        }
    }

    @Test fun oneServerSaveDiscoversAndReusesVoiceChoicesOffline() {
        val name = "discovery-${uid()}.db"
        val db = History(app, name)
        try {
            deviceServer().use { server ->
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val body = when (request.path) {
                            "/demo/v1/models" -> """{"data":[
                                {"id":"Orion","mode":"chat"},{"id":"Cirrus"},
                                {"id":"Listen","type":"transcription"},
                                {"id":"Synth","type":"speech"},{"id":"Sonata","type":"speech","voices":["Cove","Bay"]},
                                {"id":"Call","type":"realtime","voices":["Lark","Wren"]}]}"""
                            else -> return MockResponse().setResponseCode(404)
                        }
                        return MockResponse().setHeader("Content-Type","application/json").setBody(body)
                    }
                }
                val w = Workspace(app, db)
                ui.waitUntil(5_000) { w.ready }
                ui.runOnIdle { w.editProfile() }
                ui.setContent {
                    NostosTheme(w.prefs) {
                        when (w.page) {
                            Page.Editor -> EndpointEditor(w)
                            Page.VoiceSetup -> VoiceSetup(w)
                            else -> ChatScreen(w)
                        }
                    }
                }
                field("Server address").performTextReplacement(server.base())
                ui.activateAfterEdit("Find models")
                val trustWarning = ui.onNodeWithText("Trusted LAN is off", substring = true)
                trustWarning.assertExists()
                assertEquals(0, server.requestCount)
                tap("Trust unencrypted LAN")
                trustWarning.assertDoesNotExist()
                field("Server address").performTextReplacement(server.base().substringAfter("://"))
                assertFalse(w.editor().profile.trusted)
                ui.activateAfterEdit("Trust unencrypted LAN")
                assertEquals(0, server.requestCount)
                tap("Find models")
                await("6 models found")
                text("Synth").assertDoesNotExist()
                text("2 models listed").assertExists()
                assertEquals(1, server.requestCount)
                tap("Chat")
                browse("chat completions models")
                await("Choose a model")
                field("Search models").performTextInput("ori")
                option("Orion").performClick()
                tap("Done")
                tap("Transcription")
                field("Transcription model").assert(hasText("Listen"))
                tap("Done")
                tap("Speech")
                browse("speech models")
                await("Search models")
                option("Sonata").performClick()
                field("Speech model").assert(hasText("Sonata"))
                browse("speech voices")
                await("Choose a voice")
                option("Cove").performClick()
                tap("Done")
                text("Voice · Cove").assertExists()
                tap("Realtime")
                field("Realtime model").assert(hasText("Call"))
                browse("realtime voices")
                await("Choose a voice")
                option("Lark").performClick()
                tap("Done")
                tap("Continue")
                // The server is saved just before the first conversation and assistant offer are set up.
                ui.waitUntil(10_000) { w.profiles.isNotEmpty() && !w.pendingEditor }
                val profile = w.profiles.single()
                assertEquals(server.base(), profile.base)
                assertEquals(Page.Assistant, w.page)
                assertTrue(w.setupOffer)
                assertEquals("Orion", w.chat?.model)
                assertEquals(6, profile.catalog.size)
                assertTrue(profile.directory.checked)
                assertEquals(1, server.requestCount)
                val request = server.takeRequest()
                assertEquals("GET", request.method)
                assertEquals("/demo/v1/models", request.path)
                val v = db.profiles().single().settings.voice
                assertEquals(listOf(profile.id, profile.id, profile.id), listOf(v.stt, v.tts, v.realtime))
                assertEquals(listOf("Listen", "Sonata", "Cove", "Call", "Lark"),
                    listOf(v.sttModel, v.ttsModel, v.ttsVoice, v.realtimeModel, v.realtimeVoice))
                assertEquals(profile, db.profiles().single())
                ui.runOnIdle { w.navigate(Page.VoiceSetup, profile) }
                tap("Speech")
                field("Speech model").assert(hasText("Sonata"))
                tap("Done")
                tap("Transcription")
                browse("transcription models")
                option("Listen").assertExists()
                assertEquals(1, server.requestCount)
            }
        } finally {
            db.close()
            app.deleteDatabase(name)
        }
    }

    @Test fun gatewayRootShowsBoundVoicesAndExplicitStreamingCandidates() {
        val name = "gateway-${uid()}.db"
        val db = History(app, name)
        try {
            deviceServer().use { server ->
                val root = server.base().removeSuffix("/demo/v1")
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val body = when (request.path) {
                            "/v1/models" -> """{"data":[{"id":"Lantern","input":["text"],
                                "gateway":{"managed":true,"preferred":true}}]}"""
                            "/api/media-catalog" -> """{"stt":{"available":true,"inference_ready":true,"model":"Ear"},
                                "tts":{"available":true,"models":[{"key":"Harbor"}],"voices":[{"id":"May","model":"Harbor"}]}}"""
                            "/api/docs/reference" -> """{"openapi":"3.1.0","endpoints":[
                                {"method":"POST","path":"/v1/chat/completions"},
                                {"method":"POST","path":"/v1/audio/transcriptions"},
                                {"method":"POST","path":"/v1/audio/speech"},
                                {"method":"POST","path":"/api/tts/stream","operation":{"requestBody":{"content":{
                                  "application/json":{"schema":{"properties":{"model":{"enum":["Harbor","Dove"]}}}}}}}}
                            ]}"""
                            else -> return MockResponse().setResponseCode(404)
                        }
                        return MockResponse().setHeader("Content-Type","application/json").setBody(body)
                    }
                }
                val w = Workspace(app, db)
                ui.waitUntil(5_000) { w.ready }
                ui.runOnIdle { w.editProfile() }
                ui.setContent {
                    NostosTheme(w.prefs) {
                        when (w.page) {
                            Page.Editor -> EndpointEditor(w)
                            Page.VoiceSetup -> VoiceSetup(w)
                            else -> ChatScreen(w)
                        }
                    }
                }
                field("Server address").performTextReplacement("$root/")
                ui.activateAfterEdit("Trust unencrypted LAN")
                text("Model list · GET $root/v1/models").assertExists()
                tap("Advanced")
                tap("Legacy gateway catalogs")
                tap("Done")
                assertEquals(0, server.requestCount)
                tap("Find models")
                await("Lantern")
                val p = w.editor().profile
                assertTrue(p.gatewayCatalogs)
                assertEquals("$root/v1", p.base)
                assertEquals("Ear", p.directory.gateway?.transcriptionBackend)
                tap("Transcription")
                browse("transcription models")
                await("Search models")
                text("Backend name · Check request ID").assertExists()
                text("Enter manually").performClick()
                tap("Done")
                tap("Speech")
                browse("speech models")
                await("Search models")
                text("Harbor").performClick()
                browse("speech voices")
                await("Choose a voice")
                text("May").performClick()
                browse("speech models")
                await("Search models")
                text("Streaming ID · Preview first").assertExists()
                text("Dove").performClick()
                browse("speech voices")
                await("Choose a voice")
                text("May").assertDoesNotExist()
                text("Enter manually").performClick()
                tap("Done")
                tap("Continue")
                ui.waitUntil(10_000) { w.profiles.isNotEmpty() && !w.pendingEditor }
                val saved = db.profiles().single()
                assertEquals("Dove",saved.settings.voice.ttsModel)
                assertEquals("",saved.settings.voice.ttsVoice)
                assertEquals("",saved.settings.voice.sttModel)
                assertEquals(p.catalog,saved.catalog)
                assertEquals(p.base,saved.base)
                assertEquals(3,server.requestCount)
                repeat(3) { assertEquals("GET", server.takeRequest().method) }
            }
        } finally {
            db.close()
            app.deleteDatabase(name)
        }
    }

    @Test fun enablingGatewayOnExistingProfileOnlyRefreshesOnExplicitTapAndPreservesVoice() {
        val name = "existing-${uid()}.db"
        val db = History(app,name)
        try {
            deviceServer().use { server ->
                val p = Profile(name = "Home", base = server.base().removeSuffix("/demo/v1") + "/v1",
                    model = "Lantern", trusted = true).recordUse("Unlisted", Service.Speech,"May")
                val voice = VoiceSettings(stt = p.id, sttModel = "Listen", tts = p.id, ttsModel = "Unlisted", ttsVoice = "May")
                db.save(p.withVoice(voice))
                db.preferences(Preferences(selected = p.id, welcomeDone = true))
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val json = when (request.path) {
                            "/v1/models" -> """{"data":[{"id":"Lantern","input":["text"],"gateway":{"managed":true}}]}"""
                            "/api/media-catalog" -> """{"tts":{"available":true,"models":[{"key":"Harbor"}]}}"""
                            "/api/docs/reference" -> """{"openapi":"3.1.0","endpoints":[{"method":"POST","path":"/v1/audio/speech"}]}"""
                            else -> return MockResponse().setResponseCode(404)
                        }
                        return MockResponse().setHeader("Content-Type","application/json").setBody(json)
                    }
                }
                val w = Workspace(app, db)
                ui.waitUntil(5_000) { w.ready }
                ui.runOnIdle { w.navigate(Page.Endpoints); w.editProfile(w.profiles.single()) }
                ui.setContent {
                    NostosTheme(w.prefs) {
                        if (w.page == Page.Editor) EndpointEditor(w) else Endpoints(w)
                    }
                }
                tap("Server address")
                tap("Advanced")
                tap("Legacy gateway catalogs")
                tap("Done")
                tap("Done")
                assertEquals(0,server.requestCount)
                tap("Refresh services & models")
                ui.waitUntil(10_000) { w.editor().profile.directory.gateway != null }
                tap("Save changes")
                ui.waitUntil(5_000) { w.page == Page.Endpoints }
                val updated = db.profiles().single()
                assertTrue(updated.gatewayCatalogs)
                assertEquals(p.id,updated.id)
                assertEquals(p.base,updated.base)
                assertEquals("Unlisted",updated.suggestion(Service.Speech))
                assertEquals(Evidence.Reported,updated.info("Harbor").evidence(Service.Speech))
                assertEquals("May",updated.voicesFor(Service.Speech,"Unlisted").single().id)
                assertEquals(voice,w.selected?.settings?.voice)
                assertEquals(3,server.requestCount)
                repeat(3) { assertEquals("GET",server.takeRequest().method) }
            }
        } finally {
            db.close()
            app.deleteDatabase(name)
        }
    }

    @Test fun editingKeylessServerRetainsUnlistedSpeechAcrossRefreshAndSave() {
        val name = "keyless-${uid()}.db"
        val db = History(app, name)
        try {
            deviceServer().use { server ->
                val p = Profile(name = "Library", base = server.base(), trusted = true, model = "Orion")
                    .recordUse("Unlisted", Service.Speech, "Sea")
                db.save(p)
                db.preferences(Preferences(selected = p.id, welcomeDone = true))
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest) =
                        if (request.path == "/demo/v1/models") MockResponse().setBody("""{"data":[{"id":"Orion"}]}""")
                        else MockResponse().setResponseCode(404)
                }
                val w = Workspace(app, db)
                ui.waitUntil(5_000) { w.ready }
                ui.runOnIdle { w.navigate(Page.Endpoints); w.editProfile(w.profiles.single()) }
                ui.setContent {
                    NostosTheme(w.prefs) {
                        if (w.page == Page.Editor) EndpointEditor(w) else Endpoints(w)
                    }
                }
                tap("Refresh services & models")
                ui.waitUntil(10_000) { w.editor().profile.directory.checked }
                tap("Save changes")
                ui.waitUntil(5_000) { w.page == Page.Endpoints }
                val updated = db.profiles().single()
                assertEquals("Orion", updated.model)
                assertEquals("Unlisted", updated.suggestion(Service.Speech))
                assertEquals("Sea", updated.voicesFor(Service.Speech, "Unlisted").single().id)
                assertTrue(updated.directory.checked)
                repeat(server.requestCount) { assertNull(server.takeRequest().getHeader("Authorization")) }
            }
        } finally {
            db.close()
            app.deleteDatabase(name)
        }
    }

    @Test fun voiceOnlyProfileRefreshLeavesExistingSpeechAndOtherServersAlone() {
        val name = "services-${uid()}.db"
        val db = History(app, name)
        try {
            deviceServer().use { server ->
                val speech = Profile(name = "Studio", base = server.base(), trusted = true)
                val chat = Profile(name = "Library", base = "https://ai.example/v1", model = "Orion")
                val v = VoiceSettings(stt = chat.id, sttModel = "Listen", tts = speech.id, ttsModel = "Former")
                db.save(chat.withVoice(v))
                db.save(speech)
                db.preferences(Preferences(selected = chat.id, welcomeDone = true))
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        if (request.path == "/demo/v1/models") MockResponse().setBody("""{"data":[{"id":"Synth","type":"speech"}]}""")
                        else MockResponse().setResponseCode(404)
                }
                val w = Workspace(app, db)
                ui.waitUntil(5_000) { w.ready }
                ui.runOnIdle { w.navigate(Page.VoiceSetup) }
                ui.setContent { NostosTheme(w.prefs) { VoiceSetup(w) } }
                tap("Speech")
                browse("speech models")
                ui.onNode(hasText("Former") and !hasSetTextAction()).assertExists()
                assertEquals(0, server.requestCount)
                text("Refresh services & models").performClick()
                await("Synth")
                assertEquals(v, w.selected?.settings?.voice)
                assertTrue(w.profiles.first { it.id == chat.id }.catalog.isEmpty())
                text("Synth").performClick()
                field("Speech model").assert(hasText("Synth"))
                assertEquals("Former", db.profiles().first { it.id == chat.id }.settings.voice.ttsModel)
                ui.waitUntil(5_000) { db.profiles().first { it.id == speech.id }.directory.checked }
            }
        } finally {
            db.close()
            app.deleteDatabase(name)
        }
    }
}
