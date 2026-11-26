package com.rokidflipper.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "FlipperTest"

/** 测试入口:模拟眼镜按键的广播 action */
private const val DEBUG_KEY_ACTION = "com.rokidflipper.DEBUG_KEY"
private const val REQ_ENABLE_BT = 43
private const val KEY_MAC = "flipper_mac"
private const val KEY_NAME = "flipper_name"
/** 所有名字来源都拿不到时的显示 */
private const val UNNAMED_DEVICE = "未命名设备"
private const val KEY_THEME = "theme_mode"
/** 官方 FlipperScannerImpl 的过滤条件 */
private const val MAC_PREFIX = "80:E1:26:"
private const val NAME_PREFIX = "Flipper"
/** 长按重复间隔(固件 InputTypeRepeat 周期) */
private const val REPEAT_INTERVAL_MS = 150L
/** 调试开关，true 时不发 REPEAT */
private const val REPEAT_DISABLED = false

/** 双击退出的时间窗 */
private const val EXIT_INTERVAL_MS = 2000L

/** 失败后重试前的等待 */
private const val RETRY_DELAY_MS = 800L
/** 最多尝试轮数 */
private const val MAX_CONNECT_ATTEMPTS = 3
/** autoConnect 后台等待总时长上限 */
private const val AUTO_WAIT_MAX_MS = 45000L
/** autoConnect 后台等待重发间隔 */
private const val AUTO_WAIT_RETRY_MS = 3000L

class MainActivity : androidx.activity.ComponentActivity() {

    /** 应用启动时刻,给 trace.txt 打相对时间 */
    private val appStartNanos = System.nanoTime()

    // BLE UUID(来自官方 FlipperZeroBleBuilderConfig)
    private val SERIAL_SERVICE = UUID.fromString("8fe5b3d5-2e7f-4a98-2a48-7acc60fe0000")
    private val RX_CHAR = UUID.fromString("19ed82ae-ed21-4c9d-4145-228e61fe0000")   // 收(notify)
    private val TX_CHAR = UUID.fromString("19ed82ae-ed21-4c9d-4145-228e62fe0000")   // 发(write)
    private val OVERFLOW_CHAR = UUID.fromString("19ed82ae-ed21-4c9d-4145-228e63fe0000") // 流控(notify)
    private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    /** 通用访问服务 / 设备名特征(0x2A00) */
    private val GATT_GENERIC_ACCESS = UUID.fromString("00001800-0000-1000-8000-00805f9b34fb")
    private val GATT_DEVICE_NAME = UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb")

    private val MTU_TARGET = 512

    // 串行状态机
    private enum class Step { IDLE, CONNECTED, MTU, SERVICES, RX_CCCD, OVERFLOW_READ, OVERFLOW_CCCD, READY }

    @Volatile private var step = Step.IDLE

    @Volatile private var deviceName = ""

    // 连接计时(用于数据对比)
    /** 本次启动/连接尝试的起点 */
    @Volatile private var connectStartNanos = 0L
    /** 就绪耗时(ms),-1 表示还没到 */
    @Volatile private var readyElapsedMs = -1L
    /** 第一帧画面耗时(ms),-1 表示还没到 */
    @Volatile private var firstFrameElapsedMs = -1L
    /** 最近一次失败状态码,"" 表示无 */
    @Volatile private var lastFailCode = ""
    @Volatile private var attemptCount = 0
    private var connectTimeoutRunnable: Runnable? = null
    /** 快速扫描的停止任务 */
    private var fastScanTimeout: Runnable? = null
    private var fastScanCallback: android.bluetooth.le.ScanCallback? = null
    private var fastScanScanner: android.bluetooth.le.BluetoothLeScanner? = null
    /** 本次是否走 autoConnect=true */
    @Volatile private var usingAutoConnect = false
    /** 主动要关闭 gatt(忘记设备/换设备/退出)时才 close() */
    @Volatile private var keepGattAlive = false

    // 设备记忆 / 蓝牙 / 重连
    private val prefs by lazy { getSharedPreferences("roku_flipper", Context.MODE_PRIVATE) }
    @Volatile private var savedMac: String? = null
    @Volatile private var savedName: String? = null
    /** 用户亲选但尚未确认可用的设备 */
    @Volatile private var pendingSaveMac: String? = null
    @Volatile private var pendingSaveName: String? = null

    @Volatile private var userDisconnected = false
    private var reconnectRunnable: Runnable? = null
    private var btReceiver: android.content.BroadcastReceiver? = null
    private var enableBtLauncher: ((Boolean) -> Unit)? = null

    private var gatt: BluetoothGatt? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var overflowChar: BluetoothGattCharacteristic? = null

    private var bleMtu = 23
    private val commandId = AtomicInteger(1)

    private val frameAccumulator = FrameAccumulator { bytes -> onFrameDecoded(bytes) }

    // 流控状态
    private val flowLock = Object()
    private var remainingBuffer = 0
    private var bufferKnown = false

    // 串行写队列
    private data class OutMsg(
        val label: String,
        val bytes: ByteArray,
        val isKey: Boolean = false,
        val isRepeat: Boolean = false
    )

    /** 按键/控制消息优先队列 */
    private val writeQueue = ConcurrentLinkedQueue<OutMsg>()
    /** REPEAT 单独一条,新的覆盖旧的 */
    @Volatile private var pendingRepeat: OutMsg? = null
    private var writerThread: Thread? = null
    @Volatile private var connected = false
    @Volatile private var writeAck: CountDownLatch? = null
    /** 当前正在写的消息标签,供写回调判断阶段 */
    @Volatile private var writeLabel: String = ""

    /** 按键写入用的 no-response 模式 */
    @Volatile private var txSupportsNoResponse = false

    @Volatile private var frameCount = 0

    // 诊断计数
    @Volatile private var requestsSent = 0
    @Volatile private var totalReceivedBytes = 0
    @Volatile private var decodedFrames = 0
    @Volatile private var decodedMessages = 0
    @Volatile private var firstNotifyTime = 0L

    // 延迟统计
    /** 最近一次按下 PRESS 的时刻(nanos),0 表示没有待测 */
    @Volatile private var pressAtNanos = 0L
    // 分段延迟
    @Volatile private var shortEnqueueNanos = 0L     // SHORT 消息入队
    @Volatile private var shortWriteDoneNanos = 0L   // SHORT 写入完成(onCharacteristicWrite)
    @Volatile private var firstNotifyNanos = 0L      // SHORT 之后第一个通知到达
    @Volatile private var decodeDoneNanos = 0L       // 解出画面帧
    @Volatile private var drawDoneNanos = 0L         // 画面绘制完成
    @Volatile private var shortCommandId = -1        // 用于识别是哪条
    @Volatile private var segShortWriteMs = -1L
    @Volatile private var segNotifyMs = -1L
    @Volatile private var segDecodeMs = -1L
    @Volatile private var segDrawMs = -1L

    /** A 项统计:每次点按的 [PRESS写入完成, SHORT写入完成, 首帧解码完成] */
    private val tapSamples = java.util.ArrayDeque<LongArray>()
    @Volatile private var tapDownNanos = 0L
    @Volatile private var tapPressDoneNanos = 0L
    @Volatile private var tapShortDoneNanos = 0L
    @Volatile private var tapFirstFrameNanos = 0L
    @Volatile private var tapState = 0   // 0 空闲 1 已按下 2 PRESS完成 3 SHORT完成

    /** 最近 10 次“通知到达 -> 绘制完成”耗时 */
    private val notifyToDraw = java.util.ArrayDeque<Long>()
    @Volatile private var notifyAtNanos = 0L
    /** 最近一次延迟(ms) */
    @Volatile private var lastLatencyMs = -1L
    /** 最近 10 次延迟 */
    private val latencyHistory = ArrayDeque<Long>()
    /** 最近一帧的时间(nanos),用于算帧间隔 */
    @Volatile private var lastFrameAtNanos = 0L
    @Volatile private var lastIntervalMs = -1L

    // 后台解码线程
    private var decodeThread: Thread? = null
    @Volatile private var pendingFrame: ByteArray? = null
    private val decodeLock = Object()
    private val uiHandler = Handler(Looper.getMainLooper())

    // 诊断文字限频(250ms)
    private var lastDiagUpdate = 0L

    // 优化项是否生效
    @Volatile private var optPhy = "未请求"
    @Volatile private var optPriority = "未请求"
    @Volatile private var optNoResponse = "未启用"

    // 最近事件(最多 10 条,新的在前)
    private val events = ArrayDeque<String>()

    // 最近发出的字节(最多 5 条,新的在前)
    private val sentFrames = ArrayDeque<String>()

    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setupWindow()
        SessionLog.init(this)
        Haptics.init(this)
        // 不跟随系统"触摸震动"总开关:官方应用用的是自己的振动开关,
        // 这台手机的 haptic_feedback_enabled=0 会让按键完全没手感。
        startTraceThread()
        SessionLog.beginSession("cold-start")
        metric("STRATEGY=${strategyName()}")
        setupBackHandler()
        buildUi()
        requestPermissionsIfNeeded()
        registerBtReceiver()
        startBtFlow()

