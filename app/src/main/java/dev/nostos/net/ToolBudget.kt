package dev.nostos.net

import dev.nostos.core.Ability
import dev.nostos.tools.DeviceMcp

/**
 * Bound work per user turn. Only public research can continue past four rounds.
 * A final generation may explain the available evidence but cannot dispatch a tool.
 */
internal class ToolBudget {
    private var research = true
    private var calls = 0
    var rounds = 0
        private set
    val finished get() = calls >= 8 || rounds >= if (research) 6 else 4
    private val webOnly get() = rounds >= 4
    val lastResearchRound get() = research && !finished && (rounds == 5 || calls == 7)
    val summarizeResearch get() = research && finished

    fun available(specs: List<FunctionSpec>) = when {
        finished -> emptyList()
        webOnly -> specs.filter { it.name in reading }
        else -> specs
    }

    fun accept(names: List<String>) {
        val reads = names.all { it in reading }
        requireSafe(names.isNotEmpty() && !finished && calls + names.size <= 8 && (!webOnly || reads),
            "Tool loop stopped at the safety limit.")
        research = research && reads
        calls += names.size
        rounds++
    }

    companion object {
        private val reading = setOf(Ability.Web.tool, DeviceMcp.READ, DeviceMcp.SEARCH, DeviceMcp.WIKI)
    }
}
