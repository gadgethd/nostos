package dev.nostos

import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.AnnotatedString
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.data.History
import dev.nostos.data.Vault
import dev.nostos.data.entries
import dev.nostos.net.*
import dev.nostos.ui.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/** No real search requests, accounts, locations, handoffs or third-party contacts in CI. */
@RunWith(AndroidJUnit4::class)
class AssistantToolsUiTest {
    @get:Rule val ui = createComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Nostos
    private val lookups = CopyOnWriteArrayList<String>()

    private fun text(s: String) = ui.onNodeWithText(s)
    private fun icon(s: String) = ui.onNodeWithContentDescription(s)
    private fun tap(s: String) = ui.onNode(hasText(s) and hasClickAction()).performScrollTo().performClick()
    private fun waitFor(condition: () -> Boolean) = ui.waitUntil(20_000, condition)
    private fun await(s: String) = waitFor { ui.onAllNodes(hasText(s)).fetchSemanticsNodes().isNotEmpty() }
    private fun fill(label: String, value: String) =
        ui.onNode(hasText(label) and hasSetTextAction()).performScrollTo().performTextInput(value)
    private fun ask(prompt: String) {
        // The profile may already be updated while the opt-in dialog still owns
        // the input window. Wait for the chat to regain focus, then tap to type.
        val message = icon("Message")
        val view = (message.fetchSemanticsNode().root as ViewRootForTest).view
        waitFor { ui.runOnUiThread { view.hasWindowFocus() } }
        message.assertIsDisplayed().performClick().performTextInput(prompt)
        ui.tapSend()
    }

    private fun json(data: JSONObject) = MockResponse().setHeader("Content-Type", "application/json").setBody(data.toString())
    private fun respond(text: String) = json(obj("choices" to JSONArray().put(obj("finish_reason" to "stop",
        "message" to obj("role" to "assistant", "content" to text)))))
    private fun call(name: String, args: JSONObject) = json(obj("choices" to JSONArray().put(
        obj("finish_reason" to "tool_calls", "message" to obj("role" to "assistant", "tool_calls" to JSONArray().put(
            obj("type" to "function", "id" to "id-$name", "function" to obj("name" to name, "arguments" to args.toString()))))))))

    private fun session(old: Boolean = false, limited: Boolean = false, body: (Workspace, History, MockWebServer) -> Unit) {
        val name = "tools-${uid()}.db"
        val db = History(app, name)
        try {
            deviceServer().use { server ->
                val profile = Profile(name = "Studio", model = "Orion", base = server.base(), trusted = true,
                    stream = false).withTools(if (old) ToolPolicy.read(obj("calculator" to true)) else ToolPolicy(searchProvider = SearchProvider.Firecrawl))
                db.save(profile)
                db.preferences(Preferences(welcomeDone = true, selected = profile.id))
                val w = Workspace(app, db, pageRequest = { url ->
                    assertEquals("example.org", url.host)
                    lookups.add(url.toString())
                    PageBody("<main>Worth a visit. <a href='/details'>Park details</a></main>", true)
                }, lookupRequest = { url, data ->
                    lookups.add(url.host)
                    if (limited && url.host == "api.firecrawl.dev") throw Problem("Too many requests", status = 429)
                    when (url.host) {
                        "geocoding-api.open-meteo.com" -> obj("results" to JSONArray().put(obj(
                            "name" to "Bath", "country" to "England", "latitude" to 51.38, "longitude" to -2.36)))
                        "api.open-meteo.com" -> JSONObject("""{
                            "timezone":"Europe/London","current":{"time":"2026-02-10T10:30",
                            "temperature_2m":8,"apparent_temperature":5,"weather_code":3},
                            "daily":{"time":["2026-02-10"],"weather_code":[61],"precipitation_probability_max":[75]}}""")
                        "mcp.parallel.ai" -> obj("results" to JSONArray().put(obj(
                            "title" to "Park finder", "excerpts" to JSONArray().put("Accessible gardens"),
                            "url" to "https://example.org/gardens"))).also { check(data?.str("objective") == "Find reliable primary sources for Bath parks") }
                        "api.firecrawl.dev" -> obj("success" to true, "data" to obj("web" to JSONArray().put(obj(
                            "title" to "City guide", "description" to "A historic city",
                            "url" to "https://example.org/bath?q=parks")))).also { check(data?.str("query") == "Bath parks") }
                        else -> error("Unexpected host")
                    }
                })
                waitFor { w.ready && w.chat != null }
                ui.setContent {
                    NostosTheme(w.prefs) {
                        if (w.page == Page.Tools) ToolSettings(w) else ChatScreen(w)
                        ApprovalDialog(w)
                    }
                }
                body(w, db, server)
                ui.runOnIdle { w.stop() }
            }
        } finally { db.close(); app.deleteDatabase(name) }
    }

