package com.sonicmix.library

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.tensorflow.lite.Interpreter

/**
 * 对歌词匹配到的两段音频做复核：YAMNet 确认两边都有人在唱，
 * 再用起音包络和音高分布（chroma）微调新歌的对齐位置。
 */
internal object EchoAligner {
    /** hasVocal=false 表示应放弃这处匹配；shiftMs 加到新歌的句首时间上。 */
    data class Result(val hasVocal: Boolean, val shiftMs: Long, val rhythm: Float, val pitch: Float)

    private const val RATE = 16_000
    private const val HOP_MS = 20L
    private const val HOP = 320
    private const val CHROMA_WINDOW = 2_048
    private const val MARGIN_MS = 600L
    private const val WINDOW = 15_600
    private const val CLASSES = 521
    private val SINGING = (24..33) + listOf(249, 250)
    private const val MIN_SINGING = 0.15f
    private const val MIN_RHYTHM = 0.25f
    private const val TIMEOUT_NS = 15_000_000_000L

    /** 解码失败返回 null，调用方沿用歌词时间戳。 */
    suspend fun align(
        context: Context,
        outUri: Uri,
        outStartMs: Long,
        outLengthMs: Long,
        inUri: Uri,
        inStartMs: Long,
        speed: Float
    ): Result? {
        val inFrom = (inStartMs - MARGIN_MS).coerceAtLeast(0L)
        val inLength = inStartMs - inFrom + (outLengthMs * speed).toLong() + MARGIN_MS
        val out = decode(context, outUri, outStartMs, outLengthMs) ?: return null
        val incoming = decode(context, inUri, inFrom, inLength) ?: return null
        if (!hasSinging(context, out) || !hasSinging(context, incoming)) {
            return Result(false, 0L, 0f, 0f)
        }
        val outOnset = onsets(out)
        val inOnset = onsets(incoming)
        val outChroma = chroma(out)
        val inChroma = chroma(incoming)
        var best = Result(true, 0L, 0f, 0f)
        var bestScore = -Float.MAX_VALUE
        val base = inStartMs - inFrom
        var shift = -MARGIN_MS
        while (shift <= MARGIN_MS) {
            currentCoroutineContext().ensureActive()
            val a = ArrayList<Float>()
            val b = ArrayList<Float>()
            var pitchSum = 0f
            for (i in outOnset.indices) {
                val position = (base + shift + i * HOP_MS * speed) / HOP_MS
                val index = position.toInt()
                if (position < 0f || index + 1 >= inOnset.size) continue
                val fraction = position - index
                a.add(outOnset[i])
                b.add(inOnset[index] * (1f - fraction) + inOnset[index + 1] * fraction)
                val nearest = if (fraction < 0.5f) index else index + 1
                var dot = 0f
                for (n in 0 until 12) dot += outChroma[i][n] * inChroma[nearest][n]
                pitchSum += dot
            }
            if (a.size >= outOnset.size / 2 && a.size > 1) {
                val rhythm = correlation(a, b)
                val pitch = pitchSum / a.size
                val score = rhythm * 0.7f + pitch * 0.3f
                if (score > bestScore) {
                    bestScore = score
                    best = Result(true, shift, rhythm, pitch)
                }
            }
            shift += HOP_MS
        }
        // 节奏相关性太低时不挥移动，保留歌词时间戳。
        return if (best.rhythm >= MIN_RHYTHM) best else best.copy(shiftMs = 0L)
    }

    private fun correlation(a: List<Float>, b: List<Float>): Float {
        val meanA = a.sum() / a.size
        val meanB = b.sum() / b.size
        var top = 0f
        var powerA = 0f
        var powerB = 0f
        for (i in a.indices) {
            val x = a[i] - meanA
            val y = b[i] - meanB
            top += x * y
            powerA += x * x
            powerB += y * y
        }
        val bottom = sqrt(powerA * powerB)
        return if (bottom > 1e-9f) top / bottom else 0f
    }

