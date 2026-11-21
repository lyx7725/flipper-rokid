package com.rokidflipper.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import android.view.animation.PathInterpolator
import kotlin.math.min

/**
 * LCD 模块:严格 2:1,整数倍放大,最近邻,叠淡像素网格。
 *
 * 三种状态:
 *   OFF    屏幕暗灰,中间 NO LINK
 *   READY  背光从暗灰 250ms 淡入到 #FF8C29,再显示画面
 *   BOOT   连接中,显示闪烁光标
 *
 * 方向切换(横<->竖):
 *   方向变化时不直接跳变,而是把整个模块(外框+屏幕+像素网格)绕自身中心
 *   旋转 90°,320ms FastOutSlowIn;动画期间显示旋转前的最后一帧,
 *   动画结束用 120ms 淡入新方向的实时画面。
 */
class LcdView(context: Context) : View(context) {

    companion object {
        const val W = 128
        const val H = 64
        const val BACKLIGHT = Colors.LCD_BACKLIGHT
        const val INK = Colors.LCD_INK

        /** 旋转时长 */
        private const val ROT_MS = 320f
        /** 旋转后淡入新画面的时长 */
        private const val FADEIN_MS = 120f
    }

    enum class State { OFF, BOOT, READY, BT_OFF }

    @Volatile var state = State.OFF
        set(value) {
            if (field == value) return
            field = value
            if (value == State.READY) {
                fadeStart = System.currentTimeMillis()
            }
            if (value == State.BOOT) {
                bootStart = System.currentTimeMillis()
            }
            invalidate()
        }

    private val src = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
    private val pixels = IntArray(W * H)
    @Volatile private var hasFrame = false

    /** 动画期间缓存的最新一帧(等旋转结束才提交) */
    private val pendingBmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
    private val pendingPixels = IntArray(W * H)
    @Volatile private var pendingHasFrame = false

    /** 背光淡入起点 */
    private var fadeStart = 0L
    /** 扫光起点 */
    private var bootStart = 0L

    private val bandPaint = Paint().apply { isAntiAlias = true }
    private val innerClip = android.graphics.Path()
    private val fadeDuration = 250L

