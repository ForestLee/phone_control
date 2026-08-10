package com.websocketpcm.recorder

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log

/**
 * PCM 音频播放器 — 将接收到的 PCM 数据通过默认扬声器播出。
 * 16000Hz、单通道、S16_LE，与下行录音格式保持一致。
 */
class AudioPlayback {

    companion object {
        private const val TAG = "AudioPlayback"
        private const val SAMPLE_RATE = 16000
    }

    private var audioTrack: AudioTrack? = null

    val isPlaying: Boolean get() = audioTrack?.playState == AudioTrack.PLAYSTATE_PLAYING

    /**
     * 初始化 AudioTrack 并开始播放。
     */
    fun start() {
        stop()
        val bufferSize = maxOf(
            AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT),
            4096 * 2
        )

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also { it.play() }

        Log.i(TAG, "AudioTrack started (buffer=$bufferSize)")
    }

    /**
     * 写入 PCM 数据块到播放缓冲区。
     */
    fun write(data: ByteArray) {
        audioTrack?.let { track ->
            val written = track.write(data, 0, data.size)
            if (written != data.size) {
                Log.w(TAG, "AudioTrack partial write: $written/${data.size}")
            }
        }
    }

    /**
     * 停止并释放 AudioTrack。
     */
    fun stop() {
        try {
            audioTrack?.let {
                if (it.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    it.stop()
                }
                it.release()
            }
        } catch (_: Exception) { }
        audioTrack = null
        Log.i(TAG, "AudioTrack stopped")
    }
}
