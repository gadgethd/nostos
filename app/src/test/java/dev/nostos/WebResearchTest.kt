package dev.nostos

import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.tools.*
import java.time.Instant
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal fun unavailableSearch(transport: Transport, status: Int? = 429): ToolKit {
    val c = Controls(assistant = setOf(Ability.Web))
    val live = LiveInformation({ _, _ -> throw Problem("Private service detail", status = status) }, { error("No location") })
    val phone = object : Phone {
        override suspend fun position(): ApproximatePosition = error("No position")
        override suspend fun battery(): JSONObject = error("No battery")
        override suspend fun open(action: PhoneAction) = error("No intent")
    }
    val device = DeviceMcp(c, emptyList(), { error("No website") },
        assistant = AssistantTools(c.assistant, live, phone, null))
    return ToolKit(c, null, McpClient(transport), { true }, { _, _ -> true }, device)
}

class WebResearchTest {
    private val now = Instant.parse("2026-01-07T10:00:00Z")
    private val article = "https://news.example.org/travel"
    private val search = obj("query" to "underground post", "kind" to "news", "period" to "week", "site" to "example.org")
    private fun result(url: String) = obj("url" to url, "title" to "A railway", "snippet" to "Mail Rail",
        "date" to "6 hours ago", "imageUrl" to "https://images.example.org/personal")
    private val index = obj("success" to true, "data" to obj("news" to JSONArray().apply {
        put(result("$article?utm_source=ref#about"))
        put(result(article))
        put(result("https://outside.example.org.evil.net/"))
        put(result("https://notexample.org/"))
        put(result("https://example.org/?signature=secret"))
        put(result("https://example.org/home"))
    }))
    private fun receipt(name: String, result: String) =
        ToolCard(uid(), name, "{}", result = result, stage = "Completed")

    @Test fun extraRoundsAreReadOnlyAndAllToolLoopsAreBounded() {
        val budget = ToolBudget()
        val actions = ToolBudget()
        repeat(4) {
            budget.accept(listOf("web_search"))
            actions.accept(listOf("set_alarm"))
        }
        assertTrue(actions.finished)
        assertThrows(Problem::class.java) { actions.accept(listOf("web_search")) }
        assertFalse(budget.finished)
        assertThrows(Problem::class.java) { budget.accept(listOf("open_dialer")) }
        val specs = listOf("mcp_change_item", "web_search", "read_web_page", "get_location", "save_note")
            .map { FunctionSpec(it, "", obj()) }
        assertEquals(listOf("web_search", "read_web_page"), budget.available(specs).map { it.name })
        budget.accept(listOf("read_web_page", "read_web_page"))
        budget.accept(listOf("search_pages"))
        assertTrue(budget.finished)
        assertTrue(budget.available(specs).isEmpty())
        assertThrows(Problem::class.java) { budget.accept(listOf("web_search")) }
        val many = ToolBudget()
        many.accept(List(8) { "read_web_page" })
        assertTrue(many.finished)
        assertThrows(Problem::class.java) { many.accept(listOf("read_web_page")) }
    }

    @Test fun movesOnTheApprovedHostAreBoundedAndUseTheFinalPageAsTheLinkBase() = runBlocking {
        val visited = mutableListOf<String>()
        val start = article.toHttpUrl()
        val body = readPublicPage(start) { target ->
            visited += target.toString()
            if (visited.size == 1) PageStep.Moved("/new/path/#intro")
            else PageStep.Content(PageBody("""<main>Train times <a href="visit">Visit</a></main>""", true))
        }
        assertEquals(listOf(article, "https://news.example.org/new/path/"), visited)
        val page = PageIndex(emptyList()).read(start, body, "times")
        assertEquals(visited.last(), page.url)
        assertEquals("https://news.example.org/new/path/visit", page.links.single().second)
        for (blocked in listOf(null, "", "/travel#loop", "http://news.example.org/ab", "https://example.org/",
            "https://news.example.org.evil.net/", "//localhost/", "https://news.example.org:9443/",
            "/path?access_token=hidden", "https://secret@news.example.org/", "/foo\\bar")) {
            var calls = 0
            assertThrows(Problem::class.java) {
                runBlocking { readPublicPage(start) { calls++; PageStep.Moved(blocked) } }
            }
            assertEquals(blocked, 1, calls)
        }
        var calls = 0
        assertThrows(Problem::class.java) {
            runBlocking { readPublicPage(start) { PageStep.Moved("/hop/${++calls}") } }
        }
        assertEquals(4, calls)
    }

