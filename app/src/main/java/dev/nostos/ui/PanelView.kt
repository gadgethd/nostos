package dev.nostos.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nostos.Workspace
import dev.nostos.tools.PanelData
import java.math.BigDecimal

/** Always uses conversation state. Re-opening the same chat never simulates a selection. */
@Composable
fun ActivePanel(w: Workspace, inline: Boolean = false) {
    val state = w.chat?.panel ?: return
    val data = remember(state.card) { state.data } ?: return
    val compact = state.collapsed
    Surface(Modifier.fillMaxWidth(), shape = panelRound, color = colors.surfaceContainerLowest) {
        Column(Modifier.padding(bottom = if (compact) 0.dp else 16.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(data.title, Modifier.weight(1f).semantics { heading() }.padding(vertical = 12.dp),
                    style = fonts.titleMedium, maxLines = if (compact) 1 else 4, overflow = TextOverflow.Ellipsis)
                if (!compact && !inline) Glyph(if (state.expanded) Icons.Rounded.CloseFullscreen else Icons.Rounded.OpenInFull,
                    if (state.expanded) "Shrink panel" else "Expand panel") { w.panel { it?.copy(expanded = !state.expanded) } }
                Glyph(if (compact) Icons.Rounded.ExpandMore else Icons.Rounded.ExpandLess,
                    if (compact) "Show panel" else "Collapse panel") { w.panel { it?.copy(collapsed = !compact, expanded = false) } }
                Glyph(Icons.Rounded.Close, "Dismiss panel") { w.panel { null } }
            }
            if (!compact) PanelView(data, Modifier.padding(horizontal = 16.dp), title = false,
                selected = state.selected, pending = state.pending, onChoice = { label -> w.panel { it?.pick(label) } })
        }
    }
}

@Composable
fun PanelView(data: PanelData, modifier: Modifier = Modifier, overlay: Boolean = false,
              title: Boolean = true, selected: String = "", pending: Boolean = false,
              onChoice: ((String) -> Unit)? = null) {
    var local by remember(data) { mutableStateOf("") }
    val choice = if (onChoice != null) selected else local
    val current = data.choices.find { it.label == choice }
        ?: data.choices.find { it.label == data.highlight } ?: data.choices.firstOrNull()
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (title) Text(data.title, style = fonts.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
        Markdown(data.markdown)
        if (current != null) {
            Column(Modifier.fillMaxWidth().selectableGroup().background(colors.surfaceContainerLow, smallRound)
                .padding(vertical = 4.dp)) {
                data.choices.forEach { option ->
                    val chosen = current == option
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = chosen,
                        onClick = { if (onChoice != null) onChoice(option.label) else local = option.label },
                        role = Role.RadioButton).padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(chosen, onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Text(option.label, style = fonts.bodyLarge, color = if (chosen) colors.primary else colors.onSurface)
                    }
                }
            }
            AnimatedContent(current, label = "Selected details") { item ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(item.label, style = fonts.labelLarge, color = colors.onSurfaceVariant)
                    if (item.value.isNotBlank()) Text(item.value, style = fonts.headlineMedium, color = colors.primary)
                    if (item.detail.isNotBlank()) Text(item.detail, style = fonts.bodyMedium)
                }
            }
        }
        val max = data.bars.maxOfOrNull { it.value } ?: 0.0
        data.bars.forEach { bar ->
            val value = BigDecimal.valueOf(bar.value).stripTrailingZeros().toPlainString() + " " + bar.unit
            val active = bar.label == current?.label
            Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(bar.label, Modifier.weight(1f), style = fonts.bodyMedium)
                    Text(value, Modifier.weight(1f), style = fonts.bodyMedium, textAlign = androidx.compose.ui.text.style.TextAlign.End,
                        color = if (active) colors.primary else colors.onSurfaceVariant)
                }
                Spacer(Modifier.height(6.dp))
                Box(Modifier.fillMaxWidth().height(7.dp).background(colors.surfaceContainerHighest, CircleShape)) {
                    if (max > 0) Box(Modifier.fillMaxWidth((bar.value / max).toFloat()).fillMaxHeight()
                        .background(if (active || current == null) colors.primary else colors.onSurfaceVariant, CircleShape))
                }
            }
        }
        if (current != null) Text(when {
            onChoice == null -> "Local preview"
            pending -> "Your choice will go with your next message."
            choice.isEmpty() -> "Tap a choice to include it with your next message."
            else -> "Choose again to include it with another message."
        }, style = fonts.bodySmall, color = colors.onSurfaceVariant)
    }
}
