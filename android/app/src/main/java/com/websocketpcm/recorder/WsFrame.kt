package com.websocketpcm.recorder

/**
 * 消息分发/组装模块：单一 websocket 上承载 control / upstream / downstream /
 * location_report 四类数据。所有帧以 ASCII 类型前缀开头。
 *
 * 文本帧:   "msg_type_control:<payload>" / "msg_type_location_report:<json>"
 * 二进制帧: "msg_type_upstream:" + 原始音频字节 / "msg_type_downstream:" + 原始音频字节
 */
object WsFrame {
    const val TYPE_CONTROL = "msg_type_control"
    const val TYPE_UPSTREAM = "msg_type_upstream"
    const val TYPE_DOWNSTREAM = "msg_type_downstream"
    const val TYPE_LOCATION_REPORT = "msg_type_location_report"

    /** 组装文本帧: "<type>:<payload>" */
    fun text(type: String, payload: String): String = "$type:$payload"

    /** 拆解文本帧: 返回 (type, payload)。不含冒号的帧按 (frame, "") 处理。 */
    fun splitText(frame: String): Pair<String, String> {
        val idx = frame.indexOf(':')
        return if (idx < 0) frame to "" else frame.substring(0, idx) to frame.substring(idx + 1)
    }

    /** 组装二进制帧: ASCII 类型前缀 + 原始字节。 */
    fun binary(type: String, payload: ByteArray): ByteArray {
        val prefix = (type + ":").toByteArray(Charsets.US_ASCII)
        return prefix + payload
    }

    /** 拆解二进制帧: 读取 ASCII 类型前缀到第一个 ':'，返回 (type, payload)。 */
    fun splitBinary(frame: ByteArray): Pair<String, ByteArray> {
        var i = 0
        while (i < frame.size && frame[i] != ':'.code.toByte()) i++
        if (i >= frame.size) return "" to frame
        val type = String(frame, 0, i, Charsets.US_ASCII)
        val payload = frame.copyOfRange(i + 1, frame.size)
        return type to payload
    }
}
