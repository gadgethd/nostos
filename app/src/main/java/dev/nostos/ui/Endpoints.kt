package dev.nostos.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.nostos.*
import dev.nostos.core.*
import dev.nostos.data.KeyEdits
import dev.nostos.net.*
import kotlinx.coroutines.*

fun Workspace.switchProfile(p: Profile) {
    val services = p.mainRoles().joinToString("\n") { role ->
        val provider = p.provider(role, profiles)
        val split = if (provider != null && provider.id != p.id) " · ${provider.name}" else ""
        "${p.roleTitle(role)} · ${p.selection(role).ifEmpty { "Off" }}$split"
    }
    val tools = if (p.settings.tools.yolo) "YOLO on" else "Ask before actions"
    confirm("Use ${p.name} by default?", "New chats and the assistant will use this profile’s routes, credentials and tool permissions. Existing conversations keep their server.\n\n$services\n$tools",
        "Set as default") { setDefault(p) }
}

@Composable
fun Endpoints(w: Workspace) {
    PageForm("Servers & models", w::back) {
        if (w.profiles.isEmpty()) {
            Text("Add your first server", style = fonts.headlineMedium)
            Caption("Use one address for everything, or configure separate voice services.")
        }
        for (split in listOf(false, true)) {
            val group = w.profiles.filter { it.model.isEmpty() == split }
            if (group.isEmpty()) continue
            Section(if (split) "Separate services" else "Saved servers")
            group.sortedByDescending { it.id == w.prefs.selected }.forEach { p ->
                val active = p.id == w.prefs.selected
                val results = p.currentChecks(w.profiles)
                val refused = results.lastOrNull { !it.passed }
                Panel {
                    Line(title = p.name, detail = buildList {
                        if (p.model.isNotEmpty()) add(p.model)
                        if (p.catalog.isNotEmpty()) add("${p.catalog.size} models")
                        if (p.model.isEmpty()) add("Voice service")
                        if (!w.prefs.hideHosts) add(p.host())
                    }.joinToString(" · "), end = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (active) Text("Default", Modifier.background(colors.primaryContainer, smallRound)
                                .padding(horizontal = 10.dp, vertical = 4.dp), color = colors.primary, style = fonts.bodySmall)
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.onSurfaceVariant)
                        }
                    }) { w.editProfile(p) }
                    Caption(if (refused == null) results.lastTest()
                        else "${refused.service.label} · ${refused.shortResult()}",
                        Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                        if (refused != null) colors.error else colors.onSurfaceVariant)
                    if (!active && (!split || p.settings.voice.realtimeModel.isNotBlank())) {
                        Rule()
                        TextButton({ w.switchProfile(p) }, Modifier.padding(horizontal = 8.dp)) { Text("Set as default") }
                    }
                }
            }
        }
        Caption("Switching the default keeps existing chats on their original server.")
        Spacer(Modifier.height(8.dp))
        Primary("Add server", Icons.Rounded.Add, !w.busy) { w.editProfile() }
    }
}

