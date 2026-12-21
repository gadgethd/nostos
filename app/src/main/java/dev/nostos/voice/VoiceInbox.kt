package dev.nostos.voice

import dev.nostos.net.Problem
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.Channel

/** Bounds both the number of socket callbacks waiting for playback and their payloads.
 * An overflow ends the turn. A partial queue must never be interpreted as a complete reply. */
internal class VoiceInbox<T : Any>(
    private val maxBytes: Long,
    private val overflow: String,
    private val bytes: (T) -> Long,
) {
    private val events = Channel<T>(256)
    private val queued = AtomicLong()
    @Volatile private var exceeded = false

    fun offer(event: T): Boolean {
        val size = bytes(event)
        if (queued.addAndGet(size) <= maxBytes && events.trySend(event).isSuccess) return true
        queued.addAndGet(-size)
        exceeded = true
        close(Problem(overflow))
        return false
    }

    suspend fun receive(): T {
        val event = events.receive()
        queued.addAndGet(-bytes(event))
        if (exceeded) throw Problem(overflow)
        return event
    }

    fun close(cause: Throwable) { events.close(cause) }
    fun cancel() = events.cancel()
}
