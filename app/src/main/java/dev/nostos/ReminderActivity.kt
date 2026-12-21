package dev.nostos

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nostos.core.Preferences
import dev.nostos.data.*
import dev.nostos.net.failure
import dev.nostos.ui.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.*

/** Private notification destination. Does not start a chat or change the active profile. */
class ReminderActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        val id = intent.getIntExtra("item", 0)
        if (id <= 0) { finish(); return }
        setContent {
            var prefs by remember { mutableStateOf(Preferences()) }
            var item by remember { mutableStateOf<Reminder?>(null) }
            var error by remember { mutableStateOf("") }
            var busy by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            LaunchedEffect(id) {
                try {
                    val result = withContext(Dispatchers.IO) {
                        History(applicationContext).use { it.preferences() to Reminders(applicationContext, it).active(id) }
                    }
                    prefs = result.first
                    item = result.second
                    if (item == null) error = "This reminder is no longer active."
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = failure(e) }
            }
            fun respond(task: Reminder, snooze: Boolean) {
                if (busy) return
                busy = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            History(applicationContext).use { Reminders(applicationContext, it).respond(task, snooze) }
                        }
                        finish()
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = failure(e); busy = false }
                }
            }
            NostosTheme(prefs) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.safeDrawingPadding().padding(24.dp), contentAlignment = Alignment.Center) {
                        Column(Modifier.widthIn(max = 420.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Icon(Icons.Rounded.Notifications, null, Modifier.size(40.dp), tint = colors.primary)
                            item?.let { task ->
                                val due = Instant.ofEpochMilli(task.due).atZone(ZoneId.systemDefault())
                                Caption("Reminder · " + due.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)))
                                Text(task.text, style = fonts.headlineSmall)
                                Primary("Mark as done", Icons.Rounded.Check, !busy) { respond(task, false) }
                                Secondary("Snooze for 10 minutes", !busy) { respond(task, true) }
                            }
                            if (error.isNotEmpty()) Hint(error, error = true)
                            else if (item == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                            TextButton({ finish() }, enabled = !busy, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                                Text("Close")
                            }
                        }
                    }
                }
            }
        }
    }
}
