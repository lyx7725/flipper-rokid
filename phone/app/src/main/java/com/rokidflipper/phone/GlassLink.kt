package com.rokidflipper.phone

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.util.Log
import com.rokid.cxr.Caps
import com.rokid.cxr.session.AiInterceptMode
import com.rokid.cxr.session.AuthResult
import com.rokid.cxr.session.CloseReason
import com.rokid.cxr.session.CxrSession
import com.rokid.cxr.session.CxrSessionManager
import com.rokid.cxr.session.GlassPermission
import com.rokid.cxr.session.ICustomCmdSessionCallback
import com.rokid.cxr.session.ISessionLifecycleCbk
import com.rokid.cxr.session.PausedReason
import com.rokid.cxr.session.RokidAppStatus
import com.rokid.cxr.session.SessionConfig
import com.rokid.cxr.session.SessionErrorCode
import com.rokid.cxr.session.SessionTimeouts
import com.rokid.cxr.session.SessionType
import com.rokid.cxr.session.TerminatingReason

/**
 * 手机端 CXR-L 会话(把画面推给眼镜、收眼镜的按键)。
 *
 * 生命周期:
 *   检查 Rokid AI App → 取令牌(没有就 requestAuthorization)→ create(CUSTOM_APP) → 注册回调 → connect
 * 注意:回调一定要在 connect 之前注册,否则会漏掉最早的 SDK 回调。
 *
 * 令牌只落在应用私有 SharedPreferences 里,任何日志都不打印令牌内容。
 */
