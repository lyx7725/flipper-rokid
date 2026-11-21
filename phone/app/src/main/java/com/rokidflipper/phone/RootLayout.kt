package com.rokidflipper.phone

import android.content.Context
import android.view.View
import android.view.ViewGroup

/**
 * 三段式固定布局:
 *   顶部 状态条 56dp (在 insetTop 之下)
 *   中间 LCD    (状态条下沿+16dp ~ 十字键圆环上沿-24dp, 区域内按整数倍取最大)
 *   底部 控制区 (十字键 248dp + 24dp 留白, 贴底)
 *
 * 十字键和 BACK 的位置只依赖屏幕底部,横竖屏完全一致。
 */
class RootLayout(context: Context) : ViewGroup(context) {

    companion object {
        const val STATUS_BAR_DP = 56
        const val BOTTOM_GAP_DP = 56          // 控制区底边距至少 56dp
        const val BOTTOM_GAP_EXTRA_DP = 24    // 导航栏更高时 导航栏高度 + 24dp
        const val LCD_TOP_GAP_DP = 16
        const val LCD_TO_DPAD_GAP_DP = 24
    }

    lateinit var statusBar: StatusBarView
    lateinit var lcd: LcdView
    lateinit var dpad: DpadView
    lateinit var errorText: ErrorText
    lateinit var diag: DiagOverlay
    lateinit var connectPage: ConnectPageView
    lateinit var menu: MenuPanelView
    lateinit var scrim: View
    lateinit var connectHint: ConnectHintView
    lateinit var themeReveal: ThemeRevealView

    var insetTop = 0
    var insetBottom = 0

    init {
        // 不裁切子视图(圆环/BACK 描边在边缘,避免被切平)
        clipChildren = false
        clipToPadding = false
    }

    private var diagHeight = 0

