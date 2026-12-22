package dev.nostos.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.os.PowerManager
import android.view.animation.LinearInterpolator
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp
import androidx.core.graphics.drawable.toDrawable
import dev.nostos.R
import kotlin.math.roundToInt

internal val LocalLaunchTransition = staticCompositionLocalOf<LaunchTransition?> { null }

internal data class LaunchFrame(val artwork: Rect, val opacity: Float)

internal fun launchFrame(center: Offset, density: Float, target: Rect, progress: Float): LaunchFrame {
    // Android's unbacked splash icon is 288dp. Our adaptive artwork has 80 units
    // of Beacon inside a 108-unit canvas. Land before revealing the live strands.
    val from = Rect(center, 144f * density)
    val to = Rect(target.center, target.minDimension * 54f / 80f)
    val position = FastOutSlowInEasing.transform(((progress - .1f) / .64f).coerceIn(0f, 1f))
    return LaunchFrame(lerp(from, to, position), ((1f - progress) / .26f).coerceIn(0f, 1f))
}

internal class LaunchTransition {
    var destination: Rect? = null

    // Transferring the system splash into the activity via an exit listener can
    // expose the chat for a frame, then put the splash back. Let Android finish
    // its own window. Only a first screen with a Beacon needs a continuation.
    fun start(activity: Activity) {
        val target = destination ?: return
        if (target.isEmpty || !ValueAnimator.areAnimatorsEnabled() || activity.isFinishing ||
            activity.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true) return

        val decor = activity.window.decorView
        val center = Offset(decor.width / 2f, decor.height / 2f)
        val density = decor.resources.displayMetrics.density
        val art = activity.getDrawable(R.drawable.launcher_beacon)?.mutate() ?: return
        val ink = activity.getColor(R.color.icon_ink).toDrawable()
        ink.setBounds(0, 0, decor.width, decor.height)
        // Both drawables are in place before the app's first frame. They never
        // take focus or intercept a tap, and a restored chat adds neither one.
        fun draw(progress: Float) {
            // Edge-to-edge insets can settle between initial layout and first display.
            val actual = destination?.takeUnless { it.isEmpty } ?: target
            val frame = launchFrame(center, density, actual, progress)
            with(frame.artwork) {
                art.setBounds(left.roundToInt(), top.roundToInt(), right.roundToInt(), bottom.roundToInt())
            }
            ink.alpha = (255 * frame.opacity).roundToInt()
            art.alpha = ink.alpha
        }
        draw(0f)
        decor.overlay.add(ink)
        decor.overlay.add(art)
        val reveal = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 520L
            interpolator = LinearInterpolator()
            addUpdateListener {
                if (decor.isAttachedToWindow && !activity.isFinishing) draw(it.animatedFraction) else it.cancel()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    decor.overlay.remove(art)
                    decor.overlay.remove(ink)
                }
            })
        }
        // Keep the first frame aligned with Android's icon. A slow initial
        // composition must not consume the animation before the first draw.
        decor.postOnAnimation { reveal.start() }
    }
}
