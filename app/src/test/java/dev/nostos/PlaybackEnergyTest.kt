package dev.nostos

import dev.nostos.voice.Pcm
import dev.nostos.voice.PlaybackEnergy
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackEnergyTest {
    @Test fun pauseAtEndOfReceivedAudioIsSilentUntilPlaybackAdvances() {
        val meter = PlaybackEnergy()
        val pcm = Pcm(24_000)
        val burst = Buffer().apply { repeat(1200) { writeShortLe(4200) } }.readByteArray()
        meter.append(pcm, burst)
        assertEquals(0f, meter.at(0L))
        assertTrue(meter.at(730L) > .5f)
        repeat(5) { assertEquals(0f, meter.at(1200L)) }
        meter.append(pcm, burst)
        assertEquals(0f, meter.at(1200L))
        assertTrue(meter.at(1500L) > .5f)
        assertEquals(0f, meter.at(2400L))
    }

    @Test fun energyTracksTheSameSamplesForTinyAndLargeNetworkPackets() {
        for (rate in listOf(8_000, 22_050, 44_100, 48_000)) for (channels in 1..2) {
            val pcm = Pcm(rate, channels)
            val data = Buffer().apply {
                repeat(rate / 4) { frame ->
                    repeat(channels) { writeShortLe(if (frame % 4 == 0) 4700 else 1300) }
                }
            }.readByteArray()
            val whole = PlaybackEnergy()
            val small = PlaybackEnergy()
            whole.append(pcm, data)
            for (i in data.indices step pcm.frameBytes) small.append(pcm, data.copyOfRange(i, i + pcm.frameBytes))
            for (frame in 1L until rate / 4 step 13L) {
                assertEquals(whole.at(frame), small.at(frame), 0.001f)
            }
        }
    }
}
