package dev.nostos

import android.os.SystemClock
import android.view.ViewConfiguration
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule

// Trust reveals the resolved route, matching a model inserts details, and Android
// may still be resizing the window for the keyboard after Compose becomes idle.
// Only scroll again if needed. Never repeat the action or the network request.
internal fun ComposeTestRule.activateAfterEdit(label: String) {
    val button = onNode(hasText(label) and hasClickAction()).performScrollTo().assertIsEnabled()
    awaitStableTarget(button, scroll = true)
    button.assertIsDisplayed().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
}

// Keep a real touch here. A click at the composer's previous position can land
// on the text field or keyboard instead, even when the send action is enabled.
internal fun ComposeTestRule.tapSend(button: SemanticsNodeInteraction = onNodeWithContentDescription("Send message")) {
    button.assertIsEnabled()
    awaitStableTarget(button, scroll = false)
    button.assertIsDisplayed().assertIsEnabled().performClick()
}

private fun ComposeTestRule.awaitStableTarget(button: SemanticsNodeInteraction, scroll: Boolean) {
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
