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
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Beat-grid metadata inferred from the decoded audio envelope.
 *
 * Confidence is intentionally conservative: it describes how strongly the
 * onset envelope supports a stable periodic pulse, not a guarantee that the
 * detected phase is the musical downbeat.
 */
data class TrackBeatAnalysis(
    val bpm: Int,
    val beatPeriodMs: Long,
    val firstBeatMs: Long,
    val outroStartMs: Long?,
    val energyDropStartMs: Long?,
    val confidence: Float,
)

 /**
  * Offline BPM and coarse beat-grid estimator. This is a Kotlin PCM-envelope /
  * autocorrelation implementation; it does not claim to use Aubio or a native
  * audio engine. Timing is quantized to the 50 ms analysis envelope.
  */
object BpmAnalyzer {
    suspend fun analyze(context: Context, uri: Uri): Int? =
        analyzeDetailed(context, uri)?.bpm?.takeIf { it in 60..180 }

    suspend fun analyzeDetailed(
        context: Context,
        uri: Uri,
        durationMs: Long = 0L,
    ): TrackBeatAnalysis? {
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
        var bucketTarget = 2205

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
        return estimateFromEnvelope(energy, durationMs)
    }

    private fun estimateFromEnvelope(
        envelope: List<Double>,
        requestedDurationMs: Long,
    ): TrackBeatAnalysis? {
        if (envelope.size < 160) return null
        val mean = envelope.average()
        val peak = envelope.maxOrNull() ?: return null
        // Keep energy analysis independent from beat confidence so ambient,
        // classical and other non-beat-driven tracks can still transition well.
        val energyDropStartMs = detectSustainedEnergyDrop(envelope, requestedDurationMs.takeIf { it > 0L } ?: envelope.size * 50L)
        val onset = DoubleArray(envelope.size)
        for (i in 1 until envelope.size) {
            val delta = envelope[i] - envelope[i - 1]
            onset[i] = if (delta > 0.0) delta else 0.0
        }
        val onsetMean = onset.average()
        for (i in onset.indices) onset[i] = (onset[i] - onsetMean).coerceAtLeast(0.0)
        val minLag = 7
        val maxLag = 40
        var bestLag = -1
        var bestScore = 0.0
        var secondScore = 0.0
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
                secondScore = bestScore
                bestScore = normalized
                bestLag = lag
            } else if (normalized > secondScore) {
                secondScore = normalized
            }
        }
        if (bestLag < 0 || bestScore < 0.08 || mean < 0.0005) {
            return TrackBeatAnalysis(
                bpm = 0,
                beatPeriodMs = 0L,
                firstBeatMs = 0L,
                outroStartMs = null,
                energyDropStartMs = energyDropStartMs,
                confidence = 0f,
            )
        }

        var bpm = 1200.0 / bestLag
        while (bpm < 60.0) bpm *= 2.0
        while (bpm > 180.0) bpm /= 2.0
        val bpmInt = bpm.toInt().takeIf { it in 60..180 } ?: return null
        val beatPeriodMs = (60_000.0 / bpmInt).toLong().coerceAtLeast(1L)
        val beatLag = (beatPeriodMs / 50.0).toInt().coerceAtLeast(1)

        // Find the most repeatable phase within the detected pulse period.
        val phaseEnergy = DoubleArray(beatLag)
        for (i in onset.indices) phaseEnergy[i % beatLag] += onset[i]
        val phase = phaseEnergy.indices.maxByOrNull { phaseEnergy[it] } ?: 0
        val totalPhaseEnergy = phaseEnergy.sum().coerceAtLeast(1e-12)
        val phaseShare = phaseEnergy[phase] / totalPhaseEnergy
        val phaseConcentration = ((phaseShare * beatLag - 1.0) / (beatLag - 1).coerceAtLeast(1)).coerceIn(0.0, 1.0)
        val confidence = (bestScore * 0.72 + phaseConcentration * 0.28).toFloat().coerceIn(0f, 1f)

        val onsetPeak = onset.maxOrNull() ?: 0.0
        val firstBeatBucket = (phase until onset.size step beatLag)
            .firstOrNull { onset[it] >= onsetPeak * 0.12 }
            ?: phase
        val firstBeatMs = firstBeatBucket * 50L
        val durationMs = requestedDurationMs.takeIf { it > 0L } ?: envelope.size * 50L

        // Only report an outro when a sustained low-energy tail is present.
        // Otherwise the controller falls back to the last complete musical bar.
        val tailThreshold = max(0.0005, max(peak * 0.14, mean * 0.10))
        var tailStart = envelope.size
        var cursor = envelope.lastIndex
        while (cursor >= 0 && envelope[cursor] <= tailThreshold) {
            tailStart = cursor
            cursor--
        }
        val outroStartMs = if (envelope.size - tailStart >= 30) {
            (tailStart * 50L).coerceIn(0L, durationMs)
        } else null

        // Detect the beginning of a sustained musical energy decline, not just
        // the final near-silent tail. A 2-second RMS window suppresses kick/snare
        // transients; the decline must remain present for several seconds so a
        // short breakdown or one quiet beat does not trigger an early transition.
        // A low confidence value is still useful to the UI/Smart DJ, but the
        // transition planner will require >= 0.20 before using beat alignment.
        return TrackBeatAnalysis(
            bpm = bpmInt,
            beatPeriodMs = beatPeriodMs,
            firstBeatMs = firstBeatMs.coerceIn(0L, durationMs),
            outroStartMs = outroStartMs,
            energyDropStartMs = energyDropStartMs,
            confidence = confidence,
        )
    }

    private fun detectSustainedEnergyDrop(envelope: List<Double>, durationMs: Long): Long? {
        val windowBuckets = 40 // 2 seconds at the 50 ms envelope resolution
        val sustainBuckets = 80 // 4 seconds of sustained decline
        val minimumTailBuckets = 120 // leave at least 6 seconds after the trigger
        if (envelope.size < windowBuckets + minimumTailBuckets) return null

        val smoothed = DoubleArray(envelope.size)
        var sum = 0.0
        for (i in envelope.indices) {
            sum += envelope[i]
            if (i >= windowBuckets) sum -= envelope[i - windowBuckets]
            smoothed[i] = sum / minOf(i + 1, windowBuckets)
        }

        val searchStart = max((envelope.size * 0.55).toInt(), envelope.size - 45 * 20)
        val searchEnd = envelope.size - minimumTailBuckets
        if (searchEnd <= searchStart + sustainBuckets) return null
        var peakIndex = searchStart
        for (i in searchStart..searchEnd) {
            if (smoothed[i] > smoothed[peakIndex]) peakIndex = i
        }
        val reference = smoothed[peakIndex]
        if (reference < 0.001) return null
        val threshold = reference * 0.72 // approximately -2.9 dB from the recent peak

        for (i in (peakIndex + 1)..(searchEnd - sustainBuckets)) {
            if (smoothed[i] > threshold) continue
            var belowCount = 0
            var sustainedSum = 0.0
            for (j in i until i + sustainBuckets) {
                sustainedSum += smoothed[j]
                if (smoothed[j] <= reference * 0.82) belowCount++
            }
            val sustainedAverage = sustainedSum / sustainBuckets
            if (belowCount >= sustainBuckets * 0.75 && sustainedAverage <= reference * 0.78) {
                return (i * 50L).coerceIn(0L, durationMs)
            }
        }
        return null
    }
}
