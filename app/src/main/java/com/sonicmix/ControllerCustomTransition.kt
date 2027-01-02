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

internal fun PlaybackController.customRule(current: Track, next: Track) =
    if (!isPlaylistQueue) null
    else PlaylistTransitions.activeRule(ctx, Favorites.keyOf(current), Favorites.keyOf(next)) { key ->
        tracks.any { Favorites.keyOf(it) == key }
    }

/** 歌单里手动指定的过渡：上一首在 leave 处结束，下一首的 enter 点同时响起。 */
internal fun PlaybackController.customPlan(current: Track, next: Track): AutoMixPlan? {
    val rule = customRule(current, next) ?: return null
    val outgoing = reliableBeatAnalysis(current)
    val incoming = reliableBeatAnalysis(next)
    // 手点的时间不会很准，有节拍网格时吸附到最近的小节线。
    var leave = rule.leaveMs?.let { marked ->
        outgoing?.prevBarTimeMs(marked + outgoing.lateBeatPeriodMs * 2)?.toLong() ?: marked
    } ?: edgesOf(current)?.soundEndMs ?: current.durationMs
    leave = leave.coerceIn(minOf(1_000L, current.durationMs), (current.durationMs - 120L).coerceAtLeast(1_000L))
    val enter = rule.enterMs?.let { marked ->
        (incoming?.prevBarTimeMs(marked + incoming.beatPeriodMs * 2)?.toLong() ?: marked)
            .coerceIn(0L, next.durationMs)
    }
    val barMs = (outgoing?.lateBeatPeriodMs ?: 500.0) * 4
    var duration = if (rule.bars <= 0) DIRECT_CUT_MS else (barMs * rule.bars).toLong()
    duration = duration.coerceAtMost(leave)
    // 进入点前面的内容不够铺垫时缩短重叠，保证进入点仍然对准结束点。
    if (enter != null && rule.bars > 0) duration = duration.coerceAtMost(enter.coerceAtLeast(DIRECT_CUT_MS))
    val target = when {
        enter == null -> edgesOf(next)?.soundStartMs ?: 0L
        rule.bars <= 0 -> enter
        else -> (enter - duration).coerceAtLeast(0L)
    }
    val half = ((outgoing?.lateBeatPeriodMs ?: 500.0) * 0.5).toLong().coerceAtMost(duration / 4)
    return AutoMixPlan(
        startPositionMs = (leave - duration).coerceAtLeast(0L),
        durationMs = duration,
        targetStartMs = target,
        tempoSpeed = 1f,
        beatCount = 0,
        // 低频在结束点前半拍内交给新歌。
        bassSwapCenterMs = duration - half,
        bassSwapHalfWidthMs = half,
        transitionMode = "custom",
        transitionReason = "歌单手动过渡",
        duet = rule.bars > 0 && rule.style == TransitionStyle.DUET,
        bassSwap = rule.bars > 0 && rule.style != TransitionStyle.SMOOTH,
        alignEnter = enter != null,
        strategy = "playlist_custom",
        strategyFamily = "manual",
    )
}

/** 从接缝前几秒开始播放，用来试听歌单过渡。 */
internal fun PlaybackController.previewTransitionImpl(indices: List<Int>) {
    if (indices.size < 2 || indices.any { it !in tracks.indices }) return
    isPlaylistQueue = true
    val plan = customPlan(tracks[indices[0]], tracks[indices[1]])
    playlistQueueSource.clear()
    playlistQueueSource.addAll(indices)
    rebuildQueueFrom(indices.first(), indices, preservePlayed = false)
    // 随机/智能模式会打乱顺序，试听时固定下一首。
    val start = plan?.startPositionMs ?: (tracks[indices[0]].durationMs - 20_000L)
    playIndex(indices.first(), "transition-preview", startPositionMs = (start - 6_000L).coerceAtLeast(0L))
    playNext(tracks[indices[1]].id)
}

/** 过渡编辑器用：一小节多长；没有可靠节拍分析时返回 null。 */
internal fun PlaybackController.barMsOfImpl(trackId: Long, late: Boolean): Double? {
    val grid = tracks.firstOrNull { it.id == trackId }?.let { reliableBeatAnalysis(it) } ?: return null
    return (if (late) grid.lateBeatPeriodMs else grid.beatPeriodMs) * 4
}

/** 吸附到最近的小节线，算法与 customPlan 一致。 */
internal fun PlaybackController.snapToBarImpl(trackId: Long, ms: Long, late: Boolean): Long {
    val track = tracks.firstOrNull { it.id == trackId } ?: return ms
    val grid = reliableBeatAnalysis(track) ?: return ms
    val period = if (late) grid.lateBeatPeriodMs else grid.beatPeriodMs
    return grid.prevBarTimeMs(ms + period * 2).toLong().coerceIn(0L, track.durationMs)
}