        // 眼镜会话:有令牌就在前台自动试一次;
        // 授权类错误什么都不做(不主动拉起 Rokid 软件),等用户点菜单
        glass = GlassLink(
            this,
            onState = { s, d -> uiHandler.post { onGlassState(s, d) } },
            onGlassKey = { name, type -> uiHandler.post { onGlassKey(name, type) } },
        )
        if (glass.hasToken()) glass.connect()
        registerDebugKeyReceiver()
    }

    /**
     * 测试入口:adb 广播模拟眼镜按键(不需要真机手势)。
     * adb shell am broadcast -a com.rokidflipper.DEBUG_KEY --es name OK --es action LONG
     */
    private fun registerDebugKeyReceiver() {
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: android.content.Intent?) {
                val name = intent?.getStringExtra("name") ?: return
                val action = intent.getStringExtra("action") ?: "SHORT"
                logEvent("调试按键 $name/$action")
                onGlassKey(name, action)
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(r, android.content.IntentFilter(DEBUG_KEY_ACTION), Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(r, android.content.IntentFilter(DEBUG_KEY_ACTION))
            }
            debugKeyReceiver = r
        } catch (t: Throwable) {
            Log.w(TAG, "注册调试按键广播失败: ${t.javaClass.simpleName}")
        }
    }

    private var debugKeyReceiver: android.content.BroadcastReceiver? = null

    /** 窗口背景 / 系统栏透明 / 深底浅色图标 */
    private fun setupWindow() {
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Palette.BG))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        val v = window.decorView
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // 系统栏透明 + 内容延伸到系统栏后面
            window.setDecorFitsSystemWindows(false)
            // 监听器挂在 decorView 上,不能假设它是 RootLayout;
            // 用 MainActivity 的 root 引用(root 在 setContentView 后才有值)
            v.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars()
                )
                if (::root.isInitialized) {
                    root.insetTop = bars.top
                    root.insetBottom = bars.bottom
                    root.connectPage.insetTopPx = bars.top
                    root.requestLayout()
                }
                insets
            }
        } else {
            @Suppress("DEPRECATION")
            run {
                window.decorView.systemUiVisibility =
                    android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            }
        }
        // 浅色图标(深色背景)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            @Suppress("DEPRECATION")
            run {
                var flags = v.systemUiVisibility
                flags = flags and android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    flags = flags and android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
                }
                v.systemUiVisibility = flags
            }
        }
    }

    // UI

    private lateinit var root: RootLayout

    /** 眼镜会话(CXR-L) */
    private lateinit var glass: GlassLink

    /** 设备页"显示"栏要显示的状态文案 / 按钮语义 */
    @Volatile private var glassLabelText = "未连接"
    @Volatile private var glassActive = false

    private fun buildUi() {
        val r = RootLayout(this)

        r.statusBar = StatusBarView(this, onTap = {
            if (r.statusBar.link == StatusBarView.Link.NOT_FOUND) {
                setError("")
                startReconnectScan()
            } else {
                // 蓝牙没开就先请求打开,不开连接页
                val a = btAdapter()
                if (a == null || !a.isEnabled) {
                    requestEnableBt()
                } else {
                    openConnectPage()
                }
            }
        }, onMenu = { toggleMenu() })
        r.lcd = LcdView(this).apply {
            onOrientationChange = { toVertical -> startLcdRotation(toVertical) }
            onRotationLog = { msg -> android.util.Log.d("FlipperTest", msg); SessionLog.line(msg) }
        }
        r.errorText = ErrorText(this)
        r.connectHint = ConnectHintView(this)
        r.themeReveal = ThemeRevealView(this).apply {
            visibility = View.GONE
            isClickable = false
        }
        r.dpad = DpadView(
            this,
            onKey = { key -> sendTapKey(key) },
            onPressDown = { key -> sendKeyDown(key) },
            onLongStart = { key -> sendKeyLong(key) },
            onPressUp = { key -> sendKeyUp(key) }
        )
        r.diag = DiagOverlay(this) {
            // “清空”同时把三组对比的统计样本也归零,否则累计数据没法分组看
            r.diag.clearAll()
            synchronized(tapSamples) { tapSamples.clear() }
            synchronized(notifyToDraw) { notifyToDraw.clear() }
        }
        r.connectPage = ConnectPageView(
            this,
            onBack = { closeConnectPage() },
            onRescan = { startScan() },
            onPick = { dev -> confirmSwitch(dev) },
            onForget = { forgetDevice() },
            onGlassToggle = { if (::glass.isInitialized) glass.toggle() },
            onMirrorChanged = { on ->
                if (::glass.isInitialized) glass.setMirror(on)
                // 重新打开镜像时让 Flipper 立刻补一帧,不然静态画面要等它自己刷新
                if (on && step == Step.READY) {
                    enqueue("停止屏幕流", FlipperProto.encodeStopScreenStream(commandId.getAndIncrement()))
                    uiHandler.postDelayed({
                        if (step == Step.READY) {
                            enqueue("开始屏幕流", FlipperProto.encodeStartScreenStream(commandId.getAndIncrement()))
                        }
                    }, 120)
                }
                r.connectPage.setSwitches(on, glass.invertEnabled)
                updateGlassSuffix()
            },
            onInvertChanged = { on ->
                if (::glass.isInitialized) glass.setInvert(on)
                r.connectPage.setSwitches(glass.mirrorEnabled, on)
            }
        ).apply {
            // 默认隐藏,只有 connectPageVisible=true 时才显示
            visibility = View.GONE
        }
        r.menu = MenuPanelView(this) { item -> onMenuItem(item) }.apply {
            visibility = View.GONE
        }
        r.scrim = View(this).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            setOnClickListener { root.menuVisible = false }
            isClickable = true
            visibility = View.GONE
        }

        r.addView(r.statusBar)
        r.addView(r.lcd)
        r.addView(r.errorText)
        r.addView(r.connectHint)
        r.addView(r.dpad)
        r.addView(r.diag)
        r.addView(r.scrim)
        r.addView(r.menu)
        r.addView(r.themeReveal)
        r.addView(r.connectPage)

        root = r
        setContentView(r)
        applyTheme()
    }

    /**
     * 返回处理:自绘界面没有 Navigation 组件,这里手工维护一个"层级栈"。
     * 栈底是主页;菜单、诊断面板、连接设备页都是压在主页上的层。
     * 每个 handleOnBackPressed 只弹出最上面一层;只有栈空了才算在主页。
     */
    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 不再把 enabled 设成 false 交给系统 —— 那会直接 finish,
                // 侧滑返回就变成"退出应用"。所有情况都由这里兜住。
                if (popBackStack()) {
                    resetExitState()
                    return
                }
                // 已经在主页了:双击退出
                onBackPressedAtHome()
            }
        })
    }

    /**
     * 弹出当前最上面一层。返回 true 表示消费了这次返回。
     * 顺序就是视觉上的由外到内:菜单 > 诊断面板 > 连接设备页。
     */
    private fun popBackStack(): Boolean {
        when {
            root.menuVisible -> {
                root.menuVisible = false
                return true
            }
            root.diag.expanded -> {
                toggleDiag()
                return true
            }
            root.connectPageVisible -> {
                closeConnectPage()
                return true
            }
        }
        return false
    }

    /** 主页双击退出:2 秒内连按两次才真的退 */
    private var lastBackPressAt = 0L

    private fun onBackPressedAtHome() {
        val now = System.currentTimeMillis()
        if (now - lastBackPressAt < EXIT_INTERVAL_MS) {
            // 第二次:真正退出,先优雅关闭连接
            lastBackPressAt = 0L
            finish()
            return
        }
        lastBackPressAt = now
        android.widget.Toast.makeText(this, "再按一次退出应用", android.widget.Toast.LENGTH_SHORT).show()
    }

    /** 只要离开了主页(压了新层),就把双击退出的计时清掉 */
    private fun resetExitState() {
        lastBackPressAt = 0L
    }

    private fun isSystemNight(): Boolean =
        (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    /** 系统栏图标:深色主题用浅色图标,浅色主题用深色图标 */
    private fun applySystemBarIcons(dark: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val v = window.decorView
        @Suppress("DEPRECATION")
        run {
            var flags = v.systemUiVisibility
            flags = if (dark) {
                // 深底 -> 浅色图标(去掉 LIGHT_*)
                flags and android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() and
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                        android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv() else -1)
            } else {
                flags or android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                        android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)
            }
            v.systemUiVisibility = flags
        }
    }

    /**
     * 起 LCD 旋转动画:算出新方向下模块的目标尺寸交给 LcdView,
     * 动画期间让 RootLayout 按"取两者较大值"的固定槽位布局,避免任何跳动。
     */
    private fun startLcdRotation(toVertical: Boolean) {
        root.requestLayoutNow()
        val (tw, th) = root.lcdTargetSize(toVertical)
        root.lcdRotating = true
        root.lcd.beginRotation(toVertical, tw, th)
        // 旋转结束后布局要按新方向重算(槽位不变,但 footprint 换一套)
        root.postDelayed({
            root.lcdRotating = false
            root.requestLayout()
        }, 340)
    }

    // 菜单

    private fun toggleMenu() {
        root.menuVisible = !root.menuVisible
    }

    private fun onMenuItem(item: Int) {
        when (item) {
            MenuPanelView.ITEM_DIAG -> {
                // 只开关 session.log,不影响诊断面板
                SessionLog.enabled = !SessionLog.enabled
                root.menu.setDiagLabel(if (SessionLog.enabled) "已开启" else "已关闭")
                if (SessionLog.enabled) SessionLog.beginSession("menu-enabled")
                root.menuVisible = false
            }
            MenuPanelView.ITEM_THEME -> {
                val oldColor = Theme.colors.ground
                val next = when (Theme.mode) {
                    ThemeMode.SYSTEM -> ThemeMode.DARK
                    ThemeMode.DARK -> ThemeMode.LIGHT
                    ThemeMode.LIGHT -> ThemeMode.SYSTEM
                }
                Theme.mode = next
                prefs.edit().putString(KEY_THEME, next.name).apply()

                // 以被点的行(第二行)中心为圆心扩散
                val menu = root.menu
                val cx = menu.left + menu.width / 2f
                val cy = menu.top + (menu.height / 3f) * 2.5f

                val newColor = applyTheme().ground
                android.util.Log.d(
                    "FlipperTest",
                    "THEME mode=$next old=%08X new=%08X skip=${newColor == oldColor}"
                        .format(oldColor, newColor)
                )
                SessionLog.line(
                    "主题切换 mode=$next 旧=%08X 新=%08X 跳过动画=${newColor == oldColor}"
                        .format(oldColor, newColor)
                )
                if (newColor == oldColor) {
                    // 解析出的色板与原来一致(例如 浅色 -> 跟随系统,而系统本身就是浅色),
                    // 没有视觉变化,不播扩散动画,否则会白闪一下
                    root.themeReveal.cancel()
                    return
                }
                root.themeReveal.onHalfway = { applySystemBarIcons(dark = isDarkTheme()) }
                root.themeReveal.start(cx, cy, oldColor, root.width, root.height)
            }
        }
    }

    // 眼镜状态 / 眼镜按键

    private fun onGlassState(s: GlassLink.State, detail: String) {
        val label = when (s) {
            GlassLink.State.DISCONNECTED -> "未连接"
            GlassLink.State.AUTHORIZING -> "授权中"
            GlassLink.State.CONNECTING -> "连接中"
            GlassLink.State.CONNECTED -> "已连接"
            GlassLink.State.PAUSED -> "暂停"
            GlassLink.State.FAILED -> "失败 · " + shortReason(detail)
        }
        glassLabelText = label
        glassActive = s == GlassLink.State.CONNECTED || s == GlassLink.State.PAUSED ||
            s == GlassLink.State.CONNECTING || s == GlassLink.State.AUTHORIZING
        root.connectPage.setGlassStatus(label, glassActive)
        updateGlassSuffix()
        logEvent("眼镜状态 $label" + if (detail.isBlank()) "" else "($detail)")
    }

    /** 状态条左侧文字后缀:镜像状态跟在"设备名 已连接"后面 */
    private fun updateGlassSuffix() {
        if (!::glass.isInitialized || !::root.isInitialized) return
        root.statusBar.glassSuffix = when (glass.state) {
            GlassLink.State.CONNECTING, GlassLink.State.AUTHORIZING -> " · 眼镜连接中"
            GlassLink.State.CONNECTED -> if (glass.mirrorEnabled) " · 已镜像" else " · 镜像已关"
            GlassLink.State.PAUSED -> " · 镜像暂停"
            else -> ""
        }
    }

    private fun shortReason(d: String): String = when {
        d.isBlank() -> "未知"
        d.contains("授权") || d.contains("令牌") || d.contains("过期") -> "授权"
        d.contains("未安装") -> "未安装"
        d.contains("版本") -> "版本低"
        d.contains("创建") || d.contains("参数") -> "创建"
        d.contains("连接") -> "连接"
        else -> "异常"
    }

    /** 眼镜触控板 -> Flipper 按键:走现有的点按队列(PRESS→SHORT→RELEASE) */
    /**
     * 眼镜触控板 -> Flipper 按键。
     *
     * 协议:"NAME|ACTION",ACTION = SHORT / PRESS / LONG / REPEAT / RELEASE。
     * - SHORT 沿用现有的一次性点按队列(PRESS→SHORT→RELEASE),延迟不变;
     * - 若眼镜先发过 PRESS(按住手势),随后的 SHORT 只补 SHORT+RELEASE,不重复 PRESS;
     * - PRESS / LONG / REPEAT / RELEASE 原样转发,复用同一条发送队列。
     */
    private fun onGlassKey(name: String, action: String) {
        val key = when (name) {
            "DOWN" -> FlipperProto.KEY_DOWN
            "UP" -> FlipperProto.KEY_UP
            "OK" -> FlipperProto.KEY_OK
            "BACK" -> FlipperProto.KEY_BACK
            "RIGHT" -> FlipperProto.KEY_RIGHT
            "LEFT" -> FlipperProto.KEY_LEFT
            else -> return
        }
        logEvent("眼镜按键 $name/$action -> ${keyName(key)}")
        val kn = keyName(key)
        when (action) {
            "PRESS" -> {
                glassPressedKey = key
                enqueue("按键 $kn PRESS", FlipperProto.encodeSendInputEvent(commandId.getAndIncrement(), key, FlipperProto.TYPE_PRESS), isKey = true)
            }
            "LONG" -> enqueue("按键 $kn LONG", FlipperProto.encodeSendInputEvent(commandId.getAndIncrement(), key, FlipperProto.TYPE_LONG), isKey = true)
            "REPEAT" -> enqueue("按键 $kn REPEAT", FlipperProto.encodeSendInputEvent(commandId.getAndIncrement(), key, FlipperProto.TYPE_REPEAT), isKey = true, isRepeat = true)
            "RELEASE" -> {
                glassPressedKey = -1
                enqueue("按键 $kn RELEASE", FlipperProto.encodeSendInputEvent(commandId.getAndIncrement(), key, FlipperProto.TYPE_RELEASE), isKey = true)
            }
            else -> {
                // SHORT:按下阶段已发过 PRESS 就只补后半段,否则走原来的点按队列
                if (glassPressedKey == key) {
                    glassPressedKey = -1
                    enqueue("按键 $kn SHORT", FlipperProto.encodeSendInputEvent(commandId.getAndIncrement(), key, FlipperProto.TYPE_SHORT), isKey = true)
                    enqueue("按键 $kn RELEASE", FlipperProto.encodeSendInputEvent(commandId.getAndIncrement(), key, FlipperProto.TYPE_RELEASE), isKey = true)
                } else {
                    sendTapKey(key)
                }
            }
        }
    }

    /** 眼镜按住手势里已经发过 PRESS 的键 */
    @Volatile private var glassPressedKey = -1

    /** 应用当前主题:更新全局色板并让所有自绘 View 重绘;返回新色板 */
    private fun isDarkTheme(): Boolean =
        Theme.mode == ThemeMode.DARK || (Theme.mode == ThemeMode.SYSTEM && isSystemNight())

    private fun applyTheme(): Colors {
        val c = Theme.resolve(this, Theme.mode)
        Theme.colors = c
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(c.ground))
        applySystemBarIcons(dark = isDarkTheme())
        root.menu.setThemeLabel(
            when (Theme.mode) {
                ThemeMode.SYSTEM -> "跟随系统"
                ThemeMode.DARK -> "深色"
                ThemeMode.LIGHT -> "浅色"
            }
        )
        root.invalidateAll()
        return c
    }

    // 连接设备页

    private fun openConnectPage() {
        // 默认停在 Flipper 栏
        root.connectPage.selectTab(0)
        if (::glass.isInitialized) {
            root.connectPage.setSwitches(glass.mirrorEnabled, glass.invertEnabled)
        }
        root.connectPage.setGlassStatus(glassLabelText, glassActive)
        root.connectPageVisible = true
        startScan()
    }

    private fun closeConnectPage() {
        root.connectPageVisible = false
        stopScan()
    }

    /** 点选设备:已在连接则二次确认,否则直接连 */
    @SuppressLint("MissingPermission")
    private fun confirmSwitch(dev: BluetoothDevice) {
        if (connected && savedMac != null && savedMac != dev.address) {
            val name = try { dev.name ?: dev.address } catch (e: SecurityException) { dev.address }
            android.app.AlertDialog.Builder(this)
                .setMessage("切换到 $name？")
                .setPositiveButton("切换") { _, _ -> doPickDevice(dev) }
                .setNegativeButton("取消", null)
                .show()
        } else {
            doPickDevice(dev)
        }
    }

    @SuppressLint("MissingPermission")
    private fun doPickDevice(dev: BluetoothDevice) {
        // 优先用系统返回的真实名字(我的设备是 "Rssi")
        val devName = try { dev.name } catch (e: SecurityException) { null }
        val shown = displayName(devName ?: root.connectPage.nameOf(dev.address), dev.address)
        onDevicePicked(shown, dev.address)
    }

    /**
     * 名字兜底顺序:
     *   已保存的名字 -> adapter.getRemoteDevice(mac).name -> GATT 0x2A00 -> "未命名设备"
     * 绝不再生成 "Flipper " + MAC 后 4 位。
     */
    @SuppressLint("MissingPermission")
    private fun displayName(name: String?, mac: String): String {
        if (!name.isNullOrBlank()) return name
        val fromAdapter = try {
            btAdapter()?.getRemoteDevice(mac)?.name
        } catch (e: SecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
        if (!fromAdapter.isNullOrBlank()) return fromAdapter
        val fromGatt = gattDeviceName
        if (!fromGatt.isNullOrBlank()) return fromGatt
        return UNNAMED_DEVICE
    }

    /** GATT 通用访问服务 0x2A00 读到的设备名 */
    @Volatile private var gattDeviceName: String? = null

    /** 展开/收起诊断面板(180ms 下滑动画) */
    private fun toggleDiag() {
        val d = root.diag
        val show = !d.expanded
        d.expanded = show
        d.alpha = if (show) 0f else 1f
        d.translationY = if (show) dpf(-24f) else 0f
        d.animate()
            .alpha(if (show) 1f else 0f)
            .translationY(0f)
            .setDuration(180)
            .start()
        root.requestLayout()
        d.post { d.visibility = if (show) View.VISIBLE else View.GONE }
    }

    /** 选完设备后关闭连接页并连上 */
    @SuppressLint("MissingPermission")
    private fun onDevicePicked(name: String, mac: String) {
        root.connectPageVisible = false
        stopScan()
        // 先记下待保存,等真正收到画面才落盘
        pendingSaveMac = mac
        pendingSaveName = name
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        userDisconnected = false
        connectToDevice(adapter.getRemoteDevice(mac))
    }

    /** 忘记设备并重新选择 */
    private fun forgetDevice() {
        prefs.edit().remove(KEY_MAC).remove(KEY_NAME).apply()
        savedMac = null
        savedName = null
        userDisconnected = true
        stopReconnectScan()
        runOnUiThread {
            root.connectPageVisible = false
            root.statusBar.deviceName = ""
            root.statusBar.link = StatusBarView.Link.NONE
            root.statusBar.hintText = ""
            root.lcd.state = LcdView.State.OFF
        }
        gatt?.let {
            @SuppressLint("MissingPermission")
            run { it.disconnect(); it.close() }
        }
        gatt = null
        connected = false
        step = Step.IDLE
        openConnectPage()
    }

    // 扫描

    private var scanHandler: android.os.Handler? = null
    private var scanCallback: android.bluetooth.le.ScanCallback? = null
    private val found = LinkedHashMap<String, ConnectPageView.DeviceRow>()
    private var scanTimeoutRunnable: Runnable? = null

    /**
     * 官方过滤条件(FlipperScannerImpl):
     *   mac 前缀 80:E1:26:  或  名字以 "Flipper" 开头
     * 我们的 Flipper 被改名为 Rssi,属主设备靠 mac 前缀识别。
     */
    private fun isFlipper(name: String?, mac: String?): Boolean {
        if (mac != null && mac.uppercase().startsWith(MAC_PREFIX)) return true
        if (name != null && name.startsWith(NAME_PREFIX)) return true
        return false
    }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        val adapter = btAdapter() ?: return
        if (!adapter.isEnabled) { showBtOff(); return }
        stopScan()
        found.clear()

        // e. 先把系统已配对、且像 Flipper 的设备立刻列出来
        try {
            adapter.bondedDevices?.forEach { d ->
                val name = try { d.name } catch (e: SecurityException) { null }
                if (!isFlipper(name, d.address)) return@forEach
                found[d.address] = ConnectPageView.DeviceRow(
                    device = d,
                    name = name?.takeIf { it.isNotBlank() } ?: UNNAMED_DEVICE,
                    mac = d.address,
                    rssi = -127,
                    connected = connected && savedMac == d.address,
                    bonded = true
                )
            }
        } catch (e: SecurityException) {
            logEvent("读取已配对设备失败")
        }
        root.connectPage.setRows(buildList { addAll(sortedRows()) })
        root.connectPage.setScanning(true, false)

        val scanner = adapter.bluetoothLeScanner ?: return
        val cb = object : android.bluetooth.le.ScanCallback() {
            override fun onScanResult(callbackType: Int, result: android.bluetooth.le.ScanResult) {
                @SuppressLint("MissingPermission")
                val device = result.device ?: return
                val name = try { device.name } catch (e: SecurityException) { null }
                val mac = device.address ?: return
                if (!isFlipper(name, mac)) return
                found[mac] = ConnectPageView.DeviceRow(
                    device = device,
                    name = name?.takeIf { it.isNotBlank() } ?: UNNAMED_DEVICE,
                    mac = mac,
                    rssi = result.rssi,
                    connected = connected && savedMac == mac,
                    bonded = device.bondState == BluetoothDevice.BOND_BONDED
                )
                postRows()
            }
        }
        scanCallback = cb
        // 用 LOW_LATENCY 补扫其他设备
        val settings = android.bluetooth.le.ScanSettings.Builder()
            .setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(null, settings, cb)
        } catch (e: SecurityException) {
            logEvent("startScan 无权限")
        }

        // 10 秒无新增则提示
        val timeout = Runnable {
            if (found.isEmpty()) {
                root.connectPage.setScanning(false, true)
            }
        }
        scanTimeoutRunnable = timeout
        uiHandler.postDelayed(timeout, 10_000)
    }

    /** 已连接 > 已配对 > 其余 */
    private fun sortedRows(): List<ConnectPageView.DeviceRow> {
        return found.values.sortedWith(
            compareByDescending<ConnectPageView.DeviceRow> { it.connected }
                .thenByDescending { it.bonded }
                .thenByDescending { it.rssi }
        )
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        scanTimeoutRunnable?.let { uiHandler.removeCallbacks(it) }
        scanTimeoutRunnable = null
        scanCallback?.let {
            try {
                btAdapter()?.bluetoothLeScanner?.stopScan(it)
            } catch (e: Exception) {
                Log.e(TAG, "停止扫描失败", e)
            }
        }
        scanCallback = null
    }

    /** 当前已连接设备排最前 */
    private fun postRows() {
        val list = found.values.sortedWith(
            compareByDescending<ConnectPageView.DeviceRow> { it.connected }
                .thenByDescending { it.rssi }
        )
        uiHandler.post {
            root.connectPage.setRows(list)
            root.connectPage.setScanning(true, false)
            root.connectPage.restartSweep()
        }
    }

    private fun setError(msg: String) {
        uiHandler.post { root.errorText.setMessage(msg) }
    }


    // 蓝牙开关

    private fun btAdapter(): android.bluetooth.BluetoothAdapter? =
        (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    /** 启动流程:蓝牙关 -> 直接弹系统对话框;开 -> 自动连已保存设备 */
    @SuppressLint("MissingPermission")
    private fun startBtFlow() {
        val adapter = btAdapter()
        if (adapter == null || !adapter.isEnabled) {
            showBtOff()
            requestEnableBt()
            return
        }
        root.lcd.state = LcdView.State.OFF
        savedMac = prefs.getString(KEY_MAC, null)
        savedName = prefs.getString(KEY_NAME, null)
        savedMac?.let { mac ->
            // 冷启动先按 已保存 -> adapter -> GATT 的顺序解析,不显示 MAC
            root.statusBar.deviceName = displayName(savedName, mac)
            root.statusBar.deviceMac = mac
            startReconnectScan()
        }
    }

    private fun showBtOff() {
        runOnUiThread {
            root.lcd.state = LcdView.State.BT_OFF
            root.statusBar.link = StatusBarView.Link.NONE
            root.statusBar.hintText = ""
            setError("")
        }
    }

    /** 调系统的"请求打开蓝牙"对话框 */
    @SuppressLint("MissingPermission")
    private fun requestEnableBt() {
        val adapter = btAdapter() ?: return
        if (adapter.isEnabled) {
            startBtFlow()
            return
        }
        try {
            startActivityForResult(
                android.content.Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE),
                REQ_ENABLE_BT
            )
        } catch (e: Exception) {
            Log.e(TAG, "请求打开蓝牙失败", e)
            setError("无法打开蓝牙")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ENABLE_BT) {
            if (resultCode == RESULT_OK) {
                startBtFlow()
            } else {
                // 用户拒绝:保持 BT OFF + 橙色胶囊
                showBtOff()
            }
            return
        }
        // CXR-L 的授权结果也可能从这里回来(回调没走 lambda 的机型)
        if (::glass.isInitialized) glass.onActivityResult(resultCode, data)
    }

    /** 监听系统蓝牙开关 */
    private fun registerBtReceiver() {
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: android.content.Intent?) {
                when (intent?.action) {
                    android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED -> {
                        val st = intent.getIntExtra(
                            android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1
                        )
                        when (st) {
                            android.bluetooth.BluetoothAdapter.STATE_ON -> {
                                logEvent("蓝牙已打开")
                                startBtFlow()
                                // 蓝牙重新打开后主动重连一次(不用等 onStart)
                                if (savedMac != null && !connected && !userDisconnected) {
                                    round = 0
                                    releaseHintCount = 0
                                    logEvent("蓝牙恢复,开始重连")
                                    uiHandler.postDelayed({ startConnect("蓝牙恢复") }, 800)
                                }
                            }
                            android.bluetooth.BluetoothAdapter.STATE_OFF -> {
                                logEvent("蓝牙已关闭")
                                stopReconnectScan()
                                cancelPhaseTimeout()
                                stopAutoWait()
                                gatt?.let {
                                    try { it.close() } catch (e: SecurityException) {}
                                }
                                gatt = null
                                connected = false
                                step = Step.IDLE
                                phase = Phase.IDLE
                                showBtOff()
                            }
                        }
                    }
                }
            }
        }
        btReceiver = r
        val filter = android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(r, filter)
        }
    }

    // 重连(扫描模式,单次扫描)

    /**
     * 存在已保存设备 / 蓝牙开 / 前台 / 未连接 时:启动一次定向扫描。
     * 前 10 秒 LOW_LATENCY,之后切 LOW_POWER(不重启扫描,只改 scanMode 不可行,
     * 所以这里停一次再启一次,总次数远低于安卓 30 秒 5 次的上限)。
     */
    private var reconnectScanner: android.bluetooth.le.BluetoothLeScanner? = null
    private var reconnectCallback: android.bluetooth.le.ScanCallback? = null
    private var reconnectModeRunnable: Runnable? = null
    private var reconnectTimeoutRunnable: Runnable? = null
    private var connectRetries = 0
    private var reconnectActive = false

    @SuppressLint("MissingPermission")
    private fun startReconnectScan() {
        val adapter = btAdapter() ?: return
        if (!adapter.isEnabled) { showBtOff(); return }
        val mac = savedMac ?: return
        if (connected || phase == Phase.READY) return
        if (autoWaitActive) return

        reconnectActive = true
        connectRetries = 0
        val shownName = displayName(savedName, mac)
        runOnUiThread {
            root.statusBar.link = StatusBarView.Link.SEARCHING
            root.statusBar.deviceName = shownName
            root.lcd.state = LcdView.State.BOOT
            root.connectHint.setText("正在连接 $shownName…")
        }
        logEvent("开始连接已保存设备 $mac(不扫描)")
        startConnect("自动重连")
    }

    @SuppressLint("MissingPermission")
    private fun stopReconnectScanInternal() {
        reconnectModeRunnable?.let { uiHandler.removeCallbacks(it) }
        reconnectModeRunnable = null
        reconnectCallback?.let {
            try {
                reconnectScanner?.stopScan(it)
            } catch (e: Exception) {
                Log.e(TAG, "停止重连扫描失败", e)
            }
        }
        reconnectCallback = null
    }

    /** 用户主动停止 / 进后台 / 忘记设备 */
    private fun stopReconnectScan() {
        stopReconnectScanInternal()
        reconnectTimeoutRunnable?.let { uiHandler.removeCallbacks(it) }
        reconnectTimeoutRunnable = null
        reconnectActive = false
    }

    /** 当前生效的策略名(写日志用) */
    private fun strategyName(): String = "MANUAL-ONLY"

    /**
     * 性能指标落盘。设备 logcat 只有 256KB 环形缓冲,会被系统日志冲掉,
     * 所以同时追加到 files/metrics.txt,由脚本直接读文件。
     */
    private fun metric(line: String) {
        SessionLog.line(line)
        try {
            val f = java.io.File(filesDir, "metrics.txt")
            f.appendText(line + "\n")
        } catch (e: Exception) {
            Log.e(TAG, "写 metrics 失败", e)
        }
        uiHandler.post { root.diag.addLine(line) }
    }

    /** 冷启动/重连入口:按策略选快速扫描或纯 autoConnect */