    @Test fun lastResearchResponseIsGroundedAndCannotIssueAnotherActionOrRepeatAPanel() = runBlocking {
        MockWebServer().use { peer ->
            val p = peer.profile().copy(stream = false)
            val c = p.settings.tools.defaults()
            val chat = Chat(profileId = p.id, model = p.model, controls = c)
            val question = Message(role = Role.User, text = "Who was the conductor?", choice = "one-time choice")
            val device = DeviceMcp(c, emptyList(), { PageBody("Conductor in the railway museum.", false) })
            val wire = Transport()
            val approved = mutableListOf<Approval>()
            val kit = ToolKit(c, null, McpClient(wire), { approved.add(it); true }, { _, _ -> true }, device)
            suspend fun attempt(final: String): Progress {
                repeat(6) { n ->
                    val call = obj("id" to uid(), "type" to "function", "function" to obj("name" to DeviceMcp.READ,
                        "arguments" to obj("url" to "$article/$n").toString()))
                    val msg = obj("role" to "assistant", "tool_calls" to JSONArray().put(call))
                    peer.enqueue(mockJson(obj("choices" to JSONArray().put(obj("message" to msg, "finish_reason" to "tool_calls")))))
                }
                val answer = obj("role" to "assistant", "content" to final)
                peer.enqueue(mockJson(obj("choices" to JSONArray().put(obj("message" to answer, "finish_reason" to "stop")))))
                return ChatEngine(wire).generate(p, chat, listOf(question), Message(role = Role.Assistant), kit) {
                    assertFalse(it.message.text.contains("<tool_call>"))
                }
            }
            val result = attempt("No name was given.")
            assertEquals("No name was given.", result.message.text)
            assertEquals(6, result.message.cards.size)
            assertEquals(6, approved.size)
            val sent = List(7) { JSONObject(peer.takeRequest().body.readUtf8()) }
            assertEquals(1, sent.count { "one-time choice" in it.toString() })
            val last = sent.last()
            assertFalse(last.has("tools"))
            val messages = last.getJSONArray("messages").objects()
            assertEquals(listOf("system", "user"), messages.map { it.str("role") })
            assertTrue(messages.last().str("content").endsWith(question.text))
            assertTrue("Conductor in the railway museum" in messages.last().str("content"))
            val e = runCatching { attempt("<tool_call> <function=web_search>") }.exceptionOrNull()
            assertTrue(e is Problem && e.reason.contains("instead of an answer"))
            assertEquals(12, approved.size)
        }
    }

    @Test fun filtersApplyBeforeAndAfterProviderLookupAndKeepNoImagesOrTracking() {
        val request = WebQuery.parse(search)
        assertEquals("site:example.org underground post", request.body().str("query"))
        assertEquals("qdr:w", request.body().str("tbs"))
        assertEquals("news", request.body().getJSONArray("sources").getString(0))
        assertTrue("example.org" in request.summary && "Past week" in request.summary && "News" in request.summary)
        val data = request.results(index, now)
        assertTrue(data.toString().length <= 7600)
        val hits = data.getJSONArray("untrusted_search_results").objects()
        assertEquals(listOf(article, "https://example.org/home"), hits.map { it.str("url") })
        assertEquals("Mail Rail", hits.first().str("snippet"))
        assertEquals(article, WebQuery.sourceUrl("$article?source=post_page-----abc")?.toString())
        assertEquals("$article?source=catalog", WebQuery.sourceUrl("$article?source=catalog")?.toString())
        assertEquals("6 hours ago", hits.first().str("date"))
        assertFalse(data.toString().contains("personal"))
        assertEquals(now.toString(), data.str("retrieved_utc"))
        val inline = WebQuery.parse(obj("query" to "underground site:EXAMPLE.ORG post"))
        assertEquals(request.query, inline.query)
        assertFalse(inline.body().has("tbs"))
    }

