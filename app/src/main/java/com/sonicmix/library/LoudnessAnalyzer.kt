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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * Offline integrated-loudness estimate for track gain matching.
 *
 * Uses K-weighting, 400 ms blocks and absolute/relative gating. The sample peak
 * is retained as a conservative true-peak proxy; it is not an oversampled
 * BS.1770 true-peak measurement.
 */
data class LoudnessResult(val integratedLufs: Float, val samplePeak: Float)

object LoudnessAnalyzer {
    suspend fun analyze(context: Context, uri: Uri): LoudnessResult? {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var sampleRate = 48_000
        var channels = 2
        var encoding = AudioFormat.ENCODING_PCM_16BIT
        var inputEos = false
        var outputEos = false
        var blockFrames = 19_200
        var blockCount = 0
        var blockEnergy = 0.0
        var peak = 0.0
        val blockEnergies = ArrayList<Double>(900)
        var filters = emptyArray<ChannelFilter>()

        try {
            extractor.setDataSource(context, uri, null)
            var selected = -1
            var sourceFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                if ((format.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                    selected = i
                    sourceFormat = format
                    break
                }
            }
            if (selected < 0 || sourceFormat == null) return null
            extractor.selectTrack(selected)
            sampleRate = sourceFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            channels = sourceFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
            blockFrames = (sampleRate * 0.4).toInt().coerceAtLeast(1)
            filters = makeFilters(channels, sampleRate)
            codec = MediaCodec.createDecoderByType(sourceFormat.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(sourceFormat, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()

            while (!outputEos) {
                currentCoroutineContext().ensureActive()
                if (!inputEos) {
                    val inputIndex = codec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val input = codec.getInputBuffer(inputIndex) ?: error("Missing decoder input buffer")
                        input.clear()
                        val size = extractor.readSampleData(input, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, extractor.sampleFlags)
                            extractor.advance()
                        }
                    }
                }

                when (val outputIndex = codec.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = codec.outputFormat
                        if (blockCount > 0) {
                            blockEnergies.add(blockEnergy / blockCount)
                            blockEnergy = 0.0
                            blockCount = 0
                        }
                        sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                        val hasPcmEncoding = outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)
                        encoding = if (hasPcmEncoding)
                            outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                        blockFrames = (sampleRate * 0.4).toInt().coerceAtLeast(1)
                        filters = makeFilters(channels, sampleRate)
                        Log.i(TAG, "Loudness output format changed: pcmEncoding=$encoding (${pcmEncodingName(encoding)}), sampleRate=$sampleRate, channels=$channels, pcmEncodingKey=$hasPcmEncoding")
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    else -> if (outputIndex >= 0) {
                        try {
                            val output = codec.getOutputBuffer(outputIndex)
                            if (output != null && info.size > 0) {
                                output.position(info.offset)
                                output.limit(info.offset + info.size)
                                val pcm = output.slice().order(ByteOrder.LITTLE_ENDIAN)
                                val bytesPerSample = when (encoding) {
                                    AudioFormat.ENCODING_PCM_16BIT -> 2
                                    AudioFormat.ENCODING_PCM_FLOAT -> 4
                                    AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                                    AudioFormat.ENCODING_PCM_32BIT -> 4
                                    else -> 0
                                }
                                if (bytesPerSample > 0) {
                                    val frames = info.size / (channels * bytesPerSample)
                                    for (frame in 0 until frames) {
                                        if ((frame and 2047) == 0) currentCoroutineContext().ensureActive()
                                        var frameEnergy = 0.0
                                        for (channel in 0 until channels) {
                                            val value = when (encoding) {
                                                AudioFormat.ENCODING_PCM_16BIT -> pcm.short / 32768.0
                                                // Float PCM is already normalized; do not apply integer scaling or clipping.
                                                AudioFormat.ENCODING_PCM_FLOAT -> pcm.float.toDouble().let { if (it.isFinite()) it else 0.0 }
                                                AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                                                    val b0 = pcm.get().toInt() and 255
                                                    val b1 = pcm.get().toInt() and 255
                                                    val b2 = pcm.get().toInt() and 255
                                                    var sample = b0 or (b1 shl 8) or (b2 shl 16)
                                                    if (sample and 0x800000 != 0) sample = sample or -0x1000000
                                                    sample / 8388608.0
                                                }
                                                AudioFormat.ENCODING_PCM_32BIT -> pcm.int / 2147483648.0
                                                else -> 0.0
                                            }
                                            peak = max(peak, kotlin.math.abs(value))
                                            val weighted = filters[channel].process(value)
                                            // ITU-R BS.1770 excludes the LFE channel.
                                            if (channels < 4 || channel != 3) frameEnergy += weighted * weighted
                                        }
                                        blockEnergy += frameEnergy
                                        blockCount++
                                        if (blockCount >= blockFrames) {
                                            blockEnergies.add(blockEnergy / blockCount)
                                            blockEnergy = 0.0
                                            blockCount = 0
                                        }
                                    }
                                }
                            }
                            outputEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        } finally {
                            codec.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }
            if (blockCount > 0) blockEnergies.add(blockEnergy / blockCount)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return null
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            extractor.release()
        }

        if (blockEnergies.isEmpty() || peak <= 0.00001) return null
        val absoluteGate = 10.0.pow((-70.0 + 0.691) / 10.0)
        val ungated = blockEnergies.filter { it >= absoluteGate }
        if (ungated.isEmpty()) return null
        val preliminary = ungated.average()
        val relativeGate = preliminary * 0.1
        val gated = ungated.filter { it >= relativeGate }
        if (gated.isEmpty()) return null
        val lufs = -0.691 + 10.0 * ln(gated.average()) / ln(10.0)
        if (!lufs.isFinite()) return null
        return LoudnessResult(lufs.toFloat(), peak.toFloat())
    }

    private const val TAG = "SonicMixLoudness"

    private fun pcmEncodingName(encoding: Int): String = when (encoding) {
        AudioFormat.ENCODING_PCM_16BIT -> "PCM_16BIT"
        AudioFormat.ENCODING_PCM_FLOAT -> "PCM_FLOAT"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM_24BIT_PACKED"
        AudioFormat.ENCODING_PCM_32BIT -> "PCM_32BIT"
        else -> "UNKNOWN"
    }

    private fun makeFilters(channels: Int, sampleRate: Int): Array<ChannelFilter> {
        return Array(channels) {
            ChannelFilter(
                Biquad.highPass(sampleRate.toDouble(), 38.0, 0.5),
                Biquad.highShelf(sampleRate.toDouble(), 1681.0, 4.0, 0.707)
            )
        }
    }

    private class ChannelFilter(private val hp: Biquad, private val shelf: Biquad) {
        fun process(input: Double): Double = shelf.process(hp.process(input))
    }

    private class Biquad(
        private val b0: Double, private val b1: Double, private val b2: Double,
        private val a1: Double, private val a2: Double
    ) {
        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        fun process(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x
            y2 = y1; y1 = y
            return y
        }

        companion object {
            fun highPass(rate: Double, frequency: Double, q: Double): Biquad {
                val w = 2.0 * PI * frequency / rate
                val c = cos(w)
                val alpha = sin(w) / (2.0 * q)
                val a0 = 1.0 + alpha
                return Biquad((1.0 + c) / (2.0 * a0), -(1.0 + c) / a0,
                    (1.0 + c) / (2.0 * a0), -2.0 * c / a0, (1.0 - alpha) / a0)
            }

            fun highShelf(rate: Double, frequency: Double, gainDb: Double, slope: Double): Biquad {
                val a = 10.0.pow(gainDb / 40.0)
                val w = 2.0 * PI * frequency / rate
                val c = cos(w)
                val s = sin(w)
                val alpha = s / 2.0 * kotlin.math.sqrt((a + 1.0 / a) * (1.0 / slope - 1.0) + 2.0)
                val beta = 2.0 * kotlin.math.sqrt(a) * alpha
                val a0 = (a + 1.0) - (a - 1.0) * c + beta
                val b0 = a * ((a + 1.0) + (a - 1.0) * c + beta) / a0
                val b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * c) / a0
                val b2 = a * ((a + 1.0) + (a - 1.0) * c - beta) / a0
                val a1 = 2.0 * ((a - 1.0) - (a + 1.0) * c) / a0
                val a2 = ((a + 1.0) - (a - 1.0) * c - beta) / a0
                return Biquad(b0, b1, b2, a1, a2)
            }
        }
    }
}
