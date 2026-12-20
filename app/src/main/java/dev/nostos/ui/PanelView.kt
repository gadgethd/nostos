package dev.nostos.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.nostos.tools.PanelData

@Composable
fun PanelView(data: PanelData, modifier: Modifier = Modifier, overlay: Boolean = false) {
    var choice by rememberSaveable(data) { mutableIntStateOf(0) }
    val current = data.choices.getOrNull(choice) ?: data.choices.firstOrNull()
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(data.title, style = fonts.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
        Markdown(data.markdown)
        if (current != null) {
            Column(Modifier.fillMaxWidth().selectableGroup()) {
                data.choices.forEachIndexed { index, option ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = index == choice,
                        onClick = { choice = index }, role = Role.RadioButton),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(index == choice, onClick = null)
                        Spacer(Modifier.width(14.dp))
                        Text(option.label, style = fonts.bodyLarge)
                    }
                }
            }
            Surface(color = if (overlay) androidx.compose.ui.graphics.Color.Transparent else colors.surfaceContainerLowest,
                shape = smallRound, border = BorderStroke(1.dp, colors.outlineVariant)) {
                AnimatedContent(current, label = "Selected details") { item ->
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(item.label, style = fonts.labelLarge, color = colors.onSurfaceVariant)
                        Text(item.value, style = fonts.titleLarge, fontWeight = FontWeight.SemiBold)
                        if (item.detail.isNotBlank()) Text(item.detail, style = fonts.bodyMedium)
                    }
                }
            }
            Text("Selections stay on this device.", style = fonts.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}