// 连接流程

/**
 * 每一步单独计时，超时或状态码非 0 就从头重来。
 */
private enum class Phase(val label: String, val timeoutMs: Long) {
    IDLE("空闲", 0),
    CONNECT("连接", 8000),
    MTU("请求 MTU", 3000),
    SERVICES("服务发现", 4000),
    RX_CCCD("订阅 RX", 3000),
    OVERFLOW_CCCD("订阅流控", 3000),
    STREAM("开启屏幕流", 3000),
    FIRST_FRAME("等待首帧", 3000),
    READY("已连接", 0),
    WAIT_RELEASE("等待 Flipper 释放旧连接…", 0)
}

@Volatile private var phase = Phase.IDLE
private var phaseTimeoutRun: Runnable? = null
private var round = 0                 // 当前第几轮(1..3)
private var autoWaitActive = false    // 已进入 autoConnect 等待模式
private var autoWaitRun: Runnable? = null
private var autoWaitStartNanos = 0L
private var lastStatus = 0

/** 阶段变化:更新界面 + 写 trace */
private fun enterPhase(p: Phase, extra: String = "") {
    phase = p
    cancelPhaseTimeout()
    val msg = when {
        p == Phase.CONNECT -> "${p.label} · $round/3"
        p == Phase.WAIT_RELEASE -> p.label
        else -> p.label
    }
    logEvent("阶段 -> $msg $extra")
    // 不在界面显示阶段名/状态码:用户只需要知道"在连"或"没连上"
    if (p == Phase.READY) {
        uiHandler.post { root.connectHint.setText("") }
    }
    if (p.timeoutMs > 0) armPhaseTimeout(p)
}

