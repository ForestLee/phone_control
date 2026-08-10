package com.websocketpcm.recorder

import android.util.Log

/**
 * 控制消息分发器 — 无状态，按 cmd 分发到各命令回调。
 * 被 WsControlClient（手机作 client）与 PhoneControlServer（手机作 server）共用；
 * 每条链路自己持有 initialized 状态，分发器本身不关心初始化。
 */
class ControlMessageDispatcher(
    private val onInitConfig: (json: String) -> String,
    private val onUpstreamStart: (ip: String?, port: Int?) -> String,
    private val onUpstreamStop: () -> String,
    private val onUpstreamStatus: () -> String,
    private val onExit: () -> String,
    private val onLocationReportStart: (interval: Long, serverIp: String, serverPort: Int) -> String,
    private val onLocationReportStop: () -> String,
    private val onLocationReportStatus: () -> String,
    private val onDownstreamStart: (ip: String, port: Int) -> String,
    private val onDownstreamStop: () -> String,
    private val onDownstreamStatus: () -> String,
    private val onWechatBlock: () -> String = { "error:not implemented" },
    private val onWechatUnblock: () -> String = { "error:not implemented" },
    private val onWechatStatus: () -> String = { "error:not implemented" },
    private val onVolumeIncrease: () -> String = { "error:not implemented" },
    private val onVolumeDecrease: () -> String = { "error:not implemented" },
    private val onUploadHistLoc: () -> String = { "ok:[]" }
) {
    companion object {
        private const val TAG = "ControlMsgDispatcher"
    }

    fun dispatch(msg: String): String {
        val parts = msg.split(":")
        val cmd = parts[0]

        return try {
            when (cmd) {
                "msg_init_config" -> {
                    val json = parts.drop(1).joinToString(":")
                    onInitConfig(json)
                }
                "msg_upstream_start" -> {
                    val ip = parts.getOrNull(1)
                    val port = parts.getOrNull(2)?.toIntOrNull()
                    tryCatch("msg_upstream_start") { onUpstreamStart(ip, port) }
                }
                "msg_upstream_stop" -> tryCatch("msg_upstream_stop") { onUpstreamStop() }
                "msg_upstream_status" -> tryCatch("msg_upstream_status") { onUpstreamStatus() }
                "msg_exit" -> tryCatch("msg_exit") { onExit() }
                "msg_location_report_start" -> {
                    val interval = parts.getOrNull(1)?.toLongOrNull() ?: 5000L
                    val serverIp = parts.getOrNull(2) ?: ""
                    val serverPort = parts.getOrNull(3)?.toIntOrNull() ?: 9998
                    tryCatch("msg_location_report_start") { onLocationReportStart(interval, serverIp, serverPort) }
                }
                "msg_location_report_stop" -> tryCatch("msg_location_report_stop") { onLocationReportStop() }
                "msg_location_report_status" -> tryCatch("msg_location_report_status") { onLocationReportStatus() }
                "msg_downstream_start" -> {
                    val serverIp = parts.getOrNull(1) ?: ""
                    val serverPort = parts.getOrNull(2)?.toIntOrNull() ?: 9995
                    tryCatch("msg_downstream_start") { onDownstreamStart(serverIp, serverPort) }
                }
                "msg_downstream_stop" -> tryCatch("msg_downstream_stop") { onDownstreamStop() }
                "msg_downstream_status" -> tryCatch("msg_downstream_status") { onDownstreamStatus() }
                "msg_wechat_block" -> tryCatch("msg_wechat_block") { onWechatBlock() }
                "msg_wechat_unblock" -> tryCatch("msg_wechat_unblock") { onWechatUnblock() }
                "msg_wechat_status" -> tryCatch("msg_wechat_status") { onWechatStatus() }
                "msg_volume_increase" -> tryCatch("msg_volume_increase") { onVolumeIncrease() }
                "msg_volume_decrease" -> tryCatch("msg_volume_decrease") { onVolumeDecrease() }
                "msg_upload_hist_loc" -> tryCatch("msg_upload_hist_loc") { onUploadHistLoc() }
                else -> "error:unknown command"
            }
        } catch (e: Exception) {
            Log.e(TAG, "Fatal error handling $cmd: ${e.message}")
            "error:${e.message}"
        }
    }

    private fun tryCatch(label: String, block: () -> String): String {
        return try {
            block()
        } catch (e: Exception) {
            Log.e(TAG, "Error handling $label: ${e.message}")
            "error:${e.message}"
        }
    }
}
