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

/** 新歌在重叠期间贴着旧歌的速度，过渡结束后用几秒钟慢慢回到原速，听感上没有变速的痕迹。 */
internal fun PlaybackController.startTempoGlide(
    deckIndex: Int,
    trackId: Long,
    from: Float,
    durationMs: Long,
    to: Float = 1f,
    preMix: Boolean = false
) {
    tempoGlideActive = false
    val safeFrom = from.coerceIn(0.94f, 1.06f)
    val safeTo = to.coerceIn(0.94f, 1.06f)
    if (kotlin.math.abs(safeFrom - safeTo) < 0.002f) {
        deck(deckIndex).setTimeStretchRatio(safeTo)
        return
    }
    tempoGlideDeck = deckIndex
    tempoGlideTrackId = trackId
    tempoGlideSeekId = seekRequestId
    tempoGlideFrom = safeFrom
    tempoGlideTo = safeTo
    tempoGlidePreMix = preMix
    tempoGlideDurationMs = durationMs.coerceAtLeast(1L)
    tempoGlideElapsedMs = 0L
    tempoGlideLastTick = SystemClock.elapsedRealtime()
    tempoGlideDriftMs = 0.0
    deck(deckIndex).setTimeStretchRatio(tempoGlideFrom)
    tempoGlideActive = true
}

/** [resetRatio] 仅用于下一次过渡即将开始：此时旧歌必须是原速。其余失效场景由各自的复位路径处理。 */
internal fun PlaybackController.cancelTempoGlide(resetRatio: Boolean) {
    if (!tempoGlideActive) return
    tempoGlideActive = false
    if (resetRatio) deck(tempoGlideDeck).setTimeStretchRatio(1f)
}

internal fun PlaybackController.advanceTempoGlide(now: Long) {
    if (!tempoGlideActive) return
    val stillValid = (if (tempoGlidePreMix) {
        activeDeck == tempoGlideDeck && (mixPreparing || isMixing)
    } else {
        !isMixing && !mixPreparing && activeDeck == tempoGlideDeck
    }) && seekRequestId == tempoGlideSeekId &&
        tracks.getOrNull(currentIndex)?.id == tempoGlideTrackId
    if (!stillValid) {
        tempoGlideActive = false
        return
    }
    val dt = (now - tempoGlideLastTick).coerceIn(0L, 500L)
    tempoGlideLastTick = now
    tempoGlideElapsedMs += dt
    val previousT = ((tempoGlideElapsedMs - dt).toFloat() / tempoGlideDurationMs.toFloat()).coerceIn(0f, 1f)
    val t = (tempoGlideElapsedMs.toFloat() / tempoGlideDurationMs.toFloat()).coerceIn(0f, 1f)
    fun easedRatio(progress: Float): Float {
        val eased = progress * progress * (3f - 2f * progress)
        return tempoGlideFrom + (tempoGlideTo - tempoGlideFrom) * eased
    }
    val previousRatio = easedRatio(previousT)
    val ratio = if (t >= 1f) tempoGlideTo else easedRatio(t)
    deck(tempoGlideDeck).setTimeStretchRatio(ratio)
    // 用本 tick 前后倍率的均值积分媒体时间，避免渐变期间进度条累计漂移。
    tempoGlideDriftMs += ((previousRatio + ratio) * 0.5f - 1f).toDouble() * dt
    val whole = tempoGlideDriftMs.toLong()
    if (whole != 0L) {
        positionBaseMs += whole
        tempoGlideDriftMs -= whole
    }
    if (t >= 1f) {
        tempoGlideActive = false
        tempoGlidePreMix = false
    }
}