private fun armPhaseTimeout(p: Phase) {
    val r = Runnable {
        if (phase != p) return@Runnable
        logEvent("阶段超时 ${p.label} ${p.timeoutMs}ms")
        onPhaseFailure("${p.label} 超时", 0)
    }
    phaseTimeoutRun = r
    uiHandler.postDelayed(r, p.timeoutMs)
}

private fun cancelPhaseTimeout() {
    phaseTimeoutRun?.let { uiHandler.removeCallbacks(it) }
    phaseTimeoutRun = null
}

/**
 * 单一入口:手动选择与自动重连都走这里。
 * 1) getRemoteDevice(保存的MAC) 2) 第1次 autoConnect=false 超时8s
 * 3) 失败 close、等 800ms、第 2 次同样 4) 仍失败转 autoConnect=true 后台等待
 */
@SuppressLint("MissingPermission")
private fun startConnect(reason: String, targetMac: String? = null) {
    val adapter = btAdapter() ?: return
    val mac = targetMac ?: savedMac ?: return
    if (!adapter.isEnabled) { showBtOff(); return }
    if (autoWaitActive) return          // 已经在后台等待,别重复发起
    if (phase == Phase.READY) return

    val device = try {
        adapter.getRemoteDevice(mac)
    } catch (e: IllegalArgumentException) {
        logEvent("无效地址 $mac")
        return
    }
    round = 1
    connectStartNanos = System.nanoTime()
    readyElapsedMs = -1L
    firstFrameElapsedMs = -1L
    lastFailCode = ""
    logEvent("开始连接($reason) mac=$mac")
    stopReconnectScan()
    uiHandler.post {
        root.lcd.state = LcdView.State.BOOT
        root.statusBar.link = StatusBarView.Link.CONNECTING
        setError("")
    }
    attemptConnect(device, round)
}

@SuppressLint("MissingPermission")
private fun attemptConnect(device: BluetoothDevice, r: Int) {
    round = r
    // 旧对象必须 close,否则会占着连接
    gatt?.let {
        try { it.disconnect() } catch (e: SecurityException) {}
        try { it.close() } catch (e: SecurityException) {}
    }
    gatt = null
    connected = false
    enterPhase(Phase.CONNECT)
    logEvent("第 $r 轮 connectGatt autoConnect=false")
    gatt = try {
        device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    } catch (e: SecurityException) {
        logEvent("connectGatt 无权限")
        null
    }
    if (gatt == null) onPhaseFailure("connectGatt 失败", 0)
}

