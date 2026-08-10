package com.websocketpcm.control

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.websocketpcm.control.ui.ControlTabView
import com.websocketpcm.control.ui.MapTabView

/**
 * Hosts the tabbed UI (Control / Map) and
 * binds to [ControlService] which runs the [ControlHub].
 */
class MainActivity : AppCompatActivity(), ControlHub.HubListener {

    companion object {
        private const val REQ_PERMISSIONS = 1001
    }

    private var hub: ControlHub? = null
    private var bound = false

    private lateinit var contentContainer: FrameLayout
    private lateinit var tabBar: LinearLayout
    private val tabButtons = mutableListOf<Button>()
    private val tabViews = mutableListOf<android.view.View>()

    private lateinit var controlTab: ControlTabView
    private var mapTab: MapTabView? = null

    /** controlTab 创建前到达的日志暂存，buildTabs 完成后统一追加，避免早期日志丢失。 */
    private val pendingLogs = java.util.ArrayDeque<String>()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            val binder = service as ControlService.LocalBinder
            hub = binder.getHub()
            bound = true
            hub?.addListener(this@MainActivity)
            buildTabs()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            hub?.removeListener(this@MainActivity)
            hub = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestPermissions()
        buildRoot()
        startService(Intent(this, ControlService::class.java))
        bindService(Intent(this, ControlService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    private fun requestPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) needed.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_PERMISSIONS)
        }
    }

    private fun buildRoot() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#1A1A2E"))
            val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        contentContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#F5F5F5"))
        }
        root.addView(tabBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(contentContainer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun buildTabs() {
        val h = hub ?: return

        controlTab = ControlTabView(this, h)
        mapTab = MapTabView(this, h.restPort)

        val titles = listOf("Control", "Map")
        tabViews.clear(); tabButtons.clear()
        tabViews.addAll(listOf(controlTab, mapTab!!))

        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
        titles.forEachIndexed { i, title ->
            val b = Button(this).apply {
                text = title
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setBackgroundColor(Color.TRANSPARENT)
                val hpad = dp(16)
                setPadding(hpad, dp(8), hpad, dp(8))
                minHeight = 0
                minimumHeight = 0
                stateListAnimator = null
            }
            b.setOnClickListener { showTab(i) }
            tabButtons.add(b)
            tabBar.addView(b)
        }
        tabViews.forEach { v ->
            contentContainer.addView(v, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            v.visibility = android.view.View.GONE
        }
        showTab(0)
        controlTab.setPhoneConnected(h.phoneConnected)
        controlTab.refreshFields()
        // 补发 controlTab 创建前缓冲的日志（含连接建立前的历史）。
        while (pendingLogs.isNotEmpty()) {
            controlTab.appendLog(pendingLogs.removeFirst())
        }
    }

    private fun showTab(index: Int) {
        tabViews.forEachIndexed { i, v ->
            v.visibility = if (i == index) android.view.View.VISIBLE else android.view.View.GONE
        }
        tabButtons.forEachIndexed { i, b ->
            b.setTextColor(if (i == index) Color.parseColor("#00BCD4") else Color.parseColor("#888888"))
        }
    }

    // -- HubListener -------------------------------------------------------

    override fun onLog(tag: String, line: String) {
        runOnUiThread {
            if (::controlTab.isInitialized) controlTab.appendLog(line) else pendingLogs.addLast(line)
        }
    }

    override fun onPhoneStateChanged(connected: Boolean) {
        runOnUiThread { if (::controlTab.isInitialized) controlTab.setPhoneConnected(connected) }
    }

    override fun onPhonesChanged() {
        runOnUiThread { if (::controlTab.isInitialized) controlTab.refreshFields() }
    }

    override fun onPhoneStatus(status: ControlHub.PhoneStatus) {
        runOnUiThread { if (::controlTab.isInitialized) controlTab.updateToggleStatus(status) }
    }

    override fun onDestroy() {
        if (bound) {
            hub?.removeListener(this)
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }
}
