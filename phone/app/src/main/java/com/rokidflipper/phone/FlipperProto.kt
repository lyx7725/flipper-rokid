package com.rokidflipper.phone

import android.util.Log
import java.io.ByteArrayOutputStream

/**
 * 手写的 protobuf 子集 + varint 长度前缀帧。
 *
 * 只覆盖屏幕流相关的 4 种消息。字段号来自 flipperzero-protobuf 仓库的
 * flipper.proto（Main 消息）和 gui.proto（InputKey/InputType/ScreenFrame）。
 *
 * 帧格式（与官方一致）:
 *   varint32(消息长度) + protobuf(Main)
 */
object FlipperProto {

    // protobuf wire type
    private const val WIRE_VARINT = 0
    private const val WIRE_LENGTH_DELIMITED = 2

    // Main 消息字段号 (flipper.proto:61-117)
    const val FIELD_COMMAND_ID = 1
    const val FIELD_COMMAND_STATUS = 2
    const val FIELD_HAS_NEXT = 3
    const val FIELD_START_SCREEN_STREAM = 20
    const val FIELD_STOP_SCREEN_STREAM = 21
    const val FIELD_SCREEN_FRAME = 22
    const val FIELD_SEND_INPUT_EVENT = 23

    // InputKey (gui.proto)
    const val KEY_UP = 0
    const val KEY_DOWN = 1
    const val KEY_RIGHT = 2
    const val KEY_LEFT = 3
    const val KEY_OK = 4
    const val KEY_BACK = 5

    // InputType (gui.proto)
    const val TYPE_PRESS = 0
    const val TYPE_RELEASE = 1
    const val TYPE_SHORT = 2
    const val TYPE_LONG = 3
    const val TYPE_REPEAT = 4

    /** 收到的一帧屏幕画面 */
    data class ScreenFrame(val data: ByteArray, val orientation: Int)

    /** 收到的一条响应(只关心屏幕流相关字段) */
    data class Response(
        val commandId: Int,
        val hasNext: Boolean,
        val screenFrame: ScreenFrame?
    )

    // varint / tag

    private fun writeVarint(value: Int, out: ByteArrayOutputStream) {
        var v = value
        while (true) {
            if (v and 0x7F.inv() == 0) { // v < 128
                out.write(v)
                return
            }
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
    }

    private fun writeTag(field: Int, wire: Int, out: ByteArrayOutputStream) {
        writeVarint((field shl 3) or wire, out)
    }

    private fun writeVarintField(field: Int, value: Int, out: ByteArrayOutputStream) {
        writeTag(field, WIRE_VARINT, out)
        writeVarint(value, out)
    }

    private fun writeBytesField(field: Int, data: ByteArray, out: ByteArrayOutputStream) {
        writeTag(field, WIRE_LENGTH_DELIMITED, out)
        writeVarint(data.size, out)
        out.write(data)
    }

    /** 给 Main 消息包一层 varint 长度前缀 */
    private fun frame(message: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarint(message.size, out)
        out.write(message)
        return out.toByteArray()
    }

    // 编码(请求)

    /** gui_start_screen_stream_request */
    fun encodeStartScreenStream(commandId: Int): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarintField(FIELD_COMMAND_ID, commandId, out)
        writeTag(FIELD_START_SCREEN_STREAM, WIRE_LENGTH_DELIMITED, out)
        writeVarint(0, out) // StartScreenStreamRequest 是空消息
        return frame(out.toByteArray())
    }

