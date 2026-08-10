package com.websocketpcm.control

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Opus encoder using Android MediaCodec.
 * Encodes 16kHz mono S16_LE PCM to Opus packets (20ms frames).
 */
class OpusEncoder {
    companion object {
        private const val TAG = "OpusEncoder"
        private const val SAMPLE_RATE = 16000
        private const val CHANNELS = 1
        private const val BIT_RATE = 24000
        private const val PCM_FRAME_SIZE = 640  // 20ms @ 16kHz S16_LE mono
        private const val FRAME_DURATION_SEC = 0.020
        private const val RTF_LOG_FRAMES = 150L
    }

    private var codec: MediaCodec? = null
    private val bufferInfo = MediaCodec.BufferInfo()
    private val pcmBuf = ByteArrayOutputStream()

    private var totalEncodeNanos = 0L
    private var totalFrames = 0L

    fun start() {
        if (codec != null) stop()
        totalEncodeNanos = 0L
        totalFrames = 0L
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, CHANNELS)
        format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
        format.setInteger(MediaFormat.KEY_COMPLEXITY, 10)
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        codec?.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec?.start()
        Log.i(TAG, "Encoder started: ${BIT_RATE}bps")
    }

    fun feed(pcm: ByteArray): List<ByteArray> {
        pcmBuf.write(pcm)
        val data = pcmBuf.toByteArray()
        pcmBuf.reset()

        val frames = mutableListOf<ByteArray>()
        var offset = 0
        while (data.size - offset >= PCM_FRAME_SIZE) {
            val t0 = System.nanoTime()
            val frame = encodeOne(data, offset, PCM_FRAME_SIZE)
            val dt = System.nanoTime() - t0
            if (frame != null) {
                frames.add(frame)
                totalEncodeNanos += dt
                totalFrames++
                if (totalFrames % RTF_LOG_FRAMES == 0L) {
                    logRtf()
                }
            }
            offset += PCM_FRAME_SIZE
        }
        if (offset < data.size) {
            pcmBuf.write(data, offset, data.size - offset)
        }
        return frames
    }

    private fun logRtf() {
        val audioSec = totalFrames * FRAME_DURATION_SEC
        val procSec = totalEncodeNanos / 1_000_000_000.0
        val rtf = if (audioSec > 0) procSec / audioSec else 0.0
        Log.i(TAG, "Opus encode RTF=%.4f (proc=%.3fs audio=%.3fs frames=%d)"
            .format(rtf, procSec, audioSec, totalFrames))
    }

    private fun encodeOne(data: ByteArray, off: Int, len: Int): ByteArray? {
        val c = codec ?: return null
        val inputIdx = c.dequeueInputBuffer(10000L)
        if (inputIdx < 0) return null
        val buf = c.getInputBuffer(inputIdx) ?: return null
        buf.clear()
        buf.put(data, off, len)
        c.queueInputBuffer(inputIdx, 0, len, System.nanoTime() / 1000, 0)

        val outputIdx = c.dequeueOutputBuffer(bufferInfo, 10000L)
        if (outputIdx < 0) return null
        val out = c.getOutputBuffer(outputIdx) ?: return null
        val encoded = ByteArray(bufferInfo.size)
        out.get(encoded)
        c.releaseOutputBuffer(outputIdx, false)
        return encoded
    }

    fun stop() {
        try {
            codec?.stop()
            codec?.release()
        } catch (_: Exception) {}
        codec = null
        pcmBuf.reset()
    }
}

/**
 * Opus decoder using Android MediaCodec.
 * Decodes Opus packets to 16kHz mono S16_LE PCM.
 */
class OpusDecoder {
    companion object {
        private const val TAG = "OpusDecoder"
        private const val CHANNELS = 1
        private const val DECODER_SAMPLE_RATE = 48000
        private const val OUTPUT_SAMPLE_RATE = 16000
        private const val FRAME_DURATION_SEC = 0.020
        private const val RTF_LOG_FRAMES = 150L
    }

    private var codec: MediaCodec? = null
    private val bufferInfo = MediaCodec.BufferInfo()
    @Volatile private var outputSampleRate = DECODER_SAMPLE_RATE