@Composable
fun EndpointEditor(w: Workspace) {
    val f = remember(w, w.editing) { w.editor() }
    val welcome = w.page == Page.Welcome
    val p = f.profile
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var override by remember { mutableStateOf<Service?>(null) }
    var serviceReport by remember { mutableStateOf(false) }
    val busy = job != null || w.pendingEditor
    fun cancel() { job?.cancel(); job = null }
    fun exit() {
        if (f.dirty) discard = true
        else if (welcome) w.startOffline() else w.back()
    }
    fun back() {
        if (w.pendingEditor) return
        focus.clearFocus()
        if (job != null) { cancel(); return }
        f.error = ""
        when (f.screen) {
            FormPage.Connect -> exit()
            FormPage.Review -> if (f.isNew) f.screen = FormPage.Connect else exit()
            FormPage.Routes -> f.screen = f.routedFrom
            FormPage.Service, FormPage.Address, FormPage.Tests -> f.screen = FormPage.Review
            FormPage.Options -> f.screen = if (f.isNew) FormPage.Connect else FormPage.Address
        }
    }
    BackHandler(!welcome || f.screen != FormPage.Connect || f.dirty) { back() }
    fun checked(next: (Profile) -> Unit) {
        f.error = ""
        focus.clearFocus()
        try { next(f.prepare(w)) }
        catch (e: Exception) { f.error = failure(e) }
    }
    fun routesFrom() = checked {
        f.routedFrom = f.screen
        f.go(FormPage.Routes)
    }
    fun discover() = checked { input ->
        val suggest = f.isNew && f.screen == FormPage.Connect && input.catalog.isEmpty()
        val work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = w.discover(input, f.keys)
                ensureActive()
                f.discovered(result, suggest)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                f.discovery = failure(e)
                f.profile = input
            } finally {
                if (job === coroutineContext[Job]) {
                    job = null
                    if (isActive) f.go(FormPage.Review)
                }
            }
        }
        job = work
        work.start()
    }
    fun save() = checked { value ->
        w.saveProfile(value, f.keys, f.separate) { f.error = it }
    }
    val title = when (f.screen) {
        FormPage.Connect -> if (welcome) "Nostos" else "Add server"
        FormPage.Address -> "Connection"
        FormPage.Options -> "Advanced"
        FormPage.Review -> if (f.isNew) "Set up models" else p.name
        FormPage.Service -> p.roleTitle(f.service)
        FormPage.Routes -> "Advanced routes"
        FormPage.Tests -> "Test services"
    }
    val intro = remember { welcome && !w.introPlayed }
    val short = LocalConfiguration.current.screenHeightDp < 450
    if (intro) SideEffect { w.introPlayed = true }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (welcome && f.screen == FormPage.Connect) {
            if (!editingInShortWindow()) Row(Modifier.readingWidth().padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
                if (short) {
                    Beacon(Modifier.size(48.dp), launch = intro)
                    Text("Nostos", style = fonts.titleMedium, modifier = Modifier.weight(1f).padding(start = 6.dp))
                }
                TextButton(::exit, enabled = !busy) { Text("Use offline") }
            }
        } else Top(title, ::back) {
            if (!f.isNew && f.screen == FormPage.Review) Glyph(Icons.Rounded.DeleteOutline, "Remove server", !busy) { deleting = true }
        }
        key(f.screen) {
            Column(Modifier.readingWidth().weight(1f).verticalScroll(rememberScrollState())
                .padding(start = 17.dp, end = 17.dp, top = 8.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                when (f.screen) {
                    FormPage.Connect, FormPage.Address -> {
                        if (welcome && !short) {
                            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                                Beacon(Modifier.size(130.dp), launch = intro)
                                Text("Nostos", style = fonts.headlineLarge)
                                Spacer(Modifier.height(10.dp))
                                Text("Chat and talk with your own server.", style = fonts.bodyMedium,
                                    color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
                            }
                            Spacer(Modifier.height(4.dp))
                        }
                        AddressFields(f, !busy)
                        if (busy) {
                            if (job != null) OutlinedButton(::cancel, Modifier.fillMaxWidth()) { Text("Cancel discovery") }
                        } else {
                            Panel {
                                Setting("Advanced", if (p.settings.overrides.isEmpty()) "" else "Custom") { f.go(FormPage.Options) }
                            }
                            if (f.screen == FormPage.Connect) {
                                Primary("Find models", working = job != null) { discover() }
                                TextButton({ checked { f.profile = it; f.go(FormPage.Review) } }, Modifier.align(Alignment.CenterHorizontally)) {
                                    Text("Enter models manually")
                                }
                            } else Primary("Done") { checked { f.profile = it; back() } }
                        }
                    }
                    FormPage.Options -> {
                        Field("Server name", p.name) { f.profile = p.copy(name = it.take(60)) }
                        Panel {
                            Setting("Advanced routes", "${p.settings.overrides.size} custom") { routesFrom() }
                            Rule()
                            Toggle("Separate voice service", f.separate, "Add this server for speech, transcription or Realtime only.") {
                                f.separate = it
                            }
                            Rule()
                            Toggle("Legacy gateway catalogs", p.gatewayCatalogs,
                                "Also read compatible /api metadata on this host without a key. Only for a gateway at /v1.",
                                enabled = p.gatewayCatalogs || (!f.bareRoot && gatewayAddress(f.effectiveBase))) {
                                f.profile = p.copy(gatewayCatalogs = it, catalog = emptyList(), directory = Directory()).retainUsage(p)
                            }
                            if (p.base.substringAfter("://").substringAfter('/', "").isEmpty()) {
                                Rule()
                                Toggle("Use root paths", f.bareRoot, if (p.gatewayCatalogs)
                                    "Turn off legacy gateway catalogs to use the root address."
                                    else "Keep the root address without adding /v1.", enabled = !p.gatewayCatalogs) { f.useRoot(it) }
                            }
                        }
                        Primary("Done") { back() }
                    }
                    FormPage.Review -> {
                        if (f.isNew) {
                            Caption(p.name)
                            Text(when (p.catalog.size) {
                                0 -> "Choose your models"
                                1 -> "1 model found"
                                else -> "${p.catalog.size} models found"
                            }, style = fonts.headlineMedium)
                            Caption(when {
                                p.catalog.isEmpty() -> "Enter a model ID for the services you want to use."
                                p.catalog.none { it.services.isNotEmpty() } -> "Your server lists names only. Model roles are unknown."
                                else -> "Review the roles your server reported. You can change every choice."
                            })
                        } else {
                            Section("Connection")
                            Panel {
                                Setting("Server address", if (w.prefs.hideHosts) "Hidden" else p.host()) { f.go(FormPage.Address) }
                                Rule()
                                Setting("API key", when {
                                    f.clearKey -> "Removed"
                                    f.addressKey.isNotEmpty() -> "Edited"
                                    p.credential.isNotEmpty() -> "Saved"
                                    else -> "Optional"
                                }) { f.go(FormPage.Address) }
                                Rule()
                                Setting("Advanced routes", if (p.settings.overrides.isEmpty()) "All defaults" else "${p.settings.overrides.size} custom") { routesFrom() }
                            }
                            Section("Models")
                        }
                        if (f.discovery.isNotEmpty()) Hint("${f.discovery} You can enter model IDs manually.", warning = true)
                        if (!busy) {
                            ModelSummary(w, p, f.separate, f::role)
                            if (f.isNew && !f.separate) Caption("Voice is optional. You can set it up later.")
                            val checks = p.currentChecks(w.profiles)
                            if (checks.isNotEmpty()) Panel {
                                Column(Modifier.padding(16.dp)) {
                                    StatusSummary(w, p) { role ->
                                        if (role == Service.Models) f.go(FormPage.Address)
                                        else if (role in listOf(Service.Chat, Service.Responses) && role != p.protocol.service) routesFrom()
                                        else f.role(role)
                                    }
                                }
                            }
                            Secondary("Test services") { checked { f.profile = it; f.go(FormPage.Tests) } }
                            val voiceOnly = p.model.isBlank() && p.settings.voice.realtimeModel.isNotBlank()
                            if (voiceOnly && f.isNew && !w.addingService) {
                                Caption("Continue with Realtime only. Add a chat model later to send text.")
                                Primary("Continue with Realtime") {
                                    f.separate = true
                                    f.profile = p.withVoice(p.settings.voice.copy(mode = VoiceMode.Realtime))
                                    save()
                                }
                            } else Primary(if (f.isNew) "Continue" else "Save changes") { save() }
                            if (f.separate && !w.addingService) {
                                Secondary("Set up chat on this server") { f.separate = false; f.role(p.protocol.service) }
                            }
                            if (f.isNew) {
                                TextButton({ routesFrom() }, Modifier.align(Alignment.CenterHorizontally)) { Text("Advanced routes") }
                            } else if (!f.dirty && w.selected?.id != p.id && !f.separate) {
                                Secondary("Set as default") { w.switchProfile(p) }
                            }
                            Panel {
                                Line(Icons.Rounded.Refresh, "Refresh services & models", "Check the model list. Keep existing choices.") { discover() }
                                if (p.catalog.isNotEmpty()) {
                                    Rule(52)
                                    Line(Icons.Rounded.Info, "Reported capabilities") { serviceReport = true }
                                }
                            }
                        }
                    }
                    FormPage.Service -> {
                        if (f.service in listOf(Service.Chat, Service.Responses)) ChatFields(w, f)
                        else ServiceFields(w, p, p.settings.voice, f.service, false) { next ->
                            f.profile = p.withVoice(next)
                        }
                        val key = if (f.service == Service.ChatAudio) Service.Chat else f.service
                        val server = p.provider(f.service, w.profiles)
                        if (server == null || server.id == p.id) {
                            Panel { Setting("Request route", if (key in p.settings.overrides) "Custom" else "Default") { override = key } }
                        } else {
                            Caption("The request uses ${server.name}. Change its route and key under Servers & models.")
                        }
                        Primary("Done") { back() }
                        Caption("Use ${if (f.isNew) "Continue" else "Save changes"} on the model review to apply these choices.")
                    }
                    FormPage.Routes -> {
                        Caption("Each override has its own path, network trust and optional key. Changing one leaves the others alone.")
                        Panel {
                            routes.forEachIndexed { index, role ->
                                if (index > 0) Rule()
                                Setting(role.label, if (role in p.settings.overrides) "Custom" else "Default") { override = role }
                            }
                        }
                        Caption("Routes change the destination only. The server still needs to accept the selected protocol.")
                        Primary("Done") { back() }
                    }
                    FormPage.Tests -> {
                        TestControls(w, p, f.keys) { f.profile = w.addCheck(f.profile, it) }
                        Secondary("Done", action = ::back)
                    }
                }
                if (busy) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(if (job != null) "Finding models…" else "Saving…", Modifier.padding(start = 12.dp))
                    }
                    if (f.screen == FormPage.Review && job != null) Secondary("Cancel discovery", action = ::cancel)
                }
                if (f.error.isNotEmpty()) RevealResult(f.error) { Hint(f.error, error = true) }
            }
        }
    }
    override?.let { role -> OverrideSheet(w, f, role) { override = null } }
    if (serviceReport) Sheet("Capabilities", { serviceReport = false }) {
        ServiceReport(p)
        Caption("Reported roles are suggestions. Use Test services to check actual requests.")
    }
    if (discard) Confirm("Discard these changes?", "Unsaved choices and edited keys will be lost.", "Discard",
        { discard = false }, true) { if (welcome) w.startOffline() else w.back() }
    if (deleting) Confirm("Remove server?", "This removes unused credentials. Chats and other profiles that depend on this server must be handled first.",
        "Remove", { deleting = false }, true) { w.removeProfile(p); w.back() }
}

