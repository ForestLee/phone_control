package com.websocketpcm.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import java.io.BufferedReader
import java.io.InputStreamReader
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 微信拦截悬浮窗服务：Foreground Service，全屏覆盖阻断微信交互。
 *
 * 覆盖窗口添加/移除由以下两种机制驱动：
 *   1. [WechatAccessibilityService] 检测微信前台切换，发送 SHOW/HIDE 指令（精确，需用户在系统设置中启用）
 *   2. UsageStatsManager 定时轮询前台 App（1s），作为兜底
 *
 * 两种机制任意一种生效即可工作。
 * 如果两者都不可用，覆盖窗口不会显示（不会误拦其他 App）。
 *
 * Intent action：
 *   - [ACTION_START]：启动轮询兜底
 *   - [ACTION_SHOW_OVERLAY]：外部通知（AccessibilityService）显示覆盖
 *   - [ACTION_HIDE_OVERLAY]：外部通知（AccessibilityService）隐藏覆盖
 *   - [ACTION_STOP]：停止并移除覆盖
 *
 * 需要 SYSTEM_ALERT_WINDOW 权限。
 */
class WechatOverlayService : Service() {

    companion object {
        const val ACTION_START = "com.websocketpcm.recorder.WECHAT_OVERLAY_START"
        const val ACTION_SHOW_OVERLAY = "com.websocketpcm.recorder.WECHAT_OVERLAY_SHOW"
        const val ACTION_HIDE_OVERLAY = "com.websocketpcm.recorder.WECHAT_OVERLAY_HIDE"
        const val ACTION_STOP = "com.websocketpcm.recorder.WECHAT_OVERLAY_STOP"
        private const val TAG = "WechatOverlay"
        private const val NOTIFICATION_ID = 1003
        private const val CHANNEL_ID = "wechat_overlay_channel"
        private const val WECHAT_PKG = "com.tencent.mm"
        private const val POLL_INTERVAL_MS = 500L
        private const val POLL_RETRY_FAST_MS = 200L
    }

