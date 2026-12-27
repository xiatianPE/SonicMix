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

internal fun PlaybackController.playIndex(
    index: Int,
    source: String = "select/previous",
    startPaused: Boolean = false,
    persistTrackChange: Boolean = true,
    startPositionMs: Long = 0L
) {
    if (index !in tracks.indices) return
    if (routeRestartInFlight || outputDeckRebuildInFlight) {
        pendingPlayRequest = PendingPlayRequest(
            index, source, startPaused, persistTrackChange, startPositionMs, ++playRequestId
        )
        status = "正在切换音频设备…"
        publishPlayerState()
        return
    }
    audioEngine.armChain(-1)
    audioEngine.takeChainFrame()
    if (persistTrackChange && currentIndex in tracks.indices) saveSession()
    val track = tracks[index]
    if (!startPaused && !audioFocusManager.request()) {
        status = "无法获得音频焦点"
        return
    }
    val requestId = ++playRequestId
    mixRetryAfterElapsedMs = 0L
    pendingPlayRequest = PendingPlayRequest(
        index, source, startPaused, persistTrackChange, startPositionMs, requestId
    )
    pendingResumePlayback = false
    resumeRequestId++
    seekRequestId++ // invalidate any seek still completing for the previous track
    // Opening/reopening Oboe may block while Android selects an output route.
    // Keep that work on Dispatchers.IO; all UI and Compose state stays on Main.
    isPlaying = false
    lastClock = 0L
    if (engineStarted) audioEngine.setPaused(true)

    // Publish the selected track immediately. Do not wait for output startup,
    // decoder creation, or PCM prebuffering: otherwise the UI keeps showing
    // the previous song (including its artwork-derived fluid colors).
    positionMs = startPositionMs.coerceIn(0L, track.durationMs.coerceAtLeast(0L))
    positionBaseMs = positionMs
    deckBPositionMs = 0L
    status = "正在启动音频输出…"
    onTrackChanged(track, index, source, progressOriginMs = positionMs, persistSession = false)

    activityScope.launch {
        val started = runCatching { ensureOutputReady() }.getOrDefault(false)
        if (requestId != playRequestId) return@launch
        if (!started) {
            status = if (status == AUDIO_OUTPUT_UNAVAILABLE_STATUS) {
                AUDIO_OUTPUT_UNAVAILABLE_STATUS
            } else {
                "正在恢复音频输出…"
            }
            publishPlayerState()
            return@launch
        }
        if (pendingPlayRequest?.requestId == requestId) pendingPlayRequest = null
        if (startPaused) audioEngine.setPaused(true)
        mixPreparationGeneration++
        mixPreparationJob?.cancel()
        mixPreparationJob = null
        mixPreparing = false
        deckA.setTimeStretchRatio(1f)
        deckB.setTimeStretchRatio(1f)
        isMixing = false
        manualOverrideForTrack = false
        mixCompleted = false
        deck(0).stop()
        deck(1).stop()
        activeDeck = 0
        audioEngine.setActiveDeck(activeDeck)
        audioEngine.setCrossfade(0f, false)
        mixTargetDeck = 1
        audioEngine.setDeckGain(0, 1f)
        audioEngine.setDeckGain(1, 0f)
        deckTrackIds[0] = null
        deckTrackIds[1] = null
        audioEngine.setNormalizationGain(0, 1f)
        audioEngine.setNormalizationGain(1, 1f)
        assignDeckTrack(activeDeck, track)
        analysisCoordinator.ensureQuickLoudness(track)
        positionMs = startPositionMs.coerceIn(0L, track.durationMs.coerceAtLeast(0L))
        positionBaseMs = positionMs
        positionAnchorFrames = audioEngine.outputFrames()
        deckBPositionMs = 0L
        lastClock = if (startPaused) 0L else SystemClock.elapsedRealtime()
        isPlaying = !startPaused
        if (startPaused) audioEngine.setPaused(true)
        deck(activeDeck).start(track.uri, positionMs) {
            // A non-zero extractor start failed; the deck has restarted from zero.
            positionMs = 0L
            positionBaseMs = 0L
            positionAnchorFrames = audioEngine.outputFrames()
            playbackViewModel.updateProgress(0L)
            status = "上次进度恢复失败 · 已从头暂停"
            syncMedia(forceState = true)
            publishPlayerState()
        }
        val primed = audioEngine.awaitDeckReady(activeDeck)
        if (audioEngine.isPrototypeOutput && !primed) {
            AppLog.w("NewAudioEngine", "active Deck $activeDeck did not reach prebuffer target; continuing playback")
        }
        // Track identity was already published when the request was accepted.
        // Persist the now-started track without publishing a second track change.
        if (source != "session-restore") saveSession()
        audioEngine.setPaused(startPaused)
        status = if (startPaused) "已恢复上次曲目 · 暂停状态" else "正在播放 · 下一首已加入自动队列"
        publishPlayerState()
        loadUpcoming()
    }
}