/**
 * 任一阶段失败:close -> 等 800ms -> 整套重来,最多 3 轮;
 * 3 轮都失败转 autoConnect=true 等待。
 */
@SuppressLint("MissingPermission")
private fun onPhaseFailure(reason: String, status: Int) {
    cancelPhaseTimeout()
    lastStatus = status
    if (status != 0) lastFailCode = "status $status"
    else if (lastFailCode.isEmpty()) lastFailCode = "失败"
    logEvent("阶段失败: $reason status=$status round=$round")

    gatt?.let {
        try { it.disconnect() } catch (e: SecurityException) {}
        try { it.close() } catch (e: SecurityException) {}
    }
    gatt = null
    connected = false
    phase = Phase.IDLE

    // 失败原因只进 trace,界面不显示内部阶段名和状态码
    uiHandler.post { setError("") }

    // 连续 2 次 133 / 超时 -> 提示可能占着旧连接
    if (status == 133 || reason.contains("超时")) {
        releaseHintCount++
    } else {
        releaseHintCount = 0
    }
    if (releaseHintCount >= 2) {
        enterPhase(Phase.WAIT_RELEASE)
    }

    if (round < MAX_CONNECT_ATTEMPTS) {
        logEvent("800ms 后第 ${round + 1} 轮")
        uiHandler.postDelayed({
            val mac = savedMac ?: pendingSaveMac ?: return@postDelayed
            val d = try { btAdapter()?.getRemoteDevice(mac) } catch (e: IllegalArgumentException) { null }
            if (d != null) attemptConnect(d, round + 1)
        }, RETRY_DELAY_MS)
    } else {
        // 3 轮都失败 -> autoConnect=true 后台等待
        startAutoWait()
    }
}

private var releaseHintCount = 0

/**
 * autoConnect=true 后台等待:一直等 Flipper 可连接为止,
 * 期间每 3 秒重发一次,总等待最长 45 秒;用户点"取消"才停。
 */
@SuppressLint("MissingPermission")
private fun startAutoWait() {
    val adapter = btAdapter() ?: return
    val mac = savedMac ?: return
    val device = try { adapter.getRemoteDevice(mac) } catch (e: IllegalArgumentException) { return }
    autoWaitActive = true
    autoWaitStartNanos = System.nanoTime()
    enterPhase(Phase.WAIT_RELEASE)
    logEvent("进入 autoConnect=true 等待模式(最长 45s)")

    gatt?.let {
        try { it.disconnect() } catch (e: SecurityException) {}
        try { it.close() } catch (e: SecurityException) {}
    }
    gatt = try {
        device.connectGatt(this, true, gattCallback, BluetoothDevice.TRANSPORT_LE)
    } catch (e: SecurityException) { null }

    // 每 3 秒重发一次 gatt.connect(),直到连上或 45 秒
    val r = object : Runnable {
        override fun run() {
            if (!autoWaitActive) return
            val elapsed = (System.nanoTime() - autoWaitStartNanos) / 1_000_000
            if (elapsed > AUTO_WAIT_MAX_MS || phase == Phase.READY) {
                logEvent("autoConnect 等待结束 elapsed=${elapsed}ms")
                return
            }
            if (gatt == null) {
                gatt = try {
                    device.connectGatt(this@MainActivity, true, gattCallback, BluetoothDevice.TRANSPORT_LE)
                } catch (e: SecurityException) { null }
            } else {
                try { gatt?.connect() } catch (e: SecurityException) {}
            }
            logEvent("autoConnect 重试 elapsed=${elapsed}ms")
            uiHandler.postDelayed(this, AUTO_WAIT_RETRY_MS)
        }
    }
    autoWaitRun = r
    uiHandler.postDelayed(r, AUTO_WAIT_RETRY_MS)
}

private fun stopAutoWait() {
    autoWaitActive = false
    autoWaitRun?.let { uiHandler.removeCallbacks(it) }
    autoWaitRun = null
}

/** 用户点"取消":停止一切连接尝试 */
@SuppressLint("MissingPermission")
private fun cancelConnect() {
    stopAutoWait()
    cancelPhaseTimeout()
    gatt?.let {
        try { it.disconnect() } catch (e: SecurityException) {}
        try { it.close() } catch (e: SecurityException) {}
    }
    gatt = null
    connected = false
    phase = Phase.IDLE
    uiHandler.post {
        root.statusBar.link = StatusBarView.Link.NONE
        root.lcd.state = LcdView.State.OFF
        root.connectHint.setText("")
    }
}

