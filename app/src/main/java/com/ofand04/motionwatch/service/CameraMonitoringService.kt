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
import androidx.camera.core.Preview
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
import com.ofand04.motionwatch.motion.MotionRecordingPolicy
import com.ofand04.motionwatch.stream.TelegramLivePublisher
import com.ofand04.motionwatch.telegram.TelegramChatId
import com.ofand04.motionwatch.upload.UploadScheduler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import kotlin.coroutines.resume
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** User-started, visible camera foreground service. It never starts from boot. */
class CameraMonitoringService : LifecycleService() {
    private val transitionMutex = Mutex()
    private val cameraMainExecutor by lazy { ContextCompat.getMainExecutor(this) }
    private var cameraProvider: ProcessCameraProvider? = null
    private var motionAnalyzer: MotionAnalyzer? = null
    private var analysisUseCase: ImageAnalysis? = null
    private var previewUseCase: Preview? = null
    private var analysisExecutor: ExecutorService? = null
    private val motionSignals = Channel<MotionSignal>(Channel.UNLIMITED)
    private var activeRecording: Recording? = null
    private var recordingJob: Job? = null
    private var livePublisher: TelegramLivePublisher? = null
    @Volatile private var stopRequested = false
    @Volatile private var activeMode = MODE_STOPPED
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioEnabled = false
    private var recordingSavedThisSession = false

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                lifecycleScope.launch {
                    transitionMutex.withLock { stopCurrentMode() }
                    val previousStatus = AppGraph.monitoringStatus.value
                    val failureStillNeedsAttention =
                        previousStatus.contains("failed", ignoreCase = true) ||
                            previousStatus.contains("retained", ignoreCase = true) ||
                            previousStatus.contains("recovery", ignoreCase = true) ||
                            previousStatus.startsWith("Recording stopped:", ignoreCase = true) ||
                            previousStatus.startsWith("Monitoring stopped:", ignoreCase = true) ||
                            previousStatus.startsWith("Monitoring was interrupted", ignoreCase = true) ||
                            previousStatus.startsWith("Could not start:", ignoreCase = true)
                    AppGraph.monitoringStatus.value = when {
                        failureStillNeedsAttention -> previousStatus
                        previousStatus.startsWith("Live stream stopped", ignoreCase = true) -> previousStatus
                        recordingSavedThisSession -> "Stopped · encrypted recording saved"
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
        val preview = Preview.Builder().build()
        activeMode = MODE_RECORDING
        withContext(Dispatchers.Main.immediate) {
            previewUseCase = preview
            preview.setSurfaceProvider(pendingPreviewProvider)
            provider.bindToLifecycle(
                this@CameraMonitoringService,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                analysisUseCase ?: error("Motion analysis did not initialize"),
                capture
            )
        }
        recordingSavedThisSession = false
        stopRequested = false
        AppGraph.monitoringStatus.value = "Camera session bound · preparing recording"
        acquireWakeLock()
        updateNotification("Monitoring — waiting for movement")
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
        while (motionSignals.tryReceive().isSuccess) { /* discard stale transitions from the previous camera mode */ }
        AppGraph.motionStatus.value = "Motion analysis ready · waiting for movement"
        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "MotionWatch-image-analysis") }
        val analyzer = MotionAnalyzer { score, active ->
            val percentage = (score * 100).toInt()
            val message = if (active) {
                "Movement detected · $percentage% changed area"
            } else {
                "Movement ended · monitoring continues"
            }
            AppGraph.motionStatus.value = message
            if (activeMode == MODE_RECORDING) motionSignals.trySend(MotionSignal(active))
            if (active && activeMode == MODE_RECORDING) {
                AppGraph.monitoringStatus.value = "Movement detected · preparing recording"
                cameraMainExecutor.execute { updateNotification("Movement detected · starting recording") }
            }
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
        var terminalStatus: String? = null
        val recordingPolicy = MotionRecordingPolicy()
        try {
            while (coroutineContext.isActive && !stopRequested) {
                // Do not create an MP4 until the analyzer has confirmed actual movement.
                while (
                    coroutineContext.isActive && !stopRequested &&
                    !recordingPolicy.shouldRecord(SystemClock.elapsedRealtime())
                ) {
                    AppGraph.monitoringStatus.value = "Monitoring · waiting for movement"
                    updateNotification("Monitoring · waiting for movement")
                    val signal = motionSignals.receive()
                    recordingPolicy.onMotionChanged(signal.active, SystemClock.elapsedRealtime())
                }
                if (!coroutineContext.isActive || stopRequested) break

                val freeBytes = android.os.StatFs(filesDir.absolutePath).availableBytes
                if (freeBytes < MIN_FREE_BYTES) {
                    val message = "Monitoring stopped: internal storage is below 128 MB"
                    terminalStatus = message
                    AppGraph.monitoringStatus.value = message
                    updateNotification(message)
                    break
                }

                check(AppGraph.recordings.stagingDirectory.exists() || AppGraph.recordings.stagingDirectory.mkdirs()) {
                    "Cannot create private recording staging folder"
                }
                val stagedFile = File(AppGraph.recordings.stagingDirectory, "active_${UUID.randomUUID()}.mp4")
                fileBeingCommitted = stagedFile
                val finalized = CompletableDeferred<VideoRecordEvent.Finalize>()
                var pending = capture.output.prepareRecording(
                    this@CameraMonitoringService,
                    FileOutputOptions.Builder(stagedFile).build()
                )
                if (
                    includeAudio &&
                    ContextCompat.checkSelfPermission(this@CameraMonitoringService, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                ) {
                    pending = pending.withAudioEnabled()
                }

                val recording = withContext(Dispatchers.Main.immediate) {
                    pending.start(cameraMainExecutor) { event ->
                        when (event) {
                            is VideoRecordEvent.Start -> AppGraph.monitoringStatus.value = "Recording active · movement detected"
                            is VideoRecordEvent.Finalize -> if (!finalized.isCompleted) finalized.complete(event)
                        }
                    }
                }
                activeRecording = recording
                val startedAt = SystemClock.elapsedRealtime()
                var quietPeriodFinished = false
                AppGraph.monitoringStatus.value = "Recording active · movement detected"
                updateNotification("Recording · movement-triggered segment in progress")

                while (coroutineContext.isActive && !stopRequested) {
                    val signal = withTimeoutOrNull(MOTION_POLL_INTERVAL_MS) { motionSignals.receive() }
                    if (signal != null) {
                        recordingPolicy.onMotionChanged(signal.active, SystemClock.elapsedRealtime())
                    }

                    val finishReason = recordingPolicy.finishReason(startedAt, SystemClock.elapsedRealtime())
                    quietPeriodFinished = finishReason == MotionRecordingPolicy.FinishReason.QUIET_TAIL_FINISHED
                    if (finishReason != null || stopRequested) break
                }

                withContext(Dispatchers.Main.immediate) {
                    runCatching { recording.stop() }
                }
                val finalizeEvent = withTimeout(FINALIZE_TIMEOUT_MS) { finalized.await() }
                if (activeRecording === recording) activeRecording = null
                val duration = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)

                if (finalizeEvent.hasError()) {
                    val preserved = File(
                        AppGraph.recordings.stagingDirectory,
                        "failed_finalize_${duration}_${UUID.randomUUID()}.mp4"
                    )
                    val preservedOk = stagedFile.isFile && stagedFile.renameTo(preserved)
                    fileBeingCommitted = if (preservedOk) preserved else stagedFile
                    val bytes = fileBeingCommitted?.length() ?: 0L
                    val message = "Recording finalization failed (${finalizeEvent.error}); retained $bytes bytes for recovery"
                    terminalStatus = message
                    AppGraph.recordingRevision.value += 1
                    AppGraph.monitoringStatus.value = message
                    updateNotification(message)
                    break
                }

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

                val telegramConfigured = AppGraph.settings.get(AppSettingsKeys.API_ID).toIntOrNull()?.let { it > 0 } == true &&
                    AppGraph.settings.get(AppSettingsKeys.API_HASH).isNotBlank() &&
                    runCatching { TelegramChatId.parseChannelId(AppGraph.settings.get(AppSettingsKeys.CHANNEL_ID)) }.isSuccess
                val savedMessage = if (telegramConfigured) {
                    UploadScheduler.enqueue(this@CameraMonitoringService, entry.id)
                    "Encrypted recording saved · Telegram upload queued"
                } else {
                    "Encrypted recording saved locally · Telegram is not configured"
                }
                AppGraph.monitoringStatus.value = savedMessage
                updateNotification(savedMessage)

                if (quietPeriodFinished) recordingPolicy.resetAfterQuietTail()
            }
        } catch (cancelled: CancellationException) {
            terminalStatus = "Monitoring was interrupted; staged files have been retained for recovery"
            throw cancelled
        } catch (error: Exception) {
            val pending = fileBeingCommitted
            val preservedInfo = if (pending != null && pending.isFile && pending.length() > 0L) {
                " · private recovery copy retained: ${pending.name} (${pending.length()} bytes)"
            } else {
                ""
            }
            val message = "Recording stopped: ${safeMessage(error)}$preservedInfo"
            terminalStatus = message
            AppGraph.recordingRevision.value += 1
            AppGraph.monitoringStatus.value = message
            updateNotification(message)
        } finally {
            activeRecording = null
            withContext(Dispatchers.Main.immediate) {
                runCatching { cameraProvider?.unbindAll() }
            }
            previewUseCase = null
            activeMode = MODE_STOPPED
            motionAnalyzer?.close()
            motionAnalyzer = null
            analysisExecutor?.shutdownNow()
            analysisExecutor = null
            analysisUseCase = null
            releaseWakeLock()
            if (!stopRequested) {
                val message = terminalStatus ?: if (recordingSavedThisSession) {
                    "Monitoring stopped · encrypted recording(s) saved"
                } else {
                    "Monitoring stopped · no recording was saved; check camera and storage status"
                }
                AppGraph.monitoringStatus.value = message
                updateNotification(message)
            }
        }
    }

