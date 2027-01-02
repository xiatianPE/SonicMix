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

internal fun PlaybackController.reliableBeatAnalysis(track: Track): TrackBeatAnalysis? =
    beatAnalysisById[track.id]?.takeIf {
        it.confidence >= 0.20f && it.bpm in 60.0..180.0 && it.beatPeriodMs > 0.0
    }

/**
 * 统一的过渡规划：
 * - 节拍可锁定（两首歌网格可信且速度可对齐）：起点和终点都压在旧歌小节线上，时长取整小节拍数
 *   （32/16/8/4 拍），重叠可以比普通淡化更久；低频交接落在中段最近的下拍上，旧歌低音在下拍“让位”、新歌低音在下拍“接棒”。
 * - 否则（网格不可信 / 速度差太大，强行对拍只会打架）：退回一次平滑的等功率淡化，不做任何变速。
 */
private fun chooseGenreDspProfile(
    current: Track,
    next: Track,
    duet: Boolean,
    transitionMode: String
): Int {
    if (duet) return 0
    val outgoing = current.genres.map { it.trim().lowercase(java.util.Locale.ROOT) }.toSet()
    val incoming = next.genres.map { it.trim().lowercase(java.util.Locale.ROOT) }.toSet()
    // Missing metadata is not a reason to guess: retain the established mode-based behavior.
    if (outgoing.isEmpty() || incoming.isEmpty()) {
        return if (transitionMode == "long_mix") 2 else 1
    }
    val shared = outgoing.intersect(incoming)
    val dance = setOf("electronic", "house", "techno", "trance", "dubstep",
        "drum & bass", "dance", "disco", "synth pop")
    val bassDriven = setOf("hip-hop", "trap", "funk", "r&b", "rock",
        "metal", "punk", "alternative rock")
    val acoustic = setOf("jazz", "classical", "folk", "country", "acoustic",
        "ambient", "soundtrack", "instrumental")
    return when {
        shared.any { it in dance } -> if (transitionMode == "long_mix") 2 else 1
        shared.any { it in bassDriven } -> 1
        shared.any { it in acoustic } -> 3
        // Different or broad genres use the gentler handoff profile.
        else -> 3
    }
}

private data class BeatMatchedFamily(
    val key: String,
    val label: String,
    val incomingMinBars: Int
)

private data class TransitionStrategyDecision(
    val key: String,
    val label: String,
    val score: Float,
    val reason: String
)

/**
 * 按本地曲风标签做保守映射。And-Mix 的原始 Apple Music 数字曲风表并未公开，
 * 因此这里只映射明确可识别的文字标签，不把未知标签误判成某个专用流派。
 */
private fun classifyBeatMatchedFamily(current: Track, next: Track): BeatMatchedFamily {
    fun tags(track: Track) = track.genres.map {
        it.trim().lowercase(java.util.Locale.ROOT).replace(Regex("[^a-z0-9]+"), "")
    }.filter { it.isNotEmpty() }.toSet()
    val outgoing = tags(current)
    val incoming = tags(next)
    val all = outgoing + incoming
    val dance = setOf("electronic", "house", "techno", "trance", "dubstep", "drumandbass", "dance", "disco", "synthpop")
    val hipHop = setOf("hiphop", "rap", "trap")
    val pop = setOf("pop", "kpop", "jpop", "mandopop", "cpop")
    val filtered = setOf("rock", "alternativerock", "alternative", "indie", "indierock", "rnb", "funk", "soul", "disco")
    return when {
        all.any { it in dance } -> BeatMatchedFamily("dance", "舞曲节拍匹配", 16)
        all.any { it in hipHop } -> BeatMatchedFamily("hip_hop", "嘻哈节拍匹配", 9)
        outgoing.any { it in pop } && incoming.any { it in pop } ->
            BeatMatchedFamily("pop", "流行节拍匹配", 9)
        (outgoing.any { it in pop } || incoming.any { it in pop }) ->
            BeatMatchedFamily("filtered_crossfade", "流行与其他曲风滤波交叉淡化", 16)
        outgoing.isNotEmpty() && incoming.isNotEmpty() && (outgoing + incoming).any { it in filtered } ->
            BeatMatchedFamily("filtered_crossfade", "滤波交叉淡化", 16)
        else -> BeatMatchedFamily("general", "通用节拍匹配", 1)
    }
}

