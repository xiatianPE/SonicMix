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

internal suspend fun PlaybackController.ensureOutputReady(): Boolean {
    val selectionPending = audioEngine.hasPendingSelection()
    val reconfigureCurrentTrack = selectionPending &&
        pendingPlayRequest == null && currentIndex in tracks.indices
    val heldPosition = positionMs
    val ready = withContext(Dispatchers.IO) { audioEngine.ensureStarted() }
    engineStarted = true
    if (ready) {
        audioEngine.setActiveDeck(activeDeck)
        if (reconfigureCurrentTrack) {
            // The output rate/backend may have changed. Recreate the active decoder so its
            // resampler targets the new output rate instead of continuing with stale PCM.
            isMixing = false
            manualOverrideForTrack = false
            mixCompleted = false
            mixTargetDeck = 1 - activeDeck
            deck(mixTargetDeck).stop()
            deckTrackIds[mixTargetDeck] = null
            deck(activeDeck).stop()
            deckTrackIds[activeDeck] = null
            audioEngine.setCrossfade(0f, false)
            audioEngine.setDeckGain(activeDeck, 1f)
            audioEngine.setDeckGain(mixTargetDeck, 0f)
            val track = tracks[currentIndex]
            assignDeckTrack(activeDeck, track)
            positionMs = heldPosition.coerceIn(0L, track.durationMs.coerceAtLeast(0L))
            positionBaseMs = positionMs
            positionAnchorFrames = audioEngine.outputFrames()
            deckBPositionMs = 0L
            playbackViewModel.updateProgress(positionMs)
            deck(activeDeck).start(track.uri, positionMs) {
                positionMs = 0L
                positionBaseMs = 0L
                positionAnchorFrames = audioEngine.outputFrames()
                playbackViewModel.updateProgress(0L)
            }
            val primed = audioEngine.awaitDeckReady(activeDeck)
            if (audioEngine.isPrototypeOutput && !primed) {
                AppLog.w("NewAudioEngine", "restarted Deck $activeDeck did not prebuffer before resume")
            }
            loadUpcoming()
        } else if (isMixing) {
            // The scheduled native transition and its output-frame clock survive pause/resume.
            // Do not replace it with a stale 200 ms UI progress snapshot.
        } else {
            audioEngine.setCrossfade(0f, false)
            audioEngine.setDeckGain(activeDeck, 1f)
            audioEngine.setDeckGain(1 - activeDeck, 0f)
        }
        reapplyDeckNormalization()
        updateOutputRouteGain()
    }
    return ready
}

internal fun PlaybackController.handleOutputRecoveryState(state: Int, consecutiveFailures: Int) {
    when (state) {
        PlaybackAudioRouter.OUTPUT_RECOVERY_RECOVERING -> {
            outputDeckRebuildPending = currentIndex in tracks.indices
            if (isPlaying) {
                updatePlaybackPosition()
                positionBaseMs = positionMs
                isPlaying = false
                pendingResumePlayback = true
                resumeRequestId++
                lastClock = 0L
            }
            audioEngine.setPaused(true)
            if (status != AUDIO_OUTPUT_UNAVAILABLE_STATUS) {
                status = "正在恢复音频输出…"
            }
            Log.w("SonicMixAudio", "Output recovery in progress; failures=$consecutiveFailures")
        }
        PlaybackAudioRouter.OUTPUT_RECOVERY_UNAVAILABLE -> {
            status = AUDIO_OUTPUT_UNAVAILABLE_STATUS
            Log.e("SonicMixAudio", "Output unavailable after $consecutiveFailures consecutive failures")
        }
        PlaybackAudioRouter.OUTPUT_RECOVERY_AVAILABLE -> handleOutputAvailable()
    }
    syncMedia(forceState = true)
    publishPlayerState()
}

internal fun PlaybackController.handleOutputAvailable() {
    engineStarted = true
    updateOutputRouteGain()
    if (status == AUDIO_OUTPUT_UNAVAILABLE_STATUS || status == "正在恢复音频输出…") {
        status = "音频输出已恢复"
    }
    val pendingPlay = pendingPlayRequest
    if (pendingPlay != null) {
        pendingPlayRequest = null
        outputDeckRebuildPending = false
        pendingResumePlayback = false
        playIndex(
            pendingPlay.index,
            pendingPlay.source,
            pendingPlay.startPaused,
            pendingPlay.persistTrackChange,
            pendingPlay.startPositionMs,
        )
        return
    }
    if (outputDeckRebuildPending) {
        outputDeckRebuildPending = false
        val resume = pendingResumePlayback
        pendingResumePlayback = false
        rebuildDeckAfterOutputRecovery(resume)
        return
    }
    if (pendingResumePlayback) {
        pendingResumePlayback = false
        resumeRequestId++
        resumePlaybackNow("已恢复播放")
    }
}

