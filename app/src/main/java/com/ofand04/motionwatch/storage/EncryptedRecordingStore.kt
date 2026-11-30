package com.ofand04.motionwatch.storage

import android.content.Context
import android.media.MediaMetadataRetriever
import com.ofand04.motionwatch.crypto.KeystoreCipher
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Encrypted recording store. CameraX writes a temporary MP4 inside noBackupFilesDir;
 * only a successfully finalized MP4 is accepted and converted to authenticated AES-GCM.
 * The encrypted original remains local after a Telegram upload is acknowledged.
 */
class EncryptedRecordingStore(context: Context) {
    private val root = File(context.noBackupFilesDir, "motionwatch")
    val stagingDirectory = File(root, "recording-staging")
    private val readyDirectory = File(root, "recording-ready")
    val uploadStagingDirectory = File(root, "upload-staging")
    val playbackStagingDirectory = File(root, "playback-staging")
    private val indexFile = File(root, "recordings.index")
    private val cipher = KeystoreCipher()
    private val lock = ReentrantLock()

    init {
        stagingDirectory.mkdirs()
        readyDirectory.mkdirs()
        uploadStagingDirectory.mkdirs()
        playbackStagingDirectory.mkdirs()
    }

    data class RecordingEntry(
        val id: String,
        val createdAtMillis: Long,
        val durationMillis: Long,
        val encryptedBytes: Long,
        val uploaded: Boolean = false
    )