private fun chooseTransitionStrategy(
    locked: Boolean,
    phraseConfidence: Float,
    hasSectionCue: Boolean,
    outgoingAnalysis: TrackBeatAnalysis?,
    vocalEndMs: Long?,
    earliestStartMs: Long,
    soundEndMs: Long
): TransitionStrategyDecision {
    if (locked) {
        return TransitionStrategyDecision("beat_matched", "节拍匹配", 100f, "两首歌的节拍网格和速度关系满足锁定条件")
    }
    val smartScore = if (phraseConfidence >= 0.18f && hasSectionCue) {
        (phraseConfidence * 100f) +
            (if ((outgoingAnalysis?.phraseConfidence ?: 0f) >= 0.18f) 8f else 0f) +
            (if (!outgoingAnalysis?.phraseBoundariesMs.isNullOrEmpty()) 6f else 0f)
    } else 0f
    val drop = outgoingAnalysis?.energyDropStartMs
    val deadAirScore = if (drop != null && drop in earliestStartMs..soundEndMs &&
        (vocalEndMs != null || drop >= soundEndMs - 20_000L)
    ) {
        (55f + ((drop - earliestStartMs).toFloat() / (soundEndMs - earliestStartMs).coerceAtLeast(1L) * 20f))
            .coerceIn(55f, 75f)
    } else 0f
    return when {
        smartScore > 0f && smartScore >= deadAirScore ->
            TransitionStrategyDecision("smart", "智能段落过渡", smartScore, "歌词段落边界与能量结构可信，优先贴合乐句")
        deadAirScore > 0f ->
            TransitionStrategyDecision("dead_air", "静区衔接", deadAirScore, "检测到可信的尾段能量下降点，优先避开尾部拥挤段")
        else ->
            TransitionStrategyDecision("fallback", "平滑淡化", 0f, "节拍或段落候选不足，使用安全淡化")
    }
}

