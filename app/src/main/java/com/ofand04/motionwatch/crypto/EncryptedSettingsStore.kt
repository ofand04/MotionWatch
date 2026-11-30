package com.ofand04.motionwatch.crypto

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom

/** Small encrypted settings file; no credentials are stored in plaintext preferences. */
class EncryptedSettingsStore(context: Context) {
    private val file = File(context.noBackupFilesDir, "motionwatch/settings.bin")
    private val cipher = KeystoreCipher()
    private val lock = Any()

    fun get(key: String, fallback: String = ""): String = synchronized(lock) {
        readObject().optString(key, fallback)
    }

    fun getBoolean(key: String, fallback: Boolean = false): Boolean = synchronized(lock) {
        readObject().optBoolean(key, fallback)
    }

    fun put(key: String, value: String) = synchronized(lock) {
        val json = readObject()
        json.put(key, value)
        writeObject(json)
    }

    fun putBoolean(key: String, value: Boolean) = synchronized(lock) {
        val json = readObject()
        json.put(key, value)
        writeObject(json)
    }

    fun getOrCreateDatabaseKey(): ByteArray = synchronized(lock) {
        val json = readObject()
        val existing = json.optString(KEY_TDLIB_DB, "")
        if (existing.isNotBlank()) {
            return@synchronized Base64.decode(existing, Base64.NO_WRAP)
        }
        val bytes = ByteArray(32).also(SecureRandom()::nextBytes)
        json.put(KEY_TDLIB_DB, Base64.encodeToString(bytes, Base64.NO_WRAP))
        writeObject(json)
        bytes
    }

    private fun readObject(): JSONObject {
        if (!file.isFile) return JSONObject()
        return try {
            val encrypted = FileInputStream(file).use { it.readBytes() }
            JSONObject(String(cipher.decryptBytes(SETTINGS_KEY_ALIAS, encrypted), Charsets.UTF_8))
        } catch (error: Exception) {
            throw IllegalStateException("Could not decrypt MotionWatch settings. Keystore state may have changed.", error)
        }
    }

    private fun writeObject(json: JSONObject) {
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, "${file.name}.new")
        val encrypted = cipher.encryptBytes(SETTINGS_KEY_ALIAS, json.toString().toByteArray(Charsets.UTF_8))
        FileOutputStream(temporary).use { output ->
            output.write(encrypted)
            output.fd.sync()
        }
        try {
            Files.move(
                temporary.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private const val SETTINGS_KEY_ALIAS = "motionwatch.settings.aes.v1"
        private const val KEY_TDLIB_DB = "tdlib_database_key"
    }
}
