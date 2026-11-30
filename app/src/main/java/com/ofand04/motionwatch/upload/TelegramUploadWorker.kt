package com.ofand04.motionwatch.upload

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.WorkManager
import com.ofand04.motionwatch.AppGraph
import com.ofand04.motionwatch.AppSettingsKeys
import com.ofand04.motionwatch.MainActivity
import com.ofand04.motionwatch.R
import com.ofand04.motionwatch.telegram.TelegramChatId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Uploads one finalized recording without exposing its encrypted source file. */
class TelegramUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString(KEY_RECORDING_ID) ?: return@withContext Result.failure()
        if (runCatching { AppGraph.recordings.isUploadCommitted(id) }.getOrDefault(false)) {
            return@withContext runCatching {
                AppGraph.recordings.markUploaded(id)
                AppGraph.recordingRevision.value += 1
                Result.success()
            }.getOrElse { Result.retry() }
        }
        val channelId = runCatching {
            TelegramChatId.parseChannelId(AppGraph.settings.get(AppSettingsKeys.CHANNEL_ID))
        }.getOrElse { return@withContext Result.retry() }
        val apiId = AppGraph.settings.get(AppSettingsKeys.API_ID).toIntOrNull()
            ?: return@withContext Result.retry()
        val apiHash = AppGraph.settings.get(AppSettingsKeys.API_HASH)
        if (apiId <= 0 || apiHash.isBlank()) return@withContext Result.retry()

        var plaintext: java.io.File? = null
        try {
            setForeground(createForegroundInfo())
            AppGraph.telegram.initialize()
            AppGraph.telegram.awaitReady(10 * 60 * 1000L)
            plaintext = AppGraph.recordings.decryptForUpload(id)

            val metadata = MediaMetadataRetriever()
            val duration: Int
            val width: Int
            val height: Int
            try {
                metadata.setDataSource(plaintext.absolutePath)
                duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.div(1000L)?.toInt()?.coerceAtLeast(1) ?: 300
                width = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull()?.coerceAtLeast(1) ?: 1280
                height = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull()?.coerceAtLeast(1) ?: 720
            } finally {
                metadata.release()
            }

            AppGraph.telegram.sendVideo(channelId, plaintext, duration, width, height)
            AppGraph.recordings.markUploaded(id)
            AppGraph.recordingRevision.value += 1
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.retry()
        } finally {
            plaintext?.delete()
        }
    }

    private fun createForegroundInfo(): ForegroundInfo {
        ensureNotificationChannel()
        val openIntent = PendingIntent.getActivity(
            applicationContext,
            NOTIFICATION_ID,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)
        val notificationId = NOTIFICATION_ID + (id.hashCode() and 0x3fff)
        val notification: Notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_motionwatch)
            .setContentTitle("MotionWatch is uploading a recording")
            .setContentText("Your encrypted recording is being sent to the configured Telegram channel")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel upload", cancelIntent)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = applicationContext.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Recording uploads", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Progress and controls for MotionWatch Telegram uploads"
                }
            )
        }
    }

    companion object {
        const val KEY_RECORDING_ID = "recording_id"
        private const val CHANNEL_ID = "motionwatch-uploads"
        private const val NOTIFICATION_ID = 402
    }
}
