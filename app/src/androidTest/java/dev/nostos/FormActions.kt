package dev.nostos

import android.os.SystemClock
import android.provider.Settings
import android.view.ViewConfiguration
import android.view.WindowInsets
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule

// Trust reveals the resolved route, matching a model inserts details, and Android
// may still be resizing the window for the keyboard after Compose becomes idle.
// Only scroll again if needed. Never repeat the action or the network request.
internal fun ComposeTestRule.activateAfterEdit(label: String, afterTyping: Boolean = false) {
    val button = onNode(hasText(label) and hasClickAction()).assertIsEnabled()
    // The keyboard in a modal sheet can arrive after a cold, apparently stable layout.
    // Wait for that sheet's focused editor before scrolling to the form action.
    if (afterTyping) awaitTypingKeyboard(button, hasSetTextAction())
    button.performScrollTo()
    awaitStableTarget(button, scroll = true)
    button.assertIsDisplayed().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
}

// Both catalog pickers filter while Android resizes the sheet for the IME.
// Match the row separately from the editable query, even for an exact ID.
internal fun ComposeTestRule.pickFilteredModel(query: String, row: SemanticsNodeInteraction) {
    val search = hasText("Search models") and hasSetTextAction()
    onNode(search).performTextInput(query)
    awaitTypingKeyboard(row, search)
    row.performScrollTo()
    awaitStableTarget(row, scroll = true)
    row.assertIsDisplayed().assertIsEnabled().performClick()
}

internal fun ComposeTestRule.tapSend(
    button: SemanticsNodeInteraction = onNodeWithContentDescription("Send message"),
    afterTyping: Boolean = true,
) = tapComposerAction(button, afterTyping)

// The composer and shortcut controls move when the editor gains focus.
// Keep a real touch, once the target settles above the keyboard.
internal fun ComposeTestRule.tapComposerAction(button: SemanticsNodeInteraction, afterTyping: Boolean) {
    button.assertIsEnabled()
    // A picker or a restored draft can leave the editor focused with the keyboard closed.
    if (afterTyping) awaitTypingKeyboard(button)
    awaitStableTarget(button, scroll = false)
    button.assertIsDisplayed().assertIsEnabled().performClick()
}

internal fun ComposeTestRule.awaitTypingKeyboard(
    button: SemanticsNodeInteraction,
    editor: SemanticsMatcher = hasTestTag("draft"),
) {
    // The first keyboard after a cold start can arrive after an entire stable
    // interval. CI enables the software keyboard on its hardware-keyboard AVDs.
    // Match the editor in this window so an underlying chat cannot affect ASSIST.
    val root = button.fetchSemanticsNode().root as ViewRootForTest
    val editing = onAllNodes(editor and isFocused()).fetchSemanticsNodes().any { it.root === root }
    val view = root.view
    if (editing && Settings.Secure.getInt(view.context.contentResolver, "show_ime_with_hard_keyboard", 0) == 1) {
        waitUntil(timeoutMillis = 15_000) {
            runOnUiThread { view.hasWindowFocus() && view.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true }
        }
    }
}

internal fun ComposeTestRule.awaitStableTarget(button: SemanticsNodeInteraction, scroll: Boolean) {
    // Adjacent Compose frames can both precede Android's first IME resize.
    // Require a stable tap target across the system's double-tap interval.
    var stableSince = SystemClock.uptimeMillis()
    var previous: Rect? = null
    waitUntil(timeoutMillis = 15_000) {
        if (!button.isDisplayed()) {
            previous = null
            if (scroll) button.performScrollTo()
            false
        } else {
            val node = button.fetchSemanticsNode()
            val bounds = node.boundsInWindow
            val clipped = bounds.width < node.size.width - 1f || bounds.height < node.size.height - 1f
            val now = SystemClock.uptimeMillis()
            if (bounds.isEmpty || clipped || previous != bounds) {
                if (scroll && clipped) button.performScrollTo()
                previous = bounds
                stableSince = now
                false
            } else now - stableSince >= ViewConfiguration.getDoubleTapTimeout() && button.isDisplayed()
        }
    }
}
