package com.rokidflipper.phone

import android.content.Context
import android.graphics.Typeface

/** 主题模式:跟随系统 / 深色 / 浅色 */
enum class ThemeMode { SYSTEM, DARK, LIGHT }

/** 一套色板。运行时可切换,所有绘制都从这里取色。 */
class Colors(
    val ground: Int,
    val panel: Int,
    val stroke: Int,
    val text: Int,
    val text2: Int,
    val orange: Int,
    val orangeText: Int,
    val green: Int,
    val red: Int,
    val lcdOff: Int,
    val bezel: Int,
    val pressed: Int,
    val handle: Int,
    val divider: Int,
    val dotOff: Int
) {
    companion object {
        val DARK = Colors(
            ground = 0xFF0F0F0E.toInt(),
            panel = 0xFF191918.toInt(),
            stroke = 0xFF2A2A28.toInt(),
            text = 0xFFE8E6E1.toInt(),
            text2 = 0xFF7D7B75.toInt(),
            orange = 0xFFFF8C29.toInt(),
            orangeText = 0xFFFF8C29.toInt(),
            green = 0xFF5BD07A.toInt(),
            red = 0xFFE5544B.toInt(),
            lcdOff = 0xFF262624.toInt(),
            bezel = 0xFF141413.toInt(),
            pressed = 0xFF262624.toInt(),
            handle = 0xFF3A3A37.toInt(),
            divider = 0xFF242422.toInt(),
            dotOff = 0xFF4A4A47.toInt()
        )

        val LIGHT = Colors(
            ground = 0xFFECEAE4.toInt(),
            panel = 0xFFF7F6F2.toInt(),
            stroke = 0xFFD2D0C8.toInt(),
            text = 0xFF1B1B1A.toInt(),
            text2 = 0xFF6F6D67.toInt(),
            orange = 0xFFFF8C29.toInt(),
            // 浅色底上文字型橙色要压深才能达到对比度
            orangeText = 0xFFC26A00.toInt(),
            green = 0xFF2E8B57.toInt(),
            red = 0xFFC0392B.toInt(),
            lcdOff = 0xFF262624.toInt(),
            bezel = 0xFF141413.toInt(),
            pressed = 0xFF262624.toInt(),
            handle = 0xFFC8C6BE.toInt(),
            divider = 0xFFAFACA2.toInt(),
            dotOff = 0xFF9E9B93.toInt()
        )

        /** LCD 背光与墨色在两种主题下都不变 */
        const val LCD_BACKLIGHT = 0xFFFF8C29.toInt()
        const val LCD_INK = 0xFF1A0F00.toInt()
    }
}

/** 全局当前色板(由 MainActivity 在主题变化时写入) */
object Theme {
    @Volatile var colors: Colors = Colors.DARK
    @Volatile var mode: ThemeMode = ThemeMode.SYSTEM

    fun resolve(context: Context, mode: ThemeMode): Colors = when (mode) {
        ThemeMode.DARK -> Colors.DARK
        ThemeMode.LIGHT -> Colors.LIGHT
        ThemeMode.SYSTEM -> {
            val night = (context.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
            if (night) Colors.DARK else Colors.LIGHT
        }
    }

    val mono: Typeface get() = Typeface.MONOSPACE
    val condensed: Typeface get() = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    val condensedBold: Typeface get() = Typeface.create("sans-serif-condensed", Typeface.BOLD)
}

/**
 * 兼容层:旧代码里大量使用 Palette.XXX。
 * 通过 getter 转发到 Theme.colors,切换主题后自动生效。
 */
object Palette {
    val BG: Int get() = Theme.colors.ground
    val GROUND: Int get() = Theme.colors.ground
    val PANEL: Int get() = Theme.colors.panel
    val STROKE: Int get() = Theme.colors.stroke
    val TEXT: Int get() = Theme.colors.text
    val TEXT2: Int get() = Theme.colors.text2
    val ORANGE: Int get() = Theme.colors.orange
    val ORANGE_TEXT: Int get() = Theme.colors.orangeText
    val GREEN: Int get() = Theme.colors.green
    val RED: Int get() = Theme.colors.red
    val LCD_OFF: Int get() = Theme.colors.lcdOff
    val BEZEL: Int get() = Theme.colors.bezel
    val PRESSED: Int get() = Theme.colors.pressed
    val HANDLE: Int get() = Theme.colors.handle
    val DIVIDER: Int get() = Theme.colors.divider
    val DOT_OFF: Int get() = Theme.colors.dotOff
}

fun android.view.View.dp(v: Float): Float = v * resources.displayMetrics.density
fun android.view.View.dpi(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun Context.dpf(v: Float): Float = v * resources.displayMetrics.density

fun monoPaint(sizeSp: Float, color: Int): android.graphics.Paint =
    android.graphics.Paint().apply {
        isAntiAlias = true
        typeface = Theme.mono
        textSize = sizeSp
        this.color = color
    }

fun condensedPaint(sizeSp: Float, color: Int, bold: Boolean = false): android.graphics.Paint =
    android.graphics.Paint().apply {
        isAntiAlias = true
        typeface = if (bold) Theme.condensedBold else Theme.condensed
        textSize = sizeSp
        this.color = color
    }

/**
 * 线稿眼镜图标:两个圆角矩形镜片 + 中间鼻梁,统一描边。
 * 状态条和"显示"栏共用,保证两处是同一款线稿。
 *
 * @param size 图标总宽度(像素)
 * @param stroke 描边宽度(像素)
 */
fun drawGlassesIcon(
    canvas: android.graphics.Canvas,
    cx: Float,
    cy: Float,
    size: Float,
    color: Int,
    stroke: Float
) {
    val h = size * 0.5f
    val lensW = size * 0.42f
    val left = android.graphics.RectF(cx - size / 2f, cy - h / 2f, cx - size / 2f + lensW, cy + h / 2f)
    val right = android.graphics.RectF(cx + size / 2f - lensW, cy - h / 2f, cx + size / 2f, cy + h / 2f)
    val p = android.graphics.Paint().apply {
        isAntiAlias = true
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = stroke
        strokeCap = android.graphics.Paint.Cap.ROUND
        strokeJoin = android.graphics.Paint.Join.ROUND
        this.color = color
    }
    val r = h * 0.32f
    canvas.drawRoundRect(left, r, r, p)
    canvas.drawRoundRect(right, r, r, p)
    canvas.drawLine(left.right, cy, right.left, cy, p)
}
