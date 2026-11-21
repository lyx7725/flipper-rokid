package com.rokidflipper.phone

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View

/**
 * 全屏"连接设备"页。
 *
 * 顶部 56dp 栏(返回箭头 / 标题 / 重新扫描) → 12dp 下距的分段选择器(Flipper / 显示)。
 * Flipper 栏:扫描区 + 设备列表 + 末尾"忘记此设备"。
 * 显示栏:眼镜设备卡 + 两个开关(镜像 Flipper 画面 / 反相显示)。
 */
class ConnectPageView(
    context: Context,
    private val onBack: () -> Unit,
    private val onRescan: () -> Unit,
    private val onPick: (BluetoothDevice) -> Unit,
    private val onForget: () -> Unit,
    private val onGlassToggle: () -> Unit,
    private val onMirrorChanged: (Boolean) -> Unit,
    private val onInvertChanged: (Boolean) -> Unit
) : View(context) {

    data class DeviceRow(
        val device: BluetoothDevice,
        val name: String,
        val mac: String,
        val rssi: Int,
        val connected: Boolean,
        val bonded: Boolean,
        val busy: Boolean = false
    )

    @Volatile private var rows: List<DeviceRow> = emptyList()
    @Volatile private var scanning = true
    @Volatile private var scanTimedOut = false
    @Volatile private var scanHeightDp = 200f

    // 扫光动画
    private var sweepStart = 0L
    private val sweepPeriodMs = 1600L
    /** 行内扫光(连接中) */
    private var rowSweepStart = 0L
    private val rowSweepPeriodMs = 1200L

    /** 系统状态栏高度,由 RootLayout 注入 */
    var insetTopPx = 0

    private val headerH = 56f
    private val rowH = 64f
    private val listTop = 12f
    private val segH = 40f
    private val forgetH = 52f

    // 分段选择器
    /** 0 = Flipper,1 = 显示 */
    @Volatile private var tab = 0
    private var tabFrom = 0f
    private var tabTo = 0f
    private var tabAnimStart = 0L
    private val tabAnimMs = 180L

    // 显示栏
    @Volatile private var glassStatus = "未连接"
    @Volatile private var glassActive = false      // 已连/连接中 -> 按钮显示"断开"
    @Volatile private var mirrorOn = true
    @Volatile private var invertOn = true
    private var mirrorAnimStart = 0L
    private var invertAnimStart = 0L
    private val knobAnimMs = 150L

    private var touchDownY = 0f
    private var touchDownRow = -1

    private val bgPaint = Paint().apply { isAntiAlias = true }
    private val titlePaint = Paint().apply {
        isAntiAlias = true
        typeface = Theme.condensedBold
    }
    private val actionPaint = Paint().apply {
        isAntiAlias = true
        typeface = Theme.condensed
        textAlign = Paint.Align.RIGHT
    }
    private val hintPaint = Paint().apply {
        isAntiAlias = true
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }
    private val ringPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeWidth = 0f
    }
    private val sweepPaint = Paint().apply { isAntiAlias = true }
    private val centerDot = Paint().apply { isAntiAlias = true }
    private val namePaint = Paint().apply {
        isAntiAlias = true
        typeface = Theme.condensed
    }
    private val macPaint = Paint().apply {
        isAntiAlias = true
        typeface = Typeface.MONOSPACE
    }
    private val dotPaint = Paint().apply { isAntiAlias = true }
    private val rulePaint = Paint().apply { isAntiAlias = true }
    private val segPaint = Paint().apply { isAntiAlias = true }
    private val segTextPaint = Paint().apply {
        isAntiAlias = true
        typeface = Theme.condensed
        textAlign = Paint.Align.CENTER
    }

    private val arrowPath = Path()

    /** 取某地址在这份列表里的名字 */
    fun nameOf(mac: String): String? = rows.firstOrNull { it.mac == mac }?.name

    fun setRows(list: List<DeviceRow>) {
        rows = list
        if (list.isNotEmpty()) scanHeightDp = 120f
        invalidate()
    }

    fun setScanning(on: Boolean, timedOut: Boolean = false) {
        scanning = on
        scanTimedOut = timedOut
        if (on) {
            scanHeightDp = 200f
            sweepStart = System.currentTimeMillis()
            rowSweepStart = System.currentTimeMillis()
        }
        invalidate()
    }

    fun restartSweep() {
        sweepStart = System.currentTimeMillis()
        rowSweepStart = System.currentTimeMillis()
        invalidate()
    }

    /** 切到指定栏(打开页面时默认 Flipper 栏) */
    fun selectTab(index: Int, animate: Boolean = false) {
        val t = index.coerceIn(0, 1)
        if (t == tab && !animate) return
        tabFrom = currentTabProgress()
        tab = t
        tabTo = t.toFloat()
        tabAnimStart = if (animate) System.currentTimeMillis() else 0L
        invalidate()
    }

    /** 眼镜状态文字 + 按钮语义 */
    fun setGlassStatus(status: String, active: Boolean) {
        glassStatus = status
        glassActive = active
        invalidate()
    }

    fun setSwitches(mirror: Boolean, invert: Boolean) {
        if (mirror != mirrorOn) mirrorAnimStart = System.currentTimeMillis()
        if (invert != invertOn) invertAnimStart = System.currentTimeMillis()
        mirrorOn = mirror
        invertOn = invert
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            MeasureSpec.getSize(widthMeasureSpec),
            MeasureSpec.getSize(heightMeasureSpec)
        )
    }

    private fun headerTop() = insetTopPx.toFloat()
    private fun segTop() = headerTop() + dp(headerH) + dp(12f)
    private fun contentTop() = segTop() + dp(segH) + dp(12f)
    private fun scanTop() = contentTop()
    private fun scanBottom() = scanTop() + dp(scanHeightDp)
    private fun rowsTop() = scanBottom() + dp(listTop)
    private fun forgetTop() = rowsTop() + dp(rowH) * rows.size

    // 显示栏几何
    private fun cardTop() = contentTop()
    private fun cardH() = dp(72f)
    private fun switch1Top() = cardTop() + cardH() + dp(24f)
    private fun switch2Top() = switch1Top() + dp(56f)

    override fun onDraw(canvas: Canvas) {
        val c = Theme.colors
        canvas.drawColor(c.ground)

        // 顶部栏(在系统状态栏之下)
        drawBackArrow(canvas, c)
        titlePaint.color = c.text
        titlePaint.textSize = dp(18f)
        val tfm = titlePaint.fontMetrics
        canvas.drawText(
            "连接设备",
            dp(56f),
            headerTop() + dp(headerH) / 2f - (tfm.ascent + tfm.descent) / 2f,
            titlePaint
        )
        // 扫描进行中不显示"重新扫描",只有超时后才出现
        if (scanTimedOut && tab == 0) {
            actionPaint.color = c.orangeText
            actionPaint.textSize = dp(14f)
            val afm = actionPaint.fontMetrics
            canvas.drawText(
                "重新扫描",
                width - dp(16f),
                headerTop() + dp(headerH) / 2f - (afm.ascent + afm.descent) / 2f,
                actionPaint
            )
        }

        // 分段选择器
        drawSegments(canvas, c)

        if (tab == 0) {
            drawFlipperPane(canvas, c)
        } else {
            drawDisplayPane(canvas, c)
        }
    }

    // 分段选择器

    private fun currentTabProgress(): Float {
        if (tabAnimStart == 0L) return tab.toFloat()
        val t = ((System.currentTimeMillis() - tabAnimStart) / tabAnimMs.toFloat()).coerceIn(0f, 1f)
        return tabFrom + (tabTo - tabFrom) * t
    }

    private fun drawSegments(canvas: Canvas, c: Colors) {
        val left = dp(16f)
        val right = width - dp(16f)
        val top = segTop()
        val bottom = top + dp(segH)
        val r = dp(10f)
        val track = RectF(left, top, right, bottom)

        // 轨道:1dp 描边 + 透明底
        segPaint.color = c.ground
        segPaint.style = Paint.Style.FILL
        canvas.drawRoundRect(track, r, r, segPaint)
        segPaint.style = Paint.Style.STROKE
        segPaint.strokeWidth = dp(1f)
        segPaint.color = c.stroke
        canvas.drawRoundRect(track, r, r, segPaint)

        // 选中块(180ms 滑动)
        val prog = currentTabProgress()
        val inset = dp(2f)
        val half = (track.width() - inset * 2) / 2f
        val blockLeft = track.left + inset + half * prog
        val block = RectF(blockLeft, track.top + inset, blockLeft + half, track.bottom - inset)
        val selFill = if (c.ground == Colors.DARK.ground) 0xFF262624.toInt() else 0xFFFFFFFF.toInt()
        segPaint.style = Paint.Style.FILL
        segPaint.color = selFill
        canvas.drawRoundRect(block, dp(8f), dp(8f), segPaint)

        // 文字
        segTextPaint.textSize = dp(14f)
        val fm = segTextPaint.fontMetrics
        val ty = (track.top + track.bottom) / 2f - (fm.ascent + fm.descent) / 2f
        val labels = arrayOf("Flipper", "显示")
        for (i in 0..1) {
            val cx = track.left + inset + half * (i + 0.5f)
            segTextPaint.color = if (i == tab) c.text else c.text2
            canvas.drawText(labels[i], cx, ty, segTextPaint)
        }

        if (tabAnimStart != 0L && prog != tabTo) postInvalidateOnAnimation()
        else if (tabAnimStart != 0L) tabAnimStart = 0L
    }

    // Flipper 栏

    private fun drawFlipperPane(canvas: Canvas, c: Colors) {
        drawScanArea(canvas, c)

        var y = rowsTop()
        val listRight = width - dp(16f)
        for (i in rows.indices) {
            val row = rows[i]
            if (y > height) break
            drawRow(canvas, c, row, y, listRight)
            y += dp(rowH)
            if (i < rows.size - 1) {
                rulePaint.color = c.stroke
                canvas.drawRect(dp(16f), y - dp(0.5f), listRight, y + dp(0.5f), rulePaint)
            }
        }

        // 列表末尾:忘记此设备(红色文字按钮)
        val ft = forgetTop()
        if (ft < height) {
            rulePaint.color = c.stroke
            canvas.drawRect(dp(16f), ft - dp(0.5f), listRight, ft + dp(0.5f), rulePaint)
            val fp = Paint().apply {
                isAntiAlias = true
                typeface = Theme.condensed
                textSize = dp(16f)
                color = c.red
            }
            val ffm = fp.fontMetrics
            canvas.drawText(
                "忘记此设备",
                dp(16f),
                ft + dp(forgetH) / 2f - (ffm.ascent + ffm.descent) / 2f,
                fp
            )
        }

        // 扫光动画持续:只要在扫描就每帧重绘
        if (scanning) {
            postInvalidateOnAnimation()
        } else if (rows.any { it.busy }) {
            postInvalidateDelayed(16)
        }
    }

    // 显示栏

    private fun drawDisplayPane(canvas: Canvas, c: Colors) {
        drawGlassCard(canvas, c)

        drawSwitchRow(canvas, c, top = switch1Top(), title = "镜像", on = mirrorOn, animStart = mirrorAnimStart)
        drawSwitchRow(canvas, c, top = switch2Top(), title = "反相", on = invertOn, animStart = invertAnimStart)
    }

    private fun drawGlassCard(canvas: Canvas, c: Colors) {
        val left = dp(16f)
        val right = width - dp(16f)
        val top = cardTop()
        val bottom = top + cardH()
        val r = dp(12f)

        bgPaint.color = c.panel
        bgPaint.style = Paint.Style.FILL
        canvas.drawRoundRect(RectF(left, top, right, bottom), r, r, bgPaint)
        bgPaint.style = Paint.Style.STROKE
        bgPaint.strokeWidth = dp(1f)
        bgPaint.color = c.stroke
        canvas.drawRoundRect(RectF(left, top, right, bottom), r, r, bgPaint)

        // 左侧文字(卡片只有文字,不放图标)
        val textX = left + dp(16f)

        // 右侧按钮(32dp 高橙色描边胶囊)
        val btnW = dp(60f)
        val btnH = dp(32f)
        val btn = RectF(right - dp(16f) - btnW, top + (cardH() - btnH) / 2f, right - dp(16f), top + (cardH() + btnH) / 2f)
        val btnPaint = Paint().apply {
            isAntiAlias = true
            style = Paint.Style.STROKE
            strokeWidth = dp(1f)
            color = c.orange
        }
        canvas.drawRoundRect(btn, btnH / 2f, btnH / 2f, btnPaint)
        val btnText = Paint().apply {
            isAntiAlias = true
            typeface = Theme.condensed
            textSize = dp(13f)
            textAlign = Paint.Align.CENTER
            color = c.orange
        }
        val bfm = btnText.fontMetrics
        canvas.drawText(
            if (glassActive) "断开" else "连接",
            btn.centerX(),
            btn.centerY() - (bfm.ascent + bfm.descent) / 2f,
            btnText
        )

        // 中间:标题 + 状态
        val titleP = Paint().apply {
            isAntiAlias = true
            typeface = Theme.condensed
            textSize = dp(17f)
            color = c.text
        }
        val tfm = titleP.fontMetrics
        canvas.drawText(
            "Rokid Glasses",
            textX,
            top + cardH() / 2f - dp(4f) - (tfm.ascent + tfm.descent) / 2f,
            titleP
        )
        val stP = Paint().apply {
            isAntiAlias = true
            typeface = Typeface.MONOSPACE
            textSize = dp(12f)
            color = c.text2
        }
        val sfm = stP.fontMetrics
        var status = glassStatus
        val maxW = btn.left - dp(12f) - textX
        while (status.isNotEmpty() && stP.measureText(status) > maxW) {
            status = status.dropLast(2) + "…"
        }
        canvas.drawText(
            status,
            textX,
            top + cardH() / 2f + dp(14f) - (sfm.ascent + sfm.descent) / 2f,
            stP
        )
    }

    private fun drawSwitchRow(
        canvas: Canvas,
        c: Colors,
        top: Float,
        title: String,
        on: Boolean,
        animStart: Long
    ) {
        val cy = top + dp(56f) / 2f
        val titleP = Paint().apply {
            isAntiAlias = true
            typeface = Theme.condensed
            textSize = dp(16f)
            color = c.text
        }
        val tfm = titleP.fontMetrics
        canvas.drawText(title, dp(16f), cy - (tfm.ascent + tfm.descent) / 2f, titleP)

        drawSwitch(canvas, c, width - dp(16f) - dp(44f), cy, on, animStart)
    }

    /** 自绘开关:轨道 44×26dp,滑块 20dp */
    private fun drawSwitch(
        canvas: Canvas,
        c: Colors,
        left: Float,
        cy: Float,
        on: Boolean,
        animStart: Long
    ) {
        val trackW = dp(44f)
        val trackH = dp(26f)
        val track = RectF(left, cy - trackH / 2f, left + trackW, cy + trackH / 2f)

        var prog = if (on) 1f else 0f
        if (animStart != 0L) {
            val t = ((System.currentTimeMillis() - animStart) / knobAnimMs.toFloat()).coerceIn(0f, 1f)
            val from = if (on) 0f else 1f
            prog = from + (1f - 2f * from) * t
            if (t < 1f) postInvalidateOnAnimation()
        }

        val p = Paint().apply { isAntiAlias = true }
        if (prog >= 0.999f) {
            p.style = Paint.Style.FILL
            p.color = 0xFFFF8C29.toInt()
            canvas.drawRoundRect(track, trackH / 2f, trackH / 2f, p)
        } else if (prog <= 0.001f) {
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1f)
            p.color = c.stroke
            canvas.drawRoundRect(track, trackH / 2f, trackH / 2f, p)
        } else {
            // 过渡中:描边灰逐渐过渡到橙色填充
            p.style = Paint.Style.FILL
            p.color = android.graphics.Color.argb(
                (255 * prog).toInt(), 0xFF, 0x8C, 0x29
            )
            canvas.drawRoundRect(track, trackH / 2f, trackH / 2f, p)
        }

        val knobR = dp(10f)
        val travel = trackW - dp(3f) * 2 - knobR * 2
        val kx = track.left + dp(3f) + knobR + travel * prog
        val kp = Paint().apply {
            isAntiAlias = true
            color = if (prog > 0.5f) Color.WHITE else c.text2
        }
        canvas.drawCircle(kx, cy, knobR, kp)
    }

    private fun drawBackArrow(canvas: Canvas, c: Colors) {
        val cx = dp(16f) + dp(12f)
        val cy = headerTop() + dp(headerH) / 2f
        val s = dp(9f)
        arrowPath.reset()
        arrowPath.moveTo(cx + s * 0.5f, cy - s)
        arrowPath.lineTo(cx - s * 0.5f, cy)
        arrowPath.lineTo(cx + s * 0.5f, cy + s)
        val p = Paint().apply {
            isAntiAlias = true
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = c.text
        }
        canvas.drawPath(arrowPath, p)
    }

    private fun drawScanArea(canvas: Canvas, c: Colors) {
        val cx = width / 2f
        val cy = (scanTop() + scanBottom()) / 2f
        val rMax = minOf(dp(scanHeightDp) / 2f - dp(8f), (width - dp(64f)) / 2f)
        if (rMax <= 0) return

        // 三圈同心圆
        ringPaint.color = c.stroke
        ringPaint.style = Paint.Style.STROKE
        ringPaint.strokeWidth = dp(1f)
        for (i in 1..3) {
            canvas.drawCircle(cx, cy, rMax * (i / 3f), ringPaint)
        }

        // 60° 扇形扫光,周期 1.6s
        if (scanning) {
            val t = ((System.currentTimeMillis() - sweepStart) % sweepPeriodMs) / sweepPeriodMs.toFloat()
            val headDeg = t * 360f - 90f   // 从 12 点方向开始

            val radius = rMax
            val base = c.orange
            val br = android.graphics.Color.red(base)
            val bg = android.graphics.Color.green(base)
            val bb = android.graphics.Color.blue(base)

            // 由后向前分 12 层,alpha 从 0 递增到 40%
            val layers = 12
            val sweep = 60f
            val segPaint2 = Paint().apply { isAntiAlias = true; style = Paint.Style.FILL }
            val clipPath = Path().apply { addCircle(cx, cy, radius, Path.Direction.CW) }
            for (i in 0 until layers) {
                val frac = i.toFloat() / (layers - 1)
                val a = (102 * frac).toInt()
                if (a <= 0) continue
                val segStart = headDeg - sweep * (1f - i.toFloat() / layers)
                val segSweep = sweep / layers + 0.6f
                segPaint2.color = android.graphics.Color.argb(a, br, bg, bb)
                val path = Path().apply {
                    moveTo(cx, cy)
                    val oval = RectF(cx - radius, cy - radius, cx + radius, cy + radius)
                    arcTo(oval, segStart, segSweep, true)
                    close()
                }
                canvas.save()
                canvas.clipPath(clipPath)
                canvas.drawPath(path, segPaint2)
                canvas.restore()
            }

            // 前沿线
            val headRad = Math.toRadians(headDeg.toDouble())
            sweepPaint.color = base
            sweepPaint.style = Paint.Style.STROKE
            sweepPaint.strokeWidth = dp(1.5f)
            sweepPaint.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(
                cx, cy,
                cx + (radius * kotlin.math.cos(headRad)).toFloat(),
                cy + (radius * kotlin.math.sin(headRad)).toFloat(),
                sweepPaint
            )
        }

        // 中心 10dp 橙色点
        centerDot.color = c.orange
        canvas.drawCircle(cx, cy, dp(5f), centerDot)

        // 状态文案
        hintPaint.color = c.text2
        hintPaint.textSize = dp(12f)
        val hfm = hintPaint.fontMetrics
        val text = when {
            scanning && !scanTimedOut -> "正在查找附近的 Flipper…"
            scanTimedOut && rows.isEmpty() ->
                "没有发现设备。确认 Flipper 蓝牙已打开，且没有被其他手机占用。"
            else -> ""
        }
        if (text.isNotEmpty()) {
            val maxW = width - dp(48f)
            var line = ""
            var ty = scanBottom() + dp(18f) - (hfm.ascent + hfm.descent) / 2f
            for (ch in text) {
                val test = line + ch
                if (hintPaint.measureText(test) > maxW && line.isNotEmpty()) {
                    canvas.drawText(line, cx, ty, hintPaint)
                    line = ch.toString()
                    ty += dp(16f)
                } else {
                    line = test
                }
            }
            if (line.isNotEmpty()) canvas.drawText(line, cx, ty, hintPaint)
        }
    }

    private fun drawRow(canvas: Canvas, c: Colors, row: DeviceRow, top: Float, listRight: Float) {
        val cy = top + dp(rowH) / 2f
        var x = dp(16f)

        // 左侧 8dp 状态点
        dotPaint.color = when {
            row.connected -> c.green
            row.busy -> c.orange
            row.bonded -> c.text2
            else -> c.dotOff
        }
        canvas.drawCircle(x + dp(4f), cy, dp(4f), dotPaint)
        x += dp(8f) + dp(12f)

        // 右侧区域宽度(信号四格 + 状态胶囊)
        val pillText = when {
            row.connected -> "已连接"
            row.bonded -> "已配对"
            else -> ""
        }
        val pillW = if (pillText.isEmpty()) 0f else dp(52f)
        val rightW = pillW
        val textRight = listRight - rightW - dp(8f)

        // 主行:设备名(单行省略)
        namePaint.color = c.text
        namePaint.textSize = dp(17f)
        val nfm = namePaint.fontMetrics
        val nameY = cy - dp(8f) - (nfm.ascent + nfm.descent) / 2f + dp(4f)
        val availW = textRight - x
        var name = row.name
        if (namePaint.measureText(name) > availW) {
            while (name.isNotEmpty() && namePaint.measureText("$name…") > availW) {
                name = name.dropLast(1)
            }
            name = "$name…"
        }
        canvas.drawText(name, x, nameY, namePaint)

        // 次行:MAC
        macPaint.color = c.text2
        macPaint.textSize = dp(11f)
        val mfm = macPaint.fontMetrics
        canvas.drawText(name.let { row.mac }, x, cy + dp(8f) - (mfm.ascent + mfm.descent) / 2f + dp(2f), macPaint)

        // 右侧:状态胶囊
        val sx = listRight - rightW

        // 状态胶囊
        if (pillText.isNotEmpty()) {
            val ph = dp(20f)
            val r = RectF(sx, cy - ph / 2f, sx + pillW, cy + ph / 2f)
            val stroke = Paint().apply {
                isAntiAlias = true
                style = Paint.Style.STROKE
                strokeWidth = dp(1f)
                color = if (row.connected) c.green else c.stroke
            }
            canvas.drawRoundRect(r, ph / 2f, ph / 2f, stroke)
            val pt = Paint().apply {
                isAntiAlias = true
                typeface = Theme.condensed
                textSize = dp(11f)
                textAlign = Paint.Align.CENTER
                color = if (row.connected) c.green else c.text2
            }
            val pfm = pt.fontMetrics
            canvas.drawText(pillText, r.centerX(), cy - (pfm.ascent + pfm.descent) / 2f, pt)
        }

        // 行内扫光(连接中)
        if (row.busy) {
            val t = ((System.currentTimeMillis() - rowSweepStart) % rowSweepPeriodMs) / rowSweepPeriodMs.toFloat()
            val bandW = width * 0.35f
            val left = -bandW + (width + bandW) * t
            val band = Paint().apply {
                isAntiAlias = true
                val base = c.orange
                shader = android.graphics.LinearGradient(
                    left, 0f, left + bandW, 0f,
                    intArrayOf(
                        Color.TRANSPARENT,
                        Color.argb(38, Color.red(base), Color.green(base), Color.blue(base)),
                        Color.TRANSPARENT
                    ),
                    null, android.graphics.Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(dp(16f), top, listRight, top + dp(rowH), band)
        }
    }

    // 触控

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownY = event.y
                touchDownRow = rowAt(event.y)
                return true
            }
            MotionEvent.ACTION_UP -> {
                // 返回箭头:左侧 48dp 热区
                if (event.y in headerTop()..(headerTop() + dp(headerH)) && event.x < dp(56f)) {
                    Haptics.tap()
                    onBack()
                    return true
                }
                // 重新扫描:只有超时后它才显示,才可点
                if (tab == 0 && scanTimedOut &&
                    event.y in headerTop()..(headerTop() + dp(headerH)) &&
                    event.x > width - dp(100f)
                ) {
                    Haptics.tap()
                    onRescan()
                    return true
                }
                // 分段选择器
                if (event.y in segTop()..(segTop() + dp(segH))) {
                    Haptics.tap()
                    selectTab(if (event.x < width / 2f) 0 else 1, animate = true)
                    return true
                }
                if (tab == 0) {
                    // 忘记此设备
                    if (event.y in forgetTop()..(forgetTop() + dp(forgetH))) {
                        Haptics.tap()
                        onForget()
                        return true
                    }
                    // 设备行
                    if (kotlin.math.abs(event.y - touchDownY) < dp(12f)) {
                        val idx = rowAt(event.y)
                        if (idx >= 0 && idx == touchDownRow && idx < rows.size) {
                            Haptics.tap()
                            onPick(rows[idx].device)
                        }
                    }
                    touchDownRow = -1
                    return true
                }
                // 显示栏
                val cardTopPx = cardTop()
                if (event.y in cardTopPx..(cardTopPx + cardH()) && event.x > width - dp(16f) - dp(76f)) {
                    Haptics.tap()
                    onGlassToggle()
                    return true
                }
                if (event.y in switch1Top()..(switch1Top() + dp(56f))) {
                    Haptics.tap()
                    onMirrorChanged(!mirrorOn)
                    return true
                }
                if (event.y in switch2Top()..(switch2Top() + dp(56f))) {
                    Haptics.tap()
                    onInvertChanged(!invertOn)
                    return true
                }
                return true
            }
        }
        return true
    }

    private fun rowAt(y: Float): Int {
        val top = rowsTop()
        if (y < top) return -1
        val idx = ((y - top) / dp(rowH)).toInt()
        return if (idx in rows.indices) idx else -1
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
