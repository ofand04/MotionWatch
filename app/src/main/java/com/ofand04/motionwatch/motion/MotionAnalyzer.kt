package com.ofand04.motionwatch.motion

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/** Normalized rectangle in camera-frame coordinates (0.0..1.0). */
data class MotionBox(val left: Float, val top: Float, val right: Float, val bottom: Float)

data class MotionDetectionEvent(
    val score: Double,
    val active: Boolean,
    val boxes: List<MotionBox>,
    /** JPEG captured only when a new motion event begins. */
    val snapshotJpeg: ByteArray?,
    val width: Int,
    val height: Int
)

/**
 * Low-cost frame-difference detector. It creates normalized motion regions and a
 * one-shot color JPEG on each confirmed motion-start transition.
 */
class MotionAnalyzer(
    private val onMotionEvent: (MotionDetectionEvent) -> Unit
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

        val frame = try {
            copyFrame(image)
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        } ?: return

        runCatching { worker.execute { analyzeFrame(frame) } }
    }

    private fun analyzeFrame(frame: FrameData) {
        analyzedFrames.incrementAndGet()
        val old = previous
        val comparable = old != null && previousWidth == frame.width && previousHeight == frame.height
        previous = frame.gray
        previousWidth = frame.width
        previousHeight = frame.height
        if (!comparable) return

        val changedRatio = if (nativeOpenCv) {
            openCvDifference(old!!, frame.gray, frame.width, frame.height)
        } else {
            kotlinDifference(old!!, frame.gray)
        }
        val transition = motionState.update(changedRatio, System.nanoTime() / 1_000_000L)
        val active = transition?.active ?: motionState.isActive
        if (transition != null || active) {
            val boxes = if (active) findChangedRegions(old!!, frame.gray, frame.width, frame.height) else emptyList()
            val snapshot = if (transition?.active == true) compressSnapshot(frame) else null
            onMotionEvent(
                MotionDetectionEvent(
                    score = transition?.score ?: changedRatio,
                    active = active,
                    boxes = boxes,
                    snapshotJpeg = snapshot,
                    width = frame.width,
                    height = frame.height
                )
            )
        }
    }

    private fun copyFrame(image: ImageProxy): FrameData {
        require(image.format == ImageFormat.YUV_420_888) { "CameraX analysis did not provide YUV_420_888 frames" }
        val width = image.width
        val height = image.height
        val planes = image.planes
        require(planes.size >= 3 && width % 2 == 0 && height % 2 == 0) {
            "Camera frame dimensions or planes are not supported"
        }

        val y = readPlane(planes[0].buffer, planes[0].rowStride, planes[0].pixelStride, width, height)
        val chromaWidth = width / 2
        val chromaHeight = height / 2
        val u = readPlane(planes[1].buffer, planes[1].rowStride, planes[1].pixelStride, chromaWidth, chromaHeight)
        val v = readPlane(planes[2].buffer, planes[2].rowStride, planes[2].pixelStride, chromaWidth, chromaHeight)
        val nv21 = ByteArray(width * height + width * height / 2)
        System.arraycopy(y, 0, nv21, 0, y.size)
        var destination = y.size
        for (index in u.indices) {
            nv21[destination++] = v[index]
            nv21[destination++] = u[index]
        }
        return FrameData(width, height, y, nv21)
    }

    private fun readPlane(buffer: ByteBuffer, rowStride: Int, pixelStride: Int, width: Int, height: Int): ByteArray {
        val input = buffer.duplicate()
        val base = input.position()
        val output = ByteArray(width * height)
        for (row in 0 until height) {
            for (column in 0 until width) {
                val index = base + row * rowStride + column * pixelStride
                require(index < input.limit()) { "Camera frame plane is truncated" }
                output[row * width + column] = input.get(index)
            }
        }
        return output
    }

    private fun compressSnapshot(frame: FrameData): ByteArray? {
        val output = ByteArrayOutputStream()
        return try {
            val image = YuvImage(frame.nv21, ImageFormat.NV21, frame.width, frame.height, null)
            if (!image.compressToJpeg(Rect(0, 0, frame.width, frame.height), JPEG_QUALITY, output)) null
            else output.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            output.close()
        }
    }

    private fun findChangedRegions(previousFrame: ByteArray, currentFrame: ByteArray, width: Int, height: Int): List<MotionBox> {
        val columns = GRID_COLUMNS
        val rows = GRID_ROWS
        val active = Array(rows) { BooleanArray(columns) }
        for (gridY in 0 until rows) {
            val top = gridY * height / rows
            val bottom = (gridY + 1) * height / rows
            for (gridX in 0 until columns) {
                val left = gridX * width / columns
                val right = (gridX + 1) * width / columns
                var changed = 0
                val total = max(1, (right - left) * (bottom - top))
                for (y in top until bottom) {
                    val row = y * width
                    for (x in left until right) {
                        if (kotlin.math.abs((currentFrame[row + x].toInt() and 0xff) -
                                    (previousFrame[row + x].toInt() and 0xff)) >= PIXEL_DIFFERENCE_THRESHOLD
                        ) changed++
                    }
                }
                active[gridY][gridX] = changed >= max(MIN_CHANGED_PIXELS_PER_CELL, (total * CELL_CHANGED_RATIO).toInt())
            }
        }

        val visited = Array(rows) { BooleanArray(columns) }
        val result = ArrayList<MotionBox>()
        val directions = arrayOf(-1 to -1, 0 to -1, 1 to -1, -1 to 0, 1 to 0, -1 to 1, 0 to 1, 1 to 1)
        for (startY in 0 until rows) {
            for (startX in 0 until columns) {
                if (!active[startY][startX] || visited[startY][startX]) continue
                val queue = ArrayDeque<Pair<Int, Int>>()
                queue.add(startX to startY)
                visited[startY][startX] = true
                var minX = startX
                var maxX = startX
                var minY = startY
                var maxY = startY
                var cells = 0
                while (queue.isNotEmpty()) {
                    val (x, y) = queue.removeFirst()
                    cells++
                    minX = min(minX, x)
                    maxX = max(maxX, x)
                    minY = min(minY, y)
                    maxY = max(maxY, y)
                    directions.forEach { (dx, dy) ->
                        val nx = x + dx
                        val ny = y + dy
                        if (nx in 0 until columns && ny in 0 until rows && active[ny][nx] && !visited[ny][nx]) {
                            visited[ny][nx] = true
                            queue.add(nx to ny)
                        }
                    }
                }
                if (cells >= MIN_REGION_CELLS) {
                    result += MotionBox(
                        left = minX.toFloat() / columns,
                        top = minY.toFloat() / rows,
                        right = (maxX + 1).toFloat() / columns,
                        bottom = (maxY + 1).toFloat() / rows
                    )
                }
            }
        }
        return result.sortedByDescending { (it.right - it.left) * (it.bottom - it.top) }.take(MAX_BOXES)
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
            if (kotlin.math.abs((currentFrame[index].toInt() and 0xff) - (previousFrame[index].toInt() and 0xff)) >= PIXEL_DIFFERENCE_THRESHOLD) changed++
        }
        return changed.toDouble() / currentFrame.size.coerceAtLeast(1).toDouble()
    }

    override fun close() {
        worker.shutdownNow()
        previous = null
        motionState.reset()
    }

    fun processedFrameCount(): Long = analyzedFrames.get()

    private data class FrameData(val width: Int, val height: Int, val gray: ByteArray, val nv21: ByteArray)

    companion object {
        private const val PIXEL_DIFFERENCE_THRESHOLD = 24
        private const val FRAME_INTERVAL_NANOS = 125_000_000L
        private const val JPEG_QUALITY = 82
        private const val GRID_COLUMNS = 16
        private const val GRID_ROWS = 9
        private const val CELL_CHANGED_RATIO = 0.12
        private const val MIN_CHANGED_PIXELS_PER_CELL = 24
        private const val MIN_REGION_CELLS = 1
        private const val MAX_BOXES = 6
    }
}
