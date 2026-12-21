package dev.nostos.data

import android.content.ContentValues
import android.content.Context
import android.util.AtomicFile
import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.voice.Pcm
import java.io.File
import java.util.zip.CRC32

data class Recording(val message: String, val saved: Long, val format: Pcm, val bytes: Long,
    val checksum: Long, val partial: Boolean) {
    val durationMs get() = bytes * 1000 / (format.rate * format.frameBytes)
}

/** Use the same oldest-first order for the confirmation and the archive operation. */
fun recordingsToRemove(oldestFirst: List<Recording>, limitBytes: Long): List<Recording> {
    var excess = oldestFirst.sumOf { it.bytes } - limitBytes.coerceAtLeast(0L)
    return oldestFirst.takeWhile {
        if (excess <= 0) return@takeWhile false
        excess -= it.bytes
        true
    }
}

/**
 * Assistant PCM16 only. The database and each private file are independently
 * atomic. A crash between commits leaves an unreferenced file for recover().
 * Serialized by Workspace's database dispatcher. Never evicts chat content.
 */
class AudioArchive(context: Context, dbName: String, private val history: History) {
    private val folder = File(context.noBackupFilesDir, "speech-" + File(dbName).name)
    private fun file(id: String): File {
        require(id.matches(Regex("[a-f0-9-]{36}")))
        return File(folder, "$id.pcm")
    }
    fun discard(id: String) { AtomicFile(file(id)).delete() }

    fun entries(): List<Recording> = history.readableDatabase.rawQuery(
        "SELECT message,saved,rate,channels,bytes,checksum,partial FROM recordings ORDER BY saved,rowid", null
    ).use { c -> buildList {
        while (c.moveToNext()) add(Recording(c.getString(0), c.getLong(1), Pcm(c.getInt(2), c.getInt(3)),
            c.getLong(4), c.getLong(5), c.getInt(6) == 1))
    } }

    fun recover(limit: Long) {
        val known = entries()
        val paths = known.map { file(it.message).name }.toHashSet()
        folder.listFiles()?.filter { it.name !in paths }?.forEach { it.delete() }
        for (entry in known) {
            if (entry.bytes !in 1..18_000_000L || file(entry.message).length() != entry.bytes) remove(entry.message)
        }
        trim(limit)
    }

    fun trim(limit: Long) {
        for (entry in recordingsToRemove(entries(), limit)) remove(entry.message)
    }

    fun remove(id: String) {
        history.writableDatabase.delete("recordings", "message=?", arrayOf(id))
        discard(id)
    }

    fun save(id: String, format: Pcm, chunks: List<ByteArray>, partial: Boolean, limit: Long): Boolean {
        val size = chunks.sumOf { it.size.toLong() }
        if (size == 0L || size > limit) return false
        require(size <= 18_000_000 && format.channels in 1..2 && format.rate in 8000..48000 && size % format.frameBytes == 0L)
        val db = history.writableDatabase
        val eligible = db.rawQuery("SELECT payload FROM messages WHERE id=? AND NOT EXISTS (SELECT 1 FROM recordings WHERE message=?)",
            arrayOf(id, id)).use { c ->
            c.moveToFirst() && Message.read(org.json.JSONObject(c.getString(0))).role == Role.Assistant
        }
        if (!eligible) return false
        val checksum = CRC32()
        val target = AtomicFile(file(id))
        val output = target.startWrite()
        try {
            for (chunk in chunks) { output.write(chunk); checksum.update(chunk) }
            target.finishWrite(output)
            check(file(id).length() == size)
            db.insertOrThrow("recordings", null, ContentValues().apply {
                put("message", id)
                put("saved", now())
                put("rate", format.rate)
                put("channels", format.channels)
                put("bytes", size)
                put("checksum", checksum.value)
                put("partial", if (partial) 1 else 0)
            })
        } catch (e: Exception) {
            target.failWrite(output)
            target.delete()
            throw e
        }
        trim(limit)
        return true
    }

    /** Load and verify before opening the speaker. Eviction cannot interrupt an active replay. */
    fun read(entry: Recording): ByteArray {
        val source = file(entry.message)
        requireSafe(entry.bytes in 1..18_000_000L && source.length() == entry.bytes,
            "The saved recording is unavailable.")
        val data = source.readBytes()
        requireSafe(CRC32().apply { update(data) }.value == entry.checksum,
            "The recording is damaged. The transcript is still available.")
        return data
    }
}
