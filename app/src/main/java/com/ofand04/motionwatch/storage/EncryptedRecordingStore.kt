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
 * only a finalized MP4 is accepted here and converted to an authenticated AES-GCM file.
 */
class EncryptedRecordingStore(context: Context) {
    private val root = File(context.noBackupFilesDir, "motionwatch")
    val stagingDirectory = File(root, "recording-staging")
    private val readyDirectory = File(root, "recording-ready")
    val uploadStagingDirectory = File(root, "upload-staging")
    private val indexFile = File(root, "recordings.index")
    private val cipher = KeystoreCipher()
    private val lock = ReentrantLock()

    init {
        stagingDirectory.mkdirs()
        readyDirectory.mkdirs()
        uploadStagingDirectory.mkdirs()
    }

    data class RecordingEntry(
        val id: String,
        val createdAtMillis: Long,
        val durationMillis: Long,
        val encryptedBytes: Long
    )

    fun importFinalizedFile(source: File, durationMillis: Long): RecordingEntry = lock.withLock {
        require(source.isFile && source.length() > 0L) { "Finalized recording is missing or empty" }
        val id = UUID.randomUUID().toString()
        val temporary = File(readyDirectory, "$id.part")
        val encrypted = File(readyDirectory, "$id.mwv")
        var indexCommitted = false
        try {
            cipher.encryptFile(RECORDING_KEY_ALIAS, source, temporary, RECORDING_MAGIC)
            if (!temporary.renameTo(encrypted)) throw IllegalStateException("Could not commit encrypted recording")
            val entry = RecordingEntry(id, System.currentTimeMillis(), durationMillis, encrypted.length())
            val entries = readIndex().toMutableList()
            entries.removeAll { it.id == id }
            entries.add(entry)
            writeIndex(entries)
            indexCommitted = true
            // The source remains inside noBackupFilesDir if Android refuses deletion. Recovery
            // removes such temporary MP4s on the next process start; the encrypted copy is valid.
            if (!source.delete()) {
                source.renameTo(File(stagingDirectory, "indexed_$id.pending-delete"))
            }
            entry
        } catch (error: Exception) {
            temporary.delete()
            if (!indexCommitted) encrypted.delete()
            throw error
        }
    }

    fun pendingIds(): List<String> = lock.withLock { readIndex().map { it.id } }

    fun decryptForUpload(id: String): File = lock.withLock {
        require(id.matches(Regex("[a-f0-9-]{36}"))) { "Invalid recording identifier" }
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

    fun isUploadCommitted(id: String): Boolean = lock.withLock {
        require(id.matches(Regex("[a-f0-9-]{36}"))) { "Invalid recording identifier" }
        File(readyDirectory, "$id.uploaded").isFile
    }

    fun markUploaded(id: String) = lock.withLock {
        require(id.matches(Regex("[a-f0-9-]{36}"))) { "Invalid recording identifier" }
        val encrypted = File(readyDirectory, "$id.mwv")
        val acknowledged = File(readyDirectory, "$id.uploaded")

        // Move ciphertext to a tombstone first. If the process stops before the encrypted
        // index is updated, retry/recovery can recognize that Telegram already acknowledged
        // this file and finish removing the index entry without uploading it again.
        if (encrypted.isFile && !acknowledged.exists()) moveFile(encrypted, acknowledged)

        val entries = readIndex().toMutableList()
        if (entries.removeAll { it.id == id }) writeIndex(entries)
        acknowledged.delete()
        File(uploadStagingDirectory, "$id.mp4").delete()
    }

    fun recoverAfterProcessDeath() {
        lock.withLock {
            // Plaintext upload copies are recreated from authenticated ciphertext for each attempt.
            uploadStagingDirectory.listFiles()?.forEach { it.delete() }
            readyDirectory.listFiles()?.filter { it.extension == "part" }?.forEach { it.delete() }

            val entries = readIndex().toMutableList()
            val encryptedFiles = readyDirectory.listFiles()?.filter { it.extension == "mwv" }.orEmpty()
            val availableIds = encryptedFiles.map { it.nameWithoutExtension }.toSet()

            // If a recording was deleted after Telegram acknowledged it but before the index
            // update, prune that stale reference. Never delete surviving ciphertext merely
            // because an earlier process stopped between file and index commits.
            val changed = entries.removeAll { it.id !in availableIds }
            val indexedIds = entries.map { it.id }.toMutableSet()
            encryptedFiles.forEach { encrypted ->
                val id = encrypted.nameWithoutExtension
                if (id.matches(Regex("[a-f0-9-]{36}")) && indexedIds.add(id)) {
                    // An AES-GCM file may have been committed just before a process died and
                    // before its index transaction completed. Restore a minimal record; the
                    // upload worker reads duration and dimensions from the MP4 itself.
                    entries.add(
                        RecordingEntry(
                            id = id,
                            createdAtMillis = encrypted.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
                            durationMillis = 0L,
                            encryptedBytes = encrypted.length()
                        )
                    )
                }
            }
            if (changed || entries.size != readIndex().size) writeIndex(entries)
            // A tombstone means Telegram acknowledged the upload and the index transaction
            // either completed or was repaired above. The tombstone contains ciphertext only.
            readyDirectory.listFiles()?.filter { it.extension == "uploaded" }?.forEach { it.delete() }
        }

        // A process may die after CameraX finalized a file but before the callback imported it.
        // Promote only MP4s for which Android's media parser can read duration and dimensions.
        stagingDirectory.listFiles()?.filter { it.name.startsWith("indexed_") }?.forEach { it.delete() }
        val candidates = stagingDirectory.listFiles()?.filter { it.isFile && it.extension == "mp4" }.orEmpty()
        for (candidate in candidates) {
            val alreadyFinalized = candidate.name.startsWith("finalized_")
            val parsedDuration = readMp4Metadata(candidate)?.first
            // The service renames a file only after CameraX reports successful finalization.
            // Preserve that signal even if MediaMetadataRetriever cannot read the MP4 metadata.
            val nameDuration = if (alreadyFinalized) {
                Regex("^finalized_(\\d+)_.*\\.mp4$").matchEntire(candidate.name)
                    ?.groupValues?.getOrNull(1)?.toLongOrNull()
            } else null
            val duration = parsedDuration ?: nameDuration
            if (duration == null || duration <= 0L) {
                candidate.delete() // An active_ file that cannot be parsed was interrupted.
                continue
            }
            val finalized = File(stagingDirectory, "finalized_${duration}_${UUID.randomUUID()}.mp4")
            val source = if (alreadyFinalized) candidate else {
                if (candidate.renameTo(finalized)) finalized else candidate
            }
            runCatching { importFinalizedFile(source, duration) }
        }
    }

    private fun moveFile(source: File, destination: File) {
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), destination.toPath())
        }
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
                            encryptedBytes = item.getLong("bytes")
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
    }
}