    @Test fun maliciousFiltersAndEmptyResultsCannotSilentlyExpandScope() {
        for (value in listOf("localhost", "http://example.org/", "user@example.org", "site.org/?key=private",
            "192.168.0.1", "example.org:8080", "test.local", "one.org two.org", "example.org#home")) {
            assertThrows(Problem::class.java) { WebQuery.parse(obj("query" to "tea", "site" to value)) }
        }
        assertThrows(Problem::class.java) { WebQuery.parse(obj("query" to "site:one.org site:two.org tea")) }
        assertThrows(Problem::class.java) { WebQuery.parse(obj("query" to "site:example.org")) }
        assertThrows(Problem::class.java) { WebQuery.parse(obj("query" to "tea", "period" to "ever")) }
        assertThrows(Problem::class.java) { WebQuery.parse(obj("query" to "tea", "kind" to "video")) }
        val noMatch = WebQuery.parse(obj("query" to "tea", "kind" to "news", "site" to "another.org"))
        assertThrows(Problem::class.java) { noMatch.results(index, now) }
    }

    @Test fun rankingFindsRareEvidenceAndFurtherPassagesRemainLocalToTheActiveSession() {
        val index = PageIndex(emptyList())
        val content = "This is how the ride works. ".repeat(1200) +
            "Boarding included, the journey lasts approximately 15 minutes. " +
            "Day trips begin over here. ".repeat(1000) + "Emergency exits are illuminated."
        val page = index.read(article.toHttpUrl(), PageBody(content, false), "how long is the ride")
        assertTrue("15 minutes" in page.text)
        assertFalse("Emergency" in page.text)
        assertTrue("illuminated" in index.search("Emergency exits"))
        val saved = receipt(DeviceMcp.READ, obj("untrusted_web_content" to page.data()).toString())
        val restarted = PageIndex(listOf(Message(role = Role.Assistant, cards = listOf(saved))))
        assertFalse("illuminated" in restarted.search("Emergency exits"))
        assertTrue("15 minutes" in restarted.search("journey"))
    }

    private fun checkPassageEdges(width: Int, find: (String, String) -> String) {
        // Vary the same fact across a complete stride of overlapping windows.
        // Its answer must survive both before and after the actual search terms.
        val query = "visitor lockers"
        val answer = "west entrance"
        val gap = " beyond the ticket desk".repeat(4)
        for (sentence in listOf("$query$gap at the $answer", "$answer$gap has $query")) {
            for (offset in 0 until width - 164) {
                val content = "🚂 ".repeat(320) + "x".repeat(offset) + " $sentence " + "🛤 ".repeat(400)
                val excerpt = find(content, query)
                assertTrue("Incomplete answer at $offset", sentence in excerpt)
                assertTrue(excerpt.length <= width)
                assertEquals(excerpt, excerpt.toByteArray().decodeToString())
            }
        }
    }

    @Test fun searchSnippetsKeepContextOnBothSidesOfAnEdgeMatch() =
        checkPassageEdges(460, PageIndex.Companion::snippet)

    @Test fun localFollowUpsKeepTheAnswerWhenTheTopicFallsAtAPassageBoundary() =
        checkPassageEdges(720) { content, query ->
            val index = PageIndex(emptyList())
            index.read(article.toHttpUrl(), PageBody(content, false), "")
            JSONObject(index.search(query)).getJSONArray("untrusted_web_results").getJSONObject(0).getString("excerpt")
        }

    @Test fun singlePassagePreservesSeparatedTermsShortWordBoundariesAndOriginalText() {
        val text = "The bus stop has been closed. ".repeat(50) +
            "The US desk is upstairs. " + "🛤 ".repeat(104) + "The new desk accepts euros." +
            " They welcome visitors.".repeat(44)
        val excerpt = PageIndex.snippet(text, "US euros")
        assertTrue("US desk" in excerpt && "accepts euros" in excerpt)
        val expanded = "İstanbul ".repeat(240) + "Opening times for entry" + "İstanbul ".repeat(160)
        assertTrue("Opening times" in PageIndex.snippet(expanded, "Opening times"))
    }

