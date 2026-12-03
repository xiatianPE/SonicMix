package com.sonicmix.library

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Process
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Offline BPM estimator. This is a Kotlin PCM-envelope/autocorrelation
 * implementation; it does not claim to use Aubio or the native audio engine.
 */
object BpmAnalyzer {
    suspend fun analyze(context: Context, uri: Uri): Int? {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val energy = ArrayList<Double>(2400)
        var sampleRate = 44100
        var channels = 2
        var inputEos = false
        var outputEos = false
        var samplesInBucket = 0
        var squareSum = 0.0
        var bucketTarget = 2205 // reset after output format is known (about 50 ms)

        try {
            extractor.setDataSource(context, uri, null)
            var selected = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                val mime = candidate.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    selected = i
                    format = candidate
                    break
                }
            }
            if (selected < 0 || format == null) return null
            extractor.selectTrack(selected)
            sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            bucketTarget = (sampleRate / 20).coerceAtLeast(1)
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            while (!outputEos) {
                currentCoroutineContext().ensureActive()
                if (!inputEos) {
                    val inputIndex = codec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val input = codec.getInputBuffer(inputIndex)!!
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
                        sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        bucketTarget = (sampleRate / 20).coerceAtLeast(1)
                    }
                    else -> if (outputIndex >= 0) {
                        val buffer = codec.getOutputBuffer(outputIndex)
                        if (buffer != null && info.size > 0) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val pcm = buffer.slice().order(java.nio.ByteOrder.LITTLE_ENDIAN)
                            val encoding = if (codec.outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING))
                                codec.outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) else android.media.AudioFormat.ENCODING_PCM_16BIT
                            if (encoding == android.media.AudioFormat.ENCODING_PCM_16BIT) {
                                val frameBytes = channels * 2
                                val frames = info.size / frameBytes
                                repeat(frames) { frameIndex ->
                                    if ((frameIndex and 1023) == 0) currentCoroutineContext().ensureActive()
                                    var mono = 0.0
                                    repeat(channels) { mono += pcm.short.toDouble() / 32768.0 }
                                    mono /= channels.coerceAtLeast(1)
                                    squareSum += mono * mono
                                    samplesInBucket++
                                    if (samplesInBucket >= bucketTarget) {
                                        energy.add(sqrt(squareSum / samplesInBucket))
                                        samplesInBucket = 0
                                        squareSum = 0.0
                                    }
                                }
                            }
                        }
                        outputEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                }
            }
            if (samplesInBucket > 0) energy.add(sqrt(squareSum / samplesInBucket))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            extractor.release()
        }
        return estimateFromEnvelope(energy)
    }

    private fun estimateFromEnvelope(envelope: List<Double>): Int? {
        if (envelope.size < 160) return null
        val mean = envelope.average()
        val onset = DoubleArray(envelope.size)
        for (i in 1 until envelope.size) {
            val delta = envelope[i] - envelope[i - 1]
            onset[i] = if (delta > 0.0) delta else 0.0
        }
        val onsetMean = onset.average()
        for (i in onset.indices) onset[i] = (onset[i] - onsetMean).coerceAtLeast(0.0)
        val minLag = 7   // 171 BPM at 20 Hz
        val maxLag = 40  // 30 BPM at 20 Hz
        var bestLag = -1
        var bestScore = 0.0
        for (lag in minLag..maxLag) {
            var score = 0.0
            var normA = 0.0
            var normB = 0.0
            for (i in lag until onset.size) {
                val a = onset[i]
                val b = onset[i - lag]
                score += a * b
                normA += a * a
                normB += b * b
            }
            val normalized = score / sqrt(normA * normB + 1e-12)
            if (normalized > bestScore) {
                bestScore = normalized
                bestLag = lag
            }
        }
        if (bestLag < 0 || bestScore < 0.08 || mean < 0.0005) return null
        var bpm = 1200.0 / bestLag
        // Keep a DJ-friendly pulse; half/double-time alternatives are handled
        // by the Smart DJ compatibility distance rather than rewriting source BPM.
        while (bpm < 60.0) bpm *= 2.0
        while (bpm > 180.0) bpm /= 2.0
        return bpm.toInt().takeIf { it in 60..180 }
    }
}
