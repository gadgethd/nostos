package dev.nostos

import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.app.role.RoleManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.MotionEvent
import android.view.animation.AccelerateInterpolator
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import dev.nostos.ui.AssistantOverlay
import dev.nostos.ui.NostosTheme

/** A translucent ACTION_ASSIST activity. No draw-over-other-apps, hotword or accessibility service. */
class AssistantActivity : ComponentActivity() {
    private val state get() = (application as Nostos).workspace
    private var closed = false
    private var dismissing by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) {
            finish()
            return
        }
        // Only a fresh system shortcut for the selected assistant may open the microphone.
        val fromShortcut = savedInstanceState == null && intent.action == Intent.ACTION_ASSIST &&
            getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
        // Ignore any originating app, URI, screen text, screenshot and assist extras.
        intent = Intent(this, AssistantActivity::class.java).setAction(Intent.ACTION_ASSIST)
        enableEdgeToEdge()
        // The transparent window must not zoom like an application launched from Home.
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else noTransition()
        // Resolve warm launches before composing. During cold recovery, keep the same
        // compact layout until we know whether a setup or busy screen is actually needed.
        val prepared = state.ready
        if (prepared && state.startupError.isEmpty()) state.beginAssistant(fromShortcut)
        setContent {
            NostosTheme(state.prefs, overlay = true) {
                var starting by remember { mutableStateOf(!prepared) }
                LaunchedEffect(state.ready) {
                    if (starting && state.ready && !closed && !dismissing) {
                        if (state.startupError.isEmpty()) state.beginAssistant(fromShortcut)
                        starting = false
                    }
                }
                BackHandler { dismiss() }
                AssistantOverlay(state, onClose = ::dismiss, opening = starting, closing = dismissing,
                    expand = { settings -> state.expandAssistant { close(true, settings) } })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(Intent(Intent.ACTION_ASSIST))
    }
    override fun onResume() {
        super.onResume()
        state.phone.resume(this)
    }

    override fun onPause() {
        state.phone.pause(this)
        if (state.inAssistant) state.pauseAudio()
        super.onPause()
    }
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !closed && !state.pickingAssistantFile) close(false)
    }
    override fun dispatchTouchEvent(ev: MotionEvent) = dismissing || super.dispatchTouchEvent(ev)

    @Suppress("DEPRECATION")
    private fun noTransition() = overridePendingTransition(0, 0)

    private fun dismiss() {
        if (closed || dismissing) return
        dismissing = true
        // Stop capture immediately. Keep the existing conversation in place throughout
        // the exit so a previous chat or the setup form can never flash underneath.
        if (state.inAssistant) {
            state.pauseAudio()
            state.stop()
        }
        if (!ValueAnimator.areAnimatorsEnabled() || getSystemService(PowerManager::class.java)?.isPowerSaveMode == true) {
            close(false)
            return
        }
        val root = window.decorView
        root.animate().alpha(0f).translationY(resources.displayMetrics.density * 12f)
            .setDuration(140L).setInterpolator(AccelerateInterpolator(1.1f))
            .withEndAction {
                // Submit the fully transparent frame before the launcher's cross-task transition.
                root.postOnAnimation { close(false) }
            }.start()
    }

    private fun close(full: Boolean, setupVoice: Boolean = false) {
        if (closed) return
        closed = true
        if (!full) window.decorView.alpha = 0f
        state.closeAssistant(full)
        if (full) {
            if (setupVoice && state.voice.failure != null) state.checkFailure()
            else if (setupVoice) state.navigate(Page.VoiceSetup)
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        finish()
        if (Build.VERSION.SDK_INT < 34 && !full) noTransition()
    }
}
