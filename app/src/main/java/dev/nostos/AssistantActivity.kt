package dev.nostos

import android.app.KeyguardManager
import android.app.role.RoleManager
import android.content.Intent
import android.os.Bundle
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
        setContent {
            NostosTheme(state.prefs, overlay = true) {
                LaunchedEffect(state.ready) {
                    if (state.ready && state.startupError.isEmpty()) state.beginAssistant(fromShortcut)
                }
                BackHandler { close(false) }
                AssistantOverlay(state, onClose = { close(false) }, expand = { settings -> state.expandAssistant { close(true, settings) } })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(Intent(Intent.ACTION_ASSIST))
    }
    override fun onPause() {
        if (state.inAssistant) state.pauseAudio()
        super.onPause()
    }
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !closed && !state.pickingAssistantFile) close(false)
    }
    private fun close(full: Boolean, setupVoice: Boolean = false) {
        if (closed) return
        closed = true
        state.closeAssistant(full)
        if (full) {
            if (setupVoice && state.voice.failure != null) state.checkFailure()
            else if (setupVoice) state.navigate(Page.VoiceSetup)
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        finish()
    }
}
