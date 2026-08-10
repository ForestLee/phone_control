package com.websocketpcm.control

import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.net.InetSocketAddress
import java.nio.ByteBuffer

/**
 * 合并后的唯一控制 WebSocket 服务器（端口 9994），承载四类数据：
 *   msg_type_control         -> [ControlPhoneLink]（控制协议，与拨号方向无关）
 *   msg_type_location_report -> 坐标上报 -> [ControlHub.onLocationReport]
 *   msg_type_upstream        -> 手机录音音频 -> [ControlHub.onUpstream]
 * 下行音频由 [ControlPhoneLink.sendDownstream] 发回手机。
 */
class ControlServer(
    port: Int,
    private val hub: ControlHub,
    private val link: ControlPhoneLink
) : WebSocketServer(InetSocketAddress(port)) {

    init {
        isReuseAddr = true
        setConnectionLostTimeout(10)
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        link.onServerOpen(conn)
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
        link.onClose(conn, code, reason)
    }

    override fun onMessage(conn: WebSocket, message: String) {
        val (type, payload) = WsFrame.splitText(message)
        when (type) {
            WsFrame.TYPE_CONTROL -> link.onMessage(conn, payload)
            WsFrame.TYPE_LOCATION_REPORT -> hub.onLocationReport(payload)
            else -> hub.logControl("Unexpected text type: $type")
        }
    }

    override fun onMessage(conn: WebSocket, message: ByteBuffer) {
        val data = ByteArray(message.remaining())
        message.get(data)
        val (type, payload) = WsFrame.splitBinary(data)
        if (type == WsFrame.TYPE_UPSTREAM) {
            hub.onUpstream(payload)
        } else {
            hub.logControl("Unexpected binary type: $type (${data.size} bytes)")
        }
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        link.onError(conn, ex)
    }

    override fun onStart() {
        hub.logControl("Control WebSocket server listening on port $port")
    }

    fun stopServer() {
        try {
            stop(500)
        } catch (_: Exception) {
        }
    }
}