    /** 预加重后的对数能量增量，减少持续低音的干扰。 */
    private fun onsets(audio: FloatArray): FloatArray {
        var previous = 0f
        return FloatArray(audio.size / HOP) { frame ->
            var energy = 0f
            for (i in frame * HOP until (frame + 1) * HOP) {
                val d = audio[i] - if (i > 0) audio[i - 1] * 0.97f else 0f
                energy += d * d
            }
            val level = ln(energy / HOP + 1e-7f)
            val rise = if (frame == 0) 0f else maxOf(0f, level - previous)
            previous = level
            rise
        }
    }

    /** 220 Hz 起三个八度的 12 音级分布，去均值并归一化。 */
    private suspend fun chroma(audio: FloatArray): Array<FloatArray> {
        val coefficients = FloatArray(36) {
            (2.0 * cos(2.0 * PI * 220.0 * 2.0.pow(it / 12.0) / RATE)).toFloat()
        }
        val hann = FloatArray(CHROMA_WINDOW) {
            (0.5 - 0.5 * cos(2.0 * PI * it / (CHROMA_WINDOW - 1))).toFloat()
        }
        return Array(audio.size / HOP) { frame ->
            currentCoroutineContext().ensureActive()
            val start = frame * HOP + HOP / 2 - CHROMA_WINDOW / 2
            val bins = FloatArray(12)
            for (note in coefficients.indices) {
                var s1 = 0f
                var s2 = 0f
                for (n in 0 until CHROMA_WINDOW) {
                    val x = audio.getOrElse(start + n) { 0f } * hann[n]
                    val s = x + coefficients[note] * s1 - s2
                    s2 = s1
                    s1 = s
                }
                val power = s1 * s1 + s2 * s2 - coefficients[note] * s1 * s2
                bins[note % 12] += sqrt(maxOf(power, 0f))
            }
            val mean = bins.sum() / 12f
            for (n in 0 until 12) bins[n] -= mean
            var norm = 0f
            for (value in bins) norm += value * value
            norm = sqrt(norm)
            if (norm > 1e-6f) for (n in 0 until 12) bins[n] /= norm
            bins
        }
    }

    private suspend fun hasSinging(context: Context, audio: FloatArray): Boolean {
        val bytes = context.assets.open("yamnet.tflite").use { it.readBytes() }
        val model = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes)
        model.rewind()
        return Interpreter(model).use { interpreter ->
            val input = FloatArray(WINDOW)
            val output = arrayOf(FloatArray(CLASSES))
            var from = 0
            var found = false
            while (from < audio.size && !found) {
                currentCoroutineContext().ensureActive()
                input.fill(0f)
                audio.copyInto(input, 0, from, minOf(from + WINDOW, audio.size))
                interpreter.run(input, output)
                found = SINGING.maxOf { output[0][it] } >= MIN_SINGING
                from += WINDOW / 2
            }
            found
        }
    }

    /** 解码 [fromMs, fromMs+lengthMs) 为 16 kHz 单声道。 */
    private suspend fun decode(context: Context, uri: Uri, fromMs: Long, lengthMs: Long): FloatArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            extractor.seekTo(fromMs * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()

            val audio = FloatArray((lengthMs * RATE / 1000).toInt())
            var size = 0
            var phase = 0
            var sum = 0f
            var summed = 0
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            val deadline = System.nanoTime() + TIMEOUT_NS
            while (size < audio.size) {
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
                    val changed = decoder.outputFormat
                    rate = changed.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = changed.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    if (changed.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        encoding = changed.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    }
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
                    if (info.presentationTimeUs / 1000.0 + frame * 1000.0 / rate < fromMs) continue
                    val offset = info.offset + frame * bytes * channels
                    val left = sample(pcm, offset, bytes)
                    val right = if (channels > 1) sample(pcm, offset + bytes, bytes) else left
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
                if (eos) break
            }
            return if (size >= RATE) audio.copyOf(size) else null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun sample(pcm: ByteBuffer, offset: Int, bytes: Int): Float =
        if (bytes == 2) pcm.getShort(offset) / 32768f else pcm.getFloat(offset)
}
