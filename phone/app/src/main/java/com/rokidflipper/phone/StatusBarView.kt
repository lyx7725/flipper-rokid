package com.rokidflipper.phone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View

/**
 * 顶部状态条,高 48dp。
 * 左:指示灯 + 设备名(monospace 12sp 全大写 字距 0.1em)
 * 右:LAT 读数 + "眼镜 · 未连接" 胶囊
 */
class StatusBarView(
    context: Context,
    private val onTap: () -> Unit,
    private val onMenu: () -> Unit
) : View(context) {

    enum class Link {
        /** 已连接 */
        READY,
        /** 连接中(橙点闪烁) */
        CONNECTING,
        /** 搜索已保存设备(灰点缓慢呼吸) */
        SEARCHING,
        /** 没有保存设备 */
        NONE,
        /** 未发现 · 点击重试 */
        NOT_FOUND
    }

    @Volatile var link = Link.NONE
        set(value) { field = value; updateBlink(); invalidate() }

    @Volatile var deviceName = ""
        set(value) { field = value; invalidate() }

    @Volatile var deviceMac = ""
        set(value) { field = value; invalidate() }

    /** 名字为空时用 "Flipper " + MAC 后 4 位兜底,绝不显示空名或孤立的分隔点 */
    private fun label(): String {
        if (deviceName.isNotBlank()) return deviceName
        val tail = deviceMac.replace(":", "").takeLast(4)
        return if (tail.isNotEmpty()) "Flipper $tail" else "Flipper"
    }

    @Volatile var latText = ""
        set(value) { field = value; invalidate() }

    /** 重连提示,如 "重连中 · 第 3 次" */
    @Volatile var hintText = ""
        set(value) { field = value; invalidate() }

    /**
     * 眼镜状态后缀(接在"设备名 已连接"后面),例如 " · 已镜像"。
     * 空串表示不加。
     */
    @Volatile var glassSuffix = ""
        set(value) { field = value; invalidate() }

    private val namePaint = Paint().apply {
        isAntiAlias = true
        typeface = Typeface.MONOSPACE
        color = Palette.TEXT
    }
    private val rightPaint = Paint().apply {
        isAntiAlias = true
        typeface = Typeface.MONOSPACE
        color = Palette.TEXT2
    }

    private var blinkOn = true
    private var breath = 1f   // 0..1,灰点呼吸用

    private val blinkTick = object : Runnable {
        override fun run() {
            when (link) {
                Link.CONNECTING -> {
                    blinkOn = !blinkOn
                    invalidate()
                    postDelayed(this, 400)
                }
                Link.SEARCHING -> {
                    // 缓慢呼吸:1.2s 一个往返
                    breath = 1f - breath
                    invalidate()
                    postDelayed(this, 600)
                }
                else -> {}
            }
        }
    }

    private fun updateBlink() {
        removeCallbacks(blinkTick)
        blinkOn = true
        breath = 1f
        when (link) {
            Link.CONNECTING -> postDelayed(blinkTick, 400)
            Link.SEARCHING -> postDelayed(blinkTick, 600)
            else -> {}
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), dpi(56))
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val cy = h / 2f
        var x = dp(16f)

        // 指示灯
        val dotR = dp(4f)
        val dotColor = when (link) {
            Link.READY -> Palette.GREEN
            Link.CONNECTING -> if (blinkOn) Palette.ORANGE else 0x33FF8C29
            // 灰点缓慢呼吸
            Link.SEARCHING -> {
                val c = Palette.DOT_OFF
                val a = (90 + 165 * breath).toInt().coerceIn(0, 255)
                android.graphics.Color.argb(
                    a,
                    android.graphics.Color.red(c),
                    android.graphics.Color.green(c),
                    android.graphics.Color.blue(c)
                )
            }
            Link.NONE -> Palette.DOT_OFF
            Link.NOT_FOUND -> Palette.RED
        }
        val dotPaint = Paint().apply { isAntiAlias = true; color = dotColor }
        canvas.drawCircle(x + dotR, cy, dotR, dotPaint)
        x += dotR * 2 + dp(8f)

        // 设备名 / 重连提示
        namePaint.textSize = dp(12f)
        var name = when (link) {
            Link.READY -> "${label()} 已连接$glassSuffix"
            Link.CONNECTING -> "${label()} 连接中"
            Link.SEARCHING -> "${label()} 搜索中"
            Link.NOT_FOUND -> "未发现 · 点击重试"
            Link.NONE -> "点击连接设备"
        }
        namePaint.color = if (link == Link.NONE) Palette.TEXT2 else Palette.TEXT
        namePaint.typeface = Theme.mono

        // 最大宽度 = 屏宽 - 菜单 - LAT - 边距,保证不重叠
        val latW = rightPaint.measureText(latText)
        val maxNameW = menuCx() - dp(24f) - dp(12f) - latW - dp(16f) - x
        if (namePaint.measureText(name) > maxNameW) {
            while (name.isNotEmpty() && namePaint.measureText("$name…") > maxNameW) {
                name = name.dropLast(1)
            }
            name = "$name…"
        }
        val fm = namePaint.fontMetrics
        canvas.drawText(name, x, cy - (fm.ascent + fm.descent) / 2f, namePaint)

        // 右侧:菜单图标
        drawMenuIcon(canvas, Theme.colors)
        // LAT 永远可见(无数据时由调用方设为 "LAT —")
        val latText = this.latText.ifEmpty { "LAT —" }
        rightPaint.textSize = dp(11f)
        rightPaint.color = Palette.TEXT2
        val latW2 = rightPaint.measureText(latText)
        val lfm = rightPaint.fontMetrics
        val latLeft = menuCx() - dp(24f) - dp(12f) - latW2

        canvas.drawText(
            latText,
            latLeft,
            cy - (lfm.ascent + lfm.descent) / 2f,
            rightPaint
        )
    }

    /** 菜单图标中心:热区 48dp,右边距 16dp */
    private fun menuCx() = width - dp(16f) - dp(24f)
    private fun menuCy() = height / 2f

    private fun drawMenuIcon(canvas: Canvas, c: Colors) {
        val barW = dp(18f)
        val barH = dp(2f)
        val gap = dp(5f)
        val p = Paint().apply { isAntiAlias = true; color = c.text2 }
        val cx = menuCx()
        val cy = menuCy()
        for (i in -1..1) {
            val y = cy + i * gap
            canvas.drawRect(cx - barW / 2f, y - barH / 2f, cx + barW / 2f, y + barH / 2f, p)
        }
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> {
                // 菜单热区 48dp
                if (kotlin.math.abs(event.x - menuCx()) <= dp(24f) &&
                    kotlin.math.abs(event.y - menuCy()) <= dp(24f)
                ) {
                    Haptics.tap()
                    onMenu()
                } else {
                    Haptics.tap()
                    onTap()
                }
                return true
            }
        }
        return false
    }
}
