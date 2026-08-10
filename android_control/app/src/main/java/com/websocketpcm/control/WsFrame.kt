package com.websocketpcm.control

/**
 * 合并链路的帧编解码模块 — 所有数据共用一条 WebSocket 连接（端口 9994），
 * 靠帧内 ASCII 类型前缀区分四类数据：
 *   msg_type_control        — 控制命令/响应（文本帧）
 *   msg_type_upstream       — 手机 -> 控制端 的音频（二进制帧）
 *   msg_type_downstream     — 控制端 -> 手机 的音频（二进制帧）
 *   msg_type_location_report— 手机坐标上报（文本帧）
 */
object WsFrame {
    const val TYPE_CONTROL = "msg_type_control"
    const val TYPE_UPSTREAM = "msg_type_upstream"
    const val TYPE_DOWNSTREAM = "msg_type_downstream"
    const val TYPE_LOCATION_REPORT = "msg_type_location_report"

    fun text(type: String, payload: String): String = "$type:$payload"

    fun splitText(frame: String): Pair<String, String> {
        val idx = frame.indexOf(':')
        return if (idx < 0) frame to "" else frame.substring(0, idx) to frame.substring(idx + 1)
    }

    fun binary(type: String, payload: ByteArray): ByteArray {
        val prefix = (type + ":").toByteArray(Charsets.US_ASCII)
        return prefix + payload
    }

    fun splitBinary(frame: ByteArray): Pair<String, ByteArray> {
        var i = 0
        while (i < frame.size && frame[i] != ':'.code.toByte()) i++
        if (i >= frame.size) return "" to frame
        val type = String(frame, 0, i, Charsets.US_ASCII)
        val payload = frame.copyOfRange(i + 1, frame.size)
        return type to payload
    }
}