/** Recovery can negotiate a different sample rate; recreate the decoder/resampler too. */
internal fun PlaybackController.rebuildDeckAfterOutputRecovery(resume: Boolean) {
    if (routeRestartInFlight || outputDeckRebuildInFlight) {
        outputDeckRebuildPending = true
        return
    }
    outputDeckRebuildInFlight = true
    val index = currentIndex
    val track = tracks.getOrNull(index)
    val heldPosition = positionMs
    val requestGeneration = playRequestId
    val preparationToCancel = mixPreparationJob
    if (mixPreparing) {
        mixPreparationGeneration++
        preparationToCancel?.cancel()
        mixPreparationJob = null
        mixPreparing = false
    }
    isPlaying = false
    lastClock = 0L
    audioEngine.setPaused(true)
    status = "正在恢复解码器…"
    activityScope.launch {
        try {
            preparationToCancel?.cancelAndJoin()
            deckA.stopAndJoin()
            deckB.stopAndJoin()
            if (requestGeneration != playRequestId || index != currentIndex) return@launch
            audioEngine.clearDeck(0)
            audioEngine.clearDeck(1)
            deckTrackIds[0] = null
            deckTrackIds[1] = null
            if (track == null) {
                status = "音频输出已恢复"
                return@launch
            }
            isMixing = false
            mixLabelIndex = -1
            mixCompleted = false
            manualOverrideForTrack = false
            mixRetryAfterElapsedMs = 0L
            audioEngine.setCrossfade(0f, false)
            audioEngine.setActiveDeck(activeDeck)
            audioEngine.setDeckGain(activeDeck, 1f)
            audioEngine.setDeckGain(1 - activeDeck, 0f)
            updateOutputRouteGain(quiet = true)
            val target = heldPosition.coerceIn(0L, track.durationMs.coerceAtLeast(0L))
            assignDeckTrack(activeDeck, track)
            deck(activeDeck).start(track.uri, target) {
                positionMs = 0L
                positionBaseMs = 0L
                positionAnchorFrames = (audioEngine.outputFrames() -
                    audioEngine.outputLatencyFrames()).coerceAtLeast(0L)
                playbackViewModel.updateProgress(0L)
            }
            val primed = audioEngine.awaitDeckReady(activeDeck, minBufferMs = 180, maxWaitMs = 2_500L)
            if (!primed) AppLog.w("输出恢复", "Deck $activeDeck 未达到预缓冲目标")
            positionMs = target
            positionBaseMs = target
            positionAnchorFrames = (audioEngine.outputFrames() -
                audioEngine.outputLatencyFrames()).coerceAtLeast(0L)
            isPlaying = resume
            lastClock = if (resume) SystemClock.elapsedRealtime() else 0L
            pendingResumePlayback = false
            audioEngine.setPaused(!resume)
            reapplyDeckNormalization()
            loadUpcoming()
            status = if (resume) "音频输出已恢复 · 已继续播放" else "音频输出已恢复 · 保持暂停"
            syncMedia(forceState = true)
            publishPlayerState()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLog.e("输出恢复", "解码器重建失败: " + (error.message ?: error.javaClass.simpleName))
            status = AUDIO_OUTPUT_UNAVAILABLE_STATUS
            if (track != null && requestGeneration == playRequestId &&
                index == currentIndex && audioEngine.isOutputRunning()
            ) {
                pendingPlayRequest = PendingPlayRequest(
                    index, "output-recovery", !resume, false,
                    heldPosition.coerceAtMost(track.durationMs), ++playRequestId
                )
            }
        } finally {
            outputDeckRebuildInFlight = false
            if (pendingPlayRequest != null && audioEngine.isOutputRunning()) {
                handleOutputAvailable()
            }
            if (routeRestartPending) {
                routeRestartPending = false
                restartOutputAfterRouteChange()
            }
        }
    }
}

internal fun PlaybackController.resumePlaybackNow(message: String) {
    isPlaying = true
    positionBaseMs = positionMs
    positionAnchorFrames = (
        audioEngine.outputFrames() -
            audioEngine.outputLatencyFrames()
        ).coerceAtLeast(0L)
    lastClock = SystemClock.elapsedRealtime()
    audioEngine.setPaused(false)
    status = message
    syncMedia(forceState = true)
    publishPlayerState()
}

internal fun PlaybackController.requestResumePlayback(message: String) {
    pendingResumePlayback = true
    val requestId = ++resumeRequestId
    activityScope.launch {
        val ready = runCatching { ensureOutputReady() }.getOrDefault(false)
        if (requestId != resumeRequestId) return@launch
        if (!ready) {
            status = if (status == AUDIO_OUTPUT_UNAVAILABLE_STATUS) {
                AUDIO_OUTPUT_UNAVAILABLE_STATUS
            } else {
                "正在恢复音频输出…"
            }
            syncMedia(forceState = true)
            publishPlayerState()
            return@launch
        }
        pendingResumePlayback = false
        resumePlaybackNow(message)
    }
}

internal fun PlaybackController.retryAudioOutputImpl() {
    if (outputRetryInFlight) return
    outputRetryInFlight = true
    activityScope.launch {
        val ready = runCatching {
            withContext(Dispatchers.IO) { audioEngine.restartOutput() }
        }.getOrDefault(false)
        outputRetryInFlight = false
        engineStarted = true
        if (ready) {
            handleOutputAvailable()
        } else {
            status = AUDIO_OUTPUT_UNAVAILABLE_STATUS
        }
        syncMedia(forceState = true)
        publishPlayerState()
    }
}
