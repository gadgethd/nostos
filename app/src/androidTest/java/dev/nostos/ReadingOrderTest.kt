package dev.nostos

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import dev.nostos.core.Preferences
import dev.nostos.ui.Markdown
import dev.nostos.ui.NostosTheme
import org.junit.Rule
import org.junit.Test

class ReadingOrderTest {
    @get:Rule val ui = createComposeRule()

    @Test fun listItemsHaveOneFocusStopPerLineAndNestedItemsRemainSeparate() {
        ui.setContent {
            NostosTheme(Preferences()) {
                Markdown("3. **Walk** east\n4. Turn left\n\n- Pack\n    - Shoes\n    - Water")
            }
        }
        ui.onNode(hasText("3.") and hasText("Walk east")).assertExists()
        ui.onNode(hasText("4.") and hasText("Turn left")).assertExists()
        ui.onNode(hasText("•") and hasText("Shoes") and !hasText("Water")).assertExists()
        ui.onNode(hasText("•") and hasText("Water") and !hasText("Shoes")).assertExists()
    }
}
