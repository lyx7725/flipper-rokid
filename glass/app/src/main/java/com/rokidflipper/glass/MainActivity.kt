package com.rokidflipper.glass

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import com.rokid.cxr.CXRServiceBridge
import com.rokid.cxr.Caps

/**
 * 眼镜端:收手机推来的画面(CXR-S 订阅 rk_custom_client),
 * 把触控板按键发回手机(发送到 rk_custom_key)。
 *
 * 触控板映射(实测):
 *   前滑 -> KEYCODE_DPAD_RIGHT -> "DOWN"
 *   后滑 -> KEYCODE_DPAD_LEFT  -> "UP"
 *   单击 -> KEYCODE_ENTER      -> "OK"
 *   双击 -> KEYCODE_BACK       -> "BACK"
 * 退出不做任何处理:本应用不响应返回键退出,按键全部转给 Flipper。
 */
class MainActivity : Activity() {

    private lateinit var surface: FlipperSurfaceView
    private var bridge: CXRServiceBridge? = null

    /** 纵向(默认):前滑=下、后滑=上;横向:前滑=右、后滑=左 */
    @Volatile private var axisVertical = true

    /** 链路断开 2 秒后仍没恢复就退出,避免停在最后一帧退不出去 */
    private val exitRunnable = Runnable {
        Log.d(TAG, "链路已断开,退出应用")
        finish()
        killProcess()
    }

    /**
     * CXRServiceBridge 没有 unsubscribe;重新订阅同一 topic 会返回 -2,
     * 消息仍被路由到旧 Activity 的回调。所以退出时把整个进程结束,
     * 下次由会话拉起一个全新进程才能重新订阅成功。
     */
    private fun killProcess() {
        ticker.postDelayed({
            android.os.Process.killProcess(android.os.Process.myPid())
            Runtime.getRuntime().exit(0)
        }, 400L)
    }

    /** 最近一次收到手机消息(帧或配置)的时刻,用来判断手机端是否还活着 */
    @Volatile private var lastAliveAt = 0L

