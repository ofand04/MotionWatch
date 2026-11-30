package com.ofand04.motionwatch

import android.app.Application
import com.ofand04.motionwatch.crypto.EncryptedSettingsStore
import com.ofand04.motionwatch.storage.EncryptedRecordingStore
import com.ofand04.motionwatch.telegram.TdlibClient
import com.ofand04.motionwatch.upload.UploadScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow

class MotionWatchApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppGraph.initialize(this)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching {
                AppGraph.recordings.recoverAfterProcessDeath()
                AppGraph.recordingRevision.value += 1
                val telegramConfigured = AppGraph.settings.get(AppSettingsKeys.API_ID).toIntOrNull()?.let { it > 0 } == true &&
                    AppGraph.settings.get(AppSettingsKeys.API_HASH).isNotBlank() &&
                    runCatching { com.ofand04.motionwatch.telegram.TelegramChatId.parseChannelId(AppGraph.settings.get(AppSettingsKeys.CHANNEL_ID)) }.isSuccess
                if (telegramConfigured) {
                    AppGraph.recordings.pendingIds().forEach { UploadScheduler.enqueue(this@MotionWatchApplication, it) }
                }
            }
        }
    }
}

object AppGraph {
    val monitoringStatus = MutableStateFlow("Stopped")
    val motionStatus = MutableStateFlow("Waiting for camera")
    val recordingRevision = MutableStateFlow(0)

    lateinit var settings: EncryptedSettingsStore
        private set
    lateinit var recordings: EncryptedRecordingStore
        private set
    lateinit var telegram: TdlibClient
        private set

    @Synchronized
    fun initialize(application: Application) {
        if (::settings.isInitialized) return
        settings = EncryptedSettingsStore(application)
        recordings = EncryptedRecordingStore(application)
        telegram = TdlibClient(application, settings)
    }
}
