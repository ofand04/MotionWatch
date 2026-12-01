package com.ofand04.motionwatch.motion

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.max

/** Transparent detection overlay shared by the local preview and the RTMP video filter. */
class MotionDetectionOverlayView(context: Context) : View(context) {
    @Volatile private var boxes: List<MotionBox> = emptyList()
    @Volatile private var percentage: Int = 0
    @Volatile private var active: Boolean = false

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(38, 220, 145)
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(185, 8, 24, 28)
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 22f
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
    }

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.TRANSPARENT)
        contentDescription = "Motion detection bounding boxes"
    }

    fun update(nextBoxes: List<MotionBox>, changedPercent: Int, isActive: Boolean) {
        boxes = nextBoxes.toList()
        percentage = changedPercent.coerceIn(0, 100)
        active = isActive
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!active || width <= 0 || height <= 0) return

        val label = "MOTION  ${percentage}%"
        val labelWidth = textPaint.measureText(label)
        val labelHeight = textPaint.textSize + 18f
        canvas.drawRoundRect(12f, 12f, labelWidth + 36f, labelHeight + 18f, 10f, 10f, backgroundPaint)
        canvas.drawText(label, 24f, labelHeight, textPaint)

        boxes.forEach { box ->
            val rect = RectF(
                box.left.coerceIn(0f, 1f) * width,
                box.top.coerceIn(0f, 1f) * height,
                box.right.coerceIn(0f, 1f) * width,
                box.bottom.coerceIn(0f, 1f) * height
            )
            if (rect.width() > 2f && rect.height() > 2f) {
                canvas.drawRoundRect(rect, max(4f, width * 0.006f), max(4f, width * 0.006f), borderPaint)
            }
        }
    }
}
