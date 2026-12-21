package dev.nostos

import dev.nostos.data.Recording
import dev.nostos.data.recordingsToRemove
import dev.nostos.voice.Pcm
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioBudgetTest {
    private fun clip(id: Int, bytes: Long) = Recording("clip-$id", 100, Pcm(), bytes, 0, false)

    @Test fun anExactFitKeepsEveryClipAndRemovalTakesOnlyTheNecessaryPrefix() {
        val archive = listOf(clip(1, 200), clip(2, 800), clip(3, 400))
        for (limit in 0L..1_402L step 2) {
            val expected = when {
                limit >= 1_400 -> 0
                limit >= 1_200 -> 1
                limit >= 400 -> 2
                else -> 3
            }
            assertEquals("limit $limit", archive.take(expected), recordingsToRemove(archive, limit))
        }
    }

    @Test fun largeArchivesUseByteCountsBeyondTheRangeOfAnInteger() {
        val archive = List(256) { clip(it, 16_777_216L) }
        assertEquals(archive.take(128), recordingsToRemove(archive, 2_147_483_648L))
        assertEquals(emptyList<Recording>(), recordingsToRemove(archive, 8_589_934_592L))
        assertEquals(archive, recordingsToRemove(archive, 0))
    }
}
