package dev.nostos.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nostos.Workspace
import dev.nostos.tools.Option
import dev.nostos.tools.PanelData
import java.math.BigDecimal

/** After a follow-up, keep the card in reach without scrolling through the conversation. */
@Composable
internal fun PanelShortcut(w: Workspace, modifier: Modifier = Modifier) {
    val panel = w.chat?.panel ?: return
    if (panel.card in w.messages.lastOrNull()?.cards.orEmpty()) return
    val data = remember(panel.card) { panel.data } ?: return
    var open by remember(panel.card.id) { mutableStateOf(false) }
    val measurer = rememberTextMeasurer()
    Row(modifier.fillMaxWidth().clip(smallRound).background(colors.surfaceContainer)
        .clickable(role = Role.Button) { open = true }.heightIn(min = 48.dp).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.ViewAgenda, null, tint = colors.primary, modifier = Modifier.size(18.dp))
        BoxWithConstraints(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            val selected = panel.selected
            val hint = if (panel.pending) colors.primary else colors.onSurfaceVariant
            val gap = with(LocalDensity.current) { 12.dp.roundToPx() }
            val roomForBoth = selected.isNotBlank() &&
                measurer.measure(data.title, fonts.titleSmall, maxLines = 1).size.width + gap +
                    measurer.measure(selected, fonts.bodySmall, maxLines = 1).size.width <= constraints.maxWidth
            if (roomForBoth) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(data.title, Modifier.weight(1f), style = fonts.titleSmall)
                Text(selected, color = hint, style = fonts.bodySmall)
            } else {
                // On a small screen keep the actual choice readable. Opening the panel reveals its title.
                Text(selected.ifBlank { data.title }, Modifier.semantics {
                    if (selected.isNotBlank()) contentDescription = "${data.title}, $selected"
                }, style = fonts.titleSmall, color = if (selected.isBlank()) colors.onSurface else hint,
                    overflow = TextOverflow.Ellipsis, maxLines = 1)
            }
        }
        Icon(Icons.Rounded.ExpandLess, "Open panel")
    }
    if (open) Sheet("Conversation panel", { open = false }) { ActivePanel(w, inline = true) }
}

/** Always uses conversation state. Re-opening the same chat never simulates a selection. */
@Composable
fun ActivePanel(w: Workspace, inline: Boolean = false) {
    val state = w.chat?.panel ?: return
    val data = remember(state.card) { state.data } ?: return
    if (w.chat?.archived == true) {
        // The saved selection remains intact while browsing an archived chat.
        PanelView(data, Modifier.padding(16.dp), selected = state.selected)
        return
    }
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
                selected = state.selected, pending = state.pending, onChoice = { label, include ->
                    if (w.chat?.panel?.card == state.card) w.panel { it?.pick(label, include) }
                })
        }
    }
}

