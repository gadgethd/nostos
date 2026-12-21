package dev.nostos

import dev.nostos.voice.*
import kotlin.math.PI
import kotlin.math.sin
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class SpeakerReferenceTest {
    private fun signal(t: Double) = 9_000 * sin(2 * PI * (230 * t + 230 * t * t)) +
        3_500 * sin(2 * PI * (800 * t + 295 * t * t)) + 2_000 * sin(2 * PI * 195 * t)

    private fun frame(ms: Int, gain: Double, extra: (Double) -> Double = { 0.0 }) = Buffer().apply {
        repeat(FRAME_SIZE / 2) {
            val t = ms / 1000.0 + it.toDouble() / RATE
            writeShortLe((signal(t) * gain + extra(t)).toInt())
        }
    }.readByteArray()

    private fun reference(format: Pcm): SpeakerReference {
        val data = Buffer().apply {
            repeat(format.rate * 2) {
                val sample = signal(it.toDouble() / format.rate)
                writeShortLe(sample.toInt())
                if (format.channels == 2) writeShortLe((sample * .48).toInt())
            }
        }.readByteArray()
        // Unaligned with both the 6 kHz reference and 20 ms input windows.
        val fragment = 151 * format.frameBytes
        return SpeakerReference().apply {
            for (i in data.indices step fragment) append(format, data, i, minOf(data.size - i, fragment))
        }
    }

    @Test fun recognizesAttenuatedDelayedOutputAcrossRatesAndRingWraps() {
        for (rate in listOf(8_000, 16_000, 22_050, 24_000, 44_100, 48_000)) {
            for (channels in 1..2) {
                val format = Pcm(rate, channels)
                val speaker = reference(format)
                assertTrue(format.toString(), speaker.matches(frame(1653, .23) { 27.0 }, 1910))
                assertTrue(format.toString(), speaker.matches(frame(1837, -.32), 1910))
                assertTrue(format.toString(), speaker.matches(frame(1980, .27), 2000))
            }
        }
    }

    @Test fun silenceUnplayedAudioStaleEchoAndMixedSpeechRemainAvailable() {
        val speaker = reference(Pcm())
        assertFalse(speaker.matches(ByteArray(FRAME_SIZE), 1900))
        assertFalse(speaker.matches(ByteArray(FRAME_SIZE) { 61 }, 1900))
        assertFalse(speaker.matches(frame(1930, .4), 1710))
        assertFalse(speaker.matches(frame(1653, .4), 2000))
        assertFalse(speaker.matches(frame(1690, .4), 0))
        assertFalse(speaker.matches(frame(1690, .4), 1200))
        for (i in 0..10) {
            val mixed = frame(1610 + i * 20, .16) { 5_000 * sin(2 * PI * 431 * it) }
            assertFalse(speaker.matches(mixed, 1880))
        }
    }
}
