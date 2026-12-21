package dev.nostos

import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.voice.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/** Exercises Android's actual playback head on a disposable emulator. No microphone is opened. */
@RunWith(AndroidJUnit4::class)
class PlaybackTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val server = deviceServer()
    private val owner = Profile(name = "Studio", model = "Orion", trusted = true, base = server.base())
    private val chat = Chat(profileId = owner.id, model = owner.model, title = "A saved reply")
    private val answer = Message(role = Role.Assistant, voice = true, text = "A saved reply.")
    private val w get() = fixture.w
    @get:Rule(order = 0) val fixture = FixtureState { db ->
        db.save(owner.withVoice(VoiceSettings(tts = owner.id, ttsModel = "Sonata")))
        db.preferences(Preferences(welcomeDone = true, selected = owner.id, lastChat = chat.id))
        db.create(chat, listOf(Message(role = Role.User, text = "Read it."), answer))
        db.audio.save(answer.id, Pcm(48_000), listOf(samples(48_000, 1800)), false, 1_048_576)
    }
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    private fun samples(rate: Int, ms: Int) = ByteArray(2 * ms * rate / 1000) { i ->
        if (i % 2 == 0) 0 else if ((i / 100) % 2 == 0) 2 else -2
    }

    @Before fun ready() {
        Assume.assumeTrue("Audio tests use a dedicated debug emulator",
            Build.HARDWARE in listOf("ranchu", "goldfish") && context.packageName.endsWith(".debug"))
        ui.waitUntil(10_000) { w.ready && w.chat?.id == chat.id }
    }
    @After fun close() {
        ui.runOnIdle { w.stopPlayback() }
        server.shutdown()
    }

    @Test fun actualFrameCountDrainsAtTheDeclaredRateIncludingVeryShortOutput() = runBlocking {
        val device = AudioDevice(context)
        try {
            for ((rate, length) in listOf(24_000 to 520, 48_000 to 520, 48_000 to 80, 24_000 to 20)) {
                val starts = AtomicInteger()
                val output = device.playback(this) { starts.incrementAndGet() }
                output.enqueue(Pcm(rate), samples(rate, length))
                withTimeout(10_000) { output.drain() }
                assertEquals(1, starts.get())
                assertEquals(length.toDouble(), output.playedMs.toDouble(), 2.0)
            }
        } finally { device.release() }
    }

    @Test fun pausedSpeechStreamGoesQuietAndResumesOnTheSameTrack() = runBlocking {
        val device = AudioDevice(context)
        try {
            val starts = AtomicInteger()
            val output = device.playback(this) { starts.incrementAndGet() }
            val pcm = Pcm(48_000)
            output.enqueue(pcm, samples(pcm.rate, 600))
            withTimeout(6_000) { while (output.playedMs < 600) delay(10) }
            assertEquals(0f, output.energy)
            delay(200)
            assertEquals(0f, output.energy)
            output.enqueue(pcm, samples(pcm.rate, 1_800))
            withTimeout(6_000) { while (output.playedMs <= 600 || output.energy == 0f) delay(10) }
            withTimeout(6_000) { output.drain() }
            assertEquals(1, starts.get())
            assertEquals(2_400.0, output.playedMs.toDouble(), 2.0)
            assertEquals(0f, output.energy)
        } finally { device.release() }
    }

    @Test fun stoppingFlushesTheTrackAndNoLateBytesCanRestartIt() = runBlocking {
        val device = AudioDevice(context)
        try {
            val starts = AtomicInteger()
            val output = device.playback(this) { starts.incrementAndGet() }
            output.enqueue(Pcm(), samples(24_000, 4_000))
            withTimeout(6_000) { while (starts.get() == 0 || output.playedMs == 0) delay(10) }
            assertTrue(output.energy > 0)
            val interrupted = output.interrupt()
            assertTrue(interrupted in 1 until 4_000)
            output.enqueue(Pcm(), samples(24_000, 500))
            delay(180)
            assertEquals(interrupted, output.interrupt())
            assertEquals(1, starts.get())
        } finally { device.release() }
    }

    @Test fun duplexComparesSyntheticLeakageWithTheActiveAndroidSpeakerOnly() = runBlocking {
        val device = AudioDevice(context)
        try {
            val output = device.playback(this, duplex = true) {}
            val copy = samples(RATE, FRAME_MS)
            assertFalse(output.isEcho(copy))
            output.enqueue(Pcm(), samples(RATE, 4000))
            withTimeout(6000) {
                while (output.playedMs < 150 || !output.isEcho(copy)) delay(10)
            }
            assertFalse(output.isEcho(ByteArray(FRAME_SIZE)))
            output.interrupt()
            assertFalse(output.isEcho(copy))
        } finally { device.release() }
    }

    @Test fun replayStopsLocallyAndRegenerationRequiresANewDecision() {
        ui.activityRule.scenario.recreate()
        ui.onNodeWithContentDescription("Replay original audio").performClick()
        ui.waitUntil(5_000) { w.playing == answer.id }
        ui.onNodeWithContentDescription("Stop playback").performClick()
        ui.waitUntil(5_000) { w.playing.isEmpty() }
        assertEquals(0, server.requestCount)
        ui.onNodeWithContentDescription("Conversations").performClick()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Privacy & data").performScrollTo().performClick()
        ui.onNodeWithText("Delete saved audio").performScrollTo().performClick()
        ui.onNodeWithText("This removes 1 assistant recording (", substring = true).assertExists()
        ui.onNodeWithText("Cancel").performClick()
        assertEquals(1, w.recordings.size)
        ui.onNode(hasText("Audio limit (MiB)") and hasSetTextAction()).performScrollTo().performTextReplacement("0")
        ui.onNodeWithText("Apply limit").performScrollTo().performClick()
        ui.onNodeWithText("Lower audio limit?").assertExists()
        ui.onNodeWithText("This removes the oldest recording (", substring = true).assertExists()
        ui.onNodeWithText("Cancel").performClick()
        assertEquals(1, w.recordings.size)
        ui.onNodeWithText("Apply limit").performScrollTo().performClick()
        ui.onNodeWithText("Apply and remove").performClick()
        ui.waitUntil(5_000) { w.recordings.isEmpty() && w.audioLimit == 0L }
        repeat(2) { ui.onNodeWithContentDescription("Back").performClick() }
        ui.onNodeWithText(answer.text).assertExists()
        ui.onNodeWithContentDescription("Regenerate speech").performClick()
        ui.onNodeWithText("Regenerate speech?").assertExists()
        ui.onNodeWithText("Cancel").performClick()
        assertEquals(0, server.requestCount)
        assertEquals(answer, fixture.db.messages(chat.id).last())
    }
}
