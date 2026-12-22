package dev.nostos.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nostos.core.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

fun Profile.host(): String {
    val url = base.toHttpUrlOrNull() ?: return name
    val authority = if (url.host.contains(':')) "[${url.host}]" else url.host
    val port = if ((url.isHttps && url.port == 443) || (!url.isHttps && url.port == 80)) "" else ":${url.port}"
    return authority + port
}
fun Profile.display(hideHost: Boolean = false): String = (if (trusted) "HTTP · " else "") + name +
    if (hideHost) "" else " · " + host()
val smallRound = RoundedCornerShape(16.dp)
val panelRound = RoundedCornerShape(20.dp)

@Composable
fun Glyph(icon: ImageVector, label: String, enabled: Boolean = true, tint: Color = colors.onSurface, click: () -> Unit) {
    IconButton(click, enabled = enabled, modifier = Modifier.size(48.dp)) {
        Icon(icon, label, tint = tint.copy(alpha = if (enabled) 1f else .36f), modifier = Modifier.size(23.dp))
    }
}

@Composable
internal fun shortWindow(): Boolean {
    val height = LocalWindowInfo.current.containerSize.height
    return with(LocalDensity.current) { height.toDp() < 450.dp }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun editingInShortWindow() = shortWindow() && WindowInsets.isImeVisible

@Composable
fun Top(title: String, back: () -> Unit, extra: @Composable RowScope.() -> Unit = {}) {
    if (editingInShortWindow()) return
    Row(Modifier.readingWidth().heightIn(min = 64.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Glyph(Icons.AutoMirrored.Rounded.ArrowBack, "Back", click = back)
        Text(title, Modifier.weight(1f).padding(horizontal = 6.dp).semantics { heading() }, style = fonts.titleMedium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Box(Modifier.widthIn(min = 48.dp)) { Row(verticalAlignment = Alignment.CenterVertically, content = extra) }
    }
}
@Composable
fun PageForm(
    title: String, back: () -> Unit, extra: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxSize()) {
        Top(title, back, extra)
        Column(Modifier.readingWidth().weight(1f).verticalScroll(rememberScrollState())
            .padding(start = 17.dp, end = 17.dp, top = 10.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
    }
}
@Composable
fun Section(label: String) {
    Text(label, style = fonts.bodyMedium, color = colors.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, top = 10.dp).semantics { heading() })
}
@Composable
fun Panel(
    modifier: Modifier = Modifier, color: Color = colors.surfaceContainerLowest,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(modifier.fillMaxWidth(), shape = panelRound, color = color) {
        Column(Modifier.padding(vertical = 4.dp), content = content)
    }
}
@Composable
fun Line(
    icon: ImageVector? = null, title: String, detail: String = "", enabled: Boolean = true,
    danger: Boolean = false, end: (@Composable () -> Unit)? = null, click: (() -> Unit)? = null
) {
    val tint = if (danger) colors.error else colors.primary
    val alpha = if (enabled) 1f else .45f
    Row(Modifier.fillMaxWidth().then(if (click != null) Modifier.clickable(enabled = enabled, role = RoleButton, onClick = click) else Modifier)
        .heightIn(min = 54.dp).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            Icon(icon, null, tint = tint.copy(alpha = alpha), modifier = Modifier.size(23.dp))
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = fonts.bodyLarge, fontWeight = FontWeight.Normal,
                color = (if (danger) colors.error else colors.onSurface).copy(alpha = alpha))
            if (detail.isNotEmpty()) Text(detail, style = fonts.bodySmall, color = colors.onSurfaceVariant.copy(alpha = alpha))
        }
        if (end != null) { Spacer(Modifier.width(10.dp)); end() }
        else if (click != null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.onSurfaceVariant)
    }
}
private val RoleButton = androidx.compose.ui.semantics.Role.Button

@Composable
fun Toggle(title: String, value: Boolean, detail: String = "", enabled: Boolean = true, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp)
        .toggleable(value, enabled, role = androidx.compose.ui.semantics.Role.Switch, onValueChange = change)
        .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = fonts.bodyLarge)
            if (detail.isNotEmpty()) Text(detail, style = fonts.bodySmall, color = colors.onSurfaceVariant)
        }
        Switch(checked = value, onCheckedChange = null, enabled = enabled,
            colors = SwitchDefaults.colors(
                disabledCheckedThumbColor = colors.onPrimary,
                disabledCheckedTrackColor = colors.primary.copy(alpha = .48f),
                disabledUncheckedThumbColor = colors.onSurfaceVariant.copy(alpha = .45f),
                disabledUncheckedBorderColor = colors.onSurfaceVariant.copy(alpha = .35f)))
    }
}

