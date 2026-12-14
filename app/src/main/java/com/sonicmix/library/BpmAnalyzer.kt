package com.sonicmix.library

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Process
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Piecewise beat grid. The first and last sections are fitted independently so
 * tempo drift does not accumulate across a long recording.
 *
 * [firstBeatMs] and [beatPeriodMs] describe the opening fit. The late fit is
 * anchored by [lateAnchorMs] at [lateAnchorBeatIndex].
 */
data class TrackBeatAnalysis(
    val bpm: Double,
    val beatPeriodMs: Double,
    val firstBeatMs: Double,
    val outroStartMs: Long?,
    val energyDropStartMs: Long?,
    val confidence: Float,
    val lateBeatPeriodMs: Double = beatPeriodMs,
    val lateAnchorMs: Double = firstBeatMs,
    val lateAnchorBeatIndex: Int = 0,
    val barOffsetBeats: Int = 0,
    val introSilenceMs: Long = firstBeatMs.toLong().coerceAtLeast(0L),
) {
    fun beatTimeMs(index: Int): Double {
        val opening = firstBeatMs + index * beatPeriodMs
        val late = lateAnchorMs + (index - lateAnchorBeatIndex) * lateBeatPeriodMs
        val blendStart = lateAnchorBeatIndex - 8
        val blendEnd = lateAnchorBeatIndex + 8
        if (index <= blendStart) return opening
        if (index >= blendEnd) return late
        val x = (index - blendStart).toDouble() / (blendEnd - blendStart)
        val smooth = x * x * (3.0 - 2.0 * x)
        return opening * (1.0 - smooth) + late * smooth
    }

    fun nearestBeatIndex(timeMs: Double): Int {
        var low = 0
        var high = max(1, (timeMs / beatPeriodMs.coerceAtLeast(1.0)).toInt() + 16)
        while (low < high) {
            val mid = (low + high) ushr 1
            if (beatTimeMs(mid) < timeMs) low = mid + 1 else high = mid
        }
        if (low <= 0) return 0
        return if (abs(beatTimeMs(low) - timeMs) < abs(beatTimeMs(low - 1) - timeMs)) low else low - 1
    }

    fun nextBarTimeMs(timeMs: Double): Double {
        val beat = nearestBeatIndex(timeMs)
        val firstBarBeat = ((beat - barOffsetBeats + 3) / 4) * 4 + barOffsetBeats
        val candidate = beatTimeMs(firstBarBeat)
        return if (candidate + 0.5 < timeMs) beatTimeMs(firstBarBeat + 4) else candidate
    }
}

/** Offline 10 ms PCM-envelope and beat-grid estimator. Runs on a background dispatcher. */
object BpmAnalyzer {
    private const val ENVELOPE_MS = 10L
    private const val MIN_BPM = 60.0
    private const val MAX_BPM = 180.0
    private const val PCM_24BIT_PACKED = 0x80000000.toInt()

    suspend fun analyze(context: Context, uri: Uri): Int? =
        analyzeDetailed(context, uri)?.takeIf { it.confidence >= 0.20f && it.bpm in MIN_BPM..MAX_BPM }
            ?.bpm?.toInt()

