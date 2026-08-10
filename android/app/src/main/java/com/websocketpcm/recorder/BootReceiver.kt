package com.websocketpcm.recorder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * 开机广播接收器：设备重启后自动启动 [MsgHandleService]，
 * 由 [MsgHandleService.restoreWechatBlockState] 恢复持久化的微信拦截状态。
 *
 * 需要 RECEIVE_BOOT_COMPLETED 权限。
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        Log.i(TAG, "Boot completed, starting MsgHandleService")
        try {
            val serviceIntent = Intent(context, MsgHandleService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
            Log.i(TAG, "MsgHandleService started")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start MsgHandleService on boot: ${e.message}")
        }
    }
}
