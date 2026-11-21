package com.rokidflipper.phone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View

/**
 * 诊断面板:从状态条下方盖在 LCD 和按键上面,半透明深色底。
 * monospace 11sp,最新在最上,最多 200 行,可滚动,有"清空"按钮。
 */
class DiagOverlay(context: Context, private val onClear: () -> Unit) : View(context) {

    private val maxLines = 200
    private val lines = ArrayDeque<String>()

    private var scrollOffset = 0f
    private var lastTouchY = 0f
    private var dragging = false

    /** 面板是否展开(由 MainActivity 控制) */
    var expanded = false
        set(value) {
            field = value
            if (!value) scrollOffset = 0f
            invalidate()
        }

    private val bgPaint = Paint().apply { isAntiAlias = true; color = 0xE60F0F0E.toInt() }
    private val textPaint = Paint().apply {
        isAntiAlias = true
        typeface = Typeface.MONOSPACE
        color = Palette.TEXT2
    }
    private val btnTextPaint = Paint().apply {
        isAntiAlias = true
        typeface = Typeface.MONOSPACE
        color = Palette.ORANGE
        textAlign = Paint.Align.CENTER
    }
    private val btnStroke = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = Palette.ORANGE
    }
    private val btnRect = RectF()

    private val lineH: Float get() = dp(16f)
    private val headerH: Float get() = dp(36f)

    fun addLine(text: String) {        lines.addFirst(text)
        while (lines.size > maxLines) lines.removeLast()
        invalidate()
    }

    fun clearAll() {
        lines.clear()
        invalidate()
    }

    fun notifyChanged() = invalidate()

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xE60F0F0E.toInt())

        // 清空按钮(右上)
        val bw = dp(56f)
        val bh = dp(24f)
        btnRect.set(width - dp(16f) - bw, dp(8f), width - dp(16f), dp(8f) + bh)
        canvas.drawRoundRect(btnRect, bh / 2f, bh / 2f, btnStroke)
        btnTextPaint.textSize = dp(11f)
        val bfm = btnTextPaint.fontMetrics
        canvas.drawText("清空", btnRect.centerX(), btnRect.centerY() - (bfm.ascent + bfm.descent) / 2f, btnTextPaint)

        // 日志行
        textPaint.textSize = dp(11f)
        val fm = textPaint.fontMetrics
        val baselineOffset = -(fm.ascent + fm.descent) / 2f
        var y = headerH + lineH / 2f - scrollOffset
        var count = 0
        for (line in lines) {
            if (y > headerH - lineH) {
                val clipped = if (line.length > 52) line.take(52) + "…" else line
                canvas.drawText(clipped, dp(16f), y + baselineOffset, textPaint)
            }
            y += lineH
            count++
            if (y > height) break
        }
        if (lines.isEmpty()) {
            canvas.drawText("暂无诊断信息", dp(16f), headerH + lineH, textPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (btnRect.contains(event.x, event.y)) {
                    onClear()
                    return true
                }
                lastTouchY = event.y
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.y - lastTouchY
                if (kotlin.math.abs(dy) > dp(3f)) dragging = true
                scrollOffset = (scrollOffset - dy).coerceIn(0f, maxScroll())
                lastTouchY = event.y
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                dragging = false
                return true
            }
        }
        return true
    }

    private fun maxScroll(): Float {
        val content = lines.size * lineH
        val avail = height - headerH
        return (content - avail).coerceAtLeast(0f)
    }
}
