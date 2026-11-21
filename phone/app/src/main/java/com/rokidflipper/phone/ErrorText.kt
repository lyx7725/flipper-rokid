package com.rokidflipper.phone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View

/** LCD 下方一行错误小字,monospace 12sp 红色 */
class ErrorText(context: Context) : View(context) {

    @Volatile private var message = ""

    private val paint = Paint().apply {
        isAntiAlias = true
        typeface = Typeface.MONOSPACE
        color = Palette.RED
    }

    fun setMessage(text: String) {
        if (message == text) return
        message = text
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (message.isEmpty()) return
        paint.textSize = dp(12f)
        val fm = paint.fontMetrics
        canvas.drawText(message, 0f, height / 2f - (fm.ascent + fm.descent) / 2f, paint)
    }
}