    @Test fun upgradedProfileOptsInBeforeWeatherAndDenialDoesNotRunSearch() = session(old = true) { w, db, server ->
        assertTrue(w.chat!!.controls.assistant.isEmpty())
        text("Try assistant tools").performClick()
        text("Cancel").performClick()
        assertTrue(w.profile!!.settings.tools.assistant.isEmpty())
        text("Try assistant tools").performClick()
        text("Enable tools").performClick()
        waitFor { w.chat!!.controls.assistant == Ability.starter }
        assertFalse(Ability.Location in w.profile!!.settings.tools.assistant)
        server.enqueue(call("get_weather", obj("place" to "Bath")))
        server.enqueue(respond("It is overcast."))
        ask("How is the weather in Bath?")
        await("Check the weather?")
        assertTrue(lookups.isEmpty())
        text("Allow once").performClick()
        await("It is overcast.")
        assertEquals(listOf("geocoding-api.open-meteo.com", "api.open-meteo.com"), lookups)
        text("Weather & forecasts").performClick()
        await("Precip. 75%")
        icon("Hide tool details").performClick()
        val turn = JSONObject(server.takeRequest().body.readUtf8())
        assertTrue(turn.getJSONArray("messages").getJSONObject(0).str("content").contains("get_weather"))
        assertFalse(turn.getJSONArray("tools").toString().contains("get_location"))
        val answer = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages").objects().last()
        assertEquals("tool", answer.str("role"))
        assertTrue(answer.str("content").contains("Overcast"))
        assertFalse(answer.str("content").contains("latitude"))
        server.enqueue(call("web_search", obj("query" to "Bath parks")))
        server.enqueue(respond("Search cancelled."))
        ask("Find local parks")
        await("Search the web?")
        text("Bath parks").assertExists()
        text("Deny").performClick()
        await("Search cancelled.")
        assertEquals(2, lookups.size)
        waitFor { db.messages(w.chat!!.id).lastOrNull()?.cards?.singleOrNull()?.stage == "Denied" }
        assertEquals(4, server.requestCount)
    }

    @Test fun manualWebAndWeatherStayOutsideMessagesAndRequireSourceReview() = session { w, _, server ->
        icon("Add").performClick()
        text("Web search").performClick()
        fill("Search terms", "Bath parks")
        ui.activateAfterEdit("Search with Firecrawl")
        await("City guide")
        icon("Review source").performScrollTo().performClick()
        text("Open this source?").assertIsDisplayed()
        text("Cancel").performClick()
        tap("Parallel")
        assertEquals(listOf("api.firecrawl.dev"), lookups)
        tap("Search with Parallel")
        await("Park finder")
        assertEquals("mcp.parallel.ai", lookups.last())
        assertEquals(SearchProvider.Firecrawl, w.policy.searchProvider)
        tap("Weather")
        fill("Town or postcode", "Bath")
        ui.activateAfterEdit("Check with Open-Meteo")
        await("Precip. 75%")
        text("8°C · Overcast").assertExists()
        assertEquals(4, lookups.size)
        assertEquals(0, server.requestCount)
        assertTrue(w.messages.isEmpty())
    }

