package dev.nostos.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nostos.Workspace
import dev.nostos.core.Profile
import dev.nostos.data.NotebookEntry
import dev.nostos.net.failure
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun NotebookSheet(w: Workspace, owner: Profile, close: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("") }
    var offset by remember { mutableIntStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    var results by remember { mutableStateOf<List<NotebookEntry>?>(null) }
    var editing by remember { mutableStateOf(false) }
    var task by remember { mutableStateOf(true) }
    var body by remember { mutableStateOf("") }
    var list by remember { mutableStateOf("") }
    var due by remember { mutableStateOf<Long?>(null) }
    var error by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf<NotebookEntry?>(null) }
    var discard by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun save(action: suspend () -> Unit) {
        if (saving) return
        saving = true
        error = ""
        scope.launch {
            try {
                action()
                refresh++
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = failure(e) }
            finally { saving = false }
        }
    }
    fun cancel() {
        if (body.isNotBlank() || list.isNotBlank() || due != null) discard = true else editing = false
    }
    LaunchedEffect(owner.id, query, filter, offset, refresh) {
        results = null
        if (query.isNotBlank()) delay(160)
        try {
            val found = w.notebookEntries(owner, query, filter, offset)
            if (found.isEmpty() && offset > 0) offset -= 50 else results = found
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = failure(e) }
    }
    Sheet(if (editing) "Add to notebook" else "Notebook", { if (editing) cancel() else close() }) {
        Caption("${owner.name} · Stored on this device, separately from chat history.")
        if (error.isNotBlank()) Hint(error, error = true)
        if (editing) {
            Choices(listOf(true, false), task, { if (it) "Task" else "Note" }) {
                if (body.length <= 300 || !it) { task = it; error = ""; if (!it) due = null }
                else error = "Shorten this note to 300 characters to make it a task."
            }
            Field(if (task) "Task" else "Note", body, multi = true) {
                if (it.length <= if (task) 300 else 1800) body = it
            }
            if (task) Field("List (optional)", list, hint = "Shopping") { if (it.length <= 64) list = it }
            if (task) ReminderPicker(due, !saving) { due = it; error = "" }
            Primary("Save to notebook", Icons.Rounded.Check, body.isNotBlank(), saving) {
                save {
                    w.addNotebookItem(owner, task, body, list, due)
                    due = null
                    body = ""; list = ""; filter = ""; query = ""; offset = 0
                    editing = false
                }
            }
            Secondary("Cancel", !saving, ::cancel)
        } else {
            Field("Search notebook", query) { query = it.take(100); offset = 0 }
            Choices(listOf("", "task", "note"), filter, {
                when (it) { "task" -> "Tasks"; "note" -> "Notes"; else -> "All" }
            }) { filter = it; offset = 0 }
            Secondary("Add a note or task", !saving) { task = filter != "note"; editing = true }
            val items = results
            if (items == null && error.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (items?.isEmpty() == true) Caption(if (query.isBlank() && filter.isEmpty())
                "Save a note here or ask Nostos to add something to your shopping list." else "No matching items.")
            if (offset > 0) Secondary("Newer items") { offset -= 50 }
            if (!items.isNullOrEmpty()) Panel {
                items.take(50).forEachIndexed { index, item ->
                    if (index > 0) Rule()
                    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.Top) {
                        if (item.task) {
                            Glyph(if (item.done) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                                if (item.done) "Reopen ${item.body}" else "Complete ${item.body}", !saving,
                                tint = colors.primary) { save { w.updateNotebook(owner, item, false) } }
                        } else Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                            Icon(Icons.Rounded.Description, null, tint = colors.primary)
                        }
                        Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            val time = remember(item.created) {
                                DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
                                    .format(Instant.ofEpochMilli(item.created).atZone(ZoneId.systemDefault()))
                            }
                            Text(listOf(item.category, if (item.done) "Done" else "", time).filter(String::isNotBlank).joinToString(" · "),
                                style = fonts.labelMedium, color = colors.onSurfaceVariant)
                            if (item.remindAt > 0) {
                                val status = when (item.alerted) {
                                    1 -> "Notified"
                                    -1 -> "Missed alert"
                                    else -> "Reminder"
                                }
                                Text("$status · ${dueLabel(item.remindAt)}", style = fonts.labelLarge,
                                    color = if (item.alerted < 0) colors.error else colors.primary)
                            }
                            SelectionContainer { Text(item.body, color = if (item.done) colors.onSurfaceVariant else colors.onSurface) }
                        }
                        Glyph(Icons.Rounded.DeleteOutline, "Delete item", !saving) { remove = item }
                    }
                }
            }
            if (items != null && items.size > 50) Secondary("Older items") { offset += 50 }
            Primary("Done", click = close)
        }
    }
    remove?.let { item ->
        Confirm("Delete from notebook?", "${item.body}\n\nPrevious chat messages are unchanged.",
            "Delete", { remove = null }, true) { save { w.updateNotebook(owner, item, true) } }
    }
    if (discard) Confirm("Discard this entry?", "The text you entered will be lost.", "Discard", { discard = false }, true) {
        body = ""; list = ""; due = null; editing = false
    }
}
