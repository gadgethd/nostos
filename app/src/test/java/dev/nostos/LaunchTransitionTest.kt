package dev.nostos

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import dev.nostos.ui.launchFrame
import org.junit.Assert.*
import org.junit.Test

class LaunchTransitionTest {
    @Test fun theFirstFrameMatchesTheAndroidIconAndLandsOnTheActualBeacon() {
        for (density in listOf(1f, 1.4625f, 2.2f, 3f)) {
            val center = Offset(196f, 438f) * density
            val target = Rect(Offset(194f, 190f) * density, 65f * density)
            val start = launchFrame(center, density, target, 0f)
            assertEquals(center.x, start.artwork.center.x, .01f)
            assertEquals(center.y, start.artwork.center.y, .01f)
            assertEquals(288f * density, start.artwork.width, .01f)
            assertEquals(1f, start.opacity, 0f)
            assertEquals(start, launchFrame(center, density, target, .1f))
            val moving = launchFrame(center, density, target, .36f)
            assertTrue(moving.artwork.center.y < center.y && moving.artwork.center.y > target.center.y)
            assertEquals(1f, moving.opacity, 0f)
            val end = launchFrame(center, density, target, 1f)
            assertEquals(target.center.x, end.artwork.center.x, .01f)
            assertEquals(target.center.y, end.artwork.center.y, .01f)
            assertEquals(target.width, end.artwork.width * 80f / 108f, .01f)
            assertEquals(0f, end.opacity, 0f)
        }
    }

    @Test fun theOrbSettlesBeforeTheScreenIsRevealedAndNeverComesBack() {
        val center = Offset(432f, 964f)
        for (target in listOf(Rect(122f, 68f, 228f, 174f), Rect(236f, 692f, 628f, 1084f))) {
            var opacity = 1f
            var distance = (center - target.center).getDistance()
            for (step in 0..120) {
                val frame = launchFrame(center, 2.2f, target, step / 120f)
                val remaining = (frame.artwork.center - target.center).getDistance()
                assertTrue(frame.opacity in 0f..opacity)
                assertTrue(remaining <= distance + .01f)
                if (frame.opacity < 1f) assertEquals(0f, remaining, .01f)
                distance = remaining
                opacity = frame.opacity
            }
        }
    }
}
