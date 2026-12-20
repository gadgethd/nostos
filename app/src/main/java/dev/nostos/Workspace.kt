package dev.nostos

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.*
import dev.nostos.core.*
import dev.nostos.data.*
import dev.nostos.net.*
import dev.nostos.tools.*
import dev.nostos.voice.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first

open class Nostos : Application() {
    open val workspace by lazy { Workspace(this) }
}

enum class Page { Welcome, Chat, History, Settings, Endpoints, Editor, Voice, VoiceSetup, Tools, Assistant }
data class Consent(val request: Approval, val decision: CompletableDeferred<Boolean>)

/** One foreground conversation at a time. All durable state goes through one ordered writer. */
@Stable
class Workspace(private val app: Application, private val db: History = History(app)) {
    private val vault = Vault(app)
    private val transport = Transport(access = { destination ->
        val granted = android.content.pm.PackageManager.PERMISSION_GRANTED
        requireSafe(app.checkSelfPermission(android.Manifest.permission.INTERNET) == granted,
            "Network access is off. Check this app’s Android permissions.")
        if (android.os.Build.VERSION.SDK_INT >= 37 && destination.localNetwork) {
            requireSafe(app.checkSelfPermission(android.Manifest.permission.ACCESS_LOCAL_NETWORK) == granted,
                "Local network access is off. Enable it in Nostos settings or the endpoint editor.")
        }
    }, vault = vault::get)
    private val mcp = McpClient(transport)
    private val engine = ChatEngine(transport)
    private val dbThread = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, error ->
        notify(failure(error))
    })
    private val notifications = MutableSharedFlow<String>(extraBufferCapacity = 6)
    val notices = notifications.asSharedFlow()
    fun notify(text: String) { notifications.tryEmit(text) }

    var ready by mutableStateOf(false)
        private set
    var page by mutableStateOf(Page.Welcome)
        private set
    var prefs by mutableStateOf(Preferences())
        private set
    var profiles by mutableStateOf(emptyList<Profile>())
        private set
    var chats by mutableStateOf(emptyList<Chat>())
        private set
    var chat by mutableStateOf<Chat?>(null)
        private set
    var messages by mutableStateOf(emptyList<Message>())
        private set
    var editing by mutableStateOf<Profile?>(null)
        private set
    var query by mutableStateOf("")
        private set
    var archived by mutableStateOf(false)
        private set
    var sending by mutableStateOf(false)
        private set
    var activity by mutableStateOf("")
        private set
    var consent by mutableStateOf<Consent?>(null)
        private set
    var voice by mutableStateOf(VoiceUi())
        private set
    var attachmentLoading by mutableStateOf(false)
        private set
    var switching by mutableStateOf(false)
        private set
    var pendingEditor by mutableStateOf(false)
        private set
    var startupError by mutableStateOf("")
        private set
    var assistantFileRequest by mutableStateOf(false)
    var pickingAssistantFile = false
    var inAssistant by mutableStateOf(false)
        private set
    private var session: VoiceSession? = null
    private var listenOnEntry = false
    private var answerJob: Job? = null
    private var activeMessage: String? = null
    private var searchJob: Job? = null
    private var lastPersist = 0L
    private var returnFromEditor = Page.Chat
    private var returnFromProfiles = Page.Settings
    private var returnFromVoiceSetup = Page.Settings
    private data class ReturnPoint(val page: Page, val chat: Chat?, val messages: List<Message>, val voice: VoiceUi)
    private var returnPoint: ReturnPoint? = null
    private var beforeAddingService: VoiceSettings? = null
    val addingService get() = returnFromEditor == Page.VoiceSetup && editing == null
    fun rememberVoiceForm(value: VoiceSettings) { beforeAddingService = value }
    val voiceDefault get() = profile?.takeUnless { chat?.realtime == true } ?: selected ?: profiles.singleOrNull()
    fun initialVoiceForm(): VoiceSettings = beforeAddingService ?: voiceDefault?.let { prefs.voice.suggest(it) } ?: prefs.voice
    private var activeEditorId = ""
    val profile get() = profiles.find { it.id == chat?.profileId }
    val selected get() = profiles.find { it.id == prefs.selected && it.model.isNotBlank() }
    val busy get() = sending || voice.active || switching || attachmentLoading
    val canSend get() = !busy && chat?.let { !it.archived && !it.realtime && (it.draft.isNotBlank() || it.attachment != null) } == true

    init {
        scope.launch {
            try {
                withContext(dbThread) {
                    db.recover()
                    val preferences = db.preferences()
                    val endpoints = db.profiles()
                    val last = db.chat(preferences.lastChat)?.takeIf { c -> !c.archived && endpoints.any { it.id == c.profileId } }
                    val history = last?.let { db.messages(it.id) }.orEmpty()
                    val all = db.list()
                    withContext(Dispatchers.Main.immediate) {
                        prefs = preferences
                        profiles = endpoints
                        chat = last
                        messages = history
                        chats = all
                        page = if (prefs.welcomeDone || profiles.isNotEmpty()) Page.Chat else Page.Welcome
                        if (chat == null) selected?.let { newChat(it) }
                    }
                }
            } catch (_: Exception) {
                startupError = "Local history could not be opened. No data has been cleared. Check storage and restart."
            }
            ready = true
        }
    }

    private fun write(action: () -> Unit) {
        scope.launch(dbThread) {
            try { action() }
            catch (_: Exception) { withContext(Dispatchers.Main) { notify("Local save failed. Check available storage.") } }
        }
    }
    fun preferences(p: Preferences) {
        prefs = p
        write { db.preferences(p) }
    }
    private fun rememberChat() {
        if (!inAssistant) preferences(prefs.copy(lastChat = chat?.id.orEmpty()))
    }
    fun startOffline() {
        preferences(prefs.copy(welcomeDone = true))
        page = Page.Chat
    }

    fun navigate(next: Page) {
        if (voice.active && next != Page.Voice) endVoice()
        if (next == Page.Endpoints) returnFromProfiles = page
        if (next == Page.VoiceSetup) {
            beforeAddingService = null
            returnFromVoiceSetup = page
        }
        if (next == Page.History) search("", false)
        listenOnEntry = next == Page.Voice && prefs.voice.handsFree && voiceReady() && !busy
        if (next == Page.Voice) voice = VoiceUi(handsFree = prefs.voice.handsFree)
        page = next
    }
    fun back() {
        when (page) {
            Page.Welcome, Page.Chat -> Unit
            Page.Editor -> { activeEditorId = ""; page = returnFromEditor }
            Page.Endpoints -> page = returnFromProfiles
            Page.Voice -> { endVoice(); page = Page.Chat }
            Page.VoiceSetup -> page = returnFromVoiceSetup
            Page.Assistant, Page.Tools -> page = Page.Settings
            Page.History, Page.Settings -> page = Page.Chat
        }
    }
    fun editProfile(p: Profile? = null) {
        returnFromEditor = page
        editing = p
        activeEditorId = uid()
        page = Page.Editor
    }

    suspend fun discover(p: Profile, newKey: String?): Profile {
        val dest = Destination.parse(p.base, p.trusted)
        val saved = profiles.firstOrNull {
            it.id == p.id && it.base == dest.base && it.protocol == p.protocol &&
                (newKey == null || it.credential.isEmpty() && newKey.isEmpty())
        }
        val input = p.copy(base = dest.base, credential = saved?.credential.orEmpty(),
            catalog = saved?.catalog.orEmpty(), directory = saved?.directory ?: Directory())
        return withContext(Dispatchers.IO) { transport.discover(input, newKey) }
    }

    suspend fun refreshServices(p: Profile): Profile {
        val fetched = discover(p, null)
        val current = profiles.firstOrNull { it.id == p.id && it.base == p.base &&
            it.credential == p.credential && it.gatewayCatalogs == p.gatewayCatalogs }
            ?: throw Problem("The endpoint changed. Reopen it to refresh.")
        val result = current.copy(catalog = fetched.catalog, directory = fetched.directory)
        val fresh = if (current == p) result else result.retainUsage(current)
        updateCatalog(fresh)
        return fresh
    }
    fun saveProfile(input: Profile, newKey: String?, asService: Boolean, setupVoice: Boolean = false, error: (String) -> Unit) {
        if (pendingEditor || busy) return
        val old = profiles.find { it.id == input.id }
        val editorId = activeEditorId
        pendingEditor = true
        scope.launch {
            try {
                val dest = Destination.parse(input.base, input.trusted)
                requireSafe(input.name.isNotBlank() && input.name.length <= 60 && input.name.none(Char::isISOControl), "Give this endpoint a short name.")
                requireSafe(asService || input.model.isNotBlank(), "Select a model or enter a model ID.")
                requireSafe(input.model.length <= 384 && input.model.none(Char::isISOControl), "Check the model ID.")
                val fork = old != null && (old.base != dest.base || old.protocol != input.protocol)
                val id = if (fork) uid() else input.id
                requireSafe(!prefs.hideHosts || profiles.none { it.id != id && it.name.equals(input.name.trim(), ignoreCase = true) },
                    "Use a unique endpoint name when addresses are hidden.")
                val prior = if (fork) null else old
                val saved = withContext(dbThread) {
                    val ref = if (newKey == null) prior?.credential.orEmpty()
                        else if (newKey.isBlank()) "" else vault.put(dest.base, newKey.trim())
                    val value = input.copy(id = id, name = input.name.trim(), base = dest.base, trusted = dest.plain,
                        model = if (asService) "" else input.model.trim(), credential = ref)
                    try { db.save(value) } catch (e: Exception) {
                        if (newKey != null) vault.delete(ref)
                        throw e
                    }
                    if (newKey != null) prior?.let { runCatching { vault.delete(it.credential) } }
                    value
                }
                profiles = profiles.filterNot { it.id == id } + saved
                preferences(prefs.copy(welcomeDone = true, selected = when {
                    !asService -> id
                    prefs.selected == id -> ""
                    else -> prefs.selected
                }))
                if (activeEditorId == editorId) {
                    if (asService) {
                        page = if (returnFromEditor == Page.Welcome) Page.Chat else returnFromEditor
                    } else if (returnFromEditor == Page.Endpoints && old != null && !fork) {
                        page = Page.Endpoints
                    } else newChat(saved)
                    if (setupVoice) {
                        navigate(Page.VoiceSetup)
                        rememberVoiceForm(prefs.voice.suggest(saved, replace = true))
                    }
                }
                if (fork) notify("Saved separately. Earlier conversations stay on their original endpoint.")
            } catch (e: Exception) {
                error(if (e is Problem) e.reason else "Could not store this endpoint. Check the API key and device storage.")
            } finally { pendingEditor = false }
        }
    }

    fun removeProfile(p: Profile) {
        if (busy) return
        scope.launch {
            val referenced = withContext(dbThread) {
                db.list().any { it.profileId == p.id } || db.list(archived = true).any { it.profileId == p.id }
            }
            if (referenced) {
                notify("Delete this endpoint’s conversations first, including archived chats. You can remove its key now.")
                return@launch
            }
            withContext(dbThread) {
                db.writableDatabase.delete("chats", "profileId=? AND title=? AND draft='' AND attachment IS NULL AND NOT EXISTS (SELECT 1 FROM messages WHERE chat=chats.id)",
                    arrayOf(p.id, "New conversation"))
                db.deleteProfile(p.id)
                vault.delete(p.credential)
            }
            if (chat?.profileId == p.id) { chat = null; messages = emptyList() }
            profiles = profiles.filterNot { it.id == p.id }
            val voice = prefs.voice.copy(prewarm = prefs.voice.prewarm.filterNot { it.profileId == p.id }.toSet())
            preferences(prefs.copy(selected = prefs.selected.takeUnless { it == p.id }.orEmpty(),
                lastChat = chat?.id.orEmpty(), voice = voice))
        }
    }

    fun choose(p: Profile, model: String) {
        if (busy || model.isBlank() || model.length > 384 || model.any(Char::isISOControl)) return
        val updated = profiles.find { it.id == p.id }?.copy(model = model.trim()) ?: return
        profiles = profiles.map { if (it.id == p.id) updated else it }
        write { db.save(updated) }
        preferences(prefs.copy(selected = p.id))
        if (chat?.profileId != p.id || chat?.model != model || chat?.realtime == true || chat?.archived == true)
            newChat(updated)
        else page = Page.Chat
    }
    private fun updateCatalog(fresh: Profile) {
        profiles = profiles.map { if (it.id == fresh.id) fresh else it }
        write { db.save(fresh) }
    }
    fun newChat(p: Profile? = selected, model: String = p?.model.orEmpty(), realtime: Boolean = false) {
        if (busy) return
        if (p == null || model.isBlank()) {
            if (!inAssistant) editProfile()
            return
        }
        val old = chat
        if (old != null && messages.isEmpty() && old.draft.isEmpty() && old.attachment == null &&
            old.title == "New conversation" && !old.pinned && !old.archived) write { db.delete(old.id) }
        val created = Chat(profileId = p.id, model = model, controls = Controls(
            calculator = prefs.defaultCalc, panel = prefs.defaultPanel, device = prefs.defaultDevice), realtime = realtime)
        chat = created
        messages = emptyList()
        write { db.create(created) }
        rememberChat()
        if (!realtime && !inAssistant) page = Page.Chat
        refresh()
    }
    fun open(id: String, after: () -> Unit = {}) {
        if (busy) return
        switching = true
        scope.launch {
            try {
                val pair = withContext(dbThread) { db.chat(id) to db.messages(id) }
                val c = pair.first ?: return@launch
                chat = c
                messages = pair.second
                rememberChat()
                page = Page.Chat
                after()
            } finally { switching = false }
        }
    }

    fun search(filter: String, showArchived: Boolean = archived) {
        query = filter
        archived = showArchived
        refresh()
    }
    fun refresh() {
        searchJob?.cancel()
        val q = query
        val flag = archived
        searchJob = scope.launch {
            if (q.isNotEmpty()) delay(120)
            chats = withContext(dbThread) { db.list(q, flag) }
        }
    }
    fun change(id: String, transform: (Chat) -> Chat) {
        if (busy) return
        if (id == chat?.id) {
            val c = transform(requireNotNull(chat))
            chat = c
            write { db.change(c) }
            if (c.archived && page == Page.Chat) {
                chat = null
                messages = emptyList()
                rememberChat()
                if (selected != null) newChat()
            }
            refresh()
        } else scope.launch {
            withContext(dbThread) { db.chat(id)?.let { db.change(transform(it)) } }
            refresh()
        }
    }
    fun remove(id: String) {
        if (busy) return
        write { db.delete(id) }
        if (id == chat?.id) {
            chat = null
            messages = emptyList()
            rememberChat()
            if (page == Page.Chat && selected != null) newChat()
        }
        refresh()
    }
    fun draft(text: String) {
        val c = chat ?: return
        if (text.length > 64_000) { notify("Draft limit reached. Your existing text is saved."); return }
        val time = now()
        chat = c.copy(draft = text, updated = time)
        write { db.draft(c.id, text, time) }
    }
    fun attach(uri: Uri) {
        val protocol = profile?.protocol ?: return
        val id = chat?.id ?: return
        if (busy) return
        attachmentLoading = true
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) { Attachments.load(app.contentResolver, uri, protocol) }
                if (chat?.id == id) {
                    val updated = requireNotNull(chat).copy(attachment = file, updated = now())
                    chat = updated
                    write { db.change(updated) }
                }
            } catch (e: Exception) { notify(failure(e)) }
            finally { attachmentLoading = false }
        }
    }
    fun export(uri: Uri) {
        val c = chat ?: return
        val entries = messages
        scope.launch(Dispatchers.IO) {
            try {
                requireSafe(uri.scheme == "content", "Choose an Android document provider.")
                val stream = app.contentResolver.openOutputStream(uri, "wt") ?: throw Problem("No write access.")
                exportChat(c, entries, stream)
                notify("Conversation exported.")
            } catch (_: Exception) { notify("Export failed. Check the selected destination.") }
        }
    }

    /** Editing and retrying always create a sibling. The original remains intact. */
    fun branch(at: Message, edit: Boolean = false, retry: Boolean = false) {
        val c = chat ?: return
        if (busy || c.realtime) return
        val pos = messages.indexOfFirst { it.id == at.id }
        if (pos < 0) return
        val user = if (at.role == Role.User) at else messages.take(pos).lastOrNull { it.role == Role.User } ?: return
        val prefix = if (retry || edit) messages.takeWhile { it.id != user.id } else messages.take(pos + 1)
        val initial = prefix.map { it.copy(id = uid()) }
        val sibling = c.copy(id = uid(), updated = now(), parent = c.id, title = "Branch · " + c.title.take(55),
            pinned = false, archived = false, draft = if (retry || edit) user.text else "",
            attachment = if (retry || edit) user.file else null, retryTurn = if (retry || edit) user.turnId else "")
        chat = sibling
        messages = initial
        write { db.create(sibling, initial) }
        rememberChat()
        refresh()
        if (retry) send()
    }

    private val approve: Approve = { request ->
        withContext(Dispatchers.Main.immediate) {
            val choice = Consent(request, CompletableDeferred())
            consent = choice
            try { choice.decision.await() }
            finally { if (consent === choice) consent = null }
        }
    }

    private fun kit(c: Chat) = ToolKit(c.controls, prefs.mcp, mcp, approve, db::claim,
        DeviceMcp(c.controls, messages, transport::page))
    private fun observe(p: Profile, model: String, service: Service, voiceId: String = "", details: Set<String> = emptySet()) {
        val current = profiles.find { it.id == p.id && it.base == p.base && it.credential == p.credential } ?: return
        val fresh = current.recordUse(model, service, voiceId, details)
        if (fresh != current) updateCatalog(fresh)
    }

    private fun updateMessage(m: Message, force: Boolean = true) {
        val index = messages.indexOfFirst { it.id == m.id }
        if (index < 0) return
        messages = messages.toMutableList().apply { set(index, m) }
        val clock = now()
        if (force || clock - lastPersist >= 350) {
            lastPersist = clock
            write { db.editMessage(m) }
        }
    }

    fun send() {
        if (!canSend) return
        val c = chat ?: return
        answerJob = scope.launch {
            try { generate(c.draft, false) }
            catch (_: CancellationException) { /* The stored answer carries the final status. */ }
            catch (_: Exception) { /* The failure is displayed inline. */ }
        }
    }
    fun stop() {
        answerJob?.cancel()
        if (voice.active) session?.interrupt()
    }
    private fun title(c: Chat, text: String, file: Attachment?): String = if (c.title != "New conversation") c.title else
        text.trim().replace(Regex("\\s+"), " ").take(60).ifBlank { file?.name ?: "Voice conversation" }

    private suspend fun generate(text: String, spoken: Boolean): Message {
        val c = requireNotNull(chat)
        val endpoint = requireNotNull(profile)
        val file = if (spoken) null else c.attachment
        val user = Message(role = Role.User, text = text.trim(), file = file, voice = spoken,
            turnId = if (spoken) voice.turnId.ifBlank { uid() } else c.retryTurn.ifBlank { uid() })
        val pending = Message(role = Role.Assistant, status = Status.Writing, voice = spoken, turnId = user.turnId)
        val changed = c.copy(updated = now(), title = title(c, user.text, file),
            draft = if (spoken) c.draft else "", attachment = if (spoken) c.attachment else null,
            retryTurn = if (spoken) c.retryTurn else "")
        val history = messages + user
        val registry = kit(c)
        sending = true
        activity = "Connecting"
        activeMessage = pending.id
        chat = changed
        messages = history + pending
        var saved = false
        try {
            withContext(NonCancellable + dbThread) { db.append(changed, listOf(user, pending)) }
            saved = true
            refresh()
            val result = withContext(Dispatchers.IO) {
                engine.generate(endpoint, c, history, pending, registry) { progress ->
                    scope.launch {
                        if (activeMessage == pending.id) {
                            activity = progress.activity
                            updateMessage(progress.message, progress.activity == "Using a tool" || progress.activity == "Waiting for reply")
                        }
                    }
                }
            }
            val final = if (spoken) result.message.copy(status = Status.Playing) else result.message
            updateMessage(final)
            observe(endpoint, c.model, endpoint.protocol.service, details = result.observed)
            return final
        } catch (e: Exception) {
            if (!saved) {
                chat = c
                messages = history.dropLast(1)
                notify("Could not save the message. Nothing was sent.")
            } else {
                val latest = messages.firstOrNull { it.id == pending.id } ?: pending
                val cancelled = e is CancellationException
                updateMessage(latest.copy(status = when {
                    spoken -> Status.Interrupted
                    cancelled -> Status.Stopped
                    else -> Status.Failed
                }, note = if (cancelled) "Stopped. The server may have received this turn." else failure(e),
                    cards = latest.cards.map { if (it.result.isEmpty() && !it.server) it.copy(stage = "Interrupted") else it }))
            }
            throw e
        } finally {
            activeMessage = null
            sending = false
            activity = ""
            refresh()
        }
    }

    private fun voiceWrite(m: Message) {
        val c = chat ?: return
        val exists = messages.any { it.id == m.id }
        if (exists) {
            updateMessage(m, m.status != Status.Playing || m.cards.isNotEmpty())
            if (m.role == Role.User && c.title == "Voice message" && m.note.isBlank()) {
                val updated = c.copy(title = m.text.take(60))
                chat = updated
                write { db.change(updated) }
            }
        } else {
            val updated = c.copy(title = title(c, m.text, null), updated = now())
            chat = updated
            messages = messages + m
            write { db.append(updated, listOf(m)) }
            refresh()
        }
    }

    fun voiceReady(): Boolean {
        val v = prefs.voice
        return if (v.mode == VoiceMode.Realtime) profiles.any { it.id == v.realtime } && v.realtimeModel.isNotBlank()
            else v.hasSpeechModel && profiles.any { it.id == v.tts } && profiles.any { it.id == v.stt } && (!v.chatAudio || v.sttModel.isNotBlank()) &&
                profile != null && chat?.realtime == false && chat?.archived == false
    }
    suspend fun previewVoice(v: VoiceSettings) {
        val server = profiles.firstOrNull { it.id == v.tts } ?: throw Problem("Select a speech endpoint.")
        requireSafe(v.hasSpeechModel, "Choose a speech model.")
        withTimeoutOrNull(30_000) {
            playSample(app) { audio ->
                withContext(Dispatchers.IO) {
                    Speech(transport).synthesize(server,
                        v.copy(ttsModel = v.ttsModel.trim(), ttsVoice = v.ttsVoice.trim()),
                        "Your voice is ready.", audio)
                }
            }
            true
        } ?: throw Problem("Speech preview timed out.")
        observe(server, v.ttsModel.trim(), Service.Speech, v.ttsVoice.trim())
    }

    fun voicePermissionDenied() {
        voice = voice.copy(note = "Microphone access is off. Grant permission in Android settings to start a call.",
            phase = Phase.Disconnected, active = false, needsMicrophonePermission = true)
    }
    /** Consume a deliberate entry once, never on recomposition, resume or a call ending. */
    fun consumeVoiceEntry(): Boolean {
        if (!listenOnEntry) return false
        listenOnEntry = false
        return (inAssistant || page == Page.Voice) && prefs.voice.handsFree && voiceReady() && !busy
    }

    fun startVoice() {
        listenOnEntry = false
        if (busy || !voiceReady()) return
        val v = prefs.voice
        if (v.mode == VoiceMode.Realtime) {
            val provider = profiles.first { it.id == v.realtime }
            newChat(provider, v.realtimeModel, realtime = true)
        }
        val c = requireNotNull(chat)
        val cfg = VoiceConfig(v, c, requireNotNull(profile), profiles.find { it.id == v.stt }, profiles.find { it.id == v.tts })
        session = VoiceSession(scope, cfg, AudioDevice(app), transport, kit(c), object : VoiceJournal {
            override fun write(message: Message) = voiceWrite(message)
            override fun used(server: Profile, service: Service, model: String, voice: String) =
                observe(server, model, service, voice)
            override suspend fun generate(text: String) = generate(text, true)
        }, { voice = it }).also { it.start() }
    }
    fun endVoice() { listenOnEntry = false; session?.end(); session = null }
    fun mute() { session?.mute() }
    fun push() { session?.push() }
    fun release() { session?.releasePush() }
    fun cancelPush() { session?.cancelPush() }
    fun reviewTranscript(text: String?) { session?.reviewTranscript(text) }
    fun route(id: Int) { session?.selectRoute(id) }
    fun interruption() { session?.interrupt() }
    fun toggleHands() {
        if (voice.active) return
        val next = prefs.voice.copy(handsFree = !prefs.voice.handsFree)
        preferences(prefs.copy(voice = next))
        voice = voice.copy(handsFree = next.handsFree)
    }

    suspend fun inspectMcp(url: String, lan: Boolean, key: String): List<ExternalTool> = withContext(Dispatchers.IO) {
        mcp.discover(url, lan, "", key.trim())
    }
    suspend fun connectMcp(url: String, lan: Boolean, key: String, reviewed: List<ExternalTool>) {
        val dest = Destination.parse(url, lan)
        val old = prefs.mcp
        val ref = withContext(dbThread) { if (key.isBlank()) "" else vault.put(dest.base, key.trim()) }
        preferences(prefs.copy(mcp = McpConnection(dest.base, dest.plain, ref, reviewed)))
        if (old != null) write { vault.delete(old.credential) }
    }
    fun removeMcp() {
        val old = prefs.mcp ?: return
        preferences(prefs.copy(mcp = null))
        write { vault.delete(old.credential) }
    }

    fun beginAssistant(fromShortcut: Boolean = false) {
        if (inAssistant || !ready || busy || pendingEditor) return
        returnPoint = ReturnPoint(page, chat, messages, voice)
        inAssistant = true
        chat = null
        messages = emptyList()
        voice = VoiceUi(handsFree = prefs.voice.handsFree)
        selected?.let { newChat(it) }
        listenOnEntry = fromShortcut && prefs.voice.handsFree && voiceReady()
    }

    fun closeAssistant(expand: Boolean) {
        val prior = returnPoint ?: return
        returnPoint = null
        endVoice()
        assistantFileRequest = false
        pickingAssistantFile = false
        if (expand) {
            inAssistant = false
            page = if (chat == null && !prefs.welcomeDone) Page.Welcome else Page.Chat
            rememberChat()
            refresh()
            return
        }
        // Dismissal cancels the foreground request, including any pending consent.
        // Let its final receipt reach history before restoring the caller's draft.
        if (sending) stop()
        scope.launch {
            if (sending) snapshotFlow { sending }.first { !it }
            chat?.takeIf { messages.isEmpty() && it.draft.isBlank() && it.attachment == null }?.let { empty ->
                write { db.delete(empty.id) }
            }
            chat = prior.chat
            messages = prior.messages
            page = prior.page
            voice = prior.voice
            inAssistant = false
            refresh()
        }
    }
}