    private val ticker = Handler(Looper.getMainLooper())
    private val tickRunnable = object : Runnable {
        override fun run() {
            if (::surface.isInitialized) surface.refreshStatus()
            // 手机端退出/被杀后不会再发心跳:超时就清屏并退出,别卡在最后一帧
            val last = lastAliveAt
            if (last != 0L && SystemClock.uptimeMillis() - last > ALIVE_TIMEOUT_MS) {
                Log.d(TAG, "超过 ${ALIVE_TIMEOUT_MS}ms 没收到手机消息,清屏并退出")
                if (::surface.isInitialized) surface.clearFrame()
                finish()
                killProcess()
                return
            }
            ticker.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // 输入探测模式:adb 带 --ez probe true 启动,不影响正常模式
        if (intent?.getBooleanExtra("probe", false) == true) {
            startProbe()
            return
        }

        surface = FlipperSurfaceView(this)
        setContentView(surface)
        // 本地保存的反相设置先套上,等手机下发再覆盖
        surface.setInvert(
            getSharedPreferences(PREF, MODE_PRIVATE).getBoolean(KEY_INVERT, true)
        )

        initCxr()
        if (::surface.isInitialized) surface.setAxis(axisVertical)
        ticker.postDelayed(tickRunnable, 1_000L)

        // 测试入口:adb 带 --es debugkey "OK|LONG" 时直接发一条按键协议(不需要手势)
        intent?.getStringExtra("debugkey")?.let { spec ->
            val parts = spec.split('|')
            if (parts.size == 2) {
                ticker.postDelayed({
                    sendKeyToPhone(parts[0], parts[1])
                    Log.d(KEY_TAG, "debugkey 已发送 $spec")
                }, 1500L)
            }
        }
    }

    // 输入探测模式

    private var probeView: ProbeView? = null
    private var probeReceiver: BroadcastReceiver? = null

    private fun startProbe() {
        val pv = ProbeView(this)
        probeView = pv
        setContentView(pv)
        registerProbeReceiver()
        probe("探测启动 dev=${android.os.Build.MODEL}")
    }

    /** 探测事件:logcat(tag=GlassProbe)+ 屏幕 */
    private fun probe(line: String) {
        Log.d(PROBE_TAG, line)
        probeView?.add(line)
    }

    /** 动态注册这几个按键广播,只记录不拦截 */
    private fun registerProbeReceiver() {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                val extras = intent.extras
                val extraText = if (extras == null || extras.isEmpty) "" else
                    " extras[" + extras.keySet().joinToString(",") { "$it=${extras.get(it)}" } + "]"
                probe("BCAST $action$extraText")
            }
        }
        val filter = IntentFilter().apply {
            PROBE_ACTIONS.forEach { addAction(it) }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(r, filter)
            }
            probe("已注册广播 ${PROBE_ACTIONS.size} 个")
        } catch (t: Throwable) {
            Log.e(TAG, "注册广播失败", t)
            probe("注册广播失败 ${t.javaClass.simpleName}")
        }
        probeReceiver = r
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        probeView?.let {
            probe(
                "TOUCH ${MotionEvent.actionToString(ev.actionMasked)} " +
                    "x=${ev.x.toInt()} y=${ev.y.toInt()} src=0x${ev.source.toString(16)}"
            )
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        probeView?.let {
            probe(
                "MOTION ${MotionEvent.actionToString(event.actionMasked)} " +
                    "x=${event.x.toInt()} y=${event.y.toInt()} src=0x${event.source.toString(16)}"
            )
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    // CXR-S:构造桥 -> 状态监听 -> 订阅画面通道

    private fun initCxr() {
        val created: CXRServiceBridge? = try {
            CXRServiceBridge(applicationContext)
        } catch (t: Throwable) {
            Log.e(TAG, "CXRServiceBridge 构造失败", t)
            null
        }
        bridge = created
        if (created == null) return

        try {
            created.setStatusListener(statusListener)
        } catch (t: Throwable) {
            Log.e(TAG, "setStatusListener 失败", t)
        }

        try {
            val code = created.subscribe(TOPIC_FRAME, msgCallback)
            Log.d(TAG, "subscribe($TOPIC_FRAME) = $code")
        } catch (t: Throwable) {
            Log.e(TAG, "subscribe 失败", t)
        }

        // 配置通道(反相开关),和画面帧分开
        try {
            val code = created.subscribe(TOPIC_CFG, msgCallback)
            Log.d(TAG, "subscribe($TOPIC_CFG) = $code")
        } catch (t: Throwable) {
            Log.e(TAG, "subscribe($TOPIC_CFG) 失败", t)
        }
    }

    private val statusListener = object : CXRServiceBridge.StatusListener {
        override fun onConnected(mac: String?, name: String?, deviceType: Int) {
            Log.d(TAG, "onConnected mac=$mac name=$name type=$deviceType")
            ticker.removeCallbacks(exitRunnable)
            surface.setLinkConnected(true)
        }

        override fun onDisconnected() {
            Log.d(TAG, "onDisconnected")
            surface.setLinkConnected(false)
            // 手机端会话结束后眼镜不该卡在最后一帧:清屏并在 2 秒后退出应用
            surface.clearFrame()
            ticker.removeCallbacks(exitRunnable)
            ticker.postDelayed(exitRunnable, 2000L)
        }

        override fun onConnecting(mac: String?, name: String?, deviceType: Int) {
            Log.d(TAG, "onConnecting mac=$mac name=$name type=$deviceType")
        }

        override fun onARTCStatus(value: Float, active: Boolean) {
            Log.d(TAG, "onARTCStatus value=$value active=$active")
        }

        override fun onRokidAccountChanged(account: String?) {
            Log.d(TAG, "onRokidAccountChanged account=$account")
        }

        override fun onAudioNoise(value: Float) {
            Log.d(TAG, "onAudioNoise value=$value")
        }
    }

    private val msgCallback = object : CXRServiceBridge.MsgCallback {
        override fun onReceive(topic: String?, payload: Caps?, stream: ByteArray?) {
            if (topic == TOPIC_CFG) {
                applyConfig(payload)
                return
            }
            val size = stream?.size ?: 0
            if (stream != null && size == FlipperSurfaceView.FRAME_BYTES) {
                lastAliveAt = SystemClock.uptimeMillis()
                surface.setFrame(stream, readOrientation(payload))
            } else {
                Log.d(TAG, "onReceive topic=$topic 非画面 size=$size")
            }
        }
    }

    /**
     * 配置消息:Caps 第 0 个整数 = 反相(1 开 / 0 关),
     * 第 1 个整数(可选)= 镜像(0 = 立刻清屏,不显示最后一帧)。
     */
    private fun applyConfig(payload: Caps?) {
        lastAliveAt = SystemClock.uptimeMillis()
        val caps = payload ?: return
        if (caps.size() <= 0) return
        val invert = (readIntAt(caps, 0) ?: return) != 0
        getSharedPreferences(PREF, MODE_PRIVATE).edit().putBoolean(KEY_INVERT, invert).apply()
        surface.setInvert(invert)
        val mirror = readIntAt(caps, 1)
        if (mirror != null) surface.setMirror(mirror != 0)
        val exit = readIntAt(caps, 2)
        Log.d(TAG, "收到配置 invert=$invert mirror=$mirror exit=$exit")
        if (exit != null && exit != 0) {
            // 手机端会话结束:清屏并退出(连进程一起结束),不留在最后一帧
            surface.clearFrame()
            ticker.postDelayed(exitRunnable, 300L)
        }
    }

    private fun readIntAt(caps: Caps, index: Int): Int? = try {
        val value = caps.at(index) ?: return null
        when (value.type()) {
            Caps.Value.TYPE_INT32, Caps.Value.TYPE_UINT32 -> value.getInt()
            else -> null
        }
    } catch (t: Throwable) {
        Log.w(TAG, "读配置第 $index 位失败: ${t.javaClass.simpleName}")
        null
    }

    /** Caps 里第一个整数就是 orientation */
    private fun readOrientation(payload: Caps?): Int {
        return try {
            val caps = payload ?: return 0
            if (caps.size() <= 0) return 0
            val value = caps.at(0) ?: return 0
            when (value.type()) {
                Caps.Value.TYPE_INT32, Caps.Value.TYPE_UINT32 -> value.getInt()
                else -> 0
            }
        } catch (t: Throwable) {
            Log.w(TAG, "读 orientation 失败: ${t.javaClass.simpleName}")
            0
        }
    }

    // 触控板按键:全部记到 logcat(tag=GlassKeys),映射后发给手机

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 所有按键(包括我们没处理的)都写日志,方便后面看还有哪些可用输入
        Log.d(
            KEY_TAG,
            "keyCode=${event.keyCode} action=${event.action} repeat=${event.repeatCount} " +
                "device=${event.deviceId} source=0x${event.source.toString(16)}",
        )

        // 探测模式:记录完整信息,全部消费掉(不让 BACK 退出)
        if (probeView != null) {
            val act = when (event.action) {
                KeyEvent.ACTION_DOWN -> "DOWN"
                KeyEvent.ACTION_UP -> "UP"
                KeyEvent.ACTION_MULTIPLE -> "MULTIPLE"
                else -> event.action.toString()
            }
            probe(
                "KEY ${KeyEvent.keyCodeToString(event.keyCode)} action=$act " +
                    "repeat=${event.repeatCount} flags=0x${event.flags.toString(16)} " +
                    "dev=${event.deviceId} src=0x${event.source.toString(16)}"
            )
            return true
        }

        // 物理键(音量减,qpnp_pon 上报):单击切轴,长按 = Flipper 长按返回
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            onPhysicalKey(event)
            return true
        }

        val name = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (axisVertical) "DOWN" else "RIGHT"
            KeyEvent.KEYCODE_DPAD_LEFT -> if (axisVertical) "UP" else "LEFT"
            KeyEvent.KEYCODE_ENTER -> "OK"
            KeyEvent.KEYCODE_BACK -> "BACK"
            else -> null
        }
        if (name == null) return super.dispatchKeyEvent(event)

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) startHold(event.keyCode)
            }
            KeyEvent.ACTION_UP -> finishHold(name)
        }
        // 消费掉:本应用不响应退出,按键全部交给 Flipper
        return true
    }

    // 触控板按住识别
    // 通道会丢弃紧邻的消息,所以:短按只发一条 SHORT;长按序列每条间隔 >=100ms。

    private var holdKeyCode = -1
    private var holdStarted = false
    private var holdRepeats = 0

    private val longPressRunnable = object : Runnable {
        override fun run() {
            val name = nameOfKey(holdKeyCode) ?: return
            holdStarted = true
            sendKeyToPhone(name, "PRESS")
            ticker.postDelayed(longRunnable, 100L)
        }
    }

    private val longRunnable = object : Runnable {
        override fun run() {
            val name = nameOfKey(holdKeyCode) ?: return
            sendKeyToPhone(name, "LONG")
            holdRepeats = 0
            ticker.postDelayed(repeatRunnable, REPEAT_INTERVAL_MS)
        }
    }

    private val repeatRunnable = object : Runnable {
        override fun run() {
            val name = nameOfKey(holdKeyCode) ?: return
            sendKeyToPhone(name, "REPEAT")
            holdRepeats++
            ticker.postDelayed(this, REPEAT_INTERVAL_MS)
        }
    }

    /** 兜底:抬起事件丢了也要把 RELEASE 补上 */
    private val holdSafety = Runnable {
        val name = nameOfKey(holdKeyCode)
        if (holdStarted && name != null) sendKeyToPhone(name, "RELEASE")
        resetHold()
    }

    private fun resetHold() {
        ticker.removeCallbacks(longPressRunnable)
        ticker.removeCallbacks(longRunnable)
        ticker.removeCallbacks(repeatRunnable)
        ticker.removeCallbacks(holdSafety)
        holdKeyCode = -1
        holdStarted = false
        holdRepeats = 0
    }

    private fun startHold(keyCode: Int) {
        resetHold()
        holdKeyCode = keyCode
        ticker.postDelayed(longPressRunnable, LONG_PRESS_MS)
        ticker.postDelayed(holdSafety, 5000L)
    }

    private fun finishHold(name: String) {
        val wasLong = holdStarted
        resetHold()
        if (wasLong) sendKeyToPhone(name, "RELEASE") else sendKeyToPhone(name, "SHORT")
    }

    private fun nameOfKey(keyCode: Int): String? = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_RIGHT -> if (axisVertical) "DOWN" else "RIGHT"
        KeyEvent.KEYCODE_DPAD_LEFT -> if (axisVertical) "UP" else "LEFT"
        KeyEvent.KEYCODE_ENTER -> "OK"
        KeyEvent.KEYCODE_BACK -> "BACK"
        else -> null
    }

    // 物理键:单击切轴,长按 = Flipper 长按返回
    private var physicalDownAt = 0L
    private var physicalLongFired = false

    private val physicalLongRunnable = Runnable {
        if (physicalDownAt != 0L) {
            physicalLongFired = true
            sendKeyToPhone("BACK", "PRESS")
            sendKeyToPhone("BACK", "LONG")
            Log.d(KEY_TAG, "物理键长按 -> Flipper 长按返回")
        }
    }

    private fun onPhysicalKey(event: KeyEvent) {
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount != 0) return
                physicalDownAt = SystemClock.uptimeMillis()
                physicalLongFired = false
                ticker.postDelayed(physicalLongRunnable, PHYSICAL_LONG_MS)
            }
            KeyEvent.ACTION_UP -> {
                ticker.removeCallbacks(physicalLongRunnable)
                if (physicalLongFired) {
                    sendKeyToPhone("BACK", "RELEASE")
                } else {
                    axisVertical = !axisVertical
                    if (::surface.isInitialized) surface.setAxis(axisVertical)
                    Log.d(KEY_TAG, "切换轴 -> ${if (axisVertical) "纵向" else "横向"}")
                }
                physicalDownAt = 0L
                physicalLongFired = false
            }
        }
    }

    private fun sendKeyToPhone(name: String, type: String) {
        val b = bridge ?: run {
            Log.w(TAG, "bridge 为空,$name 未发送")
            return
        }
        val text = "$name|$type"
        val caps = try {
            Caps().apply { write(name) }
        } catch (t: Throwable) {
            Log.e(TAG, "构造 Caps 失败", t)
            return
        }
        val rc = try {
            b.sendMessage(TOPIC_KEY, caps, text.toByteArray(Charsets.UTF_8), 0)
        } catch (t: Throwable) {
            Log.e(TAG, "sendMessage($TOPIC_KEY) 失败", t)
            return
        }
        Log.d(KEY_TAG, "send $text rc=$rc")
    }

    override fun onDestroy() {
        ticker.removeCallbacks(tickRunnable)
        probeReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (t: Throwable) {
                Log.w(TAG, "注销广播失败: ${t.javaClass.simpleName}")
            }
        }
        probeReceiver = null
        // 注意:不要在这里调用 disconnectCXRDevice(),
        // 那是拆整条共享链路,会把其它实例/后续会话一起搞坏
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RokidFlipper"

        /** 所有按键事件都写这个 tag */
        private const val KEY_TAG = "GlassKeys"

        /** 输入探测的 tag */
        private const val PROBE_TAG = "GlassProbe"

        /** 按住判定:超过这个时间算长按 */
        private const val LONG_PRESS_MS = 400L

        /** 长按期间 REPEAT 间隔 */
        private const val REPEAT_INTERVAL_MS = 150L

        /** 物理键长按判定 */
        private const val PHYSICAL_LONG_MS = 600L

        /** 超过这么久没收到手机任何消息,就认为手机端已退出 */
        private const val ALIVE_TIMEOUT_MS = 4_000L

        /** 探测模式监听的按键广播(只记录,不拦截) */
        private val PROBE_ACTIONS = listOf(
            "com.rokid.glass3.action.button.CLICK",
            "com.rokid.glass3.action.button.DOUBLE_CLICK",
            "com.android.action.ACTION_SPRITE_BUTTON_LONG_PRESS",
            "com.android.action.ACTION_SPRITE_BUTTON_DOWN",
            "com.android.action.ACTION_SPRITE_BUTTON_UP",
        )

        /** 手机推画面的通道,也是手机端 sendCustomCmd 的 cmd */
        private const val TOPIC_FRAME = "rk_custom_client"

        /** 眼镜发按键的通道 */
        private const val TOPIC_KEY = "rk_custom_key"

        /** 手机下发配置的通道(反相开关) */
        private const val TOPIC_CFG = "rk_custom_cfg"

        /** 本地设置 */
        private const val PREF = "glass_prefs"
        private const val KEY_INVERT = "invert"
    }
}
