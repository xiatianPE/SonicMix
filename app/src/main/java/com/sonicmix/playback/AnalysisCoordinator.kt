package com.sonicmix.playback

import android.content.Context
import android.util.Log
import com.sonicmix.AppLog
import com.sonicmix.library.BpmAnalyzer
import com.sonicmix.library.LoudnessAnalyzer
import com.sonicmix.library.LoudnessResult
import com.sonicmix.library.LoudnessStore
import com.sonicmix.library.KeyAnalyzer
import com.sonicmix.library.Track
import com.sonicmix.library.TrackBeatAnalysis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.ArrayDeque
import kotlin.math.roundToInt

/**
 * Owns the background BPM and loudness analysis queues.
 * Entry points run on the existing Main scope; decoder work remains on Dispatchers.IO.
 */
class AnalysisCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val loudnessStore: LoudnessStore,
    private val bpmById: MutableMap<Long, Int>,
    private val bpmAnalyzing: MutableMap<Long, Boolean>,
    private val beatAnalysisById: MutableMap<Long, TrackBeatAnalysis>,
    private val loudnessById: MutableMap<Long, LoudnessResult>,
    private val quickLoudnessById: MutableMap<Long, LoudnessResult>,
    private val readBeatCache: (Track) -> TrackBeatAnalysis?,
    private val writeBeatCache: (Track, TrackBeatAnalysis) -> Unit,
    private val hasReplayGainTag: (Track) -> Boolean,
    private val normalizationLogValues: (Track) -> Pair<Float, Float?>,
    private val applyTrackNormalization: (Track) -> Unit,
    private val currentTrackCount: () -> Int,
    private val onBpmProgress: (Int, Int, Int, Boolean) -> Unit,
    private val onBpmSnapshotsChanged: (Map<Long, Int>, Map<Long, Boolean>) -> Unit,
    private val onBpmBatchStarted: () -> Unit,
    private val shouldRebuildSmartQueue: () -> Boolean,
    private val rebuildSmartQueue: () -> Unit,
    private val setLoudnessProgress: (Int, Int) -> Unit,
    private val publishPlayerState: () -> Unit,
) {
    private val pendingBpmTracks = ArrayDeque<Track>()
    private val bpmWorkerJobs = mutableSetOf<Job>()
    private var bpmWorkers = 0
    private var bpmGeneration = 0
    private var bpmAnalysisDone = 0
    private var bpmAnalysisTotal = 0
    private var bpmAnalysisFound = 0
    private var bpmAnalysisRunning = false
    private var bpmTagHits = 0
    private var bpmTimeouts = 0
    private var bpmFailures = 0
    private var bpmElapsedMsTotal = 0L

    private val pendingLoudnessTracks = ArrayDeque<Track>()
    private val loudnessInFlight = HashSet<Long>()
    private val loudnessJobs = mutableSetOf<Job>()
    private val quickLoudnessJobs = HashMap<Long, Job>()
    private var loudnessWorkers = 0
    private var loudnessGeneration = 0
    private val loudnessBatch = HashSet<Long>()
    private var loudnessDone = 0
    private var loudnessTotal = 0
    private var loudnessCacheHits = 0
    private var loudnessSuccesses = 0
    private var loudnessAnalyzedSuccesses = 0
    private var loudnessFailures = 0
    private var loudnessDecodeMsTotal = 0L

    fun scheduleBpmAnalysis(items: List<Track>, forceReanalyze: Boolean = false) {
        bpmGeneration++
        onBpmBatchStarted()
        bpmWorkerJobs.toList().forEach { it.cancel() }
        bpmWorkerJobs.clear()
        // Workers from the previous generation must not consume slots in this batch.
        bpmWorkers = 0
        pendingBpmTracks.clear()
        beatAnalysisById.clear()
        bpmById.clear()
        bpmAnalyzing.clear()
        bpmAnalysisDone = 0
        bpmAnalysisTotal = items.size
        bpmAnalysisFound = 0
        bpmTagHits = 0
        bpmTimeouts = 0
        bpmFailures = 0
        bpmElapsedMsTotal = 0L
        bpmAnalysisRunning = items.isNotEmpty()
        items.forEach { track ->
            val cachedAnalysis = if (forceReanalyze) null else readBeatCache(track)
            if (cachedAnalysis != null) {
                beatAnalysisById[track.id] = cachedAnalysis
                if (cachedAnalysis.bpm in 60.0..180.0 && cachedAnalysis.confidence >= 0.10f) {
                    bpmById[track.id] = cachedAnalysis.bpm.roundToInt()
                    bpmAnalysisFound++
                    if (cachedAnalysis.confidence in 0.59f..0.61f) bpmTagHits++
                } else if (cachedAnalysis.bpm <= 0.0) {
                    bpmFailures++
                }
                bpmAnalyzing[track.id] = false
                bpmAnalysisDone++
            } else {
                bpmAnalyzing[track.id] = true
                pendingBpmTracks.addLast(track)
            }
        }
        onBpmProgress(bpmAnalysisDone, bpmAnalysisTotal, bpmAnalysisFound, bpmAnalysisRunning)
        refreshBpmSnapshots()
        pumpBpmWorkers()
        if (pendingBpmTracks.isEmpty() && bpmWorkers == 0) {
            bpmAnalysisRunning = false
            val averageMs = if (bpmAnalysisTotal == 0) 0 else bpmElapsedMsTotal / bpmAnalysisTotal
            AppLog.i(
                "SonicMixBpm",
                "scanSummary total=$bpmAnalysisTotal success=$bpmAnalysisFound tagHits=$bpmTagHits " +
                    "timeouts=$bpmTimeouts failures=$bpmFailures averageMs=$averageMs"
            )
            onBpmProgress(bpmAnalysisDone, bpmAnalysisTotal, bpmAnalysisFound, bpmAnalysisRunning)
        }
        publishPlayerState()
    }

    fun refreshBpmSnapshots() {
        onBpmSnapshotsChanged(bpmById.toMap(), bpmAnalyzing.toMap())
    }

    fun scheduleLoudnessAnalysis(items: List<Track>) {
        loudnessGeneration++
        loudnessJobs.toList().forEach { it.cancel() }
        loudnessJobs.clear()
        quickLoudnessJobs.values.toList().forEach { it.cancel() }
        quickLoudnessJobs.clear()
        pendingLoudnessTracks.clear()
        loudnessInFlight.clear()
        loudnessById.clear()
        quickLoudnessById.clear()
        loudnessBatch.clear()
        loudnessDone = 0
        loudnessCacheHits = 0
        loudnessSuccesses = 0
        loudnessAnalyzedSuccesses = 0
        loudnessFailures = 0
        loudnessDecodeMsTotal = 0L
        items.forEach { track ->
            val cached = loudnessStore.get(track)
            when {
                cached != null -> {
                    loudnessById[track.id] = cached
                    loudnessCacheHits++
                    loudnessSuccesses++
                    val cachedNorm = normalizationLogValues(track)
                    val cacheLine = "path=" + track.filePath + " sampleRate=" + cached.sampleRate + " channels=" + cached.channels + " pcmEncoding=" + cached.pcmEncoding + " lufs=" + cached.integratedLufs + " peak=" + cached.samplePeak + " appliedGain=" + cachedNorm.first + " limiterMaxCompressionDb=" + (cachedNorm.second ?: 0f) + " decodeMs=" + cached.decodeMs + " computeMs=0 totalMs=0 cacheHit=true status=ok"
                    Log.i("LoudnessPerf", cacheLine)
                    AppLog.i("LoudnessPerf", cacheLine)
                }
                hasReplayGainTag(track) -> {
                    loudnessSuccesses++
                    val n = normalizationLogValues(track)
                    val peak = track.replayGainTrackPeak ?: track.replayGainAlbumPeak ?: track.soundCheckPeak ?: "null"
                    val line = "path=" + track.filePath + " sampleRate=0 channels=0 pcmEncoding=tag lufs=null peak=" + peak + " appliedGain=" + n.first + " limiterMaxCompressionDb=" + (n.second ?: 0f) + " decodeMs=0 totalMs=0 source=tag status=ok"
                    Log.i("LoudnessPerf", line)
                    AppLog.i("LoudnessPerf", line)
                }
                else -> {
                    pendingLoudnessTracks.addLast(track)
                    loudnessBatch.add(track.id)
                }
            }
        }
        loudnessTotal = loudnessBatch.size
        setLoudnessProgress(loudnessDone, loudnessTotal)
        if (loudnessBatch.isEmpty()) logLoudnessScanSummary(items.size)
        pumpLoudnessWorkers()
    }

    private fun logLoudnessScanSummary(total: Int) {
        val hitRate = if (total == 0) 0.0 else loudnessCacheHits * 100.0 / total
        val averageDecodeMs = if (loudnessAnalyzedSuccesses == 0) 0.0 else loudnessDecodeMsTotal.toDouble() / loudnessAnalyzedSuccesses
        Log.i("LoudnessPerf", "scanSummary total=" + total + " success=" + loudnessSuccesses + " fail=" + loudnessFailures + " cacheHits=" + loudnessCacheHits + " cacheHitRate=" + String.format(java.util.Locale.US, "%.1f", hitRate) + "% averageDecodeMs=" + String.format(java.util.Locale.US, "%.1f", averageDecodeMs))
    }

    /**
     * Fast prefix estimate for the active/upcoming deck. Full scan measurement and
     * successful cache entries always win; this estimate is only a temporary fallback.
     */
    fun ensureQuickLoudness(track: Track) {
        if (hasReplayGainTag(track) || loudnessById.containsKey(track.id) ||
            quickLoudnessById.containsKey(track.id) || quickLoudnessJobs.containsKey(track.id)) return
        val cached = loudnessStore.get(track)
        if (cached != null) {
            loudnessById[track.id] = cached
            return
        }
        val generation = loudnessGeneration
        val job = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    withTimeoutOrNull(2_500L) {
                        LoudnessAnalyzer.analyze(
                            context, track.uri, track.filePath, track.durationMs,
                            prefixDurationMs = 12_000L,
                            minimumActiveSeconds = 2.0
                        )
                    }
                }
                if (generation == loudnessGeneration && result != null &&
                    result.integratedLufs in -65f..6f &&
                    result.samplePeak.isFinite() && result.samplePeak > 0f &&
                    !loudnessById.containsKey(track.id)) {
                    // Keep quick results separate: the full-scan queue must still process this track.
                    quickLoudnessById[track.id] = result
                    applyTrackNormalization(track)
                    AppLog.i(
                        "LoudnessPerf",
                        "path=" + track.filePath + " source=quick-prefix prefixMs=12000 lufs=" + result.integratedLufs + " peak=" + result.samplePeak + " status=accepted"
                    )
                } else if (result == null) {
                    AppLog.i("LoudnessPerf", "path=${track.filePath} uri=${track.uri} source=quick-prefix status=insufficient-or-timeout; retryable")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.w("LoudnessPerf", "path=${track.filePath} uri=${track.uri} source=quick-prefix status=failed: ${error.message}")
            } finally {
                if (quickLoudnessJobs[track.id] === currentCoroutineContext()[Job]) {
                    quickLoudnessJobs.remove(track.id)
                }
            }
        }
        quickLoudnessJobs[track.id] = job
    }

    private fun pumpLoudnessWorkers() {
        while (loudnessWorkers < 2 && pendingLoudnessTracks.isNotEmpty()) {
            val track = pendingLoudnessTracks.removeFirst()
            if (loudnessById.containsKey(track.id) || !loudnessInFlight.add(track.id)) continue
            launchLoudnessWorker(track, counted = true)
        }
    }

    private fun launchLoudnessWorker(track: Track, counted: Boolean) {
        val generation = loudnessGeneration
        if (counted) loudnessWorkers++
        val worker = scope.launch {
            try {
                val result = try {
                    withContext(Dispatchers.IO) {
                        withTimeoutOrNull(90000L) {
                            LoudnessAnalyzer.analyze(context, track.uri, track.filePath, track.durationMs)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w("LoudnessPerf", "analysis failed path=" + track.filePath, error)
                    null
                }
                if (generation == loudnessGeneration) {
                    if (result != null) {
                        loudnessStore.put(track, result)
                        loudnessById[track.id] = result
                        quickLoudnessById.remove(track.id)
                        loudnessSuccesses++
                        loudnessAnalyzedSuccesses++
                        loudnessDecodeMsTotal += result.decodeMs
                        // If this track is on a deck right now, move its gain to the measured value.
                        applyTrackNormalization(track)
                    } else {
                        // Failures are not persisted; later scans and playback may retry.
                        loudnessFailures++
                    }
                    if (loudnessBatch.remove(track.id)) {
                        loudnessDone++
                        setLoudnessProgress(loudnessDone, loudnessTotal)
                        if (loudnessDone >= loudnessTotal) logLoudnessScanSummary(currentTrackCount())
                        publishPlayerState()
                    }
                }
            } finally {
                if (generation == loudnessGeneration) loudnessInFlight.remove(track.id)
                if (counted) loudnessWorkers = (loudnessWorkers - 1).coerceAtLeast(0)
                loudnessJobs.remove(currentCoroutineContext()[Job])
                if (counted) pumpLoudnessWorkers()
            }
        }
        loudnessJobs.add(worker)
    }

    /** Starts at most two BPM decoders; each item has an independent hard timeout. */
    private fun pumpBpmWorkers() {
        while (bpmWorkers < 2 && pendingBpmTracks.isNotEmpty()) {
            val track = pendingBpmTracks.removeFirst()
            val generation = bpmGeneration
            bpmWorkers++
            val worker = scope.launch {
                val startedNs = System.nanoTime()
                var timedOut = false
                var noBeat = false
                var analysis: TrackBeatAnalysis? = null
                try {
                    analysis = try {
                        val completed = withContext(Dispatchers.IO) {
                            withTimeoutOrNull(45_000L) {
                                BpmAnalyzer.analyzeDetailed(context, track.uri, track.durationMs)
                                    .let { result -> true to result }
                            }
                        }
                        timedOut = completed == null
                        completed?.second
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w("SonicMixBpm", "Beat analysis failed path=${track.filePath}", error)
                        null
                    }

                    if (generation == bpmGeneration && analysis != null) {
                        val key = try {
                            withContext(Dispatchers.IO) {
                                withTimeoutOrNull(10_000L) { KeyAnalyzer.analyze(context, track.uri, track.durationMs) }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Log.w("SonicMixKey", "Key analysis failed path=${track.filePath}", error)
                            null
                        }
                        if (key != null) analysis = analysis!!.copy(keyIndex = key.keyIndex, keyConfidence = key.confidence)
                    }

                    if (generation == bpmGeneration) {
                        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                        if (analysis == null && elapsedMs >= 34_000L) timedOut = true
                        bpmElapsedMsTotal += elapsedMs
                        if (timedOut) bpmTimeouts++
                        if (analysis == null) {
                            bpmFailures++
                            bpmById.remove(track.id)
                            val miss = TrackBeatAnalysis(
                                bpm = 0.0,
                                beatPeriodMs = 0.0,
                                firstBeatMs = 0.0,
                                outroStartMs = null,
                                energyDropStartMs = null,
                                confidence = 0f,
                                lateBeatPeriodMs = 0.0,
                                lateAnchorMs = 0.0,
                                lateAnchorBeatIndex = 0,
                                introSilenceMs = 0L,
                            )
                            // Timeouts and decode failures are transient: keep the miss in memory only,
                            // so the next scan retries instead of being stuck on a cached failure.
                            beatAnalysisById[track.id] = miss
                        } else {
                            beatAnalysisById[track.id] = analysis!!
                            if (analysis!!.bpm in 60.0..180.0 && analysis!!.confidence >= 0.10f) {
                                bpmById[track.id] = analysis!!.bpm.roundToInt()
                                bpmAnalysisFound++
                                if (analysis!!.confidence in 0.59f..0.61f) bpmTagHits++
                            } else {
                                bpmById.remove(track.id)
                                noBeat = true
                                bpmFailures++
                            }
                            // The existing decoder intentionally accepts either a complete grid
                            // or bpm=0 energy-only records. A tag-only BPM has no grid by design,
                            // so keep it in memory and re-read the cheap tag on the next scan.
                            if (analysis!!.beatPeriodMs > 0.0 || analysis!!.bpm <= 0.0) {
                                runCatching { writeBeatCache(track, analysis!!) }
                                    .onFailure { AppLog.w("SonicMixBpm", "failed to persist path=${track.filePath}: ${it.message}") }
                            }
                        }
                        bpmAnalyzing[track.id] = false
                        bpmAnalysisDone = (bpmAnalysisDone + 1).coerceAtMost(bpmAnalysisTotal)
                        AppLog.i(
                            "SonicMixBpm",
                            "path=${track.filePath} uri=${track.uri} source=${if (analysis == null) "none" else if (analysis!!.confidence in 0.59f..0.61f) {
                                if (analysis!!.beatPeriodMs > 0.0) "tag+full-grid" else "tag-only"
                            } else "full"} " +
                                "sampleRate=see-analyzer-log channels=see-analyzer-log pcmEncoding=see-analyzer-log elapsedMs=${elapsedMs} " +
                                "bpm=${analysis?.bpm ?: 0.0} confidence=${analysis?.confidence ?: 0f} " +
                                "result=${if (timedOut) "timeout" else if (analysis == null) "decode-fail" else if (noBeat || analysis!!.bpm <= 0.0) "no-beat" else "ok"}"
                        )
                        refreshBpmSnapshots()
                        if (shouldRebuildSmartQueue()) rebuildSmartQueue()
                        onBpmProgress(bpmAnalysisDone, bpmAnalysisTotal, bpmAnalysisFound, bpmAnalysisRunning)
                        publishPlayerState()
                    }
                } finally {
                    bpmWorkerJobs.remove(currentCoroutineContext()[Job])
                    if (generation == bpmGeneration) {
                        // A cancellation caused by a new generation must not mutate its counters.
                        bpmWorkers = (bpmWorkers - 1).coerceAtLeast(0)
                        if (pendingBpmTracks.isEmpty() && bpmWorkers == 0) {
                            bpmAnalysisRunning = false
                            val averageMs = if (bpmAnalysisTotal == 0) 0 else bpmElapsedMsTotal / bpmAnalysisTotal
                            AppLog.i(
                                "SonicMixBpm",
                                "scanSummary total=${bpmAnalysisTotal} success=${bpmAnalysisFound} tagHits=${bpmTagHits} " +
                                    "timeouts=${bpmTimeouts} failures=${bpmFailures} averageMs=${averageMs}"
                            )
                        }
                        onBpmProgress(bpmAnalysisDone, bpmAnalysisTotal, bpmAnalysisFound, bpmAnalysisRunning)
                        publishPlayerState()
                        pumpBpmWorkers()
                    }
                }
            }
            bpmWorkerJobs.add(worker)
        }
    }

    fun cancelPendingWork(onBpmGenerationInvalidated: () -> Unit) {
        bpmGeneration++
        onBpmGenerationInvalidated()
        pendingBpmTracks.clear()
        bpmWorkerJobs.toList().forEach { it.cancel() }
        bpmWorkerJobs.clear()
        loudnessGeneration++
        quickLoudnessJobs.values.toList().forEach { it.cancel() }
        quickLoudnessJobs.clear()
        pendingLoudnessTracks.clear()
        loudnessJobs.toList().forEach { it.cancel() }
        loudnessJobs.clear()
    }
}
