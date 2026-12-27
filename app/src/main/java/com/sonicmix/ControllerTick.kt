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

internal fun PlaybackController.runTick(self: Runnable) {
    val now = SystemClock.elapsedRealtime()
    if (isPlaying && currentIndex in tracks.indices) {
        // Detect output streams that stop without a device-change notification.
        // The existing restart path performs all teardown/reopen work on Dispatchers.IO.
        if (audioEngine.isNewEngineActive &&
            !outputHealthCheckInFlight && now - lastOutputHealthCheckAt >= 1_000L) {
            lastOutputHealthCheckAt = now
            outputHealthCheckInFlight = true
            activityScope.launch {
                val running = withContext(Dispatchers.IO) { audioEngine.isOutputRunning() }
                outputHealthCheckInFlight = false
                if (isPlaying && audioEngine.isNewEngineActive && !running) {
                    AppLog.w("输出恢复", "检测到新引擎输出流停止，准备重建输出")
                    restartOutputAfterRouteChange()
                }
            }
        }
        if (audioEngine.isPrototypeOutput && now - lastNewEngineDiagnosticsAt >= 5_000L) {
            lastNewEngineDiagnosticsAt = now
            audioEngine.logDiagnostics()
        }
        if (now - lastUnderrunPoll >= 5_000L) {
            lastUnderrunPoll = now
            for (deckIndex in 0..1) {
                val count = audioEngine.underrunFrames(deckIndex)
                if (count > lastUnderrunFrames[deckIndex]) {
                    val stats = audioEngine.deckStats(deckIndex)
                    val available = stats.getOrNull(2) ?: -1L
                    Log.w("SonicMixAudio", "Deck $deckIndex underrun +${count - lastUnderrunFrames[deckIndex]} frames (total=$count, ringAvailable=$available)")
                    AppLog.w("欠载", "Deck $deckIndex +${count - lastUnderrunFrames[deckIndex]} 帧 (累计 $count, 环形缓冲剩余 $available 帧) — 解码/重采样没跟上")
                    lastUnderrunFrames[deckIndex] = count
                }
            }
            val snapTrack = tracks.getOrNull(currentIndex)
            AppLog.i("状态", "pos=${positionMs / 1000}s deck=$activeDeck 欠载帧=${audioEngine.underrunFrames(0)}/${audioEngine.underrunFrames(1)} 环形=${audioEngine.deckStats(activeDeck).getOrNull(2) ?: -1} 曲目=${snapTrack?.title ?: "?"} | ${audioEngine.streamInfo()}")
            val xRuns = audioEngine.outputXRunCount()
            if (xRuns >= 0) {
                if (lastOutputXRunCount >= 0 && xRuns > lastOutputXRunCount) {
                    Log.w("SonicMixAudio", "Oboe output XRun +${xRuns - lastOutputXRunCount} (total=$xRuns)")
                    AppLog.w("XRun", "输出端 +${xRuns - lastOutputXRunCount} (累计 $xRuns) — 输出缓冲被读空")
                }
                lastOutputXRunCount = xRuns
            }
        }
        val chainFrame = audioEngine.takeChainFrame()
        if (chainFrame >= 0L) finishChainHandoff(chainFrame)
        advanceTempoGlide(now)
        updatePlaybackPosition()
        lastClock = now
        if (sessionRestorer.isSaveDue(now)) {
            saveSession()
            sessionRestorer.markSaved(now)
        }
        val current = tracks[currentIndex]
        val remaining = current.durationMs - positionMs
        if (autoMixEnabled) {
            ensureEdges(current)
            nextTrackIndex()?.let { tracks.getOrNull(it) }?.let {
                ensureEdges(it)
                prepareChorusCandidate(it)
            }
        }
        val gapless = wantsGapless(current)
        if (!gapless) {
            audioEngine.armChain(-1)
            chainEndWaitSince = 0L
        }
        if (isMixing && !manualOverrideForTrack) {
            val outputRate = audioEngine.outputSampleRate().coerceAtLeast(1)
            val elapsedMixFrames = (audioEngine.outputFrames() - mixTargetAnchorFrames).coerceAtLeast(0L)
            val fraction = (elapsedMixFrames.toDouble() * 1_000.0 /
                (outputRate.toDouble() * mixDurationMs.coerceAtLeast(1L))).toFloat().coerceIn(0f, 1f)
            // Native DSP evaluates the equal-power curve per output sample.
            // 重叠期间新歌的 WSOLA 速度全程锁定在与旧歌相同的节拍上（拍点才不会慢慢错开）；
            // 回到原速放在过渡结束之后，用 startTempoGlide 在几秒内悄悄完成。
            deck(mixTargetDeck).setTimeStretchRatio(mixTempoSpeed.coerceIn(0.94f, 1.06f))
            if (fraction >= 1f) finishMix()
            else if (mixLabelIndex < 0 && fraction >= MIX_LABEL_FLIP_FRACTION) flipMixLabel()
        } else if (mixPreparing) {
            // Keep the outgoing Deck running while the incoming Deck seeks to its
            // detected first beat and fills its PCM buffer.
        } else if (playbackMode == PlaybackMode.REPEAT_ONE) {
            // Single-repeat never crossfades to the queue's next item.
            // Restart this same track from zero when its decoder reaches EOS.
            if (remaining <= 0L) {
                Log.i("SonicMixTrack", "repeat-one -> replay current index=$currentIndex")
                playIndex(currentIndex, "repeat-one")
            }
        } else if (gapless) {
            armGapless(remaining, now)
        } else if (!manualOverrideForTrack && tracks.size > 1 && (autoMixEnabled ||
                tracks.getOrNull(nextTrackIndex() ?: -1)?.let { customRule(current, it) } != null)) {
            val nextIndex = nextTrackIndex()
            val nextTrack = nextIndex?.let { tracks.getOrNull(it) }
            val plan = nextTrack?.let {
                val basePlan = if (playbackMode == PlaybackMode.SMART_DJ) buildAutoMixPlan(current, it)
                else buildStandardTransitionPlan(current, it)
                if (playbackMode == PlaybackMode.SMART_DJ) {
                    buildChorusToChorusPlan(current, it, basePlan)
                } else basePlan
            }
            val pastManualExit = plan != null && plan.transitionMode == "custom" &&
                deck(activeDeck).estimatedPlaybackPositionMs() >=
                plan.startPositionMs + plan.durationMs
            if (plan != null && !pastManualExit && now >= mixRetryAfterElapsedMs &&
                deck(activeDeck).estimatedPlaybackPositionMs() >= (plan.startPositionMs - MIX_PREP_LEAD_MS).coerceAtLeast(0L)
            ) {
                beginMix(false)
            } else if (remaining <= 0L) {
                if (nextIndex != null) {
                    Log.i("SonicMixTrack", "auto-end -> playIndex($nextIndex)")
                    playIndex(nextIndex, "auto-end")
                } else finishQueueAtEnd()
            }
        } else if (remaining <= 0L) {
            val nextIndex = nextTrackIndex()
            if (nextIndex != null) {
                Log.i("SonicMixTrack", "auto-end -> playIndex($nextIndex)")
                playIndex(nextIndex, "auto-end")
            } else finishQueueAtEnd()
        }
    } else {
        lastClock = 0L
    }
    if (now - lastMediaSyncAt >= 1_000L) {
        lastMediaSyncAt = now
        syncMedia()
    }
    publishPlayerState()
    handler.postDelayed(self, if (isPlaying) 200L else 500L)
}