@Composable
private fun AddressFields(f: ServerForm, enabled: Boolean) {
    val p = f.profile
    val base = f.effectiveBase
    val original = f.original
    val saved = original != null && original.base == base && original.protocol == p.protocol && original.credential.isNotEmpty()
    if (!f.isNew) Field("Server name", p.name, enabled = enabled) { f.profile = p.copy(name = it.take(60)) }
    Field("Server address", p.base, Modifier.testTag("server-address"), "https://ai.example/v1", KeyboardType.Uri,
        enabled = enabled, change = { f.editAddress(it.take(2048)) })
    val parsed = remember(base, p.trusted) { runCatching { Destination.parse(base, p.trusted) }.getOrNull() }
    val discovery = remember(p) { runCatching { p.copy(base = base).resolve(Service.Models).url.toString() }.getOrNull() }
    if (discovery != null) Caption("Model list · GET $discovery")
    else if (p.base.isBlank()) Caption("Paste one address. Include any reverse proxy path.")
    val local = remember(base) {
        runCatching { Destination.parse(base, true) }.getOrNull()?.let { Destination.privateAddress(it.url.host) } == true
    }
    if (local && !p.base.trim().startsWith("https://", true)) {
        Panel {
            Toggle("Trust unencrypted LAN", p.trusted, Destination.WARNING, enabled) { f.editTrust(it) }
        }
    }
    if (parsed != null) LocalNetworkPermission(parsed.base, p.trusted)
    Field(if (saved) "Replace saved API key" else "API key (optional)", f.addressKey, secret = true,
        enabled = enabled && !f.clearKey,
        supporting = if (saved) "Leave blank to keep this key." else "Stored with Android Keystore.") {
        f.editedKey(it.take(8192))
    }
    if (saved) Panel { Toggle("Remove saved key", f.clearKey, enabled = enabled) { f.editedKey("", it) } }
    if (!f.isNew && base != original?.base)
        Hint("A new destination creates a separate profile. Existing chats and the old credentials stay on the original server.", warning = true)
}

