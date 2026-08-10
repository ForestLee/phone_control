package com.websocketpcm.recorder

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * 微信拦截无障碍服务：监听前台 App 切换，触发覆盖窗口。
 *
 * 当微信进入前台且 [WechatBlockControl.blocked] 为 true 时，
 * 发送 ACTION_SHOW_OVERLAY 到 [WechatOverlayService]；
 * 当其他 App 进入前台时发送 ACTION_HIDE_OVERLAY。
 *
 * 用户在系统设置 > 无障碍 > 已安装的服务 中手动启用本服务。
 * 可通过 `am start -e request_wechat_perms 1` 引导跳转到设置页。
 */
class WechatAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "WechatAccessibility"
        private const val WECHAT_PKG = "com.tencent.mm"
        private const val HIDE_DEBOUNCE_MS = 300L

        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, WechatAccessibilityService::class.java).flattenToString()
            return try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                enabled.split(":", ";").any { it.equals(expected, ignoreCase = true) }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read accessibility services: ${e.message}")
                false
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable {
        sendAction(WechatOverlayService.ACTION_HIDE_OVERLAY)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val pkg = event.packageName?.toString() ?: return
        Log.i(TAG, "Window: pkg=$pkg")

        // 自己的覆盖窗口切换，忽略（否则 overlay 一显示就被自己隐藏）
        if (pkg == packageName) return

        // 缓存前台包名供 WechatOverlayService 兜底检测
        WechatBlockControl.lastForegroundPackage = pkg

        if (pkg == WECHAT_PKG) {
            mainHandler.removeCallbacks(hideRunnable)
            if (WechatBlockControl.blocked) {
                Log.i(TAG, "WeChat foreground detected, showing overlay")
                sendAction(WechatOverlayService.ACTION_SHOW_OVERLAY)
            }
        } else {
            mainHandler.removeCallbacks(hideRunnable)
            mainHandler.postDelayed(hideRunnable, HIDE_DEBOUNCE_MS)
        }
    }

    override fun onInterrupt() {}

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "AccessibilityService connected")
    }

    private fun sendAction(action: String) {
        val intent = Intent(this, WechatOverlayService::class.java).apply { this.action = action }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send $action: ${e.message}")
        }
    }
}