    @Test fun searchOutageKeepsTheQueryForManualReviewWithoutGuessingOrRetrying() = session(limited = true) { w, _, server ->
        server.enqueue(call("web_search", obj("query" to "Bath parks")))
        server.enqueue(respond("Guess without any evidence"))
        ask("Search for parks")
        waitFor { w.consent != null }
        text("Search the web?").assertIsDisplayed()
        text("Allow once").performClick()
        // The failed receipt arrives before the reply is committed. Let Compose finish
        // updating the thread before traversing the nested actions on that receipt.
        waitFor { !w.sending && w.messages.lastOrNull()?.status == Status.Complete }
        ui.runOnIdle { assertTrue("couldn’t verify" in w.messages.last().text) }
        text("Guess without any evidence").assertDoesNotExist()
        val review = text("Review search & provider").performScrollTo()
        ui.awaitStableTarget(review, scroll = true)
        review.assertIsEnabled().performClick()
        await("Search terms")
        ui.onNode(hasSetTextAction() and hasText("Bath parks")).assertExists()
        tap("Parallel")
        assertEquals(listOf("api.firecrawl.dev"), lookups)
        tap("Search with Parallel")
        await("Park finder")
        assertEquals(listOf("api.firecrawl.dev", "mcp.parallel.ai"), lookups)
        assertEquals(1, server.requestCount)
        assertEquals(2, w.messages.size)
    }

    @Test fun pastedAddressesAreReviewedLocallyAndNeverBecomeSearchQueries() = session { w, _, server ->
        icon("Add").performClick()
        text("Web search").performClick()
        fill("Search terms", "https://example.org/bath?token=private")
        await("Review address")
        ui.activateAfterEdit("Review address")
        ui.onNodeWithText("Use a public HTTPS page", substring = true).assertExists()
        text("Read on phone").assertDoesNotExist()
        ui.onNode(hasText("Page address") and hasSetTextAction()).performTextReplacement("example.org/bath")
        ui.activateAfterEdit("Review address")
        await("Read on phone")
        text("https://example.org/bath").assertExists()
        assertTrue(lookups.isEmpty())
        tap("Read on phone")
        await("Park details")
        tap("Back to address")
        await("Page address")
        assertEquals(listOf("https://example.org/bath"), lookups)
        assertEquals(0, server.requestCount)
        assertTrue(w.messages.isEmpty())
    }

    private fun back() {
        ui.waitForIdle()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
    }

    private fun visible(value: String) = waitFor { text(value).isDisplayed() }

    @Test fun backFromLinkedPageShowsThePriorArticleWithoutFetchingItAgain() = session { w, _, server ->
        val article = "https://example.org/bath"
        val details = "https://example.org/details"

        icon("Add").performClick()
        text("Web search").performClick()
        tap("Page")
        fill("Page address", article)
        ui.activateAfterEdit("Review address")
        await("Read on phone")
        tap("Read on phone")
        await("Park details")
        tap("Park details")
        visible(details)
        assertEquals(listOf(article), lookups)
        tap("Read on phone")
        await("Read again")
        back()

        // ModalBottomSheet hides itself before invoking onDismissRequest. Checking for
        // a node alone can pass even when Android shows only an invisible scrim.
        visible(article)
        await("Park details")
        tap("Park details")
        visible(details)
        tap("Previous source")
        visible(article)
        back()
        visible("Page address")
        assertEquals(listOf(article, details), lookups)
        assertEquals(0, server.requestCount)
        assertTrue(w.messages.isEmpty())
    }

