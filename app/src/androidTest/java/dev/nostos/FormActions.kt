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
    // Adjacent Compose frames can both precede Android's first IME resize.
    // Require a stable tap target across the system's double-tap interval.
    var stableSince = SystemClock.uptimeMillis()
    var previous: Rect? = null
    waitUntil(timeoutMillis = 15_000) {
        if (!button.isDisplayed()) {
            previous = null
            button.performScrollTo()
            false
        } else {
            val bounds = button.fetchSemanticsNode().boundsInRoot
            val now = SystemClock.uptimeMillis()
            if (bounds.isEmpty || previous != bounds) {
                previous = bounds
                stableSince = now
                false
            } else now - stableSince >= ViewConfiguration.getDoubleTapTimeout() && button.isDisplayed()
        }
    }
    button.assertIsDisplayed().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
}
