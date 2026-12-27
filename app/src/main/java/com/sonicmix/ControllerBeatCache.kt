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

internal fun PlaybackController.beatCacheKey(track: Track) = "beat6:${track.filePath}:${track.modifiedTimeSec}"

internal fun PlaybackController.encodeBeatAnalysis(value: TrackBeatAnalysis): String =
    listOf(
        value.bpm,
        value.beatPeriodMs,
        value.firstBeatMs,
        value.outroStartMs ?: -1L,
        value.energyDropStartMs ?: -1L,
        (value.confidence * 10_000f).toInt(),
        value.lateBeatPeriodMs,
        value.lateAnchorMs,
        value.lateAnchorBeatIndex,
        value.barOffsetBeats,
        value.introSilenceMs,
        value.phraseBoundariesMs.joinToString(";"),
        value.introEndMs ?: -1L,
        value.chorusStartMs ?: -1L,
        value.outroPhraseStartMs ?: -1L,
        (value.phraseConfidence * 10_000f).toInt(),
        value.keyIndex,
        (value.keyConfidence * 10_000f).toInt()
    ).joinToString(",")

internal fun PlaybackController.decodeBeatAnalysis(value: String?): TrackBeatAnalysis? {
    return runCatching {
        val fields = value?.split(",") ?: return@runCatching null
        if (fields.size != 16 && fields.size != 18) return@runCatching null
        val bpm = fields[0].toDouble()
        val period = fields[1].toDouble()
        val firstBeat = fields[2].toDouble()
        val outro = fields[3].toLong().takeIf { it >= 0L }
        val energyDrop = fields[4].toLong().takeIf { it >= 0L }
        val confidence = fields[5].toInt() / 10_000f
        val latePeriod = fields[6].toDouble()
        val lateAnchor = fields[7].toDouble()
        val lateIndex = fields[8].toInt()
        val barOffset = fields[9].toInt().coerceIn(0, 3)
        val introSilence = fields[10].toLong().coerceAtLeast(0L)
        val phraseBoundaries = fields[11].takeIf { it.isNotBlank() }?.split(";")?.mapNotNull { it.toLongOrNull() } ?: emptyList()
        val introEnd = fields[12].toLong().takeIf { it >= 0L }
        val chorusStart = fields[13].toLong().takeIf { it >= 0L }
        val outroPhraseStart = fields[14].toLong().takeIf { it >= 0L }
        val phraseConfidence = (fields[15].toInt() / 10_000f).coerceIn(0f, 1f)
        val keyIndex = fields.getOrNull(16)?.toIntOrNull()?.takeIf { it in 0..23 } ?: -1
        val keyConfidence = (fields.getOrNull(17)?.toIntOrNull()?.div(10_000f) ?: 0f).coerceIn(0f, 1f)
        val hasBeatGrid = bpm in 60.0..180.0 && period > 0.0 && latePeriod > 0.0
        val energyOnly = bpm == 0.0 && period == 0.0
        if ((!hasBeatGrid && !energyOnly) || firstBeat < 0.0 || !firstBeat.isFinite()) return@runCatching null
        TrackBeatAnalysis(
            bpm, period, firstBeat, outro, energyDrop, confidence.coerceIn(0f, 1f),
            latePeriod, lateAnchor, lateIndex, barOffset, introSilence,
            phraseBoundaries, introEnd, chorusStart, outroPhraseStart, phraseConfidence,
            keyIndex, keyConfidence
        )
    }.getOrNull()
}
