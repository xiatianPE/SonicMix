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

internal fun PlaybackController.isConsecutiveAlbumTrack(current: Track, next: Track): Boolean =
    current.albumId > 0L && current.albumId == next.albumId &&
        current.trackNumber > 0 && next.trackNumber == current.trackNumber + 1

internal fun PlaybackController.loadUpcoming() {
    if (tracks.size < 2) return
    val next = nextTrackIndex() ?: return
    val nextTrack = tracks[next]
    prepareChorusCandidate(nextTrack)
    val targetDeck = 1 - activeDeck
    val target = deck(targetDeck)
    mixTargetDeck = targetDeck
    audioEngine.setDeckGain(targetDeck, 0f)
    if (target.currentUri != nextTrack.uri) {
        gaplessPreparationJob?.cancel()
        gaplessPreparationJob = null
        gaplessPreparedNextId = Long.MIN_VALUE
        gaplessPreparingNextId = Long.MIN_VALUE
        analysisCoordinator.ensureQuickLoudness(nextTrack)
        assignDeckTrack(targetDeck, nextTrack)
        target.start(nextTrack.uri)
    }
    val current = tracks.getOrNull(currentIndex) ?: return
    if (!isConsecutiveAlbumTrack(current, nextTrack) ||
        gaplessPreparedNextId == nextTrack.id || gaplessPreparingNextId == nextTrack.id
    ) return
    gaplessPreparingNextId = nextTrack.id
    val currentId = current.id
    gaplessPreparationJob?.cancel()
    gaplessPreparationJob = activityScope.launch {
        val ready = runCatching {
            audioEngine.awaitDeckReady(targetDeck, minBufferMs = 180, maxWaitMs = 2_500L)
        }.getOrDefault(false)
        if (gaplessPreparingNextId == nextTrack.id) gaplessPreparingNextId = Long.MIN_VALUE
        if (ready && currentIndex in tracks.indices && tracks[currentIndex].id == currentId &&
            nextTrackIndex()?.let { tracks.getOrNull(it)?.id } == nextTrack.id &&
            deck(targetDeck).currentUri == nextTrack.uri
        ) {
            gaplessPreparedNextId = nextTrack.id
            AppLog.i("无缝专辑", "下一曲已预载完成 ${current.title} -> ${nextTrack.title}")
        }
    }
}

/** 不需要淡化的场景（同专辑连续曲目、AutoMix 关闭或本曲跳过）走采样级无缝衔接。 */
internal fun PlaybackController.wantsGapless(current: Track): Boolean {
    if (isMixing || mixPreparing || playbackMode == PlaybackMode.REPEAT_ONE || tracks.size < 2) return false
    if (manualOverrideForTrack) return true
    val next = tracks.getOrNull(nextTrackIndex() ?: return false) ?: return false
    if (customRule(current, next) != null) return false
    if (!autoMixEnabled) return true
    return isConsecutiveAlbumTrack(current, next)
}

internal fun PlaybackController.armGapless(remaining: Long, now: Long) {
    val nextIndex = nextTrackIndex()
    val next = nextIndex?.let { tracks.getOrNull(it) }
    val nextDeck = 1 - activeDeck
    val ready = next != null && deck(nextDeck).currentUri == next.uri &&
        audioEngine.bufferedFrames(nextDeck) > 0
    chainTargetId = if (ready) next!!.id else Long.MIN_VALUE
    audioEngine.armChain(if (ready) nextDeck else -1)
    if (!ready && next != null && remaining < 15_000L) loadUpcoming()
    if (remaining > 0L) {
        chainEndWaitSince = 0L
        return
    }
    // 元数据时长可能比实际音频短：已挂好下一首时等原生层接，超时才回退。
    if (chainEndWaitSince == 0L) chainEndWaitSince = now
    if (ready && now - chainEndWaitSince < 3_000L) return
    chainEndWaitSince = 0L
    if (nextIndex != null) {
        AppLog.w("无缝切歌", "下一曲未及时预载，回退普通切歌")
        playIndex(nextIndex, "gapless-fallback")
    } else finishQueueAtEnd()
}

/** 音频已经在原生层接到下一首，这里只同步播放状态。 */
internal fun PlaybackController.finishChainHandoff(chainFrame: Long) {
    val nextIndex = tracks.indexOfFirst { it.id == chainTargetId }
    chainTargetId = Long.MIN_VALUE
    chainEndWaitSince = 0L
    val next = tracks.getOrNull(nextIndex)
    if (next == null) {
        nextTrackIndex()?.let { playIndex(it, "gapless-fallback") }
        return
    }
    val oldDeck = activeDeck
    val nextDeck = 1 - oldDeck
    cancelTempoGlide(resetRatio = true)
    deck(nextDeck).setTimeStretchRatio(1f)
    activeDeck = nextDeck
    mixTargetDeck = oldDeck
    audioEngine.setActiveDeck(nextDeck)
    audioEngine.setDeckGain(oldDeck, 0f)
    audioEngine.setDeckGain(nextDeck, 1f)
    positionAnchorFrames = chainFrame
    positionBaseMs = 0L
    positionMs = 0L
    deckBPositionMs = 0L
    mixLabelIndex = -1
    mixCompleted = false
    manualOverrideForTrack = false
    gaplessPreparedNextId = Long.MIN_VALUE
    onTrackChanged(next, nextIndex, "gapless", progressOriginMs = 0L)
    deck(oldDeck).stop()
    status = "无缝衔接 · ${next.title}"
    AppLog.i("无缝切歌", "采样级衔接 #$nextIndex ${next.title}")
    loadUpcoming()
}