/** 兼容旧调用点 */
private fun connectSaved() = startConnect("自动重连")

    // 权限

    private fun requestPermissionsIfNeeded() {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = needed.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1)
        }
    }

    /** 用户从连接设备页选中一个设备 */
    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        events.clear()
        sentFrames.clear()
        val addr = device.address
        // 手动选择要立刻把目标设备设为当前设备,否则 startConnect 会因为没有 savedMac 直接返回
        if (savedMac != addr) {
            savedMac = addr
            val nm = try { device.name } catch (e: SecurityException) { null }
            savedName = nm?.takeIf { it.isNotBlank() } ?: savedName
            prefs.edit().putString(KEY_MAC, addr).putString(KEY_NAME, savedName ?: "").apply()
        }
        pendingSaveMac = addr
        val shownName = displayName(savedName, addr)
        logEvent("手动选择设备 $addr name=$shownName")
        startConnect("手动选择", addr)
    }

    // GATT 回调

    private val gattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            logEvent("onConnectionStateChange status=$status newState=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected = true
                step = Step.CONNECTED
                stopReconnectScan()
                releaseHintCount = 0
                stopAutoWait()
        
                // 1. 检查配对状态(设备来自已配对列表,应为 BONDED)
                val bondState = g.device.bondState
                logEvent("配对状态 ${bondName(bondState)}")
                if (bondState != BluetoothDevice.BOND_BONDED) {
                    logEvent("警告:配对未完成,但 LE 连接已建立,继续")
                }

                // 2. 请求 MTU
                step = Step.MTU
                enterPhase(Phase.MTU)
                val ok = g.requestMtu(MTU_TARGET)
                logEvent("请求 MTU=$MTU_TARGET 返回=$ok")

                // c. 请求 2M PHY
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    // setPreferredPhy 返回 Unit(抛 IllegalArgumentException 表示不合法)
                    try {
                        g.setPreferredPhy(
                            BluetoothDevice.PHY_LE_2M_MASK,
                            BluetoothDevice.PHY_LE_2M_MASK,
                            BluetoothDevice.PHY_OPTION_NO_PREFERRED
                        )
                        optPhy = "已请求 2M,等回调"
                        logEvent("2M PHY 已请求")
                    } catch (e: IllegalArgumentException) {
                        optPhy = "请求异常"
                        Log.e(TAG, "setPreferredPhy 失败", e)
                    }
                } else {
                    optPhy = "系统版本不支持"
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val wasConnected = connected
                connected = false
                step = Step.IDLE
                // 优雅退出时通知 close 可以继续
                disconnectLatch?.let { it.countDown(); disconnectLatch = null }

                if (status != BluetoothGatt.GATT_SUCCESS) {
                    lastFailCode = "status $status"
                    logEvent("断开带错误码 status=$status")
                }

                if (userDisconnected || savedMac == null) {
                    cancelPhaseTimeout()
                    phase = Phase.IDLE
                    if (!keepGattAlive) {
                        try { g.close() } catch (e: SecurityException) {}
                    }
                    runOnUiThread {
                        root.statusBar.link = StatusBarView.Link.NONE
                        root.lcd.state = LcdView.State.OFF
                    }
                    return
                }

                if (autoWaitActive && status == BluetoothGatt.GATT_SUCCESS) {
                    // autoConnect 模式下的普通断开:继续等,不打断
                    logEvent("autoConnect 等待中,连接断开,继续等")
                    return
                }

                if (phase == Phase.READY) {
                    // 已就绪后意外断开:从头重来
                    logEvent("就绪后断开,准备重连")
                    uiHandler.post {
                        root.statusBar.link = StatusBarView.Link.SEARCHING
                        root.lcd.state = LcdView.State.BOOT
                    }
                    uiHandler.postDelayed({ startConnect("就绪后断开") }, 500)
                } else {
                    // 连接过程中的失败:交给阶段机
                    onPhaseFailure("连接断开", status)
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            bleMtu = mtu
            logEvent("MTU 结果 mtu=$mtu status=${statusName(status)}")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onPhaseFailure("MTU 失败", status)
                return
            }
            if (phase != Phase.MTU) return

            step = Step.SERVICES
            enterPhase(Phase.SERVICES)
            logEvent("开始 discoverServices")
            g.discoverServices()
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            logEvent("服务发现 status=${statusName(status)}")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onPhaseFailure("服务发现失败", status)
                return
            }
            val service = g.getService(SERIAL_SERVICE) ?: run {
                onPhaseFailure("找不到串口服务", 0)
                return
            }
            txChar = service.getCharacteristic(TX_CHAR)
            rxChar = service.getCharacteristic(RX_CHAR)
            overflowChar = service.getCharacteristic(OVERFLOW_CHAR)
            logEvent("特征 TX=${txChar != null} RX=${rxChar != null} OVERFLOW=${overflowChar != null}")

            // 读出并固定显示三个特征的属性(由 updateCountersUi 统一刷新,含优化项状态)
            logEvent("属性 RX=${propsString(rxChar)} TX=${propsString(txChar)} 流控=${propsString(overflowChar)}")

            // a. 判断 TX 是否支持 write-no-response
            txSupportsNoResponse = txChar?.let {
                it.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
            } ?: false
            optNoResponse = if (txSupportsNoResponse) "TX 支持" else "TX 不支持"

            // b. 服务发现完成后再请求一次高速连接
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            optPriority = "已请求(服务发现后)"
            logEvent("再次请求 CONNECTION_PRIORITY_HIGH")

            // 3. 写 RX 的 CCCD 开启通知(按属性选值)
            val rx = rxChar ?: run { logEvent("RX 特征缺失,中止"); return }
            g.setCharacteristicNotification(rx, true)
            val desc = rx.getDescriptor(CCCD) ?: run { logEvent("RX 无 CCCD,中止"); return }
            desc.value = cccdValue(rx)
            step = Step.RX_CCCD
            enterPhase(Phase.RX_CCCD)
            val ok = g.writeDescriptor(desc)
            logEvent("写 RX CCCD 值=${cccdValueName(desc.value)} 返回=$ok")
            if (!ok) {
                // GATT 忙或描述符无效:立刻报错,不干等 3 秒超时
                onPhaseFailure("写 RX CCCD 被拒绝(GATT 忙)", 0)
                return
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            val uuid = descriptor.characteristic.uuid
            logEvent("CCCD 写入 status=${statusName(status)} 特征=${uuid.toString().takeLast(8)}")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onPhaseFailure("订阅失败", status)
                return
            }

            when (step) {
                Step.RX_CCCD -> {
                    // 4. 读流控特征
                    step = Step.OVERFLOW_READ
                    val overflow = overflowChar ?: run { logEvent("流控特征缺失,直接就绪"); markReady(); return }
                    val ok = g.readCharacteristic(overflow)
                    logEvent("读流控特征 返回=$ok")
                }
                Step.OVERFLOW_CCCD -> {
                    enterPhase(Phase.STREAM)
                    markReady()
                }
                else -> {}
            }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS &&
                characteristic.uuid == GATT_DEVICE_NAME
            ) {
                onGattDeviceName(value)
            }
            handleRead(characteristic.uuid, status, value)
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS &&
                characteristic.uuid == GATT_DEVICE_NAME
            ) {
                onGattDeviceName(characteristic.value)
            }
            handleRead(characteristic.uuid, status, characteristic.value ?: ByteArray(0))
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleChanged(characteristic.uuid, value)
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            handleChanged(characteristic.uuid, characteristic.value ?: ByteArray(0))
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            logEvent("写入 status=${statusName(status)}")
            // A 项:按写入的消息类型记录
            markTapStage(writeLabel)
            if (shortEnqueueNanos != 0L && shortWriteDoneNanos == 0L) {
                shortWriteDoneNanos = System.nanoTime()
                segShortWriteMs = (shortWriteDoneNanos - shortEnqueueNanos) / 1_000_000
            }
            writeAck?.countDown()
        }

        /** c. PHY 更新结果 */
        override fun onPhyUpdate(g: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            val tx = phyName(txPhy)
            val rx = phyName(rxPhy)
            optPhy = "tx=$tx rx=$rx (${statusName(status)})"
            logEvent("PHY 更新 tx=$tx rx=$rx status=${statusName(status)}")
        }

        override fun onPhyRead(g: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            logEvent("PHY 读取 tx=${phyName(txPhy)} rx=${phyName(rxPhy)}")
        }
    }

    private fun phyName(phy: Int): String = when (phy) {
        BluetoothDevice.PHY_LE_1M -> "1M"
        BluetoothDevice.PHY_LE_2M -> "2M"
        BluetoothDevice.PHY_LE_CODED -> "CODED"
        else -> "0x%02X".format(phy)
    }

    @SuppressLint("MissingPermission")
    private fun handleRead(uuid: UUID, status: Int, value: ByteArray) {
        if (uuid == OVERFLOW_CHAR) {
            val remaining = if (value.size >= 4) ByteBuffer.wrap(value).int else -1
            logEvent("流控初始值=$remaining (${value.size} 字节, status=${statusName(status)})")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onPhaseFailure("读流控失败", status)
                return
            }
            if (value.size >= 4) {
                applyBuffer(remaining)
            }
            // 5. 开流控通知
            if (step == Step.OVERFLOW_READ) {
                val g = gatt ?: return
                val overflow = overflowChar ?: run { markReady(); return }
                g.setCharacteristicNotification(overflow, true)
                val desc = overflow.getDescriptor(CCCD)
                if (desc == null) {
                    logEvent("流控无 CCCD,直接就绪")
                    markReady()
                    return
                }
                desc.value = cccdValue(overflow)
                step = Step.OVERFLOW_CCCD
                enterPhase(Phase.OVERFLOW_CCCD)
                val ok = g.writeDescriptor(desc)
                logEvent("写流控 CCCD 值=${cccdValueName(desc.value)} 返回=$ok")
                if (!ok) {
                    onPhaseFailure("写流控 CCCD 被拒绝(GATT 忙)", 0)
                    return
                }
            }
        }
    }

    private fun handleChanged(uuid: UUID, value: ByteArray) {
        when (uuid) {
            RX_CHAR -> {
                if (notifyAtNanos == 0L) notifyAtNanos = System.nanoTime()
                if (SessionLog.enabled) SessionLog.line("NOTIFY ${value.size} 字节")
                if (firstNotifyTime == 0L) {
                    firstNotifyTime = System.currentTimeMillis()
                    logEvent("首次收到通知 ${value.size} 字节")
                }
                if (shortEnqueueNanos != 0L && firstNotifyNanos == 0L) {
                    firstNotifyNanos = System.nanoTime()
                    segNotifyMs = if (shortWriteDoneNanos != 0L)
                        (firstNotifyNanos - shortWriteDoneNanos) / 1_000_000
                    else -1L
                }
                totalReceivedBytes += value.size
                frameAccumulator.feed(value)
            }
            OVERFLOW_CHAR -> {
                if (value.size >= 4) {
                    applyBuffer(ByteBuffer.wrap(value).int)
                }
            }
        }
    }

    /**
     * 按 已保存名字 -> adapter 名字 -> GATT 0x2A00 -> "未命名设备" 的顺序,
     * 刷新并落盘设备名,同时更新状态条。
     */
    @SuppressLint("MissingPermission")
    private fun saveDeviceName(mac: String) {
        val fresh = gatt?.device?.let {
            try { it.name } catch (e: SecurityException) { null }
        }
        val fromAdapter = try {
            btAdapter()?.getRemoteDevice(mac)?.name
        } catch (e: SecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
        val finalName = fresh?.takeIf { it.isNotBlank() }
            ?: fromAdapter?.takeIf { it.isNotBlank() }
            ?: gattDeviceName?.takeIf { it.isNotBlank() }
            ?: savedName?.takeIf { it.isNotBlank() }
            ?: UNNAMED_DEVICE

        prefs.edit().putString(KEY_MAC, mac).putString(KEY_NAME, finalName).apply()
        savedMac = mac
        savedName = finalName
        pendingSaveMac = null
        pendingSaveName = null
        uiHandler.post {
            root.statusBar.deviceName = finalName
            root.statusBar.deviceMac = mac
        }
        logEvent("设备名刷新 = $finalName")
    }

    /** 读 GATT 通用访问服务 0x2A00(设备名特征) */
    @SuppressLint("MissingPermission")
    private fun readGattDeviceName() {
        val g = gatt ?: return
        try {
            val svc = g.getService(GATT_GENERIC_ACCESS)
            val ch = svc?.getCharacteristic(GATT_DEVICE_NAME)
            if (ch != null) g.readCharacteristic(ch)
        } catch (e: SecurityException) {
            // 没权限就算了,后面还有 "未命名设备" 兜底
        }
    }

    /** 0x2A00 读回来的值 */
    private fun onGattDeviceName(value: ByteArray?) {
        val name = value?.let {
            String(it, Charsets.UTF_8).trim().trimEnd('\u0000')
        }
        if (!name.isNullOrBlank()) {
            gattDeviceName = name
            val mac = savedMac ?: return
            saveDeviceName(mac)
        }
    }

    @SuppressLint("MissingPermission")
    private fun markReady() {
        step = Step.READY
        round = 0
        releaseHintCount = 0
        lastFailCode = ""
        stopAutoWait()
        // 记录"启动到就绪"耗时
        if (connectStartNanos > 0L && readyElapsedMs < 0) {
            readyElapsedMs = (System.nanoTime() - connectStartNanos) / 1_000_000
            metric("METRIC ready=$readyElapsedMs strategy=${strategyName()}")
        }
        logEvent("就绪 GATT-ready, MTU=$bleMtu, noRsp=$txSupportsNoResponse")
        logEvent("发送开始屏幕流")

        // GATT 就绪(通知都开好)= 连接确认,这时保存设备
        pendingSaveMac?.let { mac ->
            // 每次就绪都用当前真实名字刷新
            saveDeviceName(mac)
            logEvent("设备已保存 $mac")
        }
        // 就算这次不是新设备(冷启动自动重连),也要刷新名字
        if (pendingSaveMac == null) {
            val mac = savedMac
            if (mac != null) saveDeviceName(mac)
        }
        runOnUiThread {
            root.statusBar.link = StatusBarView.Link.READY
            root.lcd.state = LcdView.State.READY
            root.connectHint.setText("")
            root.statusBar.hintText = ""
        }

        startDecodeThread()
        startWriterThread()
        enqueue("开始屏幕流", FlipperProto.encodeStartScreenStream(commandId.getAndIncrement()))

        // 首帧阶段独立超时 3 秒;超时由已有看门狗重发开始请求
        enterPhase(Phase.FIRST_FRAME)
        scheduleFrameWatchdog(1)
        // 名字兜底:只有连名字都没有时才读 0x2A00,且放在所有 GATT 操作之后
        if (savedName == null || savedName == UNNAMED_DEVICE) {
            uiHandler.postDelayed({ readGattDeviceName() }, 1500)
        }

        // b. READY 后 2 秒再请求一次高速连接
        uiHandler.postDelayed({
            gatt?.let {
                @SuppressLint("MissingPermission")
                val ok = it.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                optPriority = "已请求(READY+2s) 返回=$ok"
                logEvent("READY+2s 请求 HIGH 返回=$ok")
            }
        }, 2000)
    }

    // 首帧看门狗

    private fun scheduleFrameWatchdog(attempt: Int) {
        if (attempt > 2) return
        uiHandler.postDelayed({
            if (step != Step.READY) return@postDelayed
            if (decodedFrames > 0) return@postDelayed
            logEvent("首帧超时,重发开始请求(第 $attempt 次)")
            enqueue("停止屏幕流", FlipperProto.encodeStopScreenStream(commandId.getAndIncrement()))
            uiHandler.postDelayed({
                if (step == Step.READY && decodedFrames == 0) {
                    enqueue("开始屏幕流", FlipperProto.encodeStartScreenStream(commandId.getAndIncrement()))
                }
            }, 120)
            scheduleFrameWatchdog(attempt + 1)
        }, 2000)
    }

    // 流控

    private fun applyBuffer(remaining: Int) {
        synchronized(flowLock) {
            remainingBuffer = remaining
            bufferKnown = true
            flowLock.notifyAll()
        }
        updateCountersUi()
    }

    // 事件/计数

    private fun logEvent(msg: String) {
        if (SessionLog.enabled) SessionLog.line(msg)
        // 绝不在蓝牙回调线程里做文件 IO:只入队,由 trace 线程批量写盘
        val ms = (System.nanoTime() - appStartNanos) / 1_000_000
        traceQueue.offer("[$ms] $msg")
        if (root.diag.expanded) {
            uiHandler.post { root.diag.addLine(msg) }
        }
    }

    /** trace 队列 + 专用写盘线程(批量,不阻塞蓝牙回调) */
    private val traceQueue = java.util.concurrent.ArrayBlockingQueue<String>(8192)
    @Volatile private var traceThread: Thread? = null

    private fun startTraceThread() {
        if (traceThread?.isAlive == true) return
        val t = Thread {
            val sb = StringBuilder()
            while (true) {
                try {
                    val first = traceQueue.take()
                    sb.setLength(0)
                    sb.append(first).append((10).toChar())
                    var n = 0
                    while (n < 511) {
                        val more = traceQueue.poll() ?: break
                        sb.append(more).append((10).toChar())
                        n++
                    }
                    try {
                        val f = java.io.File(filesDir, "trace.txt")
                        if (f.length() > 512_000) f.delete()
                        f.appendText(sb.toString())
                    } catch (e: Exception) {
                        // 落盘失败不影响连接
                    }
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        t.isDaemon = true
        t.name = "trace-writer"
        traceThread = t
        t.start()
    }

    /** 诊断文字最多每 250ms 更新一次 */
    private fun updateCountersUi() {
        val now = System.currentTimeMillis()
        if (now - lastDiagUpdate < 250) return
        lastDiagUpdate = now

        val avgAll = if (latencyHistory.isEmpty()) -1L else latencyHistory.average().toLong()
        val counterLine =
            "已发 $requestsSent · 收 $totalReceivedBytes 字节 · 帧 $decodedFrames · buffer $remainingBuffer"

        uiHandler.post {
            // 状态条只显示近 10 次平均
            root.statusBar.latText = if (avgAll < 0) "" else "LAT ${avgAll}ms"
        }
        // 最近一次延迟、计数、优化项细节都进诊断面板
        if (lastLatencyMs >= 0) {
            uiHandler.post {
                root.diag.addLine(
                    "最近 ${lastLatencyMs}ms · 平均 ${if (avgAll < 0) "-" else "${avgAll}ms"} · 间隔 ${lastIntervalMs}ms"
                )
                root.diag.addLine("分段: SHORT写入 ${segShortWriteMs}ms")
                root.diag.addLine("      写入→通知 ${segNotifyMs}ms")
                root.diag.addLine("      通知→解码 ${segDecodeMs}ms")
                root.diag.addLine("      解码→绘制 ${segDrawMs}ms")
                // 最近 10 次“通知到达 -> 绘制完成”
                val nt: List<Long> = synchronized(notifyToDraw) { notifyToDraw.toList() }
                if (nt.isNotEmpty()) {
                    root.diag.addLine(
                        "通知→绘制 近${nt.size}次: " +
                            "均${nt.average().toLong()}ms 最大${nt.max()}ms"
                    )
                }
                val ts: List<LongArray> = synchronized(tapSamples) { tapSamples.toList() }
                if (ts.isNotEmpty()) {
                    val press = ts.map { it[0] }
                    val shortt = ts.map { it[1] }
                    val frame = ts.map { it[2] }
                    root.diag.addLine(
                        "点按${ts.size}次 PRESS均${press.average().toLong()}/max${press.max()} " +
                            "SHORT均${shortt.average().toLong()}/max${shortt.max()}"
                    )
                    root.diag.addLine(
                        "首帧均${frame.average().toLong()}/max${frame.max()}"
                    )
                }
                root.diag.addLine(counterLine)
                root.diag.addLine(
                    "PHY=$optPhy · 优先级=$optPriority · 按键noRsp=$optNoResponse"
                )
                root.diag.addLine(propsLine())
            }
        }
    }

    /** 三个特征的属性 */
    private fun propsLine(): String {
        return if (rxChar == null) "特征属性: 未连接" else
            "属性 RX=${propsString(rxChar)}\n      TX=${propsString(txChar)}\n      流控=${propsString(overflowChar)}"
    }

    private fun bondName(s: Int): String = when (s) {
        BluetoothDevice.BOND_NONE -> "NONE"
        BluetoothDevice.BOND_BONDING -> "BONDING"
        BluetoothDevice.BOND_BONDED -> "BONDED"
        else -> "?$s"
    }

    /** 特征属性 → 名称 + 十六进制 */
    private fun propsString(char: BluetoothGattCharacteristic?): String {
        if (char == null) return "null"
        val p = char.properties
        val names = mutableListOf<String>()
        if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) names += "READ"
        if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) names += "WRITE"
        if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) names += "WRITE_NO_RESPONSE"
        if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) names += "NOTIFY"
        if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) names += "INDICATE"
        return "${names.joinToString("|")} (0x%02X)".format(p)
    }

    /** 按属性选 CCCD 值:有 INDICATE 写 02 00,否则写 01 00 */
    private fun cccdValue(char: BluetoothGattCharacteristic): ByteArray {
        return if (char.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        }
    }

    private fun cccdValueName(value: ByteArray): String =
        if (value.size >= 2 && value[0] == 0x02.toByte()) "02 00 (INDICATION)"
        else if (value.size >= 2 && value[0] == 0x01.toByte()) "01 00 (NOTIFICATION)"
        else hex(value)

    private fun hex(bytes: ByteArray): String = bytes.joinToString(" ") { "%02X".format(it) }

    private fun keyName(key: Int): String = when (key) {
        FlipperProto.KEY_UP -> "UP"
        FlipperProto.KEY_DOWN -> "DOWN"
        FlipperProto.KEY_RIGHT -> "RIGHT"
        FlipperProto.KEY_LEFT -> "LEFT"
        FlipperProto.KEY_OK -> "OK"
        FlipperProto.KEY_BACK -> "BACK"
        else -> "KEY$key"
    }

    private fun typeName(type: Int): String = when (type) {
        FlipperProto.TYPE_PRESS -> "PRESS"
        FlipperProto.TYPE_RELEASE -> "RELEASE"
        FlipperProto.TYPE_SHORT -> "SHORT"
        FlipperProto.TYPE_LONG -> "LONG"
        FlipperProto.TYPE_REPEAT -> "REPEAT"
        else -> "TYPE$type"
    }

    private fun statusName(status: Int): String = when (status) {
        BluetoothGatt.GATT_SUCCESS -> "SUCCESS"
        BluetoothGatt.GATT_FAILURE -> "FAILURE"
        BluetoothGatt.GATT_WRITE_NOT_PERMITTED -> "WRITE_NOT_PERMITTED"
        else -> "code=$status"
    }


    /** A 项:根据写完成的消息类型推进分段计时 */
    private fun markTapStage(label: String) {
        if (tapState == 1 && label.contains("PRESS")) {
            tapPressDoneNanos = System.nanoTime()
            tapState = 2
        } else if (tapState == 2 && label.contains("SHORT")) {
            tapShortDoneNanos = System.nanoTime()
            tapState = 3
            // 等首帧
        }
    }

    /** A 项:首帧解码完成时收尾 */
    private fun onTapFirstFrame() {
        if (tapState != 3) return
        val now = System.nanoTime()
        tapFirstFrameNanos = now
        tapState = 4
        val d0 = tapDownNanos
        if (d0 == 0L) return
        val sample = longArrayOf(
            (tapPressDoneNanos - d0) / 1_000_000,
            (tapShortDoneNanos - d0) / 1_000_000,
            (now - d0) / 1_000_000
        )
        synchronized(tapSamples) {
            tapSamples.addLast(sample)
            while (tapSamples.size > 200) tapSamples.removeFirst()
        }
    }

    // 串行发送

    private fun startWriterThread() {
        if (writerThread?.isAlive == true) return
        writerThread = Thread {
            while (connected) {
                val msg = writeQueue.poll()
                val msg2 = msg ?: takeRepeat()
                if (msg2 != null) {
                    sendFrameSerialized(msg2)
                } else {
                    try {
                        Thread.sleep(5)
                    } catch (e: InterruptedException) {
                        return@Thread
                    }
                }
            }
        }.apply { name = "ble-writer"; start() }
    }

    private fun enqueue(label: String, frame: ByteArray, isKey: Boolean = false, isRepeat: Boolean = false) {
        requestsSent++
        if (SessionLog.enabled) SessionLog.line("REQ #$requestsSent $label  ${SessionLog.hex(frame)}")
        if (isRepeat) {
            // REPEAT 只保留最新一条,旧的直接丢弃
            pendingRepeat = OutMsg(label, frame, isKey, isRepeat = true)
        } else {
            // 非 REPEAT 入队前,先清掉排队中的按键积压(避免过期按键)
            writeQueue.add(OutMsg(label, frame, isKey))
        }
        updateCountersUi()
    }

    /** 取出待发 REPEAT(有按键优先时由调用方先 poll writeQueue) */
    private fun takeRepeat(): OutMsg? {
        val r = pendingRepeat ?: return null
        pendingRepeat = null
        return r
    }

    /** 松手:丢弃所有待发的 REPEAT */
    private fun clearPendingRepeat() {
        pendingRepeat = null
    }

    /** 按键按下时记录时刻,用于算到下一帧的延迟 */
    private fun markPressSent() {
        pressAtNanos = System.nanoTime()
    }

    private fun recordSent(label: String, chunk: ByteArray) {
        uiHandler.post { root.diag.addLine("发送 $label: ${hex(chunk)}") }
    }

    // 后台解码

    private fun startDecodeThread() {
        if (decodeThread?.isAlive == true) return
        decodeThread = Thread {
            while (connected) {
                var frame: ByteArray? = null
                synchronized(decodeLock) {
                    frame = pendingFrame
                    pendingFrame = null
                }
                if (frame != null) {
                    decodeLatest(frame!!)
                } else {
                    try {
                        Thread.sleep(2)
                    } catch (e: InterruptedException) {
                        return@Thread
                    }
                }
            }
        }.apply { name = "frame-decode"; start() }
    }

    /** 只保留最新一帧,旧的直接丢弃 */
    private fun submitFrame(bytes: ByteArray) {
        synchronized(decodeLock) {
            pendingFrame = bytes
        }
    }

    private fun decodeLatest(bytes: ByteArray) {
        val resp = try {
            FlipperProto.decodeResponse(bytes)
        } catch (e: Exception) {
            Log.e(TAG, "解码异常", e)
            return
        } ?: return

        val frame = resp.screenFrame
        if (frame == null) {
            if (SessionLog.enabled && decodedMessages < 30) {
                SessionLog.line("MSG #$decodedMessages 无 screenFrame cmdId=${resp.commandId}")
            }
            return
        }
        val expected = LcdView.W * LcdView.H / 8
        if (frame.data.size != expected) {
            if (SessionLog.enabled && decodedFrames == 0 && decodedMessages < 30) {
                SessionLog.line("FRAME 尺寸=${frame.data.size} 期望=$expected orientation=${frame.orientation}")
            }
            return
        }

        // 解码到复用的 bitmap(后台线程)
        root.lcd.pushFrame(frame.data, frame.orientation)
        // 眼镜已连上时把这一帧交给发送线程(只保留最新一帧 + 15 帧/秒上限)
        if (::glass.isInitialized) glass.offerFrame(frame.data, frame.orientation)
        if (shortEnqueueNanos != 0L && decodeDoneNanos == 0L) {
            decodeDoneNanos = System.nanoTime()
            segDecodeMs = if (firstNotifyNanos != 0L)
                (decodeDoneNanos - firstNotifyNanos) / 1_000_000 else -1L
        }

        val now = System.nanoTime()
        decodedFrames++
        frameCount++
        // 记录"启动到第一帧"耗时
        if (firstFrameElapsedMs < 0 && connectStartNanos > 0L) {
            firstFrameElapsedMs = (now - connectStartNanos) / 1_000_000
            metric("METRIC firstFrame=$firstFrameElapsedMs strategy=${strategyName()}")
            enterPhase(Phase.READY)
            autoWaitActive = false
            uiHandler.post {
                root.statusBar.link = StatusBarView.Link.READY
                root.connectHint.setText("")
                setError("")
            }
        }
        onTapFirstFrame()

        // 帧间隔
        if (lastFrameAtNanos != 0L) {
            lastIntervalMs = (now - lastFrameAtNanos) / 1_000_000
        }
        lastFrameAtNanos = now

        // 延迟:PRESS 写入时刻 -> 这一帧解码完成
        val pressAt = pressAtNanos
        if (pressAt != 0L) {
            val ms = (now - pressAt) / 1_000_000
            lastLatencyMs = ms
            latencyHistory.addLast(ms)
            while (latencyHistory.size > 10) latencyHistory.removeFirst()
            pressAtNanos = 0L
        }

        // 每帧最多刷新一次界面
        uiHandler.post {
            root.lcd.invalidate()
            val now2 = System.nanoTime()
            if (shortEnqueueNanos != 0L && drawDoneNanos == 0L) {
                drawDoneNanos = now2
                segDrawMs = if (decodeDoneNanos != 0L)
                    (drawDoneNanos - decodeDoneNanos) / 1_000_000 else -1L
            }
            val na = notifyAtNanos
            if (na != 0L) {
                synchronized(notifyToDraw) {
                    notifyToDraw.addLast((now2 - na) / 1_000_000)
                    while (notifyToDraw.size > 10) notifyToDraw.removeFirst()
                }
                notifyAtNanos = 0L
            }
            updateCountersUi()
        }
        updateCountersUi()
    }


    @SuppressLint("MissingPermission")
    private fun sendFrameSerialized(msg: OutMsg) {
        val frame = msg.bytes
        val chunkSize = (bleMtu - 3).coerceAtLeast(20)
        // a. 按键用 no-response(不回 RPC 应答,但仍等 onCharacteristicWrite)
        val noResponse = msg.isKey && txSupportsNoResponse
        var offset = 0
        while (offset < frame.size && connected) {
            val end = (offset + chunkSize).coerceAtMost(frame.size)
            val chunk = frame.copyOfRange(offset, end)

            if (!noResponse) {
                // no-response 模式不消耗 Flipper 的 RX buffer,只有写入模式才占流控额度
                synchronized(flowLock) {
                    while (bufferKnown && remainingBuffer < chunk.size && connected) {
                        try {
                            flowLock.wait(1000)
                        } catch (e: InterruptedException) {
                            return
                        }
                    }
                    if (bufferKnown) remainingBuffer -= chunk.size
                }
            }

            val latch = CountDownLatch(1)
            writeAck = latch
            txChar!!.writeType =
                if (noResponse) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            txChar!!.value = chunk
            writeLabel = msg.label
            val ok = gatt?.writeCharacteristic(txChar!!) ?: false
            if (SessionLog.enabled) {
                SessionLog.line("WRITE ${msg.label} ok=$ok ${SessionLog.hex(chunk)}")
            }
            if (ok) {
                try {
                    latch.await(2000, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    return
                }
            }
            offset = end
        }
    }

    // 屏幕流 / 按键

    private fun sendStopStream() {
        enqueue("停止屏幕流", FlipperProto.encodeStopScreenStream(commandId.getAndIncrement()))
    }

    /**
     * 按键时序,照官方 FlipperButtonRepository.pressOnButton:
     *   PRESS -> type -> RELEASE(等回应)
     * 官方 UI 的点击传 SHORT,长按传 LONG,没有 REPEAT。
     * 我们按用户要求补 REPEAT,间隔沿用固件的长按重复周期(150ms)。
     */
    /** 兜底:没有经过 onPressDown/onPressUp 的调用方 */
    private fun sendTapKey(key: Int) {
        sendKeyDown(key)
        sendKeyUp(key)
    }

    private fun sendKey(key: Int, type: Int) {
        if (step != Step.READY) {
            if (!connected) setError("尚未连接设备")
            return
        }
        setError("")
        val kn = keyName(key)
        // 延迟从触发动作的那条消息(SHORT/LONG)写入时刻算起
        if (type != FlipperProto.TYPE_PRESS) {
            markPressSent()
            shortEnqueueNanos = System.nanoTime()
            shortWriteDoneNanos = 0L
            firstNotifyNanos = 0L
            decodeDoneNanos = 0L
            drawDoneNanos = 0L
        }
        enqueue("按键 $kn PRESS", FlipperProto.encodeSendInputEvent(commandId.getAndIncrement(), key, FlipperProto.TYPE_PRESS), isKey = true)
        enqueue("按键 $kn ${typeName(type)}", FlipperProto.encodeSendInputEvent(commandId.getAndIncrement(), key, type), isKey = true)
        enqueue("按键 $kn RELEASE", FlipperProto.encodeSendInputEvent(commandId.getAndIncrement(), key, FlipperProto.TYPE_RELEASE), isKey = true)
    }

    /** 按下:立刻发 PRESS(长按和点按都要先有 PRESS) */
    private fun sendKeyDown(key: Int) {
        if (step != Step.READY) return
        // A 项:记录这次点按的起点
        tapDownNanos = System.nanoTime()
        tapPressDoneNanos = 0L
        tapShortDoneNanos = 0L
        tapFirstFrameNanos = 0L
        tapState = 1
        setError("")
        pressedKey = key
        val kn = keyName(key)
        markPressSent()
        shortEnqueueNanos = System.nanoTime()
        shortWriteDoneNanos = 0L
        firstNotifyNanos = 0L
        decodeDoneNanos = 0L
        drawDoneNanos = 0L
        enqueue("按键 $kn PRESS", FlipperProto.encodeSendInputEvent(commandId.getAndIncrement(), key, FlipperProto.TYPE_PRESS), isKey = true)
    }

    /** 长按触发:PRESS 已在按下时发出,这里补 LONG 并开始 REPEAT */
    private fun sendKeyLong(key: Int) {
        if (step != Step.READY) return
        if (repeatKey == key) return   // 已经在重复中
        val kn = keyName(key)
        enqueue("按键 $kn LONG", FlipperProto.encodeSendInputEvent(commandId.getAndIncrement(), key, FlipperProto.TYPE_LONG), isKey = true)
        startRepeat(key)
    }

    /** 松手:长按发 RELEASE,点按发 SHORT + RELEASE */
    private fun sendKeyUp(key: Int) {
        val wasLong = repeatKey == key
        stopRepeat()
        clearPendingRepeat()
        repeatKey = -1
        pressedKey = -1
        if (step != Step.READY) return
        val kn = keyName(key)
        if (wasLong) {
            // 长按:PRESS 已在按下时发出,LONG/REPEAT 已发过,这里只补 RELEASE
            enqueue("按键 $kn RELEASE", FlipperProto.encodeSendInputEvent(commandId.getAndIncrement(), key, FlipperProto.TYPE_RELEASE), isKey = true)
        } else {
            // 点按:PRESS 已在按下时发出,补 SHORT + RELEASE
            enqueue("按键 $kn SHORT", FlipperProto.encodeSendInputEvent(commandId.getAndIncrement(), key, FlipperProto.TYPE_SHORT), isKey = true)
            enqueue("按键 $kn RELEASE", FlipperProto.encodeSendInputEvent(commandId.getAndIncrement(), key, FlipperProto.TYPE_RELEASE), isKey = true)
        }
    }

    @Volatile private var pressedKey = -1

    // 长按重复
    @Volatile private var repeatKey = -1
    private var repeatRunnable: Runnable? = null

    private fun startRepeat(key: Int) {
        repeatKey = key
        // c 组对照:临时关闭 REPEAT
        if (REPEAT_DISABLED) return
        val r = object : Runnable {
            override fun run() {
                if (step != Step.READY || repeatKey != key) return
                val kn = keyName(key)
                enqueue(
                    "按键 $kn REPEAT",
                    FlipperProto.encodeSendInputEvent(commandId.getAndIncrement(), key, FlipperProto.TYPE_REPEAT),
                    isKey = true,
                    isRepeat = true
                )
                uiHandler.postDelayed(this, REPEAT_INTERVAL_MS)
            }
        }
        repeatRunnable = r
        uiHandler.postDelayed(r, REPEAT_INTERVAL_MS)
        logEvent("开始 REPEAT 间隔=${REPEAT_INTERVAL_MS}ms")
    }

    private fun stopRepeat() {
        repeatRunnable?.let { uiHandler.removeCallbacks(it) }
        repeatRunnable = null
    }

    /** 累加器切出完整帧后,只把最新一帧交给后台解码线程 */
    private fun onFrameDecoded(bytes: ByteArray) {
        decodedMessages++
        submitFrame(bytes)
    }

    override fun onStop() {
        super.onStop()
        // 后台不扫描,不耗电
        stopReconnectScan()
    }

    override fun onStart() {
        super.onStart()
        // 回到前台:如果还没连上且有保存设备,重新开始扫描
        if (!connected && savedMac != null && !userDisconnected) {
            startReconnectScan()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // 退出应用时把眼镜会话关掉,否则眼镜会停在最后一帧、退不出去
        if (::glass.isInitialized) {
            try {
                glass.disconnect()
                logEvent("退出:已关闭眼镜会话")
            } catch (t: Throwable) {
                Log.w(TAG, "关闭眼镜会话失败: ${t.javaClass.simpleName}")
            }
        }
        // 优雅退出:先发"停止屏幕流",再 disconnect,等断开回调(最多 500ms),最后 close
        if (step == Step.READY) {
            enqueue("停止屏幕流", FlipperProto.encodeStopScreenStream(commandId.getAndIncrement()))
            try {
                Thread.sleep(150)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        cancelPhaseTimeout()
        stopAutoWait()
        stopReconnectScan()
        btReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: Exception) {
                Log.e(TAG, "注销蓝牙广播失败", e)
            }
        }
        btReceiver = null
        connected = false

        // 主动退出 -> 允许销毁 gatt
        keepGattAlive = false
        val g = gatt
        gatt = null
        if (g != null) {
            gracefulClose(g)
        }
    }

    /**
     * 优雅关闭:disconnect -> 等断开回调(最多 500ms)-> close。
     * 断开回调本身也在主线程链上,所以这里用工作线程等,避免阻塞 UI。
     */
    private fun gracefulClose(g: BluetoothGatt) {
        val latch = java.util.concurrent.CountDownLatch(1)
        disconnectLatch = latch
        try {
            @SuppressLint("MissingPermission")
            run { g.disconnect() }
        } catch (e: SecurityException) {
            // 没权限就直接 close
            try { g.close() } catch (e2: SecurityException) {}
            return
        }
        try {
            latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        disconnectLatch = null
        try {
            g.close()
        } catch (e: SecurityException) {}
    }

    /** 断开回调用它通知 gracefulClose 可以收尾了 */
    @Volatile private var disconnectLatch: java.util.concurrent.CountDownLatch? = null
}