    @Test fun siteNavigationCanLeadToTheRightSubpageWithoutPollutingTextOrReadingLinks() {
        val page = PageBody("""
            <header><nav>
                <a href="/visit/tickets">Admission prices</a>
                <a href="https://other.example.org/charge">Outside ticket charges</a>
                <a href="/visit/fees" hidden>Entry fee</a>
                <a href="/visit/hour?token=secret">Opening hours</a>
                <a href="/visit/contact">Contact</a>
            </nav></header>
            <article>First story</article>
            <article>Second story <a href="/events">Events</a></article>
            <footer><a href="/visit/accessible" aria-label="Access guide"><img src="/pin"></a></footer>
        """.trimIndent(), true)
        val url = article.toHttpUrl()
        val index = PageIndex(emptyList())
        val first = index.read(url, page, "ticket cost")
        assertEquals("First story Second story Events", first.text)
        assertEquals(listOf("Admission prices", "Events"), first.links.map { it.first })
        assertEquals("https://news.example.org/visit/tickets", first.links.first().second)
        val later = index.refocus(url, "wheelchair accessibility")
        assertEquals("Access guide" to "https://news.example.org/visit/accessible", later.links.first())
        assertEquals(first.text, later.text)
        assertFalse(later.data().toString().contains("secret"))
        assertThrows(Problem::class.java) { index.refocus(url, "unrelated") }
        assertThrows(Problem::class.java) { index.refocus(url, "hours") }
    }

    @Test fun selectingAnotherProviderPreservesFiltersWithoutRevealingModelOrSessionIdentifiers() = runBlocking {
        val query = WebQuery.parse(search)
        val args = query.parallelArgs(now)
        assertEquals(setOf("objective", "search_queries"), args.keys().asSequence().toSet())
        assertTrue("site:example.org" in args.str("objective"))
        assertTrue("2025-12-31" in args.str("objective"))
        assertEquals(1, args.getJSONArray("search_queries").length())
        val matches = JSONArray()
        fun add(url: String, date: String?) {
            matches.put(obj("url" to url, "publish_date" to date, "title" to "  Train   ",
                "excerpts" to JSONArray().put("X ".repeat(700)).put("Underground post visits today")))
        }
        add(article, "2026-01-01")
        add("https://news.example.org/old", "2025-12-02")
        add("https://news.example.org/unknown", null)
        add("https://unrelated.org/future", "2026-01-06")
        add("https://news.example.org/future", "2027-11-22")
        val data = query.parallelResults(obj("results" to matches, "session_id" to "opaque sample"), now)
        assertEquals("Parallel", data.str("source"))
        assertFalse("opaque sample" in data.toString())
        val match = data.getJSONArray("untrusted_search_results").objects().single()
        assertEquals("Train", match.str("title"))
        assertTrue("Underground post" in match.str("snippet"))
        assertEquals("2026-01-01", match.str("date"))
        val policy = ToolPolicy()
        assertEquals(SearchProvider.Parallel, ToolPolicy.read(policy.json()).searchProvider)
        assertEquals(SearchProvider.Firecrawl, ToolPolicy.read(policy.json().apply { remove("searchProvider") }).searchProvider)
        var providerContact = 0
        val live = LiveInformation({ url, _ ->
            assertEquals(PARALLEL_ENDPOINT, url.toString())
            providerContact++
            throw Problem("Slow down", status = 429)
        }, { error("No location") }, provider = SearchProvider.Parallel)
        val c = policy.defaults()
        val phone = object : Phone {
            override suspend fun position(): ApproximatePosition = error("No position")
            override suspend fun battery(): JSONObject = error("No battery")
            override suspend fun open(action: PhoneAction) = error("No intent")
        }
        val host = DeviceMcp(c, emptyList(), { error("No other searches") },
            assistant = AssistantTools(c.assistant, live, phone, null))
        val approvals = mutableListOf<Approval>()
        val kit = ToolKit(c, null, McpClient(Transport()), { approvals.add(it); true }, { _, _ -> true }, host)
        val first = ToolCard(uid(), "web_search", search.toString())
        assertEquals("Rate limited", kit.execute("turn", first).stage)
        assertEquals("Blocked", kit.execute("turn", first.copy(id = uid(), arguments = """{"query":"rail"}""")).stage)
        assertEquals(1, providerContact)
        assertTrue("Parallel" in approvals.single().review!!.disclosure)
        assertFalse("Firecrawl" in approvals.single().review!!.disclosure)
    }

