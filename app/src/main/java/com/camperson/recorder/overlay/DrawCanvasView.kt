package com.camperson.recorder.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View

/**
 * 全屏透明画布:手指画红色线条,抬手后停留几秒再淡出。
 * 画在系统悬浮窗上,录屏会一起拍进去,方便讲课时圈重点。
 */
class DrawCanvasView(context: Context) : View(context) {

    companion object {
        const val HOLD_MS = 3000L
        const val FADE_MS = 450L
        private const val STROKE_DP = 7.5f
        private const val STROKE_COLOR = 0xFFFF3B30.toInt()
    }

    private class Stroke(
        val path: Path,
        var finishedAt: Long = 0L,
        var drawing: Boolean = true,
    )

    private val strokes = mutableListOf<Stroke>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = STROKE_COLOR
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = STROKE_DP * resources.displayMetrics.density
    }

    private var active: Stroke? = null
    private var lastX = 0f
    private var lastY = 0f
    var drawingEnabled = true
    var onStrokesEmpty: (() -> Unit)? = null

    fun hasVisibleStrokes(): Boolean = strokes.isNotEmpty()

    fun clearNow() {
        strokes.clear()
        active = null
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!drawingEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val path = Path().apply { moveTo(event.x, event.y) }
                val stroke = Stroke(path)
                strokes.add(stroke)
                active = stroke
                lastX = event.x
                lastY = event.y
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val stroke = active ?: return true
                val x = event.x
                val y = event.y
                stroke.path.quadTo(lastX, lastY, (lastX + x) / 2f, (lastY + y) / 2f)
                lastX = x
                lastY = y
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                active?.let { stroke ->
                    stroke.path.lineTo(event.x, event.y)
                    stroke.drawing = false
                    stroke.finishedAt = SystemClock.uptimeMillis()
                }
                active = null
                invalidate()
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val iterator = strokes.iterator()
        var animating = false
        while (iterator.hasNext()) {
            val stroke = iterator.next()
            val alpha = alphaOf(stroke, now)
            if (!stroke.drawing && alpha <= 0f) {
                iterator.remove()
                continue
            }
            paint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
            canvas.drawPath(stroke.path, paint)
            if (stroke.drawing || now < stroke.finishedAt + HOLD_MS + FADE_MS) animating = true
        }
        if (animating) postInvalidateOnAnimation()
        if (strokes.isEmpty()) post { onStrokesEmpty?.invoke() }
    }

    private fun alphaOf(stroke: Stroke, now: Long): Float {
        if (stroke.drawing) return 1f
        val age = now - stroke.finishedAt
        if (age <= HOLD_MS) return 1f
        val fade = (age - HOLD_MS).toFloat() / FADE_MS
        return (1f - fade).coerceIn(0f, 1f)
    }
}
