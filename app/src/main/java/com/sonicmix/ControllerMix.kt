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

internal fun PlaybackController.fitLatePlan(plan: AutoMixPlan, positionMs: Long): AutoMixPlan {
    if (plan.beatCount > 0 || plan.transitionMode == "vocal_cut") return plan
    val late = positionMs + LATE_PREP_ALLOWANCE_MS - plan.startPositionMs
    if (late <= 0L) return plan
    val duration = (plan.durationMs - late).coerceAtLeast(minOf(LATE_PREP_ALLOWANCE_MS, plan.durationMs))
    val cut = plan.durationMs - duration
    return plan.copy(
        startPositionMs = plan.startPositionMs + cut,
        durationMs = duration,
        targetStartMs = if (plan.alignEnter) plan.targetStartMs + cut else plan.targetStartMs,
        bassSwapCenterMs = if (plan.bassSwapCenterMs > 0L)
            (plan.bassSwapCenterMs - cut).coerceAtLeast(duration / 2) else 0L
    )
}

internal fun PlaybackController.beginMix(manual: Boolean) {
    if (!isPlaying || currentIndex !in tracks.indices || isMixing || mixPreparing) return
    val current = tracks.getOrNull(currentIndex) ?: return
    val nextIndex = nextTrackIndex() ?: return
    val next = tracks.getOrNull(nextIndex) ?: return
    cancelTempoGlide(resetRatio = true)
    mixTargetDeck = 1 - activeDeck
    val targetDeck = mixTargetDeck
    val currentId = current.id
    val basePlan = if (playbackMode == PlaybackMode.SMART_DJ) {
        buildAutoMixPlan(current, next)
    } else {
        buildStandardTransitionPlan(current, next)
    }
    // A user-triggered/manual transition must never jump into a chorus.
    val chosenPlan = if (!manual && playbackMode == PlaybackMode.SMART_DJ) {
        buildChorusToChorusPlan(current, next, basePlan)
    } else basePlan
    val plan = fitLatePlan(chosenPlan, deck(activeDeck).estimatedPlaybackPositionMs())
    mixPreparing = true
    mixPreparationJob?.cancel()
    val preparationGeneration = ++mixPreparationGeneration
    mixPreparationJob = activityScope.launch {
        var actualTargetStartMs = plan.targetStartMs
        try {
            // Rebuild the incoming Deck so its ring starts at the detected first beat
            // and pre-buffered unity-speed PCM cannot bypass WSOLA.
            deck(targetDeck).stop()
            deck(targetDeck).setTimeStretchRatio(plan.tempoSpeed)
            audioEngine.setDeckGain(targetDeck, 0f)
            assignDeckTrack(targetDeck, next)
            deck(targetDeck).start(next.uri, plan.targetStartMs) {
                actualTargetStartMs = 0L
                status = "下一首首拍定位失败 · 已从头预载"
            }
            val primed = audioEngine.awaitDeckReady(targetDeck, minBufferMs = 120, maxWaitMs = 1_500L)
            if (preparationGeneration != mixPreparationGeneration || !primed || !isPlaying || currentIndex !in tracks.indices ||
                tracks[currentIndex].id != currentId || nextTrackIndex() != nextIndex
            ) {
                deck(targetDeck).stop()
                deck(targetDeck).setTimeStretchRatio(1f)
                if (preparationGeneration == mixPreparationGeneration && !primed &&
                    isPlaying && currentIndex in tracks.indices && tracks[currentIndex].id == currentId &&
                    nextTrackIndex() == nextIndex
                ) {
                    // A transient decoder/ring-buffer delay must not permanently disable
                    // transitions for this track. Let the tick retry after a short cooldown.
                    mixRetryAfterElapsedMs = SystemClock.elapsedRealtime() + MIX_PREP_RETRY_DELAY_MS
                    status = "AutoMix 预载稍慢 · 正在重试"
                    AppLog.w("自动混音", "下一首预载未就绪，${MIX_PREP_RETRY_DELAY_MS}ms 后重试")
                }
                return@launch
            }

            updatePlaybackPosition()
            val remainingNow = (current.durationMs - positionMs).coerceAtLeast(0L)
            if (remainingNow < 500L) {
                deck(targetDeck).stop()
                deck(targetDeck).setTimeStretchRatio(1f)
                manualOverrideForTrack = true
                return@launch
            }
            isMixing = true
            mixLabelIndex = -1
            mixCompleted = false
            // The Deck is prepared several seconds before the scheduled fade.
            // Keep the planned start so preparation latency cannot push the
            // transition beyond the outgoing track's end.
            val outgoingTimelinePosition = deck(activeDeck).estimatedPlaybackPositionMs()
                .coerceIn(0L, current.durationMs)
            mixStartPosition = max(plan.startPositionMs, outgoingTimelinePosition)
            var beats = plan.beatCount
            var durationMs = plan.durationMs
            var transitionMode = plan.transitionMode
            var transitionReason = plan.transitionReason
            val filterSweepEnabled = audioPrefs.getBoolean("transition_filter_sweep_enabled", false)
            // The switch gates only the optional transition filter sweep; all mix timing/gain logic stays unchanged.
            var dspProfile = if (filterSweepEnabled) plan.dspProfile else 0
            var swapCenterMs = plan.bassSwapCenterMs
            var swapHalfMs = plan.bassSwapHalfWidthMs
            val grid = reliableBeatAnalysis(current)
            if (beats > 0 && grid != null && mixStartPosition - plan.startPositionMs > LATE_START_TOLERANCE_MS) {
                // 预载晚了：不能从半拍处开混，顺延到旧歌的下一个小节线，剩余长度不够就缩短拍数。
                val bar = grid.nextBarTimeMs(mixStartPosition.toDouble())
                val end = minOf(
                    edgesOf(current)?.soundEndMs ?: current.durationMs,
                    current.durationMs - MIX_TAIL_GUARD_MS
                )
                val fit = intArrayOf(32, 16, 8, 4).firstOrNull {
                    it <= beats && bar + grid.lateBeatPeriodMs * it <= end + 1.0
                }
                if (fit != null) {
                    mixStartPosition = bar.toLong()
                    beats = fit
                    durationMs = (grid.lateBeatPeriodMs * fit).toLong()
                    swapCenterMs = durationMs / 2
                    swapHalfMs = (grid.lateBeatPeriodMs * 0.5).toLong()
                    AppLog.i("自动混音", "预载较晚，已顺延到下一小节：起点=${mixStartPosition}ms，过渡=${fit}拍")
                } else {
                    beats = 0
                    swapCenterMs = 0L
                    swapHalfMs = 0L
                    transitionMode = "smooth_fade"
                    transitionReason = "预载延迟后已无完整小节，降级为平滑淡化"
                    dspProfile = 0
                    AppLog.w("自动混音", "预载延迟后已无完整小节，改用平滑淡化")
                }
            }
            val outgoingMediaDistanceMs = (mixStartPosition - outgoingTimelinePosition).coerceAtLeast(0L)
            val outgoingGlideMediaMs = if (
                plan.outgoingTempoSpeed != 1f && outgoingMediaDistanceMs >= 500L
            ) outgoingMediaDistanceMs.coerceAtMost(4_000L) else 0L
            val outgoingGlideAverageRatio = (1f + plan.outgoingTempoSpeed) * 0.5f
            val outgoingGlideDurationMs = if (outgoingGlideMediaMs > 0L) {
                (outgoingGlideMediaMs / outgoingGlideAverageRatio).toLong().coerceAtLeast(1L)
            } else 0L
            if (outgoingGlideDurationMs > 0L) {
                startTempoGlide(
                    deckIndex = activeDeck,
                    trackId = currentId,
                    from = 1f,
                    to = plan.outgoingTempoSpeed,
                    durationMs = outgoingGlideDurationMs,
                    preMix = true
                )
            }
            // 来不及让旧歌滑到中间速度时，由新歌一方承担全部变速，否则两边拍点会越走越开。
            var incomingSpeed = plan.tempoSpeed
            if (outgoingGlideMediaMs == 0L && plan.outgoingTempoSpeed != 1f) {
                incomingSpeed = (plan.tempoSpeed / plan.outgoingTempoSpeed).coerceIn(0.94f, 1.06f)
                deck(targetDeck).setTimeStretchRatio(incomingSpeed)
            }
            if (beats == 0 && transitionMode == plan.transitionMode && transitionMode != "vocal_cut") {
                val end = plan.startPositionMs + plan.durationMs
                val fitted = (end - mixStartPosition)
                    .coerceAtLeast(minOf(LATE_PREP_ALLOWANCE_MS, plan.durationMs))
                if (fitted < durationMs) {
                    if (swapCenterMs > 0L) {
                        swapCenterMs = (swapCenterMs - (durationMs - fitted)).coerceAtLeast(fitted / 2)
                    }
                    durationMs = fitted
                }
            }
            mixTargetBaseMs = actualTargetStartMs
            mixRetryAfterElapsedMs = 0L
            mixDurationMs = durationMs.coerceAtMost((current.durationMs - mixStartPosition).coerceAtLeast(1L)).coerceAtLeast(1L)
            AppLog.i(
                "自动混音",
                "过渡准备完成：曲目=${current.title}，策略=${plan.strategy}，曲风家族=${plan.strategyFamily}，评分=${"%.1f".format(java.util.Locale.US, plan.strategyScore)}，" +
                    "当前位置=${positionMs}ms，计划起点=${plan.startPositionMs}ms，实际起点=${mixStartPosition}ms，" +
                    "时长=${mixDurationMs}ms，能量下降点=${beatAnalysisById[current.id]?.energyDropStartMs}ms"
            )
            mixTempoSpeed = incomingSpeed
            AppLog.i(
                "自动混音",
                "开始执行过渡：策略=${plan.strategy}，曲风家族=${plan.strategyFamily}，评分=${"%.1f".format(java.util.Locale.US, plan.strategyScore)}，" +
                    "起点=${mixStartPosition}ms，时长=${mixDurationMs}ms，模式=$transitionMode，拍数=$beats，" +
                    "速度比=${"%.4f".format(java.util.Locale.US, plan.speedRatio)}，滤波扫频开关=$filterSweepEnabled，" +
                    "实际滤波方案=$dspProfile，原因=$transitionReason，新歌切入点=${actualTargetStartMs}ms"
            )
            val outputRate = audioEngine.outputSampleRate().coerceAtLeast(1)
            // 先按变速曲线积分出到达旧歌目标媒体位置所需的墙钟时间，再映射到输出帧。
            // smoothstep 的平均倍率为首尾倍率的均值；渐变结束后的剩余距离按目标倍率折算。
            val mediaAfterGlideMs = (outgoingMediaDistanceMs - outgoingGlideMediaMs).coerceAtLeast(0L)
            val wallDelayMs = if (outgoingGlideDurationMs > 0L) {
                outgoingGlideDurationMs +
                    (mediaAfterGlideMs / plan.outgoingTempoSpeed.coerceAtLeast(0.01f)).toLong()
            } else {
                outgoingMediaDistanceMs
            }
            val framesUntilFade = wallDelayMs * outputRate / 1_000L
            val scheduledStartFrame = audioEngine.outputFrames() + framesUntilFade
            mixTargetAnchorFrames = scheduledStartFrame
            deckBPositionMs = mixTargetBaseMs
            // Both decks are unity at the mixer input; native DSP owns the direction
            // and the per-sample gains. The incoming ring is not consumed before this frame.
            audioEngine.setDeckGain(activeDeck, 1f)
            audioEngine.setDeckGain(targetDeck, 1f)
            // 每次过渡都写一遍，避免沿用上一次的状态；降级为平滑淡化时不双唱。
            val duet = plan.duet
            audioEngine.setVocalBlend(duet)
            val curve = chooseTransitionCurve(
                mode = transitionMode,
                duet = duet,
                // 预载晚了导致拍数缩到 16 以下时，不再晚进场。
                lateEntry = plan.lateEntry && beats >= 16,
                beats = beats,
                outgoing = edgesOf(current),
                incoming = edgesOf(next),
                outStartMs = mixStartPosition,
                inStartMs = actualTargetStartMs,
                durationMs = mixDurationMs
            )
            audioEngine.setCurve(curve.id)
            // 开关打开且节拍锁定时，用对拍滤波过渡（4 短、5 标准、6 扩展、7 长）。
            if (dspProfile != 0 && beats > 0) {
                // 按 And-Mix 的曲风策略家族选对应滤波形态；用户关闭开关时上面已强制置 0。
                dspProfile = when (plan.strategyFamily) {
                    "dance" -> if (beats >= 32) 7 else 5
                    "filtered_crossfade" -> 6
                    "hip_hop" -> 4
                    "pop" -> if (beats >= 16) 5 else 4
                    else -> when {
                        beats <= 8 -> 4
                        beats >= 32 -> 7
                        transitionMode == "long_mix" -> 6
                        else -> 5
                    }
                }
            }
            AppLog.i("自动混音", "本次实际使用的滤波方案：$dspProfile")
            AppLog.i("自动混音", "本次过渡曲线：${curve.name}（编号=${curve.id}）")
            audioEngine.setTransition(
                scheduledStartFrame,
                (mixDurationMs * outputRate / 1_000L).coerceAtLeast(1L),
                activeDeck,
                // 低频交接对所有过渡都启用：即使节拍没对齐，旧歌低频先留、新歌低频后进，也能避免两条低音线叠在一起发糊。
                bassSwap = plan.bassSwap,
                // 节拍锁定的过渡把交接点压在下拍上（卡点）；其余情况为 0，混音器用默认的“中点 ± 5%”。
                bassSwapCenterFrames = swapCenterMs * outputRate / 1_000L,
                bassSwapHalfWidthFrames = swapHalfMs * outputRate / 1_000L,
                dspProfile = dspProfile
            )
            status = when {
                manual -> "手动节拍过渡"
                transitionMode == "custom" -> "歌单过渡"
                transitionMode == "vocal_cut" -> "AutoMix · 直接切入"
                plan.tempoSpeed != 1f -> "AutoMix · 节拍匹配（轻微变速）"
                beats > 0 -> "AutoMix · $beats 拍节拍过渡"
                else -> "AutoMix · 平滑交叉淡化"
            }
            audioEngine.setPaused(false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            deck(targetDeck).setTimeStretchRatio(1f)
            if (preparationGeneration == mixPreparationGeneration && isPlaying && currentIndex in tracks.indices &&
                tracks[currentIndex].id == currentId && nextTrackIndex() == nextIndex
            ) {
                mixRetryAfterElapsedMs = SystemClock.elapsedRealtime() + MIX_PREP_RETRY_DELAY_MS
                status = "AutoMix 准备失败 · 正在重试"
                AppLog.w("自动混音", "下一首预载失败，稍后重试：${error.message ?: error.javaClass.simpleName}")
            }
            AppLog.e("自动混音", "准备下一首音轨失败：${error.message ?: error.javaClass.simpleName}\n${Log.getStackTraceString(error).take(4000)}")
        } finally {
            if (preparationGeneration == mixPreparationGeneration) {
                mixPreparing = false
                mixPreparationJob = null
            }
        }
    }
}

/**
 * 过渡过半（新歌已明显盖过旧歌）时，把标题/封面/时长/进度/通知切到下一首，
 * 不再等整段淡入淡出结束才换标签。只改“展示”，音频与 finishMix 的收尾逻辑不变。
 */
internal fun PlaybackController.flipMixLabel() {
    val idx = nextTrackIndex() ?: return
    if (idx !in tracks.indices) return
    mixLabelIndex = idx
    AppLog.i("切歌", "过渡已过半，界面切换显示下一首：#$idx ${tracks[idx].title}")
    loadArtwork(tracks[idx])
    syncMedia(forceState = true)
    publishPlayerState()
}

/** 过渡被取消（拖动进度）时，把展示切回仍在播放的当前曲目。 */
internal fun PlaybackController.cancelMixLabel() {
    if (mixLabelIndex < 0) return
    mixLabelIndex = -1
    tracks.getOrNull(currentIndex)?.let { loadArtwork(it) }
    syncMedia(forceState = true)
}

internal fun PlaybackController.finishMix() {
    if (!isMixing) return
    val nextIndex = nextTrackIndex() ?: run {
        isMixing = false
        mixLabelIndex = -1
        deck(mixTargetDeck).stop()
        deck(mixTargetDeck).setTimeStretchRatio(1f)
        audioEngine.setCrossfade(0f, false)
        audioEngine.setDeckGain(activeDeck, 1f)
        audioEngine.setDeckGain(mixTargetDeck, 0f)
        manualOverrideForTrack = true
        return
    }
    val oldDeck = activeDeck
    activeDeck = mixTargetDeck
    audioEngine.setActiveDeck(activeDeck)
    audioEngine.setCrossfade(0f, false)
    val outputFrames = audioEngine.outputFrames()
    val latencyFrames = audioEngine.outputLatencyFrames()
    val sampleRate = audioEngine.outputSampleRate().coerceAtLeast(1)
    // The decoder timeline includes PCM still queued for output. Subtract that
    // remainder and hardware latency to preserve the audible position at handoff.
    // 不在这里把速度复位：过渡期间新歌一直锁在旧歌的速度上，下面用 startTempoGlide 平滑回正。
    val consumedPositionMs = deck(activeDeck).estimatedPlaybackPositionMs()
    val incomingPositionMs = (consumedPositionMs - latencyFrames * 1_000L / sampleRate).coerceAtLeast(0L)
    positionAnchorFrames = (outputFrames - latencyFrames).coerceAtLeast(0L)
    positionBaseMs = incomingPositionMs
    positionMs = incomingPositionMs
    deckBPositionMs = 0L
    onTrackChanged(tracks[nextIndex], nextIndex, "auto-mix", progressOriginMs = 0L)
    isMixing = false
    mixLabelIndex = -1
    manualOverrideForTrack = false
    mixCompleted = true
    deck(oldDeck).setTimeStretchRatio(1f)
    deck(oldDeck).stop()
    audioEngine.setDeckGain(oldDeck, 0f)
    audioEngine.setDeckGain(activeDeck, 1f)
    status = "无感过渡完成 · 已切换至下一首"
    AppLog.i("自动混音", "过渡完成：${tracks[nextIndex].title} 已接管播放，旧 Deck 已停止")
    val tempoDeviation = kotlin.math.abs(mixTempoSpeed - 1f)
    startTempoGlide(
        deckIndex = activeDeck,
        trackId = tracks[nextIndex].id,
        from = mixTempoSpeed,
        durationMs = (4_000f + tempoDeviation * 100f * 1_500f).toLong().coerceAtMost(12_000L)
    )
    loadUpcoming()
}