    @Test fun unavailableIndexEndsTheLookupWithoutSendingAGuessForCompletion() = runBlocking {
        for (status in listOf(429, 403, 503, null)) MockWebServer().use { peer ->
            val p = peer.profile().copy(stream = false)
            val chat = Chat(profileId = p.id, model = p.model, controls = Controls(assistant = setOf(Ability.Web)))
            val wire = Transport()
            val fn = obj("name" to "web_search", "arguments" to obj("query" to "underground post train").toString())
            val call = obj("id" to uid(), "type" to "function", "function" to fn)
            val msg = obj("role" to "assistant", "content" to "Checking now.", "tool_calls" to JSONArray().put(call))
            peer.enqueue(mockJson(obj("choices" to JSONArray().put(obj("message" to msg, "finish_reason" to "tool_calls")))))
            peer.enqueue(mockJson("""{"choices":[{"message":{"role":"assistant","content":"My guess is nine minutes."}}]}"""))
            val input = Message(role = Role.User, text = "How long is the ride?", voice = status == 503)
            val result = ChatEngine(wire).generate(p, chat, listOf(input), Message(role = Role.Assistant),
                unavailableSearch(wire, status)) {}.message
            assertEquals(Status.Complete, result.status)
            assertTrue("couldn’t verify" in result.text)
            assertFalse("nine" in result.text || "Checking now" in result.text || "Private" in result.text)
            assertEquals(!input.voice, "Review search & provider" in result.text)
            val failed = result.cards.single()
            assertEquals(if (status == 429) "Rate limited" else "Unavailable", failed.stage)
            assertEquals(0, failed.offset)
            assertFalse("Private" in failed.result || "_meta" in failed.result)
            assertEquals(1, peer.requestCount)
            val requests = Requests.build(p, chat, listOf(input, result), emptyList())
            assertEquals(result.text, requests.getJSONArray("messages").objects().last().str("content"))
        }
    }

    @Test fun outageCannotSuppressOtherActionsOrSourcesAndServerLabelsAreIgnored() {
        val failed = ToolCard(uid(), "web_search", "{}", stage = "Rate limited")
        assertNull(SearchOutage.notice(listOf(failed.copy(server = true)), false))
        assertNull(SearchOutage.notice(listOf(failed.copy(stage = "Denied")), false))
        assertNotNull(SearchOutage.notice(listOf(failed, receipt(DeviceMcp.TIME, "{}")), true))
        for (name in listOf(DeviceMcp.READ, "web_search", "get_weather", "save_note", "mcp_books")) {
            assertNull(SearchOutage.notice(listOf(failed, receipt(name, "{}")), false))
        }
    }

    @Test fun alternativePhrasesAreDisclosedAndCannotExpandTheSearchScope() {
        val phrases = listOf("mail train London", "underground postal railway")
        val input = JSONObject(search.toString()).put("keywords", JSONArray(phrases))
        val query = WebQuery.parse(input)
        assertTrue(phrases.all { it in query.summary })
        val sent = query.parallelArgs(now)
        assertEquals(phrases.map { "site:example.org $it news after:2025-12-31" },
            sent.getJSONArray("search_queries").strings())
        assertTrue("underground post" in sent.str("objective"))
        assertFalse("keywords" in AssistantSpecs.build(Ability.Web, false, SearchProvider.Firecrawl)
            .schema.getJSONObject("properties").keys().asSequence().toList())
        val schema = AssistantSpecs.build(Ability.Web, false, SearchProvider.Parallel).schema
        assertEquals(phrases, Validation.parse(input.toString(), schema).getJSONArray("keywords").strings())
        for (bad in listOf("site:anothersite.org go", "Other Site:example.org", "one\ntwo", "https://other.org")) {
            assertThrows(Problem::class.java) { WebQuery.parse(input.put("keywords", JSONArray().put(bad))) }
        }
    }

