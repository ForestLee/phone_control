package com.websocketpcm.recorder

import android.util.Log

/**
 * 微信拦截控制单例：维护 block 开关，
 * 供 [WechatOverlayService] 与 [WechatAccessibilityService] 读取决策。
 *
 * 写入由 [MsgHandleService] 在收到 UDP 命令（msg_wechat_block / msg_wechat_unblock）时调用，
 * 读取由 [WechatAccessibilityService] 在微信前台切换时调用，
 * 触发 [WechatOverlayService] 添加/移除全屏覆盖窗口。
 *
 * 使用 @Volatile 保证可见性：写入线程（UDP 处理）与读取线程（Accessibility 事件）不同。
 */
object WechatBlockControl {
    private const val TAG = "WechatBlockControl"

    @Volatile
    @JvmField
    var blocked: Boolean = false

    /**
     * AccessibilityService 缓存的最新前台 App 包名。
     * [WechatAccessibilityService] 在每个窗口切换事件中更新此值。
     * [WechatOverlayService] 读取此值作为兜底检测手段。
     */
    @Volatile
    @JvmField
    var lastForegroundPackage: String? = null

    fun reset() {
        blocked = false
        lastForegroundPackage = null
        Log.i(TAG, "State reset")
    }
}