    suspend fun analyzeDetailed(
        context: Context,
        uri: Uri,
        durationMs: Long = 0L,
    ): TrackBeatAnalysis? {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val energy = ArrayList<Double>(durationMs.takeIf { it > 0 }?.let { (it / ENVELOPE_MS).toInt().coerceAtMost(120_000) } ?: 2400)
        var sampleRate = 44100
        var channels = 2
        var inputEos = false
        var outputEos = false
        var samplesInBucket = 0
        var squareSum = 0.0
        var bucketTarget = 441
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
            channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1) else 2
            bucketTarget = (sampleRate * ENVELOPE_MS / 1000L).toInt().coerceAtLeast(1)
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
                        channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        bucketTarget = (sampleRate * ENVELOPE_MS / 1000L).toInt().coerceAtLeast(1)
                    }
                    else -> if (outputIndex >= 0) {
                        val buffer = codec.getOutputBuffer(outputIndex)
                        if (buffer != null && info.size > 0) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val pcm = buffer.slice().order(ByteOrder.LITTLE_ENDIAN)
                            val encoding = if (codec.outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING))
                                codec.outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                            val bytesPerSample = when (encoding) {
                                AudioFormat.ENCODING_PCM_16BIT -> 2
                                AudioFormat.ENCODING_PCM_FLOAT -> 4
                                PCM_24BIT_PACKED -> 3
                                else -> 0
                            }
                            if (bytesPerSample > 0) {
                                val frameBytes = channels * bytesPerSample
                                val frames = info.size / frameBytes
                                for (frame in 0 until frames) {
                                    if ((frame and 1023) == 0) currentCoroutineContext().ensureActive()
                                    var mono = 0.0
                                    for (channel in 0 until channels) {
                                        val offset = frame * frameBytes + channel * bytesPerSample
                                        val sample = when (encoding) {
                                            AudioFormat.ENCODING_PCM_16BIT -> pcm.getShort(offset).toDouble() / 32768.0
                                            AudioFormat.ENCODING_PCM_FLOAT -> pcm.getFloat(offset).toDouble().coerceIn(-1.0, 1.0)
                                            PCM_24BIT_PACKED -> {
                                                val b0 = pcm.get(offset).toInt() and 0xff
                                                val b1 = pcm.get(offset + 1).toInt() and 0xff
                                                val b2 = pcm.get(offset + 2).toInt()
                                                var value = b0 or (b1 shl 8) or (b2 shl 16)
                                                if ((value and 0x800000) != 0) value = value or -0x1000000
                                                value.toDouble() / 8388608.0
                                            }
                                            else -> 0.0
                                        }
                                        mono += sample
                                    }
                                    mono /= channels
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
        return estimateFromEnvelope(energy, durationMs.takeIf { it > 0L } ?: energy.size * ENVELOPE_MS)
    }

    private fun estimateFromEnvelope(envelope: List<Double>, durationMs: Long): TrackBeatAnalysis? {
        if (envelope.size < 500) return null
        val mean = envelope.average()
        val peak = envelope.maxOrNull() ?: return null
        val energyDrop = detectSustainedEnergyDrop(envelope, durationMs)
        val introThreshold = max(peak * 0.025, mean * 0.08)
        val introBucket = envelope.indexOfFirst { it >= introThreshold }.let { if (it < 0) 0 else it }
        val introSilenceMs = introBucket * ENVELOPE_MS
        val onset = DoubleArray(envelope.size)
        for (i in 1 until envelope.size) onset[i] = (envelope[i] - envelope[i - 1]).coerceAtLeast(0.0)
        val onsetMean = onset.average()
        for (i in onset.indices) onset[i] = (onset[i] - onsetMean).coerceAtLeast(0.0)
        val onsetPeak = onset.maxOrNull() ?: 0.0
        val onsetPower = onset.sumOf { it * it }
        if (mean < 0.0005 || onsetPeak < 0.0001 || onsetPower < 1e-8) {
            return energyOnly(energyDrop, introSilenceMs)
        }

        var bestLag = -1.0
        var bestScore = 0.0
        var secondScore = 0.0
        for (lag in 33..100) {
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
            val normalized = score / sqrt(normA * normB + 1e-18)
            if (normalized > bestScore) {
                secondScore = bestScore
                bestScore = normalized
                bestLag = lag.toDouble()
            } else if (normalized > secondScore) secondScore = normalized
        }
        if (bestLag < 0.0 || bestScore < 0.18) return energyOnly(energyDrop, introSilenceMs)

        // Parabolic interpolation around the autocorrelation maximum.
        fun correlation(lag: Int): Double {
            if (lag !in 1 until onset.size) return 0.0
            var sum = 0.0
            var aa = 0.0
            var bb = 0.0
            for (i in lag until onset.size) {
                sum += onset[i] * onset[i - lag]
                aa += onset[i] * onset[i]
                bb += onset[i - lag] * onset[i - lag]
            }
            return sum / sqrt(aa * bb + 1e-18)
        }
        val strongestLag = bestLag.toInt()
        // Prefer the shortest pulse period that retains at least 75% of the strongest
        // autocorrelation peak. This resolves common half-time/double-time ambiguity
        // toward the beat grid while the planner still evaluates both metrical levels.
        var center = strongestLag
        for (lag in 33 until strongestLag) {
            if (correlation(lag) >= bestScore * 0.75) {
                center = lag
                break
            }
        }
        val left = correlation(center - 1)
        val middle = correlation(center)
        val right = correlation(center + 1)
        val denominator = left - 2.0 * middle + right
        val fractional = if (abs(denominator) > 1e-9) 0.5 * (left - right) / denominator else 0.0
        val initialPeriod = (center + fractional.coerceIn(-0.5, 0.5)).coerceIn(33.0, 100.0)

        // Use the first significant onset as phase origin. A whole-track phase histogram
        // smears when the tempo drifts and can select an arbitrary phase half-way through.
        val firstOnsetIndex = onset.indices.firstOrNull { onset[it] >= onsetPeak * 0.12 }
            ?: return energyOnly(energyDrop, introSilenceMs)
        val phase = firstOnsetIndex % max(1, initialPeriod.toInt())
        val openingFit = fitGrid(onset, phase.toDouble(), initialPeriod, 0, (onset.size * 0.28).toInt())
            ?: return energyOnly(energyDrop, introSilenceMs)
        val lateFit = fitGrid(
            onset,
            openingFit.anchorMs / ENVELOPE_MS,
            openingFit.periodMs / ENVELOPE_MS,
            (onset.size * 0.72).toInt(),
            onset.lastIndex
        ) ?: openingFit
        val averagePeriod = (openingFit.periodMs + lateFit.periodMs) / 2.0
        val bpm = 60_000.0 / averagePeriod
        if (bpm !in MIN_BPM..MAX_BPM) return energyOnly(energyDrop, introSilenceMs)

        // A bar line is selected by the strongest recurring beat phase modulo four.
        val beatPhaseEnergy = DoubleArray(4)
        val beatCount = ((onset.size * ENVELOPE_MS) / averagePeriod).toInt()
        for (beat in 0 until beatCount) {
            val at = (openingFit.anchorMs / ENVELOPE_MS + beat * averagePeriod / ENVELOPE_MS).toInt()
                .coerceIn(0, onset.lastIndex)
            beatPhaseEnergy[beat % 4] += onset[at]
        }
        val barOffset = beatPhaseEnergy.indices.maxByOrNull { beatPhaseEnergy[it] } ?: 0

        val confidence = ((bestScore - 0.12) / 0.72).coerceIn(0.0, 1.0)
            .times((1.0 - secondScore * 0.35).coerceIn(0.35, 1.0))
            .toFloat()
            .let { if (it < 0.12f) 0f else it }

        val tailThreshold = max(0.0005, max(peak * 0.14, mean * 0.10))
        var tailStart = envelope.size
        var cursor = envelope.lastIndex
        while (cursor >= 0 && envelope[cursor] <= tailThreshold) {
            tailStart = cursor
            cursor--
        }
        val outro = if (envelope.size - tailStart >= 300) (tailStart * ENVELOPE_MS).coerceIn(0L, durationMs) else null

        return TrackBeatAnalysis(
            bpm = bpm,
            beatPeriodMs = openingFit.periodMs,
            firstBeatMs = openingFit.anchorMs,
            outroStartMs = outro,
            energyDropStartMs = energyDrop,
            confidence = confidence,
            lateBeatPeriodMs = lateFit.periodMs,
            lateAnchorMs = lateFit.anchorMs,
            lateAnchorBeatIndex = lateFit.anchorBeatIndex,
            barOffsetBeats = barOffset,
            introSilenceMs = introSilenceMs,
        )
    }

    private data class GridFit(val anchorMs: Double, val periodMs: Double, val anchorBeatIndex: Int)

    private fun fitGrid(
        onset: DoubleArray,
        anchorBucket: Double,
        periodBuckets: Double,
        rangeStart: Int,
        rangeEnd: Int,
    ): GridFit? {
        if (rangeEnd <= rangeStart + periodBuckets * 4.0) return null
        val pointsX = ArrayList<Double>()
        val pointsY = ArrayList<Double>()
        val onsetThreshold = (onset.maxOrNull() ?: 0.0) * 0.025
        val firstIndex = kotlin.math.ceil((rangeStart - anchorBucket) / periodBuckets).toInt()
        val lastIndex = kotlin.math.floor((rangeEnd - anchorBucket) / periodBuckets).toInt()
        for (beatIndex in firstIndex..lastIndex) {
            val expected = anchorBucket + beatIndex * periodBuckets
            val radius = max(2, (periodBuckets * 0.22).toInt())
            val lo = (expected.toInt() - radius).coerceAtLeast(rangeStart)
            val hi = (expected.toInt() + radius).coerceAtMost(rangeEnd)
            if (hi <= lo) continue
            var best = lo
            for (i in lo..hi) if (onset[i] > onset[best]) best = i
            if (onset[best] >= onsetThreshold) {
                pointsX.add(beatIndex.toDouble())
                pointsY.add(best.toDouble())
            }
        }
        if (pointsX.size < 5) return null
        val meanX = pointsX.average()
        val meanY = pointsY.average()
        var numerator = 0.0
        var denominator = 0.0
        for (i in pointsX.indices) {
            numerator += (pointsX[i] - meanX) * (pointsY[i] - meanY)
            denominator += (pointsX[i] - meanX) * (pointsX[i] - meanX)
        }
        if (denominator <= 1e-9) return null
        val period = numerator / denominator
        if (period !in 33.0..100.0) return null
        val intercept = meanY - period * meanX
        val anchorIndex = pointsX.first().toInt()
        return GridFit(
            anchorMs = (intercept + period * anchorIndex) * ENVELOPE_MS,
            periodMs = period * ENVELOPE_MS,
            anchorBeatIndex = anchorIndex,
        )
    }

    private fun energyOnly(energyDrop: Long?, introSilenceMs: Long) = TrackBeatAnalysis(
        bpm = 0.0,
        beatPeriodMs = 0.0,
        firstBeatMs = 0.0,
        outroStartMs = null,
        energyDropStartMs = energyDrop,
        confidence = 0f,
        introSilenceMs = introSilenceMs,
    )

    private fun detectSustainedEnergyDrop(envelope: List<Double>, durationMs: Long): Long? {
        val windowBuckets = 200 // 2 seconds at 10 ms resolution
        val sustainBuckets = 400 // 4 seconds
        val minimumTailBuckets = 600 // leave at least 6 seconds after the trigger
        if (envelope.size < windowBuckets + minimumTailBuckets) return null
        val smoothed = DoubleArray(envelope.size)
        var sum = 0.0
        for (i in envelope.indices) {
            sum += envelope[i]
            if (i >= windowBuckets) sum -= envelope[i - windowBuckets]
            smoothed[i] = sum / minOf(i + 1, windowBuckets)
        }
        val searchStart = max((envelope.size * 0.55).toInt(), envelope.size - 45 * 100)
        val searchEnd = envelope.size - minimumTailBuckets
        if (searchEnd <= searchStart + sustainBuckets) return null
        var peakIndex = searchStart
        for (i in searchStart..searchEnd) if (smoothed[i] > smoothed[peakIndex]) peakIndex = i
        val reference = smoothed[peakIndex]
        if (reference < 0.001) return null
        val threshold = reference * 0.72
        for (i in (peakIndex + 1)..(searchEnd - sustainBuckets)) {
            if (smoothed[i] > threshold) continue
            var belowCount = 0
            var sustainedSum = 0.0
            for (j in i until i + sustainBuckets) {
                sustainedSum += smoothed[j]
                if (smoothed[j] <= reference * 0.82) belowCount++
            }
            if (belowCount >= sustainBuckets * 0.75 && sustainedSum / sustainBuckets <= reference * 0.78) {
                return (i * ENVELOPE_MS).coerceIn(0L, durationMs)
            }
        }
        return null
    }
}
