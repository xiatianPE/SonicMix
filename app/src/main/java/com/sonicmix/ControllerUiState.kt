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

internal fun PlaybackController.syncMedia(forceState: Boolean = false) {
    mediaSessionManager.sync(forceState)
}

internal fun PlaybackController.loadArtwork(track: Track) {
    artworkJob?.cancel()
    artworkJob = activityScope.launch {
        val art = try {
            withContext(Dispatchers.IO) {
                val uri = track.albumArtUri ?: return@withContext null
                val raw = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                    ?: return@withContext null
                try {
                    currentCoroutineContext().ensureActive()
                    val longest = max(raw.width, raw.height)
                    if (longest > 512) {
                        val scale = 512f / longest
                        Bitmap.createScaledBitmap(
                            raw,
                            (raw.width * scale).toInt().coerceAtLeast(1),
                            (raw.height * scale).toInt().coerceAtLeast(1),
                            true
                        ).also { if (it !== raw) raw.recycle() }
                    } else raw
                } catch (cancelled: CancellationException) {
                    raw.recycle()
                    throw cancelled
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("SonicMixArtwork", "Unable to load artwork for ${track.title}", error)
            null
        }
        try {
            currentCoroutineContext().ensureActive()
        } catch (cancelled: CancellationException) {
            art?.recycle()
            throw cancelled
        }
        if (tracks.getOrNull(currentIndex)?.id != track.id) {
            art?.recycle()
            return@launch
        }
        val previous = artworkBitmap
        artworkBitmap = art
        artworkTrackId = track.id
        syncMedia()
        if (previous !== art) previous?.recycle()
    }
}

internal fun PlaybackController.publishPlayerState() {
    val shown = shownIndex()
    val labelFlipped = shown != currentIndex
    val current = tracks.getOrNull(shown)
    val currentPosition = if (labelFlipped) {
        deckBPositionMs.coerceIn(0L, current?.durationMs ?: 0L)
    } else positionMs.coerceAtLeast(0L)
    val hasDeckB = hasNext()
    val progressOrigin = if (labelFlipped) 0L else playbackViewModel.progressOriginMs.value
    val previous = _playerState.value

    // The tick runs every 200 ms during playback and every 500 ms while idle.
    // Avoid allocating a new snapshot when the observable state has not changed.
    if (
        previous.currentTrack === current &&
        previous.isPlaying == isPlaying &&
        previous.positionMs == currentPosition &&
        previous.durationMs == (current?.durationMs ?: 0L) &&
        previous.queue === queueTracksSnapshot &&
        previous.index == shown &&
        previous.tracks === tracksSnapshot &&
        previous.isMixing == isMixing &&
        previous.deckBPositionMs == deckBPositionMs &&
        previous.transitionSeconds == transitionSeconds &&
        previous.hasDeckB == hasDeckB &&
        previous.status == status &&
        previous.bpmById === bpmByIdSnapshot &&
        previous.bpmAnalyzing === bpmAnalyzingSnapshot &&
        previous.bpmAnalysisDone == bpmAnalysisDone &&
        previous.bpmAnalysisTotal == bpmAnalysisTotal &&
        previous.bpmAnalysisFound == bpmAnalysisFound &&
        previous.bpmAnalysisRunning == bpmAnalysisRunning &&
        previous.playbackMode == playbackMode &&
        previous.autoMixEnabled == autoMixEnabled &&
        previous.activeDeck == activeDeck &&
        previous.displayOrder === queueSnapshot &&
        previous.progressOriginMs == progressOrigin &&
        previous.loudnessDone == loudnessDone &&
        previous.loudnessTotal == loudnessTotal
    ) return

    _playerState.value = PlayerState(
        currentTrack = current,
        isPlaying = isPlaying,
        positionMs = currentPosition,
        durationMs = current?.durationMs ?: 0L,
        queue = queueTracksSnapshot,
        index = shown,
        tracks = tracksSnapshot,
        isMixing = isMixing,
        deckBPositionMs = deckBPositionMs,
        transitionSeconds = transitionSeconds,
        hasDeckB = hasDeckB,
        status = status,
        bpmById = bpmByIdSnapshot,
        bpmAnalyzing = bpmAnalyzingSnapshot,
        bpmAnalysisDone = bpmAnalysisDone,
        bpmAnalysisTotal = bpmAnalysisTotal,
        bpmAnalysisFound = bpmAnalysisFound,
        bpmAnalysisRunning = bpmAnalysisRunning,
        playbackMode = playbackMode,
        autoMixEnabled = autoMixEnabled,
        activeDeck = activeDeck,
        displayOrder = queueSnapshot,
        progressOriginMs = progressOrigin,
        loudnessDone = loudnessDone,
        loudnessTotal = loudnessTotal
    )
}
