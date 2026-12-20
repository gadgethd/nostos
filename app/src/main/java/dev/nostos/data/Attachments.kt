package dev.nostos.data

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import dev.nostos.core.*
import dev.nostos.net.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64

class PhotoProvider : androidx.core.content.FileProvider()

enum class Pick { Camera, Photos, Files }

object Attachments {
    val types = arrayOf("image/jpeg", "image/png", "image/webp", "text/plain", "text/markdown", "text/csv",
        "application/json", "application/pdf")
    const val MAX_FILE = 600_000
    const val MAX_TEXT = 96_000
    fun load(resolver: ContentResolver, uri: Uri, protocol: Protocol): Attachment {
        requireSafe(uri.scheme == ContentResolver.SCHEME_CONTENT, "Choose a file using the Android picker.")
        val mime = resolver.getType(uri).orEmpty()
        requireSafe(mime in types, "Choose a supported image, PDF or UTF-8 text file.")
        requireSafe(protocol == Protocol.Responses || mime != "application/pdf", "PDF input needs the Responses protocol.")
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }.orEmpty().substringAfterLast('/').take(100)
            .filterNot { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }.ifBlank { "Attachment" }
        val image = mime.startsWith("image/")
        val maximum = when {
            image -> 12_000_000
            mime == "application/pdf" -> MAX_FILE
            else -> MAX_TEXT
        }
        val data = resolver.openInputStream(uri)?.use { src ->
            val stream = ByteArrayOutputStream()
            val block = ByteArray(8192)
            while (true) {
                val n = src.read(block)
                if (n < 0) break
                requireSafe(stream.size() + n <= maximum, "File too large. Limit: ${maximum / 1000} KB.")
                stream.write(block, 0, n)
            }
            stream.toByteArray()
        } ?: throw Problem("The file could not be read.")
        requireSafe(data.isNotEmpty(), "The file is empty.")
        return when {
            image -> sanitiseImage(name, data)
            mime == "application/pdf" -> {
                requireSafe(data.take(5).toByteArray().decodeToString() == "%PDF-", "Invalid PDF.")
                Attachment(Kind.Pdf, name, mime, Base64.getEncoder().encodeToString(data))
            }
            else -> {
                val text = try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString() }
                    catch (_: Exception) { throw Problem("Only UTF-8 text is supported.") }
                requireSafe('\u0000' !in text, "Binary data blocked. Choose a text document.")
                Attachment(Kind.Text, name, mime, text)
            }
        }
    }

    private fun sanitiseImage(name: String, data: ByteArray): Attachment {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)
        requireSafe(options.outWidth in 1..20_000 && options.outHeight in 1..20_000, "Invalid image dimensions.")
        options.inJustDecodeBounds = false
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize.coerceAtLeast(1) > 1800)
            options.inSampleSize = maxOf(options.inSampleSize, 1) * 2
        val image = BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: throw Problem("Image cannot be opened.")
        val exif = runCatching { ExifInterface(data.inputStream()) }.getOrNull()
        val transform = Matrix().apply {
            if (exif?.isFlipped == true) postScale(-1f, 1f)
            postRotate(exif?.rotationDegrees?.toFloat() ?: 0f)
        }
        val rotated = Bitmap.createBitmap(image, 0, 0, image.width, image.height, transform, true)
        val out = ByteArrayOutputStream()
        for (quality in listOf(90, 75, 55, 35)) {
            out.reset()
            rotated.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (out.size() <= MAX_FILE) break
        }
        image.recycle()
        if (rotated !== image) rotated.recycle()
        requireSafe(out.size() in 1..MAX_FILE, "Image too large after compression.")
        return Attachment(Kind.Image, name, "image/jpeg", Base64.getEncoder().encodeToString(out.toByteArray()))
    }
}
