package com.websocketpcm.recorder

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.coroutineContext

/**
 * 录音核心：采集麦克风 PCM 数据并通过 [sendAudio] 回调送出。
 * 不再自持 WebSocket 连接 — 数据走合并后的唯一控制链路
 * （MsgHandleService 将帧经 WsControlClient.sendUpstream 发送）。
 * 自动检测 USB 麦克风，优先使用；无 USB 设备时使用默认 MIC。
 */
class AudioCapture(
    private val context: Context,
    private val saveToFile: Boolean,
    private val enableAEC: Boolean = false,
    private val codec: String = "pcm",
    /** 每帧音频字节送出（上游），由上层转发到控制链路。 */
    private val sendAudio: (ByteArray) -> Unit,
    private val onStatus: (String) -> Unit = {}
) {
    companion object {
        private const val TAG = "AudioCapture"
        private const val SAMPLE_RATE = 16000
        private const val CHUNK_SIZE = 4096
        // 录音软件音量：0..MAX_VOLUME，DEFAULT_VOLUME 为 unity 增益(1.0)，0 静音，MAX_VOLUME 为 2x。
        const val MAX_VOLUME = 10
        const val DEFAULT_VOLUME = 5
        private const val SAVE_FILENAME = "websocket_recorder.pcm"
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null

    // ---- 回声消除（AEC）运行时状态 ----
    @Volatile private var aec: AcousticEchoCanceler? = null
    @Volatile private var audioSessionId: Int = 0
    @Volatile private var aecSupported: Boolean = false
    @Volatile private var aecDesired: Boolean = enableAEC
    @Volatile private var active: Boolean = false
    private val aecLock = Any()

    // ---- 录音软件音量 ----
    @Volatile private var volumeLevel: Int = DEFAULT_VOLUME

    /** 恢复持久化的音量级别（录音重建后调用）。 */
    fun setVolume(level: Int) {
        volumeLevel = level.coerceIn(0, MAX_VOLUME)
    }

    /** 增减录音音量，返回调整后的级别（0..MAX_VOLUME）。 */
    fun adjustVolume(delta: Int): Int {
        volumeLevel = (volumeLevel + delta).coerceIn(0, MAX_VOLUME)
        Log.i(TAG, "Recording volume -> $volumeLevel/$MAX_VOLUME")
        return volumeLevel
    }

    fun start() {
        stop()
        RecorderState.updateIsRunning(true)
        RecorderState.updateFrameCount(0L)
        RecorderState.updateStatus("Starting...")
        onStatus("Starting...")
        Log.i(TAG, "Start: save=$saveToFile codec=$codec")

        job = scope.launch {
            try {
                recordLoop()
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Record error: ${e.message}")
                onStatus("Error: ${e.message}")
                RecorderState.updateStatus("Error: ${e.message}")
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        RecorderState.updateIsRunning(false)
        RecorderState.updateStatus("Stopped")
        onStatus("Stopped")
        Log.i(TAG, "Stopped")
    }

    fun destroy() {
        stop()
        scope.cancel()
    }

    /**
     * 运行时切换回声消除开关，无需重启录音（无音频断流）。
     * 由 downstream 启动/停止触发：
     *   downstream 启动 -> true（双工模式，消除扬声器回声）
     *   downstream 停止 -> false（单工模式）
     */
    fun setAecEnabled(enabled: Boolean) {
        synchronized(aecLock) {
            val wasDesired = aecDesired
            aecDesired = enabled
            Log.i(TAG, "setAecEnabled($enabled) called (was $wasDesired, active=$active, supported=$aecSupported)")
            applyAec()
        }
    }

    private fun applyAec() {
        if (!active) {
            Log.i(TAG, "AEC not applied (recorder not active), desired=$aecDesired")
            return
        }
        if (aecDesired) {
            if (!aecSupported) {
                Log.w(TAG, "AEC desired but not supported on this device")
                return
            }
            if (aec == null) {
                aec = AcousticEchoCanceler.create(audioSessionId)
                Log.i(TAG, "AcousticEchoCanceler created (sessionId=$audioSessionId)")
            }
            aec?.enabled = true
            if (aec?.enabled == true) {
                Log.i(TAG, "AEC toggled ON")
                onStatus("AEC on")
            } else {
                Log.w(TAG, "AEC enable failed")
            }
        } else {
            if (aec?.enabled == true) {
                aec?.enabled = false
                Log.i(TAG, "AEC toggled OFF")
                onStatus("AEC off")
            }
        }
    }

    private suspend fun recordLoop() {
        RecorderState.updateStatus("Starting recorder...")
        onStatus("Starting recorder...")

        // ---- 1. 查找 USB 麦克风 ----
        val usbDevice = findUsbAudioDevice()
        if (usbDevice != null) {
            val name = if (Build.VERSION.SDK_INT >= 28) usbDevice.productName?.toString() ?: "USB" else "USB"
            Log.i(TAG, "USB mic found: $name")
        } else {
            Log.w(TAG, "No USB mic found, using default MIC")
        }

        // ---- 2. 初始化 AudioRecord ----
        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBufSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = maxOf(minBufSize, CHUNK_SIZE * 2)

        val recordBuilder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(bufSize)

        val recorder = recordBuilder.build()
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            throw RuntimeException("AudioRecord init failed")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && usbDevice != null) {
            recorder.setPreferredDevice(usbDevice)
        }

        Log.i(TAG, "Audio format: ${SAMPLE_RATE}Hz, 16-bit, mono, codec=$codec")

        // ---- 3. 回声消除（AEC）— 运行时可由 setAecEnabled() 动态切换 ----
        audioSessionId = recorder.audioSessionId
        aecSupported = AcousticEchoCanceler.isAvailable()
        synchronized(aecLock) {
            active = true
            applyAec()
        }
        val aecStatus = when {
            aec?.enabled == true -> "on"
            aecDesired && !aecSupported -> "off (device not supported)"
            else -> "off"
        }
        Log.i(TAG, "AEC: $aecStatus (desired=$aecDesired, supported=$aecSupported)")

        // ---- 4. 打开保存文件 ----
        var saveStream: FileOutputStream? = null
        if (saveToFile) {
            val dir = context.getExternalFilesDir(null)
            if (dir != null) {
                val file = File(dir, SAVE_FILENAME)
                saveStream = FileOutputStream(file)
                Log.i(TAG, "Saving to ${file.absolutePath}")
                onStatus("Saving to ${file.name}")
            } else {
                Log.w(TAG, "Cannot access external files dir")
            }
        }

        // ---- 5. 开始录音并发送 ----
        val opusEncoder = if (codec == "opus") {
            OpusEncoder().also { it.start() }
        } else null

        recorder.startRecording()
        val aecLabel = if (aec?.enabled == true) "AEC on" else "AEC off"
        Log.i(TAG, "Recording started: ${SAMPLE_RATE}Hz 16-bit mono, codec=$codec, $aecLabel")
        RecorderState.updateStatus("Recording...")
        onStatus("Recording...")

        val buffer = ByteArray(CHUNK_SIZE)
        var frameCount = 0L

        try {
            while (coroutineContext.isActive) {
                val bytesRead = recorder.read(buffer, 0, CHUNK_SIZE)
                if (bytesRead > 0) {
                    val data = if (bytesRead < CHUNK_SIZE) buffer.copyOf(bytesRead) else buffer

                    val gain = volumeLevel / DEFAULT_VOLUME.toFloat()
                    if (gain != 1.0f) applyGain(data, bytesRead, gain)

                    if (opusEncoder != null) {
                        val opusFrames = opusEncoder.feed(data)
                        for (frame in opusFrames) {
                            sendAudio(frame)
                        }
                    } else {
                        sendAudio(data)
                    }

                    saveStream?.write(data, 0, bytesRead)

                    frameCount++
                    if (frameCount % 30 == 0L) {
                        val text = "Recording... $frameCount frames"
                        RecorderState.updateStatus(text)
                        RecorderState.updateFrameCount(frameCount)
                        onStatus(text)
                    }
                }
            }
        } finally {
            Log.d(TAG, "Cleanup")
            opusEncoder?.stop()
            synchronized(aecLock) {
                active = false
                aec?.enabled = false
                aec?.release()
                aec = null
            }
            recorder.stop()
            recorder.release()
            saveStream?.close()
        }
    }

    /** 对 16-bit 小端 PCM 样本就地乘以增益，超出 short 范围时削峰避免破音。 */
    private fun applyGain(data: ByteArray, len: Int, gain: Float) {
        var i = 0
        while (i + 1 < len) {
            val sample = ((data[i + 1].toInt() shl 8) or (data[i].toInt() and 0xFF)).toShort()
            val scaled = (sample * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            data[i] = (scaled and 0xFF).toByte()
            data[i + 1] = ((scaled shr 8) and 0xFF).toByte()
            i += 2
        }
    }

    private fun findUsbAudioDevice(): AudioDeviceInfo? {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE
        }
    }
}
