package dev.nostos.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import dev.nostos.*
import dev.nostos.core.*
import dev.nostos.data.*
import java.io.File

@Composable
fun AttachmentLauncher(w: Workspace) {
    val context = LocalContext.current
    fun selected(uri: Uri?) {
        w.pickingAssistantFile = false
        val original = w.capture
        w.capture = null
        if (original != null && uri != null) runCatching {
            context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        if (uri != null && w.chat?.id == w.pickerChat && !w.busy && w.profile != null && w.chat?.archived == false) {
            w.attach(uri) { original?.delete() }
        } else original?.delete()
        w.pickerChat = ""
    }
    fun photoUri(file: File) = FileProvider.getUriForFile(context, "${context.packageName}.capture", file)
    val camera = rememberLauncherForActivityResult(TakePicture()) { ok ->
        selected(if (ok) w.capture?.let(::photoUri) else null)
    }
    val photos = rememberLauncherForActivityResult(PickVisualMedia(), ::selected)
    val document = rememberLauncherForActivityResult(OpenDocument(), ::selected)
    LaunchedEffect(w.pendingPick, w.busy) {
        val next = w.pendingPick ?: return@LaunchedEffect
        if (w.busy) return@LaunchedEffect
        w.pendingPick = null
        w.pickerChat = w.chat?.id ?: return@LaunchedEffect
        w.pickingAssistantFile = w.inAssistant
        try {
            when (next) {
                Pick.Camera -> {
                    val dir = File(context.cacheDir, "camera").apply { mkdirs() }
                    val file = File.createTempFile("photo-", ".jpg", dir)
                    w.capture = file
                    camera.launch(photoUri(file))
                }
                Pick.Photos -> photos.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                Pick.Files -> document.launch(Attachments.types.filterNot {
                    it == "application/pdf" && w.profile?.protocol != Protocol.Responses ||
                        it.startsWith("image/") && w.profile?.info(w.chat?.model.orEmpty())?.image == false
                }.toTypedArray())
            }
        } catch (_: Exception) {
            selected(null)
            w.notify(if (next == Pick.Camera) "A camera app or space for the photo isn’t available." else "No compatible file picker is available.")
        }
    }
}

private fun Workspace.requestFile(kind: Pick) {
    val current = chat ?: run { notify("Choose a server first."); return }
    val vision = profile?.info(current.model)?.image
    if (vision == false && kind != Pick.Files) {
        notify("This model reports no image support. Choose a vision model first.")
        return
    }
    fun selectFile() {
        type(false)
        pendingPick = kind
    }
    if (current.attachment != null) confirm("Replace the attachment?",
        "Only one file fits in a message. Cancelling the picker keeps your current attachment.", "Choose file", ::selectFile)
    else selectFile()
}

/** Anchor actions to the plus without replacing the conversation or panel beneath them. */
@Composable
fun PlusMenu(w: Workspace, voice: () -> Unit, mic: (() -> Unit)? = null, expand: (() -> Unit)? = null) {
    var show by remember { mutableStateOf(false) }
    var web by remember { mutableStateOf(false) }
    val assistant = w.inAssistant
    val call = w.page == Page.Voice && !assistant
    val canAct = (!w.busy || w.voice.active) && w.chat?.archived != true
    Box {
        Glyph(Icons.Rounded.Add, if (assistant) "Assistant options" else "Add", canAct) { show = true }
        DropdownMenu(expanded = show, onDismissRequest = { show = false },
            modifier = Modifier.widthIn(min = 218.dp, max = 300.dp), shape = RoundedCornerShape(24.dp),
            containerColor = colors.surfaceContainerHigh, shadowElevation = 12.dp) {
            @Composable fun action(title: String, icon: ImageVector, block: () -> Unit) {
                DropdownMenuItem(text = { Text(title) }, leadingIcon = { Icon(icon, null, Modifier.size(22.dp)) },
                    onClick = { show = false; block() })
            }
            action("Camera", Icons.Rounded.PhotoCamera) { w.requestFile(Pick.Camera) }
            action("Photos", Icons.Rounded.PhotoLibrary) { w.requestFile(Pick.Photos) }
            if (assistant || call) action("Type a message", Icons.Rounded.Keyboard) { w.type() }
            action("Files", Icons.Rounded.AttachFile) { w.requestFile(Pick.Files) }
            Rule()
            if (assistant) {
                action("Microphone controls", Icons.Rounded.Tune) { mic?.invoke() ?: voice() }
                action("Open Nostos", Icons.AutoMirrored.Rounded.OpenInNew) { expand?.invoke() ?: voice() }
            } else {
                action("Web search", Icons.Rounded.Public) { web = true }
                action("Tools & MCP", Icons.Rounded.Handyman) { w.navigate(Page.Tools, w.profile) }
                if (call) action("Microphone controls", Icons.Rounded.Tune) { mic?.invoke() ?: voice() }
                else action("Voice mode", Icons.Rounded.GraphicEq, voice)
            }
        }
    }
    if (web) WebOptions(w) { web = false }
}

@Composable
private fun WebOptions(w: Workspace, close: () -> Unit) {
    val c = w.chat ?: return
    val policy = w.policy.device
    val enabled = w.policy.restrict(c.controls).device
    fun update(value: DeviceAccess) {
        w.change(c.id) { it.copy(controls = it.controls.copy(device = value)) }
    }
    Sheet("Web search", close) {
        Caption("Search works on excerpts saved in this chat. To look up new material, give the model a public HTTPS link or a Wikipedia topic. No hosted search account is required.")
        if (w.voice.active) Hint("End the call to change tools for this chat.")
        Panel {
            Toggle("Search saved pages", enabled.search, "Search this conversation on the phone.", policy.search && !w.busy) {
                update(enabled.copy(search = it))
            }
            Rule()
            Toggle("Read a web page", enabled.pages, "The site sees your IP and the exact URL. A text excerpt goes to your model.", policy.pages && !w.busy) {
                update(enabled.copy(pages = it))
            }
            Rule()
            Toggle("Wikipedia", enabled.wikipedia, "Look up a named article on Wikipedia and return its excerpt.", policy.wikipedia && !w.busy) {
                update(enabled.copy(wikipedia = it))
            }
        }
        Caption("Unavailable switches are controlled by ${w.profile?.name.orEmpty()}.")
        TextButton({ close(); w.navigate(Page.Tools, w.profile) }) { Text("Tools & MCP") }
        Primary("Done", click = close)
    }
}