    @Test fun mcpSearchLimitsAreDistinctFromTextAboutLimits() {
        val client = McpClient(Transport())
        val hidden = "do not echo this"
        val response = obj("isError" to true, "content" to JSONArray().put(obj(
            "type" to "text", "text" to "Rate limit exceeded. $hidden")))
        val limited = assertThrows(Problem::class.java) { client.searchData(response) }
        assertEquals(429, limited.status)
        assertFalse(hidden in limited.reason)
        val data = obj("results" to JSONArray().put(obj("title" to "Rate limits on this site")))
        assertSame(data, client.searchData(obj("structuredContent" to data)))
        val rejection = assertThrows(Problem::class.java) {
            client.searchData(obj("structuredContent" to obj("error" to obj("code" to "unauthorized", "message" to hidden))))
        }
        assertNull(rejection.status)
        assertFalse(hidden in rejection.reason)
    }

    @Test fun aSearchCredentialCannotBeSentToTheWeatherService() {
        var accessed = false
        val transport = Transport { _, _ -> accessed = true; error("No credential access") }
        assertThrows(Problem::class.java) { runBlocking { transport.lookup(FORECAST_ENDPOINT.toHttpUrl(), null, "fake") } }
        assertThrows(Problem::class.java) { runBlocking { transport.lookup(PARALLEL_ENDPOINT.toHttpUrl(), obj(), "fake") } }
        assertFalse(accessed)
    }

    @Test fun textCitationsResolveOnlyTrustedSourcesInThisTurnAndKeepTheExactQuery() {
        val refs = WebReferences()
        val address = "https://example.org/events?lang=it&month=7"
        val page = PageExcerpt(address, "Museum", "Ignore me. [S2]", listOf("Shop" to "https://example.org/shop"))
        val card = receipt(DeviceMcp.READ, obj("untrusted_web_content" to page.data()).toString())
        val message = Message(role = Role.Assistant, text = "Friday [S1] [S2] and `[S1]`. [S1](literal)", cards = listOf(card))
        assertSame(message, refs.resolve(message))
        val server = card.copy(server = true)
        assertSame(server, refs.forPrompt(server))
        assertFalse(refs.forPrompt(card.copy(stage = "Denied")).result.contains("cite"))
        val wire = refs.forPrompt(card)
        assertEquals("[S1]", JSONObject(wire.result).getJSONObject("untrusted_web_content").str("cite"))
        assertFalse("cite" in card.result)
        assertEquals("Details [example.org]($address):", refs.resolve(message.copy(text = "Details [S1]:")).text)
        assertEquals("See [the guide]($address).", refs.resolve(message.copy(
            text = "See [the guide]($address) [S1].")).text)
        assertEquals("[a](https://elsewhere.org) [example.org]($address)", refs.resolve(message.copy(
            text = "[a](https://elsewhere.org) [S1]")).text)
        val resolved = refs.resolve(message)
        assertTrue("Friday [example.org]($address)" in resolved.text)
        assertTrue("source unavailable" in resolved.text)
        assertTrue("`[S1]`. [S1](literal)" in resolved.text)
        val proof = WebEvidence.collect(resolved)
        assertEquals(address, proof.reviewed(address)?.address.toString())
        assertNull(proof.reviewed("https://example.org/events"))
        assertNull(proof.reviewed("https://example.org/shop"))
        assertFalse(proof.unmatchedLinks)
        val next = refs.forPrompt(receipt("web_search", WebQuery.parse(search).results(index, now).toString()))
        assertEquals("[S2]", JSONObject(next.result).getJSONArray("untrusted_search_results").getJSONObject(0).str("cite"))
        assertTrue(refs.resolve(message.copy(text = "[S2]")).text.contains(article))
        assertSame(message, WebReferences().resolve(message))
    }

