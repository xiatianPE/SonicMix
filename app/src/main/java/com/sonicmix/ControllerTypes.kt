package com.sonicmix

import com.sonicmix.library.LevelCurve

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

internal data class PendingPlayRequest(
    val index: Int,
    val source: String,
    val startPaused: Boolean,
    val persistTrackChange: Boolean,
    val startPositionMs: Long,
    val requestId: Int,
)

internal data class TrackEdges(
    val soundStartMs: Long?,
    val soundEndMs: Long?,
    val vocalStartMs: Long?,
    val vocalEndMs: Long?,
    val headLevels: LevelCurve? = null,
    val tailLevels: LevelCurve? = null,
)

internal data class AutoMixPlan(
    val startPositionMs: Long,
    val durationMs: Long,
    val targetStartMs: Long,
    val tempoSpeed: Float,
    /** 旧歌在过渡前向共同中间速度靠拢的倍率。 */
    val outgoingTempoSpeed: Float = 1f,
    val beatCount: Int,
    /** 低频交接点相对淡入起点的毫秒偏移，落在旧歌的下拍上；0 表示用默认的“中点”。 */
    val bassSwapCenterMs: Long = 0L,
    /** 低频交接窗口的半宽（约半拍）；0 表示用默认宽度。 */
    val bassSwapHalfWidthMs: Long = 0L,
    val transitionMode: String = "smooth_fade",
    val transitionReason: String = "fallback",
    val speedRatio: Float = tempoSpeed,
    /** 过渡中段同时保留两首歌的人声。 */
    val duet: Boolean = false,
    /** 旧歌整段缓出、新歌最后四分之一才淡入。 */
    val lateEntry: Boolean = false,
    val bassSwap: Boolean = true,
    /** 手动指定了进入点：缩短重叠时同步后移下一首的起点。 */
    val alignEnter: Boolean = false,
    /** Native DSP profile：0 为中性，非 0 才允许启用可选滤波。 */
    val dspProfile: Int = 0,
    /** And-Mix 策略层：beat_matched / smart / dead_air / fallback。 */
    val strategy: String = "fallback",
    /** 舞曲、滤波交叉淡化、嘻哈、流行或通用节拍策略。 */
    val strategyFamily: String = "general",
    /** 本地候选评分，仅用于策略选择与日志，不改变音量。 */
    val strategyScore: Float = 0f,
)

internal class LiveEnergyState {
    @Volatile var timeMs: Long = 0L
    @Volatile var currentRms: Float = 0f
    @Volatile var peakRms: Float = 0f
    fun reset() { timeMs = 0L; currentRms = 0f; peakRms = 0f }
    fun update(atMs: Long, rms: Float) {
        if (!rms.isFinite() || rms < 0f) return
        val dt = if (timeMs > 0L) (atMs - timeMs).coerceIn(1L, 500L) else 1_500L
        timeMs = atMs
        currentRms += (rms - currentRms) * (dt / 1_500f).coerceAtMost(1f)
        if (currentRms > peakRms) peakRms = currentRms
    }
}
/**
 * Automatic loudness normalization; target, boost limit and limiter allowance come from the
 * developer-mode [AudioTuning] values (defaults: -11 LUFS like Spotify Loud).
 * Source priority: embedded ReplayGain track gain -> measured BS.1770 loudness -> unity until measured.
 * Quiet tracks are boosted (up to the configured max boost) only while the peak stays under the
 * limiter ceiling plus the configured allowance, so the limiter never shaves more than that.
 */
internal class Normalization(val gain: Float, val wantedGain: Float, val capped: Boolean, val peakOverDb: Float?)

internal const val REPLAY_GAIN_REFERENCE_LUFS = -18f // ReplayGain 2.0 tag reference level
internal const val MIN_GAIN_DB = -30f
internal const val ROUTE_RESTART_DEBOUNCE_MS = 350L
internal const val MIX_PREP_LEAD_MS = 4_000L
internal const val MIX_PREP_RETRY_DELAY_MS = 1_000L
internal const val MIX_LABEL_FLIP_FRACTION = 0.5f
internal const val MIX_LOCKED_MIN_OVERLAP_MS = 8_000L
internal const val MIX_MAX_OVERLAP_MS = 16_000L
internal const val CHORUS_MIN_ENERGY_RATIO = 0.55f
internal const val VOCAL_OPENING_MS = 1_500L
internal const val DIRECT_CUT_MS = 40L
internal const val DIRECT_CUT_ALWAYS = true
internal const val MIX_TAIL_GUARD_MS = 400L
internal const val LATE_START_TOLERANCE_MS = 30L
internal const val LATE_PREP_ALLOWANCE_MS = 500L
internal const val MIX_MIN_OVERLAP_MS = 8_000L
internal const val MIX_MAX_SKIP_INTRO_MS = 60_000L
