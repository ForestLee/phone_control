package com.websocketpcm.recorder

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
        private const val FRAME_DURATION_SEC = 0.020  // 单帧时长 20ms
        private const val RTF_LOG_FRAMES = 150L       // 每 150 帧（≈3s）打印一次 RTF
    }

    private var codec: MediaCodec? = null
    private val bufferInfo = MediaCodec.BufferInfo()
    private val pcmBuf = ByteArrayOutputStream()

    // RTF 统计：RTF = 编码耗时 / 音频时长（<1 表示快于实时）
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

    /**
     * Feed PCM bytes. Buffers internally, returns encoded Opus frames
     * for each complete 20ms block. May return empty list.
     */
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
        private const val DECODER_SAMPLE_RATE = 48000  // Opus 恒为 48kHz，MediaCodec 解码输出 48kHz
        private const val OUTPUT_SAMPLE_RATE = 16000   // 下采样后送入 AudioPlayback 的采样率
        private const val FRAME_DURATION_SEC = 0.020  // 单帧时长 20ms
        private const val RTF_LOG_FRAMES = 150L       // 每 150 帧（≈3s）打印一次 RTF
    }

    private var codec: MediaCodec? = null
    private val bufferInfo = MediaCodec.BufferInfo()
    @Volatile private var outputSampleRate = DECODER_SAMPLE_RATE  // 由 INFO_OUTPUT_FORMAT_CHANGED 更新

    // RTF 统计：RTF = 解码耗时 / 音频时长（<1 表示快于实时）
    private var totalDecodeNanos = 0L
    private var totalFrames = 0L
    // 诊断统计：decode 调用次数 / 返回 null 次数
    private var totalAttempts = 0L
    private var nullCount = 0L

    fun start() {
        if (codec != null) stop()
        totalDecodeNanos = 0L
        totalFrames = 0L
        totalAttempts = 0L
        nullCount = 0L
        outputSampleRate = DECODER_SAMPLE_RATE
        // Opus 恒为 48kHz：用 48000 配置解码器，避免 C2SoftOpusDec 在 16k 输出路径上配置失败。
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, DECODER_SAMPLE_RATE, CHANNELS)

        // Android MediaCodec Opus 解码器（C2SoftOpusDec）需要 3 个 CSD 缓冲区：
        //   csd-0: OpusHead identification header（19 字节）
        //   csd-1: Pre-skip，单位 ns（uint64 LE）
        //   csd-2: Seek pre-roll，单位 ns（uint64 LE）
        // 若缺少 csd-1/csd-2，C2SoftOpusDec::process() 在 mInputBufferCount==0 时
        // 调用 GetOpusHeaderBuffers() 会失败，置 mSignalledError=true，之后所有 decode 返回 -1。
        // 实时流无需 pre-skip / seek pre-roll，两个值都填 0。

        // csd-0: OpusHead（注意：多字节字段为小端序 little-endian）
        val csd0 = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        csd0.put("OpusHead".toByteArray()) // 8 bytes signature
        csd0.put(1)                         // version
        csd0.put(1)                         // channels
        csd0.putShort(0)                    // pre-skip (samples @48kHz)
        csd0.putInt(DECODER_SAMPLE_RATE)    // input sample rate (Opus native 48k)
        csd0.putShort(0)                    // output gain
        csd0.put(0)                         // mapping family
        csd0.flip()
        format.setByteBuffer("csd-0", csd0)

        // csd-1: codec delay (pre-skip in nanoseconds, uint64 LE) = 0
        val csd1 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        csd1.putLong(0L)
        csd1.flip()
        format.setByteBuffer("csd-1", csd1)

        // csd-2: seek pre-roll (nanoseconds, uint64 LE) = 0
        val csd2 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        csd2.putLong(0L)
        csd2.flip()
        format.setByteBuffer("csd-2", csd2)

        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        codec?.configure(format, null, null, 0)
        codec?.start()
        Log.i(TAG, "Decoder started (decode@${DECODER_SAMPLE_RATE}Hz -> output@${OUTPUT_SAMPLE_RATE}Hz)")
    }

    /**
     * Decode one Opus packet. Returns decoded PCM (16kHz S16_LE mono) or null.
     */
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

        // 取出输出缓冲。MediaCodec 可能先返回 INFO_OUTPUT_FORMAT_CHANGED(-2)，需跳过后再取真正的输出。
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

        // 解码器输出 48kHz PCM，下采样到 16kHz 送入 AudioPlayback。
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

    /**
     * 将解码器输出（outputSampleRate，S16_LE mono）下采样到 OUTPUT_SAMPLE_RATE。
     * 原始音频为 16kHz 带限（≤8kHz），48kHz 表示中无 >8kHz 成分，直接抽取无混叠。
     */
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
