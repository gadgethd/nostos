package dev.nostos

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import dev.nostos.tools.DeviceMcp
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.nostos.ui.*

class MainActivity : ComponentActivity() {
    private val state get() = (application as Nostos).workspace
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Start local recovery alongside Compose startup. Draw the first real page
        // straight after Android's splash, with a bounded wait for slower storage.
        val transition = LaunchTransition(this)
        val workspace = state
        if (!workspace.ready) {
            val decor = window.decorView
            decor.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                private var until = 0L
                override fun onPreDraw(): Boolean {
                    val now = SystemClock.uptimeMillis()
                    if (until == 0L) until = now + 500
                    if (!workspace.ready && now < until) return false
                    decor.viewTreeObserver.removeOnPreDrawListener(this)
                    return true
                }
            })
        }
        enableEdgeToEdge()
        setContent {
            NostosTheme(workspace.prefs) {
                SideEffect {
                    val privacy = workspace.prefs.hidePreviews || workspace.chat?.temporary == true
                    if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(!privacy)
                    else {
                        val flag = android.view.WindowManager.LayoutParams.FLAG_SECURE
                        if (privacy) window.addFlags(flag) else window.clearFlags(flag)
                    }
                }
                CompositionLocalProvider(LocalLaunchTransition provides transition) {
                    Root(workspace)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        state.phone.resume(this)
    }

    override fun onPause() {
        state.phone.pause(this)
        if (!state.inAssistant) state.pauseAudio()
        super.onPause()
    }
    override fun onDestroy() {
        if (isFinishing && !isChangingConfigurations && !state.inAssistant) state.endTemporary()
        super.onDestroy()
    }
}

@Composable
fun NoticeHost(state: Workspace, modifier: Modifier = Modifier) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state) {
        state.notices.collect { message -> snackbar.showSnackbar(message) }
    }
    // These notices never contain actions. A Material Surface would intercept taps
    // on the message underneath it (for example, after an export or model switch).
    SnackbarHost(snackbar, modifier) {
        Text(it.visuals.message, modifier = Modifier.padding(horizontal = 16.dp, vertical = 5.dp)
            .background(colors.inverseSurface, smallRound).padding(horizontal = 18.dp, vertical = 12.dp),
            color = colors.inverseOnSurface, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Root(w: Workspace) {
    val export = rememberMarkdownExport(w)
    BackHandler(w.ready && w.page == Page.Chat && w.handlesTemporaryBack, onBack = w::leaveTemporary)
    BackHandler(w.ready && w.page != Page.Chat && w.page != Page.Welcome) { w.back() }
    Box(Modifier.fillMaxSize().background(colors.surface).safeDrawingPadding().imePadding()) {
        if (!w.ready) Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Spacer(Modifier.height(16.dp))
            Text("Opening local history…")
        }
        else if (w.startupError.isNotEmpty()) HistoryUnavailable(w, Modifier.align(Alignment.Center))
        else key(w.page) {
            when (w.page) {
                Page.Welcome -> EndpointEditor(w)
                Page.Editor -> EndpointEditor(w)
                Page.Endpoints -> Endpoints(w)
                Page.Settings -> Settings(w)
                Page.Chat -> if (!w.inAssistant) ChatScreen(w, export)
                Page.History -> HistoryScreen(w, export)
                Page.Voice -> if (!w.inAssistant) VoiceScreen(w)
                Page.VoiceSetup -> VoiceSetup(w)
                Page.Tools -> ToolSettings(w)
                Page.Assistant -> AssistantSetup(w)
            }
        }
        // Keep transient feedback out of the composer, mic, and end-call hit targets.
        if (!w.inAssistant) NoticeHost(w, when (w.page) {
            Page.Chat, Page.Voice -> Modifier.align(Alignment.TopCenter).padding(top = 68.dp)
            else -> Modifier.align(Alignment.BottomCenter)
        })
        if (!w.inAssistant) {
            AttachmentLauncher(w)
            ApprovalDialog(w)
        }
    }
}

@Composable
private fun HistoryUnavailable(w: Workspace, modifier: Modifier) {
    val context = LocalContext.current
    Column(modifier.widthIn(max = 440.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Mark(56.dp)
        Text("Can’t open local history", style = fonts.headlineSmall, textAlign = TextAlign.Center)
        Text(w.startupError, style = fonts.bodyLarge, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
        Spacer(Modifier.height(4.dp))
        Primary("Try again", click = w::retryHistory)
        Secondary("Storage settings") {
            runCatching { context.startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) }
                .onFailure { w.notify("Open Storage in Android settings.") }
        }
    }
}

@Composable
fun ApprovalDialog(w: Workspace) {
    w.confirmation?.let { prompt ->
        AlertDialog(onDismissRequest = { w.decide(false) }, title = { Text(prompt.title) },
            text = { Text(prompt.details, Modifier.verticalScroll(rememberScrollState())) },
            dismissButton = { TextButton({ w.decide(false) }) { Text("Cancel") } },
            confirmButton = { Button({ w.decide(true) }) { Text(prompt.action) } })
        return
    }
    val transcript = w.voice.reviewText
    if (transcript.isNotBlank()) {
        var text by remember(transcript) { mutableStateOf(transcript) }
        AlertDialog(
            onDismissRequest = { w.reviewTranscript(null) },
            title = { Text("Review transcript") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Microphone paused. Check the wording before sending to ${voiceDestination(w)}.",
                        style = fonts.bodyMedium)
                    Field("What you said", text, multi = true) { if (it.length <= 16_000) text = it }
                }
            },
            confirmButton = {
                Button({ w.reviewTranscript(text) }, enabled = text.isNotBlank()) { Text("Send") }
            },
            dismissButton = { TextButton({ w.reviewTranscript(null) }) { Text("Discard") } }
        )
        return
    }
    val choice = w.consent ?: return
    val request = choice.request
    val review = request.review
    val remote = request.destination
    val web = request.webHost
    val summary = remember(request) { if (remote == null) request.actionSummary() else null }
    val calculation = request.card.name == "calculator" && summary != null
    fun finish(yes: Boolean) { choice.decision.complete(yes) }
    AlertDialog(onDismissRequest = { finish(false) },
        title = { Text(review?.title ?: when {
            web != null -> "Read this web page?"
            remote != null -> "Approve external action?"
            request.card.name == DeviceMcp.TIME -> "Check local time?"
            request.card.name == DeviceMcp.SEARCH -> "Search this chat’s pages?"
            request.card.name != "calculator" -> "Allow this action?"
            else -> "Use calculator?"
        }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!calculation && review == null) Text(web ?: request.remoteName ?: request.card.name, style = fonts.titleMedium)
                if (review != null) {
                    if (review.summary.isNotBlank()) Text(review.summary, style = fonts.titleMedium)
                    Text(review.disclosure, style = fonts.bodyMedium, color = colors.onSurfaceVariant)
                } else if (web != null && remote != null) {
                    Text(remote, style = fonts.bodyMedium, fontFamily = FontFamily.Monospace)
                    Hint("This site sees your IP address, path and query. Up to three redirects on this host are allowed. Nostos sends no cookies or server keys.",
                        warning = true)
                    Text("A text excerpt and links stay in this chat. Links are never opened automatically.", style = fonts.bodyMedium)
                } else {
                    if (remote != null) Hint("This will send the arguments below to $remote. This service may change data.", warning = true)
                    Text(summary ?: request.card.arguments, style = if (calculation) fonts.headlineSmall else fonts.bodyMedium,
                        fontFamily = if (summary == null) FontFamily.Monospace else FontFamily.Default)
                }
                Text("The result goes back to ${if (w.voice.active) voiceDestination(w) else w.profile?.name.orEmpty()}.", style = fonts.bodySmall)
                if (w.voice.approval.isNotEmpty()) Text(w.voice.approval, color = colors.primary, style = fonts.titleSmall)
                if (w.voice.active) TextButton({ w.type() }) { Text("Cancel action and type") }
            }
        }, confirmButton = { Button({ finish(true) }) { Text("Allow once") } },
        dismissButton = { TextButton({ finish(false) }) { Text("Deny") } })
}

/** Local requests have already passed their typed validators. Keep external arguments verbatim. */
private fun dev.nostos.tools.Approval.actionSummary(): String? = runCatching {
    val args = org.json.JSONObject(card.arguments)
    when (card.name) {
        "calculator" -> {
            val sign = mapOf("add" to "+", "subtract" to "−", "multiply" to "×", "divide" to "÷")
                .getValue(args.getString("operation"))
            "${args.get("a")} $sign ${args.get("b")}"
        }
        DeviceMcp.TIME -> "Share the current date, time and UTC offset from this phone."
        DeviceMcp.SEARCH -> "Look for “${args.getString("query")}” in this chat’s saved excerpts."
        else -> null
    }
}.getOrNull()
