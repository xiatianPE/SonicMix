package com.sonicmix.library

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.tensorflow.lite.Interpreter

/** 曲头 / 曲尾探测结果：实际有声的位置，以及（需要时）歌声的位置。 */
/** 头或尾的响度曲线：每 [STEP_MS] 一个点，单位 dB，相对本段响亮部分（95 分位）。 */
internal class LevelCurve(private val startMs: Long, private val db: FloatArray) {
    /** [fromMs, toMs) 的平均响度；超出扫描范围过半时返回 null。 */
    fun mean(fromMs: Long, toMs: Long): Float? {
        if (toMs <= fromMs) return null
        val first = ((fromMs - startMs) / STEP_MS).toInt()
        val last = ((toMs - startMs) / STEP_MS).toInt()
        val from = first.coerceAtLeast(0)
        val to = last.coerceAtMost(db.size)
        if (to <= from || (to - from) * 2 < last - first) return null
        var sum = 0f
        for (i in from until to) sum += db[i]
        return sum / (to - from)
    }

    override fun toString() = "LevelCurve(${db.size})"

    companion object { const val STEP_MS = 500L }
}

internal data class EdgeScan(val soundMs: Long?, val vocalMs: Long?, val levels: LevelCurve? = null)

/**
 * 扫描曲头或曲尾：按响度找到实际开始 / 结束有声的位置（跳过静音和很长的淡出），
 * 没有歌词时再用 YAMNet（AudioSet 声音分类模型）找歌声。
 */
internal object VocalDetector {
    private const val TAIL_MS = 45_000L
    private const val RATE = 16_000
    private const val WINDOW = 15_600 // 模型固定输入：0.975 秒
    private const val HOP = 7_800
    private const val CLASSES = 521
    private const val TIMEOUT_NS = 15_000_000_000L
    // Singing…Humming、Vocal music、A capella
    private val SINGING = (24..33) + listOf(249, 250)
    private const val WEAK = 0.15f   // 需要连续两个窗口
    private const val STRONG = 0.35f // 单个窗口即可