@Composable
fun RevealResult(message: String, content: @Composable () -> Unit) {
    val target = remember { BringIntoViewRequester() }
    Box(Modifier.fillMaxWidth().bringIntoViewRequester(target).semantics { liveRegion = LiveRegionMode.Polite }) {
        content()
    }
    LaunchedEffect(message) {
        if (message.isNotEmpty()) {
            withFrameNanos { }
            target.bringIntoView()
        }
    }
}

@Composable
fun Hint(text: String, warning: Boolean = false, error: Boolean = false, icon: ImageVector? = null) {
    val fg = when { error -> colors.onErrorContainer; warning -> colors.onTertiaryContainer; else -> colors.onSurfaceVariant }
    val bg = when { error -> colors.errorContainer; warning -> colors.tertiaryContainer; else -> colors.surfaceContainer }
    Row(Modifier.fillMaxWidth().background(bg, smallRound).padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(icon ?: if (warning || error) Icons.Rounded.WarningAmber else Icons.Rounded.Info, null,
            tint = fg, modifier = Modifier.size(20.dp))
        Text(text, style = fonts.bodyMedium, color = fg, modifier = Modifier.weight(1f).semantics {
            if (error) liveRegion = LiveRegionMode.Polite
        })
    }
}

@Composable
fun Field(
    label: String, value: String, modifier: Modifier = Modifier,
    hint: String = "", keyboard: KeyboardType = KeyboardType.Text, secret: Boolean = false,
    multi: Boolean = false, enabled: Boolean = true, supporting: String = "",
    trailing: (@Composable () -> Unit)? = null,
    change: (String) -> Unit
) {
    OutlinedTextField(value, change, modifier = modifier.fillMaxWidth(), label = { Text(label) },
        enabled = enabled, shape = smallRound, trailingIcon = trailing, singleLine = !multi, minLines = if (multi) 3 else 1,
        maxLines = if (multi) 8 else 1,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else keyboard, autoCorrectEnabled = false),
        placeholder = if (hint.isNotEmpty()) ({ Text(hint, style = fonts.bodyMedium) }) else null,
        supportingText = if (supporting.isNotEmpty()) ({ Text(supporting) }) else null)
}

@Composable
fun Primary(
    label: String, icon: ImageVector? = null, enabled: Boolean = true,
    working: Boolean = false, click: () -> Unit
) {
    Button(click, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), enabled = enabled && !working,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp)) {
        if (working) {
            CircularProgressIndicator(Modifier.size(20.dp), color = LocalContentColor.current, strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
        } else if (icon != null) {
            Icon(icon, null, Modifier.size(21.dp)); Spacer(Modifier.width(10.dp))
        }
        Text(label, style = fonts.titleSmall, textAlign = TextAlign.Center)
    }
}

