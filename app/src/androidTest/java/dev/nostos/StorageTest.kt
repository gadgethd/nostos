package dev.nostos

import android.content.*
import android.database.*
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.data.*
import dev.nostos.net.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.util.Base64
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

internal fun deviceServer() = MockWebServer().apply { start(InetAddress.getLoopbackAddress(), 0) }
internal fun MockWebServer.base(): String =
    url("/demo/v1").newBuilder().host(InetAddress.getLoopbackAddress().hostAddress!!).build().toString()

@RunWith(AndroidJUnit4::class)
class StorageTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun migrationPendingRecoveryOfflineSearchAndGuardedRetry() {
        val name = "migration-${uid()}.db"
        val p = Profile(name = "Sample",model = "Orion",base = "https://inference.example/v1")
        val c = Chat(profileId = p.id,model = p.model,title = "Walks",draft = "A saved draft")
        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                History.createV1(db)
                db.execSQL("INSERT INTO profiles VALUES(?,?)",arrayOf(p.id,p.json().toString()))
                db.execSQL("INSERT INTO chats VALUES(?,?,?,?,?,?,?,?,?,NULL)",
                    arrayOf<Any>(c.id,p.id,p.model,c.title,c.updated,0,0,c.controls.json().toString(),c.draft))
                db.version = 1
            }
            val pending = Message(role = Role.Assistant,status = Status.Writing,text = "Partial answer",
                cards = listOf(ToolCard("requested","calculator","{}")))
            val spoken = Message(role = Role.Assistant,status = Status.Playing,voice = true,text = "Interrupted speech")
            History(context,name).use { db ->
                assertEquals(c,db.chat(c.id))
                assertEquals(History.VERSION,db.readableDatabase.version)
                assertEquals(p,db.profiles().single())
                db.append(c,listOf(pending,spoken))
                assertTrue(db.claim(pending.turnId,"example"))
            }
            History(context,name).use { db ->
                db.recover()
                db.recover()
                val entries = db.messages(c.id)
                assertEquals(Status.Stopped,entries.first().status)
                assertEquals("Interrupted",entries.first().cards.single().stage)
                assertEquals(Status.Interrupted,entries.last().status)
                assertEquals(c.draft,db.chat(c.id)?.draft)
                assertEquals(c.id,db.list("PARTIAL").single().id)
                assertEquals(c.id,db.list("saved draft").single().id)
                assertTrue(db.list("%").isEmpty())
                assertFalse(db.claim(pending.turnId,"example"))
                assertThrows(IllegalStateException::class.java) { db.deleteProfile(p.id) }
                db.change(c.copy(archived = true))
                assertTrue(db.list().isEmpty())
                assertEquals(c.id,db.list(archived = true).single().id)
                db.delete(c.id)
                assertTrue(db.messages(c.id).isEmpty())
                db.deleteProfile(p.id)
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun credentialIsBoundToOneDestinationExcludedFromDbAndExport() {
        val vault = Vault(context)
        val marker = uid()
        val base = "https://one.example/service"
        val ref = vault.put(base,marker)
        val name = "keys-${uid()}.db"
        try {
            assertEquals(marker,vault.get(base,ref))
            assertThrows(Exception::class.java) { vault.get("https://two.example/service",ref) }
            assertThrows(Exception::class.java) { vault.get("$base/another",ref) }
            val ciphertext = File(context.noBackupFilesDir,"credentials/$ref").readBytes()
            assertFalse(ciphertext.decodeToString().contains(marker))
            val p = Profile(base = base,model = "Orion",credential = ref)
            val c = Chat(profileId = p.id,model = p.model,draft = "unsent",controls = Controls(instructions = "private system"))
            val file = Attachment(Kind.Text,"private-name","text/plain","private blob")
            val messages = listOf(Message(role = Role.User,text = "Visible",file = file),
                Message(role = Role.Assistant,text = "Answer",cards = listOf(ToolCard("call","calculator","private args","private result"))))
            History(context,name).use { db ->
                db.save(p)
                db.create(c,messages)
                val bytes = ByteArrayOutputStream()
                exportChat(c,db.messages(c.id),bytes)
                val text = bytes.toString("UTF-8")
                assertTrue(text.contains("Visible") && text.contains("Answer"))
                for (hidden in listOf(marker,ref,"private",base,"unsent")) assertFalse(text.contains(hidden))
            }
            assertFalse(context.getDatabasePath(name).readBytes().decodeToString().contains(marker))
        } finally {
            vault.delete(ref)
            context.deleteDatabase(name)
        }
        assertThrows(Exception::class.java) { vault.get(base,ref) }
    }

    @Test fun networkPolicyBlocksUnapprovedLanAndRedirectOnAndroid() = runBlocking {
        deviceServer().use { server ->
            deviceServer().use { other ->
                val p = Profile(base = server.base())
                val net = Transport()
                assertThrows(Problem::class.java) { runBlocking { net.models(p) } }
                assertEquals(0,server.requestCount)
                other.enqueue(MockResponse().setResponseCode(200))
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location",other.base()))
                val trusted = p.copy(trusted = true)
                assertThrows(Problem::class.java) { runBlocking { net.models(trusted,"temporary") } }
                assertEquals(0,other.requestCount)
                server.enqueue(MockResponse().setBody("""{"data":[{"id":"Orion"}]}"""))
                assertEquals("Orion",net.models(trusted).single().id)
                assertEquals(2,server.requestCount)
                assertEquals("/demo/v1/models",server.takeRequest().path)
                assertNull(server.takeRequest().getHeader("Authorization"))
            }
        }
    }

    @Test fun onlyPickerContentIsReadAndImagesLoseMetadata() {
        val uri = Uri.parse("content://fixture.example/test")
        val input = File.createTempFile("fixture-",".txt",context.cacheDir)
        try {
            val provider = object : ContentProvider() {
                var allowed = false
                var mime = "text/plain"
                override fun onCreate() = true
                override fun getType(uri: Uri) = mime
                override fun openFile(uri: Uri,mode: String): ParcelFileDescriptor {
                    if (!allowed) throw SecurityException("Access denied")
                    return ParcelFileDescriptor.open(input,ParcelFileDescriptor.MODE_READ_ONLY)
                }
                override fun query(uri: Uri,projection: Array<out String>?,selection: String?,selectionArgs: Array<out String>?,sortOrder: String?) =
                    MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf("folder/test")) }
                override fun insert(uri: Uri,values: ContentValues?): Uri? = null
                override fun delete(uri: Uri,selection: String?,selectionArgs: Array<out String>?) = 0
                override fun update(uri: Uri,values: ContentValues?,selection: String?,selectionArgs: Array<out String>?) = 0
            }
            val resolver = ContentResolver.wrap(provider)
            input.writeText("Synthetic attachment")
            fun load() = Attachments.load(resolver,uri,Protocol.Chat)
            assertThrows(Problem::class.java) { Attachments.load(resolver,Uri.fromFile(input),Protocol.Chat) }
            assertThrows(SecurityException::class.java) { load() }
            provider.allowed = true
            val text = load()
            assertEquals("test",text.name)
            assertEquals("Synthetic attachment",text.data)
            input.writeBytes(ByteArray(Attachments.MAX_TEXT+1))
            assertThrows(Problem::class.java) { load() }
            provider.mime = "application/pdf"
            input.writeText("%PDF-synthetic")
            assertThrows(Problem::class.java) { load() }
            assertEquals(Kind.Pdf,Attachments.load(resolver,uri,Protocol.Responses).kind)
            provider.mime = "image/jpeg"
            val b = Bitmap.createBitmap(48,32,Bitmap.Config.ARGB_8888)
            input.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG,95,it) }
            b.recycle()
            ExifInterface(input).apply { setAttribute(ExifInterface.TAG_ARTIST,"sample-artist");saveAttributes() }
            val cleaned = Base64.getDecoder().decode(load().data)
            assertNull(ExifInterface(cleaned.inputStream()).getAttribute(ExifInterface.TAG_ARTIST))
        } finally { input.delete() }
    }
}
