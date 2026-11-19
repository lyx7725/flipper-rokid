package com.rokidflipper.glass

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View

/**
 * 眼镜端画面:纯黑底 + 3 倍放大的 Flipper 画面。
 *
 * micro-OLED 有烧屏风险,所以屏幕上**不放任何常驻元素**:
 * 状态文字只在状态变化时短暂出现(约 1.6s 淡出),并且每次换一个横向位置,
 * 不会长时间压在同一批像素上。没有画面时整块屏幕就是黑的。
 *
 * 像素位序与 Flipper 固件一致:
 *   index = (y / 8) * 128 + x
 *   bit   = (bytes[index] shr (y and 7)) and 1
 *
 * orientation 与手机端 LcdView 同一套规则:
 *   0 = 横屏不翻转, 1 = 横屏整体翻转, 2 = 竖屏不翻转, 3 = 竖屏整体翻转
 * 竖屏(>=2)额外顺时针转 90°,显示为 192x384。
 */
class FlipperSurfaceView(context: Context) : View(context) {

    companion object {
        /** 一帧 128x64 单色画面 = 1024 字节 */
        const val FRAME_BYTES = 1024

        private const val FW = 128
        private const val FH = 64

        /** 放大倍数:128x64 -> 384x192(竖屏 192x384) */
        private const val SCALE = 3

        /** 安全边距 */
        const val SAFE_MARGIN = 24f

        /** 超过这个时间没有新帧就提示"画面中断" */
        const val NO_FRAME_TIMEOUT_MS = 5_000L

        /** 提示文字:总时长与保持段(之后淡出) */
        private const val OVERLAY_MS = 1600L
        private const val OVERLAY_HOLD_MS = 700L
    }

    private val pixels = IntArray(FW * FH)
    private val bitmap = Bitmap.createBitmap(FW, FH, Bitmap.Config.ARGB_8888)

    /** 关掉抗锯齿和滤波,3 倍放大的点是硬边的 */
    private val bitmapPaint = Paint().apply {
        isAntiAlias = false
        isFilterBitmap = false
        isDither = false
    }

    /** 瞬时提示文字:不常驻,淡出后完全消失 */
    private val overlayPaint = Paint().apply {
        color = Color.rgb(120, 120, 120)
        textSize = 15f
        textAlign = Paint.Align.CENTER
        isAntiAlias = true
    }

    private val dst = RectF()

    @Volatile private var hasFrame = false

    @Volatile private var lastFrameAt = 0L

    @Volatile private var orientation = 0

    /** 反相显示:开 = 画面区域整块点亮、墨点位暗;关 = 墨点亮、背景黑 */
    @Volatile private var invert = true

    /** 当前滑动轴:true 纵向,false 横向 */
    @Volatile private var axisVertical = true

    /** 镜像开关:关掉后清屏,不再显示 Flipper 的最后一帧 */
    @Volatile private var mirrorOn = true

    /** 最近一帧原始位数据,反相切换时用它立刻重画 */
    private var rawFrame: ByteArray? = null

    // 瞬时提示
    private var overlayText = ""
    private var overlayStart = 0L
    private var overlaySlot = 0
    private var shownState = ""

    /** 镜像开关:关 = 立刻清成黑屏,后续帧也不画 */
    fun setMirror(on: Boolean) {
        mirrorOn = on
        if (!on) clearFrame()
    }

    /** 清掉当前画面(不留最后一帧) */
    fun clearFrame() {
        rawFrame = null
        hasFrame = false
        shownState = ""
        overlayText = ""
        postInvalidateOnAnimation()
    }

    /** 设置反相(由手机下发,本地也有保存) */
    fun setInvert(on: Boolean) {
        if (invert == on) return
        invert = on
        rawFrame?.let { decodeInto(it, orientation) }
        postInvalidateOnAnimation()
    }

    fun setAxis(vertical: Boolean) {
        if (axisVertical == vertical) return
        axisVertical = vertical
        showOverlay(if (vertical) "纵向" else "横向")
    }

