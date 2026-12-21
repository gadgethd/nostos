package dev.nostos.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import dev.nostos.*
import dev.nostos.core.*
import dev.nostos.net.failure
import kotlinx.coroutines.*
import kotlin.math.roundToInt

private fun String.effortLabel() = ifBlank { "Auto" }.replaceFirstChar(Char::uppercase)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EffortControl(options: List<String>, value: String, change: (String) -> Unit) {
    if (options.isEmpty()) return
    val levels = (listOf("") + options.filter { it != "auto" }).distinct()
    if (levels.size < 2) return
    val index = levels.indexOf(value).coerceAtLeast(0)
    val ratio = index.toFloat() / levels.lastIndex
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val latest by rememberUpdatedState(change)
    val track = colors.surfaceContainerHighest
    val ink = colors.onSurfaceVariant
    val orange = Sun
    val active = colors.primary
    val thumb = if (LocalDark.current) Color.White else active
    val from = if (LocalDark.current) Color(0xff9c3820) else Color(0xff8e340d)
    val measurer = rememberTextMeasurer()
    Column(Modifier.fillMaxWidth()) {
        Caption("Thinking level", Modifier.padding(bottom = 6.dp))
        Box(Modifier.fillMaxWidth().height(48.dp).progressSemantics(index.toFloat(), 0f..levels.lastIndex.toFloat(), levels.size - 2)
            .semantics {
                contentDescription = "Thinking level"
                stateDescription = levels[index].effortLabel()
                setProgress { next -> latest(levels[next.roundToInt().coerceIn(levels.indices)]); true }
            }
            .pointerInput(levels, rtl) {
                fun select(x: Float) {
                    val t = ((x - 23.dp.toPx()) / (size.width - 46.dp.toPx()).coerceAtLeast(1f)).coerceIn(0f, 1f)
                    latest(levels[((if (rtl) 1 - t else t) * levels.lastIndex).roundToInt()])
                }
                detectTapGestures { select(it.x) }
            }.pointerInput(levels, rtl) {
                detectDragGestures { event, _ ->
                    event.consume()
                    val t = ((event.position.x - 23.dp.toPx()) / (size.width - 46.dp.toPx()).coerceAtLeast(1f)).coerceIn(0f, 1f)
                    latest(levels[((if (rtl) 1 - t else t) * levels.lastIndex).roundToInt()])
                }
            }, contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxWidth().height(40.dp).clip(CircleShape).background(track)) {
                val side = 23.dp.toPx()
                fun x(t: Float) = side + (size.width - side * 2) * if (rtl) 1 - t else t
                val a = Offset(x(0f), center.y)
                val b = Offset(x(ratio), center.y)
                if (ratio > 0f) drawLine(Brush.linearGradient(listOf(from, orange), a, b), a, b,
                    strokeWidth = 29.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)
                levels.indices.forEach { step ->
                    drawCircle(if (step < index) Color.White else ink, 2.5.dp.toPx(),
                        Offset(x(step.toFloat() / levels.lastIndex), center.y))
                }
                drawCircle(thumb, 13.dp.toPx(), b)
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val style = fonts.bodySmall
            val cell = constraints.maxWidth / levels.size
            val fits = cell >= with(LocalDensity.current) { 48.dp.roundToPx() } && levels.all {
                measurer.measure(it.effortLabel(), style, maxLines = 1).size.width <= cell
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                for ((i, label) in levels.withIndex()) {
                    val width = if (fits) Modifier.weight(1f) else Modifier.widthIn(min = 48.dp)
                    Text(label.effortLabel(), width.clickable { latest(label) }.heightIn(min = 48.dp).padding(top = 4.dp)
                        .semantics { selected = index == i }, style = style,
                        textAlign = TextAlign.Center, color = if (index == i) active else colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
fun QuickModel(w: Workspace, browse: () -> Unit, modifier: Modifier = Modifier, done: (() -> Unit)? = null) {
    val c = w.chat ?: return
    val p = w.profile ?: return
    val levels = p.info(c.model).efforts
    Column(modifier.fillMaxWidth().heightIn(max = 265.dp).verticalScroll(rememberScrollState())
        .padding(horizontal = 12.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clip(smallRound).clickable(onClick = browse).heightIn(min = 48.dp)
                .padding(horizontal = 8.dp), horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (done != null) "${c.model} · ${p.name}" else c.model, Modifier.weight(1f, fill = false),
                    style = if (done != null) fonts.titleSmall else fonts.titleLarge,
                    maxLines = if (done != null) 1 else 3, overflow = TextOverflow.Ellipsis)
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "All models")
            }
            if (done != null) TextButton(done) { Text("Done") }
        }
        if (done == null) {
            Caption(p.display(w.prefs.hideHosts))
            Spacer(Modifier.height(8.dp))
        }
        EffortControl(levels, c.controls.effort) { value ->
            w.change(c.id) { it.copy(controls = it.controls.copy(effort = value)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelPicker(w: Workspace, expand: (() -> Unit)? = null, close: () -> Unit) {
    val c = w.chat
    val all = w.profiles.filter { it.model.isNotBlank() || it.id == c?.profileId }
    var profileId by remember { mutableStateOf(w.profile?.id ?: w.selected?.id.orEmpty()) }
    var chosen by remember { mutableStateOf(c?.model.orEmpty()) }
    var effort by remember { mutableStateOf(c?.controls?.effort.orEmpty()) }
    var search by remember { mutableStateOf("") }
    var showingAll by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf<ModelInfo?>(null) }
    val scope = rememberCoroutineScope()
    val active = all.find { it.id == profileId }
    val sections = remember(search, all, showingAll, c?.model) {
        all.associateWith { p ->
            val records = (if (c?.profileId == p.id && c.model.isNotBlank()) listOf(p.info(c.model)) else emptyList()) +
                (if (p.model.isNotBlank()) listOf(p.info()) else emptyList()) + p.catalog
            records.distinctBy { it.id }.filter { model ->
                (showingAll || model.matches(p.protocol.service) || model.id == p.model || model.id == c?.model) &&
                    (p.name.contains(search.trim(), ignoreCase = true) || model.id.contains(search.trim(), ignoreCase = true))
            }
        }
    }
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        properties = sheetProperties(),
        contentWindowInsets = { WindowInsets.safeDrawing },
        dragHandle = { SheetHandle() },
        containerColor = colors.surfaceContainerLow) {
        SheetSystemBars()
        val focus = LocalFocusManager.current
        val ready = active != null && chosen.trim().validId() && !w.busy && !refreshing
        fun finish() {
            if (!ready) return
            w.choose(active, chosen, effort)
            close()
        }
        // Keep the sheet anchored as a query changes the result count. Resizing the
        // sheet against the IME for every keystroke can cause repeated remeasurement.
        BoxWithConstraints(Modifier.fillMaxWidth().imePadding().fillMaxHeight(.94f)) {
            val tight = maxHeight < 405.dp
            val editing = maxHeight < 145.dp
            Column(Modifier.fillMaxWidth().padding(horizontal = 17.dp).padding(bottom = if (tight) 2.dp else 12.dp),
                verticalArrangement = Arrangement.spacedBy(if (editing) 0.dp else 10.dp)) {
                if (!tight) Text("Select model", style = fonts.titleMedium, modifier = Modifier.align(Alignment.CenterHorizontally))
                if (!editing || !manual) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Field("Search models", search, Modifier.weight(1f), trailing = {
                        if (search.isNotEmpty()) Glyph(Icons.Rounded.Close, "Clear search") { search = "" }
                        else Icon(Icons.Rounded.Search, null)
                    }) { search = it }
                    if (editing) TextButton({ focus.clearFocus() }) { Text("Results") }
                    else if (tight) TextButton(::finish, enabled = ready) { Text("Done") }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    sections.forEach { (server, entries) ->
                        if (entries.isEmpty() && search.isNotEmpty()) return@forEach
                        item(key = server.id) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Caption(server.display(w.prefs.hideHosts), Modifier.weight(1f))
                                Glyph(Icons.Rounded.Refresh, "Refresh ${server.name}", !refreshing) {
                                    refreshing = true
                                    error = ""
                                    scope.launch {
                                        try { w.refreshServices(server) }
                                        catch (e: CancellationException) { throw e }
                                        catch (e: Exception) { error = failure(e) }
                                        finally { refreshing = false }
                                    }
                                }
                            }
                        }
                        items(entries, key = { "${server.id}:${it.id}" }) { model ->
                            val selected = server.id == profileId && model.id == chosen
                            Row(Modifier.fillMaxWidth().clickable {
                                focus.clearFocus()
                                if (!selected) effort = ""
                                profileId = server.id
                                chosen = model.id
                                manual = false
                            }.semantics { this.selected = selected }.heightIn(min = 52.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(model.id, Modifier.weight(1f), style = if (selected) fonts.titleMedium else fonts.bodyLarge)
                                if (selected) Icon(Icons.Rounded.Check, "Selected", tint = colors.primary)
                                Glyph(Icons.Rounded.Info, "Details for ${model.id}", tint = colors.onSurfaceVariant) { detail = model }
                            }
                            if (selected && model.efforts.isNotEmpty()) EffortControl(model.efforts, effort) { effort = it }
                            HorizontalDivider(color = colors.outlineVariant)
                        }
                    }
                    item {
                        if (sections.values.all { it.isEmpty() }) Caption("No matching models. Try a different search or enter an ID.")
                        if (refreshing) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (error.isNotEmpty()) Hint(error, error = true)
                        TextButton({ showingAll = !showingAll }) { Text(if (showingAll) "Show chat models" else "Show all roles") }
                        if (active != null) {
                            if (manual) Field("Model ID on ${active.name}", chosen) { chosen = it.take(384); effort = "" }
                            else Line(Icons.Rounded.Edit, "Enter model ID", active.name) { manual = true }
                        }
                        if (expand != null) Line(Icons.Rounded.OpenInFull, "Open Nostos", "Manage servers in the app") {
                            close()
                            expand()
                        } else Line(Icons.Rounded.Add, "Add server") { close(); w.editProfile() }
                    }
                }
                if (!tight) Primary("Done", enabled = ready, click = ::finish)
            }
        }
    }
    detail?.let { ModelDetails(it) { detail = null } }
}
