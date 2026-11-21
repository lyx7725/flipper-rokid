package com.rokidflipper.phone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * 圆形十字键 + 中央 OK + 左下 BACK,全部自绘。
 *
 * 几何(全部 dp):
 *   圆环直径 248,OK 键直径 72
 *   四个等腰三角:底边 22,高 14,尖端朝外,中心距圆心 88
 *   四条 45° 斜向分隔线把圆环分成四个扇区
 */
class DpadView(
    context: Context,
    private val onKey: (Int) -> Unit,
    private val onPressDown: (Int) -> Unit = {},
    private val onLongStart: (Int) -> Unit = {},
    private val onPressUp: (Int) -> Unit = {}
) : View(context) {

    private enum class Hit { NONE, UP, DOWN, LEFT, RIGHT, OK, BACK }

    companion object {
        /** 圆环直径 184dp */
        const val RING_DP = 184f
        /** OK 键直径 60dp */
        const val OK_DP = 60f
        /** 圆环顶部再留 4dp */
        const val RING_TOP_DP = 4f
        /** BACK 比 OK 大 7dp */
        const val BACK_D_DP = OK_DP + 7f
        /** BACK 与圆环最近处的间隙 */
        const val BACK_GAP_DP = 8f
        /** BACK 圆心在圆环中心右下方的垂直偏移 */
        const val BACK_DY_DP = 54f
        /** 热区比视觉再大一圈,手抖也能点到 */
        const val BACK_TOUCH_PAD_DP = 6f

        /** BACK 圆心水平偏移:由"间隙 = 8dp"反解 */
        private fun backDxDp(): Float {
            val dist = RING_DP / 2f + BACK_D_DP / 2f + BACK_GAP_DP
            val dy = BACK_DY_DP
            return kotlin.math.sqrt((dist * dist - dy * dy).coerceAtLeast(0f))
        }

        /**
         * 整个控制区(圆环 + BACK)的包围盒宽度。
         * 圆环 x∈[-92,92],BACK x∈[dx-r, dx+r]。
         */
        fun groupWidthDp(): Float {
            val r = RING_DP / 2f
            return maxOf(r, backDxDp() + BACK_D_DP / 2f) + r
        }

        /** 包围盒相对圆环中心的水平偏移(用于让整体居中) */
        fun groupCenterOffsetDp(): Float {
            val r = RING_DP / 2f
            val right = maxOf(r, backDxDp() + BACK_D_DP / 2f)
            return (-r + right) / 2f
        }

        /**
         * 视图内容实高:BACK 底边可能比圆环底边低,取较大者再留余量。
         *   圆环底边 = 4 + 184 = 188dp
         *   BACK 底边 = 4 + 92 + 54 + 33.5 = 183.5dp
         */
        val CONTENT_HEIGHT_DP: Float
            get() = RING_TOP_DP + maxOf(
                RING_DP,
                RING_DP / 2f + BACK_DY_DP + BACK_D_DP / 2f
            ) + 2f
    }

    private var pressed = Hit.NONE

    /** 圆环直径 */
    private var ringD = 0f
    private var okD = 0f
    private var backW = 0f
    private var backH = 0f

    private val ringPaint = Paint().apply { isAntiAlias = true; color = Palette.PANEL }
    private val ringStroke = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = Palette.STROKE
    }
    private val sectorPaint = Paint().apply { isAntiAlias = true; color = Palette.PRESSED }
    private val dividerPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = 0xFF242422.toInt()
    }
    private val arrowPaint = Paint().apply { isAntiAlias = true; color = Palette.TEXT2 }
    private val arrowPressedPaint = Paint().apply { isAntiAlias = true; color = Palette.TEXT }
    private val okPaint = Paint().apply { isAntiAlias = true; color = Theme.colors.orange }
    private val okRingPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
    }
    private val okTextPaint = Paint().apply {
        isAntiAlias = true
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        color = Colors.LCD_INK
    }
    private val backStroke = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }
    private val backFill = Paint().apply { isAntiAlias = true }
    private val backArrow = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val backArrowPath = Path()

    private val oval = RectF()
    private val tmpPath = Path()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        ringD = dp(RING_DP)
        okD = dp(OK_DP)
        backW = dp(112f)
        backH = dp(44f)
    }

    /** 触摸热区比视觉大 48dp,统一在这里扩边 */
    private fun touchPad() = dp(2f)

    /** 圆环圆心:让"圆环+BACK"整体在屏宽内居中 */
    private fun centerX() = width / 2f - dp(groupCenterOffsetDp())
    private fun centerY() = dp(RING_TOP_DP) + ringD / 2f

    /** 圆半径:BACK 直径 48dp */
    private fun backRadius() = dp(BACK_D_DP) / 2f

    /** 圆心 X = 圆环圆心 + 反解出的水平偏移 */
    private fun backCenterX(): Float = centerX() + dp(backDxDp())

    /** 圆心 Y = 十字键圆心 + 72dp */
    private fun backCenterY(): Float = centerY() + dp(BACK_DY_DP)

    private fun backRect(): RectF {
        val r = backRadius()
        return RectF(
            backCenterX() - r, backCenterY() - r,
            backCenterX() + r, backCenterY() + r
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        // 内容最高到 188dp(顶部 4dp + 圆环 184dp),再留 2dp 给描边,避免 ViewGroup 裁切
        val desired = dp(CONTENT_HEIGHT_DP).toInt()
        val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(heightMeasureSpec)
        } else {
            desired
        }
        setMeasuredDimension(w, height)
    }

    override fun onDraw(canvas: Canvas) {
        if (ringD == 0f) {
            ringD = dp(RING_DP)
            okD = dp(OK_DP)
            backW = dp(112f)
            backH = dp(44f)
        }

        val cx = centerX()
        val cy = centerY()
        val r = ringD / 2f
        val okR = okD / 2f

        // 每帧从当前主题取色(支持运行时切换)
        val c = Theme.colors
        ringPaint.color = c.panel
        ringStroke.color = c.stroke
        sectorPaint.color = c.pressed
        arrowPaint.color = alphaOf(c.text, 0.65f)
        arrowPressedPaint.color = c.text
        dividerPaint.color = c.divider

        // 底盘
        canvas.drawCircle(cx, cy, r, ringPaint)

        // 按下扇区:只铺一层很淡的底色,不抢箭头的视觉
        val dir = pressedDir()
        if (dir != null) {
            val start = when (dir) {
                Hit.UP -> 225f
                Hit.RIGHT -> 315f
                Hit.DOWN -> 45f
                Hit.LEFT -> 135f
                else -> 0f
            }
            oval.set(cx - r, cy - r, cx + r, cy + r)
            tmpPath.reset()
            tmpPath.moveTo(cx, cy)
            tmpPath.arcTo(oval, start, 90f, false)
            tmpPath.close()
            // 8% 的橙色调,按下时只提示"这个方向被选中",不影响其它箭头的对比度
            sectorPaint.color = alphaOf(c.orange, 0.18f)
            canvas.drawPath(tmpPath, sectorPaint)
        }

        // 四条 45° 分隔线(从 OK 边缘到圆环边缘)
        for (deg in floatArrayOf(45f, 135f, 225f, 315f)) {
            val rad = Math.toRadians(deg.toDouble())
            val c = cos(rad).toFloat()
            val s = sin(rad).toFloat()
            canvas.drawLine(
                cx + c * okR, cy + s * okR,
                cx + c * r, cy + s * r,
                dividerPaint
            )
        }

        // 圆环描边
        canvas.drawCircle(cx, cy, r, ringStroke)

        // 四个三角形:底边 22dp、高 14dp、中心距圆心 68dp
        // 未按下:固定的次要文字色(不随 pressed 变化,避免"其它箭头也跟着变黑")
        // 按下:橙色 + 放大 15%,一眼能看出按的是哪个
        val triBase = dp(22f)
        val triH = dp(14f)
        val dist = dp(68f)
        arrowPaint.color = c.text2
        arrowPressedPaint.color = c.orange
        drawTriangle(canvas, cx, cy, 270f, dist, triBase, triH, pressed == Hit.UP)
        drawTriangle(canvas, cx, cy, 0f, dist, triBase, triH, pressed == Hit.RIGHT)
        drawTriangle(canvas, cx, cy, 90f, dist, triBase, triH, pressed == Hit.DOWN)
        drawTriangle(canvas, cx, cy, 180f, dist, triBase, triH, pressed == Hit.LEFT)

        // OK 键
        // 按下时三件事同时发生:缩小 8%、变深橙、外圈加一道橙色环
        // 这样即使不看颜色,靠"缩一下 + 出现光环"也能立刻感知
        val okPressed = pressed == Hit.OK
        val okScale = if (okPressed) 0.92f else 1f
        okPaint.color = if (okPressed) deepen(Theme.colors.orange, 0.72f) else Theme.colors.orange
        canvas.drawCircle(cx, cy, okR * okScale, okPaint)

        if (okPressed) {
            okRingPaint.color = alphaOf(Theme.colors.orange, 0.55f)
            okRingPaint.strokeWidth = dp(2.5f)
            canvas.drawCircle(cx, cy, okR - dp(1f), okRingPaint)
        }

        okTextPaint.textSize = dp(22f)
        val fm = okTextPaint.fontMetrics
        canvas.drawText("OK", cx, cy - (fm.ascent + fm.descent) / 2f, okTextPaint)

        // BACK(右下圆形,自绘掉头箭头)
        val bcx = backCenterX()
        val bcy = backCenterY()
        val br = backRadius()
        if (pressed == Hit.BACK) {
            backFill.color = Theme.colors.orange
            canvas.drawCircle(bcx, bcy, br, backFill)
            drawBackIcon(canvas, bcx, bcy, Colors.LCD_INK)
        } else {
            backStroke.color = Theme.colors.orange
            canvas.drawCircle(bcx, bcy, br, backStroke)
            drawBackIcon(canvas, bcx, bcy, Theme.colors.orange)
        }
    }

    /**
     * BACK 图标:掉头箭头(24dp 画布,2dp 圆头描边,橙色)
     *   尖在左上,向右水平 9dp -> 半径 5dp 半圆顺时针向下 -> 水平向左回 6dp
     *   尖端引出两条 5dp 的 45° 短线(向右上 / 向右下)
     */
    private fun drawBackIcon(canvas: Canvas, cx: Float, cy: Float, color: Int) {
        backArrow.color = color
        backArrow.strokeWidth = dp(2f)
        backArrow.strokeCap = Paint.Cap.ROUND
        backArrow.strokeJoin = Paint.Join.ROUND

        val s24 = dp(34f)   // 图标随 BACK 放大:34dp 画布(原 22dp)
        val u = s24 / 24f          // 1 单位 = 1dp(24dp 画布)
        val ox = cx - s24 / 2f     // 画布左上
        val oy = cy - s24 / 2f

        // 布局:尖在 (4, 9);水平向右到 (13, 9);半圆向下到 (13, 19);左回到 (7, 19)
        val tipX = ox + 4f * u
        val tipY = oy + 9f * u
        val armX = ox + 13f * u
        val r = 5f * u
        val bottomY = oy + 19f * u
        val backX = ox + 7f * u

        backArrowPath.reset()
        // 1) 水平向右
        backArrowPath.moveTo(tipX, tipY)
        backArrowPath.lineTo(armX - r, tipY)
        // 2) 半径 5 的半圆,顺时针向下转(右 -> 下)
        val arc = RectF(armX - r, tipY, armX + r, tipY + r * 2f)
        backArrowPath.arcTo(arc, 270f, 180f, false)
        // 3) 底部水平向左
        backArrowPath.lineTo(backX, bottomY)
        canvas.drawPath(backArrowPath, backArrow)

        // 4) 尖端两条 45° 短线
        val armLen = 5f * u
        val arm = Path().apply {
            moveTo(tipX + armLen * 0.707f, tipY - armLen * 0.707f)
            lineTo(tipX, tipY)
            lineTo(tipX + armLen * 0.707f, tipY + armLen * 0.707f)
        }
        canvas.drawPath(arm, backArrow)
    }

    private fun pressedDir(): Hit? = when (pressed) {
        Hit.UP, Hit.DOWN, Hit.LEFT, Hit.RIGHT -> pressed
        else -> null
    }

    /** 画一个尖端朝 angleDeg 方向的等腰三角形,中心在 (cx+d*cos, cy+d*sin) */
    private fun drawTriangle(
        canvas: Canvas, cx: Float, cy: Float, angleDeg: Float,
        dist: Float, base: Float, height: Float, pressed: Boolean
    ) {
        val rad = Math.toRadians(angleDeg.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()

        val gx = cx + c * dist
        val gy = cy + s * dist

        // 尖端在更外侧,底边在内侧
        val tipX = gx + c * height / 2f
        val tipY = gy + s * height / 2f
        val baseCx = gx - c * height / 2f
        val baseCy = gy - s * height / 2f

        val px = -s
        val py = c
        val half = base / 2f

        // 按下时整枚箭头放大 15%
        canvas.save()
        if (pressed) canvas.scale(1.15f, 1.15f, gx, gy)

        tmpPath.reset()
        tmpPath.moveTo(tipX, tipY)
        tmpPath.lineTo(baseCx + px * half, baseCy + py * half)
        tmpPath.lineTo(baseCx - px * half, baseCy - py * half)
        tmpPath.close()
        canvas.drawPath(tmpPath, if (pressed) arrowPressedPaint else arrowPaint)
        canvas.restore()
    }

    /** 取主文字色并按比例给 alpha */
    /** 把颜色压暗(0..1,越小越深) */
    private fun deepen(color: Int, factor: Float): Int {
        return android.graphics.Color.argb(
            android.graphics.Color.alpha(color),
            (android.graphics.Color.red(color) * factor).toInt().coerceIn(0, 255),
            (android.graphics.Color.green(color) * factor).toInt().coerceIn(0, 255),
            (android.graphics.Color.blue(color) * factor).toInt().coerceIn(0, 255)
        )
    }

    private fun alphaOf(color: Int, factor: Float): Int {
        val a = (android.graphics.Color.alpha(color) * factor).toInt().coerceIn(0, 255)
        return android.graphics.Color.argb(
            a,
            android.graphics.Color.red(color),
            android.graphics.Color.green(color),
            android.graphics.Color.blue(color)
        )
    }

    private fun brighten(color: Int, factor: Float): Int {
        val a = android.graphics.Color.alpha(color)
        val r = (android.graphics.Color.red(color) * factor).toInt().coerceAtMost(255)
        val g = (android.graphics.Color.green(color) * factor).toInt().coerceAtMost(255)
        val b = (android.graphics.Color.blue(color) * factor).toInt().coerceAtMost(255)
        return android.graphics.Color.argb(a, r, g, b)
    }

    // 触控

    private fun hitTest(x: Float, y: Float): Hit {
        val cx = centerX()
        val cy = centerY()
        val r = ringD / 2f
        val okR = okD / 2f

        // BACK:右下圆形,热区比视觉再大一圈
        if (hypot(x - backCenterX(), y - backCenterY())
            <= backRadius() + dp(BACK_TOUCH_PAD_DP)) return Hit.BACK

        val dx = x - cx
        val dy = y - cy
        val dist = hypot(dx, dy)

        if (dist <= okR) return Hit.OK

        if (dist <= r + touchPad()) {
            if (dist <= okR + dp(2f)) return Hit.OK
            // 用角度分扇区,和斜线分割一致
            var deg = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()
            // 归一到 [-45, 315)
            while (deg < -45f) deg += 360f
            while (deg >= 315f) deg -= 360f
            return when {
                deg >= -45f && deg < 45f -> Hit.RIGHT
                deg >= 45f && deg < 135f -> Hit.DOWN
                deg >= 135f && deg < 225f -> Hit.LEFT
                else -> Hit.UP
            }
        }
        return Hit.NONE
    }

    /** 长按判定阈值,与 Android 默认 ViewConfiguration 一致 */
    private val longPressTimeout = android.view.ViewConfiguration.getLongPressTimeout().toLong()

    private var longFired = false
    /** 按下瞬间记下的键,避免 MOVE 改了 pressed 后取不到 */
    private var downHit = Hit.NONE

    private val longRunnable = Runnable {
        val k = keyOf(downHit) ?: return@Runnable
        if (pressed != downHit) return@Runnable   // 已经滑走
        longFired = true
        Haptics.tap()
        onLongStart(k)
    }

    private fun keyOf(h: Hit): Int? = when (h) {
        Hit.UP -> FlipperProto.KEY_UP
        Hit.DOWN -> FlipperProto.KEY_DOWN
        Hit.LEFT -> FlipperProto.KEY_LEFT
        Hit.RIGHT -> FlipperProto.KEY_RIGHT
        Hit.OK -> FlipperProto.KEY_OK
        Hit.BACK -> FlipperProto.KEY_BACK
        Hit.NONE -> null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val h = hitTest(event.x, event.y)
                if (h == Hit.NONE) return false
                pressed = h
                downHit = h
                longFired = false
                // 所有按键统一手感
                Haptics.tap()
                // 按下立刻发 PRESS
                keyOf(h)?.let { onPressDown(it) }
                postDelayed(longRunnable, longPressTimeout)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (pressed == Hit.NONE) return false
                val h = hitTest(event.x, event.y)
                if (h != pressed) {
                    // 滑出当前键:取消长按,松手不发
                    removeCallbacks(longRunnable)
                    pressed = h
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longRunnable)
                val was = pressed
                pressed = Hit.NONE
                invalidate()
                val k = keyOf(was) ?: return true
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    if (longFired) {
                        // 长按:已发 PRESS + LONG(+REPEAT),松手发 RELEASE
                        onPressUp(k)
                    } else {
                        // 点按:PRESS 已在按下时发出,补 SHORT + RELEASE
                        onKey(k)
                    }
                } else {
                    onPressUp(k)
                }
                return true
            }
        }
        return false
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
