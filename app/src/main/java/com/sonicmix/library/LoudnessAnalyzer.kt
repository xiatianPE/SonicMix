package com.sonicmix.library

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/** Integrated loudness (ITU-R BS.1770-4 / EBU R128, LUFS) and sample peak (linear, 0..1+) of one track. */
data class LoudnessResult(val integratedLufs: Float, val samplePeak: Float, val decodeMs: Long = 0L)

/**
 * Offline loudness measurement: decode -> same stereo fold-down as MediaCodecDeck
 * -> K-weighting -> 400 ms blocks / 75 % overlap -> absolute (-70 LUFS) + relative (-10 LU) gating.
 * Measures what is actually played, so the resulting gain is consistent with the output.
 */
object LoudnessAnalyzer {
    /** Playback target: between Apple Sound Check (-16), streaming standard (-14) and Spotify Loud (-11). */
    const val TARGET_LUFS = -12f
    /** Max sample peak after normalization gain: -1 dBFS. */
    const val PEAK_CEILING = 0.89125094f

    suspend fun analyze(context: Context, uri: Uri, path: String = uri.toString(), durationMs: Long = 0L): LoudnessResult? {
        val startedNs = System.nanoTime()
        var decodeNs = 0L
        var computeNs = 0L
        var logRate = 0
        var logChannels = 0
        var logEncoding = AudioFormat.ENCODING_PCM_16BIT
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var selected = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                val mime = candidate.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) { selected = i; format = candidate; break }
            }
            if (selected < 0 || format == null) {
                logAnalysis(path, logRate, logChannels, logEncoding, decodeNs, computeNs, startedNs, null, "fail")
                return null
            }
            extractor.selectTrack(selected)
            val startUs = if (durationMs > 45000L) durationMs * 300L else 0L
            val endUs = if (durationMs > 0L) minOf(startUs + 45000000L, durationMs * 1000L) else Long.MAX_VALUE
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            var sampleRate = intValue(format, MediaFormat.KEY_SAMPLE_RATE, 44100)
            var channels = intValue(format, MediaFormat.KEY_CHANNEL_COUNT, 2)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            var meter = LoudnessMeter(22050)
            var decimator = StreamingDecimator(sampleRate)
            logRate = sampleRate
            logChannels = channels

            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0)
            codec.start()
            val initialFormat = codec.outputFormat
            sampleRate = intValue(initialFormat, MediaFormat.KEY_SAMPLE_RATE, sampleRate)
            channels = intValue(initialFormat, MediaFormat.KEY_CHANNEL_COUNT, channels)
            encoding = intValue(initialFormat, MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            require(sampleRate >= 22050 && channels in 1..8)
            decimator = StreamingDecimator(sampleRate)
            logRate = sampleRate
            logChannels = channels
            logEncoding = encoding
            val info = MediaCodec.BufferInfo()
            val frame = FloatArray(8)
            var inputEos = false
            var outputEos = false
            var guard = 0
            while (!outputEos) {
                currentCoroutineContext().ensureActive()
                val decodeStartNs = System.nanoTime()
                if (!inputEos) {
                    val inputIndex = codec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val input = codec.getInputBuffer(inputIndex)!!
                        input.clear()
                        val size = extractor.readSampleData(input, 0)
                        if (size < 0 || extractor.sampleTime > endUs) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, extractor.sampleFlags)
                            extractor.advance()
                        }
                    }
                }
                val outputIndex = codec.dequeueOutputBuffer(info, 10_000)
                decodeNs += System.nanoTime() - decodeStartNs
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val out = codec.outputFormat
                        sampleRate = intValue(out, MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                        channels = intValue(out, MediaFormat.KEY_CHANNEL_COUNT, channels)
                        encoding = intValue(out, MediaFormat.KEY_PCM_ENCODING, encoding)
                        require(sampleRate >= 22050 && channels in 1..8)
                        decimator = StreamingDecimator(sampleRate)
                        logRate = sampleRate
                        logChannels = channels
                        logEncoding = encoding
                    }
                    outputIndex >= 0 -> {
                        val buffer = codec.getOutputBuffer(outputIndex)
                        if (buffer != null && info.size > 0) {
                            if (channels !in 1..8) throw IllegalArgumentException("Unsupported channel count: " + channels)
                            val sampleBytes = when (encoding) {
                                AudioFormat.ENCODING_PCM_16BIT -> 2
                                AudioFormat.ENCODING_PCM_FLOAT -> 4
                                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                                AudioFormat.ENCODING_PCM_32BIT -> 4
                                else -> throw IllegalArgumentException("Unsupported PCM encoding: " + encoding)
                            }
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val pcm = buffer.slice().order(ByteOrder.LITTLE_ENDIAN)
                            require(info.size % (channels * sampleBytes) == 0) { "Misaligned PCM output buffer" }
                            val frames = info.size / (channels * sampleBytes)
                            val chunkStartUs = info.presentationTimeUs
                            val chunkEndUs = chunkStartUs + frames.toLong() * 1000000L / sampleRate
                            val first = if (chunkStartUs < startUs) (((startUs - chunkStartUs) * sampleRate) / 1000000L).toInt().coerceIn(0, frames) else 0
                            val last = if (chunkEndUs > endUs) (((endUs - chunkStartUs) * sampleRate) / 1000000L).toInt().coerceIn(first, frames) else frames
                            pcm.position(first * channels * sampleBytes)
                            var frameIndex = first
                            while (frameIndex < last) {
                                val chunkEnd = minOf(frameIndex + 16384, last)
                                val computeStartNs = System.nanoTime()
                                while (frameIndex < chunkEnd) {
                                    if ((frameIndex and 4095) == 0) currentCoroutineContext().ensureActive()
                                    for (ch in 0 until channels) frame[ch] = readSample(pcm, encoding).coerceIn(-1f, 1f)
                                    foldDown(frame, channels, decimator, meter)
                                    frameIndex++
                                }
                                computeNs += System.nanoTime() - computeStartNs
                            }
                        }
                        outputEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                    else -> if (inputEos && ++guard > 500) outputEos = true // decoder never signalled EOS
                }
            }
            val lufs = meter.integratedLufs()
            if (lufs == null || !lufs.isFinite()) {
                logAnalysis(path, logRate, logChannels, logEncoding, decodeNs, computeNs, startedNs, null, "fail")
                return null
            }
            val result = LoudnessResult(lufs.toFloat(), meter.peak, decodeNs / 1000000L)
            logAnalysis(path, logRate, logChannels, logEncoding, decodeNs, computeNs, startedNs, result, "ok")
            return result
        } catch (timeout: TimeoutCancellationException) {
            logAnalysis(path, logRate, logChannels, logEncoding, decodeNs, computeNs, startedNs, null, "timeout")
            throw timeout
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logAnalysis(path, logRate, logChannels, logEncoding, decodeNs, computeNs, startedNs, null, "fail")
            Log.w("LoudnessPerf", "analysis failed path=" + path, error)
            return null
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            extractor.release()
        }
    }

    private fun logAnalysis(path: String, rate: Int, channels: Int, encoding: Int, decodeNs: Long, computeNs: Long, startedNs: Long, result: LoudnessResult?, status: String) {
        val decodeMs = decodeNs / 1000000L
        val computeMs = computeNs / 1000000L
        val totalMs = (System.nanoTime() - startedNs) / 1000000L
        val bitDepth = when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> 16
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
            AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 32
            else -> 0
        }
        val gain = result?.let {
            var value = Math.pow(10.0, (TARGET_LUFS - it.integratedLufs).toDouble().coerceIn(-30.0, 12.0) / 20.0)
            if (it.samplePeak > 0f) value = minOf(value, PEAK_CEILING / it.samplePeak.toDouble())
            value
        }
        Log.i("LoudnessPerf", "path=" + path + " sampleRate=" + rate + " channels=" + channels + " bitDepth=" + bitDepth + " pcmEncoding=" + encoding + " decodeMs=" + decodeMs + " computeMs=" + computeMs + " totalMs=" + totalMs + " lufs=" + (result?.integratedLufs?.toString() ?: "null") + " gain=" + (gain?.toString() ?: "null") + " cacheHit=false status=" + status)
    }

    private fun intValue(f: MediaFormat, key: String, fallback: Int) =
        if (f.containsKey(key)) f.getInteger(key) else fallback

    private fun readSample(b: ByteBuffer, encoding: Int): Float = when (encoding) {
        AudioFormat.ENCODING_PCM_16BIT -> b.short / 32768f
        AudioFormat.ENCODING_PCM_FLOAT -> b.float.let { if (it.isFinite()) it else 0f }
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
            val b0 = b.get().toInt() and 255
            val b1 = b.get().toInt() and 255
            val b2 = b.get().toInt() and 255
            var v = b0 or (b1 shl 8) or (b2 shl 16)
            if (v and 0x800000 != 0) v = v or -0x1000000
            v / 8388608f
        }
        else -> b.int / 2147483648f
    }

    /** Must stay identical to MediaCodecDeck.downmix so the measurement matches playback. */
    private fun foldDown(c: FloatArray, n: Int, decimator: StreamingDecimator, meter: LoudnessMeter) {
        when (n) {
            1 -> pushDecimated(c[0], c[0], decimator, meter)
            2 -> pushDecimated(c[0], c[1], decimator, meter)
            else -> {
                val k = 0.70710678f
                val left: Float
                val right: Float
                when (n) {
                    3 -> { left = c[0] + c[2] * k; right = c[1] + c[2] * k }
                    4 -> { left = c[0] + c[2] * k; right = c[1] + c[3] * k }
                    5 -> { left = c[0] + c[2] * k + c[3] * k; right = c[1] + c[2] * k + c[4] * k }
                    6 -> {
                        val low = c[3] * 0.31622777f
                        left = c[0] + c[2] * k + low + c[4] * k
                        right = c[1] + c[2] * k + low + c[5] * k
                    }
                    7 -> {
                        val low = c[3] * 0.31622777f
                        left = c[0] + c[2] * k + low + c[4] * k + c[5] * k
                        right = c[1] + c[2] * k + low + c[4] * k + c[6] * k
                    }
                    else -> {
                        val low = c[3] * 0.31622777f
                        left = c[0] + c[2] * k + low + c[4] * k + c[6] * k
                        right = c[1] + c[2] * k + low + c[5] * k + c[7] * k
                    }
                }
                val norm = when (n) { 3, 4 -> 1.22474487f; 5 -> 1.41421356f; 6 -> 1.4491377f; else -> 1.61245155f }
                pushDecimated(left / norm, right / norm, decimator, meter)
            }
        }
    }

    private fun pushDecimated(left: Float, right: Float, decimator: StreamingDecimator, meter: LoudnessMeter) {
        meter.observePeak(left, right)
        val mono = ((left + right) * 0.5f).coerceIn(-1f, 1f)
        decimator.push(mono)?.let { meter.push(it, it) }
    }

    private class StreamingDecimator(private val sourceRate: Int) {
        private val taps = ((sourceRate / 375.0).toInt().coerceIn(127, 510) or 1).coerceAtMost(511)
        private val coefficients = DoubleArray(taps)
        private val history = DoubleArray(taps)
        private var write = 0
        private var inputIndex = 0L
        private var nextOutput = (taps - 1) / 2.0
        init {
            require(sourceRate >= 22050)
            val cutoff = minOf(10000.0, 22050.0 * 0.45) / sourceRate
            val center = (taps - 1) / 2.0
            var sum = 0.0
            for (i in 0 until taps) {
                val x = i - center
                val sinc = if (x == 0.0) 2.0 * cutoff else sin(2.0 * PI * cutoff * x) / (PI * x)
                val window = 0.42 - 0.5 * kotlin.math.cos(2.0 * PI * i / (taps - 1)) + 0.08 * kotlin.math.cos(4.0 * PI * i / (taps - 1))
                coefficients[i] = sinc * window
                sum += coefficients[i]
            }
            for (i in coefficients.indices) coefficients[i] /= sum
        }
        fun push(value: Float): Float? {
            history[write] = value.toDouble()
            write = (write + 1) % taps
            val current = inputIndex++.toDouble()
            if (current + 1e-9 < nextOutput) return null
            var acc = 0.0
            var index = write
            for (i in coefficients.indices) {
                index = if (index == 0) taps - 1 else index - 1
                acc += coefficients[i] * history[index]
            }
            nextOutput += sourceRate.toDouble() / 22050.0
            return acc.toFloat().coerceIn(-1f, 1f)
        }
    }

    private class Biquad(
        private val b0: Double, private val b1: Double, private val b2: Double,
        private val a1: Double, private val a2: Double
    ) {
        private var z1 = 0.0
        private var z2 = 0.0
        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
    }

    private class LoudnessMeter(sampleRate: Int) {
        // BS.1770 K-weighting: high-shelf (head model) followed by the RLB high-pass.
        private val shelfL = highShelf(sampleRate)
        private val shelfR = highShelf(sampleRate)
        private val hpL = highPass(sampleRate)
        private val hpR = highPass(sampleRate)
        private val subBlockFrames = max(1, sampleRate / 10) // 100 ms hop
        private var subFill = 0
        private var subSum = 0.0
        private var energies = DoubleArray(4096)
        private var count = 0
        var peak = 0f
            private set

        fun observePeak(l: Float, r: Float) {
            val al = abs(l); val ar = abs(r)
            if (al > peak) peak = al
            if (ar > peak) peak = ar
        }

        fun push(l: Float, r: Float) {
            observePeak(l, r)
            val kl = hpL.process(shelfL.process(l.toDouble()))
            val kr = hpR.process(shelfR.process(r.toDouble()))
            subSum += kl * kl + kr * kr
            if (++subFill >= subBlockFrames) {
                if (count == energies.size) energies = energies.copyOf(count * 2)
                energies[count++] = subSum / subFill
                subSum = 0.0
                subFill = 0
            }
        }

        fun integratedLufs(): Double? {
            if (count < 4) return null // shorter than one 400 ms block
            val blocks = count - 3
            val z = DoubleArray(blocks) { (energies[it] + energies[it + 1] + energies[it + 2] + energies[it + 3]) / 4.0 }
            val absGate = 10.0.pow((-70.0 + 0.691) / 10.0)
            var sum = 0.0
            var n = 0
            for (v in z) if (v > absGate) { sum += v; n++ }
            if (n == 0) return null
            val relGate = 10.0.pow((-0.691 + 10.0 * log10(sum / n) - 10.0 + 0.691) / 10.0)
            var sum2 = 0.0
            var n2 = 0
            for (v in z) if (v > absGate && v > relGate) { sum2 += v; n2++ }
            if (n2 == 0) return null
            return -0.691 + 10.0 * log10(sum2 / n2)
        }

        private fun highShelf(fs: Int): Biquad {
            val f0 = 1681.974450955533
            val g = 3.999843853973347
            val q = 0.7071752369554196
            val k = tan(PI * f0 / fs)
            val vh = 10.0.pow(g / 20.0)
            val vb = vh.pow(0.4996667741545416)
            val a0 = 1.0 + k / q + k * k
            return Biquad(
                (vh + vb * k / q + k * k) / a0,
                2.0 * (k * k - vh) / a0,
                (vh - vb * k / q + k * k) / a0,
                2.0 * (k * k - 1.0) / a0,
                (1.0 - k / q + k * k) / a0
            )
        }

        private fun highPass(fs: Int): Biquad {
            val f0 = 38.13547087602444
            val q = 0.5003270373238773
            val k = tan(PI * f0 / fs)
            val a0 = 1.0 + k / q + k * k
            return Biquad(1.0 / a0, -2.0 / a0, 1.0 / a0, 2.0 * (k * k - 1.0) / a0, (1.0 - k / q + k * k) / a0)
        }
    }
}
