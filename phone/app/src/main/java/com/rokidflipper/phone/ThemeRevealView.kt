package com.rokidflipper.phone

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * 主题切换的圆形扩散遮罩。
 * 从被点击的菜单行中心为圆心,新主题的底色以圆形向外扩散盖过旧主题,840ms 减速。
 *
 * 做法:这个 View 铺满全屏、不拦截触摸;动画期间用旧主题色铺满,
 * 再挖掉一个不断增大的圆形(新主题色),露出下面已经切换好的界面。
 */
class ThemeRevealView(context: Context) : View(context) {

    private val oldColorPaint = Paint().apply { isAntiAlias = true }
    private val path = Path()
    private var radius = 0f
    private var centerX = 0f
    private var centerY = 0f
    private var maxRadius = 0f
    private var running = false
    private var anim: ValueAnimator? = null

    /** 动画进度过半时回调一次(用来翻系统栏图标) */
    var onHalfway: (() -> Unit)? = null
    private var halfFired = false

    var onFinished: (() -> Unit)? = null

    /** 若上一次扩散还没播完,立即收尾,避免残留旧色盖住新界面 */
    fun cancel() {
        anim?.cancel()
        anim = null
        running = false
        radius = 0f
        halfFired = false
        visibility = GONE
        invalidate()
    }

    fun start(cx: Float, cy: Float, oldColor: Int, w: Int, h: Int) {
        cancel()
        centerX = cx
        centerY = cy
        oldColorPaint.color = oldColor
        // 覆盖到最远角
        val dx = maxOf(cx, w - cx)
        val dy = maxOf(cy, h - cy)
        maxRadius = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
        radius = 0f
        running = true
        visibility = VISIBLE

        // 840ms = 原来 420ms 的 0.5 倍速度
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = 840
        a.interpolator = DecelerateInterpolator()
        a.addUpdateListener {
            val t = it.animatedValue as Float
            radius = maxRadius * t
            if (!halfFired && t >= 0.5f) {
                halfFired = true
                onHalfway?.invoke()
            }
            invalidate()
        }
        a.addListener(object : android.animation.AnimatorListenerAdapter() {
            private var t0 = 0L
            override fun onAnimationStart(animation: android.animation.Animator) {
                t0 = System.nanoTime()
                android.util.Log.d(
                    "FlipperTest",
                    "THEME-REVEAL start dur=${a.duration}ms old=%08X".format(oldColor)
                )
                SessionLog.line("主题扩散开始 时长=${a.duration}ms 旧色=%08X".format(oldColor))
            }

            override fun onAnimationEnd(animation: android.animation.Animator) {
                if (anim !== animation) return
                anim = null
                running = false
                visibility = GONE
                val elapsed = (System.nanoTime() - t0) / 1_000_000
                android.util.Log.d(
                    "FlipperTest",
                    "THEME-REVEAL end dur=${a.duration}ms measured=${elapsed}ms"
                )
                SessionLog.line("主题扩散结束 设定=${a.duration}ms 实测=${elapsed}ms")
                onFinished?.invoke()
            }
        })
        anim = a
        a.start()
    }

    override fun onDraw(canvas: Canvas) {
        if (!running) return
        // 旧主题色铺满,中间挖出半径 radius 的圆(露出下面已切换的新主题界面)
        path.reset()
        path.fillType = Path.FillType.EVEN_ODD
        path.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
        path.addCircle(centerX, centerY, radius, Path.Direction.CW)
        canvas.drawPath(path, oldColorPaint)
    }
}
