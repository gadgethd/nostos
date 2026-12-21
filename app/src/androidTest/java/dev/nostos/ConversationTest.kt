package dev.nostos

import android.content.Intent
import java.util.concurrent.TimeUnit
import androidx.compose.ui.semantics.SemanticsActions
import androidx.test.core.app.ActivityScenario
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nostos.core.*
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Uses an isolated database. No devices or services outside the emulator are needed. */
@RunWith(AndroidJUnit4::class)
class ConversationTest {
    @get:Rule(order = 0) val fixture = FixtureState()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    private fun await(matcher: SemanticsMatcher) {
        ui.waitUntil(timeoutMillis = 10_000) {
            ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
    }
    private fun text(label: String) = ui.onNodeWithText(label)
    private fun button(label: String) = ui.onNodeWithContentDescription(label)
    private fun set(label: String, value: String) {
        ui.onNode(hasSetTextAction() and hasText(label)).performScrollTo().performTextReplacement(value)
    }
    private fun stream(vararg items: Any) = MockResponse().setHeader("Content-Type","text/event-stream")
        .setChunkedBody(items.joinToString("") { "data: $it\n\n" },5)

    @Test fun onboardingTrustedLanStreamingApprovalBranchOfflineAndAssistantIsolation() {
        deviceServer().use { server ->
            val call = obj("type" to "function","index" to 0,"id" to "native-action",
                "function" to obj("name" to "calculator","arguments" to """{"operation":"multiply","a":6,"b":7}"""))
            server.enqueue(stream(obj("choices" to JSONArray().put(obj("delta" to obj("tool_calls" to JSONArray().put(call)),
                "finish_reason" to "tool_calls"))),"[DONE]"))
            server.enqueue(stream(
                """{"choices":[{"delta":{"content":"Six times "}}]}""",
                """{"choices":[{"delta":{"content":"seven is **42**."},"finish_reason":"stop"}]}""",
                """{"choices":[],"usage":{"prompt_tokens":24,"completion_tokens":8}}""","[DONE]"))
            await(hasText("Server address"))
            val address = server.base() + "/"
            set("Server address", address)
            // Pasting a local address inserts a trust row while the keyboard can still be moving.
            // Confirm the edited form and activate the visible action through its accessibility node.
            ui.onNodeWithTag("server-address").assertTextContains(address)
            ui.onNode(hasText("Trust unencrypted LAN") and isToggleable()).assertIsOff()
            ui.onNode(hasText("Enter models manually") and hasClickAction())
                .performScrollTo().assertIsDisplayed().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
            ui.onNodeWithText("Trusted LAN is off", substring = true).performScrollTo().assertIsDisplayed()
            assertEquals(0, server.requestCount)
            text("Trust unencrypted LAN").performScrollTo().performClick()
            text("Advanced").performScrollTo().performClick()
            set("Server name", "Studio")
            text("Done").performScrollTo().performClick()
            text("Enter models manually").performScrollTo().performClick()
            text("Chat").performScrollTo().performClick()
            set("Chat model", "Orion")
            text("Done").performScrollTo().performClick()
            text("Continue").performScrollTo().performClick()
            await(hasText("Skip"))
            text("Skip").performClick()
            assertEquals(0, server.requestCount)
            await(hasContentDescription("Message"))
            button("Message").performTextInput("Calculate six times seven")
            button("Send message").performClick()
            await(hasText("Use calculator?"))
            assertEquals(1,server.requestCount)
            text("Allow once").performClick()
            await(hasText("Six times seven is 42."))
            text("Completed · 42").assertExists()
            assertEquals(2,server.requestCount)
            assertEquals("/demo/v1/chat/completions",server.takeRequest().path)
            val tool = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages").objects().last()
            assertEquals("native-action",tool.str("tool_call_id"))
            assertEquals("42",tool.str("content"))
            button("Message").performTextInput("A saved draft")
            ui.onNodeWithTag("draft").assertTextEquals("A saved draft")
            assertEquals("A saved draft", fixture.w.chat?.draft)
            ui.activityRule.scenario.recreate()
            await(hasTestTag("draft"))
            ui.onNodeWithTag("draft").assertTextEquals("A saved draft")
            assertEquals("A saved draft", fixture.w.chat?.draft)
            button("Conversations").performClick()
            await(hasContentDescription("Search chats"))
            button("Search chats").performClick()
            ui.onNode(hasSetTextAction() and hasText("Search chats")).performTextReplacement("six")
            await(hasText("Calculate six times seven"))
            text("Calculate six times seven").performClick()
            await(hasText("A saved draft"))
            button("Reply actions").performClick()
            text("Branch from here").performScrollTo().performClick()
            await(hasText("Six times seven is 42."))
            val workspace = (ui.activity.application as Nostos).workspace
            ui.runOnIdle {
                assertTrue(workspace.chat?.parent?.isNotBlank() == true)
                assertTrue(workspace.chat?.draft.isNullOrEmpty())
                workspace.beginAssistant()
                assertTrue(workspace.inAssistant)
                assertTrue(workspace.messages.isEmpty())
                assertTrue(workspace.chat?.draft.isNullOrEmpty())
                workspace.closeAssistant(false)
            }
            await(hasText("Six times seven is 42."))
            assertEquals(2,server.requestCount)

            val option = { label: String, time: String ->
                obj("label" to label, "value" to time, "detail" to "Walk along the shore")
            }
            val panel = obj("title" to "Two routes", "markdown" to "**Pick** a path.", "highlight" to "Quay",
                "choices" to JSONArray().put(option("Quay","12 minutes")).put(option("Pier","20 minutes")))
            val display = obj("type" to "function","index" to 0,"id" to "view",
                "function" to obj("name" to "show_panel","arguments" to panel.toString()))
            server.enqueue(stream(obj("choices" to JSONArray().put(obj("delta" to obj("tool_calls" to JSONArray().put(display)),
                "finish_reason" to "tool_calls"))),"[DONE]"))
            server.enqueue(stream("""{"choices":[{"delta":{"content":"Here are two options."},"finish_reason":"stop"}]}""","[DONE]"))
            val intent = Intent(ui.activity,AssistantActivity::class.java).setAction(Intent.ACTION_ASSIST)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(Intent.EXTRA_TEXT,"Ignored context")
            ActivityScenario.launch<AssistantActivity>(intent).use { scenario ->
                scenario.onActivity { assertNull(it.intent.extras) }
                await(hasContentDescription("Assistant options"))
                // Accessibility services must see the label on the full action, even if the drawing is clipped.
                for (label in listOf("Assistant options", "Close assistant")) {
                    button(label).assertHasClickAction().assertIsDisplayed()
                }
                val display = ui.activity.resources.displayMetrics
                val fullScreen = SemanticsMatcher("full-screen backdrop") {
                    val bounds = it.boundsInRoot
                    bounds.width >= display.widthPixels * .95f && bounds.height >= display.heightPixels * .9f
                }
                ui.onAllNodes(fullScreen and hasClickAction()).assertCountEquals(0)
                ui.onNodeWithText("Ignored context").assertDoesNotExist()
                button("Assistant options").performClick()
                await(hasText("Type a message"))
                text("Type a message").performClick()
                ui.onAllNodesWithContentDescription("Message").onLast().performTextInput("Compare routes")
                ui.onAllNodesWithContentDescription("Send message").onLast().performClick()
                await(hasText("Here are two options."))
                val selected = hasText("Pier") and isSelectable()
                ui.onAllNodes(hasText("Quay") and isSelectable()).onLast().performScrollTo().assertIsNotSelected()
                ui.onAllNodes(selected).onLast().assertIsNotSelected()
                assertTrue(workspace.chat?.panel?.choice().isNullOrEmpty())
                ui.onAllNodes(selected).onLast().performScrollTo().performClick()
                await(hasText("20 minutes"))
                button("Assistant options").performClick()
                await(hasText("Microphone controls"))
                assertEquals(4, server.requestCount)
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                button("Collapse panel").performScrollTo().performClick()
                await(hasContentDescription("Show panel"))
                button("Show panel").performScrollTo().performClick()
                await(hasText("20 minutes"))
                ui.onAllNodes(selected).onLast().assertIsSelected()
                assertEquals(4,server.requestCount)
                button("Close assistant").performClick()
            }
            await(hasText("Six times seven is 42."))
            val original = workspace.chat?.id
            server.enqueue(stream("""{"choices":[{"delta":{"content":"Late answer"},"finish_reason":"stop"}]}""",
                "[DONE]").setBodyDelay(2, TimeUnit.SECONDS))
            var cancelledId = ""
            ui.runOnIdle {
                workspace.draft("Keep this separate")
                workspace.beginAssistant()
                cancelledId = requireNotNull(workspace.chat).id
                workspace.draft("Dismiss while waiting")
                workspace.send()
            }
            ui.waitUntil(5_000) { server.requestCount == 5 }
            ui.runOnIdle { workspace.closeAssistant(false) }
            await(hasText("Keep this separate"))
            ui.runOnIdle {
                assertEquals(original, workspace.chat?.id)
                assertFalse(workspace.inAssistant || workspace.busy)
                workspace.open(cancelledId)
            }
            await(hasText("Dismiss while waiting"))
            ui.runOnIdle {
                assertEquals(Status.Stopped, workspace.messages.last().status)
                assertTrue(workspace.messages.last().text.isEmpty())
            }
            server.enqueue(stream(obj("choices" to JSONArray().put(obj("delta" to obj("tool_calls" to JSONArray().put(call)),
                "finish_reason" to "tool_calls"))),"[DONE]"))
            ui.runOnIdle {
                workspace.beginAssistant()
                workspace.draft("Wait for approval")
                workspace.send()
            }
            ui.waitUntil(5_000) { workspace.consent != null }
            ui.runOnIdle { workspace.closeAssistant(false) }
            ui.waitUntil(5_000) { !workspace.inAssistant && !workspace.busy && workspace.consent == null }
            assertEquals(6,server.requestCount)
            assertEquals(cancelledId,workspace.chat?.id)
        }
    }
}
