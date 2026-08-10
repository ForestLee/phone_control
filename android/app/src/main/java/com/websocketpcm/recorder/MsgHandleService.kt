package com.websocketpcm.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicReference

class MsgHandleService : Service() {

    companion object {
        private const val TAG = "MsgHandleService"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "recorder_channel"
        private const val ACTION_STOP = "com.websocketpcm.recorder.STOP"
        private const val PREFS_NAME = "recorder_prefs"
        private const val KEY_IP = "last_ip"
        private const val KEY_PORT = "last_port"
        private const val KEY_SAVE = "last_save"
        private const val KEY_SERVER_CONTROL_PORT = "last_server_control_port"
        private const val KEY_PHONE_NAME = "phone_name"
        private const val KEY_USER = "user"
        private const val DEFAULT_SERVER_CONTROL_PORT = 9994
        private const val KEY_WECHAT_BLOCKED = "wechat_blocked"
        private const val KEY_DISCONNECT_LOCATION = "disconnect_location"
        private const val KEY_DISCONNECT_LOCATION_INTERVAL = "disconnect_location_interval"
        private const val KEY_RECORDING_VOLUME = "recording_volume"
    }

    private var audioCapture: AudioCapture? = null
    private var controlWs: WsControlClient? = null
    private var controlDispatcher: ControlMessageDispatcher? = null
    private var phoneControlServer: PhoneControlServer? = null
    private var logcatForwarder: LogcatForwarder? = null
    private var offlineLocationManager: OfflineLocationManager? = null
    // 双向链路状态：client（手机主动连服务器）与 server（服务器拨入手机）任一在线即视为控制在线。
    @Volatile private var clientLinkConnected = false
    @Volatile private var serverLinkConnected = false
    @Volatile private var controlOverallConnected = false
    @Volatile private var disconnectLocationEnabled = true
    @Volatile private var disconnectLocationInterval = 5000L
    private var isForeground = false

    private var downstreamClient: DownstreamClient? = null
    private val downstreamAudioPlayback = AudioPlayback()

    // In-memory config from server init message
    private var initLocationReportInterval = 5000L
    @Volatile private var codec = "pcm"

    private val reportScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile private var locationReportEnabled = false
    private var locationReportInterval = 5000L
    private val latestLocation = AtomicReference<Location?>(null)
    private var locationReporterJob: Job? = null

