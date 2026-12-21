package dev.nostos

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.nostos.ui.Beacon
import dev.nostos.voice.Phase
import dev.nostos.voice.VoiceUi
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

class BeaconTest {
    @get:Rule val ui = createComposeRule()

    // Compare broad changes in the rendered symbol, allowing for density and GPU antialiasing.
    private fun frame(): List<Color> {
        val pixels = ui.onNodeWithTag("Beacon").captureToImage().toPixelMap()
        return List(64 * 64) { i ->
            pixels[(2 * (i % 64) + 1) * pixels.width / 128, (2 * (i / 64) + 1) * pixels.height / 128]
        }
    }

    @Test fun reducedMotionKeepsTheAmberCoreAndStrandsAndStillDistinguishesCallStates() {
        val diameter = mutableStateOf(214.dp)
        val listening = VoiceUi(active = true, phase = Phase.Listening, hasMic = true)
        val voice = mutableStateOf(listening)
        ui.setContent {
            Beacon(Modifier.testTag("Beacon").size(diameter.value).background(Color.Black), voice.value, live = false)
        }
        fun checkSymbol(frame: List<Color>) {
            val core = frame[32 * 64 + 32]
            assertTrue(core.red > .8f && core.green > .45f && core.red > core.blue)
            assertTrue(frame.first().red < .05f)
            val strands = frame.indices.count { i ->
                val x = i % 64 - 32
                val y = i / 64 - 32
                x * x + y * y in 210..650 && frame[i].red > .55f && frame[i].green > frame[i].blue
            }
            assertTrue("The outer copper strands are missing", strands > 120)
        }
        val large = frame()
        checkSymbol(large)
        ui.runOnIdle { voice.value = listening.copy(level = 1f) }
        val loud = frame()
        assertTrue(large.indices.count { abs(large[it].red - loud[it].red) > .1f } < 20)
        ui.runOnIdle { voice.value = VoiceUi(active = true, phase = Phase.Thinking) }
        val thinking = frame()
        assertTrue(large.indices.count { abs(large[it].red - thinking[it].red) > .15f } > 240)
        ui.runOnIdle {
            voice.value = listening
            diameter.value = 76.dp
        }
        checkSymbol(frame())
    }
}
