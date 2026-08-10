package com.websocketpcm.control

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log

/**
 * Captures 16kHz S16_LE mono PCM from the mic and delivers fixed-size frames to
 * [onFrame] on a dedicated thread. Uses the VOICE_COMMUNICATION source so the
 * platform applies acoustic echo cancellation against the [AudioPlayer] output.
 */
class AudioRecorder(
    private val frameSize: Int,
    private val onFrame: (ByteArray) -> Unit,
    private val onLog: ((String) -> Unit)? = null
) {

    companion object {
        private const val TAG = "AudioRecorder"
        private const val SAMPLE_RATE = 16000
    }

    private var recorder: AudioRecord? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    private fun log(msg: String) {
        Log.i(TAG, msg)
        onLog?.invoke(msg)
    }

    private fun logErr(msg: String) {
        Log.e(TAG, msg)
        onLog?.invoke(msg)
    }

    private fun logWarn(msg: String) {
        Log.w(TAG, msg)
        onLog?.invoke(msg)
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun start(): Boolean {
        if (running) return true
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            logErr("Invalid min buffer size: $minBuf")
            return false
        }
        val bufSize = maxOf(minBuf, frameSize * 4)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            )
        } catch (e: Exception) {
            logErr("AudioRecord create failed: ${e.message}")
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            logErr("AudioRecord not initialized")
            rec.release()
            return false
        }
        recorder = rec
        rec.startRecording()
        running = true
        thread = Thread({
            val buf = ByteArray(frameSize)
            while (running) {
                var read = 0
                while (read < frameSize && running) {
                    val n = rec.read(buf, read, frameSize - read)
                    if (n <= 0) break
                    read += n
                }
                if (read == frameSize) {
                    try {
                        onFrame(buf.copyOf())
                    } catch (e: Exception) {
                        logWarn("onFrame failed: ${e.message}")
                    }
                }
            }
        }, "AudioRecorder").also { it.start() }
        val aecAvailable = android.media.audiofx.AcousticEchoCanceler.isAvailable()
        log("AudioRecorder started: ${SAMPLE_RATE}Hz, 16-bit PCM, mono, frameSize=$frameSize, source=VOICE_COMMUNICATION, AEC available=$aecAvailable")
        return true
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        thread = null
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
        try {
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null
        log("AudioRecorder stopped")
    }
}
