package com.websocketpcm.recorder

import android.util.Log

/**
 * 读取本进程 logcat 并逐行回调，用于把手机端日志转发到控制服务器。
 * 本地 logcat 不受影响（只是读取，不重定向）。
 *
 * 使用 `--pid` 只采集本进程日志（无需 READ_LOGS 权限），
 * `*:I` 过滤掉 Debug/Verbose 避免音频帧级别日志刷屏。
 */
class LogcatForwarder(private val onLine: (String) -> Unit) {

    companion object {
        private const val TAG = "LogcatForwarder"
    }

    private var process: Process? = null
    private var thread: Thread? = null
    @Volatile private var running = false

    fun start() {
        if (running) return
        running = true
        thread = Thread {
            var proc: Process? = null
            try {
                val pid = android.os.Process.myPid()
                proc = Runtime.getRuntime().exec(
                    arrayOf("logcat", "-v", "tag", "--pid=$pid", "*:I")
                )
                process = proc
                proc.inputStream.bufferedReader().use { reader ->
                    var line = reader.readLine()
                    while (running && line != null) {
                        if (line.isNotBlank()) onLine(line)
                        line = reader.readLine()
                    }
                }
            } catch (e: Exception) {
                if (running) Log.w(TAG, "logcat forwarder error: ${e.message}")
            } finally {
                try { proc?.destroy() } catch (_: Exception) {}
            }
        }.also { it.start() }
        Log.i(TAG, "Logcat forwarder started")
    }

    fun stop() {
        running = false
        try { process?.destroy() } catch (_: Exception) {}
        process = null
        thread = null
        Log.i(TAG, "Logcat forwarder stopped")
    }
}