    /** CXR 链路状态:只在变化时闪一下 */
    fun setLinkConnected(connected: Boolean) {
        showOverlay(if (connected) "已连接" else "连接断开")
    }

    /** 收到一帧(1024 字节)画面 */
    fun setFrame(bytes: ByteArray, orientation: Int) {
        if (!mirrorOn) return
        if (bytes.size < FRAME_BYTES) return
        rawFrame = bytes.copyOf()
        this.orientation = orientation
        decodeInto(bytes, orientation)
        hasFrame = true
        lastFrameAt = SystemClock.uptimeMillis()
        if (shownState != "已连接") {
            shownState = "已连接"
            showOverlay("已连接")
        }
        postInvalidateOnAnimation()
    }

    /** 每秒调一次:超时只提示一次,不常驻 */
    fun refreshStatus() {
        if (!hasFrame) return
        val timeout = SystemClock.uptimeMillis() - lastFrameAt > NO_FRAME_TIMEOUT_MS
        if (timeout && shownState != "画面中断") {
            shownState = "画面中断"
            showOverlay("画面中断")
        } else if (!timeout && shownState == "画面中断") {
            shownState = "已连接"
        }
        // 状态没变就不重绘,避免无意义的整屏刷新
    }

    private fun showOverlay(text: String) {
        overlayText = text
        overlayStart = SystemClock.uptimeMillis()
        // 每次换一个位置,避免同一批像素被反复点亮
        overlaySlot = (overlaySlot + 1) % 4
        postInvalidateOnAnimation()
    }

    private fun decodeInto(bytes: ByteArray, orientation: Int) {
        val flip = orientation == 1 || orientation == 3
        val inv = invert
        for (y in 0 until FH) {
            val rowBase = (y / 8) * FW
            val shift = y and 7
            val py = if (flip) FH - 1 - y else y
            for (x in 0 until FW) {
                val b = bytes[rowBase + x].toInt() and 0xFF
                val lit = (b shr shift) and 1 != 0
                val px = if (flip) FW - 1 - x else x
                // 反相:整块点亮、墨点变暗;否则墨点亮、其余黑
                pixels[py * FW + px] = if (lit != inv) Color.WHITE else Color.BLACK
            }
        }
        bitmap.setPixels(pixels, 0, FW, 0, 0, FW, FH)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)

        if (hasFrame) {
            val w = (FW * SCALE).toFloat()
            val h = (FH * SCALE).toFloat()
            val cx = width / 2f
            val cy = height / 2f
            dst.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)

            canvas.save()
            // 竖屏:顺时针转 90°,128x64 的模块看起来就是 192x384
            if (orientation >= 2) canvas.rotate(90f, cx, cy)
            canvas.drawBitmap(bitmap, null, dst, bitmapPaint)
            canvas.restore()
        }

        drawOverlay(canvas)
    }

    /** 状态提示:短暂显示 + 淡出 + 每次换位置,不留下常驻像素 */
    private fun drawOverlay(canvas: Canvas) {
        if (overlayText.isEmpty()) return
        val elapsed = SystemClock.uptimeMillis() - overlayStart
        if (elapsed >= OVERLAY_MS) {
            overlayText = ""
            return
        }
        val alpha = if (elapsed <= OVERLAY_HOLD_MS) 255
        else (255 * (1f - (elapsed - OVERLAY_HOLD_MS) / (OVERLAY_MS - OVERLAY_HOLD_MS).toFloat())).toInt()
        overlayPaint.alpha = alpha.coerceIn(0, 255)
        // 4 个横向位置轮换,纵向固定在安全边距附近
        val frac = when (overlaySlot) {
            0 -> 0.30f
            1 -> 0.70f
            2 -> 0.45f
            else -> 0.55f
        }
        val y = height - SAFE_MARGIN - 4f
        canvas.drawText(overlayText, width * frac, y, overlayPaint)
        postInvalidateOnAnimation()
    }
}
