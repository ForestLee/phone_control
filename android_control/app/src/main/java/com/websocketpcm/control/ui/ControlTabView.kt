package com.websocketpcm.control.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.method.ScrollingMovementMethod
import android.util.TypedValue
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.websocketpcm.control.ControlHub
import com.websocketpcm.control.ControlService

class ControlTabView(
    context: Context,
    private val hub: ControlHub
) : LinearLayout(context) {

    private val phoneStatusView: TextView
    private val phoneSpinner: Spinner
    private val logView: TextView
    private val commandButtons = mutableListOf<Button>()
    private val toggles = mutableListOf<Pair<String, (Boolean) -> Unit>>()

    companion object {
        private const val MAX_CHARS = 60000
        private const val COLOR_ENABLED = "#1565C0"
        private const val COLOR_DISABLED = "#999999"
    }

    init {
        orientation = VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(10))

        // -- Status card --
        val statusCard = cardLayout()
        val statusRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        statusRow.addView(TextView(context).apply {
            text = "Phone"
            textSize = 13f
            setTextColor(Color.parseColor("#666666"))
        })
        phoneStatusView = TextView(context).apply {
            text = "\u25cf disconnected"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#999999"))
            setPadding(dp(8), 0, 0, 0)
        }
        statusRow.addView(phoneStatusView)
        statusRow.addView(TextView(context).apply {
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        })
        val exitBtn = styledButton("Exit", COLOR_ENABLED, "#FFFFFF")
        exitBtn.layoutParams = LayoutParams(dp(80), LayoutParams.WRAP_CONTENT)
        exitBtn.setOnClickListener {
            context.stopService(Intent(context, ControlService::class.java))
            (context as? Activity)?.finish()
            android.os.Process.killProcess(android.os.Process.myPid())
        }
        statusRow.addView(exitBtn)
        statusCard.addView(statusRow)
        addView(statusCard, margins(bottom = dp(8)))

        // -- Phone selector card --
        val selectCard = cardLayout()
        val selectRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        selectRow.addView(TextView(context).apply {
            text = "Select"
            textSize = 13f
            setTextColor(Color.parseColor("#666666"))
            setPadding(0, 0, dp(8), 0)
        })
        phoneSpinner = Spinner(context)
        selectRow.addView(phoneSpinner, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        val selectBtn = styledButton("Select", COLOR_ENABLED, "#FFFFFF")
        selectBtn.layoutParams = LayoutParams(dp(80), LayoutParams.WRAP_CONTENT)
        selectRow.addView(selectBtn)
        val addBtn = styledButton("User Add", COLOR_ENABLED, "#FFFFFF")
        addBtn.layoutParams = LayoutParams(dp(80), LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        }
        addBtn.setOnClickListener { showAddPhoneDialog() }
        selectRow.addView(addBtn)
        selectCard.addView(selectRow)
        addView(selectCard, margins(bottom = dp(10)))

        selectBtn.setOnClickListener {
            val phones = hub.configManager.phones()
            val idx = phoneSpinner.selectedItemPosition
            if (idx < 0 || idx >= phones.size) return@setOnClickListener
            hub.selectPhone(phones[idx].user)
            refreshFields()
        }

        // -- Command buttons --
        addView(buildToggleGroup("Upstream", "upstream", "start", "stop"))
        addView(buildToggleGroup("Downstream", "downstream", "start", "stop"))
        addView(buildToggleGroup("Location", "location_report", "start", "stop"))
        addView(buildToggleGroup("WeChat", "wechat", "block", "unblock"))
        addView(buildVolumeGroup())

        // -- Log --
        addView(TextView(context).apply {
            text = "Log"
            textSize = 12f
            setTextColor(Color.parseColor("#999999"))
            setPadding(dp(2), dp(10), 0, dp(4))
        })
        val scroll = ScrollView(context)
        val logBg = GradientDrawable().apply {
            cornerRadius = dp(6).toFloat()
            setColor(Color.parseColor("#1A1A2E"))
        }
        logView = TextView(context).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(Color.parseColor("#A5D6A7"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            movementMethod = ScrollingMovementMethod()
            background = logBg
        }
        scroll.addView(logView)
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
            bottomMargin = dp(4)
        })

        refreshFields()
        setPhoneConnected(hub.phoneConnected)
    }

    private fun cardLayout(): LinearLayout {
        val bg = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(Color.parseColor("#FFFFFF"))
            setStroke(1, Color.parseColor("#E0E0E0"))
        }
        return LinearLayout(context).apply {
            orientation = VERTICAL
            background = bg
        }
    }

    private fun styledButton(text: String, bgHex: String, fgHex: String): Button {
        val bg = GradientDrawable().apply {
            cornerRadius = dp(6).toFloat()
            setColor(Color.parseColor(bgHex))
        }
        return Button(context).apply {
            this.text = text
            textSize = 12f
            setTextColor(Color.parseColor(fgHex))
            background = bg
            val h = dp(6)
            setPadding(h, dp(4), h, dp(4))
            minHeight = 0
            minWidth = 0
            minimumHeight = 0
            minimumWidth = 0
        }
    }

    private fun buildToggleGroup(
        title: String, cmd: String, onLabel: String, offLabel: String
    ): LinearLayout {
        val card = cardLayout()
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(7), dp(12), dp(7))
        }
        row.addView(TextView(context).apply {
            text = title
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#333333"))
            layoutParams = LayoutParams(dp(80), LayoutParams.WRAP_CONTENT)
        })
        row.addView(TextView(context).apply {
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        })
        val b = styledButton(onLabel, COLOR_DISABLED, "#FFFFFF")
        b.isEnabled = false
        var isOn = false
        b.setOnClickListener {
            val action = if (isOn) offLabel else onLabel
            hub.runCommand("$cmd $action")
            isOn = !isOn
            b.text = if (isOn) offLabel else onLabel
        }
        commandButtons.add(b)
        toggles.add(cmd to { running: Boolean ->
            isOn = running
            b.text = if (isOn) offLabel else onLabel
        })
        row.addView(b, LayoutParams(dp(80), LayoutParams.WRAP_CONTENT))
        card.addView(row)
        return LinearLayout(context).apply {
            orientation = VERTICAL
            addView(card, margins(bottom = dp(6)))
        }
    }

    private fun buildVolumeGroup(): LinearLayout {
        val card = cardLayout()
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(7), dp(12), dp(7))
        }
        row.addView(TextView(context).apply {
            text = "Volume"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#333333"))
            layoutParams = LayoutParams(dp(80), LayoutParams.WRAP_CONTENT)
        })
        row.addView(TextView(context).apply {
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        })
        val down = styledButton("Volume -", COLOR_DISABLED, "#FFFFFF")
        down.isEnabled = false
        down.setOnClickListener { hub.runCommand("volume down") }
        commandButtons.add(down)
        row.addView(down, LayoutParams(dp(80), LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(6)
        })
        val up = styledButton("Volume +", COLOR_DISABLED, "#FFFFFF")
        up.isEnabled = false
        up.setOnClickListener { hub.runCommand("volume up") }
        commandButtons.add(up)
        row.addView(up, LayoutParams(dp(80), LayoutParams.WRAP_CONTENT))
        card.addView(row)
        return LinearLayout(context).apply {
            orientation = VERTICAL
            addView(card, margins(bottom = dp(6)))
        }
    }

    fun appendLog(text: String) {
        logView.append(text + "\n")
        val t = logView.text
        if (t.length > MAX_CHARS) {
            logView.text = t.subSequence(t.length - MAX_CHARS, t.length)
        }
        (logView.parent as? ScrollView)?.fullScroll(ScrollView.FOCUS_DOWN)
    }

    fun setPhoneConnected(connected: Boolean) {
        if (connected) {
            phoneStatusView.text = "\u25cf connected"
            phoneStatusView.setTextColor(Color.parseColor("#2E7D32"))
        } else {
            phoneStatusView.text = "\u25cf disconnected"
            phoneStatusView.setTextColor(Color.parseColor("#999999"))
            toggles.forEach { (_, setter) -> setter(false) }
        }
        commandButtons.forEach {
            it.isEnabled = connected
            (it.background as? GradientDrawable)?.setColor(
                Color.parseColor(if (connected) COLOR_ENABLED else COLOR_DISABLED)
            )
        }
    }

    fun updateToggleStatus(status: ControlHub.PhoneStatus) {
        val map = mapOf(
            "upstream" to status.upstreamRunning,
            "downstream" to status.downstreamRunning,
            "location_report" to status.locationRunning,
            "wechat" to status.wechatBlocked
        )
        toggles.forEach { (cmd, setter) ->
            map[cmd]?.let { setter(it) }
        }
    }

    private fun showAddPhoneDialog() {
        val userInput = EditText(context).apply {
            hint = "User"
            setSingleLine(true)
        }
        val nameInput = EditText(context).apply {
            hint = "Phone name"
            setSingleLine(true)
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val h = dp(16)
            setPadding(h, dp(8), h, 0)
            addView(userInput)
            addView(nameInput)
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle("Add Phone")
            .setView(container)
            .setPositiveButton("Add", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val user = userInput.text.toString().trim()
            val name = nameInput.text.toString().trim()
            if (user.isEmpty()) {
                Toast.makeText(context, "User required", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val error = hub.addPhone(user, name)
            if (error != null) {
                Toast.makeText(context, error, Toast.LENGTH_SHORT).show()
            } else {
                dialog.dismiss()
            }
        }
    }

    fun refreshFields() {
        refreshPhoneSpinner()
    }

    private fun refreshPhoneSpinner() {
        val phones = hub.configManager.phones()
        val names = phones.map { "${it.user} (${it.phoneName})" }
        phoneSpinner.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, names)
        val cur = hub.configManager.currentPhoneUser
        val idx = phones.indexOfFirst { it.user == cur }
        if (idx >= 0) phoneSpinner.setSelection(idx)
    }

    private fun margins(
        start: Int = 0, top: Int = 0, end: Int = 0, bottom: Int = 0
    ): LayoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
        marginStart = start
        topMargin = top
        marginEnd = end
        bottomMargin = bottom
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
