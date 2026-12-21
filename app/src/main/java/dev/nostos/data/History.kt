package dev.nostos.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import androidx.core.database.sqlite.transaction
import dev.nostos.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream

/**
 * There is no automatic sync or job queue. After an unclean exit we keep the
 * partial answer and offer an explicit branch, never a network replay.
 */
class History(context: Context, name: String = "nostos.db") : SQLiteOpenHelper(context, name, null, VERSION,
    // The platform default deletes the database and opens a new one. Preserve
    // both the user's history and its recording index for offline recovery.
    DatabaseErrorHandler { throw SQLiteDatabaseCorruptException("Local history is damaged") }
) {
    val audio = AudioArchive(context, name, this)
    init { setWriteAheadLoggingEnabled(true) }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        // A finished turn and its recording index must survive power loss before a checkpoint.
        db.execPerConnectionSQL("PRAGMA synchronous=FULL", null)
        if (Build.VERSION.SDK_INT >= 33) {
            db.execPerConnectionSQL("PRAGMA secure_delete=ON", null)
        } else {
            // Android 12/12L rejects row-returning PRAGMAs in execPerConnectionSQL.
            // Pin the WAL writer before querying, otherwise only a reader may be configured.
            db.transaction {
                rawQuery("PRAGMA secure_delete=ON", null).use { rows ->
                    check(rows.moveToFirst() && rows.getInt(0) == 1)
                }
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        createV1(db)
        onUpgrade(db, 1, VERSION)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2 && newVersion >= 2) {
            db.execSQL("ALTER TABLE chats ADD COLUMN parent TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE chats ADD COLUMN realtime INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE chats ADD COLUMN retryTurn TEXT NOT NULL DEFAULT ''")
            db.execSQL("CREATE TABLE executions(turn TEXT NOT NULL, fingerprint TEXT NOT NULL, PRIMARY KEY(turn,fingerprint))")
            db.execSQL("CREATE INDEX by_chat ON messages(chat,seq)")
            db.execSQL("CREATE INDEX recent ON chats(archived,pinned,updated)")
        }
        if (oldVersion < 3 && newVersion >= 3) {
            db.execSQL("ALTER TABLE chats ADD COLUMN panel TEXT")
            db.execSQL("ALTER TABLE chats ADD COLUMN sourceProfile TEXT NOT NULL DEFAULT ''")
            db.execSQL("""CREATE TABLE recordings(
                message TEXT PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE,
                saved INTEGER NOT NULL, rate INTEGER NOT NULL, channels INTEGER NOT NULL,
                bytes INTEGER NOT NULL, checksum INTEGER NOT NULL, partial INTEGER NOT NULL)""")
            migrateProfiles(db)
        }
        if (oldVersion < 4 && newVersion >= 4) {
            db.execSQL("""CREATE TABLE notebook(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                profile TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
                task INTEGER NOT NULL, body TEXT NOT NULL, category TEXT NOT NULL,
                done INTEGER NOT NULL DEFAULT 0, created INTEGER NOT NULL)""")
            db.execSQL("CREATE INDEX by_owner ON notebook(profile, done, id)")
        }
        if (oldVersion < 5 && newVersion >= 5) {
            db.execSQL("ALTER TABLE notebook ADD COLUMN remindAt INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE notebook ADD COLUMN alerted INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE INDEX by_due ON notebook(remindAt) WHERE remindAt>0 AND done=0 AND alerted=0")
        }
    }

    /** Runs inside SQLiteOpenHelper's upgrade transaction. A failed upgrade is rolled back. */
    private fun migrateProfiles(db: SQLiteDatabase) {
        val prefs = db.rawQuery("SELECT data FROM preferences WHERE id=1", null).use {
            if (it.moveToFirst()) Preferences.read(JSONObject(it.getString(0))) else Preferences()
        }
        val originals = db.rawQuery("SELECT data FROM profiles", null).use { it.all { JSONObject(getString(0)) } }
        // v2 supported an explicit Realtime-only setup with no default text server.
        // Keep that exact choice, including push-to-talk. Never infer a different host.
        val standalone = prefs.voice.realtime.takeIf { id ->
            prefs.selected.isEmpty() && prefs.voice.mode == VoiceMode.Realtime &&
                prefs.voice.realtimeModel.isNotBlank() && originals.any { it.str("id") == id }
        }
        val owner = standalone ?: prefs.selected.ifEmpty {
            originals.singleOrNull { it.str("model").isNotEmpty() }?.str("id").orEmpty()
        }
        if (standalone != null) {
            val data = prefs.copy(selected = standalone).json()
            check(db.update("preferences", ContentValues().apply { put("data", data.toString()) }, "id=1", null) == 1)
        }
        for (raw in originals) {
            if (raw.has("settings")) continue
            val old = Profile.read(raw)
            val global = prefs.voice
            // Global voice and MCP selections belonged to the old default. A
            // different profile may retain its own explicitly selected roles only.
            val voice = if (old.id == owner) global else VoiceSettings(
                stt = old.id.takeIf { it == global.stt }.orEmpty(),
                sttModel = global.sttModel.takeIf { old.id == global.stt }.orEmpty(),
                chatAudio = old.id == global.stt && global.chatAudio,
                defaultStt = old.id == global.stt && global.defaultStt,
                tts = old.id.takeIf { it == global.tts }.orEmpty(),
                ttsModel = global.ttsModel.takeIf { old.id == global.tts }.orEmpty(),
                ttsVoice = global.ttsVoice.takeIf { old.id == global.tts }.orEmpty(),
                rawPcm = old.id == global.tts && global.rawPcm,
                streamSpeech = old.id == global.tts && global.streamSpeech,
                defaultSpeech = old.id == global.tts && global.defaultSpeech,
                realtime = old.id.takeIf { it == global.realtime }.orEmpty(),
                realtimeModel = global.realtimeModel.takeIf { old.id == global.realtime }.orEmpty(),
                realtimeVoice = global.realtimeVoice.takeIf { old.id == global.realtime }.orEmpty(),
                transcription = global.transcription.takeIf { old.id == global.realtime }.orEmpty()
            )
            val policy = if (old.id == owner) ToolPolicy(prefs.defaultCalc != Permission.Off,
                prefs.defaultDevice, listOfNotNull(prefs.mcp), assistant = emptySet()) else ToolPolicy(device = DeviceAccess(), assistant = emptySet())
            val updated = old.clearObservations().copy(settings = ProfileSettings(
                voice.copy(prewarm = global.prewarm.filter { it.profileId == old.id }.toSet()), policy))
            check(db.update("profiles", ContentValues().apply { put("data", updated.json().toString()) },
                "id=?", arrayOf(old.id)) == 1)
        }
    }

    fun recover() {
        writableDatabase.transaction {
            rawQuery("SELECT payload FROM messages WHERE pending=1", null).use { cursor ->
                val pending = cursor.all { Message.read(JSONObject(getString(0))) }
                for (m in pending) {
                    val voice = m.voice && m.role == Role.Assistant
                    replaceMessage(m.copy(
                        status = if (voice) Status.Interrupted else Status.Stopped,
                        note = if (voice) "Playback interrupted. Audio was not saved." else
                            "Interrupted when the app closed. Nothing was sent again.",
                        cards = m.cards.map { if (it.result.isEmpty() && !it.server) it.copy(stage = "Interrupted") else it }
                    ))
                }
            }
        }
    }

    fun preferences(): Preferences = readableDatabase.rawQuery("SELECT data FROM preferences WHERE id=1", null).use {
        if (it.moveToFirst()) Preferences.read(JSONObject(it.getString(0))) else Preferences()
    }

    fun preferences(p: Preferences) {
        check(writableDatabase.insertWithOnConflict("preferences", null, ContentValues().apply {
            put("id", 1)
            put("data", p.json().toString())
        }, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
    }

    fun profiles(): List<Profile> = readableDatabase.rawQuery("SELECT data FROM profiles ORDER BY rowid", null)
        .use { c -> c.all { Profile.read(JSONObject(getString(0))) } }

    fun save(p: Profile) {
        writableDatabase.transaction {
            val values = ContentValues().apply { put("id", p.id); put("data", p.json().toString()) }
            if (update("profiles", values, "id=?", arrayOf(p.id)) == 0) insertOrThrow("profiles", null, values)
        }
    }

    fun hasChats(profileId: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM chats WHERE profileId=? LIMIT 1", arrayOf(profileId)).use { it.moveToFirst() }

    fun deleteProfile(id: String) {
        check(!hasChats(id))
        writableDatabase.delete("profiles", "id=?", arrayOf(id))
    }

    fun list(query: String = "", archived: Boolean = false): List<Chat> {
        val filter = query.trim()
        val search = if (filter.isEmpty()) "" else
            """ AND (instr(lower(title),lower(?))>0 OR instr(lower(draft),lower(?))>0
                OR EXISTS(SELECT 1 FROM messages m WHERE m.chat=chats.id AND instr(lower(m.body),lower(?))>0))"""
        val args = if (filter.isEmpty()) emptyArray() else arrayOf(filter, filter, filter)
        return readableDatabase.rawQuery("""
            SELECT id,profileId,model,title,updated,pinned,archived,controls,substr(draft,1,80) AS draft,
                NULL AS attachment,parent,realtime,retryTurn,NULL AS panel,sourceProfile FROM chats WHERE archived=${if (archived) 1 else 0}
                AND (title <> 'New conversation' OR draft <> '' OR attachment IS NOT NULL OR pinned=1
                OR EXISTS(SELECT 1 FROM messages WHERE chat=chats.id)) $search
            ORDER BY pinned DESC, updated DESC
        """.trimIndent(), args).use { c -> c.all { asChat() } }
    }

    fun chat(id: String): Chat? = readableDatabase.rawQuery("SELECT * FROM chats WHERE id=?", arrayOf(id))
        .use { if (it.moveToFirst()) it.asChat() else null }

    fun messages(id: String): List<Message> = readableDatabase.rawQuery(
        "SELECT payload FROM messages WHERE chat=? ORDER BY seq", arrayOf(id)
    ).use { c -> c.all { Message.read(JSONObject(getString(0))) } }

    fun create(chat: Chat, initial: List<Message> = emptyList()) {
        writableDatabase.transaction {
            insertOrThrow("chats", null, chat.values())
            for (m in initial) add(chat.id, m)
        }
    }

    fun change(chat: Chat) {
        writableDatabase.update("chats", chat.values(), "id=?", arrayOf(chat.id))
    }

    fun draft(id: String, text: String, time: Long) {
        writableDatabase.update("chats", ContentValues().apply {
            put("draft", text)
            put("updated", time)
        }, "id=?", arrayOf(id))
    }

    fun append(chat: Chat, items: List<Message>) {
        writableDatabase.transaction {
            check(update("chats", chat.values(), "id=?", arrayOf(chat.id)) == 1)
            items.forEach { add(chat.id, it) }
        }
    }

    fun editMessage(m: Message) = writableDatabase.replaceMessage(m)
    private fun SQLiteDatabase.replaceMessage(m: Message) {
        update("messages", m.values(), "id=?", arrayOf(m.id))
    }
    private fun SQLiteDatabase.add(chatId: String, m: Message) {
        insertOrThrow("messages", null, m.values().apply { put("chat", chatId) })
    }
    private fun Message.values() = ContentValues().apply {
        put("id", id)
        put("body", text)
        put("payload", json().toString())
        put("pending", if (status in listOf(Status.Writing, Status.Playing)) 1 else 0)
    }

    fun delete(id: String) {
        val files = readableDatabase.rawQuery(
            "SELECT message FROM recordings JOIN messages ON message=messages.id WHERE messages.chat=?", arrayOf(id)
        ).use { it.all { getString(0) } }
        writableDatabase.delete("chats", "id=?", arrayOf(id))
        files.forEach(audio::discard)
    }

    fun claim(turnId: String, digest: String): Boolean =
        writableDatabase.insertWithOnConflict("executions", null, ContentValues().apply {
            put("turn", turnId)
            put("fingerprint", digest)
        }, SQLiteDatabase.CONFLICT_IGNORE) != -1L

    private fun Chat.values() = ContentValues().apply {
        check(!temporary) { "Temporary chats cannot be persisted" }
        put("id", id)
        put("profileId", profileId)
        put("model", model)
        put("title", title)
        put("updated", updated)
        put("pinned", if (pinned) 1 else 0)
        put("archived", if (archived) 1 else 0)
        put("controls", controls.json().toString())
        put("draft", draft)
        put("attachment", attachment?.json()?.toString())
        put("parent", parent)
        put("realtime", if (realtime) 1 else 0)
        put("retryTurn", retryTurn)
        put("panel", panel?.json()?.toString())
        put("sourceProfile", sourceProfile)
    }
    private fun Cursor.asChat(): Chat {
        fun field(key: String) = getString(getColumnIndexOrThrow(key))
        return Chat(field("id"), field("profileId"), field("model"), field("title"),
            getLong(getColumnIndexOrThrow("updated")), field("pinned") == "1", field("archived") == "1",
            Controls.read(JSONObject(field("controls"))), field("draft"),
            field("attachment")?.let { Attachment.read(JSONObject(it)) }, field("parent"),
            field("realtime") == "1", field("retryTurn"), field("panel")?.let { PanelState.read(JSONObject(it)) },
            sourceProfile = field("sourceProfile"))
    }
    private fun <T> Cursor.all(value: Cursor.() -> T) = buildList {
        while (moveToNext()) add(value())
    }

    companion object {
        const val VERSION = 5
        fun createV1(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE preferences(id INTEGER PRIMARY KEY, data TEXT NOT NULL)")
            db.execSQL("CREATE TABLE profiles(id TEXT PRIMARY KEY, data TEXT NOT NULL)")
            db.execSQL("""CREATE TABLE chats(
                id TEXT PRIMARY KEY, profileId TEXT NOT NULL REFERENCES profiles(id) ON DELETE RESTRICT,
                model TEXT NOT NULL, title TEXT NOT NULL, updated INTEGER NOT NULL, pinned INTEGER NOT NULL,
                archived INTEGER NOT NULL, controls TEXT NOT NULL, draft TEXT NOT NULL, attachment TEXT)""")
            db.execSQL("""CREATE TABLE messages(
                seq INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT NOT NULL UNIQUE,
                chat TEXT NOT NULL REFERENCES chats(id) ON DELETE CASCADE,
                body TEXT NOT NULL, payload TEXT NOT NULL, pending INTEGER NOT NULL)""")
        }
    }
}

/** Deliberate allowlist. No profile, network, credential, tool argument, attachment or draft blobs. */
fun exportChat(chat: Chat, messages: List<Message>, out: OutputStream) {
    check(!chat.temporary)
    out.bufferedWriter(Charsets.UTF_8).use { writer ->
        writer.appendLine("# ${chat.title}").appendLine()
        for (message in messages) {
            writer.appendLine(if (message.role == Role.User) "## You" else "## Nostos").appendLine()
            writer.appendLine(message.text).appendLine()
            message.file?.let { writer.appendLine("*Attachment omitted*").appendLine() }
            if (message.status != Status.Complete) writer.appendLine("*${message.status}*").appendLine()
            for (tool in message.cards) writer.appendLine("*Tool · ${tool.name} · ${tool.stage}*").appendLine()
        }
    }
}
