package dev.nostos

import android.app.KeyguardManager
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
        // Ignore any originating app, URI, screen text, screenshot and assist extras.
        intent = Intent(this, AssistantActivity::class.java).setAction(Intent.ACTION_ASSIST)
        enableEdgeToEdge()
        setContent {
            NostosTheme(state.prefs, overlay = true) {
                LaunchedEffect(state.ready) {
                    if (state.ready && state.startupError.isEmpty()) state.beginAssistant()
                }
                BackHandler { close(false) }
                AssistantOverlay(state, onClose = { close(false) }, expand = { close(true, it) })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(Intent(Intent.ACTION_ASSIST))
    }
    override fun onPause() {
        if (state.inAssistant) state.endVoice()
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
            if (setupVoice) state.navigate(Page.VoiceSetup)
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        finish()
    }
}