internal fun PlaybackController.buildTransitionPlan(current: Track, next: Track, allowTempoShift: Boolean): AutoMixPlan {
    val outgoingAnalysis = beatAnalysisById[current.id]
    val incomingAnalysis = beatAnalysisById[next.id]
    val outgoing = reliableBeatAnalysis(current)
    val incoming = reliableBeatAnalysis(next)
    val limitMs = transitionSeconds.coerceIn(2, 16) * 1_000L
    val currentEdges = edgesOf(current)
    val nextEdges = edgesOf(next)
    // 过渡以“实际听得见的结尾”为终点，尾部静音和很长的淡出不算进重叠里。
    val soundEndMs = (currentEdges?.soundEndMs ?: current.durationMs)
        .coerceIn(current.durationMs / 2, current.durationMs)
    customPlan(current, next)?.let { return it }
    // 人声结束只是参考：唱到最后一刻的歌也要保证至少 minOverlap 的重叠，否则就是硬切。
    val vocalEnd = currentEdges?.vocalEndMs
    val minOverlapMs = minOf(limitMs, MIX_MIN_OVERLAP_MS)
    val earliestStartMs = minOf(vocalEnd ?: 0L, soundEndMs - minOverlapMs).coerceAtLeast(0L)
    AppLog.i("过渡规划", "开始规划：${current.title} → ${next.title}，智能DJ=$allowTempoShift，尾部可用=${soundEndMs}ms，目标时长=${limitMs}ms，旧歌BPM=${outgoing?.bpm?.let { "%.2f".format(java.util.Locale.US, it) } ?: "未知"}，新歌BPM=${incoming?.bpm?.let { "%.2f".format(java.util.Locale.US, it) } ?: "未知"}，旧歌置信度=${outgoingAnalysis?.confidence ?: 0f}，新歌置信度=${incomingAnalysis?.confidence ?: 0f}")

    // 速度兼容性：同时比较原速、半速和倍速解读，选与旧歌最接近的那一个。
    var tempoSpeed = 1f
    var outgoingTempoSpeed = 1f
    var measuredSpeedRatio = 1f
    var locked = false
    if (outgoing != null && incoming != null) {
        val equivalentIncomingBpm = listOf(incoming.bpm * 0.5, incoming.bpm, incoming.bpm * 2.0)
            .filter { it in 60.0..180.0 }
            .minByOrNull { kotlin.math.abs(60_000.0 / outgoing.lateBeatPeriodMs - it) }
        if (equivalentIncomingBpm != null) {
            // 重叠发生在旧歌结尾和新歌开头：用这两段各自的节拍周期算速度比，而不是全曲平均 BPM。
            val octave = equivalentIncomingBpm / incoming.bpm
            val rawSpeed = incoming.beatPeriodMs / (outgoing.lateBeatPeriodMs * octave)
            measuredSpeedRatio = rawSpeed.toFloat()
            if (allowTempoShift && rawSpeed in 0.94..1.06) {
                // 把两首歌都推向共同的中间速度：新歌 sqrt(r)，旧歌 1/sqrt(r)。
                // 两者的最终 BPM 相同，但各自需要调整的幅度都更小。
                tempoSpeed = kotlin.math.sqrt(rawSpeed).toFloat()
                outgoingTempoSpeed = (1.0 / kotlin.math.sqrt(rawSpeed)).toFloat()
                locked = true
            } else if (!allowTempoShift && kotlin.math.abs(rawSpeed - 1.0) <= 0.012) {
                locked = true
            }
        }
    }

    val audibleStartMs = maxOf(nextEdges?.soundStartMs ?: 0L, incomingAnalysis?.introSilenceMs ?: 0L)
    // 新歌从哪里切进来：让开唱点落在重叠的 entryOffsetMs 处（长前奏直接跳过）。
    fun incomingTarget(entryOffsetMs: Long): Long {
        val vocal = nextEdges?.vocalStartMs
            ?.takeIf { it <= minOf(MIX_MAX_SKIP_INTRO_MS, next.durationMs * 2 / 5) }
        val wanted = vocal?.let { it - (entryOffsetMs * tempoSpeed).toLong() } ?: 0L
        val target = if (locked) {
            val inc = incoming!!
            val floorMs = maxOf(audibleStartMs.toDouble(), inc.firstBeatMs)
            val bar = inc.prevBarTimeMs(wanted.toDouble())
            (if (bar >= floorMs) bar else inc.nextBarTimeMs(floorMs)).toLong()
        } else {
            maxOf(wanted, audibleStartMs)
        }
        return target.coerceIn(0L, next.durationMs)
    }
    // 旧歌还在唱时，新歌的开唱点往后让一点，但最晚不超过重叠的 3/4。
    fun entryOffset(startMs: Long, durationMs: Long, swapMs: Long): Long =
        ((vocalEnd ?: 0L) - startMs).coerceIn(swapMs, maxOf(swapMs, durationMs * 3 / 4))

    val phraseConfidence = max(
        outgoingAnalysis?.phraseConfidence ?: 0f,
        incomingAnalysis?.phraseConfidence ?: 0f
    )
    val family = classifyBeatMatchedFamily(current, next)
    val hasSectionCue = outgoingAnalysis?.outroPhraseStartMs != null ||
        incomingAnalysis?.introEndMs != null || incomingAnalysis?.chorusStartMs != null
    val keyConflict = outgoingAnalysis?.let { out ->
        incomingAnalysis?.let { inc ->
            out.keyIndex in 0..23 && inc.keyIndex in 0..23 &&
                out.keyConfidence >= 0.55f && inc.keyConfidence >= 0.55f &&
                !areKeysHarmonicallyCompatible(out.keyIndex, inc.keyIndex)
        }
    } ?: false
    val strategy = chooseTransitionStrategy(locked, phraseConfidence, hasSectionCue, outgoingAnalysis, vocalEnd, earliestStartMs, soundEndMs)
    AppLog.i("过渡规划", "策略优先级选择：${strategy.label}，评分=${"%.1f".format(java.util.Locale.US, strategy.score)}，节拍家族=${family.label}，原因=${strategy.reason}")
    AppLog.i("过渡规划", "节拍匹配判断：可锁定=$locked，速度比=${"%.4f".format(java.util.Locale.US, measuredSpeedRatio)}，新歌变速=${"%.4f".format(java.util.Locale.US, tempoSpeed)}，旧歌变速=${"%.4f".format(java.util.Locale.US, outgoingTempoSpeed)}，乐句置信度=${"%.2f".format(java.util.Locale.US, phraseConfidence)}，调性冲突=$keyConflict")
    fun chooseMode(startMs: Long, durationMs: Long, swapMs: Long): Pair<String, String> {
        val incomingVocal = nextEdges?.vocalStartMs
        val incomingVocalEntryMs = incomingVocal?.let { vocalStart ->
            val target = incomingTarget(entryOffset(startMs, durationMs, swapMs))
            (vocalStart - target).coerceAtLeast(0L)
        }
        val outgoingVocalRemainingMs = vocalEnd?.let { (it - startMs).coerceAtLeast(0L) }
        val vocalOverlap = incomingVocalEntryMs != null && outgoingVocalRemainingMs != null &&
            incomingVocalEntryMs + 250L < outgoingVocalRemainingMs
        val tempoDifference = kotlin.math.abs(measuredSpeedRatio - 1f)
        return when {
            !locked -> "smooth_fade" to if (keyConflict)
                "调性冲突，缩短平滑交接" else if (outgoing == null || incoming == null)
                "节拍分析置信度不足，采用平滑淡化" else "两首速度差超出可锁定范围"
            keyConflict -> "short_cut" to "调性冲突，缩短节拍重叠"
            vocalOverlap -> "short_cut" to "两首人声会重叠，缩短交接"
            tempoDifference >= 0.035f -> "short_cut" to "速度差较大，缩短节拍重叠"
            phraseConfidence >= 0.18f && hasSectionCue && tempoDifference <= 0.025f ->
                "long_mix" to "乐句边界明确且速度接近，延长乐句混合"
            phraseConfidence >= 0.18f && tempoDifference <= 0.025f ->
                "long_mix" to "速度接近且节拍网格可靠，延长混合"
            else -> "short_cut" to "乐句置信度偏低，使用短节拍交接"
        }
    }

    if (locked) {
        val out = outgoing!!
        val period = out.lateBeatPeriodMs
        val endLimit = minOf(soundEndMs, current.durationMs - MIX_TAIL_GUARD_MS).coerceAtLeast(0L).toDouble()
        val modeProbeDuration = max(limitMs, MIX_LOCKED_MIN_OVERLAP_MS)
        val (selectedMode, selectedReason) = if (allowTempoShift) {
            chooseMode(
                (endLimit - modeProbeDuration).toLong().coerceAtLeast(earliestStartMs),
                modeProbeDuration,
                modeProbeDuration / 2
            )
        } else {
            "short_cut" to "普通模式沿用原有节拍锁定过渡"
        }
        AppLog.i("过渡规划", "策略评估：模式=$selectedMode，原因=$selectedReason，尾部边界=${endLimit.toLong()}ms，允许的最早起点=${earliestStartMs}ms")
        val preferredCounts = if (!allowTempoShift) intArrayOf(32, 16, 8, 4) else if (keyConflict) intArrayOf(4, 8) else when (family.key) {
            "hip_hop", "pop" -> intArrayOf(16, 8, 4)
            else -> when (selectedMode) {
            "long_mix" -> when {
                transitionSeconds >= 12 -> intArrayOf(32, 16, 8, 4)
                transitionSeconds >= 6 -> intArrayOf(16, 8, 32, 4)
                else -> intArrayOf(16, 8, 32, 4)
            }
            // 只有两首人声会撞在一起时才用短交接，其余尽量铺长。
            else -> if (selectedReason.startsWith("两首人声")) intArrayOf(16, 8, 4) else intArrayOf(32, 16, 8, 4)
            }
        }
        val maxLockedDurationMs = when {
            !allowTempoShift -> maxOf(limitMs, 12_000L).coerceAtMost(MIX_MAX_OVERLAP_MS)
            keyConflict -> 8_000L
            else -> MIX_MAX_OVERLAP_MS
        }
        // 长混音时让过渡长度尽量贴近旧歌最后一个段落，而不是固定从最长的拍数试起。
        val sectionStartMs = outgoingAnalysis?.takeIf { it.phraseConfidence >= 0.18f }?.outroPhraseStartMs
        val orderedCounts = if (allowTempoShift && selectedMode == "long_mix" && sectionStartMs != null) {
            val sectionBeats = (endLimit - sectionStartMs) / period
            preferredCounts.sortedBy { kotlin.math.abs(it - sectionBeats) }.toIntArray()
        } else preferredCounts
        for (count in orderedCounts) {
            val duration = period * count
            if (duration > maxLockedDurationMs) continue
            // 能量下降点可能只是安静的副歌或清唱，只有歌词能确认人声结束时才采用。
            val rawStart = outgoingAnalysis?.takeIf { it.phraseConfidence >= 0.18f }
                ?.outroPhraseStartMs?.toDouble()
                ?: (vocalEnd?.let { outgoingAnalysis?.energyDropStartMs?.toDouble() } ?: (endLimit - duration))
            val phraseStart = outgoingAnalysis?.takeIf { it.phraseConfidence >= 0.18f }
                ?.phraseBoundariesMs?.filter { it >= rawStart - period * 4.0 && it <= rawStart + period * 8.0 }
                ?.minByOrNull { kotlin.math.abs(it - rawStart) }
            val idealStart = phraseStart?.toDouble() ?: out.nextBarTimeMs(rawStart.coerceAtLeast(earliestStartMs.toDouble()))
            // 留不够尾巴就整小节地往前挪，保证终点也落在小节线上，而不是被硬截断。
            var start = if (idealStart + duration > endLimit) out.prevBarTimeMs(endLimit - duration) else idealStart
            // 不要在旧歌已经掉下去之后才开始混：人声结束点可确认时，往前挪到能量下降前的小节线（最多 8 拍）。
            val dropMs = outgoingAnalysis?.energyDropStartMs?.takeIf { vocalEnd != null }?.toDouble()
            if (allowTempoShift && dropMs != null && start > dropMs) {
                val earlier = out.prevBarTimeMs(dropMs)
                if (idealStart - earlier <= period * 8.0) start = earlier
            }
            // 对齐小节线时允许比参考起点早最多一个小节。
            if (start < earliestStartMs - period * 4.0 || start < 0.0 || start + duration > endLimit + 1.0) continue
            // 为了放下更长的重叠而提前太多（>2 小节）会把旧歌还很满的段落提前切走，此时改用更短的版本。
            if (count > 4 && idealStart - start > period * 8.0) continue
            // 低频交接点：中段内离中点最近的下拍；找不到下拍（4 拍的短过渡）就用中点（本身就在拍点上）。
            val mid = start + duration / 2.0
            val windowLo = start + duration * 0.25
            val windowHi = start + duration * 0.75
            val barBefore = out.prevBarTimeMs(mid)
            val barAfter = out.nextBarTimeMs(mid)
            val phraseSwap = outgoingAnalysis?.takeIf { it.phraseConfidence >= 0.18f }
                ?.phraseBoundariesMs?.filter { it.toDouble() in windowLo..windowHi }
                ?.minByOrNull { kotlin.math.abs(it.toDouble() - mid) }
            val swapBar = phraseSwap?.toDouble() ?: listOf(barBefore, barAfter)
                .filter { it in windowLo..windowHi }.minByOrNull { kotlin.math.abs(it - mid) }
            val swapCenter = ((swapBar ?: mid) - start).toLong()
            val swapHalf = period.coerceIn(100.0, duration * 0.2).toLong()
            // 双唱：拍点已锁、调性不冲突，旧歌唱过重叠中点，新歌又有人声可接。
            val duet = allowTempoShift && !keyConflict && vocalEnd != null &&
                nextEdges?.vocalStartMs != null && vocalEnd - start >= duration * 0.5
            // 晚进场要求新歌前奏够长：开唱点要落在新歌已经淡进来之后，否则会吞掉人声。
            val introMs = nextEdges?.vocalStartMs?.let { it - audibleStartMs }
            val lateEntry = allowTempoShift && !duet && count >= 16 &&
                introMs != null && introMs >= duration * 0.85 * tempoSpeed
            val chosenTarget = incomingTarget(
                if (duet) (duration * 0.35).toLong()
                else if (lateEntry) (duration * 0.85).toLong()
                else entryOffset(start.toLong(), duration.toLong(), swapCenter)
            )
            val minimumIncomingMs = (incoming!!.beatPeriodMs * 4.0 * family.incomingMinBars).toLong()
            if (next.durationMs - chosenTarget < minimumIncomingMs) {
                AppLog.i("过渡规划", "候选淘汰：${family.label}要求新歌至少保留${family.incomingMinBars}小节，当前剩余=${next.durationMs - chosenTarget}ms")
                continue
            }
            val chosenDspProfile = chooseGenreDspProfile(current, next, duet, selectedMode)
            AppLog.i("过渡规划", "采用节拍方案：家族=${family.label}，${count}拍，起点=${start.toLong()}ms，时长=${duration.toLong()}ms，新歌切入=${chosenTarget}ms，低频交接=${swapCenter}ms，双唱=$duet，延后进场=$lateEntry，滤波方案=$chosenDspProfile，策略=${strategy.label}，原因=$selectedReason")
            return AutoMixPlan(
                startPositionMs = start.toLong().coerceIn(0L, current.durationMs),
                durationMs = duration.toLong().coerceAtLeast(500L),
                // 双唱时让新歌在约 35% 处开口；否则等旧歌唱完再进。
                targetStartMs = chosenTarget,
                duet = duet,
                lateEntry = lateEntry,
                tempoSpeed = tempoSpeed,
                outgoingTempoSpeed = outgoingTempoSpeed,
                beatCount = count,
                bassSwapCenterMs = swapCenter,
                bassSwapHalfWidthMs = swapHalf,
                transitionMode = selectedMode,
                transitionReason = selectedReason,
                speedRatio = measuredSpeedRatio,
                dspProfile = chosenDspProfile,
                strategy = strategy.key,
                strategyFamily = family.key,
                strategyScore = strategy.score
            )
        }
        // 一个整小节的版本都放不下（曲目尾巴太短）：落入下面的平滑淡化。
    }

    // 节拍网格不可靠或无法兼容时，使用平滑淡化，不强行变速。
    val fadeTargetMs = if (!allowTempoShift) maxOf(limitMs, 10_000L) else when {
        outgoing == null || incoming == null -> 10_000L
        kotlin.math.abs(measuredSpeedRatio - 1f) >= 0.08f -> 7_000L
        keyConflict -> 7_000L
        phraseConfidence >= 0.18f -> 12_000L
        else -> 10_000L
    }.coerceIn(1_500L, 12_000L)
    val fadePreferenceMs = transitionSeconds.coerceIn(2, 16) * 1_000L
    val fadeDurationTargetMs = if (!allowTempoShift) fadeTargetMs else if (fadePreferenceMs <= 4_000L) fadeTargetMs
        else minOf(fadeTargetMs + (fadePreferenceMs - 4_000L) / 2L, 12_000L)
    val fadeDurationMs = minOf(fadeDurationTargetMs, (soundEndMs - earliestStartMs).coerceAtLeast(500L))
    val rawStart = when (strategy.key) {
        "smart" -> outgoingAnalysis?.takeIf { it.phraseConfidence >= 0.18f }?.outroPhraseStartMs
            ?: outgoingAnalysis?.phraseBoundariesMs?.lastOrNull { it <= soundEndMs }
            ?: outgoingAnalysis?.energyDropStartMs
            ?: (soundEndMs - fadeDurationMs)
        "dead_air" -> outgoingAnalysis?.energyDropStartMs ?: (soundEndMs - fadeDurationMs)
        else -> vocalEnd?.let { outgoingAnalysis?.energyDropStartMs } ?: (soundEndMs - fadeDurationMs)
    }
    val phraseAlignedStart = if (strategy.key == "smart") {
        outgoingAnalysis?.phraseBoundariesMs?.filter { it in (rawStart - 2_000L)..(rawStart + 2_000L) }
            ?.minByOrNull { kotlin.math.abs(it - rawStart) } ?: rawStart
    } else rawStart
    val startMs = phraseAlignedStart.coerceAtMost(soundEndMs - fadeDurationMs).coerceAtLeast(earliestStartMs)
        .coerceIn(0L, current.durationMs)
    val durationMs = fadeDurationMs.coerceAtMost((soundEndMs - startMs).coerceAtLeast(500L)).coerceAtLeast(500L)
    val fallbackReason = if (locked) "尾部空间不足，无法容纳完整小节" else strategy.reason
    AppLog.w("过渡规划", "降级为平滑淡化：策略=${strategy.label}，起点=${startMs}ms，时长=${durationMs}ms，原因=$fallbackReason，速度比=${"%.4f".format(java.util.Locale.US, measuredSpeedRatio)}")
    return AutoMixPlan(
        startPositionMs = startMs,
        durationMs = durationMs,
        targetStartMs = incomingTarget(entryOffset(startMs, durationMs, durationMs / 2)),
        tempoSpeed = 1f,
        outgoingTempoSpeed = 1f,
        beatCount = 0,
        transitionMode = "smooth_fade",
        transitionReason = fallbackReason,
        speedRatio = measuredSpeedRatio,
        strategy = strategy.key,
        strategyFamily = family.key,
        strategyScore = strategy.score
    )
}
