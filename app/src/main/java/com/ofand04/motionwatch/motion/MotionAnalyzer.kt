package com.ofand04.motionwatch.motion

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight frame-change detector. It does not identify people or infer identity.
 * Pixel data is copied quickly and analyzed on a single bounded worker.
 */
class MotionAnalyzer(
    private val onMotionStateChanged: (score: Double, active: Boolean) -> Unit
) : ImageAnalysis.Analyzer, Closeable {
    private val nativeOpenCv = runCatching { OpenCVLoader.initLocal() }.getOrDefault(false)
    private val worker = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(1),
        { runnable -> Thread(runnable, "MotionWatch-analysis").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy()
    )
    private var previous: ByteArray? = null
    private var previousWidth = 0
    private var previousHeight = 0
    private val motionState = MotionStateTracker()
    private val lastSubmittedAtNanos = AtomicLong(0L)
    private val analyzedFrames = AtomicLong(0)

    override fun analyze(image: ImageProxy) {
        val now = System.nanoTime()
        val previousSubmission = lastSubmittedAtNanos.get()
        if (now - previousSubmission < FRAME_INTERVAL_NANOS ||
            !lastSubmittedAtNanos.compareAndSet(previousSubmission, now)
        ) {
            image.close()
            return
        }
        val width = image.width
        val height = image.height
        val gray = try {
            copyLumaPlane(image)
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        } ?: return

        runCatching {
            worker.execute { analyzeFrame(gray, width, height) }
        }
    }

    private fun analyzeFrame(current: ByteArray, width: Int, height: Int) {
        analyzedFrames.incrementAndGet()
        val old = previous
        val comparable = old != null && previousWidth == width && previousHeight == height
        previous = current
        previousWidth = width
        previousHeight = height
        if (!comparable) return

        val changedRatio = if (nativeOpenCv) {
            openCvDifference(old!!, current, width, height)
        } else {
            kotlinDifference(old!!, current)
        }

        // Require consecutive changed frames to start motion and a quiet interval
        // to end it. Transitions, rather than every noisy frame, reach the service.
        motionState.update(changedRatio, System.nanoTime() / 1_000_000L)?.let { transition ->
            onMotionStateChanged(transition.score, transition.active)
        }
    }

    private fun openCvDifference(previousFrame: ByteArray, currentFrame: ByteArray, width: Int, height: Int): Double {
        val previousMat = Mat(height, width, CvType.CV_8UC1)
        val currentMat = Mat(height, width, CvType.CV_8UC1)
        val difference = Mat()
        val mask = Mat()
        return try {
            previousMat.put(0, 0, previousFrame)
            currentMat.put(0, 0, currentFrame)
            Core.absdiff(previousMat, currentMat, difference)
            Imgproc.threshold(difference, mask, PIXEL_DIFFERENCE_THRESHOLD.toDouble(), 255.0, Imgproc.THRESH_BINARY)
            Core.countNonZero(mask).toDouble() / (width * height).toDouble()
        } finally {
            previousMat.release()
            currentMat.release()
            difference.release()
            mask.release()
        }
    }

    private fun kotlinDifference(previousFrame: ByteArray, currentFrame: ByteArray): Double {
        var changed = 0
        for (index in currentFrame.indices) {
            if (kotlin.math.abs((currentFrame[index].toInt() and 0xff) - (previousFrame[index].toInt() and 0xff)) >= PIXEL_DIFFERENCE_THRESHOLD) {
                changed++
            }
        }
        return changed.toDouble() / currentFrame.size.coerceAtLeast(1).toDouble()
    }

    private fun copyLumaPlane(image: ImageProxy): ByteArray {
        val plane = image.planes.first()
        val buffer: ByteBuffer = plane.buffer.duplicate()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val result = ByteArray(image.width * image.height)
        val row = ByteArray(rowStride)
        for (y in 0 until image.height) {
            row.fill(0)
            val rowStart = y * rowStride
            buffer.position(rowStart.coerceAtMost(buffer.limit()))
            val count = minOf(rowStride, buffer.remaining())
            buffer.get(row, 0, count)
            if (pixelStride == 1) {
                System.arraycopy(row, 0, result, y * image.width, image.width)
            } else {
                for (x in 0 until image.width) {
                    val sourceIndex = x * pixelStride
                    if (sourceIndex < count) result[y * image.width + x] = row[sourceIndex]
                }
            }
        }
        return result
    }

    override fun close() {
        worker.shutdownNow()
        previous = null
        motionState.reset()
    }

    fun processedFrameCount(): Long = analyzedFrames.get()

    companion object {
        private const val PIXEL_DIFFERENCE_THRESHOLD = 24
        private const val FRAME_INTERVAL_NANOS = 125_000_000L // Target at most 8 analyzed frames/s
    }
}
