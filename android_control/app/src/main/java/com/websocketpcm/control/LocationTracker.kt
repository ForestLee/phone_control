package com.websocketpcm.control

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 坐标轨迹管理（mirrors location.py 的数据部分）：合并链路下手机通过
 * msg_type_location_report 文本帧上报坐标（[trackLocation]），持久化轨迹；
 * 内嵌 NanoHTTPD REST 服务器暴露 /api/latest、/api/track、/api/config 并托管
 * 打包的 map.html + leaflet 静态资源，地图 tab 无需 CDN。
 */
class LocationTracker(
    private val context: Context,
    private val restPort: Int,
    private val hub: ControlHub
) {

    private val tracksDir = File(context.filesDir, "tracks")
    private var trackFile: File? = null
    private val trackPoints = JSONArray()
    private var latest: JSONObject? = null
    var phoneIp = "unknown"
        internal set
    private var restServer: RestServer? = null

    init {
        tracksDir.mkdirs()
    }

    /** (Re)load the track file implied by the current map_history_data_file. */
    fun reloadTrackFile() {
        synchronized(trackPoints) {
            val name = hub.configManager.config.optString("map_history_data_file", "phone_map.json")
            val f = File(tracksDir, name)
            trackFile = f
            trackPoints.length().let { len -> for (i in 0 until len) trackPoints.remove(len - 1 - i) }
            latest = null
            if (f.exists()) {
                try {
                    val arr = JSONArray(f.readText())
                    for (i in 0 until arr.length()) trackPoints.put(arr.get(i))
                    if (trackPoints.length() > 0) {
                        latest = trackPoints.optJSONObject(trackPoints.length() - 1)
                    }
                } catch (e: Exception) {
                    hub.logLocation("Failed to load track: ${e.message}")
                }
            }
            hub.logLocation("Track file: ${f.name} (${trackPoints.length()} points)")
        }
    }

    /** Merge offline (disconnect-period) points uploaded by the phone into the track, sorted by time. */
    fun mergeOfflinePoints(points: JSONArray) {
        if (points.length() == 0) return
        synchronized(trackPoints) {
            for (i in 0 until points.length()) trackPoints.put(points.get(i))
            sortByTimeLocked()
            if (trackPoints.length() > 0) {
                latest = trackPoints.optJSONObject(trackPoints.length() - 1)
            }
            saveTrack()
            hub.logLocation("Merged ${points.length()} offline points (total: ${trackPoints.length()})")
        }
    }

    /** Sort trackPoints in place by the ISO "time" string. Caller must hold the trackPoints lock. */
    private fun sortByTimeLocked() {
        val list = mutableListOf<JSONObject>()
        for (i in 0 until trackPoints.length()) {
            trackPoints.optJSONObject(i)?.let { list.add(it) }
        }
        list.sortBy { it.optString("time", "") }
        val len = trackPoints.length()
        for (i in 0 until len) trackPoints.remove(len - 1 - i)
        list.forEach { trackPoints.put(it) }
    }

    /** 收到一帧坐标上报（msg_type_location_report payload）。 */
    fun trackLocation(message: String) {
        try {
            val loc = JSONObject(message)
            if (!loc.has("lat") || !loc.has("lon")) {
                hub.logLocation("Invalid location data: ${message.take(100)}")
                return
            }
            synchronized(trackPoints) {
                latest = loc
                trackPoints.put(loc)
                saveTrack()
            }
            hub.logLocation(
                "Location: lat=%.6f lon=%.6f acc=%.1fm (total: %d)".format(
                    loc.optDouble("lat"), loc.optDouble("lon"),
                    loc.optDouble("accuracy", 0.0), trackPoints.length()
                )
            )
        } catch (e: Exception) {
            hub.logLocation("Invalid JSON: ${message.take(100)}")
        }
    }

    fun startRest() {
        if (restServer != null) return
        val s = RestServer(restPort)
        try {
            s.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            restServer = s
            hub.logLocation("REST API on http://127.0.0.1:$restPort")
        } catch (e: Exception) {
            hub.logLocation("REST start failed: ${e.message}")
        }
    }

    fun stopRest() {
        try {
            restServer?.stop()
        } catch (_: Exception) {
        }
        restServer = null
    }

    fun stopServer() {
        stopRest()
    }

    private fun saveTrack() {
        val f = trackFile ?: return
        try {
            f.writeText(trackPoints.toString())
        } catch (e: Exception) {
            hub.logLocation("Failed to save track: ${e.message}")
        }
    }

    // -- REST server -------------------------------------------------------

    private inner class RestServer(port: Int) : NanoHTTPD(port) {
        override fun serve(session: IHTTPSession): Response {
            val uri = session.uri ?: "/"
            return when {
                uri == "/api/latest" -> json(latest?.toString() ?: "null")
                uri == "/api/track" -> json(trackPoints.toString())
                uri == "/api/config" -> json(
                    JSONObject().apply {
                        put("phone_ip", phoneIp)
                        put("track_count", trackPoints.length())
                    }.toString()
                )
                uri == "/" || uri == "/map.html" -> asset("map.html", "text/html")
                uri.startsWith("/leaflet/") -> asset(
                    uri.removePrefix("/"), mimeFor(uri)
                )
                else -> newFixedLengthResponse(
                    Response.Status.NOT_FOUND, "text/plain", "Not found: $uri"
                )
            }
        }

        private fun json(body: String): Response =
            newFixedLengthResponse(Response.Status.OK, "application/json", body).apply {
                addHeader("Access-Control-Allow-Origin", "*")
            }

        private fun asset(path: String, mime: String): Response {
            return try {
                val bytes = context.assets.open(path).use { it.readBytes() }
                newFixedLengthResponse(Response.Status.OK, mime, bytes.inputStream(), bytes.size.toLong())
            } catch (e: Exception) {
                newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found: $path")
            }
        }

        private fun mimeFor(uri: String): String = when {
            uri.endsWith(".js") -> "application/javascript"
            uri.endsWith(".css") -> "text/css"
            uri.endsWith(".png") -> "image/png"
            uri.endsWith(".html") -> "text/html"
            else -> "application/octet-stream"
        }
    }
}
