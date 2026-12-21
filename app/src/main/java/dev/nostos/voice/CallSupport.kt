package dev.nostos.voice

import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.tools.Approval
import dev.nostos.tools.DeviceMcp
import java.util.Locale
import kotlin.math.sqrt

/** The voice hint belongs only to the outgoing call. Leave the stored chat and its text turns alone. */
internal fun Chat.forVoiceRequest(settings: VoiceSettings): Chat {
    if (!settings.briefReplies || controls.instructions.isNotBlank() || controls.schema.isNotBlank()) return this
    return copy(controls = controls.copy(instructions =
        "You are in a voice conversation. Answer naturally in the user's language. " +
            "For simple questions, use one short sentence or just the requested word or number. " +
            "Give more detail when asked or needed. Avoid Markdown in spoken replies."
    ))
}

/** Bound to one rejected HTTP speech request, never the chat or its actions. */
data class SpeechRetry(val message: String, val scope: String, val requests: Int)

internal fun Profile.speechRetry(settings: VoiceSettings, answer: Message?, status: Int?): SpeechRetry? {
    if (answer == null || (status != 413 && status != 500) || settings.streamSpeech) return null
    val scope = speechScope(settings)
    if (scope.isEmpty() || scope == settings.splitSpeechScope) return null
    val parts = SpeechParts.split(speakable(answer.text))
    return if (parts.size > 1) SpeechRetry(answer.id, scope, parts.size) else null
}

/** Only created for an otherwise valid session.updated that omitted the requested setting. */
data class ContextReview(val chatId: String, val scope: String)

data class CallFailure(
    val stage: String, val status: Int?, val explanation: String, val service: Service?,
    val speechRetry: SpeechRetry? = null, val contextReview: ContextReview? = null,
) {
    val title get() = when {
        contextReview != null -> "Check the context limit"
        stage == MIC_ACCESS -> "Microphone unavailable"
        status == 403 -> "$stage refused"
        else -> "$stage failed"
    }
    // A separate status line stays visible while technical details are collapsed.
    val guidance get() = when (status) {
        null -> explanation
        403 -> "Check that this server allows the selected model and route."
        else -> explanation.replace(" (HTTP $status)", "").replace(" ($status)", "")
    }
}

/** Receive only complete assistant output buffers, never input/approval capture. */
class ReplyAudio {
    private val chunks = mutableListOf<ByteArray>()
    private var format: Pcm? = null
    private var closed = false
    private var size = 0L

    @Synchronized fun append(pcm: Pcm, bytes: ByteArray) {
        if (closed) return
        requireSafe(format == null || format == pcm, "Speech format changed during playback.")
        format = pcm
        size += bytes.size
        requireSafe(size <= 18_000_000 && chunks.size < 65_536, "Audio exceeded the playback limit.")
        chunks.add(bytes)
    }

    @Synchronized fun finish(block: (Pcm, List<ByteArray>) -> Unit) {
        if (closed) return
        closed = true
        format?.let { block(it, chunks.toList()) }
        chunks.clear()
    }
}

/** Small RMS windows keyed to rendered frames. Network bursts do not move the Beacon. */
internal class PlaybackEnergy {
    private data class Window(val end: Long, val level: Float)
    private val windows = ArrayDeque<Window>()
    private var frames = 0L
    private var drained = 0L
    private var samples = 0
    private var squares = 0L

    private fun level() = if (samples == 0) 0f else
        (sqrt(squares.toDouble() / samples) / 5500).toFloat().coerceIn(0f, 1f)

    @Synchronized fun append(pcm: Pcm, bytes: ByteArray) {
        // Keep each 25 ms window intact across arbitrary network packet boundaries.
        val window = (pcm.rate / 40) * pcm.channels
        for (i in 0 until bytes.size - 1 step 2) {
            val sample = (bytes[i].toInt() and 255) or (bytes[i + 1].toInt() shl 8)
            squares += sample.toLong() * sample
            if (++samples == window) {
                windows.addLast(Window(frames + (i + 2) / pcm.frameBytes, level()))
                samples = 0
                squares = 0L
            }
        }
        frames += bytes.size / pcm.frameBytes
    }
    @Synchronized fun at(frame: Long): Float {
        if (frame <= drained) return 0f
        // The head can rest here for seconds while another speech segment loads.
        // Never hold the last syllable, or light up again before playback resumes.
        if (frame >= frames) {
            drained = frames
            windows.clear()
            samples = 0
            squares = 0L
            return 0f
        }
        while (windows.isNotEmpty() && windows.first().end < frame) windows.removeFirst()
        return windows.firstOrNull()?.level ?: level()
    }
}

fun spokenDecision(text: String): Boolean? {
    val words = text.trim().lowercase(Locale.ROOT)
    // Recognizers can punctuate polite answers. Keep questions, ellipses and
    // unfinished sentences out of the exact allowlist.
    val phrase = when (words.lastOrNull()) {
        '.', '!' -> words.dropLast(1).trimEnd()
        else -> words
    }
    return when (phrase) {
        "yes", "yes please", "yes, please", "allow once" -> true
        "no", "no thanks", "no, thanks", "deny", "cancel" -> false
        else -> null
    }
}

internal fun Approval.prompt(): String {
    // Do not forward arbitrary tool arguments, a private URL or retrieved text to speech.
    val action = review?.spoken ?: when (card.name) {
        "calculator" -> return "Calculate what's shown? Yes or no?"
        DeviceMcp.TIME -> "check the time on this phone"
        DeviceMcp.READ -> "read the web page shown"
        DeviceMcp.WIKI -> "look up the Wikipedia article shown"
        DeviceMcp.SEARCH -> "search this chat's saved pages"
        else -> "run the external tool shown on screen"
    }
    return "May I $action? Say yes or no, or choose on screen."
}
