package dev.nostos.ui

import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.nostos.*
import dev.nostos.core.*
import dev.nostos.data.KeyEdits
import dev.nostos.net.*
import kotlinx.coroutines.*

fun Check.shortResult() = when {
    passed -> "Passed"
    status == 403 -> "Refused (403)"
    status != null -> "Failed ($status)"
    else -> "Failed"
}

/** Keep each observation and HTTP code readable once, including for screen readers. */
internal fun Check.resultDetail(): String {
    val summary = shortResult()
    val observation = note.trim()
    return when {
        observation.isEmpty() || observation.equals(summary, ignoreCase = true) -> summary
        !passed && status != null && ("(HTTP $status)" in observation || "($status)" in observation) -> observation
        else -> "$summary · $observation"
    }
}

fun List<Check>.lastTest(): String {
    val last = maxOfOrNull { it.at } ?: return "Not tested"
    if (now() - last in 0..59_999) return "Last test · just now"
    val ago = DateUtils.getRelativeTimeSpanString(last, now(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE)
    return "Last test · $ago"
}

@Composable
fun StatusSummary(w: Workspace, p: Profile, onFailure: ((Service) -> Unit)? = null) {
    val checks = p.currentChecks(w.profiles)
    val enabled = p.checkRoles()
    Caption(checks.lastTest())
    if (checks.isNotEmpty()) {
        Spacer(Modifier.height(12.dp))
        HorizontalDivider(color = colors.outlineVariant)
        Spacer(Modifier.height(10.dp))
        val passed = checks.filter(Check::passed)
        if (passed.isNotEmpty()) ResultLine(true, passed.joinToString { it.service.label } + " passed")
        checks.filterNot(Check::passed).forEach { check ->
            val message = "${check.service.label} · ${check.shortResult()}"
            if (onFailure == null) ResultLine(false, message)
            else Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Check settings") { onFailure(check.service) }
                .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { ResultLine(false, message) }
                Icon(Icons.Rounded.ChevronRight, null, tint = colors.onSurfaceVariant)
            }
        }
        val remaining = enabled.filter { s -> checks.none { it.service == s } }
        if (remaining.isNotEmpty()) Caption("Not tested · " + remaining.joinToString { p.roleTitle(it) })
    } else Caption(enabled.drop(1).joinToString(" · ") { p.roleTitle(it) }.ifBlank { "Choose models to get started" })
}

@Composable
private fun ResultLine(pass: Boolean, message: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(if (pass) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline, null,
            Modifier.size(15.dp), tint = if (pass) colors.tertiary else colors.error)
        Spacer(Modifier.width(8.dp))
        Caption(message, tint = if (pass) colors.onSurface else colors.error)
    }
}

/** A test job exists only while this sheet or page is visible. Closing it cancels its socket too. */
@Composable
fun TestControls(w: Workspace, p: Profile, keys: KeyEdits = KeyEdits(), only: Service? = null,
                 repeatConfigured: Boolean = false, done: (Check) -> Unit) {
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var status by remember { mutableStateOf("") }
    var current by remember { mutableStateOf<Service?>(null) }
    val roles = only?.let { listOf(it) } ?: p.checkRoles()
    val available = if (only != null) roles else (roles + listOf(Service.Chat, Service.Responses)
        .filter { p.model.isNotEmpty() && it !in roles })
    val checks = p.currentChecks(w.profiles)
    val latest by rememberUpdatedState(done)
    fun cancel() {
        job?.cancel()
        job = null
        current = null
        status = "Test stopped. Finished results are kept."
    }
    LifecycleResumeEffect(Unit) {
        onPauseOrDispose { if (job != null) cancel() }
    }
    fun test(targets: List<Service>) {
        if (job != null) return
        val work = scope.launch(start = CoroutineStart.LAZY) {
            status = ""
            try {
                for (role in targets) {
                    current = role
                    val check = w.checkService(p, role, keys)
                    ensureActive()
                    latest(check)
                }
                status = "Test complete"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { status = failure(e) }
            finally { if (job === coroutineContext[Job]) { job = null; current = null } }
        }
        job = work
        work.start()
    }
    // Only set by the explicit Test again action. A normal settings or results visit is passive.
    LaunchedEffect(Unit) { if (repeatConfigured && !w.busy) test(roles) }
    Caption(if (only == Service.Models) "Reads the model list. No inference."
        else "Tests send short synthetic samples to the listed services. They can use server resources. Your chats, tools and microphone stay out of the test.")
    if (job != null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Text("Testing ${current?.label.orEmpty()}…", Modifier.weight(1f).padding(horizontal = 10.dp))
            TextButton({ cancel() }) { Text("Cancel test") }
        }
    } else {
        if (status.isNotEmpty()) Caption(status, tint = colors.primary)
        Primary(if (only != null) "Test this route" else "Test configured services",
            enabled = roles.isNotEmpty() && !w.busy) { test(roles) }
    }
    Panel {
        available.forEachIndexed { i, role ->
            if (i > 0) Rule()
            val record = checks.lastOrNull { it.service == role }
            val source = p.provider(role, w.profiles)
            val details = buildList {
                if (role !in roles) add("Alternative protocol · test separately")
                if (source != null && source.id != p.id) add(source.name)
                if (role == Service.Speech && p.settings.voice.streamSpeech) add("Legacy speech socket only")
                if (role != Service.Models && p.selection(role).isNotBlank()) add(p.selection(role))
                add(record?.resultDetail() ?: "Not tested")
            }
            Line(title = role.label, detail = details.joinToString("\n"), danger = record?.passed == false,
                end = if (only == null) ({
                    TextButton({ test(listOf(role)) }, enabled = job == null && !w.busy) { Text("Test") }
                }) else null)
        }
    }
}

@Composable
fun TestSheet(w: Workspace, p: Profile, repeatConfigured: Boolean = false, close: () -> Unit) {
    Sheet("${p.name} · service tests", close) {
        TestControls(w, p, repeatConfigured = repeatConfigured) { w.recordCheck(p.id, it) }
        TextButton(close, Modifier.align(Alignment.End)) { Text("Done") }
    }
}
