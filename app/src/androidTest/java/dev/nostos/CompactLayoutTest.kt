package dev.nostos

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.nostos.core.*
import dev.nostos.ui.MessageView
import dev.nostos.ui.NostosTheme
import dev.nostos.ui.SheetHandle
import dev.nostos.ui.Thread as ConversationThread
import dev.nostos.ui.VoiceScreen
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Exercise short windows without changing the device orientation, text scale or keyboard. */
@OptIn(ExperimentalTestApi::class)
class CompactLayoutTest {
    private val profile = Profile(name = "Studio", base = "https://studio.example/v1", model = "Orion")
    private val card = ToolCard("route", "show_panel", """{"title":"Along the coast","markdown":"Which path?",
        "choices":[{"label":"Pier","value":"25 min","detail":"Sheltered"},
        {"label":"Hill","value":"45 min","detail":"Cliff views"},
        {"label":"Village","value":"60 min","detail":"A longer loop"}]}""", stage = "Completed")
    private val chat = Chat(profileId = profile.id, model = profile.model, panel = PanelState(card))
    private val w get() = fixture.w
    @get:Rule(order = 0) val fixture = FixtureState { db ->
        db.save(profile.withVoice(VoiceSettings(stt = profile.id, sttModel = "Listen", tts = profile.id, ttsModel = "Synth")))
        db.create(chat, listOf(Message(role = Role.User, text = "A coastal walk")))
        db.preferences(Preferences(welcomeDone = true, selected = profile.id, lastChat = chat.id))
    }
    @get:Rule(order = 1) val ui = createComposeRule()
    private val landscape = DeviceConfigurationOverride.ForcedSize(DpSize(740.dp, 330.dp)) then
        DeviceConfigurationOverride.FontScale(1.6f)

    @Before fun ready() {
        ui.waitUntil(10_000) { w.ready && w.chat?.id == chat.id }
        ui.runOnIdle {
            assertTrue(w.voiceReady())
            assertEquals(3, w.chat?.panel?.data?.choices?.size)
        }
    }

    private fun requireFullChoice(label: String) {
        val hint = ui.onNodeWithText("Tap Beacon to start").assertIsDisplayed().fetchSemanticsNode()
        val footer = ui.onNodeWithText("Type a message").assertIsDisplayed().fetchSemanticsNode()
        val choice = ui.onNode(hasText(label) and isSelectable()).assertIsDisplayed().fetchSemanticsNode()
        assertTrue("$label cropped by call controls", choice.boundsInRoot.height >= choice.size.height - 1f)
        assertTrue(choice.boundsInRoot.bottom <= footer.boundsInRoot.top)
        assertFalse("$label overlaps the hint", choice.boundsInRoot.overlaps(hint.boundsInRoot))
    }

    @Test fun sheetHandleFollowsTheAppWindowWhenOnlyItsHeightChanges() {
        val height = mutableStateOf(460.dp)
        ui.setContent {
            val density = LocalDensity.current
            val window = object : WindowInfo {
                override val isWindowFocused = true
                override val containerSize get() = with(density) {
                    IntSize(360.dp.roundToPx(), height.value.roundToPx())
                }
            }
            CompositionLocalProvider(LocalWindowInfo provides window) {
                NostosTheme(w.prefs) { Box(Modifier.testTag("handle")) { SheetHandle() } }
            }
        }
        fun handleHeight() = ui.onNodeWithTag("handle").fetchSemanticsNode().size.height
        val full = handleHeight()
        ui.runOnIdle { height.value = 440.dp }
        val compact = handleHeight()
        assertTrue("The short window still reserves a full drag handle", compact in 1 until full)
        ui.runOnIdle { height.value = 460.dp }
        assertEquals(full, handleHeight())
    }

