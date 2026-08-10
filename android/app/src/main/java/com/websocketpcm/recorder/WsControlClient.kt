package com.websocketpcm.recorder

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.TimeUnit

/**
 * 手机侧唯一的 WebSocket 传输通道 — 连接服务器 ws://ip:9994，承载四类数据：
 * control / upstream / downstream / location_report（见 [WsFrame]）。
 *
 * 与 AudioCapture 一致的 OkHttp + CompletableDeferred 模式。
 * 连接建立后手机先发送 msg_type_control:msg_init_request（含 user 和 phone_name），
 * 服务器收到后返回 msg_type_control:msg_init_config 完成初始化。
 * 重连指数退避：1s→2s→5s→10s→30s→60s 封顶。
 */
class WsControlClient(
    val url: String,
    private val user: String,
    private val phoneName: String,
    private val dispatcher: ControlMessageDispatcher,
    private val onConnectionStateChanged: (Boolean) -> Unit = {},
    /** 收到 msg_type_downstream 二进制帧时回调（手机播放下游音频）。 */
    private val onDownstreamAudio: (ByteArray) -> Unit = {}
) {
    companion object {
        private const val TAG = "WsControlClient"
        // 两段式退避：快启动段（抓住瞬时抖动后的恢复机会）→ 抖动封顶段（避免惊群与过频唤醒）。
        private val FAST_RECONNECT_DELAYS = longArrayOf(1000L, 2000L, 4000L)
        private const val CAP_DELAY_MS = 8000L
        private const val JITTER_RANGE_MS = 4000L
        private const val MAX_PACKET_SIZE = 2048
        private const val TAILSCALE_RESTART_THRESHOLD_MS = 15 * 60 * 1000L
    }

    /** 依据第几次重连计算等待时间：快启动段用固定短间隔，之后封顶在 CAP+随机抖动。 */
    private fun reconnectDelay(attempt: Int): Long {
        val fastIdx = attempt - 1
        if (fastIdx < FAST_RECONNECT_DELAYS.size) {
            return FAST_RECONNECT_DELAYS[fastIdx]
        }
        return CAP_DELAY_MS + kotlin.random.Random.nextLong(JITTER_RANGE_MS + 1)
    }

    @Volatile
    private var initialized = false

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null
    private var client: OkHttpClient? = null
    private var webSocket: WebSocket? = null
    @Volatile private var _connected = false
    @Volatile private var didInitialize = false

    private val pokeChannel = Channel<Unit>(Channel.CONFLATED)
    private var lastFailure: String? = null
    @Volatile private var firstFailureTime: Long = 0L
    @Volatile private var tailscaleRestartTriggered = false

    val isConnected: Boolean get() = _connected

    fun poke() { pokeChannel.trySend(Unit) }

    /** 转发一条日志到控制服务器（msg_type_control:msg_log）。未完成 init 的链路不转发。 */
    fun sendLog(line: String) {
        if (!_connected || !initialized) return
        try {
            webSocket?.send(WsFrame.text(WsFrame.TYPE_CONTROL, "msg_log:$line"))
        } catch (_: Exception) {}
    }

    /** 发送上游音频（msg_type_upstream 二进制帧）。仅链路上且完成 init 后发送。 */
    fun sendUpstream(data: ByteArray) {
        if (!_connected || !initialized) return
        try {
            webSocket?.send(ByteString.of(*WsFrame.binary(WsFrame.TYPE_UPSTREAM, data)))
        } catch (_: Exception) {}
    }

    /** 发送定位上报（msg_type_location_report 文本帧）。仅链路上且完成 init 后发送。 */
    fun sendLocation(json: String) {
        if (!_connected || !initialized) return
        try {
            webSocket?.send(WsFrame.text(WsFrame.TYPE_LOCATION_REPORT, json))
        } catch (_: Exception) {}
    }

    fun start() {
        stop()
        firstFailureTime = 0L
        tailscaleRestartTriggered = false
        job = scope.launch {
            var attempt = 0
            while (isActive) {
                try {
                    connectAndListen()
                } catch (e: java.util.concurrent.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (didInitialize) {
                        attempt = 0
                        didInitialize = false
                        firstFailureTime = 0L
                        tailscaleRestartTriggered = false
                    }
                    if (firstFailureTime == 0L) {
                        firstFailureTime = System.currentTimeMillis()
                    }
                    attempt++
                    val delayMs = reconnectDelay(attempt)
                    Log.w(TAG, "Reconnect #$attempt in ${delayMs}ms (${e.message})")

                    // Tailscale 重启阈值逻辑（暂时注释，代码保留）：
                    // 连续失败超过 TAILSCALE_RESTART_THRESHOLD_MS 后，通过无障碍服务重启 Tailscale VPN。
//                    if (!tailscaleRestartTriggered) {
//                        val elapsed = System.currentTimeMillis() - firstFailureTime
//                        if (elapsed > TAILSCALE_RESTART_THRESHOLD_MS) {
//                            Log.w(TAG, "Reconnection failed for ${elapsed / 1000}s, requesting Tailscale restart")
//                            tailscaleRestartTriggered = true
//                            TailscaleAccessibilityService.requestRestart()
//                        }
//                    }

                    pokeChannel.tryReceive()
                    withTimeoutOrNull(delayMs) { pokeChannel.receive() }
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        try {
            webSocket?.close(1000, "Client stopped")
        } catch (_: Exception) {}
        webSocket = null
        try {
            client?.dispatcher?.executorService?.shutdown()
        } catch (_: Exception) {}
        client = null
        _connected = false
        didInitialize = false
        initialized = false
    }

    private suspend fun connectAndListen() {
        Log.i(TAG, "Connecting to $url")
        lastFailure = null
        didInitialize = false

        val connectedDeferred = kotlinx.coroutines.CompletableDeferred<WebSocket>()
        val closedDeferred = kotlinx.coroutines.CompletableDeferred<Unit>()

        client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(5, TimeUnit.SECONDS)
            .build()

        val request = Request.Builder().url(url).build()

        client!!.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                Log.i(TAG, "WebSocket connected to $url")
                connectedDeferred.complete(ws)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                Log.i(TAG, "Received: $text")
                val (type, payload) = WsFrame.splitText(text)
                val response = if (type == WsFrame.TYPE_CONTROL) {
                    handleMessage(payload)
                } else {
                    Log.w(TAG, "Unexpected text type: $type")
                    ""
                }
                if (response.isNotEmpty()) {
                    val wrapped = WsFrame.text(WsFrame.TYPE_CONTROL, response)
                    ws.send(wrapped)
                    Log.i(TAG, "Sent: $wrapped")
                }
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                val (type, payload) = WsFrame.splitBinary(bytes.toByteArray())
                if (type == WsFrame.TYPE_DOWNSTREAM) {
                    if (!initialized) {
                        Log.w(TAG, "Downstream frame before init, dropping")
                        return
                    }
                    Log.i(TAG, "Received downstream: ${payload.size} bytes")
                    onDownstreamAudio(payload)
                } else {
                    Log.w(TAG, "Unexpected binary type: $type (${bytes.size} bytes)")
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "Connection closed: $code $reason")
                _connected = false
                initialized = false
                lastFailure = "closed: $code $reason"
                onConnectionStateChanged(false)
                closedDeferred.complete(Unit)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                val msg = t.message ?: "unknown error"
                Log.w(TAG, "Connection failed: $msg")
                lastFailure = msg
                if (!connectedDeferred.isCompleted) {
                    connectedDeferred.completeExceptionally(t)
                }
                _connected = false
                initialized = false
                onConnectionStateChanged(false)
                closedDeferred.complete(Unit)
            }
        })

        webSocket = connectedDeferred.await()
        _connected = true
        Log.i(TAG, "WebSocket established")
        onConnectionStateChanged(true)

        val initRequest = WsFrame.text(WsFrame.TYPE_CONTROL, "msg_init_request:$user:$phoneName")
        webSocket!!.send(initRequest)
        Log.i(TAG, "Sent: $initRequest")

        closedDeferred.await()
        throw java.io.IOException(lastFailure ?: "Connection closed")
    }

    /** 处理一条 control 载荷（不含 msg_type_control 前缀）。 */
    private fun handleMessage(payload: String): String {
        val cmd = payload.split(":")[0]

        if (!initialized && cmd != "msg_init_config") {
            Log.w(TAG, "Not initialized, rejecting: $cmd")
            return "not init"
        }

        val result = dispatcher.dispatch(payload)
        if (cmd == "msg_init_config" && result == "ok") {
            initialized = true
            didInitialize = true
        }
        return result
    }
}
