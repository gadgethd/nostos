package dev.nostos

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nostos.core.*
import dev.nostos.net.*
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Exercise the actual activity result contracts without opening a camera or any personal files. */
@RunWith(AndroidJUnit4::class)
class AttachmentFlowTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val server = deviceServer()
    private val profile = Profile(name = "Studio", base = server.base(), trusted = true, model = "Vision",
        stream = false, catalog = listOf(ModelInfo("Vision", image = true), ModelInfo("Text", image = false)))
    @get:Rule(order = 0) val fixture = FixtureState { db ->
        db.save(profile)
        db.preferences(Preferences(welcomeDone = true, selected = profile.id))
    }
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private val w get() = fixture.w
    private val context get() = ins.targetContext
    private val directory get() = context.cacheDir.resolve("camera")
    private val files = mutableListOf<File>()
    private val intents = CopyOnWriteArrayList<Intent>()
    @Volatile private var next: Uri? = null
    @Volatile private var capture = false
    @Volatile private var switchDuringExport = false

    private val picker = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
            if (intent.component?.className == MainActivity::class.java.name) return null
            intents += Intent(intent)
            if (switchDuringExport && intent.action == Intent.ACTION_CREATE_DOCUMENT) {
                // Simulate a chat switch while the system document picker owns the screen.
                w.newChat()
                w.draft("Unrelated conversation")
            }
            if (capture && intent.action == MediaStore.ACTION_IMAGE_CAPTURE) {
                val output = IntentCompat.getParcelableExtra(intent, MediaStore.EXTRA_OUTPUT, Uri::class.java)
                checkNotNull(output)
                writePhoto(output)
                return Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            }
            val selection = next
            return if (selection == null) Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            else Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(selection))
        }
    }
    private fun file(type: String): File {
        directory.mkdirs()
        return File.createTempFile("test-", type, directory).also(files::add)
    }
    private fun uri(file: File) = FileProvider.getUriForFile(context, "${context.packageName}.capture", file)
    private fun writePhoto(uri: Uri) {
        val bitmap = Bitmap.createBitmap(72, 48, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(android.graphics.Color.rgb(52, 94, 130))
            checkNotNull(context.contentResolver.openOutputStream(uri)).use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 94, it))
            }
        } finally { bitmap.recycle() }
    }
    private fun waitFor(predicate: () -> Boolean) = ui.waitUntil(timeoutMillis = 15_000, condition = predicate)
    private fun text(label: String) = ui.onNodeWithText(label)
    private fun tap(label: String) = ui.onNode(hasText(label) and hasClickAction()).performScrollTo().performClick()
    private fun icon(label: String) = ui.onNodeWithContentDescription(label)
    private fun draft() = ui.onNodeWithTag("draft")
    private fun item(label: String, afterTyping: Boolean = false) {
        ui.tapComposerAction(icon("Add"), afterTyping)
        // The dropdown is a separate Android window. Wait for its first layout.
        waitFor { text(label).isDisplayed() }
        text(label).performClick()
    }
    private fun answer(value: String) {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody(obj("choices" to JSONArray().put(obj("message" to obj("content" to value),
                "finish_reason" to "stop"))).toString()))
    }

    @Before fun setup() {
        Assume.assumeTrue("Clipboard checks require an isolated emulator",
            Build.HARDWARE in listOf("ranchu", "goldfish") && context.packageName.endsWith(".debug"))
        waitFor { w.ready && w.chat != null }
        ins.addMonitor(picker)
    }
    @After fun cleanup() {
        ins.removeMonitor(picker)
        ui.runOnIdle { w.pauseAudio(); w.stop() }
        files.forEach { it.delete() }
        server.shutdown()
    }

    @Test fun photoReplacementAndCameraCancellationAreLocalUntilSend() {
        draft().performTextInput("What colour is this?")
        val picked = file(".jpg")
        next = uri(picked).also(::writePhoto)
        item("Photos", afterTyping = true)
        waitFor { w.chat?.attachment?.kind == Kind.Image && !w.attachmentLoading }
        val original = w.chat!!.attachment
        assertEquals(picked.name, original?.name)
        assertEquals(1, intents.size)
        icon("Remove attachment").assertExists()
        next = null
        item("Camera")
        text("Replace the attachment?").assertExists()
        text("Cancel").performClick()
        assertEquals(1, intents.size)
        item("Camera")
        text("Choose file").performClick()
        waitFor { intents.size == 2 && w.pickerChat.isEmpty() }
        assertEquals(original, w.chat!!.attachment)
        assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, intents.last().action)
        assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith("photo-") })
        capture = true
        item("Camera")
        text("Choose file").performClick()
        waitFor { w.chat?.attachment?.name?.startsWith("photo-") == true && !w.attachmentLoading }
        assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith("photo-") })
        assertEquals(0, server.requestCount)
        assertEquals("What colour is this?", w.chat!!.draft)
        ui.runOnIdle { w.choose(profile, "Text") }
        icon("Send message").assertIsNotEnabled()
        ui.runOnIdle { w.choose(profile, "Vision") }
        answer("Blue.")
        ui.tapSend(afterTyping = false)
        waitFor { !w.sending && w.messages.lastOrNull()?.text == "Blue." }
        val body = JSONObject(server.takeRequest().body.readUtf8())
        val content = body.getJSONArray("messages").objects().last().getJSONArray("content")
        assertEquals("What colour is this?", content.getJSONObject(0).str("text"))
        assertTrue(content.getJSONObject(1).getJSONObject("image_url").str("url").startsWith("data:image/jpeg;base64,"))
        assertFalse("photo-" in body.toString() || picked.name in body.toString())
        assertEquals(1, server.requestCount)
    }

    @Test fun unsupportedImageDoesNotLaunchPickerAndCancelledFileCannotReplaceDraft() {
        ui.runOnIdle { w.choose(profile, "Text") }
        item("Photos")
        ui.onNodeWithText("no image support", substring = true).assertExists()
        item("Camera")
        assertTrue(intents.isEmpty())
        val document = file(".txt").apply { writeText("Private fixture contents") }
        next = uri(document)
        item("Files")
        waitFor { w.chat?.attachment?.kind == Kind.Text }
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, intents.single().action)
        val offered = requireNotNull(intents.single().getStringArrayExtra(Intent.EXTRA_MIME_TYPES))
        assertTrue("text/plain" in offered)
        assertFalse("application/pdf" in offered || offered.any { it.startsWith("image/") })
        val original = w.chat!!.attachment
        next = null
        item("Files")
        text("Choose file").performClick()
        waitFor { intents.size == 2 && w.pickerChat.isEmpty() }
        assertEquals(original, w.chat!!.attachment)
        ui.activityRule.scenario.recreate()
        icon("Remove attachment").performClick()
        assertNull(w.chat!!.attachment)
        assertEquals(0, server.requestCount)
    }

    @Test fun exportKeepsTheSelectedConversationWhenTheActiveChatChanges() {
        val original = w.chat!!.id
        answer("The last ferry leaves at dusk.")
        draft().performTextInput("Ferry times")
        ui.tapSend()
        waitFor { !w.sending && w.messages.lastOrNull()?.status == Status.Complete }
        val output = file(".md")
        next = uri(output)
        switchDuringExport = true
        icon("Chat options").performClick()
        tap("Export Markdown")
        waitFor { output.length() > 0 }
        assertNotEquals(original, w.chat?.id)
        assertEquals("Unrelated conversation", w.chat?.draft)
        val markdown = output.readText()
        assertTrue("Ferry times" in markdown && "The last ferry leaves at dusk." in markdown)
        assertFalse("Unrelated conversation" in markdown)
        switchDuringExport = false
        val fromHistory = file(".md")
        next = uri(fromHistory)
        icon("Conversations").performClick()
        icon("Actions for Ferry times").performClick()
        tap("Export Markdown")
        waitFor { fromHistory.length() > 0 }
        assertEquals(markdown, fromHistory.readText())
        assertEquals("Unrelated conversation", w.chat?.draft)
        assertEquals(1, server.requestCount)
    }

    @Test fun documentMarkdownCopyExportAndRegenerationKeepTheOriginal() {
        val id = w.chat!!.id
        val document = file(".txt").apply { writeText("Sample: 21 twice") }
        next = uri(document)
        item("Files")
        waitFor { !w.busy && w.chat?.attachment != null }
        val backticks = "\u0060".repeat(3)
        val code = "val product = 21 * 2"
        val response = "**Double it**\n\n${backticks}kotlin\n$code\n$backticks"
        answer(response)
        draft().performTextInput("Show a formula")
        draft().assertIsFocused().assertTextEquals("Show a formula")
        ui.runOnIdle {
            assertEquals(document.name, w.chat?.attachment?.name)
            assertTrue(w.canSend)
        }
        ui.tapSend()
        val request = server.takeRequest(15, TimeUnit.SECONDS)
        assertNotNull("No document request reached the test server. Sending=${w.sending}, messages=${w.messages.size}", request)
        val body = requireNotNull(request).body.readUtf8()
        assertTrue("Sample: 21 twice" in body)
        assertFalse(document.name in body)
        waitFor { !w.sending }
        assertEquals(1, server.requestCount)
        assertEquals(Status.Complete, w.messages.lastOrNull()?.status)
        assertEquals(response, w.messages.last().text)
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        fun copied() = clipboard?.primaryClip?.getItemAt(0)?.text?.toString()
        icon("Copy code").performClick()
        waitFor { copied()?.trim() == code }
        assertTrue(clipboard?.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        icon("Copy reply").performClick()
        waitFor { copied() == response }
        clipboard?.clearPrimaryClip()
        val output = file(".md")
        next = uri(output)
        icon("Chat options").performClick()
        tap("Export Markdown")
        waitFor { output.length() > 0 }
        val exported = output.readText()
        assertTrue("Show a formula" in exported && code in exported && "Attachment omitted" in exported)
        assertFalse(document.name in exported || document.readText() in exported || profile.base in exported)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, intents.last().action)
        icon("Regenerate").performClick()
        text("Cancel").performClick()
        assertEquals(1, server.requestCount)
        answer("A different explanation.")
        icon("Regenerate").performClick()
        text("Regenerate").performClick()
        waitFor { !w.sending && w.messages.lastOrNull()?.text == "A different explanation." }
        assertEquals(id, w.chat!!.parent)
        assertEquals(response, fixture.db.messages(id).last().text)
        assertEquals(2, server.requestCount)
        text("Show a formula").performScrollTo().performClick()
        tap("Edit in new branch")
        waitFor { w.messages.isEmpty() }
        draft().assertTextContains("Show a formula")
        assertEquals(document.readText(), w.chat?.attachment?.data)
        assertEquals(2, server.requestCount)
    }
}
