package com.websocketpcm.control

import android.content.Context
import android.util.Log
import org.json.JSONArray
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Orchestrator that mirrors control.py + the wrapped programs. It owns the
 * config, the merged single WebSocket server (control / upstream / location),
 * the phone-selection state machine, and dispatches commands to the phone.
 * Upstream playback and downstream recording logic (formerly UpstreamServer /
 * DownstreamServer) live here and share the single control link.
 */
class ControlHub(private val context: Context) {

    interface HubListener {
        fun onLog(tag: String, line: String)
        fun onPhoneStateChanged(connected: Boolean)
        fun onPhonesChanged()
        fun onPhoneStatus(status: PhoneStatus)
    }

    data class PhoneStatus(
        val upstreamRunning: Boolean,
        val downstreamRunning: Boolean,
        val locationRunning: Boolean,
        val wechatBlocked: Boolean
    )

    companion object {
        private const val TAG = "ControlHub"
        const val LOG_CONTROL = "control"
        const val LOG_UPSTREAM = "upstream"
        const val LOG_DOWNSTREAM = "downstream"
        const val LOG_LOCATION = "location"
        const val LOG_CLIENT = "client"
        private const val SEND_CHUNK = 4096
    }

    val configManager = ConfigManager(context)
    val phoneLink = ControlPhoneLink(this)
    private val listeners = CopyOnWriteArrayList<HubListener>()
    private val executor = Executors.newCachedThreadPool()

    var ownIp = "0.0.0.0"
        private set

    var phoneConnected = false
        private set

    private var controlPort = 9994
    private var controlServer: ControlServer? = null
    private var locationTracker: LocationTracker? = null
    private var codec = "pcm"

    // 合并链路的音频组件（原 UpstreamServer / DownstreamServer 逻辑迁移至此）。
    private var upstreamPlayer: AudioPlayer? = null
    private var upstreamOpusDecoder: OpusDecoder? = null
    private var downstreamRecorder: AudioRecorder? = null
    private var downstreamOpusEncoder: OpusEncoder? = null

    /** 最近日志回放缓冲：UI 绑定前产生的日志（如连接建立）不会丢失。 */
    private val logBuffer = java.util.ArrayDeque<Pair<String, String>>()
    private val MAX_LOG_BUFFER = 500

    fun addListener(l: HubListener) {
        // 先回放缓冲的日志，再开始接收新日志，保证 UI 打开时能看到连接前的历史。
        synchronized(logBuffer) {
            for ((tag, line) in logBuffer) l.onLog(tag, line)
        }
        listeners.add(l)
    }

    fun removeListener(l: HubListener) = listeners.remove(l)

    // -- lifecycle ---------------------------------------------------------

    fun start() {
        logControl("Version (build time): ${BuildConfig.BUILD_TIME}")
        configManager.load()
        configManager.onLog = { line -> logControl(line, "config") }
        ownIp = NetUtil.getLocalIpAddress()
        logControl("Own IP: $ownIp")

        controlPort = configManager.int("server_control_port", 9994)
        val locationRestPort = configManager.int("location_rest_port", 9996)
        codec = configManager.string("codec", "pcm")

        controlServer = ControlServer(controlPort, this, phoneLink).also { it.start() }
        locationTracker = LocationTracker(context, locationRestPort, this).also {
            it.reloadTrackFile()
            it.startRest()
        }
        logControl("All servers started")
    }

    fun stop() {
        controlServer?.stopServer(); controlServer = null
        locationTracker?.stopServer(); locationTracker = null
        stopDownstreamRecording()
        upstreamOpusDecoder?.stop(); upstreamOpusDecoder = null
        upstreamPlayer?.stop(); upstreamPlayer = null
        executor.shutdownNow()
        logControl("All servers stopped")
    }

    val restPort: Int get() = configManager.int("location_rest_port", 9996)

    // -- phone state machine (mirrors control.py phone_handler) ------------

    /** Returns an error string to send back, or null if the phone is accepted. */
    fun onPhoneInitRequest(reqUser: String, reqPhoneName: String): String? {
        if (configManager.phoneSelectState == ConfigManager.STATE_UNSELECT) {
            configManager.registerAndSelect(reqUser, reqPhoneName)
            notifyPhonesChanged()
            locationTracker?.reloadTrackFile()
        } else {
            if (reqUser != configManager.currentPhoneUser) {
                return "error:user mismatch, expected " +
                        "${configManager.currentPhoneUser}(${configManager.currentPhoneName}), " +
                        "got $reqUser($reqPhoneName)"
            }
        }
        return null
    }

    fun onPhoneConnected() {
        // 记录连接手机的运行时 IP（链路方向无关），供轨迹文件标记来源。
        locationTracker?.phoneIp =
            phoneLink.phoneConn?.remoteSocketAddress?.address?.hostAddress ?: "unknown"
        setPhoneConnected(true)
        executor.execute {
            val status = queryPhoneStatus()
            if (status != null) {
                listeners.forEach { it.onPhoneStatus(status) }
            }
            requestOfflineLocations()
        }
    }