    @Test fun expandingThePanelMovesTheBeaconTargetAndRestoresItOnShrink() {
        ui.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(380.dp, 740.dp))) {
                NostosTheme(w.prefs) { VoiceScreen(w) }
            }
        }
        fun beacon() = ui.onNodeWithContentDescription("Start voice call").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val original = beacon()
        ui.onNodeWithContentDescription("Expand panel").performClick()
        val header = beacon()
        assertTrue(header.top < original.top && header.width < original.width)
        assertEquals(original.center.x, header.center.x, 1f)
        val choice = ui.onNode(hasText("Hill") and isSelectable()).assertIsDisplayed()
        assertFalse(header.overlaps(choice.fetchSemanticsNode().boundsInRoot))
        choice.performClick()
        ui.onNodeWithContentDescription("Shrink panel").performClick()
        assertEquals(original, beacon())
        choice.assertIsSelected()
    }

    @Test fun thePanelKeepsFullTouchTargetsClearOfTheCallControls() {
        ui.setContent {
            DeviceConfigurationOverride(landscape) {
                NostosTheme(w.prefs) { VoiceScreen(w) }
            }
        }
        for (label in listOf("Pier", "Hill", "Village")) requireFullChoice(label)
        ui.onNode(hasText("Hill") and isSelectable()).performClick()
        ui.runOnIdle { assertEquals("Hill", w.chat?.panel?.selected) }
    }

    private fun shortPanel(options: String) {
        ui.runOnIdle {
            w.panel { PanelState(card.copy(arguments = options)) }
            assertEquals(3, w.chat?.panel?.data?.choices?.size)
        }
        ui.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(592.dp, 296.dp)) then
                DeviceConfigurationOverride.FontScale(1.6f)) {
                NostosTheme(w.prefs) { VoiceScreen(w) }
            }
        }
    }

    @Test fun aLongerNameCanUseTheSpaceNextToShorterChoices() {
        val label = "Hilltop and lighthouse"
        shortPanel(card.arguments.replace("Hill", label))
        val cells = listOf("Pier", label, "Village").map { name ->
            requireFullChoice(name)
            ui.onNode(hasText(name) and isSelectable()).fetchSemanticsNode().boundsInRoot
        }
        assertEquals(cells[0].top, cells[1].top, 1f)
        assertEquals(cells[0].top, cells[2].top, 1f)
        assertTrue(cells[1].width > cells[0].width)
        assertTrue(cells[0].right <= cells[1].left && cells[1].right <= cells[2].left)
        ui.onNode(hasText(label) and isSelectable()).performClick()
        ui.runOnIdle { assertEquals(label, w.chat?.panel?.selected) }
    }

    @Test fun aShortWindowShowsTheFirstListOptionAndScrollsToTheLast() {
        shortPanel(card.arguments.replace("Hill", "Hilltop and lighthouse path with views over the harbour"))
        requireFullChoice("Pier")
        val village = ui.onNode(hasText("Village") and isSelectable())
        village.assertIsNotDisplayed()
        village.performScrollTo()
        requireFullChoice("Village")
        village.performClick()
        ui.runOnIdle { assertEquals("Village", w.chat?.panel?.selected) }
    }

    @Test fun shrinkingAThreadBelowOneLineDoesNotLeaveClippedTextOrActions() {
        val height = mutableStateOf(240.dp)
        ui.setContent {
            DeviceConfigurationOverride(landscape) {
                NostosTheme(w.prefs) {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.height(height.value).testTag("viewport")) { ConversationThread(w) }
                    }
                }
            }
        }
        ui.onNodeWithText("A coastal walk").assertIsDisplayed()
        val tall = ui.onNodeWithTag("viewport").fetchSemanticsNode().size.height
        ui.runOnIdle { height.value = 35.dp }
        val short = ui.onNodeWithTag("viewport").fetchSemanticsNode().size.height
        assertTrue("The window did not shrink", short in 1..tall / 4)
        ui.onNodeWithText("A coastal walk").assertDoesNotExist()
        ui.runOnIdle { height.value = 240.dp }
        ui.onNodeWithText("A coastal walk").assertIsDisplayed()
    }

    @Test fun tokenCountsMoveTogetherAndHaveOneDescriptiveReadingStop() {
        val answer = Message(role = Role.Assistant, text = "A short walk.", usage = Usage(1084, 351, cached = 1))
        ui.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(282.dp, 400.dp)) then
                DeviceConfigurationOverride.FontScale(1.6f)) {
                NostosTheme(w.prefs) { MessageView(w, answer, compact = false) }
            }
        }
        val actions = ui.onNodeWithContentDescription("Reply actions").assertIsDisplayed().fetchSemanticsNode()
        val counts = ui.onNodeWithContentDescription("Input tokens, 1084. Output tokens, 351")
            .assertIsDisplayed().fetchSemanticsNode()
        assertTrue(counts.boundsInRoot.top >= actions.boundsInRoot.bottom - 1f)
        assertTrue(counts.boundsInRoot.height < actions.boundsInRoot.height)
        ui.onNodeWithContentDescription("Read aloud").assertIsDisplayed()
        ui.onNodeWithContentDescription("Regenerate").assertIsDisplayed()
        ui.onNodeWithContentDescription("Reply actions").performClick()
        ui.onNodeWithText("Cached input · 1 token", substring = true).assertExists()
        ui.onNodeWithText("Cached input · 1 tokens", substring = true).assertDoesNotExist()
    }
}
