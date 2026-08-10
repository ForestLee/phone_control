package com.websocketpcm.recorder

import android.util.Log

/**
 * 下行音频消费者 — 不再自持 WebSocket 连接。
 * 由合并后的唯一控制链路收到 msg_type_downstream 二进制帧后调用 [onFrame]，
 * 解码 PCM/Opus 并通过 [AudioPlayback] 播放。start/stop 由
 * msg_downstream_start/msg_downstream_stop 控制数据流，并联动上游 AEC。
 */
class DownstreamClient(
    private val audioPlayback: AudioPlayback,
    private val codec: String = "pcm",
    private val onConnected: () -> Unit = {},
    private val onDisconnected: () -> Unit = {},
    private val onStatus: (String) -> Unit = {}
) {
    companion object {
        private const val TAG = "DownstreamClient"
    }

    @Volatile private var active = false
    private var opusDecoder: OpusDecoder? = null

    /** 下行是否启用（msg_downstream_start 后 true，stop 后 false）。 */
    val isConnected: Boolean get() = active

    /** 收到一帧下游音频（msg_type_downstream payload），解码后播放。 */
    fun onFrame(bytes: ByteArray) {
        val dec = opusDecoder
        if (dec != null) {
            val pcm = dec.decode(bytes)
            if (pcm != null) audioPlayback.write(pcm)
        } else {
            audioPlayback.write(bytes)
        }
    }

    /** 启动下行：准备解码器、开始播放、开启上游 AEC（双工模式）。 */
    fun start() {
        stop()
        if (codec == "opus") {
            opusDecoder = OpusDecoder().also { it.start() }
        }
        audioPlayback.start()
        active = true
        Log.i(TAG, "Downstream started, codec=$codec")
        onConnected()
        onStatus("Downstream started")
    }

    /** 停止下行：释放播放器与解码器、关闭上游 AEC（单工模式）。 */
    fun stop() {
        active = false
        opusDecoder?.stop()
        opusDecoder = null
        audioPlayback.stop()
        Log.i(TAG, "Downstream stopped")
        onDisconnected()
        onStatus("Downstream stopped")
    }
}