    /** Ask the phone to upload locations it collected while disconnected, then merge into the track. */
    private fun requestOfflineLocations() {
        val resp = phoneLink.sendCommand("msg_upload_hist_loc")
        if (!resp.startsWith("ok:")) {
            logControl("Offline location upload: $resp")
            return
        }
        val payload = resp.removePrefix("ok:").trim()
        if (payload.isEmpty() || payload == "[]") {
            logControl("No offline locations to merge")
            return
        }
        try {
            val arr = JSONArray(payload)
            locationTracker?.mergeOfflinePoints(arr)
        } catch (e: Exception) {
            logControl("Failed to parse offline locations: ${e.message}")
        }
    }

    fun onPhoneDisconnected() {
        // 手机断开：停止下行录音（避免麦克风空转），清空上行播放缓冲（避免播旧音频）。
        stopDownstreamRecording()
        upstreamPlayer?.clearQueue()
        setPhoneConnected(false)
        // 断开后不再由 control 主动拨入手机，完全依赖手机主动连入。
    }

    private fun setPhoneConnected(connected: Boolean) {
        if (phoneConnected == connected) return
        phoneConnected = connected
        logControl("State: ${if (connected) "phone_connected" else "phone_disconnected"}")
        listeners.forEach { it.onPhoneStateChanged(connected) }
    }

    fun configForPhone(): String = configManager.configForPhone(ownIp).toString()

    private fun queryPhoneStatus(): PhoneStatus? {
        val upstream = phoneLink.sendCommand("msg_upstream_status")
        val downstream = phoneLink.sendCommand("msg_downstream_status")
        val location = phoneLink.sendCommand("msg_location_report_status")
        val wechat = phoneLink.sendCommand("msg_wechat_status")
        val status = PhoneStatus(
            upstreamRunning = upstream.contains("recording"),
            downstreamRunning = downstream.contains("downstream_start"),
            locationRunning = location.contains("location_report_start"),
            wechatBlocked = wechat.contains("wechat_blocked")
        )
        logControl(
            "Phone status: upstream=${if (status.upstreamRunning) "running" else "stop"}, " +
                    "downstream=${if (status.downstreamRunning) "running" else "stop"}, " +
                    "location=${if (status.locationRunning) "running" else "stop"}, " +
                    "wechat=${if (status.wechatBlocked) "blocked" else "unblocked"}"
        )
        return status
    }

    // -- merged data-plane (formerly UpstreamServer / DownstreamServer) ----

    /** 收到一帧手机上行音频（msg_type_upstream payload），解码后播放。 */
    fun onUpstream(data: ByteArray) {
        val player = upstreamPlayer ?: run {
            val p = AudioPlayer(onLog = { line -> logUpstream(line, "audio player") })
            p.start()
            upstreamPlayer = p
            p
        }
        val decoder = if (codec == "opus") {
            upstreamOpusDecoder ?: run {
                val d = OpusDecoder().also { it.start() }
                upstreamOpusDecoder = d
                d
            }
        } else null
        if (decoder != null) {
            val pcm = decoder.decode(data) ?: return
            player.write(pcm)
        } else {
            player.write(data)
        }
    }

    /** 收到一帧坐标上报（msg_type_location_report payload）。 */
    fun onLocationReport(json: String) {
        locationTracker?.trackLocation(json)
    }

    /** 启动下行录音并把帧经 [ControlPhoneLink.sendDownstream] 发给手机。 */
    private fun startDownstreamRecording() {
        stopDownstreamRecording()
        logDownstream("Starting downstream: codec=$codec, 16kHz S16_LE mono, chunk=$SEND_CHUNK bytes")
        if (codec == "opus") {
            downstreamOpusEncoder = OpusEncoder().also { it.start() }
            logDownstream("Opus encoder started for downstream")
        }
        val encoder = downstreamOpusEncoder
        val rec = AudioRecorder(
            frameSize = SEND_CHUNK,
            onFrame = { frame ->
                try {
                    if (encoder != null) {
                        for (opusFrame in encoder.feed(frame)) {
                            phoneLink.sendDownstream(opusFrame)
                        }
                    } else {
                        phoneLink.sendDownstream(frame)
                    }
                } catch (e: Exception) {
                    logDownstream("send failed: ${e.message}")
                }
            },
            onLog = { line -> logDownstream(line, "audio recorder") }
        )
        if (rec.start()) {
            downstreamRecorder = rec
        } else {
            logDownstream("Failed to start mic recording")
        }
    }

    private fun stopDownstreamRecording() {
        downstreamRecorder?.stop()
        downstreamRecorder = null
        downstreamOpusEncoder?.stop()
        downstreamOpusEncoder = null
    }