    var connectPageVisible = false
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                connectPage.visibility = View.VISIBLE
                connectPage.translationX = width.toFloat()
                connectPage.animate().translationX(0f).setDuration(220).start()
            } else {
                connectPage.animate().translationX(width.toFloat())
                    .setDuration(220)
                    .withEndAction { connectPage.visibility = View.GONE }
                    .start()
            }
        }

    var menuVisible = false
        set(value) {
            if (field == value) return
            field = value
            menu.visibility = if (value) View.VISIBLE else View.GONE
            scrim.visibility = if (value) View.VISIBLE else View.GONE
            if (value) {
                menu.alpha = 0f
                menu.animate().alpha(1f).setDuration(120).start()
            }
            requestLayout()
        }

    fun invalidateAll() {
        for (i in 0 until childCount) getChildAt(i).invalidate()
        invalidate()
    }

    private fun statusBarH() = dpi(STATUS_BAR_DP)
    private fun dpadH() = dpi(DpadView.CONTENT_HEIGHT_DP.toInt())

    /**
     * 控制区底边距:
     *   max(56dp, 导航栏高度 + 24dp)
     * 导航栏高度 = 系统给的 insetBottom(手势条/三键导航);
     * 若 insetBottom 为 0(未拿到),退回 56dp。
     */
    private fun bottomGap(): Int {
        val fromNav = if (insetBottom > 0) insetBottom + dpi(BOTTOM_GAP_EXTRA_DP) else 0
        return maxOf(dpi(BOTTOM_GAP_DP), fromNav)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)

        val pad = dpi(16)

        statusBar.measure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(statusBarH(), MeasureSpec.EXACTLY)
        )

        // 底部控制区
        // 全屏宽:十字键自身居中,BACK 相对屏幕右边定位
        dpad.measure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(dpadH(), MeasureSpec.EXACTLY)
        )

        // 中间 LCD 可用区域
        val regionTop = insetTop + statusBarH() + dpi(LCD_TOP_GAP_DP)
        val regionBottom = h - bottomGap() - dpadH() - dpi(LCD_TO_DPAD_GAP_DP)
        val regionH = (regionBottom - regionTop).coerceAtLeast(dpi(40))
        val regionW = w - pad * 2

        // 横(2:1)和竖(1:2)两种占位各算一遍,槽位取并集,旋转时布局不跳
        val hSize = fitLcd(regionW, regionH, vertical = false)
        val vSize = fitLcd(regionW, regionH, vertical = true)
        val slotW = maxOf(hSize.first, vSize.first)
        val slotH = maxOf(hSize.second, vSize.second)

        lcd.setFootprints(hSize.first, hSize.second, vSize.first, vSize.second)
        lcd.measure(
            MeasureSpec.makeMeasureSpec(slotW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(slotH, MeasureSpec.EXACTLY)
        )

        errorText.measure(
            MeasureSpec.makeMeasureSpec(w - pad * 2, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(dpi(20), MeasureSpec.EXACTLY)
        )
        connectHint.measure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(dpi(20), MeasureSpec.EXACTLY)
        )
        diagHeight = h / 2
        diag.measure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(diagHeight, MeasureSpec.EXACTLY)
        )

        connectPage.measure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
        )

        // 面板固定高 = 4*52 + 3*1
        menu.measure(
            MeasureSpec.makeMeasureSpec(dpi(232), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(dpi(52 * MenuPanelView.ROWS) + dpi(MenuPanelView.ROWS - 1), MeasureSpec.EXACTLY)
        )

        scrim.measure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
        )
        themeReveal.measure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        val pad = dpi(16)

        statusBar.layout(0, insetTop, w, insetTop + statusBarH())

        // 控制区:底边距 max(56dp, 导航栏+24dp)
        val dH = dpadH()
        val dpadTop = h - bottomGap() - dH
        dpad.layout(0, dpadTop, w, dpadTop + dH)

        // LCD 在中间区域垂直居中
        val regionTop = insetTop + statusBarH() + dpi(LCD_TOP_GAP_DP)
        val regionBottom = dpadTop - dpi(LCD_TO_DPAD_GAP_DP)
        val regionH = (regionBottom - regionTop).coerceAtLeast(0)
        val lx = (w - lcd.measuredWidth) / 2
        val ly = regionTop + (regionH - lcd.measuredHeight) / 2
        lcd.layout(lx, ly, lx + lcd.measuredWidth, ly + lcd.measuredHeight)

        // 提示行:LCD 正下方 16dp,水平居中;不许压到十字键圆环
        val hintTopRaw = ly + lcd.measuredHeight + dpi(16)
        // 圆环顶 = dpadTop + RING_TOP_DP;提示行必须在它之上
        val ringTop = dpadTop + dpi(DpadView.RING_TOP_DP.toInt())
        val hintTop = hintTopRaw.coerceAtMost(ringTop - connectHint.measuredHeight)
        connectHint.layout(0, hintTop, w, hintTop + connectHint.measuredHeight)

        val errTop = hintTop + connectHint.measuredHeight
        errorText.layout(pad, errTop, pad + errorText.measuredWidth, errTop + errorText.measuredHeight)

        // 诊断浮层
        val diagTop = insetTop + statusBarH()
        diag.layout(0, diagTop, w, diagTop + diagHeight)
        diag.visibility = if (diag.expanded) View.VISIBLE else View.GONE

        // 菜单:锚定在菜单图标下方 8dp,右边距 16dp
        val mw = menu.measuredWidth
        val mh = menu.measuredHeight
        // 固定贴在菜单图标下方 8dp;允许压在 LCD 上(不做避让)
        val menuTop = insetTop + statusBarH() + dpi(8)
        menu.layout(w - dpi(16) - mw, menuTop, w - dpi(16), menuTop + mh)

        scrim.layout(0, 0, w, h)

        themeReveal.layout(0, 0, w, h)
        connectPage.layout(0, 0, w, h)
    }

    /**
     * 在 regionW x regionH 里按整数倍放 LCD。
     * vertical=false -> 模块 2:1(宽:高);vertical=true -> 1:2。
     */
    private fun fitLcd(regionW: Int, regionH: Int, vertical: Boolean): Pair<Int, Int> {
        val baseW = if (vertical) 64f else 128f
        val baseH = if (vertical) 128f else 64f
        val scale = minOf(
            (regionW / baseW).toInt(),
            (regionH / baseH).toInt()
        ).coerceAtLeast(1)
        return Pair((baseW * scale).toInt(), (baseH * scale).toInt())
    }

    /** 旋转动画用:某个方向下模块的目标尺寸(未旋转本地坐标,始终 2:1)*/
    fun lcdTargetSize(vertical: Boolean): Pair<Int, Int> = lcd.footprintOf(vertical)

    /** 立即同步重新量+布局,拿到最新的 footprint 后再起动画 */
    fun requestLayoutNow() {
        measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
        )
        layout(left, top, right, bottom)
    }

    /** 旋转期间为 true,让 LCD 用固定槽位居中,不跟随目标尺寸变化 */
    @Volatile var lcdRotating = false
    fun statusBarHeightPx() = insetTop + statusBarH()

    private fun dpi(v: Int): Int =
        (v * resources.displayMetrics.density + 0.5f).toInt()
}