    fun importFinalizedFile(source: File, durationMillis: Long): RecordingEntry = lock.withLock {
        require(source.isFile && source.length() > 0L) { "Finalized recording is missing or empty" }
        require(durationMillis > 0L) { "Recording duration must be positive" }
        val id = UUID.randomUUID().toString()
        val temporary = File(readyDirectory, "$id.part")
        val encrypted = File(readyDirectory, "$id.mwv")
        var ciphertextCommitted = false
        try {
            check(readyDirectory.exists() || readyDirectory.mkdirs()) {
                "Cannot create private recordings folder: ${readyDirectory.absolutePath}"
            }
            cipher.encryptFile(RECORDING_KEY_ALIAS, source, temporary, RECORDING_MAGIC)
            FileOutputStream(temporary, true).use { it.fd.sync() }
            try {
                Files.move(
                    temporary.toPath(),
                    encrypted.toPath(),
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), encrypted.toPath())
            }
            ciphertextCommitted = true

            val entry = RecordingEntry(id, System.currentTimeMillis(), durationMillis, encrypted.length())
            val entries = readIndex().toMutableList()
            entries.removeAll { it.id == id }
            entries.add(entry)
            writeIndex(entries)

            // Remove plaintext only after ciphertext and the encrypted index are committed.
            if (!source.delete()) {
                source.renameTo(File(stagingDirectory, "indexed_$id.pending-delete"))
            }
            entry
        } catch (error: Exception) {
            temporary.delete()
            // Keep committed ciphertext if index writing failed; startup recovery rebuilds the index.
            if (!ciphertextCommitted) encrypted.delete()
            throw error
        }
    }

    /** Returns local recordings, newest first, including recordings already uploaded. */
    fun listRecordings(): List<RecordingEntry> = lock.withLock {
        readIndex()
            .filter { File(readyDirectory, "${it.id}.mwv").isFile }
            .sortedByDescending { it.createdAtMillis }
    }

    /** Returns only recordings that still need Telegram delivery. */
    fun pendingIds(): List<String> = lock.withLock {
        readIndex()
            .filter { !it.uploaded && File(readyDirectory, "${it.id}.mwv").isFile }
            .map { it.id }
    }

    fun decryptForUpload(id: String): File = lock.withLock {
        validateId(id)
        val encrypted = File(readyDirectory, "$id.mwv")
        require(encrypted.isFile) { "Encrypted recording no longer exists" }
        val output = File(uploadStagingDirectory, "$id.mp4")
        output.delete()
        try {
            cipher.decryptFile(RECORDING_KEY_ALIAS, encrypted, output, RECORDING_MAGIC)
            output
        } catch (error: Exception) {
            output.delete()
            throw error
        }
    }

    /** Decrypts to app-private temporary storage for in-app playback only. */
    fun decryptForPlayback(id: String): File = lock.withLock {
        validateId(id)
        val encrypted = File(readyDirectory, "$id.mwv")
        require(encrypted.isFile) { "Encrypted recording no longer exists" }
        val output = File(playbackStagingDirectory, "$id-${UUID.randomUUID()}.mp4")
        try {
            cipher.decryptFile(RECORDING_KEY_ALIAS, encrypted, output, RECORDING_MAGIC)
            output
        } catch (error: Exception) {
            output.delete()
            throw error
        }
    }

    fun isUploadCommitted(id: String): Boolean = lock.withLock {
        validateId(id)
        File(readyDirectory, "$id.uploaded").isFile
    }

    /**
     * Call only after TDLib confirms the Telegram message upload succeeded.
     * A small marker and the encrypted index record the acknowledgement; the
     * encrypted local recording is deliberately retained for the user's library.
     */
    fun markUploaded(id: String) = lock.withLock {
        validateId(id)
        val encrypted = File(readyDirectory, "$id.mwv")
        val marker = File(readyDirectory, "$id.uploaded")
        if (!encrypted.isFile && !marker.isFile) return@withLock

        if (!marker.exists()) {
            FileOutputStream(marker).use { it.fd.sync() }
        }
        val entries = readIndex().toMutableList()
        val position = entries.indexOfFirst { it.id == id }
        if (position >= 0 && !entries[position].uploaded) {
            entries[position] = entries[position].copy(uploaded = true)
            writeIndex(entries)
        }
        File(uploadStagingDirectory, "$id.mp4").delete()
    }

    /** Deletes the encrypted original, its upload marker, and any playback temporary. */
    fun deleteRecording(id: String) = lock.withLock {
        validateId(id)
        val encrypted = File(readyDirectory, "$id.mwv")
        if (encrypted.exists() && !encrypted.delete()) {
            throw IllegalStateException("Could not delete encrypted recording")
        }
        File(readyDirectory, "$id.uploaded").delete()
        File(uploadStagingDirectory, "$id.mp4").delete()
        playbackStagingDirectory.listFiles()
            ?.filter { it.name.startsWith("$id-") }
            ?.forEach { it.delete() }

        val entries = readIndex().toMutableList()
        if (entries.removeAll { it.id == id }) writeIndex(entries)
    }

    /**
     * Reconciles the encrypted index with committed ciphertext. Only files carrying
     * the service's finalized_ prefix are eligible for recovery. An active_ MP4 is
     * never promoted just because a media parser can read part of it.
     */
    fun recoverAfterProcessDeath() {
        lock.withLock {
            uploadStagingDirectory.listFiles()?.forEach { it.delete() }
            playbackStagingDirectory.listFiles()?.forEach { it.delete() }
            readyDirectory.listFiles()?.filter { it.extension == "part" }?.forEach { it.delete() }

            val original = readIndex().associateBy { it.id }
            val repaired = LinkedHashMap<String, RecordingEntry>()
            val encryptedFiles = readyDirectory.listFiles()?.filter { it.extension == "mwv" }.orEmpty()
            for (encrypted in encryptedFiles) {
                val id = encrypted.nameWithoutExtension
                if (!ID_PATTERN.matches(id)) continue
                val old = original[id]
                val acknowledged = File(readyDirectory, "$id.uploaded").isFile
                repaired[id] = if (old != null) {
                    old.copy(uploaded = acknowledged || old.uploaded)
                } else {
                    RecordingEntry(
                        id = id,
                        createdAtMillis = encrypted.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
                        durationMillis = 0L,
                        encryptedBytes = encrypted.length(),
                        uploaded = acknowledged
                    )
                }
            }
            readyDirectory.listFiles()?.filter { it.extension == "uploaded" }?.forEach { marker ->
                if (!File(readyDirectory, "${marker.nameWithoutExtension}.mwv").isFile) marker.delete()
            }
            if (repaired != original) {
                writeIndex(repaired.values.toList())
            }

            stagingDirectory.listFiles()?.filter { it.name.startsWith("indexed_") }?.forEach { it.delete() }
            val candidates = stagingDirectory.listFiles()
                ?.filter { it.isFile && it.extension == "mp4" }
                .orEmpty()
            for (candidate in candidates) {
                if (!candidate.name.startsWith("finalized_")) {
                    candidate.delete()
                    continue
                }
                val nameDuration = Regex("^finalized_(\\d+)_.*\\.mp4$")
                    .matchEntire(candidate.name)
                    ?.groupValues?.getOrNull(1)?.toLongOrNull()
                val parsedDuration = readMp4Metadata(candidate)?.first
                val duration = parsedDuration ?: nameDuration
                if (duration == null || duration <= 0L) {
                    candidate.delete()
                    continue
                }
                runCatching { importFinalizedFile(candidate, duration) }
            }
        }
    }

    private fun validateId(id: String) {
        require(ID_PATTERN.matches(id)) { "Invalid recording identifier" }
    }

    private fun readMp4Metadata(file: File): Pair<Long, Pair<Int, Int>>? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?: return null
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
                ?: return null
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
                ?: return null
            if (duration <= 0 || width <= 0 || height <= 0) null else duration to (width to height)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun readIndex(): List<RecordingEntry> {
        if (!indexFile.isFile) return emptyList()
        return try {
            val encrypted = indexFile.readBytes()
            val plain = cipher.decryptBytes(INDEX_KEY_ALIAS, encrypted)
            val array = JSONArray(String(plain, Charsets.UTF_8))
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    add(
                        RecordingEntry(
                            id = item.getString("id"),
                            createdAtMillis = item.getLong("created"),
                            durationMillis = item.getLong("duration"),
                            encryptedBytes = item.getLong("bytes"),
                            uploaded = item.optBoolean("uploaded", false)
                        )
                    )
                }
            }
        } catch (error: Exception) {
            throw IllegalStateException("Recording index authentication failed; files were not deleted", error)
        }
    }

    private fun writeIndex(entries: List<RecordingEntry>) {
        root.mkdirs()
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("created", entry.createdAtMillis)
                    .put("duration", entry.durationMillis)
                    .put("bytes", entry.encryptedBytes)
                    .put("uploaded", entry.uploaded)
            )
        }
        val encrypted = cipher.encryptBytes(INDEX_KEY_ALIAS, array.toString().toByteArray(Charsets.UTF_8))
        val temporary = File(root, "${indexFile.name}.new")
        FileOutputStream(temporary).use { output ->
            output.write(encrypted)
            output.fd.sync()
        }
        try {
            Files.move(
                temporary.toPath(),
                indexFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), indexFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private const val RECORDING_KEY_ALIAS = "motionwatch.recordings.aes.v1"
        private const val INDEX_KEY_ALIAS = "motionwatch.recording-index.aes.v1"
        private val RECORDING_MAGIC = byteArrayOf(0x4d, 0x57, 0x56, 0x31) // MWV1
        private val ID_PATTERN = Regex("[a-f0-9-]{36}")
    }
}
