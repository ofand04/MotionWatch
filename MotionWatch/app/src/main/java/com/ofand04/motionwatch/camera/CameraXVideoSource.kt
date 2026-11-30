package com.ofand04.motionwatch.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.pedro.encoder.input.sources.video.VideoSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * RootEncoder source backed by the exact CameraX session used for analysis.
 * There is one camera owner; RootEncoder receives frames from CameraX Preview's surface.
 */
class CameraXVideoSource(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val provider: ProcessCameraProvider,
    private val analysis: ImageAnalysis
) : VideoSource() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val surfaceExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MotionWatch-camera-surface")
    }
    private val running = AtomicBoolean(false)
    private var preview: Preview? = null

    override fun create(width: Int, height: Int, fps: Int, rotation: Int): Boolean {
        return width > 0 && height > 0 && fps > 0
    }

    override fun start(surfaceTexture: SurfaceTexture) {
        onMainThread {
            if (running.get()) return@onMainThread
            val cameraPreview = Preview.Builder()
                .setTargetResolution(Size(width, height))
                .build()
            cameraPreview.setSurfaceProvider(ContextCompat.getMainExecutor(context)) { request ->
                val resolution = request.resolution
                surfaceTexture.setDefaultBufferSize(resolution.width, resolution.height)
                val outputSurface = Surface(surfaceTexture)
                request.provideSurface(outputSurface, surfaceExecutor) {
                    outputSurface.release()
                }
            }
            preview = cameraPreview
            provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                cameraPreview,
                analysis
            )
            running.set(true)
        }
    }

    override fun stop() {
        onMainThread {
            if (running.getAndSet(false)) {
                provider.unbindAll()
            }
            preview?.surfaceProvider = null
            preview = null
        }
    }

    override fun release() {
        stop()
        surfaceExecutor.shutdown()
    }

    override fun isRunning(): Boolean = running.get()

    private fun onMainThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
            return
        }
        val latch = CountDownLatch(1)
        var thrown: Throwable? = null
        mainHandler.post {
            try {
                action()
            } catch (error: Throwable) {
                thrown = error
            } finally {
                latch.countDown()
            }
        }
        check(latch.await(8, TimeUnit.SECONDS)) { "Timed out waiting for CameraX main-thread operation" }
        thrown?.let { throw IllegalStateException("CameraX source operation failed", it) }
    }
}