@Composable
fun <T> Choices(options: List<T>, value: T, name: (T) -> String, onChange: (T) -> Unit) {
    Row(Modifier.fillMaxWidth().background(colors.surfaceContainer, RoundedCornerShape(20.dp)).padding(4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        options.forEach { option ->
            val selected = option == value
            val tint = if (selected) colors.onPrimary else colors.onSurfaceVariant
            Box(Modifier.weight(1f).clip(smallRound).background(if (selected) colors.primary else Color.Transparent)
                .semantics { this.selected = selected }
                .clickable(role = androidx.compose.ui.semantics.Role.RadioButton) { onChange(option) }
                .heightIn(min = 48.dp).padding(horizontal = 5.dp, vertical = 9.dp), contentAlignment = Alignment.Center) {
                Text(name(option), style = fonts.labelLarge, color = tint, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sheet(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var dismissal by remember { mutableIntStateOf(0) }
    // Android Back or a swipe hides the sheet before the callback runs. A nested
    // page or a discard prompt can keep this composable alive. Only in that case
    // does this effect run again, restoring the visible sheet with its editor state.
    LaunchedEffect(dismissal) {
        if (dismissal > 0) sheet.show()
    }
    ModalBottomSheet(onDismissRequest = { dismissal++; close() },
        containerColor = colors.surfaceContainerLow,
        properties = sheetProperties(),
        contentWindowInsets = { WindowInsets.safeDrawing },
        dragHandle = { SheetHandle() },
        sheetState = sheet) {
        SheetSystemBars()
        Column(Modifier.readingWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
            .padding(bottom = 28.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = fonts.titleLarge, modifier = Modifier.semantics { heading() }.padding(bottom = 2.dp))
            content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SheetHandle() {
    if (shortWindow()) Spacer(Modifier.height(8.dp))
    else BottomSheetDefaults.DragHandle()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun sheetProperties() = ModalBottomSheetProperties(
    isAppearanceLightStatusBars = !LocalDark.current,
    isAppearanceLightNavigationBars = !LocalDark.current
)

@Composable
fun Confirm(title: String, text: String, yes: String, close: () -> Unit, danger: Boolean = false, action: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text(title) },
        text = { Text(text, modifier = Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton({ close(); action() }) { Text(yes, color = if (danger) colors.error else colors.primary) } },
        dismissButton = { TextButton(close) { Text("Cancel") } })
}

@Composable
fun Rule(inset: Int = 16) {
    HorizontalDivider(Modifier.padding(start = inset.dp, end = 16.dp), thickness = .75.dp, color = colors.outlineVariant)
}

@Composable
fun Caption(text: String, modifier: Modifier = Modifier, tint: Color = colors.onSurfaceVariant) {
    Text(text, modifier, style = fonts.bodyMedium, color = tint)
}

@Composable
fun Setting(label: String, value: String = "", selected: Boolean = false, enabled: Boolean = true,
            onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled, role = RoleButton, onClick = onClick).heightIn(min = 54.dp)
        .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, Modifier.weight(1f), style = fonts.bodyLarge,
            color = if (!enabled) colors.onSurfaceVariant else if (selected) colors.primary else colors.onSurface)
        if (value.isNotEmpty()) {
            Box(Modifier.weight(1.1f), contentAlignment = Alignment.CenterEnd) {
                Text(value, style = fonts.bodyMedium, color = colors.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.End, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
    }
}

@Composable
fun BubbleAction(icon: ImageVector, name: String, enabled: Boolean = true, selected: Boolean = false, action: () -> Unit) {
    Box(Modifier.background(if (selected) colors.primary else colors.surfaceContainerHigh, CircleShape)) {
        Glyph(icon, name, enabled, if (selected) colors.onPrimary else colors.onSurface, action)
    }
}

@Composable
fun Secondary(label: String, enabled: Boolean = true, action: () -> Unit) {
    FilledTonalButton(action, Modifier.fillMaxWidth().heightIn(min = 50.dp),
        colors = ButtonDefaults.filledTonalButtonColors(containerColor = colors.surfaceContainer, contentColor = colors.primary),
        enabled = enabled) { Text(label, style = fonts.titleSmall, textAlign = TextAlign.Center) }
}
