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

internal fun PlaybackController.normalization(track: Track): Normalization? {
    val useAlbumTag = track.replayGainTrackDb?.isFinite() != true && track.replayGainAlbumDb?.isFinite() == true
    val replayGainDb = (if (useAlbumTag) track.replayGainAlbumDb else track.replayGainTrackDb)?.takeIf { it.isFinite() }
    val tagGainDb = replayGainDb ?: track.soundCheckGainDb?.takeIf { it.isFinite() }
    val soundCheckTag = replayGainDb == null && track.soundCheckGainDb?.isFinite() == true
    val measured = loudnessById[track.id] ?: quickLoudnessById[track.id]
    val tuning = AudioTuning.values
    val gainDb: Float
    val peak: Float?
    when {
        // ReplayGain tags bring a track to -18 LUFS; shift to our target.
        tagGainDb != null -> {
            gainDb = if (soundCheckTag) tagGainDb else tagGainDb + (tuning.targetLufs - REPLAY_GAIN_REFERENCE_LUFS)
            peak = (if (useAlbumTag) track.replayGainAlbumPeak else track.replayGainTrackPeak)
                ?: track.soundCheckPeak
                ?: measured?.samplePeak
        }
        measured != null -> {
            gainDb = tuning.targetLufs - measured.integratedLufs
            peak = measured.samplePeak
        }
        else -> return null // not measured yet; the urgent analysis will update this shortly
    }
    val wanted = Math.pow(10.0, gainDb.coerceIn(MIN_GAIN_DB, tuning.maxBoostDb).toDouble() / 20.0).toFloat()
    var gain = wanted
    // Peak budget over the whole chain (normalization * route gain * global gain).
    //  - Limiter ON  : the limiter may shave up to `limiterAllowanceDb` off a track's peaks
    //                  (only when "peak aware boost" is enabled).
    //  - Limiter OFF : nothing is allowed above the ceiling (allowance 0), always. Pure gain must
    //                  never hard-clip; a loud/dynamic track simply gets less boost instead of distorting.
    val budgetActive = !tuning.limiterEnabled || tuning.peakAwareBoost
    if (budgetActive && peak != null && peak.isFinite() && peak > 0f) {
        val allowanceDb = if (tuning.limiterEnabled) tuning.limiterAllowanceDb.coerceIn(0f, 3f) else 0f
        val chainDb = (downstreamGainDb + tuning.globalGainDb).coerceAtLeast(0f)
        val budget = AudioTuning.dbToLinear(tuning.ceilingDb + allowanceDb - chainDb)
        gain = minOf(gain, budget / peak)
    }
    val wantedClamped = wanted.coerceIn(0.000001f, 64f)
    val finalGain = gain.coerceIn(0.000001f, 64f)
    // How far the chain's output peak ends up above the ceiling (= how hard the limiter must work).
    val peakOverDb: Float? = if (peak != null && peak.isFinite() && peak > 0f) {
        val chainLinear = AudioTuning.dbToLinear(downstreamGainDb + tuning.globalGainDb)
        val outPeak = peak * finalGain * chainLinear
        val ceilingLinear = AudioTuning.dbToLinear(tuning.ceilingDb)
        if (outPeak > ceilingLinear) (20.0 * Math.log10((outPeak / ceilingLinear).toDouble())).toFloat() else 0f
    } else null
    return Normalization(finalGain, wantedClamped, finalGain < wantedClamped * 0.999f, peakOverDb)
}

internal fun PlaybackController.normalizationGain(track: Track): Float = normalization(track)?.gain ?: 1f

/** One-line status for the developer screen: what normalization is doing to the current track. */
internal fun PlaybackController.describeNormalizationImpl(): String {
    val id = deckTrackIds[activeDeck] ?: return "当前没有曲目"
    val track = tracksSnapshot.firstOrNull { it.id == id } ?: return "当前没有曲目"
    val n = normalization(track) ?: return "这首歌还没测完响度"
    fun db(x: Float) = 20.0 * Math.log10(x.toDouble())
    val applied = String.format(java.util.Locale.US, "%+.1f", db(n.gain))
    val limiterNote = when {
        !AudioTuning.values.limiterEnabled -> "；限幅器关闭：按峰值严格封顶，不会削波"
        n.peakOverDb == null -> "；这首歌没有峰值信息"
        n.peakOverDb < 0.1f -> "；限幅器基本不用压"
        else -> String.format(java.util.Locale.US, "；限幅器峰值最多压约 %.1f dB", n.peakOverDb)
    }
    return if (n.capped) {
        val hint = if (AudioTuning.values.limiterEnabled)
            "被峰值预算卡住了，调目标响度没用；要更响就加大“限幅余量”（压缩会更明显）"
        else
            "被峰值预算卡住了；限幅器关闭时峰值不能超过天花板，要更响请打开限幅器并加大“限幅余量”"
        "归一化 $applied dB（目标需要 " + String.format(java.util.Locale.US, "%+.1f", db(n.wantedGain)) +
            " dB，" + hint + "）" + limiterNote
    } else {
        "归一化 $applied dB（按目标响度，没被卡住）" + limiterNote
    }
}

internal fun PlaybackController.hasReplayGainTag(track: Track): Boolean =
    track.replayGainTrackDb?.isFinite() == true ||
        track.replayGainAlbumDb?.isFinite() == true ||
        track.soundCheckGainDb?.isFinite() == true

internal fun PlaybackController.applyDeckNormalization(deckIndex: Int, track: Track) {
    audioEngine.setNormalizationGain(deckIndex, normalizationGain(track))
}

internal fun PlaybackController.assignDeckTrack(deckIndex: Int, track: Track) {
    deckTrackIds[deckIndex] = track.id
    liveEnergyByDeck[deckIndex].reset()
    applyDeckNormalization(deckIndex, track)
}