    // -- phone selection from UI -------------------------------------------

    /** 添加新手机到配置（保存并重新加载），成功后刷新手机列表。返回错误信息或 null。 */
    fun addPhone(user: String, phoneName: String): String? {
        val error = configManager.addPhone(user, phoneName)
        if (error == null) {
            notifyPhonesChanged()
        } else {
            logControl(error)
        }
        return error
    }

    fun selectPhone(user: String) {
        val prevUser = configManager.currentPhoneUser
        val prevName = configManager.currentPhoneName
        if (!configManager.selectPhone(user)) {
            logControl("User '$user' not found in config")
            return
        }
        notifyPhonesChanged()
        locationTracker?.reloadTrackFile()
        val phone = configManager.phones().firstOrNull { it.user == user }
        if (user != prevUser || phone?.phoneName != prevName) {
            logControl("Disconnecting current phone; waiting for reconnect")
            phoneLink.disconnectPhone()
        }
    }

    // -- command dispatch (mirrors control.py do_*) ------------------------

    /** Run a command line like "upstream start" on a worker thread; response is logged. */
    fun runCommand(cmdLine: String) {
        executor.execute {
            val resp = executeCommand(cmdLine)
            logControl("> $cmdLine\n$resp")
        }
    }

    private fun executeCommand(cmdLine: String): String {
        val parts = cmdLine.trim().split(Regex("\\s+"))
        if (parts.isEmpty() || parts[0].isEmpty()) return ""
        val cmd = parts[0]
        val args = parts.drop(1)
        val link = phoneLink
        return when (cmd) {
            "upstream" -> when (args.getOrNull(0)) {
                "start" -> link.sendCommand("msg_upstream_start")
                "stop" -> link.sendCommand("msg_upstream_stop")
                "status" -> link.sendCommand("msg_upstream_status")
                else -> "Usage: upstream start|stop|status"
            }
            "downstream" -> when (args.getOrNull(0)) {
                "start" -> {
                    val resp = link.sendCommand("msg_downstream_start")
                    startDownstreamRecording()
                    resp
                }
                "stop" -> {
                    val resp = link.sendCommand("msg_downstream_stop")
                    stopDownstreamRecording()
                    resp
                }
                "status" -> link.sendCommand("msg_downstream_status")
                else -> "Usage: downstream start|stop|status"
            }
            "location_report" -> when (args.getOrNull(0)) {
                "start" -> link.sendCommand(
                    "msg_location_report_start:${configManager.int("location_report_interval", 5000)}"
                )
                "stop" -> link.sendCommand("msg_location_report_stop")
                "status" -> link.sendCommand("msg_location_report_status")
                else -> "Usage: location_report start|stop|status"
            }
            "wechat" -> when (args.getOrNull(0)) {
                "block" -> link.sendCommand("msg_wechat_block")
                "unblock" -> link.sendCommand("msg_wechat_unblock")
                "status" -> link.sendCommand("msg_wechat_status")
                else -> "Usage: wechat block|unblock|status"
            }
            "app" -> when (args.getOrNull(0)) {
                "exit" -> link.sendCommand("msg_exit")
                else -> "Usage: app exit"
            }
            "volume" -> when (args.getOrNull(0)) {
                "up", "increase" -> link.sendCommand("msg_volume_increase")
                "down", "decrease" -> link.sendCommand("msg_volume_decrease")
                else -> "Usage: volume up|down"
            }
            "help" -> "Commands: upstream/downstream/location_report start|stop|status, wechat block|unblock|status, volume up|down, app exit"
            else -> "Unknown command: $cmd"
        }
    }

    // -- logging dispatch --------------------------------------------------

    fun logControl(line: String, moduleTag: String? = null) = dispatch(LOG_CONTROL, line, moduleTag)
    fun logUpstream(line: String, moduleTag: String? = null) = dispatch(LOG_UPSTREAM, line, moduleTag)
    fun logDownstream(line: String, moduleTag: String? = null) = dispatch(LOG_DOWNSTREAM, line, moduleTag)
    fun logLocation(line: String, moduleTag: String? = null) = dispatch(LOG_LOCATION, line, moduleTag)
    fun logClient(line: String) = dispatch(LOG_CLIENT, line)

    private fun dispatch(tag: String, line: String, moduleTag: String? = null) {
        val prefix = moduleTag ?: tag
        val prefixed = "[$prefix] $line"
        Log.i(TAG, prefixed)
        synchronized(logBuffer) {
            logBuffer.addLast(Pair(tag, prefixed))
            while (logBuffer.size > MAX_LOG_BUFFER) logBuffer.removeFirst()
        }
        listeners.forEach { it.onLog(tag, prefixed) }
    }

    private fun notifyPhonesChanged() {
        listeners.forEach { it.onPhonesChanged() }
    }
}