    /** head=true 扫开头（返回起点），否则扫结尾（返回终点）；解码失败返回 null。 */
    suspend fun scan(context: Context, uri: Uri, durationMs: Long, head: Boolean, needVocal: Boolean): EdgeScan? {
        val startMs = if (head) 0L else (durationMs - TAIL_MS).coerceAtLeast(0L)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            extractor.seekTo(startMs * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()

            val audio = FloatArray((TAIL_MS / 1000 + 2).toInt() * RATE)
            var size = 0
            var phase = 0
            var sum = 0f
            var summed = 0
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            val deadline = System.nanoTime() + TIMEOUT_NS
            while (true) {
                currentCoroutineContext().ensureActive()
                if (System.nanoTime() > deadline) return null
                if (!inputDone) {
                    val index = decoder.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val read = extractor.readSampleData(decoder.getInputBuffer(index)!!, 0)
                        if (read < 0) {
                            decoder.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(index, 0, read, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val index = decoder.dequeueOutputBuffer(info, 10_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val out = decoder.outputFormat
                    rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    if (out.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = out.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    continue
                }
                if (index < 0) continue
                val bytes = when (encoding) {
                    AudioFormat.ENCODING_PCM_16BIT -> 2
                    AudioFormat.ENCODING_PCM_FLOAT -> 4
                    else -> return null
                }
                val pcm = decoder.getOutputBuffer(index)!!.duplicate().order(ByteOrder.nativeOrder())
                val frames = info.size / (bytes * channels)
                for (frame in 0 until frames) {
                    if (info.presentationTimeUs / 1000.0 + frame * 1000.0 / rate < startMs) continue
                    val offset = info.offset + frame * bytes * channels
                    val left = sample(pcm, offset, bytes)
                    val right = if (channels > 1) sample(pcm, offset + bytes, bytes) else left
                    // 区间平均重采样到 16 kHz
                    sum += (left + right) / 2f
                    summed++
                    phase += RATE
                    if (phase >= rate) {
                        val value = sum / summed
                        while (phase >= rate) {
                            if (size < audio.size) audio[size++] = value
                            phase -= rate
                        }
                        sum = 0f
                        summed = 0
                    }
                }
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                decoder.releaseOutputBuffer(index, false)
                if (eos || (head && size >= (TAIL_MS * RATE / 1000).toInt())) break
            }
            if (size == 0) return null
            val sound = soundEdge(audio, size, head)?.let { (startMs + it).coerceAtMost(durationMs) }
            val vocal = if (!needVocal) null
                else classify(context, audio, size, head)?.let { (startMs + it).coerceAtMost(durationMs) }
            return EdgeScan(sound, vocal, levels(audio, size, startMs))
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun levels(audio: FloatArray, size: Int, startMs: Long): LevelCurve? {
        val block = (RATE * LevelCurve.STEP_MS / 1000).toInt()
        val count = size / block
        if (count < 2) return null
        val rms = FloatArray(count) { b ->
            var sum = 0f
            for (i in b * block until (b + 1) * block) sum += audio[i] * audio[i]
            kotlin.math.sqrt(sum / block)
        }
        val loud = maxOf(rms.sortedArray()[(count - 1) * 95 / 100], 0.001f)
        val db = FloatArray(count) { 20f * kotlin.math.log10(maxOf(rms[it], 0.00001f) / loud) }
        return LevelCurve(startMs, db)
    }

    private fun sample(pcm: ByteBuffer, offset: Int, bytes: Int): Float =
        if (bytes == 2) pcm.getShort(offset) / 32768f else pcm.getFloat(offset)

    /**
     * 以 10ms 为一块算 RMS，比本段的响亮部分（95 分位）低 26 dB 以上视为“听不见”。
     * 连续两块过线才算有声，避免单个爆点把静音当成音乐。
     * 返回相对缓冲区开头的毫秒数。
     */
    private fun soundEdge(audio: FloatArray, size: Int, head: Boolean): Long? {
        val block = RATE / 100
        val count = size / block
        if (count < 2) return null
        val rms = FloatArray(count) { b ->
            var sum = 0f
            for (i in b * block until (b + 1) * block) sum += audio[i] * audio[i]
            kotlin.math.sqrt(sum / block)
        }
        val loud = rms.sortedArray()[(count - 1) * 95 / 100]
        val threshold = maxOf(loud * 0.05f, 0.003f)
        fun audible(i: Int) = rms[i] >= threshold && rms[i + 1] >= threshold
        val pairs = 0 until count - 1
        val index = if (head) pairs.firstOrNull { audible(it) } else pairs.lastOrNull { audible(it) }
        if (index == null) return null
        return (if (head) index else index + 2) * 10L
    }

    /** head=true 返回第一段歌声的起点，否则返回最后一段歌声的终点（相对缓冲区开头的毫秒数）。 */
    private suspend fun classify(context: Context, audio: FloatArray, size: Int, head: Boolean): Long? {
        val bytes = context.assets.open("yamnet.tflite").use { it.readBytes() }
        val model = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes)
        model.rewind()
        return Interpreter(model).use { interpreter ->
            val input = FloatArray(WINDOW)
            val output = arrayOf(FloatArray(CLASSES))
            var lastEnd = -1
            var streak = 0
            var from = 0
            while (from < size) {
                currentCoroutineContext().ensureActive()
                input.fill(0f) // 最后一个窗口不足时补零
                audio.copyInto(input, 0, from, minOf(from + WINDOW, size))
                interpreter.run(input, output)
                val score = SINGING.maxOf { output[0][it] }
                streak = if (score >= WEAK) streak + 1 else 0
                if (score >= STRONG || streak >= 2) {
                    if (head) return@use (if (streak >= 2) from - HOP else from).coerceAtLeast(0) * 1000L / RATE
                    lastEnd = minOf(from + WINDOW, size)
                }
                if (from + WINDOW >= size) break
                from += HOP
            }
            if (lastEnd < 0) null else lastEnd * 1000L / RATE
        }
    }
}
