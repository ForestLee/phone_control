package com.websocketpcm.recorder

import android.util.Log
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.net.InetSocketAddress
import java.nio.ByteBuffer

/**
 * 手机侧控制 WebSocket 服务器 — 监听固定端口（默认 9994），
 * 等待控制端主动拨入。拨入后手机仍先发送 msg_init_request，
 * 消息角色与 WsControlClient 完全一致（协议与拨号方向无关）。
 * 只保留一条控制连接：新连接到来时关闭旧连接。
 * 收发均为带类型前缀的帧（见 [WsFrame]）；本链路只处理 control 帧，
 * 二进制 downstream 帧兜底转发到下游播放（数据主链路在手机向外连接上）。
 */
class PhoneControlServer(
    port: Int,
    private val user: () -> String,
    private val phoneName: () -> String,
    private val dispatcher: ControlMessageDispatcher,
    private val onConnectionStateChanged: (Boolean) -> Unit = {},
    /** 收到 msg_type_downstream 二进制帧时回调（手机播放下游音频）。 */
    private val onDownstreamAudio: (ByteArray) -> Unit = {}
) {
    companion object {
        private const val TAG = "PhoneControlServer"
    }

    @Volatile private var controlConn: WebSocket? = null
    @Volatile private var initialized = false

    val isConnected: Boolean get() = controlConn != null

    private val server = object : WebSocketServer(InetSocketAddress(port)) {
        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            val old = controlConn
            controlConn = conn
            initialized = false
            if (old != null && old != conn) {
                try { old.close(1000, "replaced by new connection") } catch (_: Exception) {}
            }
            Log.i(TAG, "Control connected from ${conn.remoteSocketAddress}")
            val initRequest = WsFrame.text(WsFrame.TYPE_CONTROL, "msg_init_request:${user()}:${phoneName()}")
            conn.send(initRequest)
            Log.i(TAG, "Sent: $initRequest")
            onConnectionStateChanged(true)
        }

        override fun onMessage(conn: WebSocket, message: String) {
            Log.i(TAG, "Received: $message")
            val (type, payload) = WsFrame.splitText(message)
            val response = if (type == WsFrame.TYPE_CONTROL) {
                handleMessage(conn, payload)
            } else {
                Log.w(TAG, "Unexpected text type: $type")
                ""
            }
            if (response.isNotEmpty()) {
                val wrapped = WsFrame.text(WsFrame.TYPE_CONTROL, response)
                conn.send(wrapped)
                Log.i(TAG, "Sent: $wrapped")
            }
        }

        override fun onMessage(conn: WebSocket, message: ByteBuffer) {
            val data = ByteArray(message.remaining())
            message.get(data)
            val (type, payload) = WsFrame.splitBinary(data)
            if (type == WsFrame.TYPE_DOWNSTREAM) {
                if (!initialized) {
                    Log.w(TAG, "Downstream frame before init, dropping")
                    return
                }
                Log.i(TAG, "Received downstream (dial-in): ${payload.size} bytes")
                onDownstreamAudio(payload)
            } else {
                Log.w(TAG, "Unexpected binary type: $type (${data.size} bytes)")
            }
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
            Log.i(TAG, "Control disconnected: $code $reason")
            if (controlConn == conn) {
                controlConn = null
                initialized = false
                onConnectionStateChanged(false)
            }
        }

        override fun onError(conn: WebSocket, ex: Exception) {
            Log.w(TAG, "Error: ${ex.message}")
        }

        override fun onStart() {
            Log.i(TAG, "Phone control server listening on port $port")
        }
    }

    /** 处理一条 control 载荷（不含 msg_type_control 前缀）。 */
    private fun handleMessage(conn: WebSocket, payload: String): String {
        val cmd = payload.split(":")[0]

        if (!initialized && cmd != "msg_init_config") {
            Log.w(TAG, "Not initialized, rejecting: $cmd")
            return "not init"
        }

        val result = dispatcher.dispatch(payload)
        if (cmd == "msg_init_config" && result == "ok" && controlConn == conn) {
            initialized = true
        }
        return result
    }

    /** 转发一条日志到控制服务器（msg_type_control:msg_log）。未完成 init 时静默丢弃。 */
    fun sendLog(line: String) {
        if (!initialized) return
        try {
            controlConn?.send(WsFrame.text(WsFrame.TYPE_CONTROL, "msg_log:$line"))
        } catch (_: Exception) {}
    }

    /** 发送一帧上行音频（msg_type_upstream 二进制帧）。未完成 init 时静默丢弃。 */
    fun sendUpstream(data: ByteArray) {
        if (!initialized) return
        try {
            controlConn?.send(ByteBuffer.wrap(WsFrame.binary(WsFrame.TYPE_UPSTREAM, data)))
        } catch (_: Exception) {}
    }

    /** 发送一帧坐标上报（msg_type_location_report 文本帧）。未完成 init 时静默丢弃。 */
    fun sendLocation(json: String) {
        if (!initialized) return
        try {
            controlConn?.send(WsFrame.text(WsFrame.TYPE_LOCATION_REPORT, json))
        } catch (_: Exception) {}
    }

    fun startServer() {
        try {
            server.start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start control server: ${e.message}")
        }
    }

    fun stopServer() {
        try { controlConn?.close(1000, "server stopped") } catch (_: Exception) {}
        controlConn = null
        initialized = false
        try { server.stop(1000) } catch (_: Exception) {}
    }
}
