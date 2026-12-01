package com.ofand04.motionwatch.stream

import android.content.Context
import android.view.View
import androidx.lifecycle.LifecycleOwner
import androidx.camera.core.ImageAnalysis
import androidx.camera.lifecycle.ProcessCameraProvider
import com.ofand04.motionwatch.motion.MotionBox
import com.ofand04.motionwatch.motion.MotionDetectionOverlayView
import com.ofand04.motionwatch.camera.CameraXVideoSource
import com.ofand04.motionwatch.telegram.TdlibClient
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.gl.render.filters.ViewFilterRender
import com.pedro.encoder.input.sources.audio.AudioSource
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import com.pedro.encoder.input.sources.audio.NoAudioSource
import com.pedro.library.rtmp.RtmpStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Owns one RTMP publisher and renders motion boxes into the outgoing video frames. */
class TelegramLivePublisher(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val provider: ProcessCameraProvider,
    private val analyzer: ImageAnalysis,
    private val telegram: TdlibClient,
    private val onState: (String) -> Unit,
    private val onTerminalFailure: (String) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var publisher: RtmpStream? = null
    private var overlayView: MotionDetectionOverlayView? = null
    private var groupCallId: Int = 0
    private var started = false
    @Volatile private var connectionEstablished = false
    @Volatile private var stopping = false
    private var reconnectDeadline: Job? = null

    suspend fun start(
        channelId: Long,
        withAudio: Boolean,
        serverUrl: String,
        streamKey: String
    ) {
        check(!started) { "Telegram live publisher is already active" }
        val endpoint = if (serverUrl.isNotBlank() || streamKey.isNotBlank()) {
            TelegramRtmpEndpoint.build(serverUrl, streamKey)
        } else {
            val credentials = telegram.createRtmpLive(channelId)
            groupCallId = credentials.groupCallId
            credentials.endpoint
        }

        val connected = CompletableDeferred<Unit>()
        val checker = object : ConnectChecker {
            override fun onConnectionStarted(url: String) {
                // Never display or log a URL; Telegram's URL contains a publishing secret.
                onState("Connecting to Telegram live stream")
            }

            override fun onConnectionSuccess() {
                connectionEstablished = true
                reconnectDeadline?.cancel()
                reconnectDeadline = null
                connected.complete(Unit)
                onState("Live streaming to Telegram")
            }

            override fun onConnectionFailed(reason: String) {
                onState("Telegram stream connection failed; retry attempts are in progress")
                if (connectionEstablished && !stopping && reconnectDeadline == null) {
                    reconnectDeadline = scope.launch {
                        delay(RECONNECT_WINDOW_MS)
                        if (connectionEstablished && !stopping) {
                            connectionEstablished = false
                            onTerminalFailure("Telegram live stream could not reconnect; the session was stopped")
                        }
                    }
                }
            }

            override fun onDisconnect() {
                if (!connected.isCompleted) {
                    connected.completeExceptionally(IllegalStateException("RTMP connection ended before it was established"))
                } else if (connectionEstablished && !stopping) {
                    connectionEstablished = false
                    onTerminalFailure("Telegram live stream disconnected; the session was stopped")
                }
                onState("Telegram stream disconnected")
            }

            override fun onAuthError() {
                val error = IllegalStateException("Telegram RTMP authorization was rejected; check the server URL and stream key")
                if (!connected.isCompleted) connected.completeExceptionally(error)
                else if (!stopping) onTerminalFailure(error.message ?: "Telegram RTMP authorization failed")
            }

            override fun onAuthSuccess() = Unit
        }

        val source = CameraXVideoSource(context, lifecycleOwner, provider, analyzer)
        val audioSource: AudioSource = if (withAudio) MicrophoneSource() else NoAudioSource()
        val stream = RtmpStream(context, checker, source, audioSource)
        publisher = stream
        try {
            stream.getStreamClient().setLogs(false)
            stream.getStreamClient().setReTries(2)
            check(stream.prepareVideo(1280, 720, 800_000, 24, 2, 0)) {
                "The device could not prepare the 720p video encoder"
            }
            check(stream.prepareAudio(44_100, true, 64_000)) {
                "The device could not prepare the audio encoder"
            }

            val overlay = MotionDetectionOverlayView(context)
            val widthSpec = View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY)
            overlay.measure(widthSpec, heightSpec)
            overlay.layout(0, 0, 1280, 720)
            overlayView = overlay
            val overlayFilter = ViewFilterRender().apply { view = overlay }
            stream.getGlInterface().setFilter(overlayFilter)

            stream.startStream(endpoint)
            withTimeout(INITIAL_CONNECT_TIMEOUT_MS) { connected.await() }
            started = true
        } catch (error: Exception) {
            stopping = true
            reconnectDeadline?.cancel()
            reconnectDeadline = null
            runCatching { stream.stopStream() }
            runCatching { stream.release() }
            publisher = null
            overlayView = null
            if (groupCallId > 0) runCatching { telegram.endGroupCall(groupCallId) }
            groupCallId = 0
            scope.cancel()
            throw error
        }
    }

    fun updateDetection(boxes: List<MotionBox>, percentage: Int, active: Boolean) {
        scope.launch {
            overlayView?.update(boxes, percentage, active)
        }
    }

    suspend fun stop() {
        stopping = true
        reconnectDeadline?.cancel()
        reconnectDeadline = null
        val stream = publisher
        publisher = null
        overlayView?.update(emptyList(), 0, false)
        overlayView = null
        if (stream != null) {
            runCatching { stream.stopStream() }
            runCatching { stream.release() }
        }
        if (groupCallId > 0) {
            val callId = groupCallId
            groupCallId = 0
            runCatching { telegram.endGroupCall(callId) }
        }
        started = false
        connectionEstablished = false
        scope.cancel()
        onState("Live stream stopped")
    }

    companion object {
        private const val INITIAL_CONNECT_TIMEOUT_MS = 45_000L
        private const val RECONNECT_WINDOW_MS = 30_000L
    }
}
