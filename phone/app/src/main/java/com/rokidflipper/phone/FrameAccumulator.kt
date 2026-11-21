package com.rokidflipper.phone

import java.io.ByteArrayOutputStream

/**
 * 从 BLE 通知回调收到的字节流里切出完整帧。
 *
 * BLE 通知可能把一帧拆成多个 chunk,也可能一个 chunk 含多帧,
 * 这里按 varint 长度前缀重新组装,凑齐一帧就回调。
 */
class FrameAccumulator(private val onFrame: (ByteArray) -> Unit) {

    private val buf = ByteArrayOutputStream()
    private var frameCount = 0

    @Synchronized
    fun feed(chunk: ByteArray) {
        buf.write(chunk, 0, chunk.size)
        var data = buf.toByteArray()
        var consumed = 0

        while (true) {
            val lenAndBytes = tryReadVarint(data, consumed) ?: break
            val (length, lenBytes) = lenAndBytes
            val payloadStart = consumed + lenBytes
            val payloadEnd = payloadStart + length
            if (data.size < payloadEnd) break // 帧不完整,等更多字节

            val payload = data.copyOfRange(payloadStart, payloadEnd)
            consumed = payloadEnd
            if (frameCount < 5) {
                val head = "%02X".format(payload[0])
                SessionLog.line("FRAME-IN len=$length 总字节=${data.size} 首字节=$head")
                frameCount++
            }
            onFrame(payload)
        }

        if (consumed > 0) {
            val remaining = data.copyOfRange(consumed, data.size)
            buf.reset()
            buf.write(remaining)
        }
    }

    private fun tryReadVarint(data: ByteArray, start: Int): Pair<Int, Int>? {
        var result = 0
        var shift = 0
        var i = start
        while (i < data.size) {
            val b = data[i].toInt() and 0xFF
            result = result or ((b and 0x7F) shl shift)
            i++
            if (b and 0x80 == 0) {
                return Pair(result, i - start)
            }
            shift += 7
            if (shift > 35) return null
        }
        return null
    }
}
