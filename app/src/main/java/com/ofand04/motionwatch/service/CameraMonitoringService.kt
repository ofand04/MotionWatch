package com.ofand04.motionwatch.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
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
import com.ofand04.motionwatch.motion.MotionBox
import com.ofand04.motionwatch.motion.MotionDetectionEvent
import com.ofand04.motionwatch.stream.TelegramLivePublisher
import com.ofand04.motionwatch.telegram.TelegramChatId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/** User-started, visible camera service. It detects movement but never stores local video. */
class CameraMonitoringService : LifecycleService() {
    private val transitionMutex = Mutex()
    @Volatile private var transitionJob: Job? = null
    private val cameraMainExecutor by lazy { ContextCompat.getMainExecutor(this) }
    private var cameraProvider: ProcessCameraProvider? = null
    private var motionAnalyzer: MotionAnalyzer? = null
    private var analysisUseCase: ImageAnalysis? = null
    private var previewUseCase: Preview? = null
    private var analysisExecutor: ExecutorService? = null
    private var livePublisher: TelegramLivePublisher? = null
    @Volatile private var activeMode = MODE_STOPPED
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioEnabled = false
    private var activeChannelId = 0L
    @Volatile private var lastSnapshotAtMillis = 0L

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                transitionJob?.cancel()
                lifecycleScope.launch {
                    transitionMutex.withLock { stopCurrentMode() }
                    AppGraph.monitoringStatus.value = "Stopped"
                    AppGraph.motionStatus.value = "Waiting for camera"
                    AppGraph.motionBoxes.value = emptyList()
                    AppGraph.motionPercentage.value = 0
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                }
            }

            ACTION_START_MONITORING, ACTION_START_LIVE -> {
                transitionJob?.cancel()
                audioEnabled = intent.getBooleanExtra(EXTRA_AUDIO_ENABLED, false)
                AppGraph.monitoringStatus.value = "Preparing camera…"
                startForegroundNow("Preparing camera…", audioEnabled)
                val requestedMode = if (intent.action == ACTION_START_LIVE) MODE_LIVE else MODE_MONITORING
                transitionJob = lifecycleScope.launch {
                    transitionMutex.withLock {
                        stopCurrentMode()
                        try {
                            if (requestedMode == MODE_MONITORING) startMonitoringMode() else startLiveMode()
                        } catch (cancelled: CancellationException) {
                            withContext(NonCancellable) { stopCurrentMode() }
                            throw cancelled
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

    private suspend fun startMonitoringMode() {
        val provider = obtainCameraProvider()
        val analysis = prepareAnalysis()
        val preview = Preview.Builder().build()
        previewUseCase = preview
        preview.setSurfaceProvider(pendingPreviewProvider)
        withContext(Dispatchers.Main.immediate) {
            provider.bindToLifecycle(
                this@CameraMonitoringService,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                analysis
            )
        }
        activeMode = MODE_MONITORING
        acquireWakeLock()
        AppGraph.monitoringStatus.value = "Monitoring · waiting for movement"
        updateNotification("Motion detection active · no local video is saved")
    }

    private suspend fun startLiveMode() {
        val channelId = TelegramChatId.parseChannelId(AppGraph.settings.get(AppSettingsKeys.CHANNEL_ID))
        AppGraph.telegram.initialize()
        AppGraph.telegram.awaitReady(120_000L)

        val serverUrl = AppGraph.settings.get(AppSettingsKeys.RTMP_SERVER_URL)
        val streamKey = AppGraph.settings.get(AppSettingsKeys.RTMP_STREAM_KEY)
        if (serverUrl.isNotBlank() xor streamKey.isNotBlank()) {
            throw IllegalArgumentException("Enter both Telegram's RTMP server URL and stream key")
        }

        val provider = obtainCameraProvider()
        val analysis = prepareAnalysis()
        val publisher = TelegramLivePublisher(
            context = this,
            lifecycleOwner = this,
            provider = provider,
            analyzer = analysis,
            telegram = AppGraph.telegram,
            onState = { state ->
                AppGraph.monitoringStatus.value = state
                cameraMainExecutor.execute { updateNotification(state) }
            },
            onTerminalFailure = { reason ->
                lifecycleScope.launch {
                    transitionMutex.withLock {
                        stopCurrentMode()
                        AppGraph.monitoringStatus.value = reason
                        updateNotification(reason)
                    }
                }
            }
        )
        livePublisher = publisher
        activeChannelId = channelId
        activeMode = MODE_LIVE
        lastSnapshotAtMillis = 0L
        acquireWakeLock()
        updateNotification("Starting Telegram live stream")
        publisher.start(channelId, audioEnabled, serverUrl, streamKey)
    }

    private suspend fun prepareAnalysis(): ImageAnalysis {
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "MotionWatch-image-analysis")
        }
        val analyzer = MotionAnalyzer { event -> onMotionEvent(event) }
        val analysis = ImageAnalysis.Builder()
            .setTargetResolution(android.util.Size(640, 360))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(executor, analyzer)
        analysisExecutor = executor
        motionAnalyzer = analyzer
        analysisUseCase = analysis
        AppGraph.motionStatus.value = "Motion analysis ready · waiting for movement"
        AppGraph.motionBoxes.value = emptyList()
        AppGraph.motionPercentage.value = 0
        return analysis
    }

    private fun onMotionEvent(event: MotionDetectionEvent) {
        val percentage = (event.score * 100.0).toInt().coerceIn(0, 100)
        AppGraph.motionPercentage.value = percentage
        AppGraph.motionBoxes.value = event.boxes
        AppGraph.motionStatus.value = if (event.active) {
            "Movement detected · $percentage% changed area"
        } else {
            "Movement ended · monitoring continues"
        }

        lifecycleScope.launch {
            livePublisher?.updateDetection(event.boxes, percentage, event.active)
            val jpeg = event.snapshotJpeg
            if (activeMode == MODE_LIVE && event.active && jpeg != null) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastSnapshotAtMillis >= SNAPSHOT_COOLDOWN_MS) {
                    lastSnapshotAtMillis = now
                    val channelId = activeChannelId
                    launch(Dispatchers.IO) {
                        sendMotionSnapshot(channelId, jpeg, event.width, event.height, event.boxes, percentage)
                    }
                }
            }
        }
        if (activeMode == MODE_LIVE) {
            cameraMainExecutor.execute { updateNotification("Live stream active · motion detection ${if (event.active) "triggered" else "ready"}") }
        } else if (activeMode == MODE_MONITORING && event.active) {
            cameraMainExecutor.execute { updateNotification("Movement detected · ${percentage}% changed area") }
        }
    }

    private suspend fun sendMotionSnapshot(
        channelId: Long,
        jpeg: ByteArray,
        width: Int,
        height: Int,
        boxes: List<MotionBox>,
        percentage: Int
    ) {
        val snapshot = File(cacheDir, "motion-${UUID.randomUUID()}.jpg")
        try {
            val annotated = withContext(Dispatchers.IO) {
                annotateSnapshot(jpeg, width, height, boxes, percentage)
            }
            withContext(Dispatchers.IO) { snapshot.writeBytes(annotated) }
            val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM).format(Date())
            AppGraph.telegram.sendPhoto(
                chatId = channelId,
                jpegFile = snapshot,
                width = width,
                height = height,
                caption = "Motion detected · $date · $percentage% changed area"
            )
            AppGraph.monitoringStatus.value = "Live streaming · motion snapshot sent to Telegram"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppGraph.monitoringStatus.value = "Live stream active · snapshot failed: ${safeMessage(error)}"
        } finally {
            snapshot.delete()
        }
    }

    private fun annotateSnapshot(
        jpeg: ByteArray,
        width: Int,
        height: Int,
        boxes: List<MotionBox>,
        percentage: Int
    ): ByteArray {
        val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            ?: throw IllegalStateException("Could not decode the motion snapshot")

        val bitmap = try {
            decoded.copy(Bitmap.Config.ARGB_8888, true)
                ?: throw IllegalStateException("Could not create a mutable snapshot bitmap")
        } finally {
            decoded.recycle()
        }

        try {
            val canvas = Canvas(bitmap)
            val scaleX = bitmap.width.toFloat()
            val scaleY = bitmap.height.toFloat()

            val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(38, 220, 145)
                style = Paint.Style.STROKE
                strokeWidth = maxOf(3f, bitmap.width / 180f)
            }

            boxes.forEach { box ->
                canvas.drawRect(
                    RectF(
                        box.left * scaleX,
                        box.top * scaleY,
                        box.right * scaleX,
                        box.bottom * scaleY
                    ),
                    border
                )
            }

            val label = "MOTION  ${percentage}%"
            val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = maxOf(18f, bitmap.width / 28f)
                typeface = android.graphics.Typeface.create(
                    "sans-serif-medium",
                    android.graphics.Typeface.BOLD
                )
            }

            val padding = maxOf(8f, bitmap.width / 80f)
            val labelWidth = text.measureText(label)
            val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(190, 8, 24, 28)
            }

            canvas.drawRoundRect(
                8f,
                8f,
                labelWidth + padding * 3,
                text.textSize + padding * 3,
                8f,
                8f,
                panel
            )

            canvas.drawText(label, padding * 2, text.textSize + padding, text)

            val output = java.io.ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, SNAPSHOT_JPEG_QUALITY, output)) {
                "Could not encode the motion snapshot"
            }

            return output.toByteArray()
        } finally {
            bitmap.recycle()
        }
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

    private suspend fun stopCurrentMode() {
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
        activeMode = MODE_STOPPED
        activeChannelId = 0L
        AppGraph.motionBoxes.value = emptyList()
        AppGraph.motionPercentage.value = 0
        releaseWakeLock()
    }

    private fun startForegroundNow(text: String, includeAudio: Boolean) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (includeAudio) serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
        } else {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, 0)
        }
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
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
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MotionWatch:Capture")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun safeMessage(error: Throwable): String = (error.message ?: error.javaClass.simpleName)
        .replace(Regex("(?i)rtmps?://\\S+"), "[RTMP endpoint hidden]")
        .replace(Regex("(?i)(stream[_ -]?key|password|api[_ -]?hash)=\\S+"), "$1=[hidden]")
        .take(150)

    override fun onDestroy() {
        runCatching {
            livePublisher?.let { publisher ->
                kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                    runCatching { publisher.stop() }
                }
            }
        }
        runCatching { previewUseCase?.setSurfaceProvider(null) }
        runCatching { cameraProvider?.unbindAll() }
        previewUseCase = null
        transitionJob?.cancel()
        transitionJob = null
        if (activeInstance === this) activeInstance = null
        motionAnalyzer?.close()
        analysisExecutor?.shutdownNow()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)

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

        const val ACTION_START_MONITORING = "com.ofand04.motionwatch.action.START_MONITORING"
        const val ACTION_START_LIVE = "com.ofand04.motionwatch.action.START_LIVE"
        const val ACTION_STOP = "com.ofand04.motionwatch.action.STOP"
        const val EXTRA_AUDIO_ENABLED = "extra_audio_enabled"
        private const val MODE_STOPPED = 0
        private const val MODE_MONITORING = 1
        private const val MODE_LIVE = 2
        private const val NOTIFICATION_ID = 401
        private const val NOTIFICATION_CHANNEL_ID = "motionwatch-camera"
        private const val SNAPSHOT_COOLDOWN_MS = 5_000L
        private const val SNAPSHOT_JPEG_QUALITY = 86
    }
}
