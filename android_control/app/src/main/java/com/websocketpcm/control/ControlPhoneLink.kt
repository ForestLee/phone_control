package com.websocketpcm.control

import org.java_websocket.WebSocket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * 手机控制链路的连接级状态与消息处理：
 * 手机拨入 ControlServer，先发 msg_init_request，这里回 msg_init_config 并下发命令。
 * 同一时刻只接受一条完成 init 的链路，多余连接的 init_request 会被拒绝。
 */
class ControlPhoneLink(private val hub: ControlHub) {

    @Volatile
    var phoneConn: WebSocket? = null
        private set

    /** 手机主动拨入（上行数据链路）的连接。拨入链路占位时，上行链路恢复应优先让位。 */
    @Volatile
    private var serverConn: WebSocket? = null

    private val responseQueue = LinkedBlockingQueue<String>()

    private val sendLock = ReentrantLock()

    @Volatile
    private var skipNextResponse = false

    fun onOpen(conn: WebSocket) {
        val remote = conn.remoteSocketAddress
        val clientIp = remote?.address?.hostAddress ?: remote?.hostString ?: "unknown"
        val clientPort = remote?.port ?: -1
        val local = conn.localSocketAddress
        hub.logControl(
            "Phone connected: client=$clientIp:$clientPort local=${local?.address?.hostAddress}:${local?.port}"
        )
    }

    /** 手机拨入到 ControlServer（数据链路）：记录为 server 连接，供拨入让位逻辑判断。 */
    fun onServerOpen(conn: WebSocket) {
        onOpen(conn)
        if (serverConn != null && serverConn != conn) {
            try { serverConn?.close(1000, "replaced by new connection") } catch (_: Exception) {}
        }
        serverConn = conn
    }

    fun onClose(conn: WebSocket, code: Int, reason: String) {
        hub.logControl("Phone disconnected: ${conn.remoteSocketAddress} (code=$code $reason)")
        if (serverConn == conn) serverConn = null
        if (conn == phoneConn) {
            phoneConn = null
            hub.onPhoneDisconnected()
        }
    }

    fun onMessage(conn: WebSocket, message: String) {
        // Init handshake: first message on a fresh connection.
        if (phoneConn == null && message.startsWith("msg_init_request:")) {
            handleInitRequest(conn, message)
            return
        }
        // 上行（手机主动连入）链路恢复而当前占位的是拨入链路时，让位于上行。
        // 数据平面跟随上行链路（sendUpstream/sendLocation 只在它上发），
        // 否则拨入链路占位后上行会一直被拒，数据永远无法恢复。
        if (conn != phoneConn && message.startsWith("msg_init_request:")) {
            if (conn == serverConn && phoneConn != serverConn) {
                hub.logControl("Outbound link restored, yielding dial-in link")
                try { phoneConn?.close(1000, "yield to outbound") } catch (_: Exception) {}
                phoneConn = null
                handleInitRequest(conn, message)
                return
            }
            // A second phone trying to connect while one is active.
            hub.logControl("Rejecting extra connection: $message")
            conn.close()
            return
        }
        // Forwarded phone logs: display with [client] tag, keep out of the response queue.
        // Must run before the skipNextResponse check so a log line never consumes the
        // init-config acknowledgement skip (a leaked ack desyncs every later command).
        if (message.startsWith("msg_log:")) {
            if (conn == phoneConn) {
                hub.logClient(message.removePrefix("msg_log:"))
            }
            return
        }
        // Consume the init_config acknowledgement so it doesn't pollute responses.
        if (skipNextResponse) {
            skipNextResponse = false
            hub.logControl("Init config response: $message")
            return
        }
        responseQueue.offer(message)
    }

    fun onError(conn: WebSocket?, ex: Exception) {
        hub.logControl("Error: ${ex.message}")
    }

    private fun handleInitRequest(conn: WebSocket, msg: String) {
        hub.logControl("Received: $msg")
        val parts = msg.split(":")
        val reqUser = parts.getOrNull(1) ?: ""
        val reqPhoneName = parts.getOrNull(2) ?: ""

        val error = hub.onPhoneInitRequest(reqUser, reqPhoneName)
        if (error != null) {
            hub.logControl(error)
            try {
                conn.send(WsFrame.text(WsFrame.TYPE_CONTROL, error))
            } catch (_: Exception) {
            }
            conn.close()
            return
        }

        phoneConn = conn
        val cfgJson = hub.configForPhone()
        conn.send(WsFrame.text(WsFrame.TYPE_CONTROL, "msg_init_config:$cfgJson"))
        hub.logControl("Sent msg_init_config")
        skipNextResponse = true
        hub.onPhoneConnected()
    }

    /** Send a command and block (on a worker thread) for the response. */
    fun sendCommand(cmd: String, timeoutMs: Long = 10000): String {
        sendLock.lock()
        try {
            val conn = phoneConn ?: return "error:phone not connected"
            // Drop stale responses (e.g. a late reply from a timed-out command); a single
            // stray would otherwise shift every subsequent command/response pairing by one.
            drainStaleResponses()
            try {
                conn.send(WsFrame.text(WsFrame.TYPE_CONTROL, cmd))
            } catch (e: Exception) {
                return "error:send failed: ${e.message}"
            }
            return responseQueue.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: "error:timeout"
        } finally {
            sendLock.unlock()
        }
    }

    /** 向手机发送一帧下行音频（msg_type_downstream 二进制帧）。链路未建立时静默丢弃。 */
    fun sendDownstream(frame: ByteArray) {
        val conn = phoneConn ?: return
        try {
            conn.send(ByteBuffer.wrap(WsFrame.binary(WsFrame.TYPE_DOWNSTREAM, frame)))
        } catch (e: Exception) {
            hub.logDownstream("send failed: ${e.message}")
        }
    }

    /** Clear queued responses and wait briefly so in-flight stragglers arrive and are dropped. */
    private fun drainStaleResponses(settleMs: Long = 50) {
        responseQueue.clear()
        val deadline = System.currentTimeMillis() + settleMs
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val stale = responseQueue.poll(remaining, TimeUnit.MILLISECONDS) ?: break
            hub.logControl("Discarded stale response: $stale")
        }
        responseQueue.clear()
    }

    fun disconnectPhone() {
        val conn = phoneConn
        phoneConn = null
        try {
            conn?.close()
        } catch (_: Exception) {
        }
    }
}