    // 画笔
    private val bezelPaint = Paint().apply { isAntiAlias = true; color = Palette.BEZEL }
    private val screenRectPaint = Paint().apply { isAntiAlias = true }
    private val innerStroke = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = Color.BLACK
    }
    private val shadowPaint = Paint().apply {
        isAntiAlias = true
        color = Color.argb(90, 0, 0, 0)
    }
    private val bmpPaint = Paint().apply {
        isAntiAlias = false
        isFilterBitmap = false
        isDither = false
    }
    private val gridPaint = Paint().apply {
        isAntiAlias = false
        color = Color.argb(26, 0, 0, 0)   // 黑 10%
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }
    private val textPaint = Paint().apply {
        isAntiAlias = true
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }

    private var lastBlink = 0L
    private var blinkOn = true

    private val screenRect = RectF()
    private val dstRect = Rect()
    private val srcRect = Rect(0, 0, W, H)

    // 旋转动画状态
    private var rotating = false
    private var rotDelta = 0f          // +90 或 -90
    private var rotStartNanos = 0L
    private var rotOldW = 0f
    private var rotOldH = 0f
    private var rotNewW = 0f
    private var rotNewH = 0f
    private var targetVertical = false
    private var fadeInStartNanos = 0L
    private val rotInterp = PathInterpolator(0.4f, 0f, 0.2f, 1f)   // FastOutSlowIn

    /** 方向变化回调:由 Activity 算好目标尺寸再调 beginRotation */
    var onOrientationChange: ((toVertical: Boolean) -> Unit)? = null

    /** 动画开始/结束打点(给日志用) */
    var onRotationLog: ((String) -> Unit)? = null

    /**
     * 后台解码线程调用:把 1024 字节写进复用 bitmap。
     *
     * 完全照官方 ScreenStreamFrameDecoder:
     *   HORIZONTAL       不翻转
     *   VERTICAL         不翻转               (官方 else 分支)
     *   HORIZONTAL_FLIP  x、y 都翻转
     *   VERTICAL_FLIP    x、y 都翻转
     * 注意官方 VERTICAL 只靠外层 90° 旋转,像素本身不翻转。
     */
    fun pushFrame(data: ByteArray, orientation: Int) {
        if (data.size < W * H / 8) return

        val flip = orientation == 1 || orientation == 3
        val vertical = orientation >= 2

        // 方向变化且当前没在转:先缓存这一帧,交给 Activity 起动画
        if (vertical != isVertical && !rotating) {
            decodeInto(pendingPixels, data, flip)
            pendingBmp.setPixels(pendingPixels, 0, W, 0, 0, W, H)
            pendingHasFrame = true
            onOrientationChange?.invoke(vertical)
            return
        }

        // 动画期间:只保留最新一帧,不动屏上的旧画面
        if (rotating) {
            decodeInto(pendingPixels, data, flip)
            pendingBmp.setPixels(pendingPixels, 0, W, 0, 0, W, H)
            pendingHasFrame = true
            return
        }

        decodeInto(pixels, data, flip)
        src.setPixels(pixels, 0, W, 0, 0, W, H)
        hasFrame = true
        postInvalidateOnAnimation()
    }

    private fun decodeInto(dst: IntArray, data: ByteArray, flip: Boolean) {
        for (y in 0 until H) {
            val rowBase = (y / 8) * W
            val shift = y and 7
            val bx = if (flip) W - 1 else 0
            val by = if (flip) H - 1 else 0
            for (x in 0 until W) {
                val b = data[rowBase + x].toInt() and 0xFF
                val lit = (b shr shift) and 1 != 0
                val px = if (flip) bx - x else x
                val py = if (flip) by - y else y
                dst[py * W + px] = if (lit) INK else BACKLIGHT
            }
        }
    }

    /** 是否竖屏(决定 LCD 模块是 2:1 还是 1:2) */
    @Volatile var isVertical = false
        private set

    /** 正在播旋转动画 */
    fun isRotating() = rotating

    /**
     * 从当前方向转到 toVertical 的最短转角(度)。
     * 官方枚举 0=H, 1=H_FLIP, 2=V, 3=V_FLIP;
     * 相邻方向(0<->2、2<->0)取 ±90,翻转变体只差 180。
     */
    fun rotationDeltaTo(toVertical: Boolean): Float {
        val from = if (isVertical) 90f else 0f
        val to = if (toVertical) 90f else 0f
        var d = to - from
        while (d > 180f) d -= 360f
        while (d < -180f) d += 360f
        return d
    }

    /**
     * 开始旋转。targetW/targetH 是新方向下模块在屏幕上的目标尺寸。
     * 本地坐标里模块始终是 2:1,所以终点的本地尺寸要把目标宽高交换
     * (转 90° 后看起来才正好是 targetW x targetH)。
     */
    fun beginRotation(toVertical: Boolean, targetW: Int, targetH: Int) {
        targetVertical = toVertical
        rotDelta = rotationDeltaTo(toVertical)
        rotStartNanos = System.nanoTime()
        rotOldW = width.toFloat()
        rotOldH = height.toFloat()
        rotNewW = targetH.toFloat()
        rotNewH = targetW.toFloat()
        rotating = true
        if (rotOldW <= 0f || rotOldH <= 0f) {
            // 还没量过,直接跳变
            finishRotation()
            return
        }
        onRotationLog?.invoke(
            "LCD旋转开始 ${if (isVertical) "竖" else "横"}→${if (toVertical) "竖" else "横"}" +
                " 转角=${rotDelta.toInt()}° 时长=${ROT_MS.toInt()}ms"
        )
        invalidate()
    }

    private fun finishRotation() {
        rotating = false
        isVertical = targetVertical
        // 提交动画期间保留的最新一帧
        if (pendingHasFrame) {
            pendingBmp.getPixels(pendingPixels, 0, W, 0, 0, W, H)
            src.setPixels(pendingPixels, 0, W, 0, 0, W, H)
            hasFrame = true
            pendingHasFrame = false
        }
        fadeInStartNanos = System.nanoTime()
        onRotationLog?.invoke(
            "LCD旋转结束 方向=${if (isVertical) "竖" else "横"} 淡入=${FADEIN_MS.toInt()}ms"
        )
        post { requestLayout() }
        invalidate()
    }

    // 方向占位尺寸(由 RootLayout 注入)
    private var hW = 0
    private var hH = 0
    private var vW = 0
    private var vH = 0

    /** RootLayout 量完中间区域后注入两种方向的模块尺寸 */
    fun setFootprints(hw: Int, hh: Int, vw: Int, vh: Int) {
        hW = hw; hH = hh; vW = vw; vH = vh
    }

    /** 某方向下模块的实际尺寸 */
    fun footprintOf(vertical: Boolean): Pair<Int, Int> {
        val w = if (vertical) vW else hW
        val h = if (vertical) vH else hH
        if (w > 0 && h > 0) return Pair(w, h)
        // 还没注入:退回 2:1 / 1:2 的保守估计
        return if (vertical) Pair(640, 1280) else Pair(896, 448)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            setMeasuredDimension(w, h)
        } else {
            setMeasuredDimension(w, if (isVertical) w * 2 else w / 2)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f

        if (rotating) {
            val elapsedMs = (System.nanoTime() - rotStartNanos) / 1_000_000f
            val t = (elapsedMs / ROT_MS).coerceIn(0f, 1f)
            val e = rotInterp.getInterpolation(t)
            val lw = rotOldW + (rotNewW - rotOldW) * e
            val lh = rotOldH + (rotNewH - rotOldH) * e

            // 动画期间显示旋转前的最后一帧(旧方向),整体绕着中心转
            canvas.save()
            canvas.rotate(rotDelta * e, cx, cy)
            drawModule(canvas, cx, cy, lw, lh, src, hasFrame, 1f)
            canvas.restore()

            if (t >= 1f) {
                finishRotation()
            } else {
                postInvalidateOnAnimation()
            }
            return
        }

        // 淡入:旋转结束后 120ms 内新画面从 0 到 1
        var alpha = 1f
        if (fadeInStartNanos > 0L) {
            val ms = (System.nanoTime() - fadeInStartNanos) / 1_000_000f
            if (ms >= FADEIN_MS) {
                fadeInStartNanos = 0L
            } else {
                alpha = ms / FADEIN_MS
                postInvalidateOnAnimation()
            }
        }

        // 稳态:用当前方向的真实尺寸(槽位可能比它大,两边留白)
        val (fW, fH) = footprintOf(isVertical)
        drawModule(canvas, cx, cy, fW.toFloat(), fH.toFloat(), src, hasFrame, alpha)
    }

    /**
     * 画整个模块:外框 -> 内屏 -> 内描边 -> 上沿阴影 -> 画面/文字 -> 像素网格。
     * boxW/boxH 是模块在"未旋转本地坐标"下的尺寸,始终 2:1。
     */
    private fun drawModule(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        boxW: Float,
        boxH: Float,
        bmp: Bitmap,
        hasBmp: Boolean,
        contentAlpha: Float
    ) {
        val left = cx - boxW / 2f
        val top = cy - boxH / 2f
        val right = cx + boxW / 2f
        val bottom = cy + boxH / 2f

        // 外框
        val outerR = dp(14f)
        canvas.drawRoundRect(left, top, right, bottom, outerR, outerR, bezelPaint)

        // 内部屏幕
        val pad = dp(6f)
        screenRect.set(left + pad, top + pad, right - pad, bottom - pad)
        val innerR = dp(8f)

        // 背光颜色(带淡入)
        val backlight = if (state == State.READY) {
            val t = ((System.currentTimeMillis() - fadeStart).toFloat() / fadeDuration).coerceIn(0f, 1f)
            lerpColor(Palette.LCD_OFF, BACKLIGHT, t)
        } else {
            Palette.LCD_OFF
        }
        screenRectPaint.color = if (state == State.READY && hasBmp) BACKLIGHT else backlight
        screenRectPaint.style = Paint.Style.FILL
        canvas.drawRoundRect(screenRect, innerR, innerR, screenRectPaint)

        // 内描边 1dp 黑
        canvas.drawRoundRect(screenRect, innerR, innerR, innerStroke)

        // 上沿 2dp 内阴影
        canvas.save()
        canvas.clipRect(screenRect)
        canvas.drawRect(
            screenRect.left, screenRect.top,
            screenRect.right, screenRect.top + dp(2f),
            shadowPaint
        )
        canvas.restore()

        when (state) {
            State.OFF -> drawCenteredText(canvas, "NO LINK", Palette.TEXT2, 16f)
            State.BT_OFF -> drawCenteredText(canvas, "BT OFF", Palette.TEXT2, 16f)
            State.BOOT -> {
                val now = System.currentTimeMillis()
                if (now - lastBlink > 530) {
                    lastBlink = now
                    blinkOn = !blinkOn
                }
                if (blinkOn) drawCenteredText(canvas, "_", Palette.TEXT2, 22f)
                postInvalidateDelayed(530)
            }
            State.READY -> {
                if (hasBmp) {
                    // 竖屏时整体旋转 90°(官方 VERTICAL_ORIENTATION_ANGEL = 90f)
                    val rotated = isVertical
                    val boxW2 = if (rotated) H.toFloat() else W.toFloat()
                    val boxH2 = if (rotated) W.toFloat() else H.toFloat()
                    val availW = screenRect.width()
                    val availH = screenRect.height()
                    val scale = min((availW / boxW2).toInt(), (availH / boxH2).toInt()).coerceAtLeast(1)

                    bmpPaint.alpha = (255 * contentAlpha).toInt().coerceIn(0, 255)

                    canvas.save()
                    if (rotated) {
                        canvas.rotate(90f, screenRect.centerX(), screenRect.centerY())
                    }
                    dstRect.set(
                        (screenRect.centerX() - (W * scale) / 2f).toInt(),
                        (screenRect.centerY() - (H * scale) / 2f).toInt(),
                        (screenRect.centerX() + (W * scale) / 2f).toInt(),
                        (screenRect.centerY() + (H * scale) / 2f).toInt()
                    )
                    canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)

                    // 极淡像素网格(关闭抗锯齿,最近邻)
                    if (scale >= 3) {
                        val l = dstRect.left.toFloat()
                        val t2 = dstRect.top.toFloat()
                        val r2 = dstRect.right.toFloat()
                        val b2 = dstRect.bottom.toFloat()
                        for (x in 1 until W) {
                            val px = l + x * scale.toFloat()
                            canvas.drawLine(px, t2, px, b2, gridPaint)
                        }
                        for (y in 1 until H) {
                            val py = t2 + y * scale.toFloat()
                            canvas.drawLine(l, py, r2, py, gridPaint)
                        }
                    }
                    canvas.restore()
                    bmpPaint.alpha = 255
                } else {
                    val now = System.currentTimeMillis()
                    if (now - lastBlink > 500) {
                        lastBlink = now
                        blinkOn = !blinkOn
                        postInvalidateDelayed(500)
                    }
                    if (blinkOn) drawCenteredText(canvas, "_", Colors.LCD_INK, 22f)
                }
                // 淡入期间持续重绘
                if (System.currentTimeMillis() - fadeStart < fadeDuration) {
                    postInvalidateOnAnimation()
                }
            }
        }
    }

    private fun drawCenteredText(canvas: Canvas, text: String, color: Int, size: Float) {
        textPaint.color = color
        textPaint.textSize = dp(size * 0.85f)
        val fm = textPaint.fontMetrics
        val cy = screenRect.centerY() - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, screenRect.centerX(), cy, textPaint)
    }

    private fun lerpColor(from: Int, to: Int, t: Float): Int {
        val a = (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t).toInt()
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt()
        return Color.argb(a, r, g, b)
    }
}
