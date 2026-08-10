package com.websocketpcm.recorder

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Tailscale 重启无障碍服务：当 control WebSocket 断开超过 15 分钟时，
 * 自动打开 Tailscale app 并切换 VPN 开关（关闭→等待2s→打开）。
 *
 * 用户需在系统设置 > 无障碍 > 已安装的服务 中手动启用本服务。
 * 服务启用后系统调用 onServiceConnected，存储静态 instance 供外部调用。
 */
class TailscaleAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "TailscaleA11y"
        private const val TAILSCALE_PKG = "com.tailscale.ipn"

        @Volatile
        private var instance: TailscaleAccessibilityService? = null

        /** 外部调用入口：请求重启 Tailscale。如果服务未启用则为 no-op。 */
        fun requestRestart() {
            val svc = instance
            if (svc != null) {
                svc.startRestart()
            } else {
                Log.w(TAG, "requestRestart called but service is not running (not enabled?)")
            }
        }

        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, TailscaleAccessibilityService::class.java).flattenToString()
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

    private enum class State { IDLE, LAUNCHING, TOGGLE_OFF, WAITING, TOGGLE_ON, DONE }

    @Volatile
    private var state = State.IDLE
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Service connected")
    }

    override fun onDestroy() {
        instance = null
        scope.cancel()
        super.onDestroy()
        Log.i(TAG, "Service destroyed")
    }

    override fun onInterrupt() {}

    private fun startRestart() {
        if (state != State.IDLE) {
            Log.w(TAG, "Restart already in progress (state=$state), ignoring")
            return
        }
        Log.i(TAG, "Starting Tailscale restart sequence")
        state = State.LAUNCHING

        val intent = packageManager.getLaunchIntentForPackage(TAILSCALE_PKG)
        if (intent == null) {
            Log.e(TAG, "Tailscale app not found ($TAILSCALE_PKG)")
            state = State.IDLE
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (state == State.IDLE) return

        val pkg = event.packageName?.toString() ?: return
        Log.d(TAG, "Event: pkg=$pkg type=0x${event.eventType.toString(16)} state=$state")

        if (state == State.LAUNCHING && pkg == TAILSCALE_PKG) {
            Log.i(TAG, "Tailscale app window detected, waiting for UI to settle")
            state = State.TOGGLE_OFF
            scope.launch {
                delay(1500)
                val wasChecked = findAndClickToggle()
                if (wasChecked == null) {
                    Log.e(TAG, "Could not find toggle in Tailscale app, aborting restart")
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    state = State.IDLE
                    return@launch
                }

                if (wasChecked) {
                    Log.i(TAG, "Toggle was ON (connected), turned OFF. Waiting 2s before turning back ON.")
                    state = State.WAITING
                    delay(2000)
                    state = State.TOGGLE_ON
                    findAndClickToggle()
                } else {
                    Log.i(TAG, "Toggle was OFF (disconnected), turning ON directly.")
                }

                state = State.DONE
                delay(1000)
                performGlobalAction(GLOBAL_ACTION_BACK)
                delay(300)
                performGlobalAction(GLOBAL_ACTION_BACK)
                state = State.IDLE
                Log.i(TAG, "Tailscale restart sequence completed")
            }
        }
    }

    /**
     * 查找 Tailscale app 中的 VPN 开关并点击。
     * @return 开关点击前的 isChecked 状态，null 表示未找到开关。
     */
    private fun findAndClickToggle(): Boolean? {
        val root = rootInActiveWindow ?: run {
            Log.w(TAG, "rootInActiveWindow is null")
            return null
        }

        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        collectNodes(root, allNodes)

        Log.d(TAG, "Scanning ${allNodes.size} nodes for toggle")

        val toggle = allNodes.firstOrNull { node ->
            val cls = node.className?.toString() ?: ""
            cls == "android.widget.Switch" ||
            cls == "android.widget.ToggleButton" ||
            cls == "android.widget.CheckBox" ||
            cls.contains("Switch", ignoreCase = true) ||
            (node.isCheckable && node.isClickable)
        }

        if (toggle != null) {
            val wasChecked = toggle.isChecked
            Log.i(TAG, "Found toggle: className=${toggle.className}, isChecked=$wasChecked")
            val target = if (toggle.isClickable) toggle else findClickableParent(toggle)
            if (target != null) {
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                Log.i(TAG, "Clicked toggle (wasChecked=$wasChecked)")
            } else {
                toggle.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                Log.i(TAG, "Clicked toggle directly (wasChecked=$wasChecked)")
            }
            return wasChecked
        }

        Log.w(TAG, "No toggle found. Node classes: ${allNodes.mapNotNull { it.className }.distinct()}")
        return null
    }

    private fun findClickableParent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable) return current
            current = current.parent
        }
        return null
    }

    private fun collectNodes(node: AccessibilityNodeInfo, list: MutableList<AccessibilityNodeInfo>) {
        list.add(node)
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collectNodes(it, list) }
        }
    }
}
