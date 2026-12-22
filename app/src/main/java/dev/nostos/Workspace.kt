package dev.nostos

import android.app.Application
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteFullException
import android.net.Uri
import androidx.compose.runtime.*
import dev.nostos.core.*
import dev.nostos.data.*
import dev.nostos.net.*
import dev.nostos.tools.*
import dev.nostos.voice.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first

open class Nostos : Application() {
    open val workspace by lazy { Workspace(this) }
    override fun onCreate() {
        super.onCreate()
        // A camera app can outlive this process. Never recover or attach a raw capture on restart.
        cacheDir.resolve("camera").listFiles()?.forEach { it.delete() }
    }
}

enum class Page { Welcome, Chat, History, Settings, Endpoints, Editor, Voice, VoiceSetup, Tools, Assistant }
enum class Section { Overview, Appearance, Chat, Privacy, About }
data class Consent(val request: Approval, val decision: CompletableDeferred<Boolean>)
class Confirmation(val title: String, val details: String, val action: String, val accept: () -> Unit)

/** One foreground conversation at a time. All durable state goes through one ordered writer. */
@Stable
class Workspace internal constructor(
    private val app: Application,
    private val db: History = History(app),
    private val deviceFactory: () -> VoiceDevice = { AudioDevice(app) },
    private val lookupRequest: (suspend (okhttp3.HttpUrl, org.json.JSONObject?) -> org.json.JSONObject)? = null,
    pageRequest: (suspend (okhttp3.HttpUrl) -> PageBody)? = null,
) {
    internal val phone = AndroidPhone()
    private val reminders = Reminders(app, db)
    private val vault = Vault(app)
    private fun checkAccess(destination: Destination) {
        val granted = PackageManager.PERMISSION_GRANTED
        requireSafe(app.checkSelfPermission(android.Manifest.permission.INTERNET) == granted,
            "Network access is off. Check this app’s Android permissions.")
        if (android.os.Build.VERSION.SDK_INT >= 37 && destination.localNetwork) {
            requireSafe(app.checkSelfPermission(android.Manifest.permission.ACCESS_LOCAL_NETWORK) == granted,
                "Local network access is off. Enable it in Nostos settings or the server editor.")
        }
    }
    private val transport = Transport(::checkAccess, vault::get)
    private fun previewTransport(keys: KeyEdits) = if (keys.dirty) Transport(::checkAccess) { base, ref ->
        keys.get(base, ref, vault)
    } else transport
    private val mcp = McpClient(transport)
    private fun live(rule: ToolPolicy, provider: SearchProvider = rule.searchProvider) =
        LiveInformation(lookupRequest ?: { url, args ->
            when (url.toString()) {
                PARALLEL_ENDPOINT -> mcp.search(requireNotNull(args), rule.parallelCredential)
                SEARCH_ENDPOINT -> transport.lookup(url, args, rule.firecrawlCredential)
                else -> transport.lookup(url, args)
            }
        }, phone::position, provider = provider)
    private val readPage: suspend (okhttp3.HttpUrl) -> PageBody = pageRequest ?: transport::page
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
    var pendingPick by mutableStateOf<Pick?>(null)
    var pickerChat = ""
    var capture: java.io.File? = null
    var assistantTyping by mutableStateOf(false)
    var pickingAssistantFile = false
    var inAssistant by mutableStateOf(false)
        private set
    private var session: VoiceSession? = null
    private var listenOnEntry by mutableStateOf(false)
    val voiceEntryPending get() = listenOnEntry
    private var answerJob: Job? = null
    private var activeMessage: String? = null
    private var searchJob: Job? = null
    private var lastPersist = 0L
    private var returnFromEditor = Page.Chat
    private var returnFromProfiles = Page.Settings
    private var returnFromVoiceSetup = Page.Settings
    private var returnFromTools = Page.Settings
    private data class ReturnPoint(
        val page: Page, val chat: Chat?, val messages: List<Message>, val voice: VoiceUi,
        val claims: MutableSet<String>, val prompt: Confirmation?
    )
    private var returnPoint: ReturnPoint? = null
    private var voiceForm: VoiceForm? = null
    val addingService get() = returnFromEditor == Page.VoiceSetup && editing == null
    fun voiceForm(owner: Profile, model: String): VoiceForm {
        voiceForm?.takeIf { it.owner == owner.id }?.let { return it }
        return VoiceForm(owner.id, owner.settings.voice, model, listeningRequested).also {
            voiceForm = it
            listeningRequested = false
        }
    }
    private var targetId by mutableStateOf("")
    val target get() = profiles.find { it.id == targetId } ?: selected ?: profile ?: profiles.singleOrNull()
    val voiceDefault get() = target
    val voiceSettings get() = (profile ?: selected)?.settings?.voice ?: VoiceSettings()
    private var activeEditorId = ""
    private var draftServer: ServerForm? = null
    fun editor(): ServerForm {
        draftServer?.let { return it }
        val name = if (profiles.isEmpty()) "Home server" else generateSequence(1) { it+1 }
            .map { "Server $it" }.first { candidate -> profiles.none { it.name.equals(candidate, true) } }
        return ServerForm(editing, editorRole, name, addingService).also { draftServer = it }
    }
    val profile get() = profiles.find { it.id == chat?.profileId }
    val selected get() = profiles.find { it.id == prefs.selected }
    val policy get() = profile?.settings?.tools ?: ToolPolicy()
    val busy get() = sending || voice.active || switching || attachmentLoading || dictation.active || playing.isNotBlank()
    val canSend get() = !busy && profile != null && chat?.let {
        !it.archived && it.model.isNotBlank() && (it.draft.isNotBlank() || it.attachment != null) &&
            !(it.attachment?.kind == Kind.Image && profile?.info(it.model)?.image == false)
    } == true
    var confirmation by mutableStateOf<Confirmation?>(null)
        private set
    var setupOffer by mutableStateOf(false)
        private set
    var editorRole by mutableStateOf<Service?>(null)
        private set
    var section by mutableStateOf(Section.Overview)
    var listeningRequested by mutableStateOf(false)
    var wantKeyboard by mutableStateOf(false)
    var introPlayed = false
    var recordings by mutableStateOf(emptyList<Recording>())
        private set
    val audioBytes get() = recordings.sumOf { it.bytes }
    val audioLimit get() = prefs.audioLimitMiB.toLong() * 1024 * 1024
    var playing by mutableStateOf("")
        private set
    private var playback: Job? = null
    private var claims: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val dictation = Dictation(app, scope, transport, deviceFactory) { id, text ->
        chat?.takeIf { it.id == id }?.let {
            draft(if (it.draft.isBlank()) text else it.draft.trimEnd() + " " + text)
            wantKeyboard = true
        }
    }

    init { openHistory() }

    fun retryHistory() {
        if (ready && startupError.isNotEmpty()) openHistory()
    }

    private fun openHistory() {
        val retry = startupError.isNotEmpty()
        ready = false
        startupError = ""
        scope.launch {
            try {
                withContext(dbThread) {
                    if (retry) db.close()
                    db.recover()
                    // Reconcile overdue local alerts after a force-stop. Never block history on notification access.
                    runCatching { reminders.deliver() }
                    val preferences = db.preferences()
                    val endpoints = db.profiles()
                    db.audio.recover(preferences.audioLimitMiB.toLong() * 1024 * 1024)
                    val clips = db.audio.entries()
                    val last = db.chat(preferences.lastChat)?.takeIf { c -> !c.archived && endpoints.any { it.id == c.profileId } }
                    val history = last?.let { db.messages(it.id) }.orEmpty()
                    val all = db.list()
                    withContext(Dispatchers.Main.immediate) {
                        prefs = preferences
                        profiles = endpoints
                        chat = last?.writable()
                        messages = history
                        chats = all
                        recordings = clips
                        page = if (prefs.welcomeDone || profiles.isNotEmpty()) Page.Chat else Page.Welcome
                        if (chat == null) selected?.let { newChat(it) }
                    }
                }
            } catch (e: Exception) {
                startupError = when (e) {
                    is SQLiteDatabaseCorruptException -> "Android reported damage to the local history file. Nostos kept the file. Avoid clearing app storage if you need to recover it."
                    is SQLiteFullException -> "Your phone is out of storage. Free up some space without clearing Nostos data, then try again."
                    else -> "Check available storage and try again. Nostos hasn’t reset your history."
                }
            }
            ready = true
        }
    }

    /** v2 Realtime threads had no text model. Keep their owner and require confirmation on handoff. */
    private fun Chat.writable(): Chat {
        if (!realtime) return this
        val old = profiles.find { it.id == profileId }
        return copy(model = old?.model.orEmpty(), realtime = false, sourceProfile = "legacy-voice")
    }

    private fun write(action: () -> Unit) {
        scope.launch(dbThread) {
            try { action() }
            catch (_: Exception) { withContext(Dispatchers.Main) { notify("Local save failed. Check available storage.") } }
        }
    }
    private fun store(c: Chat) { if (!c.temporary) write { db.change(c) } }
    fun preferences(p: Preferences) {
        prefs = p
        write { db.preferences(p) }
    }
    private fun rememberChat() {
        if (!inAssistant) preferences(prefs.copy(lastChat = chat?.takeUnless { it.temporary }?.id.orEmpty()))
    }
    fun startOffline() {
        draftServer = null
        preferences(prefs.copy(welcomeDone = true))
        page = Page.Chat
    }

    fun confirm(title: String, details: String, action: String, next: () -> Unit) {
        confirmation = Confirmation(title, details, action, next)
    }
    fun decide(accept: Boolean) {
        val prompt = confirmation ?: return
        confirmation = null
        if (accept) prompt.accept()
    }

    fun navigate(next: Page, owner: Profile? = null) {
        if (next != Page.Voice) endVoice()
        stopPlayback()
        dictation.cancel()
        dictation.dismissError()
        wantKeyboard = false
        when (next) {
            Page.Settings -> { section = Section.Overview; targetId = owner?.id ?: selected?.id.orEmpty() }
            Page.Endpoints -> returnFromProfiles = page
            Page.Tools, Page.VoiceSetup -> {
                targetId = (owner ?: if (page == Page.Settings) selected else profile ?: selected)?.id.orEmpty()
                if (next == Page.Tools) returnFromTools = page
                else {
                    voiceForm = null
                    returnFromVoiceSetup = page
                }
            }
            Page.History -> search("", false)
            Page.Voice -> {
                if (chat == null && selected != null) newChat()
                listenOnEntry = voiceSettings.handsFree && voiceReady() && !busy
                voice = VoiceUi(handsFree = voiceSettings.handsFree)
            }
            else -> Unit
        }
        page = next
    }
    fun back() {
        if (pendingEditor) return
        dictation.cancel()
        stopPlayback()
        when (page) {
            Page.Welcome, Page.Chat -> Unit
            Page.Editor -> { draftServer = null; activeEditorId = ""; page = returnFromEditor }
            Page.Endpoints -> page = returnFromProfiles
            Page.Voice -> type(false)
            Page.VoiceSetup -> { voiceForm = null; page = returnFromVoiceSetup }
            Page.Assistant -> { page = if (setupOffer) Page.Chat else Page.Settings; setupOffer = false }
            Page.Tools -> page = returnFromTools
            Page.Settings -> if (section == Section.Overview) page = Page.Chat else section = Section.Overview
            Page.History -> page = Page.Chat
        }
    }
    fun editProfile(p: Profile? = null, role: Service? = null) {
        returnFromEditor = page
        draftServer = null
        editing = p
        editorRole = role
        activeEditorId = uid()
        page = Page.Editor
    }

    fun prepare(input: Profile, keys: KeyEdits) = keys.prepare(input, profiles.find { it.id == input.id })

    suspend fun discover(input: Profile, keys: KeyEdits = KeyEdits()): Profile {
        val p = prepare(input, keys)
        return withContext(Dispatchers.IO) { previewTransport(keys).discover(p) }
    }

    suspend fun checkService(input: Profile, role: Service, keys: KeyEdits = KeyEdits()): Check {
        val p = prepare(input, keys)
        return ServiceChecks(previewTransport(keys)).check(p, profiles, role)
    }

    fun addCheck(p: Profile, check: Check): Profile {
        val recent = (p.settings.checks.filterNot { it.service == check.service } + check)
        return p.copy(settings = p.settings.copy(checks = recent))
    }
    fun recordCheck(id: String, check: Check) {
        val p = profiles.find { it.id == id } ?: return
        val fresh = addCheck(p, check)
        if (check in fresh.currentChecks(profiles)) updateCatalog(fresh)
    }
    suspend fun refreshServices(p: Profile): Profile {
        val fetched = discover(p)
        val current = profiles.firstOrNull { it.id == p.id && it.binding(Service.Models) == p.binding(Service.Models) }
            ?: throw Problem("The server changed. Reopen it to refresh.")
        val result = current.copy(catalog = fetched.catalog, directory = fetched.directory).retainUsage(current)
        updateCatalog(result)
        return result
    }

    fun saveProfile(input: Profile, keys: KeyEdits, asService: Boolean, error: (String) -> Unit) {
        if (pendingEditor || busy) return
        val old = profiles.find { it.id == input.id }
        val editorId = activeEditorId
        pendingEditor = true
        scope.launch {
            try {
                val p = prepare(input, keys)
                requireSafe(p.name.isNotBlank() && p.name.length <= 60 && p.name.none(Char::isISOControl), "Give this server a short name.")
                requireSafe(asService || p.model.validId(), "Select a chat model or enter its ID.")
                requireSafe(p.model.isBlank() || p.model.validId(), "Check the model ID.")
                p.settings.voice.validate()
                val fork = old != null && (old.base != p.base || old.protocol != p.protocol ||
                    old.resolve(old.protocol.service).url != p.resolve(p.protocol.service).url || old.model.isNotBlank() && asService)
                requireSafe(profiles.none { (fork || it.id != p.id) && it.name.equals(p.name.trim(), ignoreCase = true) },
                    if (fork) "Use a new name. This change creates a separate server to protect earlier chats."
                    else "Another server has that name. Choose a unique name.")
                val peers = profiles
                val prepared = p.copy(name = p.name.trim(), model = if (asService) "" else p.model.trim())
                val saved = withContext(dbThread) { keys.store(db, vault, prepared, peers, fork) }
                val first = !prefs.welcomeDone
                profiles = profiles.filterNot { it.id == saved.id } + saved
                val use = (selected == null && !addingService && (!asService || saved.settings.voice.realtimeModel.isNotBlank())) ||
                    selected?.let { it.model.isBlank() && !asService } == true
                preferences(prefs.copy(welcomeDone = true, selected = if (use) saved.id else prefs.selected))
                if (activeEditorId == editorId) {
                    draftServer = null
                    if (use) applyDefaultToHome(saved)
                    else if (saved.id == chat?.profileId && isBlankChat() && old?.model == chat?.model && old?.model != saved.model)
                        choose(saved, saved.model)
                    page = when {
                        first -> { setupOffer = true; Page.Assistant }
                        returnFromEditor == Page.Welcome -> Page.Chat
                        else -> returnFromEditor
                    }
                    if (fork) notify("Saved separately. Earlier chats keep their original server.")
                    else if (!use && old == null && !asService) notify("Server saved. Switch the default under Servers.")
                }
            } catch (e: Exception) {
                error(if (e is Problem) e.reason else "Could not save this server. Check the key and device storage.")
            } finally { pendingEditor = false }
        }
    }

    fun removeProfile(p: Profile) {
        if (busy || pendingEditor) return
        if (profiles.any { it.id != p.id && with(it.settings.voice) { p.id in listOf(stt, tts, realtime) } }) {
            notify("Another profile uses this server for voice. Disconnect that service first.")
            return
        }
        if (chat?.let { it.profileId == p.id && it.temporary && !isBlankChat() } == true) {
            notify("End the temporary conversation first.")
            return
        }
        switching = true
        scope.launch {
            try {
                val others = profiles.filterNot { it.id == p.id }
                val removed = withContext(dbThread) {
                    if ((db.list() + db.list(archived = true)).any { it.profileId == p.id }) false else {
                        db.writableDatabase.delete("chats", "profileId=? AND title=? AND draft='' AND attachment IS NULL AND pinned=0 AND NOT EXISTS (SELECT 1 FROM messages WHERE chat=chats.id)",
                            arrayOf(p.id, "New conversation"))
                        reminders.removeProfile(p.id)
                        vault.forgetUnused(p, others)
                        true
                    }
                }
                if (!removed) {
                    notify("Delete this server’s chats first, including archived chats. You can remove its key now.")
                    return@launch
                }
                if (chat?.profileId == p.id) { chat = null; messages = emptyList() }
                profiles = others
                preferences(prefs.copy(selected = prefs.selected.takeUnless { it == p.id }.orEmpty(),
                    lastChat = chat?.takeUnless { it.temporary }?.id.orEmpty()))
            } finally { switching = false }
        }
    }

    private fun updateCatalog(fresh: Profile) {
        profiles = profiles.map { if (it.id == fresh.id) fresh else it }
        write { db.save(fresh) }
    }
    fun saveVoice(p: Profile, voice: VoiceSettings, model: String = p.model) {
        val owner = profiles.find { it.id == p.id } ?: return
        val result = owner.copy(model = model).withVoice(voice)
        updateCatalog(result.copy(settings = result.settings.copy(checks = result.currentChecks(profiles))))
        if (profile?.id == p.id && !this.voice.active) this.voice = VoiceUi(handsFree = voice.handsFree)
    }
    fun tools(p: Profile, policy: ToolPolicy) {
        val owner = profiles.find { it.id == p.id } ?: return
        updateCatalog(owner.withTools(policy))
    }
    internal suspend fun saveSearch(owner: Profile, provider: SearchProvider, newKey: String, remove: Boolean) {
        requireSafe(!busy && !pendingEditor && owner in profiles, "Reopen settings before saving.")
        val old = owner.settings.tools
        val value = newKey.trim()
        requireSafe(value.length <= 8192 && value.all { it.code in 33..126 }, "Check the search key.")
        pendingEditor = true
        try {
            withContext(NonCancellable) {
                val saved = withContext(dbThread) {
                    val endpoint = when (provider) {
                        SearchProvider.Parallel -> PARALLEL_ENDPOINT
                        SearchProvider.Firecrawl -> SEARCH_ENDPOINT
                    }
                    val reference = if (value.isNotEmpty()) vault.put(Destination.parse(endpoint, false).base, value)
                        else if (remove) "" else old.credentialFor(provider)
                    try {
                        owner.withTools(old.withSearch(provider, reference)).also(db::save)
                    } catch (e: Exception) {
                        if (value.isNotEmpty()) vault.delete(reference)
                        throw e
                    }
                }
                val updated = profiles.map { if (it.id == owner.id) saved else it }
                profiles = updated
                withContext(dbThread) { vault.forgetUnused(owner, updated) }
            }
        } finally { pendingEditor = false }
    }

    /** One explicit choice can enable tools on a profile and its visible chat. Never touch other chats. */
    fun assistantTools(owner: Profile, enable: Set<Ability>, applyHere: Boolean) {
        if (busy || pendingEditor || profiles.none { it == owner }) return
        val old = owner.settings.tools
        val removed = old.assistant - enable
        tools(owner, old.copy(assistant = enable, offerAssistant = false))
        val c = chat?.takeIf { it.profileId == owner.id } ?: return
        val add = if (applyHere) enable - old.assistant else emptySet()
        if (removed.isNotEmpty() || add.isNotEmpty()) change(c.id) {
            it.copy(controls = it.controls.copy(assistant = (it.controls.assistant - removed) + add))
        }
    }

    /** A deliberate opt-in from the upgrade prompt, including search within public sources. */
    fun enableStarter(owner: Profile) {
        if (busy || pendingEditor || owner !in profiles) return
        fun DeviceAccess.research() = copy(pages = true, search = true, clock = true)
        val old = owner.settings.tools
        tools(owner, old.copy(device = old.device.research(), assistant = old.assistant + Ability.starter,
            offerAssistant = false))
        val c = chat?.takeIf { it.profileId == owner.id } ?: return
        change(c.id) {
            it.copy(controls = it.controls.copy(device = it.controls.device.research(),
                assistant = it.controls.assistant + Ability.starter))
        }
    }

    fun setChatTools(enable: Set<Ability>) {
        val c = chat ?: return
        change(c.id) { it.copy(controls = it.controls.copy(assistant = policy.assistant.intersect(enable))) }
    }

    internal suspend fun lookup(
        ability: Ability, input: String, site: String = "", recency: Recency = Recency.All, news: Boolean = false,
        provider: SearchProvider = policy.searchProvider
    ): org.json.JSONObject {
        val c = chat ?: throw Problem("Open a chat first.")
        val allowed = policy.restrict(c.controls).assistant
        val live = live(policy, provider)
        requireSafe(ability in allowed, "Enable this tool for this chat first.")
        return withTimeoutOrNull(25_000) {
            withContext(Dispatchers.IO) {
                when (ability) {
                    Ability.Web -> live.search(WebQuery.parse(obj("query" to input, "site" to site,
                        "period" to recency.value, "kind" to if (news) "news" else "web")))
                    Ability.Weather -> live.weather(obj("place" to input, "days" to 5), Ability.Location in allowed)
                    else -> throw Problem("This lookup is unavailable.")
                }
            }
        } ?: throw Problem("The lookup timed out. Nothing was retried.")
    }

    internal suspend fun readSource(raw: String, focus: String): PageExcerpt {
        val c = chat ?: throw Problem("Open a chat first.")
        requireSafe(!busy && policy.restrict(c.controls).device.pages, "Enable page reads for this chat.")
        val url = PublicWeb.address(raw)
        val body = readPage(url)
        val result = withContext(Dispatchers.Default) { PageIndex.extract(url, body, focus.take(160)) }
        requireSafe(chat?.id == c.id && chat?.let { policy.restrict(it.controls).device.pages } == true,
            "Page access changed.")
        return result
    }

    suspend fun notebookEntries(owner: Profile, query: String, kind: String, offset: Int) = withContext(dbThread) {
        db.entries(owner.id, query, kind, limit = 51, offset = offset)
    }

    suspend fun updateNotebook(owner: Profile, entry: NotebookEntry, delete: Boolean) = withContext(dbThread) {
        reminders.change(owner.id, entry, delete)
    }

    suspend fun addNotebookItem(owner: Profile, task: Boolean, text: String, list: String, due: Long? = null) =
        withContext(dbThread) {
            if (task && due != null) reminders.create(owner.id, text, list, due)
            else db.addEntry(owner.id, task, text, list)
        }

    fun instructions(p: Profile, text: String) {
        val owner = profiles.find { it.id == p.id } ?: return
        updateCatalog(owner.copy(settings = owner.settings.copy(instructions = text)))
    }
    fun setDefault(p: Profile) {
        if (busy || profiles.none { it.id == p.id }) return
        preferences(prefs.copy(selected = p.id))
        targetId = p.id
        val here = page
        applyDefaultToHome(p)
        page = here
        notify("${p.name} is now the default for new conversations.")
    }
    private fun applyDefaultToHome(p: Profile) {
        // Choosing a server does not change a session's privacy or erase chat-specific settings.
        val current = chat
        if (current != null) {
            val owner = profile ?: return
            if (!isBlankChat() || current.parent.isNotEmpty() || current.model != owner.model ||
                current.controls != defaults(owner)) return
        }
        newChat(p, temporary = current?.temporary ?: prefs.temporaryByDefault)
    }

    private fun isBlankChat() = chat?.let {
        messages.isEmpty() && it.draft.isEmpty() && it.attachment == null && it.panel == null &&
            it.title == "New conversation" && !it.pinned && !it.archived
    } == true
    private fun leavingTemporary(block: () -> Unit) {
        if (chat?.temporary == true && !isBlankChat()) {
            confirm("End temporary chat?", "Messages, drafts, files and selections in this session will be discarded. The server may keep its own records.", "End chat", block)
        } else block()
    }

    fun choose(p: Profile, model: String, selectedEffort: String? = null) {
        val choice = model.trim()
        if (busy || !choice.validId()) return
        val owner = profiles.find { it.id == p.id } ?: return
        val c = chat
        val requested = selectedEffort ?: c?.takeIf { it.profileId == owner.id }?.controls?.effort
        val effort = requested?.takeIf { it in owner.info(choice).efforts }.orEmpty()
        if (c == null || c.archived) { newChat(owner, choice, effort = effort); return }
        if (c.profileId == owner.id) {
            change(c.id) { it.copy(model = choice, controls = it.controls.copy(effort = effort)) }
            return
        }
        if (isBlankChat()) { newChat(owner, choice, temporary = c.temporary, effort = effort); return }
        confirm("Continue with ${owner.name}?",
            "A new branch will include this conversation, its tool results, files, draft and panel. The next message sends its context to ${owner.destination(owner.protocol.service)}. The new profile’s tools and instructions apply.",
            "Create branch") {
            if (chat?.id == c.id && !busy) {
                val next = c.copy(id = uid(), profileId = p.id, model = choice, parent = c.id, updated = now(),
                    pinned = false, controls = defaults(owner).copy(effort = effort),
                    sourceProfile = owner.destinationId(owner.protocol.service))
                switchTo(next, messages.map { it.copy(id = uid()) })
            }
        }
    }
    fun Profile.destination(role: Service): String {
        if (prefs.hideHosts) return name
        return runCatching { resolve(role).address(role == Service.Realtime) }.getOrDefault(name)
    }
    private fun defaults(p: Profile) = p.settings.tools.defaults().copy(instructions = p.settings.instructions)
    fun newChat(p: Profile? = selected, model: String = p?.model.orEmpty(),
                temporary: Boolean = prefs.temporaryByDefault, effort: String = "") {
        if (busy) return
        if (p == null) {
            if (!inAssistant) editProfile()
            return
        }
        leavingTemporary {
            if (isBlankChat()) chat?.takeUnless { it.temporary }?.let { old -> write { db.delete(old.id) } }
            val created = Chat(profileId = p.id, model = model, controls = defaults(p).copy(
                effort = effort.takeIf { it in p.info(model).efforts }.orEmpty()), temporary = temporary)
            claims = ConcurrentHashMap.newKeySet()
            switchTo(created, emptyList())
        }
    }
    private fun switchTo(next: Chat, initial: List<Message>, after: () -> Unit = {}) {
        chat = next
        messages = initial
        if (!next.temporary) write { db.create(next, initial) }
        rememberChat()
        if (!inAssistant) page = Page.Chat
        wantKeyboard = false
        refresh()
        after()
    }
    fun open(id: String, after: () -> Unit = {}) {
        if (busy) return
        leavingTemporary {
            switching = true
            scope.launch {
                try {
                    val (c, entries) = withContext(dbThread) { db.chat(id) to db.messages(id) }
                    chat = c?.writable() ?: return@launch
                    messages = entries
                    claims.clear()
                    rememberChat()
                    page = Page.Chat
                    wantKeyboard = false
                } finally { switching = false }
                after()
            }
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
            store(c)
            if (c.archived && !chatWasInArchive()) {
                val previous = page
                chat = null
                messages = emptyList()
                rememberChat()
                if (selected != null) newChat()
                page = previous
            }
            refresh()
        } else scope.launch {
            withContext(dbThread) { db.chat(id)?.let { db.change(transform(it)) } }
            refresh()
        }
    }
    private fun chatWasInArchive() = page == Page.History && archived
    fun panel(change: (PanelState?) -> PanelState?) {
        val c = chat ?: return
        if (c.archived) return
        val next = c.copy(panel = change(c.panel), updated = now())
        chat = next
        store(next)
    }
    fun remove(id: String) {
        if (busy) return
        if (id != chat?.id || chat?.temporary != true) {
            write { db.delete(id); syncAudio() }
        }
        if (id == chat?.id) {
            chat = null
            messages = emptyList()
            claims.clear()
            rememberChat()
            if (selected != null) {
                val previous = page
                newChat()
                page = previous
            }
        }
        refresh()
    }
    fun draft(text: String) {
        val c = chat ?: return
        if (text.length > 64_000) { notify("Draft limit reached. Your existing text is unchanged."); return }
        if (c.archived) return
        val time = now()
        chat = c.copy(draft = text, updated = time)
        if (!c.temporary) write { db.draft(c.id, text, time) }
    }
    fun attach(uri: Uri, cleanup: () -> Unit = {}) {
        val protocol = profile?.protocol ?: return
        val id = chat?.id ?: return
        if (busy || chat?.archived == true) return
        attachmentLoading = true
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) { Attachments.load(app.contentResolver, uri, protocol) }
                if (chat?.id == id) {
                    val updated = requireNotNull(chat).copy(attachment = file, updated = now())
                    chat = updated
                    store(updated)
                }
            } catch (e: Exception) { notify(failure(e)) }
            finally { cleanup(); attachmentLoading = false }
        }
    }
    fun export(uri: Uri, id: String) {
        if (chat?.let { it.id == id && it.temporary } == true) return
        scope.launch(Dispatchers.IO) {
            try {
                requireSafe(uri.scheme == "content", "Choose an Android document provider.")
                val (c, entries) = withContext(dbThread) { (db.chat(id) ?: throw Problem("Chat unavailable.")) to db.messages(id) }
                val stream = app.contentResolver.openOutputStream(uri, "wt") ?: throw Problem("No write access.")
                stream.use { exportChat(c, entries, it) }
                notify("Conversation exported.")
            } catch (_: Exception) { notify("Export failed. Check the selected destination.") }
        }
    }

    /** Editing and retrying create siblings. Later selections never leak into an earlier branch. */
    fun branch(at: Message, edit: Boolean = false, retry: Boolean = false) {
        val c = chat ?: return
        if (busy) return
        val pos = messages.indexOfFirst { it.id == at.id }
        if (pos < 0) return
        val user = if (at.role == Role.User) at else messages.take(pos).lastOrNull { it.role == Role.User } ?: return
        if ((retry || edit) && user.voice && user.note.isNotBlank() && user.status != Status.Failed) {
            notify("This voice turn has no transcript to resend.")
            return
        }
        val prefix = if (retry || edit) messages.takeWhile { it.id != user.id } else messages.take(pos + 1)
        val initial = prefix.map { it.copy(id = uid()) }
        val active = c.panel?.takeIf { panel -> prefix.any { panel.card in it.cards } }
        val sibling = c.copy(id = uid(), updated = now(), parent = c.id, title = "Branch · " + c.title.take(55),
            pinned = false, archived = false, draft = if (retry || edit) user.text else "",
            attachment = if (retry || edit) user.file else null, retryTurn = if (retry || edit) user.turnId else "",
            panel = active?.copy(pending = active.pending && user.status == Status.Failed && (retry || edit)))
        switchTo(sibling, initial) {
            if (retry) send()
            if (edit) wantKeyboard = true
        }
    }

    private val approve: Approve = { request ->
        withContext(Dispatchers.Main.immediate) {
            val choice = Consent(request, CompletableDeferred())
            consent = choice
            try {
                val call = session?.takeIf { voice.active }
                if (call != null) call.ask(request, choice.decision) else choice.decision.await()
            } finally {
                // A call can end while waiting for an answer, even without an activity pause.
                choice.decision.cancel()
                if (consent === choice) consent = null
            }
        }
    }

    private fun kit(c: Chat, model: ModelInfo = requireNotNull(profile).info(c.model)): ToolKit {
        val owner = requireNotNull(profile)
        val rule = owner.settings.tools
        val effective = rule.forModel(c.controls, model)
        val memory = claims
        val dispatch: (String, String) -> Boolean = if (c.temporary) { turn, key -> memory.add("$turn/$key") } else db::claim
        val clock = java.time.Clock.systemDefaultZone()
        val notebook: NotebookCall? = if (c.temporary) null else { ability, args ->
            withContext(dbThread) { reminders.tool(owner.id, ability, args, clock) }
        }
        val assistant = AssistantTools(effective.assistant, live(rule), phone, notebook, clock)
        return ToolKit(effective, rule.connections.firstOrNull(), mcp, approve, dispatch,
            DeviceMcp(effective, messages, readPage, assistant = assistant), rule.yolo,
            additional = rule.connections.drop(1),
            stillAllowed = {
                val current = chat
                current?.id == c.id && profile?.id == owner.id && profile?.settings?.tools == rule &&
                    rule.forModel(current.controls, model) == effective
            }, display = { card ->
                withContext(Dispatchers.Main.immediate) {
                    if (chat?.id == c.id) panel { it?.update(card) ?: PanelState(card) }
                }
            })
    }
    private fun observe(p: Profile, model: String, service: Service, voiceId: String = "", details: Set<String> = emptySet()) {
        if (chat?.temporary == true) return
        val current = profiles.find { it.id == p.id && it.destinationId(service) == p.destinationId(service) } ?: return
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
            if (chat?.temporary == false) write { db.editMessage(m) }
        }
    }


    private fun withDestination(dest: Profile, service: Service, start: () -> Unit) {
        val c = chat ?: return
        val source = c.sourceProfile.ifEmpty { profile?.let { it.destinationId(it.protocol.service) }.orEmpty() }
        if (messages.isNotEmpty() && source != dest.destinationId(service)) {
            val content = if (service == Service.Realtime) "Available message text and instructions will go to this Realtime service. Files and older tool calls stay local."
                else "This sends the available history, including transcripts, files and tool results."
            confirm("Share this conversation?", "$content\n\n${dest.name} · ${dest.destination(service)}", "Continue") {
                if (chat?.id == c.id && !busy) start()
            }
        } else start()
    }

    fun send() {
        if (!canSend) return
        val c = chat ?: return
        val p = profile ?: return
        withDestination(p, p.protocol.service) {
            answerJob = scope.launch {
                try { generate(c.draft, false) }
                catch (_: CancellationException) { /* The stored answer carries the final status. */ }
                catch (_: Exception) { /* The failure is displayed inline. */ }
            }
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
        val pending = Message(role = Role.Assistant, status = Status.Writing, voice = spoken, turnId = user.turnId, model = c.model)
        val choice = c.panel?.choice().orEmpty()
        val changed = c.copy(updated = now(), sourceProfile = endpoint.destinationId(endpoint.protocol.service),
            panel = c.panel?.copy(pending = false), title = title(c, user.text, file),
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
        val dispatch = TurnDispatch()
        // The decoder and tool callbacks run off the UI thread. On abrupt EOF
        // or cancellation their last update may still be queued for display.
        val received = AtomicReference(pending)
        try {
            if (!c.temporary) withContext(NonCancellable + dbThread) { db.append(changed, listOf(user, pending)) }
            saved = true
            refresh()
            val result = withContext(Dispatchers.IO) {
                val request = if (spoken) c.forVoiceRequest(endpoint.settings.voice) else c
                ChatEngine(transport, dispatch).generate(endpoint, request, history.dropLast(1) + user.copy(choice = choice), pending, registry) { progress ->
                    received.set(progress.message)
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
            if (chat?.id != c.id) throw e
            val unsent = dispatch.reclaimUnsent()
            if (!saved) {
                chat = c.copy(draft = chat?.draft?.takeIf { it.isNotBlank() } ?: c.draft)
                messages = history.dropLast(1)
                notify("Could not save the message. Nothing was sent.")
            } else {
                val latest = received.get()
                val cancelled = e is CancellationException
                if (unsent) {
                    val current = requireNotNull(chat)
                    val restoreDraft = !spoken && current.draft.isEmpty() && current.attachment == null
                    val recovered = current.copy(
                        draft = if (restoreDraft) c.draft else current.draft,
                        attachment = if (restoreDraft) c.attachment else current.attachment,
                        retryTurn = if (restoreDraft) c.retryTurn else current.retryTurn,
                        sourceProfile = c.sourceProfile,
                        panel = if (choice.isNotEmpty() && current.panel?.card == c.panel?.card)
                            current.panel?.copy(pending = true) else current.panel)
                    chat = recovered
                    store(recovered)
                    updateMessage(user.copy(status = Status.Failed, note = "Not sent"))
                }
                updateMessage(latest.copy(status = when {
                    spoken && !unsent -> Status.Interrupted
                    cancelled -> Status.Stopped
                    else -> Status.Failed
                }, note = when {
                    cancelled && unsent -> "Stopped before sending."
                    cancelled -> "Stopped. The server may have received this turn."
                    else -> failure(e)
                },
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

    private fun voiceWrite(m: Message, provider: Profile, realtime: Boolean) {
        val c = chat ?: return
        val message = if (m.role == Role.Assistant && realtime) m.copy(model = voiceSettings.realtimeModel) else m
        val exists = messages.any { it.id == m.id }
        if (exists) {
            updateMessage(message, m.status != Status.Playing || m.cards.isNotEmpty())
            if (m.role == Role.User && c.title == "Voice message" && m.note.isBlank()) {
                val updated = c.copy(title = m.text.take(60))
                chat = updated
                store(updated)
            }
        } else {
            val updated = c.copy(title = title(c, m.text, null), updated = now(),
                sourceProfile = if (realtime) provider.destinationId(Service.Realtime) else c.sourceProfile)
            chat = updated
            messages = messages + message
            if (!c.temporary) write { db.append(updated, listOf(message)) }
            refresh()
        }
    }

    fun missingVoice(v: VoiceSettings = voiceSettings): List<String> = buildList {
        if (profile == null || chat == null) { add("a server"); return@buildList }
        if (chat?.archived == true) { add("a restored conversation"); return@buildList }
        if (v.mode == VoiceMode.Realtime) {
            if (profiles.none { it.id == v.realtime } || v.realtimeModel.isBlank()) add("a Realtime model")
        } else {
            if (chat?.model.isNullOrBlank()) add("a chat model")
            if (!v.hasTranscription || profiles.none { it.id == v.stt }) add("transcription")
            if (!v.hasSpeechModel || profiles.none { it.id == v.tts }) add("speech output")
        }
    }
    fun voiceReady() = missingVoice().isEmpty()

    fun startDictation(local: VoiceSettings? = null) {
        if (busy) return
        val v = local ?: voiceSettings
        if (local == null && (chat == null || chat?.archived == true)) return
        val server = profiles.find { it.id == v.stt && v.hasTranscription }
        dictation.start(chat?.id.orEmpty(), v, server, localTest = local != null)
    }

    private fun syncAudio() {
        val items = db.audio.entries()
        scope.launch { recordings = items }
    }
    private fun saveAudio(id: String, pcm: Pcm, data: List<ByteArray>, partial: Boolean) {
        val limit = audioLimit
        if (chat?.temporary != false || limit <= 0 || data.isEmpty()) return
        write {
            if (!db.audio.save(id, pcm, data, partial, limit))
                scope.launch { notify("This recording couldn’t be kept. Check the audio limit.") }
            syncAudio()
        }
    }
    fun audioQuota(mib: Int) {
        if (mib !in 0..8192) return
        preferences(prefs.copy(audioLimitMiB = mib))
        val limit = audioLimit
        write { db.audio.trim(limit); syncAudio() }
    }
    fun deleteAudio() {
        stopPlayback()
        write { db.audio.trim(0L); syncAudio() }
    }
    fun play(message: Message) {
        if (playing.isNotEmpty()) { stopPlayback(); return }
        if (busy || message.role != Role.Assistant) return
        val entry = recordings.find { it.message == message.id }
        if (entry != null) {
            play(message.id) {
                val bytes = try {
                    withContext(dbThread) { db.audio.read(entry) }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    confirm("The saved recording can’t be played",
                        "Remove this unreadable recording? Messages and attachments stay on your device." +
                            if (message.text.isNotBlank()) " You can then choose to regenerate the speech." else "",
                        "Remove recording") { write { db.audio.remove(entry.message); syncAudio() } }
                    return@play
                }
                playSample(app) { output ->
                    withContext(Dispatchers.Default) { output(entry.format, bytes) }
                }
            }
            return
        }
        val v = voiceSettings
        val server = profiles.find { it.id == v.tts }
        if (server == null || !v.hasSpeechModel) {
            notify("Choose a speech model in Voice & dictation to read this aloud.")
            return
        }
        if (message.text.isBlank()) { notify("There’s no transcript to read aloud."); return }
        val destination = if (v.streamSpeech) "${server.name} · speech socket" else server.destination(Service.Speech)
        val requests = if (server.splitsSpeech(v)) " in up to 8 requests" else ""
        val details = "This sends the reply text to $destination$requests. The new voice may sound different."
        confirm(if (message.voice) "Regenerate speech?" else "Read aloud?", details, "Play") {
            play(message.id) { readAloud(server, v, message) }
        }
    }
    private suspend fun readAloud(server: Profile, v: VoiceSettings, message: Message) {
        playSample(app) { output ->
            withContext(Dispatchers.IO) {
                Speech(transport).synthesize(server, v, speakable(message.text), output)
            }
        }
    }

    /** Recheck the destination and active chat at the moment the user accepts. */
    internal fun acceptContextLimit(issue: CallFailure): Boolean {
        val review = issue.contextReview ?: return false
        val owner = profile ?: return false
        val v = owner.settings.voice
        if (busy || voice.failure !== issue || chat?.id != review.chatId || issue.service != Service.Realtime ||
            v.mode != VoiceMode.Realtime || review.scope.isEmpty() ||
            profiles.none { it.id == v.realtime && it.realtimeScope(v) == review.scope }) return false
        saveVoice(owner, v.copy(unconfirmedLimitScope = review.scope))
        return true
    }

    internal fun retrySpeaker(issue: CallFailure): Profile? {
        val retry = issue.speechRetry ?: return null
        val reply = messages.lastOrNull() ?: return null
        if (voice.failure !== issue || reply.role != Role.Assistant || !reply.voice ||
            reply.turnId != voice.turnId || reply.id != retry.message) return null
        val v = voiceSettings
        return profiles.find { it.id == v.tts && !it.splitsSpeech(v) && it.speechScope(v) == retry.scope }
    }

    /** A one-off replay never changes settings, reopens the mic, or resubmits the model turn. */
    internal fun offerSpeechRetry() {
        val issue = voice.failure ?: return
        val retry = issue.speechRetry ?: return
        val destination = retrySpeaker(issue)?.destination(Service.Speech) ?: return
        val reply = messages.last()
        if (busy) return
        confirm("Hear reply in parts?",
            "This sends just the reply to $destination in ${retry.requests} speech requests. It may cost more. " +
                "The microphone stays off and your settings stay the same.", "Play in parts") {
            val speaker = retrySpeaker(issue) ?: return@confirm
            if (busy || reply != messages.lastOrNull()) return@confirm
            val once = voiceSettings.copy(splitSpeechScope = retry.scope)
            play(reply.id) {
                try {
                    readAloud(speaker, once, reply)
                    ensureActive()
                    if (voice.failure === issue) voice = voice.copy(failure = null, phase = Phase.Ended,
                        note = "Reply played in parts. The microphone is off.")
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    ensureActive()
                    if (voice.failure === issue) voice = voice.copy(failure = issue.copy(
                        stage = "Playback in parts", status = (e as? Problem)?.status,
                        explanation = failure(e), speechRetry = null))
                }
            }
        }
    }
    private fun play(id: String, work: suspend CoroutineScope.() -> Unit) {
        if (busy) return
        playing = id
        // A cancelled read can finish after the same message has already been replayed.
        // Only the current playback job owns the stop button and busy state.
        playback = scope.launch(start = CoroutineStart.LAZY) {
            try { work() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { notify(failure(e)) }
            finally {
                if (playback === coroutineContext[Job]) {
                    playing = ""
                    playback = null
                }
            }
        }
        playback?.start()
    }
    fun stopPlayback() {
        playing = ""
        playback?.cancel()
        playback = null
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
        voice = voice.copy(note = "Allow microphone access in Android settings to start a call. You can still type.",
            phase = Phase.Disconnected, active = false, needsMicrophonePermission = true)
    }
    fun clearMicrophoneWarning() {
        if (voice.needsMicrophonePermission) voice = voice.copy(
            note = "", phase = Phase.Idle, needsMicrophonePermission = false)
    }
    /** Consume a deliberate entry once, never on recomposition, resume or a call ending. */
    fun consumeVoiceEntry(): Boolean {
        if (!listenOnEntry) return false
        listenOnEntry = false
        return (inAssistant || page == Page.Voice) && voiceSettings.handsFree && voiceReady() && !busy
    }

    fun startVoice() {
        listenOnEntry = false
        if (busy || !voiceReady()) return
        val v = voiceSettings
        val realtime = v.mode == VoiceMode.Realtime
        val provider = if (realtime) profiles.first { it.id == v.realtime } else requireNotNull(profile)
        val role = if (realtime) Service.Realtime else provider.protocol.service
        withDestination(provider, role) {
            if (inAssistant || page == Page.Voice) connect(provider, v)
        }
    }
    private fun connect(provider: Profile, v: VoiceSettings) {
        session?.end()
        val c = requireNotNull(chat)
        val cfg = VoiceConfig(v, c, provider,
            profiles.find { it.id == v.stt && v.hasTranscription }, profiles.find { it.id == v.tts }, messages)
        val journal = object : VoiceJournal {
            override fun write(message: Message) {
                if (chat?.id == c.id) voiceWrite(message, provider, v.mode == VoiceMode.Realtime)
            }
            override fun pendingChoice() = chat?.panel?.choice().orEmpty()
            override fun consumeChoice() { panel { it?.copy(pending = false) } }
            override fun audio(id: String, format: Pcm, chunks: List<ByteArray>, partial: Boolean) {
                if (chat?.id == c.id) saveAudio(id, format, chunks, partial)
            }
            override fun used(server: Profile, service: Service, model: String, voice: String) =
                observe(server, model, service, voice)
            override suspend fun generate(text: String) = generate(text, true)
        }
        val model = if (v.mode == VoiceMode.Realtime) provider.info(v.realtimeModel) else provider.info(c.model)
        val next = VoiceSession(scope, cfg, deviceFactory(), transport, kit(c, model), journal) { voice = it }
        session = next
        next.start()
    }
    fun pauseAudio() {
        endVoice()
        stopPlayback()
        dictation.cancel()
        // Only an explicit denial should resume the tool loop with a result.
        // Android can pause the assistant well before it closes the overlay.
        consent?.decision?.cancel()
    }
    fun type(focus: Boolean = true) {
        endVoice()
        wantKeyboard = focus
        if (!inAssistant) page = Page.Chat else assistantTyping = true
    }
    fun dismissFailure() { voice = voice.copy(failure = null) }
    fun checkFailure() {
        val role = voice.failure?.service
        val owner = profile
        dismissFailure()
        if (role == null || owner == null) navigate(Page.VoiceSetup, owner)
        else editProfile(owner, role)
    }
    fun endVoice() { listenOnEntry = false; session?.end(); session = null }
    fun mute() { session?.mute() }
    fun push() { session?.push() }
    fun release() { session?.releasePush() }
    fun cancelPush() { session?.cancelPush() }
    fun reviewTranscript(text: String?) { session?.reviewTranscript(text) }
    fun route(id: Int) { session?.selectRoute(id) }
    fun interruption() { session?.interrupt() }
    fun toggleCaptions() {
        val p = profile ?: return
        updateCatalog(p.withVoice(voiceSettings.copy(showTranscript = !voiceSettings.showTranscript)))
    }
    fun toggleHands() {
        if (voice.active) return
        val p = profile ?: return
        saveVoice(p, voiceSettings.copy(handsFree = !voiceSettings.handsFree))
    }

    suspend fun inspectMcp(url: String, lan: Boolean, key: String, saved: McpConnection? = null): ToolCatalog =
        withContext(Dispatchers.IO) {
            val dest = Destination.parse(url, lan)
            requireSafe(saved == null || saved.url == dest.base, "Re-enter the key for this server.")
            if (saved == null) mcp.catalog(dest.base, lan, "", key.trim())
            else mcp.catalog(dest.base, lan, saved.credential)
        }

    suspend fun connectMcp(
        owner: Profile, url: String, lan: Boolean, key: String, label: String, reviewed: List<ExternalTool>,
        forNew: Boolean, forHere: Boolean, replacing: McpConnection? = null
    ) {
        val dest = Destination.parse(url, lan)
        val rule = owner.settings.tools
        requireSafe(!busy && !pendingEditor && target == owner, "Server settings changed. Review the tools again.")
        requireSafe(replacing == null || replacing in rule.connections && replacing.url == dest.base,
            "Review this server again.")
        val remaining = rule.connections - listOfNotNull(replacing).toSet()
        requireSafe(remaining.none { it.url == dest.base }, "This server is already connected. Review its tools below.")
        requireSafe(remaining.size < 12, "Up to 12 MCP servers can be connected to a profile.")
        requireSafe(reviewed.isNotEmpty() && reviewed.size + remaining.sumOf { it.tools.size } <= 64,
            "Choose up to 64 tools across this profile’s MCP servers.")
        requireSafe(label.length <= 40 && label.none { it.isISOControl() }, "Use a short label for this server.")
        val peers = profiles
        val originalChat = chat?.takeIf { it.profileId == owner.id }
        val previous = replacing?.tools.orEmpty().map { it.identity }.toSet()
        val selection = reviewed.map { it.identity }.toSet()
        pendingEditor = true
        try {
            withContext(NonCancellable) {
                val saved = withContext(dbThread) {
                    val ref = replacing?.credential ?: if (key.isBlank()) "" else vault.put(dest.base, key.trim())
                    try {
                        val link = McpConnection(dest.base, dest.plain, ref, reviewed, label.trim())
                        val updated = owner.withTools(rule.copy(connections = remaining + link,
                            defaultRemote = (rule.defaultRemote - previous) + if (forNew) selection else emptySet()))
                        db.save(updated)
                        updated
                    } catch (e: Exception) {
                        if (replacing == null) vault.delete(ref)
                        throw e
                    }
                }
                profiles = peers.map { if (it.id == owner.id) saved else it }
                if (originalChat != null && chat?.id == originalChat.id) change(originalChat.id) {
                    it.copy(controls = it.controls.copy(remoteTools =
                        (it.controls.remoteTools - previous) + if (forHere) selection else emptySet()))
                }
            }
        } finally { pendingEditor = false }
    }

    fun removeMcp(connection: McpConnection) {
        val owner = target ?: return
        val rule = owner.settings.tools
        if (busy || pendingEditor || connection !in rule.connections) return
        val ids = connection.tools.map { it.identity }.toSet()
        val next = owner.withTools(rule.copy(connections = rule.connections - connection,
            defaultRemote = rule.defaultRemote - ids))
        val peers = profiles.map { if (it.id == owner.id) next else it }
        profiles = peers
        write { db.save(next); vault.forgetUnused(owner, peers) }
    }

    // Once the new temporary Home is empty, let Android Back leave the app.
    val handlesTemporaryBack get() = chat?.temporary == true && (busy || !prefs.temporaryByDefault || !isBlankChat())
    fun leaveTemporary() {
        if (!busy && chat?.temporary == true) leavingTemporary(::endTemporary)
    }

    fun endTemporary() {
        if (chat?.temporary != true) return
        pauseAudio()
        stop()
        chat = null
        messages = emptyList()
        claims.clear()
        confirmation = null
        scope.launch {
            if (sending) snapshotFlow { sending }.first { !it }
            if (!inAssistant && chat == null) selected?.let { newChat(it) }
        }
    }

    fun beginAssistant(fromShortcut: Boolean = false) {
        if (inAssistant || !ready || busy || pendingEditor) return
        returnPoint = ReturnPoint(page, chat, messages, voice, claims, confirmation)
        confirmation = null
        inAssistant = true
        chat = null
        messages = emptyList()
        claims = ConcurrentHashMap.newKeySet()
        selected?.let { newChat(it) }
        voice = VoiceUi(handsFree = voiceSettings.handsFree)
        listenOnEntry = fromShortcut && voiceSettings.handsFree && voiceReady()
    }

    fun expandAssistant(open: () -> Unit) {
        val previous = returnPoint
        val old = previous?.chat
        if (old?.temporary == true && (old.attachment != null || old.panel != null ||
                old.draft.isNotEmpty() || previous.messages.isNotEmpty())) {
            pauseAudio()
            confirm("End the previous temporary chat?",
                "Opening this conversation in Nostos will discard the temporary chat you left in the app. Cancel to keep it.",
                "End and open", open)
        } else open()
    }

    fun closeAssistant(expand: Boolean) {
        val prior = returnPoint ?: return
        returnPoint = null
        pauseAudio()
        assistantFileRequest = false
        assistantTyping = false
        pendingPick = null
        pickingAssistantFile = false
        confirmation = null
        if (expand) {
            inAssistant = false
            page = if (chat == null && !prefs.welcomeDone) Page.Welcome else Page.Chat
            rememberChat()
            refresh()
            return
        }
        if (sending) stop()
        scope.launch {
            if (sending) snapshotFlow { sending }.first { !it }
            chat?.takeIf { !it.temporary && isBlankChat() }?.let { empty ->
                write { db.delete(empty.id) }
            }
            chat = prior.chat
            messages = prior.messages
            page = prior.page
            voice = prior.voice
            claims = prior.claims
            confirmation = prior.prompt
            inAssistant = false
            refresh()
        }
    }
}