@Composable
private fun ModelSummary(w: Workspace, p: Profile, split: Boolean, select: (Service) -> Unit) {
    val checks = p.currentChecks(w.profiles)
    val roles = p.mainRoles().drop(if (split) 1 else 0)
    Panel {
        roles.forEachIndexed { index, role ->
            if (index > 0) Rule()
            val model = p.selection(role)
            val check = checks.find { it.service == role }
            val supplier = p.provider(role, w.profiles)
            val source = supplier ?: p
            val available = remember(source, role) {
                source.catalog.count { it.evidence(role) in listOf(Evidence.Reported, Evidence.Used) }
            }
            val reported = supplier?.info(model)
            val voice = when (role) {
                Service.Speech -> p.settings.voice.ttsVoice
                Service.Realtime -> p.settings.voice.realtimeVoice
                else -> ""
            }
            val status = when {
                check != null -> check.shortResult()
                model.isEmpty() && available > 0 -> if (available == 1) "1 model listed" else "$available models listed"
                model.isEmpty() -> ""
                reported?.evidence(role) == Evidence.Used -> "Used here"
                reported?.evidence(role) == Evidence.Reported ->
                    if (reported.preferred) "Server preference · Not tested" else "Reported · Not tested"
                else -> "Selected · Not tested"
            }
            Row(Modifier.fillMaxWidth().clickable { select(role) }.heightIn(min = 64.dp)
                .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(p.roleTitle(role) + if (supplier != null && supplier.id != p.id) " · ${supplier.name}" else "",
                        style = fonts.bodySmall, color = colors.onSurfaceVariant)
                    Text(model.ifBlank { if (role in listOf(Service.Chat, Service.Responses)) "Choose model" else "Off · Choose model" },
                        style = fonts.bodyLarge, color = if (model.isBlank()) colors.primary else colors.onSurface)
                    if (model.isNotBlank() && voice.isNotBlank()) Text("Voice · $voice", style = fonts.bodyMedium)
                    if (status.isNotEmpty()) Text(status, style = fonts.bodySmall,
                        color = if (check?.passed == false) colors.error else colors.onSurfaceVariant)
                }
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.onSurfaceVariant)
            }
        }
    }
}
@Composable
fun ModelDetails(info: ModelInfo, close: () -> Unit) {
    fun flag(value: Boolean?) = when (value) { true -> "Yes"; false -> "No"; null -> "Unknown" }
    AlertDialog(onDismissRequest = close, title = { Text("Model details") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Text(info.id, style = fonts.titleMedium)
            Section("Reported by server")
            if (info.services.isNotEmpty()) Text(info.services.joinToString(" · ") { it.label })
            listOf("Vision" to info.image, "Audio input" to info.audio, "Reasoning" to info.reasoning,
                "Function calling" to info.tools, "Loaded" to info.loaded).forEach { (label, value) ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(label); Text(flag(value), color = colors.primary)
                }
            }
            info.context?.let { Text("Context window · $it tokens") }
            if (info.alternate.isNotEmpty()) Text("Alternate server profile only · " + info.alternate.joinToString())
            if (info.serverTools.isNotEmpty()) Text("Remote tools · " + info.serverTools.joinToString())
            Section("Observed in this app")
            Text(info.observed.joinToString(" · ").ifEmpty { "No successful requests yet." })
            Text("A successful request can still ignore optional controls. Audio input does not imply Realtime or speech synthesis.", color = colors.onSurfaceVariant, style = fonts.bodySmall)
        }
    }, confirmButton = { TextButton(close) { Text("Done") } })
}