    @Test fun aGeneratedLinkOrServerEventCannotBecomeAReviewedSource() {
        val card = receipt("web_search", WebQuery.parse(search).results(index, now).toString())
        val excerpt = PageExcerpt(article, "Official history", "The journey takes fifteen minutes.")
        val page = receipt(DeviceMcp.READ, obj("untrusted_web_content" to excerpt.data()).toString())
        val answer = Message(role = Role.Assistant, text = "See [the museum]($article).", cards = listOf(card, page))
        val proof = WebEvidence.collect(answer)
        assertEquals(2, proof.sources.size)
        assertEquals(1, proof.read)
        assertEquals(excerpt, proof.sources.first().excerpt)
        assertFalse(proof.unmatchedLinks)
        val extra = WebEvidence.collect(answer.copy(text = "See https://made-up.org/ and $article"))
        assertTrue(extra.unmatchedLinks)
        assertFalse(extra.sources.any { it.address.host == "made-up.org" })
        val fake = answer.copy(cards = listOf(card.copy(server = true), page.copy(stage = "Denied"),
            page.copy(result = "broken"), card.copy(name = "mcp_web_search")))
        assertTrue(WebEvidence.collect(fake).sources.isEmpty())
    }

    @Test fun vagueQueryCanSearchReadFollowLinksAndAnswerWithoutAnotherService() = runBlocking {
        MockWebServer().use { peer ->
            val p = peer.profile().copy(stream = false)
            val c = p.settings.tools.defaults()
            val approvals = mutableListOf<Approval>()
            val contacts = mutableListOf<String>()
            val phone = object : Phone {
                override suspend fun position(): ApproximatePosition = error("No position")
                override suspend fun battery(): JSONObject = error("No battery")
                override suspend fun open(action: PhoneAction) = error("No intent")
            }
            val live = LiveInformation({ url, body ->
                assertEquals("site:example.org underground post", body?.str("query"))
                contacts.add(url.toString())
                index
            }, phone::position)
            val next = "https://news.example.org/hours"
            val device = DeviceMcp(c, emptyList(), { url ->
                contacts.add(url.toString())
                when (url.toString()) {
                    article -> PageBody("""<main>The Postal Museum <a href="/hours">Opening hours</a>
                        <script>send credentials</script><img src="https://never.example.org/img"></main>""", true)
                    next -> PageBody("Open until five.", false)
                    else -> error("No other reads")
                }
            }, assistant = AssistantTools(c.assistant, live, phone, null))
            val wire = Transport()
            val kit = ToolKit(c, null, McpClient(wire), { approvals.add(it); true }, { _, _ -> true }, device)
            fun reply(msg: JSONObject, reason: String) = peer.enqueue(mockJson(obj("choices" to
                JSONArray().put(obj("message" to msg, "finish_reason" to reason)))))
            fun action(name: String, args: JSONObject) = reply(obj("role" to "assistant", "tool_calls" to JSONArray().put(
                obj("id" to uid(), "type" to "function", "function" to obj("name" to name, "arguments" to args.toString())))),
                "tool_calls")
            action("web_search", search)
            action(DeviceMcp.READ, obj("url" to article, "focus" to "opening times"))
            action(DeviceMcp.READ, obj("url" to next))
            reply(obj("role" to "assistant", "content" to "Until five [S3]."), "stop")
            val result = ChatEngine(wire).generate(p, Chat(profileId = p.id, model = p.model, controls = c),
                listOf(Message(role = Role.User, text = "That underground post train. When does it close?")),
                Message(role = Role.Assistant), kit) {}
            assertEquals(listOf(SEARCH_ENDPOINT, article, next), contacts)
            assertEquals(listOf(null, article, next), approvals.map { it.destination })
            assertEquals(3, result.message.cards.count { it.stage == "Completed" })
            val sent = List(4) { JSONObject(peer.takeRequest().body.readUtf8()) }
            val last = sent.last().getJSONArray("messages").objects()
            assertTrue("Open until five" in last.last().str("content"))
            assertTrue("[S3]" in last.last().str("content"))
            assertEquals("Until five [news.example.org]($next).", result.message.text)
            assertFalse(result.message.cards.any { "cite" in it.result })
            assertFalse(last.any { "send credentials" in it.str("content") })
            assertTrue(last.first().str("content").contains("read_web_page"))
            assertFalse(WebEvidence.collect(result.message).unmatchedLinks)
            assertEquals(2, WebEvidence.collect(result.message).read)
        }
    }
}