    /** gui_stop_screen_stream_request */
    fun encodeStopScreenStream(commandId: Int): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarintField(FIELD_COMMAND_ID, commandId, out)
        writeTag(FIELD_STOP_SCREEN_STREAM, WIRE_LENGTH_DELIMITED, out)
        writeVarint(0, out)
        return frame(out.toByteArray())
    }

    /** gui_send_input_event_request */
    fun encodeSendInputEvent(commandId: Int, key: Int, type: Int): ByteArray {
        val inner = ByteArrayOutputStream()
        writeVarintField(1, key, inner)   // SendInputEventRequest.key
        writeVarintField(2, type, inner)  // SendInputEventRequest.type

        val out = ByteArrayOutputStream()
        writeVarintField(FIELD_COMMAND_ID, commandId, out)
        writeBytesField(FIELD_SEND_INPUT_EVENT, inner.toByteArray(), out)
        return frame(out.toByteArray())
    }

    // 解码(响应)

    /** 读字节缓冲里的一帧响应;返回 null 表示缓冲不足需要更多字节或解码失败 */
    fun decodeResponse(bytes: ByteArray): Response? {
        return try {
            parseMain(bytes)
        } catch (e: Exception) {
            // 解码失败时打个日志，返回 null
            Log.e("FlipperTest", "decodeResponse 解码异常, bytes=${bytes.size}", e)
            null
        }
    }

    private fun parseMain(bytes: ByteArray): Response {
        val c = Cursor(bytes)
        var commandId = 0
        var hasNext = false
        var frame: ScreenFrame? = null

        while (c.hasMore) {
            val tag = c.readVarint()
            val field = tag ushr 3
            val wire = tag and 0x7
            when (field) {
                FIELD_COMMAND_ID -> commandId = c.readVarint()
                FIELD_HAS_NEXT -> hasNext = c.readVarint() != 0
                FIELD_SCREEN_FRAME -> {
                    val len = c.readVarint()
                    frame = parseScreenFrame(c.readBytes(len))
                }
                else -> skipField(wire, c)
            }
        }
        return Response(commandId, hasNext, frame)
    }

    private fun parseScreenFrame(bytes: ByteArray): ScreenFrame {
        if (bytes.size in 1030..1045) {
            SessionLog.line("SF 原始 ${bytes.size} 字节 head=${SessionLog.hex(bytes, 16)}")
        }
        val c = Cursor(bytes)
        var data = ByteArray(0)
        var orientation = 0
        while (c.hasMore) {
            val tag = c.readVarint()
            val field = tag ushr 3
            val wire = tag and 0x7
            when (field) {
                1 -> if (wire == WIRE_LENGTH_DELIMITED) {
                    val len = c.readVarint()
                    data = c.readBytes(len)
                    if (len == 1024 && bytes.size < 1045) {
                        SessionLog.line("SF data.len=$len 实际读=${data.size} 剩余=${bytes.size - c.pos}")
                    }
                }
                2 -> if (wire == WIRE_VARINT) orientation = c.readVarint()
                else -> skipField(wire, c)
            }
        }
        return ScreenFrame(data, orientation)
    }

    private fun skipField(wire: Int, c: Cursor) {
        when (wire) {
            WIRE_VARINT -> c.readVarint()
            WIRE_LENGTH_DELIMITED -> {
                val len = c.readVarint()
                c.skip(len)
            }
            // wire type 1(64bit) / 5(32bit) 理论上不出现,出现就跳过固定长度
            else -> c.skip(if (wire == 1) 8 else 4)
        }
    }

    /** 简化版字节游标,带越界检查 */
    private class Cursor(private val b: ByteArray) {
        var pos = 0
        val hasMore get() = pos < b.size

        fun readVarint(): Int {
            var result = 0
            var shift = 0
            while (true) {
                if (pos >= b.size) return result
                val byte = b[pos].toInt() and 0xFF
                result = result or ((byte and 0x7F) shl shift)
                pos++
                if (byte and 0x80 == 0) return result
                shift += 7
            }
        }

        fun readBytes(len: Int): ByteArray {
            val end = (pos + len).coerceAtMost(b.size)
            val out = b.copyOfRange(pos, end)
            pos = end
            return out
        }

        fun skip(len: Int) {
            pos = (pos + len).coerceAtMost(b.size)
        }
    }
}
