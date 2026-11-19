package com.rokidflipper.glass

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View

/**
 * 输入探测模式的显示:黑底,顶部大字"输入探测中",下面最近 6 条事件。
 * 只负责显示,事件来源由 MainActivity 收集。
 */
class ProbeView(context: Context) : View(context) {

    private val startAt = SystemClock.elapsedRealtime()

    private val events = ArrayDeque<String>()

    private val titlePaint = Paint().apply {
        isAntiAlias = true
        color = Color.WHITE
        textSize = 30f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    }

    private val bodyPaint = Paint().apply {
        isAntiAlias = true
        color = Color.rgb(200, 200, 200)
        textSize = 13f
        typeface = Typeface.MONOSPACE
    }

    /** 追加一条事件(带相对毫秒时间戳),只保留最近 6 条 */
    fun add(line: String) {
        val t = SystemClock.elapsedRealtime() - startAt
        synchronized(events) {
            events.addLast("[$t] $line")
            while (events.size > 6) events.removeFirst()
        }
        postInvalidateOnAnimation()
    }

    fun elapsedMs(): Long = SystemClock.elapsedRealtime() - startAt

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        canvas.drawText("输入探测中", width / 2f, 56f, titlePaint)

        val snapshot = synchronized(events) { events.toList() }
        var y = 96f
        for (line in snapshot) {
            // 按宽度硬截断,不做换行,保证 6 条都看得到
            var text = line
            while (text.isNotEmpty() && bodyPaint.measureText(text) > width - 24f) {
                text = text.dropLast(1)
            }
            canvas.drawText(text, 12f, y, bodyPaint)
            y += 22f
        }
    }
}
