package com.sonicmix

import com.sonicmix.library.PlaylistTransitions
import com.sonicmix.library.TransitionStyle
import com.sonicmix.ui.Favorites
import com.sonicmix.playback.AnalysisCoordinator
import android.content.Context
import android.database.ContentObserver
import android.media.MediaScannerConnection
import android.provider.MediaStore
import java.io.File
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.*
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.sonicmix.audio.AudioTuning
import com.sonicmix.audio.PlaybackAudioRouter
import com.sonicmix.library.MusicScanner
import com.sonicmix.library.MusicArchiver
import com.sonicmix.library.MusicLibraryStore
import com.sonicmix.library.Track
import com.sonicmix.library.TrackBeatAnalysis
import com.sonicmix.library.ChorusCandidate
import com.sonicmix.library.ChorusToChorusAnalyzer
import java.util.concurrent.ConcurrentHashMap
import com.sonicmix.library.LyricsRepository
import com.sonicmix.library.LyricsSourceMode
import com.sonicmix.library.VocalEnd
import com.sonicmix.library.VocalDetector
import com.sonicmix.playback.MediaCodecDeck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.roundToInt
import kotlin.math.pow

/** Prepare lyrics while the current track is still playing; all decode/network work stays off Main. */
internal fun PlaybackController.prepareChorusCandidate(track: Track) {
    if (!chorusToChorusEnabled || chorusCandidates.containsKey(track.id) ||
        track.id in chorusAnalysisAttempted || !chorusAnalysisInFlight.add(track.id)
    ) return
    val beat = beatAnalysisById[track.id]
    if (beat == null || beat.chorusStartMs == null) {
        chorusAnalysisInFlight.remove(track.id)
        return
    }
    chorusAnalysisAttempted.add(track.id)
    activityScope.launch {
        try {
            val candidate = withContext(Dispatchers.IO) {
                ChorusToChorusAnalyzer.analyze(ctx, track, beat)
            }
            if (candidate != null && candidate.confidence >= 0.70f) {
                chorusCandidates[track.id] = candidate
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLog.w("高潮接高潮", "track=${track.title} lyric analysis failed: ${error.message}")
        } finally {
            chorusAnalysisInFlight.remove(track.id)
        }
    }
}

internal fun PlaybackController.buildChorusToChorusPlan(
    current: Track,
    next: Track,
    fallback: AutoMixPlan
): AutoMixPlan {
    // 相同歌词的人声重叠优先于副歌接副歌。
    buildLyricEchoPlan(current, next, fallback)?.let { return it }
    fun reject(reason: String): AutoMixPlan {
        val stableReason = reason.substringBefore(" ratio=").substringBefore(" timeMs=")
        val key = "${current.id}:${next.id}:$stableReason"
        if (lastChorusDecisionLogKey != key) {
            lastChorusDecisionLogKey = key
            AppLog.i("高潮接高潮", "out=${current.title} in=${next.title} result=fallback reason=$reason")
        }
        return fallback
    }
    if (!chorusToChorusEnabled || fallback.transitionMode == "vocal_cut" ||
        fallback.transitionMode == "custom") return fallback
    val outgoing = reliableBeatAnalysis(current) ?: return reject("旧歌节拍置信度不足")
    val incoming = reliableBeatAnalysis(next) ?: return reject("新歌节拍置信度不足")
    val candidate = chorusCandidates[next.id] ?: return reject("副歌歌词候选尚未就绪")
    if (outgoing.confidence < 0.30f || incoming.confidence < 0.30f ||
        outgoing.phraseConfidence < 0.18f || candidate.confidence < 0.70f
    ) return reject("副歌或节拍置信度不足")
    val speedDifference = kotlin.math.abs(fallback.speedRatio - 1f)
    if (speedDifference > 0.06f) return reject("速度差${"%.1f".format(speedDifference * 100f)}% 超过 6%")
    // 优先 8 小节（副歌前铺 4 小节）；慢歌放不下就用 4 小节。
    val beats = if (outgoing.lateBeatPeriodMs * 32 <= MIX_MAX_OVERLAP_MS) 32 else 16
    val barsBeforeHandoff = beats / 8
    val duration = (outgoing.lateBeatPeriodMs * beats).toLong()
    if (duration < 4_000L || duration > MIX_MAX_OVERLAP_MS) {
        return reject("过渡时长超出安全范围 durationMs=$duration")
    }
    val endLimit = minOf(
        edgesOf(current)?.soundEndMs ?: current.durationMs,
        current.durationMs - MIX_TAIL_GUARD_MS
    ).coerceAtLeast(0L)
    val start = outgoing.prevBarTimeMs((endLimit - duration).toDouble())
    if (deck(activeDeck).estimatedPlaybackPositionMs() > start.toLong() + 250L) {
        return reject("实时复核时已错过预定切入点")
    }
    if (start < current.durationMs / 2.0 || start + duration > endLimit + 1.0) {
        return reject("旧歌尾部空间不足")
    }

    val pairKey = "${current.id}:${next.id}"
    val position = deck(activeDeck).estimatedPlaybackPositionMs()
    if (position < start.toLong() - 6_000L) chorusEnergyRatioByPair.remove(pairKey)
    val energyRatio = chorusEnergyRatioByPair[pairKey] ?: run {
        val energy = liveEnergyByDeck[activeDeck]
        val ratio = if (energy.peakRms > 1e-5f) energy.currentRms / energy.peakRms else 0f
        // 离切入点还远时先按通过处理，到点前 6 秒再定。
        if (position >= start.toLong() - 6_000L) chorusEnergyRatioByPair[pairKey] = ratio
        ratio
    }
    if (position >= start.toLong() - 6_000L && energyRatio < CHORUS_MIN_ENERGY_RATIO) {
        return reject("旧歌结尾能量不够高 ratio=${"%.3f".format(energyRatio)}")
    }

    val energyChorus = incoming.chorusStartMs ?: return reject("新歌缺少能量副歌候选")
    if (kotlin.math.abs(candidate.startMs - energyChorus) >
        (incoming.beatPeriodMs * 32.0).toLong().coerceAtLeast(8_000L)
    ) return reject("歌词重复段与能量副歌不一致")
    val chorusBeat = incoming.nearestBeatIndex(candidate.startMs.toDouble())
    val chorusDownbeatIndex = chorusBeat - Math.floorMod(chorusBeat - incoming.barOffsetBeats, 4)
    val chorusDownbeat = incoming.beatTimeMs(chorusDownbeatIndex)
    val swapCenter = duration / 2L
    val wantedTarget = chorusDownbeat - swapCenter * fallback.tempoSpeed
    val target = incoming.prevBarTimeMs(wantedTarget)
    if (target < 0.0 || target > next.durationMs / 2.0 ||
        kotlin.math.abs((chorusDownbeat - target) - swapCenter * fallback.tempoSpeed) >
            incoming.beatPeriodMs * 1.5
    ) return reject("新歌副歌前没有足够的四小节定位空间")

    lastChorusDecisionLogKey = "${current.id}:${next.id}:accepted"
    AppLog.i(
        "高潮接高潮",
        "out=${current.title} in=${next.title} outroRmsRatio=${"%.3f".format(energyRatio)} " +
            "chorusMs=${chorusDownbeat.toLong()} lyricMs=${candidate.startMs} " +
            "lyricConfidence=${"%.3f".format(candidate.confidence)} speedDiff=${"%.2f".format(speedDifference * 100f)}% " +
            "barsBefore=$barsBeforeHandoff transitionMs=$duration bassHandoffMs=$swapCenter result=accepted evidence=${candidate.evidence}"
    )
    return AutoMixPlan(
        startPositionMs = start.toLong().coerceIn(0L, current.durationMs),
        durationMs = duration,
        targetStartMs = target.toLong().coerceIn(0L, next.durationMs / 2L),
        tempoSpeed = fallback.tempoSpeed,
        outgoingTempoSpeed = fallback.outgoingTempoSpeed,
        beatCount = beats,
        bassSwapCenterMs = swapCenter,
        bassSwapHalfWidthMs = (outgoing.lateBeatPeriodMs * 0.5).toLong(),
        transitionMode = "chorus_to_chorus",
        transitionReason = "旧歌尾部能量接近峰值；同步歌词重复验证副歌；副歌首拍对齐低频交接",
        speedRatio = fallback.speedRatio,
        dspProfile = 3
    )
}

/**
 * Fast prefix estimate for the active/upcoming deck. Full scan measurement and
 * successful cache entries always win; this estimate is only a temporary fallback.
 */

/** Starts at most two BPM decoders; queued tracks do not each create a waiting coroutine. */