    private var totalDecodeNanos = 0L
    private var totalFrames = 0L
    private var totalAttempts = 0L
    private var nullCount = 0L

    fun start() {
        if (codec != null) stop()
        totalDecodeNanos = 0L
        totalFrames = 0L
        totalAttempts = 0L
        nullCount = 0L
        outputSampleRate = DECODER_SAMPLE_RATE
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, DECODER_SAMPLE_RATE, CHANNELS)

        val csd0 = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        csd0.put("OpusHead".toByteArray())
        csd0.put(1)
        csd0.put(1)
        csd0.putShort(0)
        csd0.putInt(DECODER_SAMPLE_RATE)
        csd0.putShort(0)
        csd0.put(0)
        csd0.flip()
        format.setByteBuffer("csd-0", csd0)

        val csd1 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        csd1.putLong(0L)
        csd1.flip()
        format.setByteBuffer("csd-1", csd1)

        val csd2 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        csd2.putLong(0L)
        csd2.flip()
        format.setByteBuffer("csd-2", csd2)

        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        codec?.configure(format, null, null, 0)
        codec?.start()
        Log.i(TAG, "Decoder started (decode@${DECODER_SAMPLE_RATE}Hz -> output@${OUTPUT_SAMPLE_RATE}Hz)")
    }

    fun decode(opusPacket: ByteArray): ByteArray? {
        val t0 = System.nanoTime()
        val c = codec ?: return null
        totalAttempts++

        val inputIdx = c.dequeueInputBuffer(10000L)
        if (inputIdx >= 0) {
            val buf = c.getInputBuffer(inputIdx) ?: return null
            buf.clear()
            buf.put(opusPacket)
            c.queueInputBuffer(inputIdx, 0, opusPacket.size, System.nanoTime() / 1000, 0)
        }

        var outputIdx = c.dequeueOutputBuffer(bufferInfo, 10000L)
        while (outputIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            val fmt = c.outputFormat
            outputSampleRate = try { fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) } catch (_: Exception) { outputSampleRate }
            Log.i(TAG, "Decoder output format changed: $fmt (outputSampleRate=$outputSampleRate)")
            outputIdx = c.dequeueOutputBuffer(bufferInfo, 0L)
        }
        if (outputIdx < 0) {
            nullCount++
            if (nullCount <= 3L || nullCount % 50L == 0L) {
                Log.w(TAG, "decode no output: outputIdx=$outputIdx attempts=$totalAttempts ok=$totalFrames null=$nullCount")
            }
            return null
        }
        val out = c.getOutputBuffer(outputIdx) ?: return null
        val raw = ByteArray(bufferInfo.size)
        out.position(bufferInfo.offset)
        out.get(raw, 0, bufferInfo.size)
        c.releaseOutputBuffer(outputIdx, false)

        val pcm = downsampleToOutput(raw)

        val dt = System.nanoTime() - t0
        totalDecodeNanos += dt
        totalFrames++
        if (totalFrames % RTF_LOG_FRAMES == 0L) {
            val audioSec = totalFrames * FRAME_DURATION_SEC
            val procSec = totalDecodeNanos / 1_000_000_000.0
            val rtf = if (audioSec > 0) procSec / audioSec else 0.0
            Log.i(TAG, "Opus decode RTF=%.4f (proc=%.3fs audio=%.3fs frames=%d)"
                .format(rtf, procSec, audioSec, totalFrames))
        }
        return pcm
    }

    private fun downsampleToOutput(pcm: ByteArray): ByteArray {
        val factor = outputSampleRate / OUTPUT_SAMPLE_RATE
        if (factor <= 1) return pcm
        val inSamples = pcm.size / 2
        val outSamples = inSamples / factor
        val out = ByteArray(outSamples * 2)
        var oi = 0
        for (i in 0 until outSamples) {
            val ii = i * factor * 2
            out[oi++] = pcm[ii]
            out[oi++] = pcm[ii + 1]
        }
        return out
    }

    fun stop() {
        try {
            codec?.stop()
            codec?.release()
        } catch (_: Exception) {}
        codec = null
    }
}