    // GPS 监听与定位上报绑定：location_report_start 才注册 GPS，stop 时释放。
    private var locationListener: LocationListener? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Version (build time): ${BuildConfig.BUILD_TIME}")
        createNotificationChannel()
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).let { prefs ->
            disconnectLocationEnabled = prefs.getBoolean(KEY_DISCONNECT_LOCATION, true)
            disconnectLocationInterval = prefs.getLong(KEY_DISCONNECT_LOCATION_INTERVAL, 5000L)
        }
        offlineLocationManager = OfflineLocationManager(this)
        controlDispatcher = ControlMessageDispatcher(
            onInitConfig = { json -> handleMsgInitConfig(json) },
            onUpstreamStart = { ip, port -> handleMsgUpstreamStart(ip, port) },
            onUpstreamStop = { handleMsgUpstreamStop() },
            onUpstreamStatus = { handleMsgUpstreamStatus() },
            onExit = { handleMsgExit() },
            onLocationReportStart = { interval, serverIp, serverPort ->
                handleMsgLocationReportStart(interval, serverIp, serverPort)
            },
            onLocationReportStop = { handleMsgLocationReportStop() },
            onLocationReportStatus = { handleMsgLocationReportStatus() },
            onDownstreamStart = { ip, port -> handleMsgDownstreamStart(ip, port) },
            onDownstreamStop = { handleMsgDownstreamStop() },
            onDownstreamStatus = { handleMsgDownstreamStatus() },
            onWechatBlock = { handleMsgWechatBlock() },
            onWechatUnblock = { handleMsgWechatUnblock() },
            onWechatStatus = { handleMsgWechatStatus() },
            onVolumeIncrease = { handleMsgVolumeChange(+1) },
            onVolumeDecrease = { handleMsgVolumeChange(-1) },
            onUploadHistLoc = { handleMsgUploadHistLoc() }
        )
        phoneControlServer = PhoneControlServer(
            port = DEFAULT_SERVER_CONTROL_PORT,
            user = { user() },
            phoneName = { phoneName() },
            dispatcher = controlDispatcher!!,
            onConnectionStateChanged = { connected -> onServerLinkChanged(connected) },
            onDownstreamAudio = { bytes -> downstreamClient?.onFrame(bytes) }
        )
        phoneControlServer?.startServer()
        startControlWs()
        logcatForwarder = LogcatForwarder { line -> sendControlLog(line) }
        logcatForwarder?.start()
        File(filesDir, "app.pid").writeText(Process.myPid().toString())
        restoreWechatBlockState()
        if (!TailscaleAccessibilityService.isEnabled(this)) {
            Log.w(TAG, "Tailscale accessibility service not enabled. " +
                    "Run: am start -n com.websocketpcm.recorder/.MainActivity -e request_tailscale_perms 1")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "onStartCommand: intent=$intent action=${intent?.action}")

        when (intent?.action) {
            ACTION_STOP -> {
                doStopRecording()
                return START_STICKY
            }
            else -> {
                val ip = intent?.getStringExtra("ip")
                val port = intent?.getIntExtra("port", -1) ?: -1
                val save = intent?.getBooleanExtra("save", false) ?: false

                if (!ip.isNullOrBlank() && port > 0) {
                    saveParams(ip, port, save)
                    val phoneName = intent.getStringExtra("phone_name")
                    val user = intent.getStringExtra("user")
                    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().apply {
                        if (!phoneName.isNullOrBlank()) putString(KEY_PHONE_NAME, phoneName)
                        if (!user.isNullOrBlank()) putString(KEY_USER, user)
                        apply()
                    }
                    Log.i(TAG, "Params saved: $ip:$port save=$save, waiting for control commands")
                } else {
                    Log.i(TAG, "Service started, waiting for control commands")
                }
                ensureForeground()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopLocationReporting()
        stopDownstream()
        stopWechatOverlay()
        reportScope.cancel()
        logcatForwarder?.stop()
        logcatForwarder = null
        offlineLocationManager?.stop()
        controlWs?.stop()
        controlWs = null
        phoneControlServer?.stopServer()
        phoneControlServer = null
        doStopRecording()
        super.onDestroy()
    }

    private fun startControlWs() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // 连接目标固定来自用户输入框（MainActivity 写入的 KEY_IP/KEY_SERVER_CONTROL_PORT），
        // 不再受服务器 msg_init_config 中 server_ip 的影响。
        val ip = prefs.getString(KEY_IP, null)
        if (ip.isNullOrBlank()) {
            Log.w(TAG, "No server IP available, cannot start control WebSocket")
            return
        }
        val dispatcher = controlDispatcher ?: return
        val port = prefs.getInt(KEY_SERVER_CONTROL_PORT, DEFAULT_SERVER_CONTROL_PORT)
        val url = "ws://$ip:$port"
        val name = phoneName()
        val user = prefs.getString(KEY_USER, "").orEmpty()
        Log.i(TAG, "Starting control WebSocket client to $url (user=$user, phoneName=$name)")
        controlWs = WsControlClient(
            url = url,
            user = user,
            phoneName = name,
            dispatcher = dispatcher,
            onConnectionStateChanged = { connected -> onClientLinkChanged(connected) },
            onDownstreamAudio = { bytes -> downstreamClient?.onFrame(bytes) }
        )
        controlWs?.start()
    }

    private fun phoneName(): String {
        return (android.provider.Settings.Global.getString(contentResolver, "device_name")
            ?: Build.MODEL).replace(" ", "")
    }

    /** 用户标识：首次启动对话框填写的用户名，连接身份与 msg_init_request 使用。 */
    private fun user(): String {
        return getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_USER, "") ?: ""
    }

    /** 日志转发：同时往两条链路发送，各自内部按 initialized 门控，只有完成 init 的链路真正发出。 */
    private fun sendControlLog(line: String) {
        controlWs?.sendLog(line)
        phoneControlServer?.sendLog(line)
    }

    private fun onClientLinkChanged(connected: Boolean) {
        clientLinkConnected = connected
        updateControlOverall()
    }

    private fun onServerLinkChanged(connected: Boolean) {
        serverLinkConnected = connected
        updateControlOverall()
    }

    /** 聚合双链路状态：任一链路在线即控制在线，只在整体状态翻转时触发一次回调。 */
    private fun updateControlOverall() {
        val overall = clientLinkConnected || serverLinkConnected
        if (overall == controlOverallConnected) return
        controlOverallConnected = overall
        onControlConnectionChanged(overall)
    }

    private fun handleMsgUpstreamStart(ip: String?, port: Int?): String {
        Log.i(TAG, "WS command: msg_upstream_start ip=$ip port=$port")
        // 数据走合并后的唯一控制链路，ip/port 参数不再用于建立连接。
        val save = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SAVE, false)
        doStartRecording(save)
        return "ok:recording"
    }

    private fun handleMsgUpstreamStop(): String {
        Log.i(TAG, "WS command: msg_upstream_stop")
        doStopRecording()
        return "ok:stopped"
    }

    private fun handleMsgUpstreamStatus(): String {
        Log.i(TAG, "WS command: msg_upstream_status")
        return if (RecorderState.isRunning.value) "ok:recording" else "ok:stop"
    }

    private fun handleMsgExit(): String {
        Log.i(TAG, "WS command: msg_exit")
        stopLocationReporting()
        stopWechatOverlay()
        controlWs?.stop()
        controlWs = null
        phoneControlServer?.stopServer()
        phoneControlServer = null
        doStopRecording()
        stopSelf()
        Process.killProcess(Process.myPid())
        return "ok:exiting"
    }

    private fun handleMsgInitConfig(jsonStr: String): String {
        Log.i(TAG, "WS command: msg_init_config")
        return try {
            val json = org.json.JSONObject(jsonStr)
            initLocationReportInterval = json.optLong("location_report_interval", 5000L)
            codec = json.optString("codec", "pcm")
            disconnectLocationEnabled = json.optBoolean("disconnect_location", true)
            disconnectLocationInterval = json.optLong("disconnect_location_interval", 5000L)
            // 连接目标固定来自用户输入框，忽略 config 中的 server_ip / server_control_port，
            // 不做重启或改址操作。
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().apply {
                putBoolean(KEY_DISCONNECT_LOCATION, disconnectLocationEnabled)
                putLong(KEY_DISCONNECT_LOCATION_INTERVAL, disconnectLocationInterval)
                apply()
            }
            Log.i(TAG, "Config initialized: codec=$codec location_interval=$initLocationReportInterval")
            "ok"
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse init config: ${e.message}")
            "error:invalid config"
        }
    }

    /** 控制连接状态变化：断连时按配置开启离线坐标采集，重连时停止（重连后由服务器拉取上传）。 */
    private fun onControlConnectionChanged(connected: Boolean) {
        if (connected) {
            offlineLocationManager?.stop()
        } else if (disconnectLocationEnabled) {
            Log.i(TAG, "Control disconnected -> start offline location collection (interval=${disconnectLocationInterval}ms)")
            offlineLocationManager?.start(disconnectLocationInterval)
        }
    }

    /** 服务器请求上传断连期间的离线坐标：读出本地数据并清空，返回 ok:<jsonarray>。 */
    private fun handleMsgUploadHistLoc(): String {
        Log.i(TAG, "WS command: msg_upload_hist_loc")
        val data = offlineLocationManager?.readAndClear() ?: "[]"
        return "ok:$data"
    }

    private fun handleMsgLocationReportStart(interval: Long, serverIp: String, serverPort: Int): String {
        Log.i(TAG, "WS command: msg_location_report_start interval=$interval serverIp=$serverIp serverPort=$serverPort")
        // 数据走合并后的唯一控制链路，serverIp/serverPort 不再用于建立连接。
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return """{"error":"location permission not granted"}"""
        }

        locationReportInterval = interval
        locationReportEnabled = true

        startLocationReporting()
        Log.i(TAG, "Location reporting enabled: interval=${interval}ms")
        return "ok:location reporting enabled, interval=${interval}ms"
    }

    private fun handleMsgLocationReportStop(): String {
        Log.i(TAG, "WS command: msg_location_report_stop")
        stopLocationReporting()
        Log.i(TAG, "Location reporting stop")
        return "ok:location reporting stop"
    }

    private fun handleMsgLocationReportStatus(): String {
        Log.i(TAG, "WS command: msg_location_report_status")
        return if (locationReportEnabled) "ok:location_report_start" else "ok:location_report_stop"
    }

    private fun startLocationReporting() {
        stopLocationReporting()
        locationReportEnabled = true

        registerGpsListener()

        locationReporterJob = reportScope.launch {
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            while (isActive && locationReportEnabled) {
                var loc = latestLocation.get()
                if (loc == null) {
                    val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
                    loc = try { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) } catch (_: SecurityException) { null }
                        ?: try { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) } catch (_: SecurityException) { null }
                        ?: try { lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) } catch (_: SecurityException) { null }
                    if (loc != null) {
                        latestLocation.set(loc)
                        Log.i(TAG, "Got cached location from ${loc.provider}: ${loc.latitude},${loc.longitude}")
                    }
                }
                if (loc != null) {
                    val time = sdf.format(Date(loc.time))
                    val json = """{"lat":${loc.latitude},"lon":${loc.longitude},"accuracy":${loc.accuracy},"time":"$time"}"""
                    controlWs?.sendLocation(json)
                    phoneControlServer?.sendLocation(json)
                    Log.i(TAG, "Location reported: $json")
                } else {
                    Log.w(TAG, "No location available to report")
                }
                delay(locationReportInterval)
            }
        }
    }

    /**
     * 注册 GPS 监听。仅在 reporter 连上服务器后调用 — 服务器宕机时 GPS 完全关闭。
     * 采样间隔使用 locationReportInterval（默认 5s），取代原来的 0L/0f（全速采样）。
     */
    private fun registerGpsListener() {
        if (locationListener != null) return  // 已注册
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                latestLocation.set(location)
                Log.i(TAG, "Location update from ${location.provider}: ${location.latitude},${location.longitude}")
            }
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {
                Log.i(TAG, "Provider enabled: $provider")
            }
            override fun onProviderDisabled(provider: String) {
                Log.w(TAG, "Provider disabled: $provider")
            }
        }
        locationListener = listener

        Log.i(TAG, "All providers: ${lm.allProviders}")
        for (p in lm.allProviders) {
            Log.i(TAG, "  Provider $p enabled: ${lm.isProviderEnabled(p)}")
        }

        mainHandler.post {
            for (provider in lm.allProviders) {
                try {
                    if (lm.isProviderEnabled(provider)) {
                        // 采样间隔 = locationReportInterval，取代原来的 0L（全速）。
                        // 0f = 不按距离过滤（仍按时间间隔触发）。
                        lm.requestLocationUpdates(provider, locationReportInterval, 0f, listener, Looper.getMainLooper())
                        Log.i(TAG, "Registered location listener on $provider (interval=${locationReportInterval}ms)")
                    } else {
                        Log.w(TAG, "Provider $provider is disabled, skipping")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to register on $provider: ${e.message}")
                }
            }
        }
    }

    /** 释放 GPS 监听。reporter 断开时调用，关闭 GPS 硬件省电。 */
    private fun unregisterGpsListener() {
        val listener = locationListener ?: return
        locationListener = null
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        mainHandler.post {
            try { lm.removeUpdates(listener) } catch (_: Exception) {}
        }
        Log.i(TAG, "GPS listener unregistered (reporter disconnected)")
    }

    private fun stopLocationReporting() {
        locationReportEnabled = false
        locationReporterJob?.cancel()
        locationReporterJob = null
        // 确保 GPS 被释放（即使 reporter 正在发送循环中也能兜底）。
        unregisterGpsListener()
    }

    private fun handleMsgDownstreamStart(serverIp: String, serverPort: Int): String {
        Log.i(TAG, "WS command: msg_downstream_start server=$serverIp:$serverPort")
        // 数据走合并后的唯一控制链路，serverIp/serverPort 不再用于建立连接。
        stopDownstream()
        downstreamClient = DownstreamClient(
            audioPlayback = downstreamAudioPlayback,
            codec = codec,
            onConnected = {
                // downstream 真正连上后，动态打开 upstream 的 AEC（双工模式）。
                // 用 setAecEnabled 而非重启录音，避免音频断流和 WebSocket 重连。
                Log.i(TAG, "Downstream connected -> enable AEC on upstream")
                audioCapture?.setAecEnabled(true)
            },
            onDisconnected = {
                // downstream 断开后，动态关闭 upstream 的 AEC（单工模式）。
                Log.i(TAG, "Downstream disconnected -> disable AEC on upstream")
                audioCapture?.setAecEnabled(false)
            }
        )
        downstreamClient?.start()

        return "ok:downstream start"
    }

    private fun handleMsgDownstreamStop(): String {
        Log.i(TAG, "WS command: msg_downstream_stop")
        // stopDownstream() -> DownstreamClient.stop() -> setConnected(false)
        //   -> onDisconnected() -> audioCapture.setAecEnabled(false)
        // 因此无需重启 upstream 即可关闭 AEC。
        stopDownstream()
        return "ok:downstream stop"
    }

    private fun handleMsgDownstreamStatus(): String {
        val connected = downstreamClient?.isConnected == true
        val playing = downstreamAudioPlayback.isPlaying
        Log.i(TAG, "WS command: msg_downstream_status connected=$connected playing=$playing")
        return if (connected) "ok:downstream_start" else "ok:downstream_stop"
    }

    /**
     * 微信拦截：启用后通过窗口覆盖模式阻断微信前台交互。
     * 需要悬浮窗权限（SYSTEM_ALERT_WINDOW）。
     */
    private fun handleMsgWechatBlock(): String {
        Log.i(TAG, "WS command: msg_wechat_block")
        if (!android.provider.Settings.canDrawOverlays(this)) {
            Log.w(TAG, "Overlay permission not granted (SYSTEM_ALERT_WINDOW)")
            return "error:overlay permission not granted, run: am start -n com.websocketpcm.recorder/.MainActivity -e request_wechat_perms 1"
        }
        WechatBlockControl.blocked = true
        saveWechatBlockState(true)
        startWechatOverlayService(WechatOverlayService.ACTION_START)
        return "ok:wechat blocked"
    }

    private fun handleMsgWechatUnblock(): String {
        Log.i(TAG, "WS command: msg_wechat_unblock")
        WechatBlockControl.blocked = false
        saveWechatBlockState(false)
        stopWechatOverlay()
        return "ok:wechat unblocked"
    }

    private fun handleMsgWechatStatus(): String {
        return if (WechatBlockControl.blocked) "ok:wechat_blocked" else "ok:wechat_unblocked"
    }

    /** 增/减录音音量（delta=+1/-1），持久化后应用到当前录音，返回新级别。 */
    private fun handleMsgVolumeChange(delta: Int): String {
        Log.i(TAG, "WS command: msg_volume_${if (delta > 0) "increase" else "decrease"}")
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val capture = audioCapture
        val level = if (capture != null) {
            capture.adjustVolume(delta)
        } else {
            // 录音未进行时，基于持久化级别调整，下次录音启动时生效
            val cur = prefs.getInt(KEY_RECORDING_VOLUME, AudioCapture.DEFAULT_VOLUME)
            (cur + delta).coerceIn(0, AudioCapture.MAX_VOLUME)
        }
        prefs.edit().putInt(KEY_RECORDING_VOLUME, level).apply()
        return "ok:volume=$level/${AudioCapture.MAX_VOLUME}"
    }

    private fun saveWechatBlockState(blocked: Boolean) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().apply {
            putBoolean(KEY_WECHAT_BLOCKED, blocked)
            apply()
        }
        Log.i(TAG, "WeChat block state saved: blocked=$blocked")
    }

    /** 在服务启动时恢复持久化的微信拦截状态（设备重启后自动生效）。 */
    private fun restoreWechatBlockState() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_WECHAT_BLOCKED, false)) return
        Log.i(TAG, "Restoring wechat block state from saved preferences")
        WechatBlockControl.blocked = true
        startWechatOverlayService(WechatOverlayService.ACTION_START)
    }

    /** 打开使用情况访问设置页面（授权一次永久有效，app 重启不撤销）。 */
    private fun openUsageStatsSettings() {
        try {
            val intent = Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            Log.i(TAG, "Usage access settings opened")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open usage access settings: ${e.message}")
        }
    }

    private fun startWechatOverlayService(action: String) {
        val intent = Intent(this, WechatOverlayService::class.java).apply { this.action = action }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            WechatBlockControl.blocked = false
            Log.e(TAG, "Failed to start WechatOverlayService: ${e.message}")
        }
    }

    private fun stopWechatOverlay() {
        try {
            val intent = Intent(this, WechatOverlayService::class.java).apply {
                action = WechatOverlayService.ACTION_STOP
            }
            startService(intent)
        } catch (e: Exception) {
            Log.w(TAG, "stopWechatOverlay failed: ${e.message}")
        }
    }

    private fun stopDownstream() {
        downstreamClient?.stop()
        downstreamClient = null
    }

    private fun ensureForeground() {
        if (!isForeground) {
            try {
                val notification = buildNotification("Idle")
                startForeground(NOTIFICATION_ID, notification)
                isForeground = true
            } catch (e: Exception) {
                Log.e(TAG, "startForeground failed: ${e.message}")
            }
        }
    }

    private fun doStartRecording(save: Boolean) {
        audioCapture?.stop()
        audioCapture = null

        ensureForeground()

        // Enable AEC if downstream playback is also active (duplex mode)
        val aecOn = downstreamClient?.isConnected == true
        if (aecOn) {
            Log.i(TAG, "Duplex mode: enabling AcousticEchoCanceler")
        } else {
            Log.i(TAG, "Single mode: AEC disabled")
        }

        audioCapture = AudioCapture(
            this, save,
            enableAEC = aecOn, codec = codec,
            sendAudio = { frame ->
                controlWs?.sendUpstream(frame)
                phoneControlServer?.sendUpstream(frame)
            },
            onStatus = { status ->
                try {
                    updateNotification(status)
                } catch (_: Exception) { }
                Log.i(TAG, "$status")
            }
        )
        val savedVolume = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_RECORDING_VOLUME, AudioCapture.DEFAULT_VOLUME)
        audioCapture?.setVolume(savedVolume)
        audioCapture?.start()
    }

    private fun doStopRecording() {
        audioCapture?.stop()
        audioCapture = null
    }

    private fun saveParams(ip: String, port: Int, save: Boolean) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().apply {
            putString(KEY_IP, ip)
            putInt(KEY_PORT, port)
            putInt(KEY_SERVER_CONTROL_PORT, port)
            putBoolean(KEY_SAVE, save)
            apply()
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "remote_client",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "Recording status"
            setShowBadge(false)
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = Intent(this, MsgHandleService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("remote_client")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_transparent)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
