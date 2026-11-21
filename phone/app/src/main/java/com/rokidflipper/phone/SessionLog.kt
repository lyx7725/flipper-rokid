package com.rokidflipper.phone

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 会话诊断日志。
 *
 * 性能约束(很重要):
 *  - 默认关闭,只有菜单里"诊断日志"打开才写。
 *  - 写盘在独立后台线程,蓝牙回调线程只做一次入队(非阻塞)。
 *  - 批量缓冲,每秒 flush 一次。
 *  - 队列满时直接丢弃,绝不阻塞回调线程。
 */
object SessionLog {

    private const val TAG = "FlipperTest"
    private const val FILE = "session.log"
    private const val MAX_SESSIONS = 3
    private const val MAX_BYTES = 512 * 1024
    private const val QUEUE_CAPACITY = 8192

    /** 是否启用(由菜单开关控制) */
    @Volatile
    var enabled = false

    private var file: File? = null
    private val tsFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val startNanos = System.nanoTime()

    private val queue = ArrayBlockingQueue<String>(QUEUE_CAPACITY)
    private var writer: Thread? = null

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        file = File(context.filesDir, FILE)
        startWriterIfNeeded()
    }

    private fun startWriterIfNeeded() {
        if (writer?.isAlive == true) return
        writer = Thread {
            val sb = StringBuilder()
            while (true) {
                try {
                    // 阻塞等第一条,最多等 1 秒
                    val first = queue.poll(1, TimeUnit.SECONDS)
                    if (first != null) {
                        sb.setLength(0)
                        sb.append(first).append('\n')
                        // 批量取走当前积压,最多 512 条
                        var n = 0
                        while (n < 512) {
                            val more = queue.poll() ?: break
                            sb.append(more).append('\n')
                            n++
                        }
                        flush(sb.toString())
                    }
                } catch (e: InterruptedException) {
                    return@Thread
                } catch (e: Exception) {
                    Log.e(TAG, "session.log 写入线程异常", e)
                }
            }
        }.apply { name = "session-log"; isDaemon = true; start() }
    }

    /** 开一段新会话(仅启用时) */
    fun beginSession(reason: String) {
        if (!enabled) return
        val header = "\n=== SESSION ${tsFormat.format(Date())} $reason ===\n"
        queue.offer(header)
    }

    /** 追加一行:只做入队,绝不阻塞 */
    fun line(msg: String) {
        if (!enabled) return
        val elapsed = (System.nanoTime() - startNanos) / 1_000_000
        queue.offer("[%6d ms] %s".format(elapsed, msg))
    }

    private fun flush(text: String) {
        val f = file ?: return
        try {
            if (f.exists() && f.length() > MAX_BYTES) {
                f.writeText(keepLastSessions(f.readText(), MAX_SESSIONS - 1))
            }
            f.appendText(text)
        } catch (e: Exception) {
            Log.e(TAG, "写 session.log 失败", e)
        }
    }

    fun hex(bytes: ByteArray, limit: Int = 64): String {
        val n = minOf(bytes.size, limit)
        return bytes.take(n).joinToString(" ") { "%02X".format(it) } +
            if (bytes.size > n) " …(${bytes.size})" else ""
    }

    private fun keepLastSessions(text: String, n: Int): String {
        val parts = text.split("\n=== SESSION ")
        if (parts.size <= n + 1) return text
        return parts.takeLast(n + 1).drop(1).joinToString("\n=== SESSION ")
    }
}
