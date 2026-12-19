package com.sonicmix.library

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Process
import com.sonicmix.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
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
        if (lateAnchorBeatIndex <= 0 || index >= lateAnchorBeatIndex) {
            return lateAnchorMs + (index - lateAnchorBeatIndex) * lateBeatPeriodMs
        }
        // Assume a linear period drift between the opening and closing fits and
        // integrate it per beat. A small endpoint correction absorbs fit residuals.
        val n = index.toDouble()
        val totalBeats = lateAnchorBeatIndex.toDouble()
        val periodDelta = lateBeatPeriodMs - beatPeriodMs
        val integrated = n * beatPeriodMs +
            periodDelta * n * (n - 1.0) / (2.0 * totalBeats)
        val predictedAtLate = firstBeatMs + totalBeats * beatPeriodMs +
            periodDelta * totalBeats * (totalBeats - 1.0) / (2.0 * totalBeats)
        val endpointCorrection = lateAnchorMs - predictedAtLate
        return firstBeatMs + integrated + endpointCorrection * (n / totalBeats)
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

    /** 不晚于 [timeMs] 的最近一个小节线（下拍）时间，用于把过渡的起点 / 终点精确压在小节线上。 */
    fun prevBarTimeMs(timeMs: Double): Double {
        var beat = nearestBeatIndex(timeMs)
        while (beat > 0 && beatTimeMs(beat) > timeMs + 0.5) beat--
        while (beat > 0 && Math.floorMod(beat - barOffsetBeats, 4) != 0) beat--
        return beatTimeMs(beat)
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
    private const val MAX_CORRELATION_LAG = 130

    suspend fun analyze(context: Context, uri: Uri): Int? =
        analyzeDetailed(context, uri)?.takeIf { it.confidence >= 0.20f && it.bpm in MIN_BPM..MAX_BPM }
            ?.bpm?.toInt()

    suspend fun analyzeDetailed(
        context: Context,
        uri: Uri,
        durationMs: Long = 0L,
    ): TrackBeatAnalysis? {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        val taggedBpm = EmbeddedTagReader.readBpm(context, uri)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val energy = DoubleArray(
            durationMs.takeIf { it > 0L }?.let { (it / ENVELOPE_MS).toInt().coerceIn(2400, 120_000) } ?: 120_000
        )
        var energySize = 0
        var sampleRate = 44100
        var channels = 2
        var inputEos = false
        var outputEos = false
        var samplesInBucket = 0
        var lowSquareSum = 0.0
        var highSquareSum = 0.0
        var bucketTarget = 441
        var decimationFactor = 4
        var decimationCount = 0
        var decimationSum = 0.0
        var highDifferenceSum = 0.0
        var previousMono = 0.0
        var lowPassState = 0.0
        var highPassState = 0.0
        var lowPassAlpha = 1.0 - exp(-2.0 * PI * 150.0 / sampleRate)
        var highPassAlpha = exp(-2.0 * PI * 2_000.0 / sampleRate)
        var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
        val deadlineNs = System.nanoTime() + 20_000_000_000L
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
            if (selected < 0 || format == null) return taggedBpm?.let { tagOnly(it) }
            extractor.selectTrack(selected)
            sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1) else 2
            decimationFactor = ((sampleRate + 11_024) / 11_025).coerceAtLeast(1)
            lowPassAlpha = 1.0 - exp(-2.0 * PI * 150.0 / sampleRate)
            highPassAlpha = exp(-2.0 * PI * 2_000.0 / sampleRate)
            bucketTarget = (sampleRate * ENVELOPE_MS / 1000L / decimationFactor).toInt().coerceAtLeast(1)
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var idleSpins = 0
            while (!outputEos) {
                currentCoroutineContext().ensureActive()
                if (System.nanoTime() >= deadlineNs || idleSpins > 300) return taggedBpm?.let { tagOnly(it) }
                var madeProgress = false
                if (!inputEos) {
                    val inputIndex = codec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        madeProgress = true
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
                        pcmEncoding = if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING))
                            outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                        decimationFactor = ((sampleRate + 11_024) / 11_025).coerceAtLeast(1)
                        lowPassAlpha = 1.0 - exp(-2.0 * PI * 150.0 / sampleRate)
                        highPassAlpha = exp(-2.0 * PI * 2_000.0 / sampleRate)
                        bucketTarget = (sampleRate * ENVELOPE_MS / 1000L / decimationFactor).toInt().coerceAtLeast(1)
                        madeProgress = true
                    }
                    else -> if (outputIndex < 0) {
                        // No output this round; input progress is evaluated below.
                    } else {
                        madeProgress = true
                        currentCoroutineContext().ensureActive()
                        val buffer = codec.getOutputBuffer(outputIndex)
                        if (buffer != null && info.size > 0) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val pcm = buffer.slice().order(ByteOrder.LITTLE_ENDIAN)
                            val encoding = pcmEncoding
                            val bytesPerSample = when (encoding) {
                                AudioFormat.ENCODING_PCM_16BIT -> 2
                                AudioFormat.ENCODING_PCM_FLOAT,
                                AudioFormat.ENCODING_PCM_32BIT -> 4
                                PCM_24BIT_PACKED -> 3
                                AudioFormat.ENCODING_PCM_8BIT -> 1
                                else -> 0
                            }
                            if (bytesPerSample > 0) {
                                val frameBytes = channels * bytesPerSample
                                val frames = info.size / frameBytes
                                for (frame in 0 until frames) {
                                    var mono = 0.0
                                    for (channel in 0 until channels) {
                                        val offset = frame * frameBytes + channel * bytesPerSample
                                        val sample = when (encoding) {
                                            AudioFormat.ENCODING_PCM_16BIT -> pcm.getShort(offset).toDouble() / 32768.0
                                            AudioFormat.ENCODING_PCM_FLOAT -> pcm.getFloat(offset).toDouble().coerceIn(-1.0, 1.0)
                                            AudioFormat.ENCODING_PCM_32BIT -> pcm.getInt(offset).toDouble() / 2147483648.0
                                            AudioFormat.ENCODING_PCM_8BIT -> ((pcm.get(offset).toInt() and 0xff) - 128) / 128.0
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
                                    lowPassState += lowPassAlpha * (mono - lowPassState)
                                    highPassState = highPassAlpha * (highPassState + mono - previousMono)
                                    previousMono = mono
                                    decimationSum += lowPassState
                                    highDifferenceSum += highPassState
                                    decimationCount++
                                    if (decimationCount >= decimationFactor) {
                                        val lowBand = decimationSum / decimationCount
                                        val highBand = highDifferenceSum / decimationCount
                                        lowSquareSum += lowBand * lowBand
                                        highSquareSum += highBand * highBand
                                        samplesInBucket++
                                        decimationCount = 0
                                        decimationSum = 0.0
                                        highDifferenceSum = 0.0
                                        if (samplesInBucket >= bucketTarget) {
                                            if (energySize < energy.size) energy[energySize++] = sqrt((lowSquareSum + highSquareSum) / samplesInBucket)
                                            samplesInBucket = 0
                                            lowSquareSum = 0.0
                                            highSquareSum = 0.0
                                        }
                                    }
                                }
                            }
                        }
                        outputEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                }
                if (madeProgress) idleSpins = 0 else idleSpins++
            }
            if (decimationCount > 0) {
                val lowBand = decimationSum / decimationCount
                val highBand = highDifferenceSum / decimationCount
                lowSquareSum += lowBand * lowBand
                highSquareSum += highBand * highBand
                samplesInBucket++
            }
            if (samplesInBucket > 0 && energySize < energy.size) energy[energySize++] = sqrt((lowSquareSum + highSquareSum) / samplesInBucket)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLog.w("SonicMixBpm", "uri=$uri source=decode status=decode-fail error=${error.message}")
            return taggedBpm?.let { tagOnly(it) }
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor.release() } catch (_: Throwable) {}
        }
        val estimated = estimateFromEnvelope(energy.copyOf(energySize), durationMs.takeIf { it > 0L } ?: energySize * ENVELOPE_MS)
        AppLog.i(
            "SonicMixBpm",
            "uri=$uri sampleRate=$sampleRate channels=$channels pcmEncoding=$pcmEncoding " +
                "source=${if (taggedBpm != null) "tag+full" else "full"} bpm=${estimated?.bpm ?: 0.0} " +
                "confidence=${estimated?.confidence ?: 0f} status=${if (estimated == null) "no-beat" else "ok"}"
        )
        if (taggedBpm != null) {
            return if (estimated != null && estimated.beatPeriodMs > 0.0) {
                estimated.copy(bpm = taggedBpm, confidence = 0.6f)
            } else {
                tagOnly(taggedBpm)
            }
        }
        return estimated
    }

    private fun tagOnly(bpm: Double) = TrackBeatAnalysis(
        bpm = bpm,
        beatPeriodMs = 0.0,
        firstBeatMs = 0.0,
        outroStartMs = null,
        energyDropStartMs = null,
        confidence = 0.6f,
        lateBeatPeriodMs = 0.0,
        lateAnchorMs = 0.0,
        lateAnchorBeatIndex = 0,
        introSilenceMs = 0L,
    )

    private fun estimateFromEnvelope(envelope: DoubleArray, durationMs: Long): TrackBeatAnalysis? {
        if (envelope.size < 500) return null
        val mean = envelope.average()
        val peak = envelope.maxOrNull() ?: return null
        val energyDrop = detectSustainedEnergyDrop(envelope, durationMs)
        val introThreshold = max(peak * 0.025, mean * 0.08)
        val introBucket = envelope.indexOfFirst { it >= introThreshold }.let { if (it < 0) 0 else it }
        val introSilenceMs = introBucket * ENVELOPE_MS
        // 同一条包络用两种起音检测各算一遍，取置信度更高的：
        //  · 线性：鼓点清晰的流行 / 电子乐最准；
        //  · 对数压缩：轻柔的原声、民谣、动态大的曲目，节拍起伏被压平后才看得出来。
        var best: TrackBeatAnalysis? = null
        for (compress in booleanArrayOf(false, true)) {
            val candidate = analyzeOnset(
                envelope, buildOnset(envelope, mean, compress), mean, peak, energyDrop, introSilenceMs, durationMs
            )
            val currentBest = best
            if (currentBest == null || candidate.confidence > currentBest.confidence) best = candidate
            if ((best?.confidence ?: 0f) >= 0.5f) break
        }
        return best
    }

    private fun buildOnset(envelope: DoubleArray, mean: Double, compress: Boolean): DoubleArray {
        val level = DoubleArray(envelope.size) { i ->
            if (compress) kotlin.math.ln(1.0 + 20.0 * envelope[i] / mean.coerceAtLeast(1e-6)) else envelope[i]
        }
        val onset = DoubleArray(envelope.size)
        for (i in 1 until level.size) onset[i] = (level[i] - level[i - 1]).coerceAtLeast(0.0)
        val onsetMean = onset.average()
        for (i in onset.indices) onset[i] = (onset[i] - onsetMean).coerceAtLeast(0.0)
        return onset
    }

    private fun analyzeOnset(
        envelope: DoubleArray,
        onset: DoubleArray,
        mean: Double,
        peak: Double,
        energyDrop: Long?,
        introSilenceMs: Long,
        durationMs: Long,
    ): TrackBeatAnalysis {
        val onsetPeak = onset.maxOrNull() ?: 0.0
        val onsetPower = onset.sumOf { it * it }
        if (mean < 0.0005 || onsetPeak < 0.0001 || onsetPower < 1e-8) {
            return energyOnly(energyDrop, introSilenceMs)
        }

        val earlyEnd = (onset.size * 0.28).toInt().coerceAtLeast(1)
        val lateStart = (onset.size * 0.72).toInt().coerceAtMost(onset.lastIndex)
        // 先看开头；开头是无鼓点的前奏（环境音、清唱、长铺垫）时，依次换成中段和整首再试，
        // 以前开头一失败整首歌就直接放弃，这是“部分歌曲拿不到 BPM”的主要原因。
        var openingPeriod: PeriodEstimate? = null
        var rawOpeningFit: GridFit? = null
        for ((sectionStart, sectionEnd) in listOf(0 to earlyEnd, earlyEnd to lateStart, 0 to onset.size)) {
            if (sectionEnd - sectionStart < 33 * 8) continue
            val period = estimatePeriod(onset, sectionStart, sectionEnd) ?: continue
            val firstOnset = (sectionStart until sectionEnd).firstOrNull { onset[it] >= onsetPeak * 0.12 } ?: continue
            val fit = fitGrid(
                onset, firstOnset.toDouble(), period.periodBuckets, sectionStart, sectionEnd - 1
            ) ?: continue
            openingPeriod = period
            rawOpeningFit = fit
            break
        }
        if (openingPeriod == null || rawOpeningFit == null) return energyOnly(energyDrop, introSilenceMs)
        // 网格若是在中段才找到的，按整小节向前外推到音乐开始的位置，
        // 作为下一首接入时才不会跳过整段前奏（整小节平移不改变小节线相位）。
        val gridBarMs = rawOpeningFit.periodMs * 4.0
        val backBars = kotlin.math.floor((rawOpeningFit.anchorMs - introSilenceMs) / gridBarMs).toInt().coerceIn(0, 64)
        val openingFit = rawOpeningFit.copy(anchorMs = rawOpeningFit.anchorMs - backBars * gridBarMs)

        // Fit the tail independently; the opening grid is not extrapolated over a
        // drifting tempo. The late anchor is then mapped back onto the opening beat index.
        val latePeriod = estimatePeriod(onset, lateStart, onset.size)
        val lateFirstOnset = (lateStart until onset.size).firstOrNull { onset[it] >= onsetPeak * 0.12 }
        val lateFit = if (latePeriod != null && lateFirstOnset != null) {
            fitGrid(
                onset, lateFirstOnset.toDouble(), latePeriod.periodBuckets, lateStart, onset.lastIndex
            )
        } else null
        val effectiveLateFit = lateFit ?: openingFit
        val effectiveLateScore = if (lateFit != null && latePeriod != null) latePeriod.confidence
            else openingPeriod.confidence * 0.8
        val effectiveLateContrast = if (lateFit != null && latePeriod != null) latePeriod.contrast
            else openingPeriod.contrast * 0.8
        val averagePeriod = (openingFit.periodMs + effectiveLateFit.periodMs) / 2.0
        val bpm = 60_000.0 / averagePeriod
        if (bpm !in MIN_BPM..MAX_BPM) return energyOnly(energyDrop, introSilenceMs)
        val lateAnchorBeatIndex = ((effectiveLateFit.anchorMs - openingFit.anchorMs) / averagePeriod)
            .let { kotlin.math.floor(it + 0.5).toInt() }.coerceAtLeast(0)

        // A bar line is selected by the strongest recurring beat phase modulo four.
        // Use the two fitted periods here as well, rather than extending one average
        // period across the whole track and reintroducing the drift we just corrected.
        val beatPhaseEnergy = DoubleArray(4)
        val beatCount = ((durationMs - openingFit.anchorMs).coerceAtLeast(0.0) / averagePeriod).toInt()
        for (beat in 0 until beatCount) {
            val n = beat.toDouble()
            val lateTime = effectiveLateFit.anchorMs +
                (beat - lateAnchorBeatIndex) * effectiveLateFit.periodMs
            val beatTime = if (lateAnchorBeatIndex <= 0 || beat >= lateAnchorBeatIndex) {
                lateTime
            } else {
                val totalBeats = lateAnchorBeatIndex.toDouble()
                val periodDelta = effectiveLateFit.periodMs - openingFit.periodMs
                val integrated = n * openingFit.periodMs +
                    periodDelta * n * (n - 1.0) / (2.0 * totalBeats)
                val predictedAtLate = openingFit.anchorMs + totalBeats * openingFit.periodMs +
                    periodDelta * totalBeats * (totalBeats - 1.0) / (2.0 * totalBeats)
                val correction = effectiveLateFit.anchorMs - predictedAtLate
                openingFit.anchorMs + integrated + correction * (n / totalBeats)
            }
            val bucket = (beatTime / ENVELOPE_MS).toInt().coerceIn(0, onset.lastIndex)
            val lo = (bucket - 1).coerceAtLeast(0)
            val hi = (bucket + 1).coerceAtMost(onset.lastIndex)
            var beatEnergy = 0.0
            for (i in lo..hi) beatEnergy = max(beatEnergy, onset[i])
            beatPhaseEnergy[beat % 4] += beatEnergy
        }
        val barOffset = beatPhaseEnergy.indices.maxByOrNull { beatPhaseEnergy[it] } ?: 0

        val gridConfidence = minOf(openingPeriod.confidence, effectiveLateScore)
        val gridContrast = minOf(openingPeriod.contrast, effectiveLateContrast)
        val confidence = (
            ((gridConfidence - 0.12) / 0.72).coerceIn(0.0, 1.0) *
                (gridContrast / 0.20).coerceIn(0.0, 1.0)
            ).toFloat().let { if (it < 0.12f) 0f else it }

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
            lateBeatPeriodMs = effectiveLateFit.periodMs,
            lateAnchorMs = effectiveLateFit.anchorMs,
            lateAnchorBeatIndex = lateAnchorBeatIndex,
            barOffsetBeats = barOffset,
            introSilenceMs = introSilenceMs,
        )
    }

    private data class PeriodEstimate(val periodBuckets: Double, val confidence: Double, val contrast: Double)

    /** Estimate a local pulse period from one section of the track. */
    private fun estimatePeriod(onset: DoubleArray, start: Int, end: Int): PeriodEstimate? {
        if (end - start < 33 * 8) return null
        fun correlation(lag: Int): Double {
            if (lag !in 1..MAX_CORRELATION_LAG || start + lag >= end) return 0.0
            var sum = 0.0
            var normA = 0.0
            var normB = 0.0
            for (i in start + lag until end) {
                val a = onset[i]
                val b = onset[i - lag]
                sum += a * b
                normA += a * a
                normB += b * b
            }
            return sum / sqrt(normA * normB + 1e-18)
        }

        var strongestLag = -1
        var strongestScore = 0.0
        for (lag in 33..100) {
            val score = correlation(lag)
            if (score > strongestScore) {
                strongestScore = score
                strongestLag = lag
            }
        }
        if (strongestLag < 0 || strongestScore < 0.18) return null

        // A strong 2-beat autocorrelation can hide the actual beat. Test both
        // integer neighbors of half the strongest lag before accepting half-time.
        val halfLow = strongestLag / 2
        val halfHigh = (strongestLag + 1) / 2
        val halfCandidate = if (correlation(halfLow) >= correlation(halfHigh)) halfLow else halfHigh
        val center = if (halfCandidate in 33..100 &&
            correlation(halfCandidate) >= strongestScore * 0.55
        ) halfCandidate else strongestLag

        val left = correlation(center - 1)
        val middle = correlation(center)
        val right = correlation(center + 1)
        val denominator = left - 2.0 * middle + right
        val fractional = if (abs(denominator) > 1e-9) {
            0.5 * (left - right) / denominator
        } else 0.0
        val period = (center + fractional.coerceIn(-0.5, 0.5)).coerceIn(33.0, 100.0)
        // Compare the chosen local peak with its neighboring lags, not the global
        // runner-up: half/double-time peaks are valid harmonics, not ambiguity noise.
        // 自相关的峰在 10 ms 分辨率下本来就有几个桶宽，拿 ±1~2 个桶的邻居比“尖锐度”，真实的节拍也会被判成低对比度，
        // 导致置信度被压到阈值以下、显示“无 BPM”。改为和拍长 3/4、5/4 处的相关值比：节拍明显就高，无节奏就低。
        val offBeatBaseline = max(
            correlation((center * 0.75).roundToInt()),
            correlation((center * 1.25).roundToInt())
        )
        val contrast = ((middle - offBeatBaseline) / middle.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)
        return PeriodEstimate(period, strongestScore, contrast)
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
        val pointCapacity = (((rangeEnd - rangeStart) / periodBuckets).toInt() + 4).coerceAtLeast(8)
        val pointsX = DoubleArray(pointCapacity)
        val pointsY = DoubleArray(pointCapacity)
        var pointCount = 0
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
            if (onset[best] >= onsetThreshold && pointCount < pointCapacity) {
                pointsX[pointCount] = beatIndex.toDouble()
                pointsY[pointCount] = best.toDouble()
                pointCount++
            }
        }
        if (pointCount < 5) return null
        var sumX = 0.0
        var sumY = 0.0
        for (i in 0 until pointCount) {
            sumX += pointsX[i]
            sumY += pointsY[i]
        }
        val meanX = sumX / pointCount
        val meanY = sumY / pointCount
        var numerator = 0.0
        var denominator = 0.0
        for (i in 0 until pointCount) {
            numerator += (pointsX[i] - meanX) * (pointsY[i] - meanY)
            denominator += (pointsX[i] - meanX) * (pointsX[i] - meanX)
        }
        if (denominator <= 1e-9) return null
        val period = numerator / denominator
        if (period !in 33.0..100.0) return null
        val intercept = meanY - period * meanX
        val anchorIndex = pointsX[0].toInt()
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

    private fun detectSustainedEnergyDrop(envelope: DoubleArray, durationMs: Long): Long? {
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