internal fun PlaybackController.onTrackChanged(
    track: Track,
    index: Int,
    source: String,
    progressOriginMs: Long,
    persistSession: Boolean = true
) {
    if (Looper.myLooper() != Looper.getMainLooper()) {
        handler.post { onTrackChanged(track, index, source, progressOriginMs, persistSession) }
        return
    }
    if (index !in tracks.indices || tracks[index].id != track.id) return
    currentIndex = index
    playbackViewModel.onTrackChanged(track, index, progressOriginMs)
    AppLog.i("切歌", "onTrackChanged src=$source #$index ${track.title}")
    Log.i("SonicMixTrack", "onTrackChanged reached source=$source index=$index id=${track.id} durationMs=${track.durationMs} progressReset=true")
    loadArtwork(track)
    if (persistSession && source != "session-restore") saveSession()
    syncMedia(forceState = true)
    publishPlayerState()
}

internal fun PlaybackController.finishQueueAtEnd() {
    isPlaying = false
    pendingResumePlayback = false
    resumeRequestId++
    lastClock = 0L
    positionMs = tracks.getOrNull(currentIndex)?.durationMs ?: positionMs
    positionBaseMs = positionMs
    audioEngine.setPaused(true)
    status = "本轮播放完成 · 所有歌曲均已播放"
    saveSession()
    syncMedia(forceState = true)
    publishPlayerState()
}

internal fun PlaybackController.togglePlaybackImpl() {
    if (currentIndex !in tracks.indices) {
        if (tracks.isNotEmpty()) playIndex(0)
        return
    }
    if (!isPlaying && positionMs >= tracks[currentIndex].durationMs && nextTrackIndex() == null) {
        val restartOrder = queueOrder.ifEmpty { tracks.indices.toList() }
        val restartIndex = restartOrder.firstOrNull() ?: currentIndex
        rebuildQueueFrom(restartIndex, restartOrder, preservePlayed = false)
        playIndex(restartIndex, "queue-restart")
        return
    }
    if (isPlaying) {
        updatePlaybackPosition()
        positionBaseMs = positionMs
        isPlaying = false
        pendingResumePlayback = false
        resumeRequestId++
        lastClock = 0L
        audioEngine.setPaused(true)
        status = "已暂停"
        saveSession()
        syncMedia(forceState = true)
        publishPlayerState()
        return
    }
    if (!audioFocusManager.request()) {
        status = "无法获得音频焦点"
        return
    }
    requestResumePlayback("继续播放")
}

internal fun PlaybackController.updatePlaybackPosition() {
    if (currentIndex !in tracks.indices) return
    val frames = audioEngine.outputFrames()
    val latency = audioEngine.outputLatencyFrames()
    val rate = audioEngine.outputSampleRate().coerceAtLeast(1)
    val elapsedFrames = (frames - positionAnchorFrames - latency).coerceAtLeast(0L)
    positionMs = (positionBaseMs + elapsedFrames * 1_000L / rate).coerceIn(0L, tracks[currentIndex].durationMs)
    playbackViewModel.updateProgress(positionMs)
    deckBPositionMs = if (isMixing) {
        (deck(mixTargetDeck).estimatedPlaybackPositionMs() -
            audioEngine.outputLatencyFrames().coerceAtLeast(0) * 1_000L / rate).coerceAtLeast(0L)
    } else 0L
}

