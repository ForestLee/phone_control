package com.websocketpcm.recorder

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.util.Log
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File

/**
 * 无界面版录音端 — 通过 intent extra 传递参数：
 *   am start -n com.websocketpcm.recorder/com.websocketpcm.recorder.MainActivity \
 *     -e ip 192.168.1.100 -e port 8766 [--ez save true]
 *
 * 无参数时自动使用上次保存的配置。
 * 请求权限后启动前台 Service 并结束 Activity。
 *
 * 微信拦截权限引导（一次性授权，需手动开启）：
 *   am start -n com.websocketpcm.recorder/.MainActivity -e request_wechat_perms 1
 * 引导用户开启悬浮窗权限。
 * 授权完成后即可通过 `python control.py ... wechat block|unblock` 远程控制。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val PREFS_NAME = "recorder_prefs"
        private const val KEY_IP = "last_ip"
        private const val KEY_PORT = "last_port"
        private const val KEY_SERVER_CONTROL_PORT = "last_server_control_port"
        private const val KEY_SAVE = "last_save"
        private const val KEY_PHONE_NAME = "phone_name"
        private const val KEY_USER = "user"
        private const val KEY_AUTOSTART_GUIDED = "autostart_guided_v3"
        private const val DEFAULT_IP = "remotecontrol.de5.net"
        private const val DEFAULT_PORT = 80
    }

    private var pendingIp: String? = null
    private var pendingPort = -1
    private var pendingSave = false
    private var pendingPhoneName: String? = null
    private var pendingUser: String? = null
    /** 仅请求微信拦截权限模式：不启动录音服务，引导完权限后直接 finish。 */
    private var wechatPermsOnlyMode = false
    /** 悬浮窗权限设置结果监听：授权后链式弹出使用情况权限。 */
    private val overlaySettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        if (Settings.canDrawOverlays(this)) {
            Log.i(TAG, "Overlay granted, continuing chain")
            continueAfterOverlay()
        } else {
            finish()
        }
    }

    /** 使用情况权限设置结果监听：返回后继续启动流程。 */
    private val usageStatsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        Log.i(TAG, "Returned from usage access settings, continuing")
        continueAfterUsageStats()
    }

    /** 忽略电池优化（后台运行）对话框结果监听：无论结果都继续。 */
    private val batteryOptLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        Log.i(TAG, "Returned from battery optimization request, continuing")
        continueAfterBatteryOpt()
    }

    /** 自启动设置页结果监听：返回后检查 Tailscale 无障碍。 */
    private val autoStartLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        Log.i(TAG, "Returned from auto-start settings, continuing")
        continueAfterAutoStart()
    }

    /** 运行时权限：一次性请求所有未授予的权限。 */
    private val multiplePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.all { it.value }) {
            Log.i(TAG, "All permissions granted")
            continueAfterRuntimePerms()
        } else {
            val denied = results.filter { !it.value }.keys
            Log.w(TAG, "Permissions denied: $denied")
            Toast.makeText(this, "部分权限被拒绝，无法启动服务", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 单独请求微信拦截权限模式：am start -e request_wechat_perms 1
        if (intent.getBooleanExtra("request_wechat_perms", false)) {
            wechatPermsOnlyMode = true
            guideWechatPermissions()
            return
        }

        // 单独请求 Tailscale 无障碍服务启用：am start -e request_tailscale_perms 1
        if (intent.getBooleanExtra("request_tailscale_perms", false)) {
            guideTailscaleAccessibility()
            return
        }

        killOldProcess()

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // 尽早保存启动参数到 prefs，确保后续启动仍能恢复
        val intentIp = intent.getStringExtra("ip")
        val intentPort = intent.getStringExtra("port")?.toIntOrNull()
        val intentPhoneName = intent.getStringExtra("phone_name")
        if (!intentIp.isNullOrBlank() && intentPort != null && intentPort > 0) {
            prefs.edit().putString(KEY_IP, intentIp).putInt(KEY_PORT, intentPort)
                .putInt(KEY_SERVER_CONTROL_PORT, intentPort).apply()
            pendingIp = intentIp
            pendingPort = intentPort
        } else {
            pendingIp = prefs.getString(KEY_IP, null)
            pendingPort = prefs.getInt(KEY_SERVER_CONTROL_PORT, -1)
        }
        if (!intentPhoneName.isNullOrBlank()) {
            prefs.edit().putString(KEY_PHONE_NAME, intentPhoneName).apply()
            pendingPhoneName = intentPhoneName
        } else {
            pendingPhoneName = prefs.getString(KEY_PHONE_NAME, null)
        }
        val intentUser = intent.getStringExtra("user")
        if (!intentUser.isNullOrBlank()) {
            prefs.edit().putString(KEY_USER, intentUser).apply()
            pendingUser = intentUser
        } else {
            pendingUser = prefs.getString(KEY_USER, null)
        }
        pendingSave = if (intent.hasExtra("save")) {
            intent.getBooleanExtra("save", false)
        } else {
            prefs.getBoolean(KEY_SAVE, false)
        }

        if (isOldInstanceAlive()) {
            Log.i(TAG, "Old instance alive and responsive, skip")
            finish()
            return
        }

        if (pendingIp.isNullOrBlank() || pendingPort <= 0 || pendingUser.isNullOrBlank()) {
            showServerInputDialog()
            return
        }

        startPermissionChain()
    }

    /** 弹出服务器地址、端口号和用户名输入对话框（支持 IP 地址或 DNS 名称）。 */
    private fun showServerInputDialog() {
        val ipInput = EditText(this).apply {
            hint = "例如 192.168.1.100 或 server.local"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            val displayIp = pendingIp ?: DEFAULT_IP
            text = android.text.Editable.Factory.getInstance().newEditable(displayIp)
            setPaddingRelative(12, 12, 12, 12)
        }
        val portInput = EditText(this).apply {
            hint = "例如 80"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            val displayPort = if (pendingPort > 0) pendingPort else DEFAULT_PORT
            text = android.text.Editable.Factory.getInstance().newEditable(displayPort.toString())
            setPaddingRelative(12, 12, 12, 12)
        }
        val userInput = EditText(this).apply {
            hint = "用户名（必填）"
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            text = android.text.Editable.Factory.getInstance().newEditable(pendingUser ?: "")
            setPaddingRelative(12, 12, 12, 12)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 16)
            addView(ipInput, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).also { it.bottomMargin = 16 })
            addView(portInput, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).also { it.bottomMargin = 16 })
            addView(userInput, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle("Remote Talker")
            .setMessage("请输入服务器连接信息")
            .setView(layout)
            .setPositiveButton("连接") { _, _ ->
                val ip = ipInput.text.toString().trim()
                val port = portInput.text.toString().trim().toIntOrNull()
                val user = userInput.text.toString().trim()
                if (ip.isBlank() || port == null || port <= 0) {
                    Toast.makeText(this, "请输入有效的地址和端口号", Toast.LENGTH_SHORT).show()
                    showServerInputDialog()
                    return@setPositiveButton
                }
                if (user.isBlank()) {
                    Toast.makeText(this, "用户名不能为空", Toast.LENGTH_SHORT).show()
                    showServerInputDialog()
                    return@setPositiveButton
                }
                pendingIp = ip
                pendingPort = port
                pendingUser = user
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().apply {
                    putString(KEY_IP, ip)
                    putInt(KEY_PORT, port)
                    putInt(KEY_SERVER_CONTROL_PORT, port)
                    putString(KEY_USER, user)
                    apply()
                }
                startPermissionChain()
            }
            .setNegativeButton("取消") { _, _ -> finish() }
            .setCancelable(false)
            .show()
    }

    /** IP/Port 已就绪，开始权限链：悬浮窗 → 使用情况 → 运行时权限 → 启动服务。 */
    private fun startPermissionChain() {
        if (!Settings.canDrawOverlays(this)) {
            Log.i(TAG, "Overlay not granted, opening settings (step 1)")
            val settingsIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:$packageName"))
            try {
                overlaySettingsLauncher.launch(settingsIntent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to open overlay settings: ${e.message}")
                finish()
            }
            return
        }
        continueAfterOverlay()
    }

    /** 悬浮窗已授权 → 检查使用情况权限。 */
    private fun continueAfterOverlay() {
        if (!hasUsageStatsPermission()) {
            Log.i(TAG, "Usage stats not granted, opening settings (step 2)")
            usageStatsLauncher.launch(
                Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS)
            )
            return
        }
        continueAfterUsageStats()
    }

    /** 使用情况已授权 → 一次性请求所有运行时权限，然后启动服务。 */
    private fun continueAfterUsageStats() {
        if (pendingIp.isNullOrBlank() || pendingPort <= 0 || pendingUser.isNullOrBlank()) {
            Toast.makeText(this, "Usage: -e ip <addr> -e port <num> -e user <name> [--ez save true]\nOr run without params to use last saved config.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        // 移除已授予的权限
        perms.removeAll { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
        if (perms.isEmpty()) {
            continueAfterRuntimePerms()
        } else {
            multiplePermLauncher.launch(perms.toTypedArray())
        }
    }

    /** 运行时权限已就绪 → 请求忽略电池优化（允许后台运行）。 */
    private fun continueAfterRuntimePerms() {
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            Log.i(TAG, "Battery optimization active, requesting ignore (background running)")
            try {
                val intent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:$packageName")
                )
                batteryOptLauncher.launch(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to request ignore battery optimization: ${e.message}")
                continueAfterBatteryOpt()
            }
            return
        }
        continueAfterBatteryOpt()
    }

    /** 电池优化已处理 → 引导开启自启动（仅首次）。 */
    private fun continueAfterBatteryOpt() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_AUTOSTART_GUIDED, false)) {
            continueAfterAutoStart()
            return
        }
        // 逐个尝试厂商自启动页：launch() 找不到 Activity 会同步抛异常，借此探测可用性。
        for (intent in buildAutoStartIntents()) {
            try {
                autoStartLauncher.launch(intent)
                prefs.edit().putBoolean(KEY_AUTOSTART_GUIDED, true).apply()
                Log.i(TAG, "Opened auto-start page: ${intent.component}")
                return
            } catch (e: Exception) {
                Log.w(TAG, "Auto-start candidate failed: ${intent.component} (${e.message})")
            }
        }
        // 全部失败：回退到应用详情页，且不标记已引导（下次启动重试）。
        Log.w(TAG, "No auto-start page available; opening app details (will retry next launch)")
        try {
            autoStartLauncher.launch(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:$packageName")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open app details: ${e.message}")
            continueAfterAutoStart()
        }
    }

    /** 自启动已处理 → 引导启用 Tailscale 无障碍服务（每次启动检查，直到启用为止）。 */
    private fun continueAfterAutoStart() {
        if (TailscaleAccessibilityService.isEnabled(this)) {
            Log.i(TAG, "Tailscale accessibility service is enabled")
            startMsgHandleService()
            return
        }
        Log.i(TAG, "Tailscale accessibility not enabled, opening settings")
        Toast.makeText(this,
            "需要启用 Tailscale 重启无障碍服务\n请在设置 > 无障碍 > 已安装的服务中启用",
            Toast.LENGTH_LONG).show()
        try {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open accessibility settings: ${e.message}")
        }
        startMsgHandleService()
    }

    /** 按厂商返回自启动管理页候选 Intent 列表（按优先级排列）。 */
    private fun buildAutoStartIntents(): List<Intent> {
        val manufacturer = Build.MANUFACTURER.lowercase()
        data class Candidate(val pkg: String, val cls: String)
        val candidates: List<Candidate> = when {
            manufacturer.contains("xiaomi") || manufacturer.contains("redmi") -> listOf(
                Candidate("com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity")
            )
            manufacturer.contains("huawei") || manufacturer.contains("honor") -> listOf(
                Candidate("com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                Candidate("com.huawei.systemmanager",
                    "com.huawei.systemmanager.optimize.bootstart.BootStartActivity")
            )
            manufacturer.contains("meizu") -> listOf(
                Candidate("com.meizu.safe",
                    "com.meizu.safe.permission.AutoStartActivity"),
                Candidate("com.meizu.safe",
                    "com.meizu.safe.SecurityMainActivity")
            )
            manufacturer.contains("oppo") || manufacturer.contains("oneplus") ||
                manufacturer.contains("realme") -> listOf(
                Candidate("com.coloros.safecenter",
                    "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                Candidate("com.oppo.safe",
                    "com.oppo.safe.permission.startup.StartupAppListActivity")
            )
            manufacturer.contains("vivo") -> listOf(
                Candidate("com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")
            )
            manufacturer.contains("samsung") -> listOf(
                Candidate("com.samsung.android.lool",
                    "com.samsung.android.sm.ui.battery.BatteryActivity")
            )
            else -> emptyList()
        }
        return candidates.map { c ->
            Intent().apply {
                component = android.content.ComponentName(c.pkg, c.cls)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    /**
     * 引导用户开启微信拦截悬浮窗权限。
     * 跳转到系统设置页开启SYSTEM_ALERT_WINDOW。
     * 授权完成后重新运行 am start -e request_wechat_perms 1 确认。
     */
    private fun guideWechatPermissions() {
        if (Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "悬浮窗权限已授权", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        Toast.makeText(this,
            "需要开启悬浮窗权限\n请在设置中允许「remote_client」显示悬浮窗",
            Toast.LENGTH_LONG).show()
        try {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:$packageName"))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start overlay permission settings: ${e.message}")
        }
        finish()
    }

    /**
     * 引导用户启用 Tailscale 重启无障碍服务。
     * 跳转到系统无障碍设置页，用户需手动启用「Tailscale 重启」服务。
     * 授权完成后重新运行 am start -e request_tailscale_perms 1 确认。
     */
    private fun guideTailscaleAccessibility() {
        if (TailscaleAccessibilityService.isEnabled(this)) {
            Toast.makeText(this, "Tailscale 无障碍服务已启用", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        Toast.makeText(this,
            "需要启用 Tailscale 重启无障碍服务\n请在设置 > 无障碍 > 已安装的服务中启用",
            Toast.LENGTH_LONG).show()
        try {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start accessibility settings: ${e.message}")
        }
        finish()
    }

    /** 检查使用情况访问权限（PACKAGE_USAGE_STATS）。 */
    private fun hasUsageStatsPermission(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                packageName
            )
        }
        return mode == android.app.AppOpsManager.MODE_ALLOWED
    }

    private fun isOldInstanceAlive(): Boolean {
        val pidFile = File(filesDir, "app.pid")
        if (!pidFile.exists()) return false
        val pid = pidFile.readText().trim().toIntOrNull() ?: return false
        if (pid == Process.myPid()) return false
        return try {
            File("/proc/$pid/status").exists()
        } catch (_: Exception) {
            false
        }
    }

    private fun killOldProcess() {
        val pidFile = File(filesDir, "app.pid")
        if (pidFile.exists()) {
            val pid = pidFile.readText().trim().toIntOrNull()
            if (pid != null && pid != Process.myPid()) {
                Log.i(TAG, "Killing old process PID=$pid")
                try { Process.killProcess(pid) } catch (_: Exception) {}
                Thread.sleep(300)
            }
        }
    }


    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // singleTask 模式下新 Intent 到达时重新处理（保存参数、重启服务）
        if (!intent.getBooleanExtra("request_wechat_perms", false) &&
            !intent.getBooleanExtra("request_tailscale_perms", false)) {
            val ip = intent.getStringExtra("ip")
            val port = intent.getStringExtra("port")?.toIntOrNull()
            if (!ip.isNullOrBlank() && port != null && port > 0) {
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().apply {
                    putString(KEY_IP, ip)
                    putInt(KEY_PORT, port)
                    putInt(KEY_SERVER_CONTROL_PORT, port)
                    putBoolean(KEY_SAVE, intent.getBooleanExtra("save", false))
                    val phoneName = intent.getStringExtra("phone_name")
                    if (!phoneName.isNullOrBlank()) putString(KEY_PHONE_NAME, phoneName)
                    val user = intent.getStringExtra("user")
                    if (!user.isNullOrBlank()) putString(KEY_USER, user)
                    apply()
                }
                Log.i(TAG, "onNewIntent: params updated from intent")
            }
        }
    }

    private fun startMsgHandleService() {
        val ip = pendingIp ?: return
        val port = pendingPort
        val user = pendingUser ?: return

        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().apply {
            putString(KEY_IP, ip)
            putInt(KEY_PORT, port)
            putInt(KEY_SERVER_CONTROL_PORT, port)
            putBoolean(KEY_SAVE, pendingSave)
            if (!pendingPhoneName.isNullOrBlank()) putString(KEY_PHONE_NAME, pendingPhoneName)
            putString(KEY_USER, user)
            apply()
        }

        val serviceIntent = Intent(this, MsgHandleService::class.java).apply {
            putExtra("ip", ip)
            putExtra("port", port)
            putExtra("save", pendingSave)
            if (!pendingPhoneName.isNullOrBlank()) putExtra("phone_name", pendingPhoneName)
            putExtra("user", user)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }

        finish()
    }

}
