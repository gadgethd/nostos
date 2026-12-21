package dev.nostos

import android.database.sqlite.SQLiteFullException
import androidx.core.database.sqlite.transaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.data.History
import dev.nostos.voice.Pcm
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Every test owns its database and archive. No device-wide disk or storage settings change. */
@RunWith(AndroidJUnit4::class)
class RecordingRecoveryTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "recordings-${uid()}.db"
    private var db = History(context, name)
    private val folder = File(context.noBackupFilesDir, "speech-$name")
    private val chat = Chat(profileId = uid(), model = "Orion", title = "A saved call")
    private val input = Message(role = Role.User, text = "A question", voice = true)
    private val replies = List(3) { Message(role = Role.Assistant, text = "Answer $it", voice = true) }
    private val samples = ByteArray(4_800) { (it % 11).toByte() }

    @Before fun seed() {
        db.save(Profile(id = chat.profileId, name = "Studio", base = "https://studio.example/v1", model = chat.model))
    }

    @After fun cleanup() {
        db.close()
        context.deleteDatabase(name)
        folder.deleteRecursively()
    }

    private fun store(m: Message, partial: Boolean = false) =
        db.audio.save(m.id, Pcm(24_000), listOf(samples), partial, 1_048_576)

    private fun reopen() {
        db.close()
        db = History(context, name)
        db.recover()
        db.audio.recover(1_048_576)
    }

    @Test fun writerSyncsEachCommitBeforeAndAfterReopeningTheArchive() {
        fun verifyWriter() {
            val sql = db.writableDatabase
            assertTrue(sql.isWriteAheadLoggingEnabled)
            sql.transaction {
                rawQuery("PRAGMA synchronous", null).use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals(2, rows.getInt(0)) // FULL, including commits between WAL checkpoints.
                }
                rawQuery("PRAGMA secure_delete", null).use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals(1, rows.getInt(0))
                }
            }
        }
        verifyWriter()
        db.create(chat, listOf(input, replies.first()))
        assertTrue(store(replies.first()))
        reopen()
        verifyWriter()
        assertEquals(listOf(input, replies.first()), db.messages(chat.id))
        assertArrayEquals(samples, db.audio.read(db.audio.entries().single()))
    }

    @Test fun trimIsOldestFirstAndDeletingOneChatKeepsTheOtherRecording() {
        val other = chat.copy(id = uid(), title = "Another call")
        db.create(chat, listOf(input, replies[0], replies[2]))
        db.create(other, listOf(replies[1]))
        assertFalse(store(input))
        assertTrue(store(replies[0]))
        assertTrue(store(replies[1]))
        assertTrue(store(replies[2], partial = true))
        db.audio.trim(samples.size * 2L)
        reopen()
        val kept = db.audio.entries()
        assertEquals(replies.drop(1).map { it.id }, kept.map { it.message })
        assertTrue(kept.last().partial)
        assertFalse(File(folder, "${replies.first().id}.pcm").exists())
        assertEquals(listOf(input, replies[0], replies[2]), db.messages(chat.id))
        db.delete(chat.id)
        assertEquals(listOf("${replies[1].id}.pcm"), folder.list()?.toList())
        assertArrayEquals(samples, db.audio.read(db.audio.entries().single()))
        assertEquals(replies[1], db.messages(other.id).single())
    }

    @Test fun interruptedPlaybackAndStrayFilesCannotBecomeCompletedRecordings() {
        val pending = replies.last().copy(status = Status.Playing,
            cards = listOf(ToolCard("a", "calculator", "{}", stage = "Awaiting approval")))
        db.create(chat, listOf(input, replies[0], replies[1], pending))
        assertTrue(store(replies[0]))
        assertTrue(store(replies[1]))
        assertTrue(db.claim(pending.turnId, "already-dispatched"))
        File(folder, "${replies[0].id}.pcm").writeBytes(byteArrayOf(1, 2))
        File(folder, "${uid()}.pcm").writeBytes(samples)
        File(folder, "${uid()}.pcm.new").writeBytes(samples)
        reopen()
        val result = db.messages(chat.id).last()
        assertEquals(Status.Interrupted, result.status)
        assertEquals(pending.text, result.text)
        assertEquals("Interrupted", result.cards.single().stage)
        assertFalse(db.claim(pending.turnId, "already-dispatched"))
        assertEquals(listOf("${replies[1].id}.pcm"), folder.list()?.toList())
        assertEquals(replies[1].id, db.audio.entries().single().message)
    }

    @Test fun fullDatabaseAfterWritingAudioKeepsOriginalMessagesAndCleansTheNewFile() {
        db.create(chat, listOf(input) + replies)
        assertTrue(store(replies[0]))
        val sql = db.writableDatabase
        // Limit only this test database. A trigger requests more pages than remain
        // after the PCM write, exercising a real SQLITE_FULL without filling the disk.
        sql.execSQL("CREATE TABLE capacity_probe (data BLOB)")
        sql.execSQL("""CREATE TRIGGER low_capacity AFTER INSERT ON recordings BEGIN
            INSERT INTO capacity_probe VALUES(zeroblob(262144)); END""")
        sql.transaction {
            // A transaction checks the writer. A standalone PRAGMA may use a WAL reader.
            fun pragma(name: String) = rawQuery("PRAGMA $name", null).use { c ->
                check(c.moveToFirst())
                c.getLong(0)
            }
            assertEquals(1L, pragma("secure_delete"))
            assertEquals(pragma("page_count"), pragma("max_page_count=1"))
            assertEquals(pragma("page_count"), pragma("max_page_count"))
        }
        assertThrows(SQLiteFullException::class.java) { store(replies[1]) }
        assertFalse(File(folder, "${replies[1].id}.pcm").exists())
        sql.execSQL("DROP TRIGGER low_capacity")
        reopen()
        assertEquals(listOf(input) + replies, db.messages(chat.id))
        assertEquals(replies.first().id, db.audio.entries().single().message)
        assertArrayEquals(samples, db.audio.read(db.audio.entries().single()))
        assertTrue(store(replies[1]))
    }
}