    @Test fun actualSourcesStaySeparateFromGeneratedLinksAndReaderNeedsAnExplicitTap() = session { w, _, server ->
        server.enqueue(call("web_search", obj("query" to "Bath parks")))
        server.enqueue(respond("See [the guide](https://example.org/bath?q=parks) or https://invented.example.org/."))
        ask("Search for parks")
        await("Search the web?")
        text("Allow once").performClick()
        waitFor { ui.onAllNodesWithContentDescription("Review sources").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Some links in the reply", substring = true).assertExists()
        assertEquals(1, lookups.size)
        icon("Review sources").performClick()
        tap("City guide")
        await("Read on phone")
        text("Back to sources").assertExists()
        assertEquals(1, lookups.size)
        tap("Read on phone")
        await("Park details")
        assertEquals("https://example.org/bath?q=parks", lookups.last())
        tap("Park details")
        text("https://example.org/details").assertExists()
        assertEquals(2, lookups.size)
        tap("Search this site")
        await("Only this site (optional)")
        ui.onNode(hasSetTextAction() and hasText("example.org")).assertExists()
        assertEquals(2, server.requestCount)
        assertEquals(2, w.messages.size)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun tappingACitationShowsTheExactReviewedSourceBeforeAnyPageAccess() = session { w, _, server ->
        server.enqueue(call("web_search", obj("query" to "Bath parks")))
        server.enqueue(respond("Try the city parks [S1]."))
        ask("Search for parks")
        await("Search the web?")
        text("Allow once").performClick()
        waitFor { ui.onAllNodesWithContentDescription("Review sources").fetchSemanticsNodes().isNotEmpty() }
        val answer = ui.onNode(hasText("Try the city parks example.org.", substring = true))
        waitFor { ui.onAllNodes(hasText("Try the city parks example.org.", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        answer.performScrollTo().performFirstLinkClick()
        await("Read on phone")
        text("Back to chat").assertExists()
        text("https://example.org/bath?q=parks").assertExists()
        assertEquals(listOf("api.firecrawl.dev"), lookups)
        assertTrue(w.messages.last().text.contains("https://example.org/bath?q=parks"))
        assertEquals(2, server.requestCount)
    }

    @Test fun researchKeepsTheAnswerFirstAndBothToolReceiptsInSources() = session { _, _, server ->
        val url = "https://example.org/bath?q=parks"
        server.enqueue(call("web_search", obj("query" to "Bath parks")))
        server.enqueue(call("read_web_page", obj("url" to url)))
        server.enqueue(respond("Worth a visit."))
        ask("Find and read the park guide")
        await("Search the web?")
        text("Allow once").performClick()
        await("Read this web page?")
        text(url).assertExists()
        text("Allow once").performClick()
        await("1 source · 1 read")
        text("Worth a visit.").assertExists()
        icon("Inspect tool call").assertDoesNotExist()
        icon("Review sources").performScrollTo().performClick()
        await("Search activity")
        ui.onAllNodesWithContentDescription("Inspect tool call").assertCountEquals(2)
        tap("Read web page")
        await("Tool request")
        text(url).assertExists()
        tap("Done")
        await("1 source · 1 read")
        assertEquals(3, server.requestCount)
        assertEquals(listOf("api.firecrawl.dev", url), lookups)
    }

    @Test fun providerKeysStaySeparateAndChangingTheSelectionNeverTransmitsOne() = session { w, db, server ->
        val vault = Vault(app)
        val first = uid()
        val second = uid()
        val refs = mutableSetOf<String>()
        val parallel = Destination.parse(PARALLEL_ENDPOINT, false).base
        val firecrawl = Destination.parse(SEARCH_ENDPOINT, false).base
        try {
            icon("Add").performClick()
            text("Tools & MCP").performClick()
            tap("Search provider")
            tap("Parallel")
            fill("Parallel key (optional)", first)
            ui.activateAfterEdit("Save search settings", afterTyping = true)
            waitFor { !w.pendingEditor && w.policy.parallelCredential.isNotEmpty() }
            val one = w.policy.parallelCredential.also(refs::add)
            assertEquals(first, vault.get(parallel, one))
            assertTrue(runCatching { vault.get(firecrawl, one) }.isFailure)
            assertFalse(db.profiles().single().settings.tools.json().toString().contains(first))
            tap("Search provider")
            tap("Firecrawl")
            fill("Firecrawl key (optional)", second)
            ui.activateAfterEdit("Save search settings", afterTyping = true)
            waitFor { !w.pendingEditor && w.policy.firecrawlCredential.isNotEmpty() }
            val two = w.policy.firecrawlCredential.also(refs::add)
            assertNotEquals(one, two)
            assertEquals(first, vault.get(parallel, one))
            assertEquals(second, vault.get(firecrawl, two))
            assertTrue(runCatching { vault.get(parallel, two) }.isFailure)
            tap("Search provider")
            tap("Remove saved Firecrawl key")
            tap("Save search settings")
            waitFor { !w.pendingEditor && w.policy.firecrawlCredential.isEmpty() }
            assertTrue(runCatching { vault.get(firecrawl, two) }.isFailure)
            assertEquals(first, vault.get(parallel, one))
            assertEquals(0, server.requestCount)
            assertTrue(lookups.isEmpty())
        } finally {
            refs.forEach { vault.delete(it) }
        }
    }

    @Test fun backFromNotebookEditorRestoresTheListAndKeepsUndiscardedText() = session { _, _, server ->
        icon("Add").performClick()
        text("Notebook").performClick()
        tap("Add a note or task")
        visible("Add to notebook")
        back()
        visible("Search notebook")
        tap("Add a note or task")
        // Set the value without requesting an IME. Back should act on the editor.
        ui.onNode(hasText("Task") and hasSetTextAction()).performSemanticsAction(SemanticsActions.SetText) {
            it(AnnotatedString("Spare cable"))
        }
        visible("Spare cable")
        back()
        visible("Discard this entry?")
        back()
        waitFor { ui.onAllNodes(hasText("Discard this entry?")).fetchSemanticsNodes().isEmpty() }
        visible("Spare cable")
        tap("Save to notebook")
        waitFor { ui.onAllNodesWithContentDescription("Complete Spare cable").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, server.requestCount)
    }

    @Test fun notebookSupportsAddCompleteReopenAndConfirmedRemoval() = session { w, db, server ->
        icon("Add").performClick()
        text("Notebook").performClick()
        tap("Add a note or task")
        fill("Task", "Oats")
        fill("List (optional)", "Shopping")
        ui.activateAfterEdit("Save to notebook")
        waitFor { ui.onAllNodesWithContentDescription("Complete Oats").fetchSemanticsNodes().isNotEmpty() }
        val owner = w.profile!!.id
        assertEquals("Shopping", db.entries(owner).single().category)
        icon("Complete Oats").performScrollTo().performClick()
        waitFor { ui.onAllNodesWithContentDescription("Reopen Oats").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(db.entries(owner).single().done)
        icon("Reopen Oats").performScrollTo().performClick()
        waitFor { ui.onAllNodesWithContentDescription("Complete Oats").fetchSemanticsNodes().isNotEmpty() }
        assertFalse(db.entries(owner).single().done)
        icon("Delete item").performScrollTo().performClick()
        text("Cancel").performClick()
        assertEquals(1, db.entries(owner).size)
        icon("Delete item").performScrollTo().performClick()
        text("Delete").performClick()
        waitFor { db.entries(owner).isEmpty() }
        assertEquals(0, server.requestCount)
    }

    @Test fun customServerRequiresReviewAndPerCallConsentBeforeMcpRoundTrip() = session { w, db, server ->
        deviceServer().use { peer ->
            fun rpc(id: Int, result: JSONObject) = json(obj("jsonrpc" to "2.0", "id" to id, "result" to result))
            fun discovery() {
                peer.enqueue(rpc(1, obj("protocolVersion" to "2025-06-18", "capabilities" to obj("tools" to obj()))))
                peer.enqueue(MockResponse().setResponseCode(202))
                peer.enqueue(rpc(2, obj("tools" to JSONArray().put(obj("name" to "opening_hours",
                    "description" to "Find opening hours", "inputSchema" to obj("type" to "object", "properties" to obj()))))))
            }
            discovery()
            icon("Add").performClick()
            text("Tools & MCP").performClick()
            tap("Add MCP server")
            fill("MCP URL", peer.base())
            tap("Trust this LAN server")
            ui.activateAfterEdit("Connect & review tools")
            await("opening_hours")
            assertTrue(w.profile!!.settings.tools.connections.isEmpty())
            tap("opening_hours")
            tap("Approve selected tools")
            waitFor { !w.pendingEditor && w.chat!!.controls.remoteTools.size == 1 }
            assertEquals(3, peer.requestCount)
            icon("Back").performClick()
            server.enqueue(call("mcp_opening_hours", obj()))
            server.enqueue(respond("The museum opens at ten."))
            discovery()
            peer.enqueue(rpc(3, obj("content" to JSONArray().put(obj("type" to "text", "text" to "10 am")))))
            ask("When does the museum open?")
            await("Approve external action?")
            text("opening_hours").assertExists()
            ui.onNodeWithText(peer.base(), substring = true).assertExists()
            assertEquals(3, peer.requestCount)
            text("Allow once").performClick()
            await("The museum opens at ten.")
            assertEquals(7, peer.requestCount)
            val call = List(7) { JSONObject(peer.takeRequest().body.readUtf8()) }.last()
            assertEquals("tools/call", call.str("method"))
            assertEquals("opening_hours", call.getJSONObject("params").str("name"))
            waitFor { db.messages(w.chat!!.id).lastOrNull()?.cards?.singleOrNull()?.stage == "Completed" }
            assertTrue(w.messages.last().cards.single().result.contains("10 am"))
            assertEquals(2, server.requestCount)
        }
    }
}
