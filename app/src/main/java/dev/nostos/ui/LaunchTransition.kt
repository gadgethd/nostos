package dev.nostos.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.os.PowerManager
import android.view.animation.PathInterpolator
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Rect
import kotlin.math.min

internal val LocalLaunchTransition = staticCompositionLocalOf<LaunchTransition?> { null }

/** The system draws a still of Beacon. Move that same frame to the first real Beacon, if visible. */
internal class LaunchTransition(activity: Activity) {
    var destination: Rect? = null

    init {
        activity.splashScreen.setOnExitAnimationListener { splash ->
            if (!ValueAnimator.areAnimatorsEnabled() || activity.isFinishing ||
                activity.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true) {
                splash.remove()
                return@setOnExitAnimationListener
            }
            val art = splash.iconView
            val target = destination
            if (art == null || art.width == 0 || target == null || target.isEmpty) {
                splash.animate().alpha(0f).setDuration(140).withEndAction { splash.remove() }.start()
                return@setOnExitAnimationListener
            }
            val origin = IntArray(2).also(art::getLocationInWindow)
            val dx = target.center.x - origin[0] - art.width / 2f
            val dy = target.center.y - origin[1] - art.height / 2f
            val scale = (target.minDimension / (min(art.width, art.height) * 80f / 108f)).coerceIn(.18f, 1.6f)
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 340L
                interpolator = PathInterpolator(.22f, .04f, .17f, 1f)
                addUpdateListener {
                    val progress = it.animatedValue as Float
                    art.translationX = dx * progress
                    art.translationY = dy * progress
                    art.scaleX = 1f + (scale - 1f) * progress
                    art.scaleY = art.scaleX
                    splash.alpha = ((1f - progress) / .22f).coerceIn(0f, 1f)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) { splash.remove() }
                })
                start()
            }
        }
    }
}