    private var windowManager: WindowManager? = null
    @Volatile private var overlayView: View? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var pollJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        Log.i(TAG, "Overlay service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                Log.i(TAG, "ACTION_START received")
                ensureForeground()
                if (WechatBlockControl.blocked) {
                    val pkg = getForegroundPackage()
                    if (pkg == WECHAT_PKG) {
                        Log.i(TAG, "Detected WeChat foreground, showing overlay")
                        addOverlay()
                    } else {
                        // 首次检测没命中（stats 可能还没累积），500ms 后重试一次
                        scope.launch {
                            delay(500L)
                            if (overlayView == null && WechatBlockControl.blocked) {
                                val pkg2 = getForegroundPackage()
                                if (pkg2 == WECHAT_PKG) {
                                    withContext(Dispatchers.Main) { addOverlay() }
                                }
                            }
                        }
                    }
                }
                startPolling()
            }
            ACTION_SHOW_OVERLAY -> {
                Log.i(TAG, "ACTION_SHOW_OVERLAY received")
                ensureForeground()
                addOverlay()
            }
            ACTION_HIDE_OVERLAY -> {
                Log.i(TAG, "ACTION_HIDE_OVERLAY received")
                removeOverlay()
            }
            ACTION_STOP -> {
                Log.i(TAG, "ACTION_STOP received")
                stopPolling()
                removeOverlay()
                WechatBlockControl.reset()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopPolling()
        removeOverlay()
        scope.cancel()
        super.onDestroy()
        Log.i(TAG, "Overlay service destroyed")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startPolling() {
        stopPolling()
        pollJob = scope.launch {
            Log.i(TAG, "Polling started (interval=${POLL_INTERVAL_MS}ms)")
            while (isActive && WechatBlockControl.blocked) {
                val pkg = getForegroundPackage()
                if (pkg == WECHAT_PKG) {
                    withContext(Dispatchers.Main) { addOverlay() }
                    delay(POLL_INTERVAL_MS)
                } else if (pkg != null && pkg != WECHAT_PKG && pkg != packageName) {
                    withContext(Dispatchers.Main) { removeOverlay() }
                    delay(POLL_INTERVAL_MS)
                } else {
                    // null / own package: 无法确认前台，快速重试
                    delay(POLL_RETRY_FAST_MS)
                }
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    // 日志去抖：500ms 轮询每次都命中同一前台包，只在变化时打印一次。
    @Volatile private var lastLoggedPkg: String? = null
    @Volatile private var detectionFailing = false

    private fun getForegroundPackage(): String? {
        // 1. UsageStatsManager queryEvents（ACTIVITY_RESUMED 事件，精确实时）
        getForegroundPackageUsageStats()?.let { return reportForeground("usagestats", it) }
        // 2. AccessibilityService 缓存的最后前台包名
        WechatBlockControl.lastForegroundPackage?.let { return reportForeground("accessibility cache", it) }
        // 3. dumpsys window（含 stderr，兼容更多 ROM）
        getForegroundPackageDumpsysWindow()?.let { return reportForeground("dumpsys window", it) }
        // 4. dumpsys activity（兜底）
        getForegroundPackageDumpsysActivity()?.let { return reportForeground("dumpsys activity", it) }
        if (!detectionFailing) {
            Log.w(TAG, "All foreground detection methods failed")
            detectionFailing = true
        }
        lastLoggedPkg = null
        return null
    }

    private fun reportForeground(method: String, pkg: String): String {
        if (pkg != lastLoggedPkg) {
            Log.i(TAG, "foreground changed ($method): ${lastLoggedPkg ?: "?"} -> $pkg")
            lastLoggedPkg = pkg
        }
        detectionFailing = false
        return pkg
    }

    /** 执行 shell 命令并返回 stdout+stderr。 */
    private fun execShell(cmd: String): String? {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            val sb = StringBuilder()
            val reader = BufferedReader(InputStreamReader(proc.inputStream))
            val errReader = BufferedReader(InputStreamReader(proc.errorStream))
            var line: String?
            while (reader.readLine().also { line = it } != null) sb.append(line).append('\n')
            while (errReader.readLine().also { line = it } != null) sb.append(line).append('\n')
            reader.close(); errReader.close(); proc.waitFor()
            sb.toString()
        } catch (e: Exception) { null }
    }

    private fun getForegroundPackageUsageStats(): String? {
        return try {
            val usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val now = System.currentTimeMillis()
            // 使用 queryEvents（ACTIVITY_RESUMED 事件，实时精确）
            // 不使用 queryUsageStats，因为 lastTimeUsed 会被后台活动更新，导致误判
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val events = usm.queryEvents(now - 30_000, now)
                val ev = android.app.usage.UsageEvents.Event()
                var lastPkg: String? = null
                while (events.getNextEvent(ev)) {
                    if (ev.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED) {
                        lastPkg = ev.packageName
                    }
                }
                lastPkg
            } else {
                val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 5_000, now)
                stats.sortedByDescending { it.lastTimeUsed }.firstOrNull()?.packageName
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 通过 dumpsys window 检测前台 App。
     *
     * 输出格式：
     *   mCurrentFocus=Window{… u0 com.tencent.mm/com.tencent.mm.ui.LauncherUI}
     */
    private fun getForegroundPackageDumpsysWindow(): String? {
        val output = execShell("dumpsys window windows 2>&1") ?: return null
        for (line in output.lines()) {
            if (line.contains("mCurrentFocus") || line.contains("mFocusedApp")) {
                val wStart = line.indexOf("Window{")
                if (wStart >= 0) {
                    val inner = line.substring(wStart + 7)
                    val close = inner.indexOf('}')
                    if (close > 0) {
                        for (part in inner.substring(0, close).split(" ")) {
                            if (part.contains("/")) {
                                val pkg = part.substringBefore("/")
                                Log.i(TAG, "dumpsys window -> $pkg")
                                return pkg
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    /**
     * 通过 dumpsys activity 检测前台 App（兜底方法，格式因 ROM 而异）。
     */
    private fun getForegroundPackageDumpsysActivity(): String? {
        val output = execShell("dumpsys activity activities 2>&1") ?: return null
        for (line in output.lines()) {
            if (line.contains("ResumedActivity")) {
                for (part in line.split(" ")) {
                    if (part.contains("/")) {
                        val pkg = part.substringBefore("/")
                        Log.i(TAG, "dumpsys activity -> $pkg")
                        return pkg
                    }
                }
            }
        }
        return null
    }

    private fun addOverlay() {
        if (overlayView != null) return
        val wm = windowManager ?: return
        val view = buildOverlayView()
        val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags, PixelFormat.OPAQUE
        )
        try {
            wm.addView(view, params)
            overlayView = view
            Log.i(TAG, "Overlay added")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add overlay: ${e.message}")
        }
    }

    private fun removeOverlay() {
        val view = overlayView ?: return
        val wm = windowManager ?: run { overlayView = null; return }
        try {
            wm.removeView(view)
            Log.i(TAG, "Overlay removed")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to remove overlay: ${e.message}")
        }
        overlayView = null
    }

    private fun buildOverlayView(): View {
        val container = FrameLayout(this)
        container.setBackgroundColor(Color.BLACK)
        container.setOnTouchListener { _, _ -> true }
        val text = TextView(this).apply {
            text = "微信已被拦截"
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        container.addView(text, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))
        return container
    }

    private fun ensureForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "WeChat Block Overlay",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Foreground notification for WeChat block overlay"
                setShowBadge(false)
            }
            (getSystemService(NotificationManager::class.java)).createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("WeChat Block")
            .setContentText("Blocking active")
            .setSmallIcon(R.drawable.ic_transparent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed: ${e.message}")
        }
    }
}
