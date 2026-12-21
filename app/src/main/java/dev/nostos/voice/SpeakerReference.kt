package dev.nostos.voice

/**
 * A second check for direct speaker leakage after Android's acoustic echo canceller.
 * Keep half a second of downsampled output, including the track's write-ahead buffer.
 * Compare only with audio the device has played. Never retain microphone frames.
 */
internal class SpeakerReference {
    private companion object {
        const val PER_MS = 6 // 6 kHz mono
        const val WINDOW = FRAME_MS * PER_MS
        const val CAPACITY = 500 * PER_MS
        const val DELAY = 260 * PER_MS
        const val MIN_CORRELATION = .92
    }

    // Mirror the ring so every comparison, including a wrap, reads a contiguous slice.
    private val samples = FloatArray(CAPACITY * 2)
    private var written = 0
    private var phase = 0
    private var total = 0
    private var count = 0

    private fun sample(bytes: ByteArray, index: Int): Int =
        (bytes[index].toInt() and 255) or (bytes[index + 1].toInt() shl 8)

    @Synchronized fun append(format: Pcm, bytes: ByteArray, offset: Int, length: Int) {
        for (i in offset until offset + length step format.frameBytes) {
            total += if (format.channels == 1) sample(bytes, i)
                else (sample(bytes, i) + sample(bytes, i + 2)) / 2
            count++
            phase += PER_MS * 1000
            if (phase >= format.rate) {
                val index = written++ % CAPACITY
                samples[index] = total.toFloat() / count
                samples[index + CAPACITY] = samples[index]
                phase -= format.rate
                total = 0
                count = 0
            }
        }
    }

    fun matches(frame: ByteArray, playedMs: Int): Boolean {
        if (frame.size != FRAME_SIZE || playedMs < FRAME_MS) return false
        val input = FloatArray(WINDOW)
        var sum = 0f
        for (i in input.indices) {
            val j = i * 8 // Four 24 kHz mono samples.
            input[i] = (sample(frame, j) + sample(frame, j + 2) + sample(frame, j + 4) + sample(frame, j + 6)) / 4f
            sum += input[i]
        }
        val mean = sum / WINDOW
        var power = 0.0
        for (i in input.indices) {
            input[i] -= mean
            power += input[i] * input[i]
        }
        if (power < WINDOW * 32 * 32) return false
        return correlated(input, playedMs, power)
    }

    // Normalized correlation handles attenuation and either polarity. A mixture with
    // distinct speech should continue to the normal voice detector.
    @Synchronized private fun correlated(input: FloatArray, playedMs: Int, power: Double): Boolean {
        val newest = minOf(written, playedMs * PER_MS) - WINDOW
        val oldest = maxOf(0, written - CAPACITY, newest - DELAY)
        if (newest < oldest) return false
        val start = oldest % CAPACITY
        var sum = 0.0
        var squares = 0.0
        for (i in start until start + WINDOW) {
            sum += samples[i]
            squares += samples[i] * samples[i]
        }
        val target = power * MIN_CORRELATION * MIN_CORRELATION
        for (i in start..start + (newest - oldest)) {
            val referencePower = squares - sum * sum / WINDOW
            if (referencePower >= power * .25) {
                var dot = 0.0
                for (j in input.indices) dot += input[j] * samples[i + j]
                if (dot * dot >= target * referencePower) return true
            }
            val entering = samples[i + WINDOW]
            val leaving = samples[i]
            sum += entering - leaving
            squares += entering * entering - leaving * leaving
        }
        return false
    }
}