internal fun PlaybackController.seekToPositionImpl(targetMs: Long) {
    if (currentIndex !in tracks.indices) return
    mixPreparationGeneration++
    mixPreparationJob?.cancel()
    mixPreparationJob = null
    if (mixPreparing) {
        mixPreparing = false
        deck(mixTargetDeck).stop()
        deck(mixTargetDeck).setTimeStretchRatio(1f)
    }
    // 界面此时展示的已经是下一首：用户拖的是新歌的进度，所以先把过渡收尾，再在新歌上跳转。
    if (isMixing && mixLabelIndex >= 0) finishMix()
    val target = targetMs.coerceIn(0L, tracks[currentIndex].durationMs)
    // 过渡前后的变速滑行在跳转后作废，必须回到原速。
    tempoGlideActive = false
    tempoGlidePreMix = false
    deck(activeDeck).setTimeStretchRatio(1f)
    val requestId = ++seekRequestId
    audioEngine.armChain(-1)
    Log.i("SonicMixSeek", "request id=$requestId deck=$activeDeck targetMs=$target t=${SystemClock.elapsedRealtime()} playing=$isPlaying mixing=$isMixing")
    activityScope.launch {
        if (isMixing) {
            isMixing = false
            cancelMixLabel()
            deck(mixTargetDeck).stop()
        }
        audioEngine.setCrossfade(0f, false)
        // A manual crossfade can also leave the active deck at zero gain.
        // Every seek returns the output to the current deck before decoding.
        audioEngine.setDeckGain(activeDeck, 1f)
        audioEngine.setDeckGain(1 - activeDeck, 0f)
        val success = runCatching { deck(activeDeck).seekTo(target, requestId.toLong()) }.getOrDefault(false)
        if (requestId != seekRequestId) return@launch
        if (success) {
            positionBaseMs = target
            positionAnchorFrames = (audioEngine.outputFrames() - audioEngine.outputLatencyFrames()).coerceAtLeast(0L)
            positionMs = target
            playbackViewModel.updateProgress(positionMs)
            deckBPositionMs = 0L
            lastClock = if (isPlaying) SystemClock.elapsedRealtime() else 0L
            loadUpcoming()
            syncMedia(forceState = true)
            status = "已跳转至 " + (target / 1000L) + " 秒"
            Log.i("SonicMixSeek", "complete id=$requestId targetMs=$target t=${SystemClock.elapsedRealtime()} outputFrames=${audioEngine.outputFrames()} playing=$isPlaying mixing=$isMixing")
        } else {
            status = "跳转失败，请重试"
            Log.w("SonicMixSeek", "failed id=$requestId targetMs=$target")
        }
    }
}

/** 只在服务被关闭（划掉任务且未在播放）时调用。 */
internal fun PlaybackController.releaseImpl() {
    SleepTimer.cancel()
    SleepTimer.onExpire = null
    handler.removeCallbacks(tick)
    handler.removeCallbacks(routeRestartRunnable)
    ctx.contentResolver.unregisterContentObserver(mediaObserver)
    handler.removeCallbacks(refreshRunnable)
    refreshJob?.cancel()
    artworkJob?.cancel()
    artworkJob = null
    if (controlReceiverRegistered) { ctx.unregisterReceiver(controlReceiver); controlReceiverRegistered = false }
    if (noisyReceiverRegistered) { ctx.unregisterReceiver(noisyReceiver); noisyReceiverRegistered = false }
    audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
    audioFocusManager.abandon()
    audioEngine.setOutputRecoveryListener(null)
    pendingPlayRequest = null
    pendingResumePlayback = false
    mediaSessionManager.release()
    artworkBitmap?.recycle()
    artworkBitmap = null
    artworkTrackId = Long.MIN_VALUE
    NotificationManagerCompat.from(ctx).cancel(PlaybackService.NOTIFICATION_ID)
    scanJob?.cancel()
    scanJob = null
    analysisCoordinator.cancelPendingWork {
        smartQueueGeneration++
        smartQueueDebounceJob?.cancel()
        smartQueueDebounceJob = null
    }
    activityScope.cancel()
    // Stop producers before shutting down the native ring consumer. Releasing the
    // decks immediately after cancel() can race a final PCM push against engine.stop().
    val stopEngine = engineStarted
    engineStarted = false
    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
        deckA.stopAndJoin()
        deckB.stopAndJoin()
        deckA.release()
        deckB.release()
        if (stopEngine) audioEngine.stop()
    }
    synchronized(PlaybackController) { if (PlaybackController.instance === this) PlaybackController.instance = null }
}
