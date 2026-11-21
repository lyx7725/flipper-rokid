package com.rokidflipper.phone

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * 按键振动反馈。
 *
 * 参考官方 Flipper 应用的做法(components/screenstreaming ScreenStreamingViewModel):
 * 屏幕流页每次按键都调 Vibrator 做一次短振动(VIBRATOR_TIME_MS = 10ms),
 * 而不是 View.performHapticFeedback(KEYBOARD_TAP) —— 后者强度固定且容易被系统设置压低。
 *
 * 这里在官方 10ms 轻震的基础上,给 OK 键做了更强的两段波形,手感区别明显。
 */
object Haptics {

    /** 方向键 / BACK:官方同款 10ms 轻震 */
    private const val TAP_MS = 15L
    /** OK 键:更强的两段短震 */
    private const val OK_ON_MS = 20L
    private const val OK_GAP_MS = 45L

    private var vibrator: Vibrator? = null
    private var enabled = true

    fun init(context: Context) {
        if (vibrator != null) return
        vibrator = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE)
                    as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        } catch (e: Exception) {
            null
        }
    }

    /** 跟随系统"触摸震动"总开关;关掉就完全不振 */
    fun setEnabled(on: Boolean) {
        enabled = on
    }

    /** 普通按键:短震一下 */
    fun tap() = oneShot(TAP_MS)

    /**
     * OK 键:两段短震。
     * 这台手机(VibratorInfo mCapabilities flags=0)不支持振幅控制,
     * 所以强弱只能靠"时长"和"两段"来区分,不能靠 amplitude。
     */
    fun ok() {
        if (!enabled) return
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val timings = longArrayOf(0, OK_ON_MS, OK_GAP_MS, OK_ON_MS)
                v.vibrate(
                    VibrationEffect.createWaveform(timings, -1),
                    android.os.VibrationAttributes.createForUsage(
                        android.os.VibrationAttributes.USAGE_ALARM
                    )
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val timings = longArrayOf(0, OK_ON_MS, OK_GAP_MS, OK_ON_MS)
                @Suppress("DEPRECATION")
                v.vibrate(
                    VibrationEffect.createWaveform(timings, -1),
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_ALARM)
                        .build()
                )
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(OK_ON_MS * 2 + OK_GAP_MS)
            }
        } catch (e: Exception) {
            // 振动失败不影响功能
        }
    }

    private fun oneShot(ms: Long) {
        if (!enabled) return
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                v.vibrate(
                    VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE),
                    android.os.VibrationAttributes.createForUsage(
                        android.os.VibrationAttributes.USAGE_ALARM
                    )
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                @Suppress("DEPRECATION")
                v.vibrate(
                    VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE),
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_ALARM)
                        .build()
                )
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(ms)
            }
        } catch (e: Exception) {
            // 振动失败不影响功能
        }
    }
}
