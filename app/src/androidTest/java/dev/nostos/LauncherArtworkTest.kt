package dev.nostos

import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.ui.drawLauncherBeacon
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LauncherArtworkTest {
    @Test fun iconUsesTheRestingBeaconFrameWithTransparentAdaptivePadding() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val size = 864
        val expected = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        drawLauncherBeacon(Canvas(expected))
        if (InstrumentationRegistry.getArguments().getString("exportLauncher") == "true") {
            File(context.cacheDir, "launcher_beacon.png").outputStream().use {
                check(expected.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            return
        }
        // Check the resolved activity theme too. Replacing the launcher alone
        // must not leave an older symbol or background on Android's splash.
        @Suppress("DEPRECATION")
        val main = context.packageManager.getActivityInfo(ComponentName(context, MainActivity::class.java), 0)
        val splash = context.obtainStyledAttributes(main.themeResource, intArrayOf(
            android.R.attr.windowSplashScreenBackground, android.R.attr.windowSplashScreenAnimatedIcon))
        try {
            assertEquals(context.getColor(R.color.icon_ink), splash.getColor(0, Color.TRANSPARENT))
            assertEquals(R.drawable.launcher_beacon, splash.getResourceId(1, 0))
        } finally {
            splash.recycle()
        }
        val icon = context.getDrawable(R.mipmap.ic_launcher) as AdaptiveIconDrawable
        val actual = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        icon.foreground.apply { setBounds(0, 0, size, size); draw(Canvas(actual)) }
        assertTrue(Color.red(actual.getPixel(size / 2, size / 2)) > 225)
        assertEquals(0, Color.alpha(actual.getPixel(0, 0)))
        assertEquals(0, Color.alpha(actual.getPixel(size / 10, size / 2)))
        var error = 0L
        var samples = 0L
        for (y in 0 until size step 5) for (x in 0 until size step 5) {
            val a = expected.getPixel(x, y)
            val b = actual.getPixel(x, y)
            error += kotlin.math.abs(Color.alpha(a) - Color.alpha(b))
            error += kotlin.math.abs(Color.red(a) - Color.red(b))
            error += kotlin.math.abs(Color.green(a) - Color.green(b))
            error += kotlin.math.abs(Color.blue(a) - Color.blue(b))
            samples += 4
        }
        assertTrue("Packaged artwork differs from Beacon", error < samples * 7)
    }
}
