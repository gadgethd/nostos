package dev.nostos

import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.tools.*
import kotlinx.coroutines.*
import org.json.*
import org.junit.Assert.*
import org.junit.Test

class ContinuityTest {
    private val panel = ToolCard("a", "show_panel", """{"title":"Compare","markdown":"Any option","highlight":"A",
        "choices":[{"label":"A","value":"one","detail":"First"},{"label":"B","value":"two","detail":"Other"}]}""",
        stage = "Completed")

    @Test fun selectionIsExplicitAndBelongsToOnlyNextActualUserMessage() {
        val state = PanelState(panel)
        assertEquals("", state.choice())
        val latest = state.pick("A").pick("B")
        val local = latest.pick("B", include = false)
        assertEquals("B", local.selected)
        assertFalse(local.pending)
        assertEquals("", PanelState.read(JSONObject(local.json().toString()))!!.choice())
        assertEquals(latest, local.pick("B"))
        assertEquals(local, local.pick("not listed"))
        assertEquals(latest, PanelState.read(JSONObject(latest.json().toString())))
        assertEquals(latest.choice(), latest.update(panel.copy(id = "b")).choice())
        assertEquals("", latest.update(panel.copy(arguments = panel.arguments.replace("two","three"))).choice())
        for (protocol in Protocol.entries) {
            val p = Profile(protocol = protocol)
            val chat = Chat(profileId = p.id, model = "Test", panel = latest)
            val user = Message(role = Role.User, text = "This one?", choice = latest.choice())
            val request = Requests.build(p, chat, listOf(user), emptyList()).toString()
            assertTrue("This one?" in request && "two" in request && "one\"" !in request)
            assertFalse("two" in Message.read(user.json()).choice)
            for (next in listOf(Message(role = Role.Assistant, text = "Okay"), Message(role = Role.User, text = "Next"))) {
                assertFalse("two" in Requests.build(p, chat, listOf(user, next), emptyList()).toString())
            }
        }
    }

    @Test fun activeMarkupRejectedAndHighlightMustExist() {
        for (bad in listOf("<script>alert(1)</script>", "![x](https://example.org/x)", "<iframe src=x>", "javascript:execute")) {
            assertNull(ShowPanel.from(panel.copy(arguments = panel.arguments.replace("Any option", bad))))
        }
        assertNull(ShowPanel.from(panel.copy(arguments = panel.arguments.replace("\"highlight\":\"A\"", "\"highlight\":\"not a choice\""))))
    }

    @Test fun policyIsCheckedBeforeAndAfterApprovalAndYoloDoesNotElevate() = runBlocking {
        val all = Controls(device = DeviceAccess(true, true, true, true), calculator = Permission.Allow)
        val permissions = ToolPolicy(device = DeviceAccess(clock = true))
        val empty = permissions.restrict(Controls(device = DeviceAccess()))
        assertFalse(empty.device.clock)
        val c = permissions.restrict(all)
        val action = ToolCard("one", DeviceMcp.TIME, "{}")
        val transport = Transport()
        var questions = 0
        var valid = true
        fun registry(auto: Boolean) = ToolKit(c, null, McpClient(transport),
            { questions++; if (it.card.id == "revoke") valid = false; true }, { _,_ -> true },
            DeviceMcp(c, emptyList(), transport::page), yolo = auto, stillAllowed = { valid })
        for (auto in listOf(true, false)) {
            val tools = registry(auto)
            assertEquals(setOf(DeviceMcp.TIME, "calculator", "show_panel"), tools.specs.map { it.name }.toSet())
            assertEquals("Completed", tools.execute("turn", panel).stage)
            assertEquals("Blocked", tools.execute("turn", action.copy(name = DeviceMcp.SEARCH)).stage)
            repeat(2) { assertEquals("Completed", tools.execute("turn", action.copy(id = "$it")).stage) }
            assertEquals(if (auto) 0 else 2, questions)
        }
        assertEquals("Blocked", registry(false).execute("turn", action.copy(id = "revoke")).stage)
        assertEquals("Blocked", registry(true).execute("turn", action).stage)
        assertEquals(3, questions)
    }

    @Test fun reportedModelLimitCannotBeOverriddenByYoloOrOldPermissions() {
        val grants = ToolPolicy(yolo = true, device = DeviceAccess(true, true, true, true))
        val original = grants.defaults()
        val off = grants.forModel(original, ModelInfo("No-tools", tools = false))
        assertEquals(Permission.Off, off.calculator)
        assertEquals(Permission.Off, off.panel)
        assertEquals(DeviceAccess(), off.device)
        assertTrue(off.remoteTools.isEmpty())
        assertEquals(Permission.Off, grants.forModel(original.copy(panel = Permission.Off), ModelInfo("Full", tools = true)).panel)
        assertEquals(Permission.Ask, grants.forModel(original, ModelInfo("Full", tools = true)).calculator)
        val textOnly = Profile(model = "Text", catalog = listOf(ModelInfo("Text", image = false)))
        val photo = Message(role = Role.User, file = Attachment(Kind.Image, "image.jpg", "image/jpeg", "AA=="))
        assertThrows(Problem::class.java) {
            Requests.build(textOnly, Chat(profileId = textOnly.id, model = textOnly.model), listOf(photo), emptyList())
        }
        assertTrue(VoiceSettings(realtime = "old", unconfirmedLimitScope = "scope").selectRealtime("new").unconfirmedLimitScope.isEmpty())
    }
}
