package dev.nostos.voice

import kotlin.math.abs

/**
 * For the optional short-request mode. Prefer sentence boundaries and divide
 * long lists by the number of pauses. Never split a word, decimal or grapheme
 * just to meet a target, and never discard the rest of the reply.
 */
internal object SpeechParts {
    private const val TARGET = 140
    private const val PAUSES = 10
    private val gaps = Regex("""\s+|(?<=[。！？、，；])""")

    fun split(text: String): List<String> {
        var parts = listOf(text.trim())
        // Three rounds of bisection put a hard upper bound of eight on requests.
        repeat(3) {
            val divided = parts.flatMap(::divide)
            if (divided.size == parts.size) return parts
            parts = divided
        }
        return parts
    }

    private fun divide(text: String): List<String> {
        val points = gaps.findAll(text).map { it.range.first }.filter { it in 1 until text.length }.toList()
        val pauses = points.filter { text[it - 1] in ",.:;!?…、，。！？；،؛؟" || text[it] == '\n' }
        val middle = text.length / 2
        val cut = when {
            pauses.size >= PAUSES -> pauses[pauses.size / 2]
            text.length <= TARGET -> null
            else -> {
                val nearby = pauses.filter { abs(it - middle) <= middle / 2 }
                nearby.ifEmpty { points }.minByOrNull { abs(it - middle) }
            }
        } ?: return listOf(text)
        return listOf(text.take(cut).trimEnd(), text.drop(cut).trimStart())
    }
}
