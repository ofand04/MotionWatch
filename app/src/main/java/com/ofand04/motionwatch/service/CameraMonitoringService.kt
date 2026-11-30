package com.ofand04.motionwatch.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.ofand04.motionwatch.AppGraph
import com.ofand04.motionwatch.AppSettingsKeys
import com.ofand04.motionwatch.MainActivity
import com.ofand04.motionwatch.R
import com.ofand04.motionwatch.motion.MotionAnalyzer
import com.ofand04.motionwatch.stream.TelegramLivePublisher
import com.ofand04.motionwatch.telegram.TelegramChatId
import com.ofand04.motionwatch.upload.UploadScheduler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** User-started, visible camera foreground service. It never starts from boot. */
class CameraMonitoringService : LifecycleService() {
    private val transitionMutex = Mutex()
    private val cameraMainExecutor by lazy { ContextCompat.getMainExecutor(this) }
    private var cameraProvider: ProcessCameraProvider? = null
    private var motionAnalyzer: MotionAnalyzer? = null
    private var analysisUseCase: ImageAnalysis? = null
    private var analysisExecutor: ExecutorService? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var recordingJob: Job? = null
    private var livePublisher: TelegramLivePublisher? = null
    private var stopRequested = false
    private var activeMode = MODE_STOPPED
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioEnabled = false
    private var recordingSavedThisSession = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                lifecycleScope.launch {
                    transitionMutex.withLock { stopCurrentMode() }
                    val previousStatus = AppGraph.monitoringStatus.value
                    AppGraph.monitoringStatus.value = when {
                        recordingSavedThisSession -> "Stopped · encrypted recording saved"
                        previousStatus.startsWith("Recording stopped:", ignoreCase = true) -> previousStatus
                        previousStatus.startsWith("Camera recording failed", ignoreCase = true) -> previousStatus
                        previousStatus.contains("no recording was saved", ignoreCase = true) -> previousStatus
                        else -> "Stopped · no encrypted recording was saved"
                    }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                }
            }
            ACTION_START_RECORDING, ACTION_START_LIVE -> {
                audioEnabled = intent.getBooleanExtra(EXTRA_AUDIO_ENABLED, false)
                recordingSavedThisSession = false
                AppGraph.monitoringStatus.value = "Preparing camera…"
                startForegroundNow("Preparing camera…", audioEnabled)
                val requestedMode = if (intent.action == ACTION_START_LIVE) MODE_LIVE else MODE_RECORDING
                lifecycleScope.launch {
                    transitionMutex.withLock {
                        stopCurrentMode()
                        try {
                            if (requestedMode == MODE_RECORDING) startRecordingMode() else startLiveMode()
                        } catch (error: Exception) {
                            val message = "Could not start: ${safeMessage(error)}"
                            AppGraph.monitoringStatus.value = message
                            updateNotification(message)
                            stopCurrentMode()
                        }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun startRecordingMode() {
        val provider = obtainCameraProvider()
        prepareAnalysis()
        val recorder = Recorder.Builder()
            .setQualitySelector(
                QualitySelector.fromOrderedList(
                    listOf(Quality.HD, Quality.SD),
                    FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                )
            )
            .build()
        val capture = VideoCapture.withOutput(recorder)
        withContext(Dispatchers.Main.immediate) {
            provider.bindToLifecycle(this@CameraMonitoringService, CameraSelector.DEFAULT_BACK_CAMERA, analysisUseCase ?: error("Motion analysis did not initialize"), capture)
        }
        videoCapture = capture
        activeMode = MODE_RECORDING
        recordingSavedThisSession = false
        stopRequested = false
        AppGraph.monitoringStatus.value = "Camera session bound · preparing recording"
        acquireWakeLock()
        updateNotification("Recording — encrypted 5-minute segments")
        recordingJob = lifecycleScope.launch(Dispatchers.IO) {
            runRecordingLoop(capture, audioEnabled)
        }
    }

    private suspend fun startLiveMode() {
        val channelId = TelegramChatId.parseChannelId(AppGraph.settings.get(AppSettingsKeys.CHANNEL_ID))
        AppGraph.telegram.initialize()
        AppGraph.telegram.awaitReady(120_000L)
        val provider = obtainCameraProvider()
        prepareAnalysis()
        val publisher = TelegramLivePublisher(
            context = this,
            lifecycleOwner = this,
            provider = provider,
            analyzer = analysisUseCase ?: error("Motion analysis did not initialize"),
            telegram = AppGraph.telegram,
            onState = { state ->
                AppGraph.monitoringStatus.value = state
                cameraMainExecutor.execute { updateNotification(state) }
            },
            onTerminalFailure = { reason ->
                lifecycleScope.launch {
                    transitionMutex.withLock {
                        stopCurrentMode()
                        updateNotification(reason)
                    }
                }
            }
        )
        livePublisher = publisher
        activeMode = MODE_LIVE
        acquireWakeLock()
        updateNotification("Starting Telegram live stream")
        publisher.start(channelId, audioEnabled)
    }

    private suspend fun prepareAnalysis() {
        AppGraph.motionStatus.value = "Analyzing camera frames · waiting for movement"
        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "MotionWatch-image-analysis") }
        val analyzer = MotionAnalyzer { score ->
            val message = "Motion detected · ${(score * 100).toInt()}% changed area"
            AppGraph.motionStatus.value = message
            cameraMainExecutor.execute { updateNotification(message) }
        }
        val analysis = ImageAnalysis.Builder()
            .setTargetResolution(android.util.Size(320, 180))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(executor, analyzer)
        analysisExecutor = executor
        motionAnalyzer = analyzer
        analysisUseCase = analysis
    }

    private suspend fun runRecordingLoop(capture: VideoCapture<Recorder>, includeAudio: Boolean) {
        val coroutineContext = currentCoroutineContext()
        var fileBeingCommitted: File? = null
        try {
            while (coroutineContext.isActive && !stopRequested) {
                val freeBytes = android.os.StatFs(filesDir.absolutePath).availableBytes
                if (freeBytes < MIN_FREE_BYTES) {
                    updateNotification("Recording stopped: low internal storage")
                    break
                }

                val stagedFile = File(AppGraph.recordings.stagingDirectory, "active_${UUID.randomUUID()}.mp4")
                check(AppGraph.recordings.stagingDirectory.exists() || AppGraph.recordings.stagingDirectory.mkdirs()) {
                    "Cannot create private recording staging folder"
                }
                fileBeingCommitted = stagedFile
                val finalized = CompletableDeferred<VideoRecordEvent.Finalize>()
                var pending = capture.output.prepareRecording(this@CameraMonitoringService, FileOutputOptions.Builder(stagedFile).build())
                if (
                    includeAudio &&
                    ContextCompat.checkSelfPermission(
                        this@CameraMonitoringService,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    pending = pending.withAudioEnabled()
                }

                val recording = withContext(Dispatchers.Main.immediate) {
                    pending.start(cameraMainExecutor) { event ->
                        when (event) {
                            is VideoRecordEvent.Start -> {
                                AppGraph.monitoringStatus.value = "Camera recording active"
                            }
                            is VideoRecordEvent.Finalize -> {
                                if (!finalized.isCompleted) finalized.complete(event)
                            }
                        }
                    }
                }
                activeRecording = recording
                val startedAt = SystemClock.elapsedRealtime()
                AppGraph.monitoringStatus.value = "Recording · segment in progress"
                updateNotification("Recording — segment in progress")

                while (coroutineContext.isActive && !stopRequested && SystemClock.elapsedRealtime() - startedAt < SEGMENT_DURATION_MS) {
                    delay(500L)
                }
                withContext(Dispatchers.Main.immediate) {
                    runCatching { recording.stop() }
                }

                val finalizeEvent = withTimeout(FINALIZE_TIMEOUT_MS) { finalized.await() }
                if (activeRecording === recording) activeRecording = null
                val duration = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
                if (finalizeEvent.hasError()) {
                    // Preserve a possibly recoverable output instead of deleting it on failure.
                    val preserved = File(
                        AppGraph.recordings.stagingDirectory,
                        "failed_finalize_${duration}_${UUID.randomUUID()}.mp4"
                    )
                    val preservedOk = stagedFile.isFile && stagedFile.renameTo(preserved)
                    fileBeingCommitted = null
                    val bytes = if (preservedOk) preserved.length() else stagedFile.length()
                    val location = if (preservedOk) preserved.name else stagedFile.name
                    val message = "Camera recording failed (${finalizeEvent.error}); preserved $bytes bytes in private staging: $location"
                    AppGraph.monitoringStatus.value = message
                    updateNotification(message)
                    if (!stopRequested) delay(2_000L)
                } else {
                    val finalizedFile = File(
                        AppGraph.recordings.stagingDirectory,
                        "finalized_${duration}_${UUID.randomUUID()}.mp4"
                    )
                    check(stagedFile.isFile && stagedFile.length() > 0L) {
                        "CameraX finalized an empty or missing MP4 file"
                    }
                    check(stagedFile.renameTo(finalizedFile)) { "Could not mark finalized video" }
                    fileBeingCommitted = finalizedFile
                    val entry = AppGraph.recordings.importFinalizedFile(finalizedFile, duration)
                    fileBeingCommitted = null
                    recordingSavedThisSession = true
                    AppGraph.recordingRevision.value += 1
                    AppGraph.monitoringStatus.value = "Encrypted recording saved · Telegram upload queued"
                    UploadScheduler.enqueue(this@CameraMonitoringService, entry.id)
                    updateNotification("Saved encrypted segment · Telegram upload queued")
                }
            }
        } catch (error: Exception) {
            val pending = fileBeingCommitted
            val preservedInfo = if (pending != null && pending.isFile && pending.length() > 0L) {
                if (pending.name.startsWith("finalized_")) {
                    " · recoverable source retained: ${pending.name} (${pending.length()} bytes)"
                } else {
                    " · incomplete source retained privately: ${pending.name} (${pending.length()} bytes)"
                }
            } else {
                ""
            }
            val message = "Recording stopped: ${safeMessage(error)}$preservedInfo"
            AppGraph.monitoringStatus.value = message
            updateNotification(message)
        } finally {
            activeRecording = null
            withContext(Dispatchers.Main.immediate) {
                runCatching { cameraProvider?.unbindAll() }
            }
            videoCapture = null
            activeMode = MODE_STOPPED
            motionAnalyzer?.close()
            motionAnalyzer = null
            analysisExecutor?.shutdownNow()
            analysisExecutor = null
            analysisUseCase = null
            releaseWakeLock()
            // On low storage or a recording error, keep a visible warning notification
            // but do not keep the camera or wake lock active. The user can restart or Stop.
            if (!stopRequested) {
                val message = if (recordingSavedThisSession) {
                    "Monitoring stopped · at least one encrypted segment saved"
                } else {
                    "Monitoring stopped · no recording was saved; check storage or permissions"
                }
                AppGraph.monitoringStatus.value = message
                updateNotification(message)
            }
        }
    }

    private suspend fun stopCurrentMode() {
        stopRequested = true
        val recordingTask = recordingJob
        if (recordingTask != null && recordingTask.isActive) {
            recordingTask.join()
        }
        recordingJob = null

        val publisher = livePublisher
        livePublisher = null
        if (publisher != null) runCatching { publisher.stop() }

        withContext(Dispatchers.Main.immediate) {
            runCatching { cameraProvider?.unbindAll() }
        }
        videoCapture = null
        analysisUseCase = null
        motionAnalyzer?.close()
        motionAnalyzer = null
        analysisExecutor?.shutdownNow()
        analysisExecutor = null
        releaseWakeLock()
        activeMode = MODE_STOPPED
    }

    private suspend fun obtainCameraProvider(): ProcessCameraProvider {
        cameraProvider?.let { return it }
        val future = ProcessCameraProvider.getInstance(this)
        val provider = kotlinx.coroutines.suspendCancellableCoroutine<ProcessCameraProvider> { continuation ->
            future.addListener(
                {
                    try {
                        if (continuation.isActive) continuation.resume(future.get())
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWith(Result.failure(error))
                    }
                },
                cameraMainExecutor
            )
        }
        cameraProvider = provider
        return provider
    }

    private fun startForegroundNow(text: String, includeAudio: Boolean) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (includeAudio) serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
        } else {
            // Camera/microphone service-type constants were added in API 30. Android 10
            // supports foreground camera access without passing those newer type bits.
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, 0)
        }
    }

    private fun updateNotification(text: String) {
        val notification = buildNotification(text)
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = Intent(this, CameraMonitoringService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_motionwatch)
            .setContentTitle("MotionWatch is using the camera")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.service_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = getString(R.string.service_channel_description) }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val manager = getSystemService(PowerManager::class.java)
        wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MotionWatch:Capture").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun safeMessage(error: Throwable): String = error.message?.take(150) ?: error.javaClass.simpleName

    override fun onDestroy() {
        stopRequested = true
        runCatching { activeRecording?.stop() }
        runCatching { livePublisher?.let { publisher -> kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { publisher.stop() } } }
        runCatching { cameraProvider?.unbindAll() }
        motionAnalyzer?.close()
        analysisExecutor?.shutdownNow()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)

    companion object {
        const val ACTION_START_RECORDING = "com.ofand04.motionwatch.action.START_RECORDING"
        const val ACTION_START_LIVE = "com.ofand04.motionwatch.action.START_LIVE"
        const val ACTION_STOP = "com.ofand04.motionwatch.action.STOP"
        const val EXTRA_AUDIO_ENABLED = "extra_audio_enabled"
        private const val MODE_STOPPED = 0
        private const val MODE_RECORDING = 1
        private const val MODE_LIVE = 2
        private const val NOTIFICATION_ID = 401
        private const val NOTIFICATION_CHANNEL_ID = "motionwatch-camera"
        private const val SEGMENT_DURATION_MS = 5 * 60 * 1000L
        private const val FINALIZE_TIMEOUT_MS = 60_000L
        private const val MIN_FREE_BYTES = 128L * 1024L * 1024L
    }
}
