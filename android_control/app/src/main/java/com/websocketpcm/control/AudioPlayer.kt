package com.websocketpcm.control

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Plays 16kHz S16_LE mono PCM on the speaker. Bytes are queued from the network
 * thread and written on a dedicated playback thread (blocking write paces output).
 * USAGE_VOICE_COMMUNICATION lets the platform apply echo cancellation together
 * with the VOICE_COMMUNICATION mic source used by [AudioRecorder].
 */
class AudioPlayer(
    private val onLog: ((String) -> Unit)? = null
) {

    companion object {
        private const val TAG = "AudioPlayer"
        private const val SAMPLE_RATE = 16000
    }

    private var track: AudioTrack? = null
    private var thread: Thread? = null
    private val queue = LinkedBlockingQueue<ByteArray>()

    @Volatile
    private var running = false

    private fun log(msg: String) {
        Log.i(TAG, msg)
        onLog?.invoke(msg)
    }

    private fun logWarn(msg: String) {
        Log.w(TAG, msg)
        onLog?.invoke(msg)
    }

    @Synchronized
    fun start() {
        if (running) return
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = maxOf(minBuf, SAMPLE_RATE * 2) // >= 1s
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(bufSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = t
        t.play()
        running = true
        queue.clear()
        thread = Thread({
            while (running) {
                val data = try {
                    queue.poll(200, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                }
                if (data != null) {
                    try {
                        t.write(data, 0, data.size)
                    } catch (e: Exception) {
                        logWarn("write failed: ${e.message}")
                    }
                }
            }
        }, "AudioPlayer").also { it.start() }
        log("AudioPlayer started")
    }

    fun write(data: ByteArray) {
        if (running) queue.offer(data)
    }

    /** Discard any queued PCM data (call on phone disconnect to avoid playing stale audio). */
    fun clearQueue() {
        queue.clear()
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        thread?.interrupt()
        thread = null
        queue.clear()
        try {
            track?.stop()
        } catch (_: Exception) {
        }
        try {
            track?.release()
        } catch (_: Exception) {
        }
        track = null
        log("AudioPlayer stopped")
    }
}
