package com.rokidflipper.phone

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/**
 * 锚定在菜单图标下方的面板。
 * 宽 232dp,圆角 14dp,1dp 描边,每行 52dp,行间 1dp 分隔线(左右缩进 16dp)。
 * 三行:设备(带 › 箭头)/ 诊断日志 / 外观。
 */
class MenuPanelView(context: Context, private val onItem: (Int) -> Unit) : View(context) {

    companion object {
        const val ITEM_DIAG = 0
        const val ITEM_THEME = 1
        const val ROWS = 2
    }

    @Volatile private var themeLabel = "跟随系统"

    fun setThemeLabel(label: String) {
        themeLabel = label
        invalidate()
    }

    @Volatile private var diagLabel = "已关闭"

    fun setDiagLabel(label: String) {
        diagLabel = label
        invalidate()
    }

    private val panelPaint = Paint().apply { isAntiAlias = true }
    private val strokePaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
    }
    private val labelPaint = Paint().apply {
        isAntiAlias = true
        typeface = Theme.condensed
    }
    private val valuePaint = Paint().apply {
        isAntiAlias = true
        typeface = Theme.mono
        textAlign = Paint.Align.RIGHT
    }
    private val rulePaint = Paint().apply { isAntiAlias = true }
    private val chevronPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val chevron = Path()

    /** 行高 52dp(按屏幕密度换算成像素) */
    private val rowH: Float get() = dp(52f)
    private val dividerH: Float get() = dp(1f)
    private val rect = RectF()

    private val labels = listOf("诊断日志", "外观")

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // 2 行 52dp + 1 条 1dp 分隔线
        setMeasuredDimension(dpi(232), (rowH * ROWS + dividerH * (ROWS - 1)).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val c = Theme.colors
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        panelPaint.color = c.panel
        val r = dp(14f)
        canvas.drawRoundRect(rect, r, r, panelPaint)

        // 分隔线(先画,避免压住内容)
        rulePaint.color = c.stroke
        labels.forEachIndexed { i, _ ->
            if (i < labels.size - 1) {
                val y = rowH * (i + 1) + dividerH * i
                canvas.drawRect(dp(16f), y - dp(0.5f), width - dp(16f), y + dp(0.5f), rulePaint)
            }
        }

        labels.forEachIndexed { i, label ->
            val cy = rowH * i + dividerH * i + rowH / 2f
            labelPaint.color = c.text
            labelPaint.textSize = dp(16f)
            val fm = labelPaint.fontMetrics
            canvas.drawText(label, dp(16f), cy - (fm.ascent + fm.descent) / 2f, labelPaint)

            if (i == ITEM_DIAG) {
                valuePaint.color = c.text2
                valuePaint.textSize = dp(13f)
                val vfm = valuePaint.fontMetrics
                canvas.drawText(
                    diagLabel,
                    width - dp(16f),
                    cy - (vfm.ascent + vfm.descent) / 2f,
                    valuePaint
                )
            }

            if (i == ITEM_THEME) {
                valuePaint.color = c.text2
                valuePaint.textSize = dp(13f)
                val vfm = valuePaint.fontMetrics
                canvas.drawText(
                    themeLabel,
                    width - dp(16f),
                    cy - (vfm.ascent + vfm.descent) / 2f,
                    valuePaint
                )
            }
        }

        // 1dp 描边最后画,压在边缘
        strokePaint.color = c.stroke
        strokePaint.strokeWidth = dp(1f)
        canvas.drawRoundRect(rect, r, r, strokePaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val idx = (event.y / (rowH + dividerH)).toInt().coerceAtMost(labels.size - 1)
            if (idx in labels.indices) {
                Haptics.tap()
                onItem(idx)
            }
            return true
        }
        return true
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private fun dpi(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
}
