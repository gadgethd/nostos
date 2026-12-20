package dev.nostos.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import dev.nostos.core.uid
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Random references only in the chat database. Every key is bound to a destination. */
class Vault(context: Context) {
    private val folder = File(context.noBackupFilesDir, "credentials")
    private val store by lazy { KeyStore.getInstance(PROVIDER).apply { load(null) } }
    private fun file(ref: String): AtomicFile {
        require(ref.matches(Regex("[a-f0-9-]{36}")))
        return AtomicFile(File(folder, ref))
    }

    @Synchronized
    fun put(destination: String, secret: String): String {
        require(secret.isNotBlank() && secret.length <= 8192 && secret.all { it.code in 33..126 })
        val ref = uid()
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(KeyGenParameterSpec.Builder(PREFIX + ref,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        val aes = generator.generateKey()
        try {
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.ENCRYPT_MODE, aes)
            cipher.updateAAD(destination.toByteArray())
            val sealed = cipher.doFinal(secret.toByteArray())
            val target = file(ref)
            val out = target.startWrite()
            try {
                out.write(cipher.iv)
                out.write(sealed)
                target.finishWrite(out)
            } catch (e: Exception) {
                target.failWrite(out)
                throw e
            }
            return ref
        } catch (e: Exception) {
            delete(ref)
            throw e
        }
    }

    @Synchronized
    fun get(destination: String, ref: String): String {
        if (ref.isEmpty()) return ""
        val bytes = file(ref).readFully()
        val aes = store.getKey(PREFIX + ref, null) as SecretKey
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, aes, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(destination.toByteArray())
        return String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    }

    @Synchronized
    fun delete(ref: String) {
        if (ref.isEmpty()) return
        file(ref).delete()
        store.deleteEntry(PREFIX + ref)
    }

    companion object {
        private const val PROVIDER = "AndroidKeyStore"
        private const val PREFIX = "nostos.endpoint."
        private const val TRANSFORM = "AES/GCM/NoPadding"
    }
}