class GlassLink(
    private val activity: Activity,
    private val onState: (State, String) -> Unit,
    private val onGlassKey: (String, String) -> Unit,
) {

    enum class State { DISCONNECTED, AUTHORIZING, CONNECTING, CONNECTED, PAUSED, FAILED }

    companion object {
        private const val TAG = "GlassLink"
        private const val PREF = "roku_flipper"
        private const val KEY_TOKEN = "glass_token"
        private const val KEY_MIRROR = "glass_mirror"
        private const val KEY_INVERT = "glass_invert"

        /** 手机→眼镜的画面通道 */
        const val CHANNEL_FRAME = "rk_custom_client"

        /** 手机→眼镜的配置通道(反相开关等,与画面帧分开) */
        const val CHANNEL_CFG = "rk_custom_cfg"

        /** 眼镜→手机的按键通道 */
        const val CHANNEL_KEY = "rk_custom_key"

        private const val GLASS_PKG = "com.rokidflipper.glass"
        private const val GLASS_ACT = "com.rokidflipper.glass.MainActivity"

        /** 最高 15 帧/秒 */
        private const val MIN_FRAME_INTERVAL_MS = 66L
    }

    @Volatile
    var state: State = State.DISCONNECTED
        private set

    @Volatile
    var detail: String = ""
        private set

    @Volatile
    var framesSent: Int = 0
        private set

    private val ctx: Context = activity.applicationContext
    private val manager: CxrSessionManager by lazy { CxrSessionManager.getInstance(ctx) }
    private val prefs = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /** 镜像 Flipper 画面:关闭后不再转发帧,会话保持 */
    @Volatile
    var mirrorEnabled: Boolean = prefs.getBoolean(KEY_MIRROR, true)
        private set

    /** 反相显示:眼镜上背景发光、墨点位暗 */
    @Volatile
    var invertEnabled: Boolean = prefs.getBoolean(KEY_INVERT, true)
        private set

    @Volatile
    private var session: CxrSession? = null

    // 对外入口

    fun hasToken(): Boolean = !prefs.getString(KEY_TOKEN, null).isNullOrBlank()

    /** 菜单里点这一行:没连就连接,连上(或正在连)就断开 */
    fun toggle() {
        when (state) {
            State.CONNECTED, State.PAUSED, State.CONNECTING, State.AUTHORIZING -> disconnect()
            else -> connect()
        }
    }

    fun connect() {
        if (session != null) return
        // 1. Rokid AI App 是否安装 / 兼容(三种状态各自给中文提示)
        val installed = try {
            manager.isRokidAppInstalled(ctx)
        } catch (t: Throwable) {
            Log.e(TAG, "isRokidAppInstalled 失败", t)
            false
        }
        val status = try {
            manager.checkRokidAppCompatibility(ctx)
        } catch (t: Throwable) {
            Log.e(TAG, "checkRokidAppCompatibility 失败", t)
            null
        }
        when (status) {
            is RokidAppStatus.NotInstalled -> {
                setState(State.FAILED, "未安装 Rokid AI App")
                return
            }
            is RokidAppStatus.VersionTooLow -> {
                setState(State.FAILED, "Rokid AI App 版本过低")
                return
            }
            is RokidAppStatus.Compatible -> Unit
            else -> {
                if (!installed) {
                    setState(State.FAILED, "未安装 Rokid AI App")
                    return
                }
                setState(State.FAILED, "无法确认 Rokid AI App")
                return
            }
        }

        // 2. 取已保存的令牌,没有就授权
        val token = prefs.getString(KEY_TOKEN, null)
        if (token.isNullOrBlank()) requestAuth() else startSession(token)
    }

    fun disconnect() {
        val s = session
        // 先让眼镜清屏并退出,再关会话;否则眼镜会停在最后一帧
        sendEndToGlass()
        session = null
        stopSender()
        setState(State.DISCONNECTED)
        if (s != null) {
            stopHeartbeat()
            Thread {
                try {
                    Thread.sleep(700L)
                    sendEndToGlass()   // 通道会丢消息,补发一次
                    Thread.sleep(900L)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                try {
                    s.close()
                } catch (t: Throwable) {
                    Log.w(TAG, "close 失败: ${t.javaClass.simpleName}")
                }
            }.apply { name = "glass-close"; isDaemon = true }.start()
        }
    }

    /** 会话异常结束时自动重连(最多 2 次),避免眼镜那边一退出就再也连不上 */
    private var retryCount = 0

    private fun retryConnect(why: String) {
        if (retryCount >= 2) {
            Log.w(TAG, "$why,已达重试上限")
            return
        }
        retryCount++
        Log.i(TAG, "$why,${retryCount} 秒后自动重连(第 $retryCount 次)")
        Thread {
            try {
                Thread.sleep(2000L)
            } catch (e: InterruptedException) {
                return@Thread
            }
            if (state == State.DISCONNECTED || state == State.FAILED) connect()
        }.apply { name = "glass-retry"; isDaemon = true }.start()
    }

    /** 结束通知:反相关掉、镜像关掉、退出标志置 1 -> 眼镜清屏并退出 */
    private fun sendEndToGlass() {
        val s = session ?: return
        try {
            val caps = Caps().apply {
                writeInt32(if (invertEnabled) 1 else 0)
                writeInt32(0)   // 镜像关
                writeInt32(1)   // 退出
            }
            s.sendCustomCmd(CHANNEL_CFG, caps, ByteArray(0))
            Log.d(TAG, "已通知眼镜退出")
        } catch (t: Throwable) {
            Log.w(TAG, "通知眼镜退出失败: ${t.javaClass.simpleName}")
        }
    }

    /** 授权 Activity 的结果(有些机型回调不走 lambda,走 onActivityResult) */
    fun onActivityResult(resultCode: Int, data: Intent?): Boolean {
        if (state != State.AUTHORIZING) return false
        return try {
            handleAuthResult(manager.parseAuthorizationResult(resultCode, data))
            true
        } catch (t: Throwable) {
            Log.e(TAG, "parseAuthorizationResult 失败", t)
            false
        }
    }

    /** 画面帧:只保留最新一帧,由独立线程限速发送 */
    fun offerFrame(data: ByteArray, orientation: Int) {
        if (state != State.CONNECTED) return
        // 不管镜像开关,都留一份最新的,便于重新打开镜像时立刻补一帧
        lastFrameBytes = data.copyOf()
        lastOrientation = orientation
        if (!mirrorEnabled) return
        synchronized(frameLock) {
            latestFrame = data.copyOf()
            latestOrientation = orientation
            frameLock.notifyAll()
        }
    }

    /** 镜像开关:关掉后不再转发帧,会话保持不变 */
    fun setMirror(on: Boolean) {
        mirrorEnabled = on
        prefs.edit().putBoolean(KEY_MIRROR, on).apply()
        if (!on) {
            synchronized(frameLock) {
                latestFrame = null
            }
        }
        // 重新打开镜像:把最后一帧补发一次,否则要等 Flipper 下次刷新才有画面
        if (on) {
            val f = lastFrameBytes
            if (f != null && state == State.CONNECTED) {
                lastSentFrame = null
                synchronized(frameLock) {
                    latestFrame = f
                    latestOrientation = lastOrientation
                    frameLock.notifyAll()
                }
            }
        }
        // 立刻告诉眼镜:关镜像时要清掉最后一帧,别让它卡在画面上
        sendConfig()
    }

    /** 反相开关:立即通知眼镜 */
    fun setInvert(on: Boolean) {
        invertEnabled = on
        prefs.edit().putBoolean(KEY_INVERT, on).apply()
        sendConfig()
    }

    /** 把当前配置推给眼镜(每次会话启动后重发一次) */
    private fun sendConfig() {
        val s = session ?: return
        if (state != State.CONNECTED && state != State.PAUSED) return
        try {
            val caps = Caps().apply {
                writeInt32(if (invertEnabled) 1 else 0)   // 0: 反相
                writeInt32(if (mirrorEnabled) 1 else 0)   // 1: 镜像(0 = 清屏)
            }
            s.sendCustomCmd(CHANNEL_CFG, caps, ByteArray(0))
            Log.d(TAG, "已下发配置 invert=$invertEnabled mirror=$mirrorEnabled")
        } catch (t: Throwable) {
            Log.w(TAG, "下发配置失败: ${t.javaClass.simpleName}")
        }
    }

    // 授权

    private fun requestAuth() {
        setState(State.AUTHORIZING)
        try {
            manager.requestAuthorization(
                activity,
                listOf(GlassPermission.CAMERA, GlassPermission.MICROPHONE, GlassPermission.MEDIA),
            ) { result -> handleAuthResult(result) }
        } catch (t: Throwable) {
            Log.e(TAG, "requestAuthorization 失败", t)
            setState(State.FAILED, "发起授权失败")
        }
    }

    private fun handleAuthResult(result: AuthResult) {
        if (state != State.AUTHORIZING) return
        if (!result.isSuccess) {
            setState(State.FAILED, authErrText(result.errorCode))
            return
        }
        val token = result.token
        if (token.isNullOrBlank()) {
            setState(State.FAILED, "授权没有返回令牌")
            return
        }
        // 只写进应用私有存储,不打印
        prefs.edit().putString(KEY_TOKEN, token).apply()
        Log.i(TAG, "授权成功,令牌已保存(不打印内容)")
        startSession(token)
    }

    // 会话

    private fun startSession(token: String) {
        setState(State.CONNECTING)
        val config = try {
            SessionConfig(
                sessionType = SessionType.CUSTOM_APP,
                glassesPackageName = GLASS_PKG,
                // 触摸板按住/手势会唤起系统 AI 助手,期间会话暂停且按键丢失;
                // 会话期间屏蔽 AI 拦截,保证按键通道可用(副作用:会话期间唤不起助手)
                aiInterceptMode = AiInterceptMode.ALLOW_WITH_PAUSE,
                terminatingGracePeriodMs = 5_000L,
                timeouts = SessionTimeouts(),
                viewData = null,
                glassesActivityName = GLASS_ACT,
                glassesApkPath = null,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "SessionConfig 构造失败", t)
            setState(State.FAILED, "会话参数非法")
            return
        }

        // 先关掉可能残留的旧会话,否则回调可能被路由到旧对象上
        try {
            manager.getSession()?.let { old ->
                Log.w(TAG, "发现残留会话,先关闭")
                old.close()
                Thread.sleep(250L)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "关闭残留会话失败: ${t.javaClass.simpleName}")
        }

        val created = try {
            manager.create(config)
        } catch (t: Throwable) {
            Log.e(TAG, "create 失败", t)
            setState(State.FAILED, "创建会话失败")
            return
        }

        // 回调必须在 connect 之前注册
        created.addLifecycleCallback(lifecycleCallback)
        created.addCustomCmdCallback(customCmdCallback)
        session = created

        try {
            created.connect(token)
        } catch (t: Throwable) {
            Log.e(TAG, "connect 抛异常", t)
            session = null
            try {
                created.close()
            } catch (_: Throwable) {
            }
            setState(State.FAILED, "连接异常")
        }
    }

    private val lifecycleCallback = object : ISessionLifecycleCbk {
        override fun onSessionStarted() {
            Log.i(TAG, "会话已开始")
            retryCount = 0
            startSender()
            startHeartbeat()
            setState(State.CONNECTED)
            // 每次会话启动后都把配置重发一次
            sendConfig()
        }

        override fun onSessionPaused(reason: PausedReason) {
            // 暂停交给 SDK 自己恢复,这里只显示状态
            setState(State.PAUSED, when (reason) {
                PausedReason.BT_DISCONNECTED -> "蓝牙断开"
                PausedReason.AI_ASSIST -> "AI 助手占用"
            })
        }

        override fun onSessionResumed() {
            setState(State.CONNECTED)
        }

        override fun onSessionTerminating(reason: TerminatingReason, gracePeriodMs: Long) {
            setState(State.FAILED, "眼镜应用退出中")
        }

        override fun onSessionClosed(reason: CloseReason) {
            session = null
            stopSender()
            stopHeartbeat()
            when (reason) {
                CloseReason.USER_CLOSED -> setState(State.DISCONNECTED)
                CloseReason.CHAIN_TORN, CloseReason.LINK_LOST -> {
                    // 链路断了:令牌作废,需要重新授权
                    clearToken()
                    setState(State.FAILED, "需要重新授权")
                }
                CloseReason.GLASSES_EXIT -> {
                    setState(State.DISCONNECTED, "眼镜应用已退出")
                    retryConnect("眼镜应用退出")
                }
                CloseReason.CONNECT_FAILED -> setState(State.FAILED, "连接失败")
                CloseReason.FATAL_ERROR -> setState(State.FAILED, "会话致命错误")
            }
        }

        override fun onConnectResult(success: Boolean, errorCode: SessionErrorCode?) {
            if (success) {
                setState(State.CONNECTED)
                return
            }
            val authError = errorCode == SessionErrorCode.NOT_AUTHENTICATED ||
                errorCode == SessionErrorCode.TOKEN_EXPIRED
            if (authError) clearToken()
            setState(State.FAILED, authErrText(errorCode))
        }
    }

    private var lastKeySig = ""
    private var lastKeyAt = 0L

    private val customCmdCallback = object : ICustomCmdSessionCallback {
        override fun onCustomCmdResult(channelKey: String, data: ByteArray?) {
            Log.d(TAG, "回调 key=$channelKey size=${data?.size ?: 0}")
            if (channelKey != CHANNEL_KEY) return
            val parsed = parseGlassKey(data) ?: run {
                Log.w(TAG, "收到 $CHANNEL_KEY 但内容无法解析 size=${data?.size ?: 0}")
                return
            }
            // CXR 会把同一条消息回调两次(Caps 与 stream 各一次),这里按内容+时间去重
            val sig = "${parsed.first}|${parsed.second}"
            val now = System.currentTimeMillis()
            synchronized(this) {
                if (sig == lastKeySig && now - lastKeyAt < 80L) return
                lastKeySig = sig
                lastKeyAt = now
            }
            Log.d(TAG, "眼镜按键 ${parsed.first}/${parsed.second}")
            onGlassKey(parsed.first, parsed.second)
        }
    }

    /**
     * 眼镜发来的内容可能是文本流("DOWN|SHORT"),也可能是序列化后的 Caps。
     * 两种都试一遍,拿不到就返回 null。
     */
    private fun parseGlassKey(data: ByteArray?): Pair<String, String>? {
        if (data == null || data.isEmpty()) return null
        val text = String(data, Charsets.UTF_8)
        val m = Regex("^(DOWN|UP|OK|BACK)\\|(SHORT|LONG)$").find(text)
        if (m != null) return m.groupValues[1] to m.groupValues[2]

        return try {
            val caps = Caps.fromBytes(data)
            val value = caps.at(0) ?: return null
            if (value.type() != Caps.Value.TYPE_STRING) return null
            val name = value.string ?: return null
            if (name !in setOf("DOWN", "UP", "OK", "BACK")) return null
            name to "SHORT"
        } catch (t: Throwable) {
            null
        }
    }

    private fun clearToken() {
        prefs.edit().remove(KEY_TOKEN).apply()
        Log.i(TAG, "令牌已清除")
    }

    // 画面发送线程

    private val frameLock = Object()
    private var latestFrame: ByteArray? = null
    private var latestOrientation = 0

    /** 最近收到的一帧(镜像关闭期间也留着) */
    @Volatile private var lastFrameBytes: ByteArray? = null
    @Volatile private var lastOrientation = 0

    @Volatile
    private var senderRunning = false
    private var senderThread: Thread? = null
    private var lastSentFrame: ByteArray? = null
    private var lastSentAtMs = 0L

    /** 心跳:会话期间每 3 秒发一次配置,眼镜据此判断手机还活着 */
    private var hbRunning = false
    private var hbThread: Thread? = null

    private fun startHeartbeat() {
        if (hbRunning) return
        hbRunning = true
        hbThread = Thread {
            while (hbRunning) {
                sendConfig()
                try {
                    Thread.sleep(1000L)
                } catch (e: InterruptedException) {
                    return@Thread
                }
            }
        }.apply { name = "glass-hb"; isDaemon = true; start() }
    }

    private fun stopHeartbeat() {
        hbRunning = false
        hbThread = null
    }

    private fun startSender() {
        if (senderRunning) return
        senderRunning = true
        lastSentFrame = null
        lastSentAtMs = 0L
        framesSent = 0
        senderThread = Thread { senderLoop() }.apply {
            name = "glass-sender"
            isDaemon = true
            start()
        }
    }

    private fun stopSender() {
        senderRunning = false
        synchronized(frameLock) {
            latestFrame = null
            frameLock.notifyAll()
        }
        senderThread = null
    }

    private fun senderLoop() {
        while (senderRunning) {
            var frame: ByteArray?
            var orientation: Int
            synchronized(frameLock) {
                while (senderRunning && latestFrame == null) {
                    try {
                        frameLock.wait(200)
                    } catch (e: InterruptedException) {
                        return
                    }
                }
                frame = latestFrame
                orientation = latestOrientation
                latestFrame = null
            }
            val bytes = frame ?: continue
            if (!senderRunning || state != State.CONNECTED) continue

            // 和上一帧内容相同就不发
            val last = lastSentFrame
            if (last != null && last.size == bytes.size && last.contentEquals(bytes)) continue

            // 限速:最高 15 帧/秒
            val wait = MIN_FRAME_INTERVAL_MS - (System.currentTimeMillis() - lastSentAtMs)
            if (wait > 0) {
                try {
                    Thread.sleep(wait)
                } catch (e: InterruptedException) {
                    return
                }
            }
            if (!senderRunning || state != State.CONNECTED) continue

            val s = session ?: continue
            val caps = try {
                Caps().apply { writeInt32(orientation) }
            } catch (t: Throwable) {
                Log.e(TAG, "构造 Caps 失败", t)
                continue
            }
            try {
                val r = s.sendCustomCmd(CHANNEL_FRAME, caps, bytes)
                if (!r.isSuccess && framesSent < 5) {
                    Log.w(TAG, "sendCustomCmd 失败 code=${r.code}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "sendCustomCmd 异常: ${t.javaClass.simpleName}")
            }
            lastSentFrame = bytes
            lastSentAtMs = System.currentTimeMillis()
            framesSent++
        }
    }

    // 状态文案

    private fun setState(s: State, d: String = "") {
        state = s
        detail = d
        // 心跳跟着"已连接"状态走,不依赖某一个回调是否触发
        when (s) {
            State.CONNECTED, State.PAUSED -> startHeartbeat()
            State.DISCONNECTED, State.FAILED -> stopHeartbeat()
            else -> Unit
        }
        onState(s, d)
    }

    private fun authErrText(code: SessionErrorCode?): String = when (code) {
        SessionErrorCode.NOT_AUTHENTICATED -> "需要重新授权"
        SessionErrorCode.TOKEN_EXPIRED -> "授权已过期"
        SessionErrorCode.ROKID_APP_NOT_INSTALLED -> "未安装 Rokid AI App"
        SessionErrorCode.ROKID_APP_VERSION_LOW -> "Rokid AI App 版本过低"
        SessionErrorCode.BT_NOT_CONNECTED -> "眼镜蓝牙未连接"
        SessionErrorCode.LINK_NOT_READY -> "链路未就绪"
        SessionErrorCode.SESSION_ALREADY_EXISTS -> "已有会话在运行"
        SessionErrorCode.CONNECT_FAILED -> "连接失败"
        SessionErrorCode.GLASSES_APP_NOT_FOUND -> "眼镜上没有该应用"
        SessionErrorCode.GLASSES_APP_INSTALL_FAILED -> "眼镜应用安装失败"
        SessionErrorCode.OPERATION_IN_PROGRESS -> "上一次操作还没结束"
        SessionErrorCode.INVALID_ARGUMENT -> "参数非法"
        else -> "授权失败"
    }
}
