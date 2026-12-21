package dev.nostos

import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.tools.*
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConnectedToolsTest {
    private val transport = Transport()
    private val urls = JSONObject("""{
       "type":"object",
       "properties":{
          "urls":{"type":"array","items":{"type":"string","maxLength":100},"minItems":1,"maxItems":3},
          "count":{"anyOf":[{"type":"integer","minimum":1,"maximum":5},{"type":"null"}],"default":null},
          "options":{"type":"object","properties":{"brief":{"type":"boolean"}},"additionalProperties":false}
       },
       "required":["urls"]
    }""")
    private val simple = obj("type" to "object", "properties" to obj())
    private fun definition(name: String, schema: JSONObject = simple) =
        obj("name" to name, "description" to "Find an item", "inputSchema" to schema)
    private fun rpc(id: Int, result: JSONObject) = mockJson(obj("jsonrpc" to "2.0", "id" to id, "result" to result))
    private fun MockWebServer.startMcp(vararg pages: JSONObject) {
        enqueue(rpc(1, obj("protocolVersion" to "2025-11-25", "capabilities" to obj("tools" to obj()))))
        enqueue(MockResponse().setResponseCode(202))
        pages.forEachIndexed { i, page -> enqueue(rpc(i + 2, page)) }
    }

    @Test fun listsObjectsAndNullableFieldsStayStrictAndBounded() {
        assertTrue(Validation.supportedTool("reader.fetch", urls))
        val args = Validation.parse("""{"urls":["one","two"],"count":null,"options":{"brief":true}}""", urls)
        assertTrue(args.isNull("count"))
        assertTrue(args.getJSONObject("options").getBoolean("brief"))
        assertEquals(listOf("one", "two"), args.getJSONArray("urls").strings())
        for (invalid in listOf(
            """{"urls":[]}""", """{"urls":["one",2]}""", """{"urls":["a","b","c","d"]}""",
            """{"urls":["x"],"count":0}""", """{"urls":["x"],"count":"1"}""",
            """{"urls":["x"],"options":{"other":true}}""",
            """{"urls":["x"],"options":{"brief":true,"brief":false}}""",
            """{"urls":["x"],"options":{"brief":"yes"}}""", """{"urls":null}"""
        )) assertThrows(Exception::class.java) { Validation.parse(invalid, urls) }
        val restricted = JSONObject("""{"type":"object","properties":{"x":{"type":["string","null"],"enum":["yes"]}}}""")
        assertThrows(Exception::class.java) { Validation.parse("""{"x":null}""", restricted) }
        restricted.getJSONObject("properties").getJSONObject("x").getJSONArray("enum").put(JSONObject.NULL)
        assertTrue(Validation.parse("""{"x":null}""", restricted).isNull("x"))
        assertFalse(Validation.supportedTool("../../escape", urls))
        assertFalse(Validation.supportedTool("reader", JSONObject(urls.toString().replace("maxLength", "pattern"))))
        assertFalse(Validation.supportedTool("reader", JSONObject(urls.toString().replace("\"null\"","\"boolean\""))))
    }

    @Test fun limitedUnionLocalEnumsAndKnownDatesDoNotPermitOtherPatternsOrRemoteReferences() {
        val schema = JSONObject("""{
            "type":"object","properties":{
                "repo":{"anyOf":[{"type":"string"},{"type":"array","items":{"type":"string"}}]},
                "when":{"type":"string","pattern":"^\\d{4}-\\d{2}-\\d{2}$"},
                "currency":{"type":"string","pattern":"^[A-Za-z0-9]{3,5}$"},
                "genres":{"type":"array","items":{"${'$'}ref":"#/${'$'}defs/Kind"}}
            },
            "${'$'}defs":{"Kind":{"type":"string","enum":["art","music"]}}
        }""")
        val safe = requireNotNull(Validation.reviewedSchema("sample", schema))
        assertFalse(safe.has("\$defs"))
        Validation.parse("""{"repo":"one","genres":["music"],"when":"2026-04-05"}""", safe)
        Validation.parse("""{"repo":["one","two"],"currency":"GBP"}""", safe)
        assertThrows(Exception::class.java) { Validation.parse("""{"currency":"USD!"}""", safe) }
        for (bad in listOf("""{"repo":false}""", """{"repo":[2]}""", """{"genres":["bad"]}""", """{"when":"today"}"""))
            assertThrows(Exception::class.java) { Validation.parse(bad, safe) }
        val properties = schema.getJSONObject("properties")
        val items = properties.getJSONObject("genres").getJSONObject("items")
        items.put("\$ref", "https://example.org/definitions")
        assertNull(Validation.reviewedSchema("sample", schema))
        items.put("\$ref", "#/\$defs/Kind")
        properties.getJSONObject("when").put("pattern", "(a+)+")
        assertNull(Validation.reviewedSchema("sample", schema))
    }

    @Test fun discoveryTraversesPagesAndReportsUnsupportedDefinitions() = runBlocking {
        MockWebServer().use { server ->
            val first = obj("tools" to JSONArray().put(definition("bad", obj("type" to "array"))), "nextCursor" to "page2")
            val second = obj("tools" to JSONArray().put(definition("read", urls))
                .put(definition("status", obj("type" to "object"))))
            server.startMcp(first, second)
            val endpoint = server.profile().base
            val catalog = McpClient(transport).catalog(endpoint, true, "")
            assertEquals(1, catalog.unsupported)
            assertEquals(listOf("read", "status"), catalog.tools.map { it.name })
            assertFalse(catalog.more)
            assertEquals(4, server.requestCount)
            val last = List(4) { server.takeRequest() }.last()
            assertEquals("page2", JSONObject(last.body.readUtf8()).getJSONObject("params").str("cursor"))
            assertEquals("2025-11-25", last.getHeader("MCP-Protocol-Version"))
            server.startMcp(first, second)
            server.enqueue(rpc(4, obj("structuredContent" to obj("found" to true))))
            val link = McpConnection(endpoint, true, "", catalog.tools)
            val response = McpClient(transport).call(link, catalog.tools.first(), obj("urls" to JSONArray().put("book")))
            assertTrue(JSONObject(response).getJSONObject("untrusted_tool_data").getBoolean("found"))
        }
    }

    @Test fun successfulRpcCannotDisguiseProviderRefusalOrLeakAnErrorBody() = runBlocking {
        MockWebServer().use { server ->
            val catalog = obj("tools" to JSONArray().put(definition("lookup")))
            val url = server.profile().base
            val client = McpClient(transport)
            server.startMcp(catalog)
            val tool = client.discover(url, true, "").single()
            val connection = McpConnection(url, true, "", listOf(tool))
            val issue = obj("error" to "client_not_allowed", "message" to "private sample")
            for (result in listOf(
                obj("structuredContent" to obj("result" to issue.toString())),
                obj("content" to JSONArray().put(obj("type" to "text", "text" to issue.toString()))),
                obj("isError" to true, "content" to JSONArray().put(obj("type" to "text", "text" to "private sample")))
            )) {
                server.startMcp(catalog)
                server.enqueue(rpc(3, result))
                val e = runCatching { client.call(connection, tool, obj()) }.exceptionOrNull()
                assertTrue(e is Problem && e.stage == "MCP reply" && "private sample" !in e.reason)
            }
        }
    }

    @Test fun paginationLoopsAndConflictingNamesAreRejected() = runBlocking {
        MockWebServer().use { server ->
            val endpoint = server.profile().base
            val first = obj("tools" to JSONArray().put(definition("read")), "nextCursor" to "again")
            for (last in listOf(first, obj("tools" to JSONArray(), "nextCursor" to "again"))) {
                server.startMcp(first, last)
                try { McpClient(transport).discover(endpoint, true, ""); fail() } catch (_: Problem) {}
            }
            assertEquals(8, server.requestCount)
        }
    }

    @Test fun identicalNamesUseTheirOwnReviewedServerKeysAndChatGrants() = runBlocking {
        MockWebServer().use { a -> MockWebServer().use { b ->
            val first = ExternalTool("lookup", "Find an item", simple.toString())
            val second = first.copy(identity = uid())
            val alpha = McpConnection(a.profile().base, true, "ref-a", listOf(first), "Books")
            val beta = McpConnection(b.profile().base, true, "ref-b", listOf(second), "Music")
            val policy = ToolPolicy(connections = listOf(alpha, beta), defaultRemote = setOf(first.identity, second.identity))
            assertEquals(policy, ToolPolicy.read(policy.json()))
            val legacy = ToolPolicy.read(obj("mcp" to alpha.json(), "yolo" to true))
            assertEquals(listOf(alpha), legacy.connections)
            assertTrue(legacy.defaults().remoteTools.isEmpty())
            assertTrue(legacy.restrict(Controls(remoteTools = setOf(second.identity))).remoteTools.isEmpty())
            val approvals = mutableListOf<Approval>()
            val guarded = Transport { url, id ->
                when (url) {
                    alpha.url -> { assertEquals("ref-a", id); "test-a" }
                    beta.url -> { assertEquals("ref-b", id); "test-b" }
                    else -> error("Bad destination")
                }
            }
            fun registry(c: Controls) = ToolKit(c, alpha, McpClient(guarded), { approvals.add(it); true },
                { _, _ -> true }, DeviceMcp(c, emptyList(), guarded::page), additional = listOf(beta))
            val all = registry(policy.defaults())
            val tools = all.specs.filter { it.name.startsWith("mcp_") }
            assertEquals(2, tools.map { it.name }.toSet().size)
            val music = tools.single { it.description.contains("Music") }
            val onlyMusic = registry(Controls(remoteTools = setOf(second.identity)))
            assertEquals(music.name, onlyMusic.specs.single { it.name.startsWith("mcp_") }.name)
            b.startMcp(obj("tools" to JSONArray().put(definition("lookup"))))
            b.enqueue(rpc(3, obj("content" to JSONArray().put(obj("type" to "text", "text" to "Melody")))))
            val card = onlyMusic.execute("turn", ToolCard("id", music.name, "{}"))
            assertEquals("Completed", card.stage)
            assertEquals("lookup", approvals.single().remoteName)
            assertEquals(beta.url, approvals.single().destination)
            assertTrue("Melody" in card.result)
            assertEquals(0, a.requestCount)
            val sent = List(4) { b.takeRequest() }
            assertTrue(sent.all { it.getHeader("Authorization") == "Bearer test-b" })
            assertEquals("lookup", JSONObject(sent.last().body.readUtf8()).getJSONObject("params").str("name"))
        } }
    }

    @Test fun argumentsAreRecheckedAgainstChangedDefinitionsAndHugeResultsAreBounded() = runBlocking {
        MockWebServer().use { server ->
            val page = obj("tools" to JSONArray().put(definition("read", urls)))
            server.startMcp(page)
            server.enqueue(rpc(3, obj("content" to JSONArray().put(obj("type" to "text", "text" to "\"".repeat(15000))))))
            val reviewed = ExternalTool("read", "Find an item", urls.toString())
            val link = McpConnection(server.profile().base, true, "", listOf(reviewed))
            val body = McpClient(transport).call(link, reviewed, obj("urls" to JSONArray().put("x")))
            assertTrue(body.length <= 8192)
            assertTrue(JSONObject(body).getBoolean("truncated"))
            server.startMcp(obj("tools" to JSONArray().put(definition("read", simple))))
            try { McpClient(transport).call(link, reviewed, obj()); fail() } catch (_: Problem) {}
            assertEquals(7, server.requestCount)
        }
    }
}
