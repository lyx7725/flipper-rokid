package com.rokidflipper.phone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View

/** LCD 正下方的一行连接提示("正在连接 XXX…") */
class ConnectHintView(context: Context) : View(context) {

    @Volatile private var text = ""

    private val paint = Paint().apply {
        isAntiAlias = true
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }

    @Volatile private var deviceName = ""

    fun setDeviceName(name: String) {
        deviceName = name
        if (text.isNotEmpty()) setText("正在连接 $name…")
    }

    fun setText(t: String) {
        if (text == t) return
        text = t
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (text.isEmpty()) return
        paint.color = Theme.colors.text2
        paint.textSize = dp(12f)
        val fm = paint.fontMetrics
        canvas.drawText(text, width / 2f, height / 2f - (fm.ascent + fm.descent) / 2f, paint)
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
