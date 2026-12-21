package dev.nostos

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.data.History
import dev.nostos.tools.DeviceMcp
import dev.nostos.ui.*
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceToolsUiTest {
    @get:Rule val ui = createComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Nostos

    private fun text(label: String) = ui.onNodeWithText(label)
    private fun button(label: String) = ui.onNodeWithContentDescription(label)
    private fun tap(label: String) = text(label).performScrollTo().performClick()
    private fun await(label: String) = ui.waitUntil(10_000) {
        ui.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()
    }
    private fun stream(data: JSONObject) = MockResponse().setHeader("Content-Type","text/event-stream")
        .setChunkedBody("data: $data\n\ndata: [DONE]\n\n",7)
    private fun tool(name: String, args: JSONObject) = stream(obj("choices" to JSONArray().put(
        obj("delta" to obj("tool_calls" to JSONArray().put(obj("index" to 0,"type" to "function",
            "id" to "test-$name", "function" to obj("name" to name,"arguments" to args.toString())))),
            "finish_reason" to "tool_calls"))))

    @Test fun onDeviceOptInsDenialOfflineLookupAndApprovalDestination() {
        val name = "local-${uid()}.db"
        val db = History(app, name)
        try {
            deviceServer().use { server ->
                val p = Profile(name = "Test", model = "Orion", base = server.base(), trusted = true)
                    .withTools(ToolPolicy(device = DeviceAccess()))
                db.save(p)
                db.preferences(Preferences(selected = p.id, welcomeDone = true, hideHosts = true))
                val w = Workspace(app,db)
                ui.waitUntil(5_000) { w.ready && w.chat != null }
                ui.setContent {
                    NostosTheme(w.prefs) {
                        if (w.page == Page.Tools) ToolSettings(w) else ChatScreen(w)
                        ApprovalDialog(w)
                    }
                }
                ui.runOnIdle { w.navigate(Page.Tools) }
                tap("Wikipedia")
                tap("Search saved pages")
                ui.waitUntil(5_000) { db.profiles().single().settings.tools.device.count == 2 }
                assertEquals(0,w.chat!!.controls.device.count)
                tap("Tools in this chat")
                ui.onAllNodesWithText("Read web pages").onLast().assertIsNotEnabled()
                ui.onAllNodesWithText("Local time").onLast().assertIsNotEnabled()
                tap("Apply to this chat")
                tap("Read web pages")
                tap("Local time")
                ui.waitUntil(5_000) { db.profiles().single().settings.tools.device.count == 4 }
                ui.runOnIdle { w.navigate(Page.Chat); w.newChat() }
                assertTrue(w.chat!!.controls.device.wikipedia)
                button("Add").performClick()
                text("Tools & MCP").performClick()
                tap("Tools in this chat")
                ui.onNodeWithText(p.base, substring = true).assertDoesNotExist()
                ui.onAllNodesWithText("Local time").onLast().performScrollTo().performClick()
                tap("Apply to this chat")
                ui.waitUntil(5_000) { w.chat!!.controls.device.count == 3 }
                assertEquals(4, w.profile!!.settings.tools.device.count)
                tap("Tools in this chat")
                ui.onAllNodesWithText("Local time").onLast().performScrollTo().performClick()
                tap("Apply to this chat")
                button("Back").performClick()
                ui.waitUntil(5_000) { w.chat!!.controls.device.count == 4 }
                assertEquals(0,server.requestCount)
                val url = "https://example.org/handbook?topic=weather"
                server.enqueue(tool(DeviceMcp.READ,obj("url" to url,"focus" to "Tomorrow")))
                server.enqueue(tool(DeviceMcp.TIME,obj()))
                server.enqueue(tool(DeviceMcp.SEARCH,obj("query" to "weather")))
                server.enqueue(stream(obj("choices" to JSONArray().put(obj("delta" to obj("content" to "Local lookup complete."),
                    "finish_reason" to "stop")))))
                button("Message").performTextInput("Look up a public page")
                ui.tapSend()
                await("Read this web page?")
                text("example.org").assertExists()
                text(url).assertExists()
                assertEquals(1,server.requestCount)
                text("Deny").performClick()
                await("Check local time?")
                assertEquals(2, server.requestCount)
                text("Allow once").performClick()
                await("Search this chat’s pages?")
                assertEquals(3, server.requestCount)
                text("Allow once").performClick()
                await("Local lookup complete.")
                await("No saved pages in this chat")
                val message = w.messages.last()
                assertEquals(listOf("Denied","Completed","Completed"),message.cards.map { it.stage })
                assertTrue(message.cards[1].result.contains("local_time"))
                assertEquals(0,JSONObject(message.cards[2].result).getInt("pages_searched"))
                assertEquals(4,server.requestCount)
                val first = JSONObject(server.takeRequest().body.readUtf8())
                val names = first.getJSONArray("tools").objects().map { it.getJSONObject("function").str("name") }
                assertTrue(names.containsAll(listOf(DeviceMcp.READ,DeviceMcp.WIKI,DeviceMcp.TIME,DeviceMcp.SEARCH)))
                val denied = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages").objects().last()
                assertEquals("test-${DeviceMcp.READ}",denied.str("tool_call_id"))
                assertTrue(denied.str("content").contains("User denied"))
                ui.waitUntil(5_000) { db.messages(w.chat!!.id).lastOrNull()?.cards?.size == 3 }
                assertEquals(4,db.chat(w.chat!!.id)!!.controls.device.count)
            }
        } finally {
            db.close()
            app.deleteDatabase(name)
        }
    }
}
