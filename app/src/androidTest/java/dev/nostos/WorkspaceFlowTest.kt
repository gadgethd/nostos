package dev.nostos

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.provider.Settings
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.net.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real navigation across two unrelated, isolated loopback origins. */
@RunWith(AndroidJUnit4::class)
class WorkspaceFlowTest {
    private val first = deviceServer()
    private val second = deviceServer()
    private val one = Profile(name = "Studio", model = "Orion", base = first.base(), trusted = true,
        stream = false, catalog = listOf(ModelInfo("Orion", services = setOf(Service.Chat),
            efforts = listOf("low", "medium", "high")), ModelInfo("Cirrus", services = setOf(Service.Chat))))
    private val two = Profile(name = "Workshop", model = "Atlas", base = second.base(), trusted = true, stream = false,
        catalog = listOf(ModelInfo("Atlas", services = setOf(Service.Chat), efforts = listOf("low", "high"))),
        settings = ProfileSettings(tools = ToolPolicy(calculator = false, yolo = true), instructions = "Answer concisely."))
    private val voice = VoiceSettings(stt = one.id, sttModel = "Listen", tts = one.id, ttsModel = "Sonata",
        realtime = one.id, realtimeModel = "Call", serverDictation = true)
    private val saved = Chat(profileId = one.id, model = one.model, title = "Trail map")
    private val db get() = fixture.db
    private val w get() = fixture.w
    @get:Rule(order = 0) val fixture = FixtureState { db ->
        db.save(one.withVoice(voice))
        db.save(two)
        db.create(saved, listOf(Message(role = Role.User, text = "Which path?"),
            Message(role = Role.Assistant, text = "Take the north trail.", model = one.model)))
        db.preferences(Preferences(welcomeDone = true, selected = one.id, lastChat = saved.id))
    }
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private fun waitFor(predicate: () -> Boolean) = ui.waitUntil(timeoutMillis = 15_000, condition = predicate)
    private fun text(label: String) = ui.onNodeWithText(label)
    private fun icon(label: String) = ui.onNodeWithContentDescription(label)
    private fun tap(label: String) = ui.onNode(hasText(label) and hasClickAction() and !hasSetTextAction())
        .performScrollTo().performClick()
    private fun openSettings() {
        icon("Conversations").performClick()
        icon("Settings").performClick()
        waitFor { w.page == Page.Settings }
    }
    private fun enter(label: String, value: String) =
        ui.onNode(hasText(label) and hasSetTextAction()).performTextReplacement(value)
    private fun draft() = ui.onNodeWithTag("draft")

    @Before fun ready() {
        waitFor { w.ready && w.chat?.id == saved.id }
        ui.waitForIdle()
    }
    @After fun close() {
        ui.runOnIdle { w.stop(); w.pauseAudio() }
        first.shutdown()
        second.shutdown()
    }

    @Test fun archivedAndDismissedPanelsCanBeExploredWithoutSendingOrChangingTheSavedSelection() {
        val card = ToolCard("route", "show_panel", """{"title":"Path","markdown":"Two walks","choices":[
            {"label":"Park","value":"Short","detail":"Easy walk"},
            {"label":"Hill","value":"Long","detail":"More steps"}]}""", stage = "Completed")
        val panel = PanelState(card).pick("Park").copy(collapsed = true)
        val archived = Chat(profileId = one.id, model = one.model, title = "Walks", archived = true, panel = panel)
        val dismissed = Chat(profileId = one.id, model = one.model, title = "Other walks")
        for (entry in listOf(archived, dismissed)) {
            db.create(entry, listOf(Message(role = Role.Assistant, text = "Try these.", cards = listOf(card))))
            ui.runOnIdle { w.open(entry.id) }
            waitFor { w.chat?.id == entry.id && !w.switching }
            if (entry.archived) {
                text("Restore conversation").assertIsDisplayed()
                ui.onNode(hasText("Park") and isSelectable()).assertIsSelected()
            } else {
                icon("Inspect tool call").performScrollTo().performClick()
            }
            icon("Dismiss panel").assertDoesNotExist()
            ui.onNode(hasText("Hill") and isSelectable()).performScrollTo().performClick()
            text("More steps").performScrollTo().assertIsDisplayed()
            text("Preview only · Choices stay here").performScrollTo().assertIsDisplayed()
            text("Include this choice with my next message").assertDoesNotExist()
            assertEquals(entry.panel, w.chat?.panel)
            assertEquals(entry.panel, db.chat(entry.id)?.panel)
        }
        assertEquals(0, first.requestCount + second.requestCount)
    }