@Composable
internal fun PanelView(data: PanelData, modifier: Modifier = Modifier, title: Boolean = true,
                       selected: String = "", pending: Boolean = false,
                       onChoice: ((String, Boolean) -> Unit)? = null) {
    var local by remember(data, selected) { mutableStateOf(selected) }
    val choice = if (onChoice != null) selected else local
    val picked = data.choices.find { it.label == choice }
    val current = picked
        ?: data.choices.find { it.label == data.highlight } ?: data.choices.firstOrNull()
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (title) Text(data.title, style = fonts.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
        Markdown(data.markdown)
        if (current != null) {
            // A model's highlight is a preview, never a checked radio button.
            PanelChoices(data.choices, picked) { label ->
                if (onChoice != null) onChoice(label, true) else local = label
            }
            AnimatedContent(current, label = "Selected details") { item ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(if (picked == null) "Preview · ${item.label}" else item.label,
                        style = fonts.labelLarge, color = colors.onSurfaceVariant)
                    if (item.value.isNotBlank()) Text(item.value, style = fonts.headlineMedium, color = colors.primary)
                    if (item.detail.isNotBlank()) Text(item.detail, style = fonts.bodyMedium)
                }
            }
        }
        val max = data.bars.maxOfOrNull { it.value } ?: 0.0
        data.bars.forEach { bar ->
            val value = BigDecimal.valueOf(bar.value).stripTrailingZeros().toPlainString() + " " + bar.unit
            val active = bar.label == picked?.label
            Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(bar.label, Modifier.weight(1f), style = fonts.bodyMedium)
                    Text(value, Modifier.weight(1f), style = fonts.bodyMedium, textAlign = androidx.compose.ui.text.style.TextAlign.End,
                        color = if (active) colors.primary else colors.onSurfaceVariant)
                }
                Spacer(Modifier.height(6.dp))
                Box(Modifier.fillMaxWidth().height(7.dp).background(colors.surfaceContainerHighest, CircleShape)) {
                    if (max > 0) Box(Modifier.fillMaxWidth((bar.value / max).toFloat()).fillMaxHeight()
                        .background(if (active || picked == null) colors.primary else colors.onSurfaceVariant, CircleShape))
                }
            }
        }
        if (current != null) {
            if (onChoice == null || picked == null) {
                Text(if (onChoice == null) "Preview only · Choices stay here" else "Tap a choice to include it with your next message.",
                    style = fonts.bodySmall, color = colors.onSurfaceVariant)
            } else {
                // A selected radio button can lose its click action in Android accessibility.
                // Reuse or withhold the selection without switching to a different option.
                Row(Modifier.fillMaxWidth().clip(smallRound)
                    .toggleable(pending, role = Role.Checkbox, onValueChange = { onChoice(picked.label, it) })
                    .heightIn(min = 48.dp).padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Checkbox(checked = pending, onCheckedChange = null)
                    Text("Include this choice with my next message", style = fonts.bodyMedium)
                }
            }
        }
    }
}

/** Use a compact segment for short names. Never truncate the distinction between two options. */
@Composable
private fun PanelChoices(options: List<Option>, selected: Option?, choose: (String) -> Unit) {
    val measurer = rememberTextMeasurer()
    val style = fonts.titleSmall
    BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup()
        .background(colors.surfaceContainerLow, smallRound).padding(4.dp)) {
        val singleLine = options.size in 2..4 && options.none { '\n' in it.label || '\r' in it.label }
        val widths = if (singleLine) with(LocalDensity.current) {
            val minimum = 48.dp.roundToPx() + 1
            val inset = 18.dp.roundToPx()
            options.map { maxOf(minimum, measurer.measure(it.label, style, maxLines = 1).size.width + inset) }
        } else emptyList()
        val space = constraints.maxWidth - widths.sum()
        // Keep equal segments when possible. Otherwise give each label its
        // measured width before distributing the spare room evenly.
        val equal = widths.isNotEmpty() && widths.max() <= constraints.maxWidth / options.size
        fun Modifier.select(option: Option) = selectable(
            selected = selected == option, role = Role.RadioButton, onClick = { choose(option.label) })
        if (widths.isNotEmpty() && space >= 0) Row(Modifier.fillMaxWidth()) {
            options.forEachIndexed { index, option ->
                val active = option == selected
                val weight = if (equal) 1f else widths[index] + space.toFloat() / options.size
                Box(Modifier.weight(weight).clip(smallRound)
                    .background(if (active) colors.primary else colors.surfaceContainerLow)
                    .select(option).heightIn(min = 48.dp).padding(8.dp), contentAlignment = Alignment.Center) {
                    Text(option.label, style = style, textAlign = TextAlign.Center,
                        color = if (active) colors.onPrimary else colors.onSurface)
                }
            }
        } else Column {
            options.forEach { option ->
                val active = option == selected
                Row(Modifier.fillMaxWidth().select(option).heightIn(min = 48.dp)
                    .padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(active, onClick = null)
                    Spacer(Modifier.width(12.dp))
                    Text(option.label, style = fonts.bodyLarge, color = if (active) colors.primary else colors.onSurface)
                }
            }
        }
    }
}
