package com.websocketpcm.control

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service that hosts the [ControlHub] (all servers) so they keep
 * running while the app is backgrounded.
 */
class ControlService : Service() {

    companion object {
        private const val CHANNEL_ID = "control_service"
        private const val NOTIF_ID = 1
    }

    private val binder = LocalBinder()
    private var hub: ControlHub? = null
    private var wakeLock: PowerManager.WakeLock? = null

    inner class LocalBinder : Binder() {
        fun getService(): ControlService = this@ControlService
        fun getHub(): ControlHub = hub!!
    }

    override fun onBind(intent: Intent): IBinder {
        if (hub == null) startHub()
        return binder
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundCompat()
        acquireWakeLock()
        if (hub == null) startHub()
    }

    private fun startHub() {
        val h = ControlHub(applicationContext)
        hub = h
        h.start()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Control Service", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun startForegroundCompat() {
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Running control servers")
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .build()
        val hasMic = ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        val type = if (hasMic) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, type)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "control:hub").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    override fun onDestroy() {
        hub?.stop()
        hub = null
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
