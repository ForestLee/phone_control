package com.websocketpcm.recorder

import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 手机与控制服务器断连期间的离线坐标采集与本地存储。
 * - 采集：通过 LocationManager 按固定间隔获取 GPS 坐标，追加到本地 JSONL 文件。
 * - 存储：每行一个 JSON 点（JSONL），追加 O(1)，崩溃安全。
 * - 上传：readAndClear() 读出全部点（JSONArray 字符串）并清空本地文件。
 *
 * 坐标点格式与实时上报一致：{"lat":..,"lon":..,"accuracy":..,"time":"<ISO UTC>"}
 */
class OfflineLocationManager(private val context: Context) {

    companion object {
        private const val TAG = "OfflineLocationMgr"
        private const val FILE_NAME = "offline_locations.jsonl"
    }

    private val file: File get() = File(context.filesDir, FILE_NAME)
    private var locationListener: LocationListener? = null
    @Volatile private var collecting = false

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    /** 开始离线采集。需要定位权限；无权限或已在采集则忽略。 */
    fun start(intervalMs: Long) {
        if (collecting) return
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Location permission not granted, cannot collect offline locations")
            return
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        // 只注册单个 provider：gps/network 同时注册会导致每个间隔产生重复坐标点
        val provider = pickProvider(lm)
        if (provider == null) {
            Log.w(TAG, "No location provider available for offline collection")
            return
        }
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) = appendPoint(location)
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        try {
            lm.requestLocationUpdates(provider, intervalMs, 0f, listener, Looper.getMainLooper())
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register offline listener on $provider: ${e.message}")
            return
        }
        locationListener = listener
        collecting = true
        Log.i(TAG, "Offline location collection started on $provider (interval=${intervalMs}ms, pending=${pendingCount()})")
    }

    private fun pickProvider(lm: LocationManager): String? {
        val enabled = lm.allProviders.filter { lm.isProviderEnabled(it) }
        return when {
            LocationManager.GPS_PROVIDER in enabled -> LocationManager.GPS_PROVIDER
            LocationManager.NETWORK_PROVIDER in enabled -> LocationManager.NETWORK_PROVIDER
            else -> enabled.firstOrNull { it != LocationManager.PASSIVE_PROVIDER } ?: enabled.firstOrNull()
        }
    }

    /** 停止离线采集（不影响已保存的数据）。 */
    fun stop() {
        val listener = locationListener ?: return
        locationListener = null
        collecting = false
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try { lm.removeUpdates(listener) } catch (_: Exception) {}
        Log.i(TAG, "Offline location collection stopped (pending=${pendingCount()})")
    }

    /** 读出全部离线坐标（JSONArray 字符串）并清空本地文件。无数据返回 "[]"。 */
    fun readAndClear(): String {
        val f = file
        if (!f.exists()) return "[]"
        return try {
            val arr = JSONArray()
            f.readLines().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    try { arr.put(JSONObject(trimmed)) } catch (_: Exception) {}
                }
            }
            f.delete()
            Log.i(TAG, "Read and cleared ${arr.length()} offline points")
            arr.toString()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read offline locations: ${e.message}")
            "[]"
        }
    }

    private fun pendingCount(): Int {
        val f = file
        if (!f.exists()) return 0
        return try { f.readLines().count { it.isNotBlank() } } catch (_: Exception) { 0 }
    }

    private fun appendPoint(location: Location) {
        try {
            val time = timeFormat.format(Date(location.time))
            val point = JSONObject().apply {
                put("lat", location.latitude)
                put("lon", location.longitude)
                put("accuracy", location.accuracy.toDouble())
                put("time", time)
            }
            file.appendText(point.toString() + "\n")
            Log.i(TAG, "Offline point saved: ${location.latitude},${location.longitude}")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save offline point: ${e.message}")
        }
    }
}
