package com.websocketpcm.control

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Loads / persists phone.json (same schema as the Python server config) and
 * manages the phone-selection state machine that mirrors control.py:
 *   status_phone_unselect  -> no phone chosen (currentPhoneUser/Name empty)
 *   status_phone_selected  -> a phone is chosen; only it may connect
 */
class ConfigManager(private val context: Context) {

    data class Phone(val user: String, val phoneName: String)

    companion object {
        private const val TAG = "ConfigManager"
        const val STATE_UNSELECT = "status_phone_unselect"
        const val STATE_SELECTED = "status_phone_selected"
        private const val CONFIG_FILENAME = "phone.json"
    }

    /** Callback for app-level log display (caller prefixes the [config] tag). */
    var onLog: ((String) -> Unit)? = null

    val config: JSONObject = JSONObject()

    var currentPhoneUser = ""
        private set
    var currentPhoneName = ""
        private set
    var phoneSelectState = STATE_UNSELECT
        private set

    private val file: File get() = File(context.filesDir, CONFIG_FILENAME)

    private fun log(msg: String) {
        Log.i(TAG, msg)
        onLog?.invoke(msg)
    }

    private fun logWarn(msg: String) {
        Log.w(TAG, msg)
        onLog?.invoke(msg)
    }

    /** Load config from disk, falling back to bundled assets, then built-in defaults. */
    fun load() {
        // On first launch, copy the bundled asset into filesDir so it persists.
        if (!file.exists()) {
            try {
                context.assets.open(CONFIG_FILENAME).use { src ->
                    file.writeBytes(src.readBytes())
                }
                log("Copied bundled phone.json to filesDir: $context.filesDir:$CONFIG_FILENAME")
            } catch (e: Exception) {
                log("No bundled phone.json in assets, using defaults")
            }
        }
        val loaded = try {
            if (file.exists()) JSONObject(file.readText()) else null
        } catch (e: Exception) {
            logWarn("Failed to read config: ${e.message}")
            null
        }
        val src = loaded ?: defaultConfig()
        // Merge into `config` so callers holding the reference stay valid.
        val keys = src.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            config.put(k, src.get(k))
        }
        // The control app always uses PCM (no Opus codec on this side).
        // config.put("codec", "pcm")
        if (!config.has("phones")) config.put("phones", JSONArray())
        log("Config loaded: $config")
    }

    fun save() {
        try {
            file.writeText(config.toString(2))
        } catch (e: Exception) {
            logWarn("Failed to save config: ${e.message}")
        }
    }

    private fun defaultConfig(): JSONObject = JSONObject().apply {
        put("phones", JSONArray())
        put("map_history_data_file", "phone_map.json")
        put("server_ip", "0.0.0.0")
        put("server_control_port", 9994)
        put("location_rest_port", 9996)
        put("location_report_interval", 5000)
        put("disconnect_location", true)
        put("disconnect_location_interval", 5000)
        put("codec", "pcm")
    }

    fun phones(): List<Phone> {
        val arr = config.optJSONArray("phones") ?: return emptyList()
        val out = mutableListOf<Phone>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(Phone(o.optString("user", ""), o.optString("phone_name", "")))
        }
        return out
    }

    /** 添加新手机：写入 phones 数组，保存到文件并重新加载。user 为空或重复返回错误信息，成功返回 null。 */
    fun addPhone(user: String, phoneName: String): String? {
        val trimmedUser = user.trim()
        val trimmedName = phoneName.trim()
        if (trimmedUser.isEmpty()) return "user required"
        val arr = config.optJSONArray("phones") ?: JSONArray().also { config.put("phones", it) }
        val exists = (0 until arr.length()).any {
            arr.optJSONObject(it)?.optString("user").equals(trimmedUser, ignoreCase = true) == true
        }
        if (exists) return "user '$trimmedUser' already exists"
        arr.put(JSONObject().apply { put("user", trimmedUser); put("phone_name", trimmedName) })
        save()
        load()
        log("Phone added: user=$trimmedUser phone_name=$trimmedName")
        return null
    }

    /** Select a phone by user from the config list. Returns true if found. */
    fun selectPhone(user: String): Boolean {
        val phone = phones().firstOrNull { it.user == user } ?: return false
        applySelection(phone.user, phone.phoneName)
        return true
    }

    /** In unselected state: register the phone if new, then select it. */
    fun registerAndSelect(user: String, phoneName: String) {
        val arr = config.optJSONArray("phones") ?: JSONArray().also { config.put("phones", it) }
        val exists = (0 until arr.length()).any {
            arr.optJSONObject(it)?.optString("user") == user
        }
        if (!exists) {
            arr.put(JSONObject().apply { put("user", user); put("phone_name", phoneName) })
            log("New phone registered: user=$user phone_name=$phoneName")
        }
        applySelection(user, phoneName)
    }

    private fun applySelection(user: String, phoneName: String) {
        currentPhoneUser = user
        currentPhoneName = phoneName
        phoneSelectState = STATE_SELECTED
        config.put("map_history_data_file", "${user}_map.json")
        save()
        log("Phone selected: user=$user phone_name=$phoneName")
    }

    /** Config JSON to send to the phone, with server_ip forced to our own IP. */
    fun configForPhone(ownIp: String): JSONObject {
        val copy = JSONObject(config.toString())
        copy.put("server_ip", ownIp)
        return copy
    }

    fun int(key: String, default: Int): Int = config.optInt(key, default)
    fun string(key: String, default: String): String = config.optString(key, default)
    fun boolean(key: String, default: Boolean): Boolean = config.optBoolean(key, default)
}