    @Test fun rotatingWhileEditingPreservesTheSelectedWordForReplacement() {
        val words = "Find the blue trail\nand the route back."
        val selection = SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(9, 13))
        draft().performClick().performTextInput(words)
        draft().performTextInputSelection(TextRange(9, 13))
        draft().assertIsFocused().assert(selection)
        ui.activityRule.scenario.recreate()
        draft().assertTextEquals(words).assert(selection).assertIsFocused()
        draft().performTextInput("red")
        draft().assertTextEquals("Find the red trail\nand the route back.")
        assertEquals(0, first.requestCount + second.requestCount)
    }

    @Test fun aPendingKeyboardUpdateDoesNotUndoANewerSelection() {
        val words = "Follow the blue road"
        draft().performClick().performTextInput(words)
        val field = draft().assertIsFocused().assertTextEquals(words)
        val select = requireNotNull(field.fetchSemanticsNode().config[SemanticsActions.SetSelection].action)
        ui.runOnIdle {
            val info = EditorInfo()
            val keyboard = requireNotNull(ui.activity.currentFocus?.onCreateInputConnection(info))
            try {
                assertEquals(words.length, info.initialSelStart)
                assertTrue(select(11, 15, true))
                // A keyboard can update its composing span using the old
                // caret before Compose draws the user's selection.
                assertTrue(keyboard.setComposingRegion(11, 15))
                assertTrue(keyboard.setComposingRegion(16, 20))
            } finally { keyboard.closeConnection() }
        }
        draft().assertTextEquals(words)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(11, 15)))
        draft().performTextInput("red")
        draft().assertTextEquals("Follow the red road")
        waitFor { db.chat(saved.id)?.draft == "Follow the red road" }
        assertEquals(0, first.requestCount + second.requestCount)
    }

    @Test fun keyboardCanComposeReplaceAndMoveBeforeTheNextFrame() {
        draft().performClick().performTextInput("Take the blue road")
        draft().assertTextEquals("Take the blue road").assertIsFocused()
        ui.runOnIdle {
            val keyboard = requireNotNull(ui.activity.currentFocus?.onCreateInputConnection(EditorInfo()))
            try {
                assertTrue(keyboard.finishComposingText())
                assertTrue(keyboard.setSelection(9, 13))
                assertTrue(keyboard.setComposingText("yell", 1))
                assertTrue(keyboard.commitText("yellow", 1))
                assertTrue(keyboard.setSelection(4, 4))
            } finally { keyboard.closeConnection() }
        }
        draft().assertTextEquals("Take the yellow road")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(4)))
        draft().performTextInput(" only")
        draft().assertTextEquals("Take only the yellow road")
        waitFor { db.chat(saved.id)?.draft == "Take only the yellow road" }
        assertEquals(0, first.requestCount + second.requestCount)
    }

    @Test fun pendingSelectionFromAnOldEditorCannotOverwriteTheUpdatedDraft() {
        draft().performClick().performTextInput("Draft one")
        val select = requireNotNull(draft().fetchSemanticsNode().config[SemanticsActions.SetSelection].action)
        ui.runOnIdle {
            // An external update and a final selection event from the old field
            // can arrive in the same frame, before the new text is drawn.
            w.draft("Draft two")
            assertTrue(select(0, 5, true))
            assertEquals("Draft two", w.chat?.draft)
        }
        draft().assertTextEquals("Draft two")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(9)))
        ui.activityRule.scenario.recreate()
        draft().performTextInput(" now")
        draft().assertTextEquals("Draft two now")
        waitFor { db.chat(saved.id)?.draft == "Draft two now" }
        assertEquals(0, first.requestCount + second.requestCount)
    }

    @Test fun themeControlsPersistAcrossRecreationAndUpdateSystemBarContrastOffline() {
        draft().performTextReplacement("A local draft")
        openSettings()
        tap("Appearance")
        fun checkTheme(mode: Appearance) {
            text(mode.label).assertIsSelected()
            waitFor { w.prefs.appearance == mode && db.preferences().appearance == mode }
            ui.runOnIdle {
                val activity = ui.activity
                val night = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                val light = mode == Appearance.Light ||
                    (mode == Appearance.System && night != Configuration.UI_MODE_NIGHT_YES)
                val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                assertEquals(light, bars.isAppearanceLightStatusBars)
                assertEquals(light, bars.isAppearanceLightNavigationBars)
            }
        }
        tap("Dark")
        checkTheme(Appearance.Dark)
        ui.activityRule.scenario.recreate()
        checkTheme(Appearance.Dark)
        tap("Light")
        checkTheme(Appearance.Light)
        val before = w.prefs.dynamic
        tap("Dynamic colour")
        waitFor { db.preferences().dynamic != before }
        tap("System")
        checkTheme(Appearance.System)
        assertEquals("A local draft", w.chat?.draft)
        assertEquals(0, first.requestCount + second.requestCount)
    }

    @Test fun aContextErrorAndAnInterruptedStreamKeepHistoryAndTheNextDraft() {
        val sent = CountDownLatch(1)
        val respond = CountDownLatch(1)
        first.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.sequenceNumber == 0 && sent.count > 0) {
                    sent.countDown()
                    if (!respond.await(20, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                    return MockResponse().setHeader("Content-Type", "application/json")
                        .setBody("""{"error":{"code":"context_length_exceeded","message":"synthetic diagnostic"}}""")
                }
                return MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"Part of the route\"}}]}\n\n", 5)
            }
        }
        draft().performTextReplacement("Continue the walk")
        draft().assertTextEquals("Continue the walk")
        ui.runOnIdle {
            assertEquals("Continue the walk", w.chat?.draft)
            assertTrue(w.canSend)
        }
        ui.tapSend()
        try {
            assertTrue("The first request never reached the test server", sent.await(10, TimeUnit.SECONDS))
            icon("Stop response").assertExists()
            draft().performTextReplacement("A separate question")
        } finally {
            respond.countDown()
        }
        waitFor { !w.sending && w.messages.last().status == Status.Failed }
        assertEquals(4, w.messages.size)
        assertTrue(w.messages.last().note.startsWith("Context limit reached"))
        assertFalse(w.messages.last().note.contains("synthetic diagnostic"))
        ui.onNodeWithText("Context limit reached", substring = true).assertExists()
        draft().assertTextEquals("A separate question")
        assertEquals(1, first.requestCount)
        ui.tapSend()
        waitFor { !w.sending && w.messages.size == 6 }
        val partial = w.messages.last()
        assertEquals(Status.Failed, partial.status)
        assertEquals(2, first.requestCount)
        assertTrue(partial.note, partial.note.startsWith("Stream ended before completion"))
        assertEquals("Part of the route", partial.text)
        text(partial.text).assertExists()
        waitFor { db.messages(saved.id).lastOrNull()?.note == partial.note }
        val stored = db.messages(saved.id)
        assertEquals(listOf("Which path?", "Continue the walk", "A separate question"),
            stored.filter { it.role == Role.User }.map { it.text })
        assertEquals("Part of the route", stored.last().text)
        assertEquals(2, first.requestCount)
        assertEquals(0, second.requestCount)
    }

    @Test fun assistantSetupOpensSettingsAndNeverTreatsAnActivityResultAsARoleGrant() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val actions = CopyOnWriteArrayList<String>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
                actions.add(intent.action.orEmpty())
                // A successful activity result alone never proves that the user selected Nostos.
                return Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            }
        }
        draft().performTextReplacement("A local draft")
        openSettings()
        tap("Default assistant")
        waitFor { w.page == Page.Assistant }
        val chosen = ui.onAllNodesWithText("Nostos is your assistant").fetchSemanticsNodes().isNotEmpty()
        instrumentation.addMonitor(monitor)
        try {
            tap(if (chosen) "Manage default assistant" else "Set as default assistant")
            waitFor { actions.isNotEmpty() }
            ui.waitForIdle()
            assertEquals(listOf(Settings.ACTION_VOICE_INPUT_SETTINGS), actions.toList())
            tap("Open Android default apps")
            waitFor { actions.size > 1 }
            ui.waitForIdle()
            assertEquals(listOf(Settings.ACTION_VOICE_INPUT_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
                actions.toList())
            assertEquals(chosen, ui.onAllNodesWithText("Nostos is your assistant").fetchSemanticsNodes().isNotEmpty())
            assertFalse(w.inAssistant || w.voice.active || w.dictation.active)
            assertEquals("A local draft", w.chat?.draft)
            assertEquals(0, first.requestCount + second.requestCount)
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    @Test fun switchingDefaultsPreservesThePrivacyChoiceBeforeTheFirstMessage() {
        icon("Conversations").performClick()
        icon("New chat options").performClick()
        text("Temporary chat").performClick()
        waitFor { w.chat?.temporary == true }
        openSettings()
        text("Switch").performClick()
        tap("Set as default")
        ui.onAllNodesWithText("Set as default").onLast().performClick()
        waitFor { w.selected?.id == two.id }
        icon("Back").performClick()
        icon("Back").performClick()
        val privateChat = requireNotNull(w.chat)
        assertEquals(two.id, privateChat.profileId)
        assertTrue(privateChat.temporary)
        text("Temporary").assertIsDisplayed()
        draft().performTextInput("Local until sent")
        val field = draft().assertTextEquals("Local until sent").assertIsFocused()
        // Prove the move was accepted, then recreate before it can be drawn.
        ui.mainClock.autoAdvance = false
        try {
            field.performSemanticsAction(SemanticsActions.SetSelection) { select ->
                assertTrue(select(5, 5, true))
            }
            ui.activityRule.scenario.recreate()
        } finally { ui.mainClock.autoAdvance = true }
        draft().assertTextContains("Local until sent")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(5)))
        draft().performTextInput(" only")
        draft().assertTextEquals("Local only until sent")
        assertNull(db.chat(privateChat.id))
        assertTrue(db.list("Local until sent").isEmpty())
        assertTrue(db.list("Local only until sent").isEmpty())
        assertEquals(0, first.requestCount + second.requestCount)
    }

    @Test fun endingOrBackingOutOfATemporaryChatRespectsTemporaryByDefault() {
        ui.runOnIdle {
            w.preferences(w.prefs.copy(temporaryByDefault = true))
            w.newChat()
            w.draft("First temporary draft")
        }
        val firstId = requireNotNull(w.chat).id
        text("Temporary").assertIsDisplayed()
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        text("Cancel").performClick()
        draft().assertTextContains("First temporary draft")
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        text("End chat").performClick()
        waitFor { w.chat != null && w.chat?.id != firstId }
        assertTrue(w.chat!!.temporary)
        assertEquals("", w.chat!!.draft)
        assertFalse("Android Back must still leave an empty Home", w.handlesTemporaryBack)
        val secondId = w.chat!!.id
        ui.runOnIdle { w.draft("Second temporary draft") }
        icon("Chat options").performClick()
        tap("End temporary chat")
        text("End chat").performClick()
        waitFor { w.chat != null && w.chat?.id != secondId }
        assertTrue(w.chat!!.temporary)
        assertNull(db.chat(firstId))
        assertNull(db.chat(secondId))
        assertTrue(w.prefs.lastChat.isEmpty())
        icon("Conversations").performClick()
        icon("New chat options").performClick()
        text("Saved chat").performClick()
        waitFor { w.chat?.temporary == false }
        assertTrue(w.prefs.temporaryByDefault)
        assertEquals(0, first.requestCount + second.requestCount)
    }

    @Test fun switchingDefaultsDoesNotEraseUnsentChatInstructions() {
        ui.runOnIdle {
            w.newChat()
            w.change(w.chat!!.id) { it.copy(controls = it.controls.copy(instructions = "Stay on the marked path.")) }
        }
        val modified = requireNotNull(w.chat)
        ui.runOnIdle { w.setDefault(two) }
        assertEquals(two.id, w.selected?.id)
        assertTrue("Changing the default lost chat-specific instructions", modified == w.chat)
        assertEquals(one.id, w.profile?.id)
        text("Studio").assertIsDisplayed()
        assertEquals(0, first.requestCount + second.requestCount)
    }

    @Test fun switchChangesOnlyNewChatsAndAssistantIncludingDisabledServices() {
        openSettings()
        text("Switch").performClick()
        ui.onNodeWithText("Orion · 2 models", substring = true).assertExists()
        ui.onNodeWithText("Atlas · 1 model ·", substring = true).assertExists()
        tap("Set as default")
        text("Use Workshop by default?").assertExists()
        ui.onAllNodesWithText("Set as default").onLast().performClick()
        waitFor { w.selected?.id == two.id }
        assertEquals(saved.id, w.chat?.id)
        assertEquals(voice, w.voiceSettings)
        assertTrue(w.policy.calculator && !w.policy.yolo)
        icon("Back").performClick()
        icon("Back").performClick()
        text("Take the north trail.").assertExists()
        ui.runOnIdle {
            w.beginAssistant()
            assertEquals(two.id, w.profile?.id)
            assertFalse(w.voiceReady() || w.policy.calculator)
            assertTrue(w.policy.yolo)
            assertEquals("Answer concisely.", w.chat?.controls?.instructions)
            w.closeAssistant(false)
        }
        waitFor { !w.inAssistant }
        draft().performTouchInput { swipe(center, center - Offset(0f, 170f * density), 420) }
        waitFor { w.chat?.profileId == two.id }
        assertEquals(two.model, w.chat?.model)
        assertEquals(Permission.Off, w.chat?.controls?.calculator)
        assertEquals(VoiceSettings(), w.voiceSettings)
        icon("Voice mode").performClick()
        text("Set up voice").assertExists()
        icon("Back to chat").performClick()
        icon("Conversations").performClick()
        text("Trail map").performClick()
        waitFor { w.profile?.id == one.id }
        assertEquals(voice, w.voiceSettings)
        assertEquals(0, first.requestCount + second.requestCount)
    }

    private fun chooseFilteredModel(query: String, model: String, effort: String? = null) {
        val row = ui.onNode(hasText(model) and isSelectable() and hasClickAction())
        ui.pickFilteredModel(query, row)
        row.assertIsSelected()
        // Selecting the row clears focus. Done can move from the header to
        // the footer as the keyboard closes, even after Compose reports idle.
        val done = text("Done")
        ui.awaitStableTarget(done, scroll = false)
        if (effort != null) {
            tap(effort)
            text(effort).assertIsSelected()
        }
        done.assertIsDisplayed().assertIsEnabled().performClick()
    }

    @Test fun quickThinkingAndGroupedPickerPreserveDraftAndRespectDeclinedTransfer() {
        val words = "Draft with a line break\nSecond question"
        draft().performTextInput(words)
        ui.tapComposerAction(icon("Choose model"), afterTyping = true)
        tap("Medium")
        assertEquals("medium", w.chat?.controls?.effort)
        icon("All models").performClick()
        chooseFilteredModel("cir", "Cirrus")
        waitFor { w.chat?.model == "Cirrus" }
        assertEquals("", w.chat?.controls?.effort)
        draft().assertTextContains(words)
        icon("Choose model").performClick()
        text("Select model").assertExists()
        icon("Thinking level").assertDoesNotExist()
        chooseFilteredModel("work", "Atlas")
        text("Continue with Workshop?").assertExists()
        text("Cancel").performClick()
        assertEquals(saved.id, w.chat?.id)
        assertEquals(one.id, w.profile?.id)
        assertEquals(words, w.chat?.draft)
        ui.activityRule.scenario.recreate()
        draft().assertTextContains(words)
        assertEquals(0, first.requestCount + second.requestCount)
    }

    private fun requestApproval(): Consent {
        first.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(
            """{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{"id":"pending","type":"function",
              "function":{"name":"calculator","arguments":"{\"operation\":\"multiply\",\"a\":6,\"b\":7}"}}]}}]}"""))
        // Give an unintended continuation a response so the test can inspect it without hanging.
        first.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"choices":[{"message":{"content":"Unexpected continuation"},"finish_reason":"stop"}]}"""))
        ui.runOnIdle {
            w.draft("Multiply six by seven")
            w.send()
        }
        waitFor { w.consent != null }
        text("Use calculator?").assertIsDisplayed()
        assertEquals(1, first.requestCount)
        assertNotNull(first.takeRequest(5, TimeUnit.SECONDS))
        return requireNotNull(w.consent)
    }

    private fun assertApprovalCancelled(choice: Consent) {
        waitFor { !w.sending && w.consent == null }
        val next = first.takeRequest(250, TimeUnit.MILLISECONDS)
        if (next != null) {
            val last = org.json.JSONObject(next.body.readUtf8()).getJSONArray("messages").objects().last()
            fail("Unexpected continuation after leaving approval. Role=${last.str("role")}, " +
                "denial=${last.str("content").contains("User denied")}")
        }
        assertTrue(choice.decision.isCancelled)
        assertFalse(choice.decision.complete(true))
        assertEquals(1, first.requestCount)
        assertEquals(Status.Stopped, w.messages.last().status)
        val card = w.messages.last().cards.single()
        assertEquals("Interrupted", card.stage)
        assertTrue(card.result.isEmpty())
        val id = requireNotNull(w.chat).id
        waitFor { db.messages(id).lastOrNull()?.status == Status.Stopped }
        assertEquals(card, db.messages(id).last().cards.single())
    }

    @Test fun backgroundingAnUnansweredApprovalStopsTheTurnWithoutSendingADenial() {
        val choice = requestApproval()
        ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        assertApprovalCancelled(choice)
        text("Use calculator?").assertDoesNotExist()
    }

    @Test fun pausingTheAssistantBeforeDismissalCancelsTheApprovalAndRestoresTheDraft() {
        ui.runOnIdle { w.draft("Continue the walk later") }
        val launch = Intent(ui.activity, AssistantActivity::class.java)
            .setAction(Intent.ACTION_ASSIST).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<AssistantActivity>(launch).use { overlay ->
            waitFor { w.inAssistant }
            icon("Assistant options").performClick()
            text("Type a message").performClick()
            waitFor { w.assistantTyping }
            val choice = requestApproval()
            // The pause may precede onStop and closeAssistant by an arbitrary interval.
            overlay.moveToState(Lifecycle.State.STARTED)
            assertApprovalCancelled(choice)
            overlay.moveToState(Lifecycle.State.RESUMED)
            icon("Close assistant").performClick()
            waitFor { !w.inAssistant && w.chat?.id == saved.id }
        }
        draft().assertTextEquals("Continue the walk later")
        assertEquals(1, first.requestCount)
    }

    @Test fun yoloRequiresConfirmationAndNeverWidensConversationPermissions() {
        fun tools() {
            icon("Add").performClick()
            text("Tools & MCP").performClick()
            waitFor { w.page == Page.Tools }
        }
        fun reply(words: String) = MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"choices":[{"message":{"content":"$words"},"finish_reason":"stop"}]}""")
        fun submit(words: String) {
            draft().performTextInput(words)
            ui.tapSend()
        }
        fun advertised(): List<String> {
            val body = org.json.JSONObject(first.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
            return body.optJSONArray("tools").objects().map { it.getJSONObject("function").getString("name") }
        }

        tools()
        text("YOLO mode").assertIsOff().performClick()
        text("Enable YOLO for Studio?").assertExists()
        text("Cancel").performClick()
        text("YOLO mode").assertIsOff().performClick()
        text("Enable YOLO").performClick()
        waitFor { w.policy.yolo }
        text("YOLO mode").assertIsOn()
        assertEquals(0, first.requestCount)
        icon("Back").performClick()
        first.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(
            """{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{"id":"product","type":"function",
              "function":{"name":"calculator","arguments":"{\"operation\":\"multiply\",\"a\":6,\"b\":7}"}}]}}]}"""))
        first.enqueue(reply("The product is 42."))
        submit("Multiply 6 and 7")
        waitFor { w.consent != null || w.messages.lastOrNull()?.text == "The product is 42." }
        assertNull(w.consent)
        waitFor { !w.sending }
        assertTrue("calculator" in advertised())
        val output = org.json.JSONObject(first.takeRequest().body.readUtf8()).getJSONArray("messages").objects().last()
        assertEquals("tool", output.getString("role"))
        assertEquals("product", output.getString("tool_call_id"))
        assertTrue("42" in output.getString("content"))

        tools()
        tap("Tools in this chat")
        ui.onAllNodesWithText("Calculator").onLast().performScrollTo().assertIsOn().performClick()
        tap("Apply to this chat")
        waitFor { w.chat?.controls?.calculator == Permission.Off }
        assertTrue(w.policy.calculator && w.policy.yolo)
        icon("Back").performClick()
        first.enqueue(reply("Just text."))
        submit("A follow-up")
        waitFor { !w.sending && w.messages.lastOrNull()?.text == "Just text." }
        val toolsLeft = advertised()
        assertTrue("show_panel" in toolsLeft)
        assertFalse("calculator" in toolsLeft)
        assertEquals(3, first.requestCount)
        assertEquals(0, second.requestCount)
        assertFalse(db.profiles().single { it.id == two.id }.settings.tools.calculator)
    }

    @Test fun renamePinSearchArchiveRestoreAndDeleteAreLocal() {
        icon("Conversations").performClick()
        icon("Actions for Trail map").performClick()
        tap("Rename")
        enter("Title", "Coast plan")
        text("Save").performClick()
        waitFor { w.chats.singleOrNull()?.title == "Coast plan" }
        icon("Actions for Coast plan").performClick()
        tap("Pin")
        waitFor { w.chats.singleOrNull()?.pinned == true }
        text("Pinned").assertExists()
        icon("Search chats").performClick()
        enter("Search chats", "north")
        text("Coast plan").assertExists()
        enter("Search chats", "missing")
        waitFor { w.chats.isEmpty() }
        text("No matching conversations").assertExists()
        icon("Close search").performClick()
        waitFor { w.chats.isNotEmpty() }
        icon("Actions for Coast plan").performClick()
        tap("Archive")
        waitFor { w.chats.isEmpty() }
        text("Archived chats").performClick()
        waitFor { w.chats.singleOrNull()?.archived == true }
        text("Coast plan").performClick()
        waitFor { w.chat?.archived == true }
        text("Restore conversation").performClick()
        waitFor { w.chat?.archived == false }
        text("Take the north trail.").assertExists()
        icon("Chat options").performClick()
        tap("Delete")
        text("Cancel").performClick()
        assertEquals(saved.id, w.chat?.id)
        icon("Chat options").performClick()
        tap("Delete")
        text("Delete").performClick()
        waitFor { w.chat?.id != saved.id && db.chat(saved.id) == null }
        assertTrue(db.messages(saved.id).isEmpty())
        assertEquals(0, first.requestCount + second.requestCount)
    }

    @Test fun explicitBranchUsesOnlyTheNewServersControlsAndSelectedEffort() {
        draft().performTextInput("Keep this draft")
        ui.tapComposerAction(icon("Choose model"), afterTyping = true)
        tap("Medium")
        icon("All models").performClick()
        chooseFilteredModel("Atlas", "Atlas", "High")
        text("Continue with Workshop?").assertExists()
        assertEquals(one.id, w.chat?.profileId)
        text("Create branch").performClick()
        waitFor { w.chat?.profileId == two.id }
        val branch = requireNotNull(w.chat)
        assertEquals(saved.id, branch.parent)
        assertEquals("high", branch.controls.effort)
        assertEquals(Permission.Off, branch.controls.calculator)
        assertEquals("Answer concisely.", branch.controls.instructions)
        assertEquals(one.id, w.selected?.id)
        assertEquals("Keep this draft", branch.draft)
        assertEquals(2, w.messages.size)
        assertEquals(VoiceSettings(), w.voiceSettings)
        waitFor { db.chat(branch.id) != null }
        assertEquals("high", db.chat(branch.id)?.controls?.effort)
        assertEquals("medium", db.chat(saved.id)?.controls?.effort)
        assertEquals(0, first.requestCount + second.requestCount)
    }

    @Test fun settingsArePassiveUntilRetestAndCancellingKeepsOnlyFinishedResults() {
        val owner = w.profile!!
        val check = Check(Service.Speech, now(), owner.binding(Service.Speech), false, apiError(403).reason, 403)
        ui.runOnIdle { w.recordCheck(one.id, check) }
        openSettings()
        text("Speech · Refused (403)").assertExists()
        tap("View results")
        text("Studio · service tests").assertExists()
        text("Sonata\n${apiError(403).reason}").assertExists()
        tap("Done")
        icon("Search settings").performClick()
        enter("Search settings", "Sonata")
        tap("Speech model")
        waitFor { w.editorRole == Service.Speech }
        ui.onNode(hasSetTextAction() and hasText("Speech model")).assert(hasText("Sonata"))
        tap("Done")
        icon("Back").performClick()
        waitFor { w.page == Page.Settings }
        tap("Speech · Refused (403)")
        waitFor { w.page == Page.Editor && w.editorRole == Service.Speech }
        ui.runOnIdle { w.back() }
        assertEquals(0, first.requestCount + second.requestCount)
        first.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"data":[{"id":"Orion"}]}"""))
        first.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBodyDelay(4, TimeUnit.SECONDS)
            .setBody("""{"choices":[{"message":{"content":"Late reply"},"finish_reason":"stop"}]}"""))
        tap("Test again")
        waitFor { first.requestCount == 2 }
        tap("Cancel test")
        text("Test stopped. Finished results are kept.").assertExists()
        tap("Done")
        ui.activityRule.scenario.recreate()
        val results = w.selected!!.currentChecks(w.profiles)
        assertTrue(results.any { it.service == Service.Models && it.passed })
        assertTrue(check in results)
        assertFalse(results.any { it.service == Service.Chat })
        assertEquals(2, first.requestCount)
        assertEquals(0, second.requestCount)
        assertEquals(2, w.messages.size)
        assertEquals("/demo/v1/models", first.takeRequest().path)
        val chat = first.takeRequest()
        assertEquals("/demo/v1/chat/completions", chat.path)
        assertFalse(chat.body.readUtf8().contains("north trail"))
    }
}
