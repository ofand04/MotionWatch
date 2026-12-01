package com.ofand04.motionwatch

import android.app.Application
import com.ofand04.motionwatch.crypto.EncryptedSettingsStore
import com.ofand04.motionwatch.motion.MotionBox
import com.ofand04.motionwatch.telegram.TdlibClient
import androidx.work.WorkManager
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MotionWatchApplication : Application() {
    private val migrationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun purgeLegacyRecordingData() {
        val root = File(noBackupFilesDir, "motionwatch")
        listOf("recording-staging", "recording-ready", "upload-staging", "playback-staging")
            .forEach { name -> File(root, name).deleteRecursively() }
        File(root, "recordings.index").delete()
    }

    override fun onCreate() {
        super.onCreate()
        AppGraph.initialize(this)
        // Recreate the TDLib client on every process start. TDLib reads its persisted
        // encrypted database and restores the existing authorized session when valid.
        // Cancel migration-era recording uploads before removing their storage path.
        runCatching { WorkManager.getInstance(this).cancelAllWorkByTag("motionwatch-upload") }
        migrationScope.launch { purgeLegacyRecordingData() }
        AppGraph.telegram.initialize()
    }
}

object AppGraph {
    val monitoringStatus = MutableStateFlow("Stopped")
    val motionStatus = MutableStateFlow("Waiting for camera")
    val motionBoxes = MutableStateFlow<List<MotionBox>>(emptyList())
    val motionPercentage = MutableStateFlow(0)

    lateinit var settings: EncryptedSettingsStore
        private set
    lateinit var telegram: TdlibClient
        private set

    @Synchronized
    fun initialize(application: Application) {
        if (::settings.isInitialized) return
        settings = EncryptedSettingsStore(application)
        telegram = TdlibClient(application, settings)
    }
}
