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

/** 切歌或歌词设置变化时，在后台读取当前曲目的歌词。 */
internal fun PlaybackController.edgeKey(track: Track): String {
    val prefs = ctx.getSharedPreferences("sonicmix_visual_preferences", Context.MODE_PRIVATE)
    val online = prefs.getBoolean("lyrics_online_enabled", true)
    val mode = LyricsSourceMode.fromKey(prefs.getString("lyrics_source_mode", null))
    return "${track.id}|${track.modifiedTimeSec}|$online|${mode.key}"
}

internal fun PlaybackController.ensureEdges(track: Track) {
    val key = edgeKey(track)
    if (key in edgesByKey || !edgeJobs.add(key)) return
    val prefs = ctx.getSharedPreferences("sonicmix_visual_preferences", Context.MODE_PRIVATE)
    val online = prefs.getBoolean("lyrics_online_enabled", true)
    val mode = LyricsSourceMode.fromKey(prefs.getString("lyrics_source_mode", null))
    activityScope.launch {
        val lyrics = try {
            withContext(Dispatchers.IO) { LyricsRepository.load(ctx, track, allowOnline = online, mode = mode) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w("AutoMix", "lyrics unavailable: ${e.message}")
            null
        }
        val lyricStart = lyrics?.let { VocalEnd.estimateStart(it) }
        val lyricEnd = lyrics?.let { VocalEnd.estimate(it) }
        suspend fun scan(head: Boolean, needVocal: Boolean) = try {
            withContext(Dispatchers.Default) {
                VocalDetector.scan(ctx, track.uri, track.durationMs, head, needVocal)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w("AutoMix", "edge scan failed: ${e.message}")
            null
        }
        // 歌词可靠时以歌词为准（模型容易把乐器当成人声），没有歌词才用模型兜底。
        val head = scan(head = true, needVocal = lyricStart == null)
        val tail = scan(head = false, needVocal = lyricEnd == null)
        val edges = TrackEdges(
            soundStartMs = head?.soundMs,
            soundEndMs = tail?.soundMs,
            vocalStartMs = lyricStart ?: head?.vocalMs,
            vocalEndMs = lyricEnd ?: tail?.vocalMs,
            headLevels = head?.levels,
            tailLevels = tail?.levels
        )
        edgesByKey[key] = edges
        edgeJobs.remove(key)
        AppLog.i("AutoMix", "edges track=${track.title} $edges durationMs=${track.durationMs}")
    }
}

/** Camelot-wheel compatibility: same slot, adjacent slot, or same slot A/B. */
internal fun PlaybackController.areKeysHarmonicallyCompatible(first: Int, second: Int): Boolean {
    if (first !in 0..23 || second !in 0..23) return false
    val major = intArrayOf(8, 3, 10, 5, 0, 7, 2, 9, 4, 11, 6, 1)
    val minor = intArrayOf(5, 0, 7, 2, 9, 4, 11, 6, 1, 8, 3, 10)
    fun slot(key: Int): Pair<Int, Char> =
        (if (key >= 12) minor else major).indexOf(key % 12).plus(1) to if (key >= 12) 'A' else 'B'
    val (a, am) = slot(first)
    val (b, bm) = slot(second)
    val distance = kotlin.math.abs(a - b)
    return (a == b) || distance == 1 || distance == 11
}