    private suspend fun stopCurrentMode() {
        stopRequested = true
        motionSignals.trySend(MotionSignal(active = false))
        val recordingTask = recordingJob
        if (recordingTask != null && recordingTask.isActive) {
            recordingTask.join()
        }
        recordingJob = null

        val publisher = livePublisher
        livePublisher = null
        if (publisher != null) runCatching { publisher.stop() }

        withContext(Dispatchers.Main.immediate) {
            runCatching { previewUseCase?.setSurfaceProvider(null) }
            previewUseCase = null
            runCatching { cameraProvider?.unbindAll() }
        }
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
        runCatching { previewUseCase?.setSurfaceProvider(null) }
        runCatching { cameraProvider?.unbindAll() }
        previewUseCase = null
        if (activeInstance === this) activeInstance = null
        motionAnalyzer?.close()
        analysisExecutor?.shutdownNow()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)

    private data class MotionSignal(val active: Boolean)

    private fun setPreviewSurfaceProvider(provider: Preview.SurfaceProvider?) {
        cameraMainExecutor.execute { previewUseCase?.setSurfaceProvider(provider) }
    }

    companion object {
        @Volatile private var activeInstance: CameraMonitoringService? = null
        @Volatile private var pendingPreviewProvider: Preview.SurfaceProvider? = null

        fun attachPreview(surfaceProvider: Preview.SurfaceProvider) {
            pendingPreviewProvider = surfaceProvider
            activeInstance?.setPreviewSurfaceProvider(surfaceProvider)
        }

        fun detachPreview(surfaceProvider: Preview.SurfaceProvider) {
            if (pendingPreviewProvider === surfaceProvider) {
                pendingPreviewProvider = null
                activeInstance?.setPreviewSurfaceProvider(null)
            }
        }

        const val ACTION_START_RECORDING = "com.ofand04.motionwatch.action.START_RECORDING"
        const val ACTION_START_LIVE = "com.ofand04.motionwatch.action.START_LIVE"
        const val ACTION_STOP = "com.ofand04.motionwatch.action.STOP"
        const val EXTRA_AUDIO_ENABLED = "extra_audio_enabled"
        private const val MODE_STOPPED = 0
        private const val MODE_RECORDING = 1
        private const val MODE_LIVE = 2
        private const val NOTIFICATION_ID = 401
        private const val NOTIFICATION_CHANNEL_ID = "motionwatch-camera"
        private const val FINALIZE_TIMEOUT_MS = 60_000L
        private const val MOTION_POLL_INTERVAL_MS = 250L
        private const val MIN_FREE_BYTES = 128L * 1024L * 1024L
    }
}
