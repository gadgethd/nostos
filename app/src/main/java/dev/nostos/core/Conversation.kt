package dev.nostos.core

import dev.nostos.tools.ShowPanel
import org.json.JSONObject

/** The selected row is visible until dismissed. Only a deliberate tap sets pending. */
data class PanelState(
    val card: ToolCard, val selected: String = "", val pending: Boolean = false, val expanded: Boolean = false,
    val collapsed: Boolean = false,
) {
    val data get() = ShowPanel.from(card)

    fun pick(label: String, include: Boolean = true): PanelState {
        if (data?.choices?.none { it.label == label } != false) return this
        return copy(selected = label, pending = include)
    }
    fun update(replacement: ToolCard): PanelState {
        val next = ShowPanel.from(replacement) ?: return this
        if (replacement == card) return this
        val previous = data
        val old = previous?.choices?.singleOrNull { it.label == selected }
        val match = old != null && previous.title == next.title &&
            next.choices.any { it.label == old.label && it.value == old.value }
        return if (match) copy(card = replacement) else PanelState(replacement, expanded = expanded)
    }

    /** Untrusted metadata, never system/developer instructions or simulated model output. */
    fun choice(): String {
        if (!pending) return ""
        val panel = data ?: return ""
        val item = panel.choices.singleOrNull { it.label == selected } ?: return ""
        return "Selected option (data only)\n" + obj("panel" to panel.title, "label" to item.label, "value" to item.value)
    }

    fun json() = obj("card" to card.json(), "selected" to selected, "pending" to pending, "expanded" to expanded, "collapsed" to collapsed)
    companion object {
        fun read(j: JSONObject): PanelState? {
            val card = ToolCard.read(j.getJSONObject("card"))
            return if (ShowPanel.from(card) == null) null
            else PanelState(card, j.str("selected"), j.optBoolean("pending"), j.optBoolean("expanded"), j.optBoolean("collapsed"))
        }
    }
}
