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

/**
 * 播放引擎 + MediaSession + 通知 的唯一持有者。
 * 生命周期跟进程 / PlaybackService 走，而不是跟 Activity：
 * Activity 被销毁（甚至从最近任务划掉前）音乐都不会中断，Activity 只是它的一个界面。
 */
private data class PendingPlayRequest(
    val index: Int,
    val source: String,
    val startPaused: Boolean,
    val persistTrackChange: Boolean,
    val startPositionMs: Long,
    val requestId: Int,
)

private data class TrackEdges(
    val soundStartMs: Long?,
    val soundEndMs: Long?,
    val vocalStartMs: Long?,
    val vocalEndMs: Long?,
)

private data class AutoMixPlan(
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
    val bassSwap: Boolean = true,
)

class PlaybackController private constructor(context: Context) : PlaybackActions {
    private val ctx: Context = context.applicationContext
    val playbackViewModel = PlaybackViewModel()
    private val _playerState = MutableStateFlow(PlayerState())
    val playerState: StateFlow<PlayerState> = _playerState.asStateFlow()
    private var controlReceiverRegistered = false
    private var artworkBitmap: Bitmap? = null
    private var artworkTrackId = Long.MIN_VALUE
    private var artworkJob: Job? = null
    private lateinit var mediaSessionManager: PlaybackMediaSessionManager
    // 通知栏按钮 → 同一套播放逻辑
    private val controlReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_PREVIOUS -> previousAction()
                ACTION_TOGGLE -> togglePlayback()
                ACTION_NEXT -> nextAction()
            }
        }
    }
    val tracks = mutableStateListOf<Track>()
    val queueOrder = mutableStateListOf<Int>()
    private val queueManager = PlaybackQueueManager()
    private var isPlaylistQueue = false
    /** Stable playlist source order; queueOrder is the active playback permutation. */
    private val playlistQueueSource = mutableListOf<Int>()
    /** 手动指定“下一首播放”的曲目，队列重排后仍排在当前曲目后面。 */
    private val pinnedNext = mutableListOf<Int>()
    val bpmById = mutableStateMapOf<Long, Int>()
    val bpmAnalyzing = mutableStateMapOf<Long, Boolean>()
    @set:kotlin.jvm.JvmName("setPlaybackModeState")
    var playbackMode by mutableStateOf(PlaybackMode.SEQUENTIAL)
        private set
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val beatAnalysisById = HashMap<Long, TrackBeatAnalysis>()
    private var bpmAnalysisDone = 0
    private var bpmAnalysisTotal = 0
    private var bpmAnalysisFound = 0
    private var bpmAnalysisRunning = false
    private var smartQueueGeneration = 0
    private var smartQueueDebounceJob: Job? = null
    private var tracksSnapshot: List<Track> = emptyList()
    private var queueSnapshot: List<Int> = emptyList()
    private var queueTracksSnapshot: List<Track> = emptyList()
    private var bpmByIdSnapshot: Map<Long, Int> = emptyMap()
    private var bpmAnalyzingSnapshot: Map<Long, Boolean> = emptyMap()
    private var audioManager: AudioManager? = null
    private var noisyReceiverRegistered = false
    private lateinit var audioFocusManager: AudioFocusManager
    private var lastUnderrunPoll = 0L
    private var lastNewEngineDiagnosticsAt = 0L
    private var lastOutputHealthCheckAt = 0L
    private var outputHealthCheckInFlight = false
    private var lastOutputXRunCount = -1
    private var lastMediaSyncAt = 0L
    private val lastUnderrunFrames = LongArray(2)
    private val noisyReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && isPlaying) {
                updatePlaybackPosition()
                positionBaseMs = positionMs
                isPlaying = false
                lastClock = 0L
                audioEngine.setPaused(true)
                status = "音频输出设备已断开 · 已暂停"
            }
        }
    }
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.any { it.isSink }) restartOutputAfterRouteChange()
        }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.isSink }) restartOutputAfterRouteChange()
        }
    }
    private val bpmPrefs by lazy { ctx.getSharedPreferences("sonicmix_bpm_cache", Context.MODE_PRIVATE) }
    private val sessionStore by lazy { SessionStore(ctx) }
    private val sessionRestorer by lazy {
        SessionRestorer(
            store = sessionStore,
            tracks = { tracks.toList() },
            queueOrder = queueOrder,
            playlistQueueSource = playlistQueueSource,
            refreshQueueSnapshots = ::refreshQueueSnapshots,
            applySessionSettings = { session ->
                playbackMode = runCatching { PlaybackMode.valueOf(session.playbackMode) }
                    .getOrDefault(PlaybackMode.SEQUENTIAL)
                autoMixEnabled = session.autoMixEnabled
                transitionSeconds = session.transitionSeconds.coerceIn(2, 16)
                    .let { value -> (value / 2) * 2 }
                isPlaylistQueue = session.isPlaylistQueue
            },
            restorePausedTrack = { index, savedPositionMs ->
                playIndex(
                    index,
                    "session-restore",
                    startPaused = true,
                    persistTrackChange = false,
                    startPositionMs = savedPositionMs
                )
            },
            clearCurrentTrack = {
                currentIndex = -1
                positionMs = 0L
                positionBaseMs = 0L
            },
            updatePlaybackPosition = ::updatePlaybackPosition,
            isPlaying = { isPlaying },
            currentIndex = { currentIndex },
            positionMs = { positionMs },
            currentTrackId = { tracks.getOrNull(currentIndex)?.id ?: -1L },
            queueTrackIds = { queueOrder.mapNotNull { tracks.getOrNull(it)?.id } },
            playbackMode = { playbackMode },
            isPlaylistQueue = { isPlaylistQueue },
            autoMixEnabled = { autoMixEnabled },
            transitionSeconds = { transitionSeconds }
        )
    }
    private var scanJob: Job? = null
    private var refreshJob: Job? = null
    /** 已请求系统重新读取过的文件，避免反复请求。 */
    private val rescanRequested = mutableSetOf<String>()
    private val refreshRunnable = Runnable { syncLibrary() }
    private var archiveJob: Job? = null
    private val libraryStore by lazy { MusicLibraryStore(ctx) }
    private val deckTrackIds = arrayOfNulls<Long>(2)
    private class LiveEnergyState {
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
    private val liveEnergyByDeck = Array(2) { LiveEnergyState() }
    private val chorusCandidates = ConcurrentHashMap<Long, ChorusCandidate>()
    private val chorusAnalysisInFlight = HashSet<Long>()
    private val chorusAnalysisAttempted = HashSet<Long>()
    private var lastChorusDecisionLogKey = ""
    private val chorusEnergyRatioByPair = HashMap<String, Float>()
    private val audioPrefs by lazy { ctx.getSharedPreferences("sonicmix_audio_preferences", Context.MODE_PRIVATE) }
    private val audioEngine by lazy { PlaybackAudioRouter(ctx, audioPrefs) }
    // Automatic loudness normalization (no user-adjustable settings).
    private val loudnessStore by lazy { com.sonicmix.library.LoudnessStore(ctx) }
    private val loudnessById = HashMap<Long, com.sonicmix.library.LoudnessResult>()
    // Quick estimates stay separate so they never suppress or stall the full-scan X/Y queue.
    private val quickLoudnessById = HashMap<Long, com.sonicmix.library.LoudnessResult>()

    private val analysisCoordinator by lazy {
        AnalysisCoordinator(
            context = ctx,
            scope = activityScope,
            loudnessStore = loudnessStore,
            bpmById = bpmById,
            bpmAnalyzing = bpmAnalyzing,
            beatAnalysisById = beatAnalysisById,
            loudnessById = loudnessById,
            quickLoudnessById = quickLoudnessById,
            readBeatCache = { track -> decodeBeatAnalysis(bpmPrefs.getString(beatCacheKey(track), null)) },
            writeBeatCache = { track, analysis ->
                bpmPrefs.edit()
                    .putInt("bpm2:" + track.filePath + ":" + track.modifiedTimeSec, analysis.bpm.roundToInt())
                    .putString(beatCacheKey(track), encodeBeatAnalysis(analysis))
                    .apply()
            },
            hasReplayGainTag = ::hasReplayGainTag,
            normalizationLogValues = { track ->
                val n = normalization(track)
                (n?.gain ?: 1f) to n?.peakOverDb
            },
            applyTrackNormalization = { track ->
                deckTrackIds.forEachIndexed { deckIndex, id ->
                    if (id == track.id) applyDeckNormalization(deckIndex, track)
                }
            },
            currentTrackCount = { tracksSnapshot.size },
            onBpmProgress = { done, total, found, running ->
                bpmAnalysisDone = done
                bpmAnalysisTotal = total
                bpmAnalysisFound = found
                bpmAnalysisRunning = running
            },
            onBpmSnapshotsChanged = { bpmSnapshot, analyzingSnapshot ->
                bpmByIdSnapshot = bpmSnapshot
                bpmAnalyzingSnapshot = analyzingSnapshot
            },
            onBpmBatchStarted = {
                smartQueueGeneration++
                smartQueueDebounceJob?.cancel()
                smartQueueDebounceJob = null
            },
            shouldRebuildSmartQueue = {
                playbackMode == PlaybackMode.SMART_DJ && currentIndex in tracks.indices && !isMixing
            },
            rebuildSmartQueue = { rebuildSmartQueue(currentIndex, debounceMs = 800L) },
            setLoudnessProgress = { done, total ->
                loudnessDone = done
                loudnessTotal = total
            },
            publishPlayerState = ::publishPlayerState,
        )
    }
    // Progress of the current scan's analysis batch (only tracks that actually need measuring).
    private var loudnessTotal = 0
    private var loudnessDone = 0
    var currentIndex by mutableIntStateOf(-1)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var isMixing by mutableStateOf(false)
        private set
    var status by mutableStateOf("正在整理本地音乐…")
        private set
    var positionMs by mutableLongStateOf(0L)
        private set
    var deckBPositionMs by mutableLongStateOf(0L)
        private set
    private var positionBaseMs by mutableLongStateOf(0L)
    private var positionAnchorFrames by mutableLongStateOf(0L)
    private var mixTargetAnchorFrames by mutableLongStateOf(0L)
    @set:kotlin.jvm.JvmName("setTransitionSecondsState")
    var transitionSeconds by mutableIntStateOf(4)
        private set
    var manualCrossfadeSeconds by mutableIntStateOf(
        ctx.getSharedPreferences("sonicmix_playback_preferences", Context.MODE_PRIVATE)
            .getInt("manual_crossfade_seconds", 4).coerceIn(0, 12)
    )
        private set
    private val manualSpeedPrefs by lazy { ctx.getSharedPreferences("sonicmix_playback_preferences", Context.MODE_PRIVATE) }
    var manualSpeedAmountA by mutableFloatStateOf(manualSpeedPrefs.getFloat("manual_speed_a_amount", 0f).coerceIn(-6f, 6f))
        private set
    var manualSpeedStartA by mutableFloatStateOf(manualSpeedPrefs.getFloat("manual_speed_a_start", 0f).coerceIn(0f, 0.98f))
        private set
    var manualSpeedCurveA by mutableFloatStateOf(manualSpeedPrefs.getFloat("manual_speed_a_curve", 1f).coerceIn(0.4f, 2.5f))
        private set
    // 兼容旧版本：原有单套参数迁移为 Deck B（下一首）的默认参数。
    var manualSpeedAmountB by mutableFloatStateOf(manualSpeedPrefs.getFloat("manual_speed_b_amount", manualSpeedPrefs.getFloat("manual_speed_amount", 0f)).coerceIn(-6f, 6f))
        private set
    var manualSpeedStartB by mutableFloatStateOf(manualSpeedPrefs.getFloat("manual_speed_b_start", manualSpeedPrefs.getFloat("manual_speed_start", 0f)).coerceIn(0f, 0.98f))
        private set
    var manualSpeedCurveB by mutableFloatStateOf(manualSpeedPrefs.getFloat("manual_speed_b_curve", manualSpeedPrefs.getFloat("manual_speed_curve", 1f)).coerceIn(0.4f, 2.5f))
        private set
    private val manualSpeedTargetRatios = floatArrayOf(1f, 1f)
    var eqLowA by mutableFloatStateOf(0f)
        private set
    var eqMidA by mutableFloatStateOf(0f)
        private set
    var eqHighA by mutableFloatStateOf(0f)
        private set
    var eqLowB by mutableFloatStateOf(0f)
        private set
    var eqMidB by mutableFloatStateOf(0f)
        private set
    var eqHighB by mutableFloatStateOf(0f)
        private set
    var manualFadeOutStart by mutableFloatStateOf(0f)
        private set
    var manualFadeInStart by mutableFloatStateOf(0f)
        private set
    var manualFadeOutEnd by mutableFloatStateOf(1f)
        private set
    var manualFadeInEnd by mutableFloatStateOf(1f)
        private set
    var manualTransitionRunning by mutableStateOf(false)
        private set
    private var manualTransitionJob: Job? = null
    private var manualTransitionGeneration = 0
    private var manualCrossfadePreparedTrackId = Long.MIN_VALUE
    var crossfadeValue by mutableFloatStateOf(0f)
        private set
    private var manualOverrideForTrack = false
    private var engineStarted = false
    private var playRequestId = 0
    private var pendingPlayRequest: PendingPlayRequest? = null
    private var pendingResumePlayback = false
    private var resumeRequestId = 0
    private var outputRetryInFlight = false
    private var seekRequestId = 0
    var activeDeck = 0
        private set
    private var mixTargetDeck = 1
    private var mixStartPosition = 0L
    private var mixTargetBaseMs = 0L
    private var mixTempoSpeed = 1f
    private var mixPreparing = false
    private var mixPreparationGeneration = 0
    private var mixPreparationJob: Job? = null
    /** Retry a transient incoming-deck preparation failure without disabling AutoMix for the whole track. */
    private var mixRetryAfterElapsedMs = 0L
    /** 当前曲目的人声结束时间（来自歌词）；null = 未知。 */
    /** 每首歌的头尾信息（有声范围、人声位置）；当前曲和下一首都会提前分析。只在主线程访问。 */
    private val edgesByKey = HashMap<String, TrackEdges>()
    private val edgeJobs = HashSet<String>()
    /** AutoMix 过渡过半后，界面/通知改为展示即将接棒的下一首；-1 表示仍展示当前曲目。仅影响“展示”，不影响播放。 */
    private var mixLabelIndex = -1
    private fun shownIndex(): Int =
        if (isMixing && mixLabelIndex in tracks.indices) mixLabelIndex else currentIndex
    private var mixDurationMs = 4_000L
    private var mixStartPositionBase = 0L
    private var lastClock = 0L
    private var mixCompleted = false
    private var gaplessPreparedNextId = Long.MIN_VALUE
    private var gaplessPreparingNextId = Long.MIN_VALUE
    private var gaplessPreparationJob: Job? = null
    var autoMixEnabled by mutableStateOf(true)
    private lateinit var deckA: MediaCodecDeck
    private lateinit var deckB: MediaCodecDeck
    private val handler = Handler(Looper.getMainLooper())
    private val mediaObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = refreshLibrary()
    }
    private val appLogInit = AppLog.init(context.applicationContext)
    private var routeRestartInFlight = false
    private var routeRestartPending = false
    private var outputDeckRebuildPending = false
    private var outputDeckRebuildInFlight = false
    private val routeRestartRunnable = Runnable { performOutputRestartAfterRouteChange() }
    private val tick = object : Runnable {
        override fun run() {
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
                if (manualTransitionRunning) {
                    // 手动过渡拥有两个 Deck 和输出增益；AutoMix 不得覆盖手动推子。
                } else if (isMixing && !manualOverrideForTrack) {
                    val outputRate = audioEngine.outputSampleRate().coerceAtLeast(1)
                    val elapsedMixFrames = (audioEngine.outputFrames() - mixTargetAnchorFrames).coerceAtLeast(0L)
                    val fraction = (elapsedMixFrames.toDouble() * 1_000.0 /
                        (outputRate.toDouble() * mixDurationMs.coerceAtLeast(1L))).toFloat().coerceIn(0f, 1f)
                    // Native DSP evaluates the equal-power curve per output sample.
                    // 重叠期间新歌的 WSOLA 速度全程锁定在与旧歌相同的节拍上（拍点才不会慢慢错开）；
                    // 回到原速放在过渡结束之后，用 startTempoGlide 在几秒内悄悄完成。
                    deck(mixTargetDeck).setTimeStretchRatio(mixTempoSpeed.coerceIn(0.94f, 1.06f))
                    crossfadeValue = fraction
                    if (fraction >= 1f || remaining <= 0L) finishMix()
                    else if (mixLabelIndex < 0 && fraction >= MIX_LABEL_FLIP_FRACTION) flipMixLabel()
                } else if (mixPreparing) {
                    // Keep the outgoing Deck running while the incoming Deck seeks to its
                    // detected first beat and fills its PCM buffer.
                } else if (manualOverrideForTrack && crossfadeValue > 0.001f && remaining <= 0L) {
                    // A manually positioned fader must not restart Deck B from zero at Deck A's EOS.
                    nextTrackIndex()?.let { nextIndex ->
                        tracks.getOrNull(nextIndex)?.let { startManualPromotion(nextIndex, 1 - activeDeck) }
                    } ?: finishQueueAtEnd()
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
                    if (plan != null && now >= mixRetryAfterElapsedMs &&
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
            handler.postDelayed(this, if (isPlaying) 200L else 500L)
        }
    }


    init {
        AudioTuning.load(ctx)
        AudioTuning.onChanged = { onAudioTuningChanged() }
        audioEngine.applyTuning(AudioTuning.values)
        val routedPcmOutput = audioEngine
        deckA = MediaCodecDeck(
            ctx, 0, pcmOutput = routedPcmOutput,
            onDecodedEnergy = { deckIndex, timeMs, rms, _ -> liveEnergyByDeck[deckIndex].update(timeMs, rms) }
        ) { error ->
            if (error != null) handler.post { status = "解码错误：$error" }
        }
        deckB = MediaCodecDeck(
            ctx, 1, pcmOutput = routedPcmOutput,
            onDecodedEnergy = { deckIndex, timeMs, rms, _ -> liveEnergyByDeck[deckIndex].update(timeMs, rms) }
        ) { error ->
            if (error != null) handler.post { status = "解码错误：$error" }
        }
        audioEngine.setOutputRecoveryListener { state, failures ->
            handler.post { handleOutputRecoveryState(state, failures) }
        }
        mediaSessionManager = PlaybackMediaSessionManager(
            context = ctx,
            handler = handler,
            currentTrack = { tracks.getOrNull(shownIndex()) },
            isPlaying = { isPlaying },
            positionMs = { if (shownIndex() != currentIndex) deckBPositionMs else positionMs },
            currentArtwork = { track ->
                if (artworkTrackId == track.id) artworkBitmap else null
            },
            onTogglePlayback = ::togglePlayback,
            onNext = ::nextAction,
            onPrevious = ::previousAction,
            onSeek = ::seekToPosition
        )
        audioFocusManager = AudioFocusManager(
            context = ctx,
            handler = handler,
            isPlaying = { isPlaying },
            pausePlayback = { message ->
                updatePlaybackPosition()
                positionBaseMs = positionMs
                isPlaying = false
                lastClock = 0L
                pendingResumePlayback = false
                resumeRequestId++
                audioEngine.setPaused(true)
                status = message
                saveSession()
                syncMedia(forceState = true)
                publishPlayerState()
            },
            resumePlayback = {
                requestResumePlayback("已恢复播放")
            },
            setMasterGain = { gain -> audioEngine.setMasterGain(gain) },
            setStatus = { status = it }
        )
        val controlFilter = IntentFilter().apply {
            addAction(ACTION_PREVIOUS)
            addAction(ACTION_TOGGLE)
            addAction(ACTION_NEXT)
        }
        ContextCompat.registerReceiver(ctx, controlReceiver, controlFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        controlReceiverRegistered = true
        audioManager = ctx.getSystemService(AudioManager::class.java)
        val noisyFilter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        ContextCompat.registerReceiver(ctx, noisyReceiver, noisyFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        noisyReceiverRegistered = true
        audioManager?.registerAudioDeviceCallback(audioDeviceCallback, handler)
        ctx.contentResolver.registerContentObserver(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, mediaObserver,
        )
        handler.post(tick)
        SleepTimer.onExpire = {
            pendingResumePlayback = false
            resumeRequestId++
            audioFocusManager.cancelPendingResume()
            if (isPlaying) togglePlayback()
            status = "睡眠定时结束 · 已暂停"
            publishPlayerState()
        }

        // Restore the last successful library snapshot instead of querying MediaStore on every launch.
        val hasCachedSnapshot = runCatching { libraryStore.hasSnapshot() }.getOrDefault(false)
        if (hasCachedSnapshot) {
            val cachedTracks = runCatching { libraryStore.load() }
                .onFailure { Log.e("SonicMixLibrary", "Unable to load cached library", it) }
                .getOrDefault(emptyList())
            tracks.clear()
            tracks.addAll(cachedTracks)
            tracksSnapshot = cachedTracks.toList()
            queueOrder.clear()
            queueOrder.addAll(cachedTracks.indices)
            playlistQueueSource.clear()
            refreshQueueSnapshots()
            bpmById.clear()
            bpmAnalyzing.clear()
            beatAnalysisById.clear()
            analysisCoordinator.refreshBpmSnapshots()
            if (cachedTracks.isNotEmpty()) {
                analysisCoordinator.scheduleBpmAnalysis(cachedTracks)
                analysisCoordinator.scheduleLoudnessAnalysis(cachedTracks)
                sessionRestorer.restoreSessionAfterScan()
                status = "已加载本地曲库缓存 · ${cachedTracks.size} 首"
            } else {
                status = "曲库缓存为空 · 点击扫描导入音乐"
            }
            publishPlayerState()
        }
    }


    /**
     * Apply extra gain compensation when the opened Oboe stream is actually routed
     * to a headphone-class output (Bluetooth, wired headphones/headset, USB headset).
     * These routes are capped by Android's safe-volume limit and drive low-impedance
     * loads, so they sound quieter than the built-in speaker at the same level.
     * The engine's look-ahead limiter protects against clipping. Unknown/unmatched
     * routes (including the speaker) fail closed to unity.
     */
    private fun updateOutputRouteGain(quiet: Boolean = false) {
        val streamDeviceId = runCatching { audioEngine.outputDeviceId() }.getOrDefault(-1)
        val devices = runCatching {
            audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
        }.getOrDefault(emptyArray())
        val sinks = devices.filter { it.isSink }
        val bluetoothTypes = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER
        )
        val wiredTypes = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET
        )
        val matched = sinks.firstOrNull { it.id == streamDeviceId }
        // AAudio often reports an id that does not match any AudioDeviceInfo when the
        // stream follows the system default route. In that case fall back to the
        // system's routing priority (wired/USB headset > Bluetooth > speaker) instead
        // of silently staying at unity, which left headphones quiet.
        val type = when {
            matched != null -> matched.type
            sinks.any { it.type in wiredTypes } -> sinks.first { it.type in wiredTypes }.type
            sinks.any { it.type in bluetoothTypes } -> sinks.first { it.type in bluetoothTypes }.type
            else -> -1
        }
        val isBluetoothOutput = type in bluetoothTypes
        val isWiredHeadphoneOutput = type in wiredTypes
        val tuning = AudioTuning.values
        val routeGainDb = when {
            isBluetoothOutput -> tuning.bluetoothGainDb
            isWiredHeadphoneOutput -> tuning.wiredGainDb
            else -> tuning.speakerGainDb
        }.coerceIn(0f, 12f)
        val routeGain = AudioTuning.dbToLinear(routeGainDb)
        audioEngine.setOutputRouteGain(routeGain)
        // Normalization needs to know the digital gain applied after it, so the limiter's
        // peak budget covers the whole chain and not just the normalization stage.
        val changed = kotlin.math.abs(downstreamGainDb - routeGainDb) > 0.01f
        downstreamGainDb = routeGainDb
        if (changed) reapplyDeckNormalization()
        audioEngine.setBluetoothOutput(isBluetoothOutput)
        if (!quiet) {
            AppLog.i("路由", "类型=$type 蓝牙=$isBluetoothOutput 有线=$isWiredHeadphoneOutput 路由增益=$routeGain 流设备=$streamDeviceId 匹配=${matched != null} | ${audioEngine.streamInfo()}")
            Log.i(
                "SonicMixRouteGain",
                "streamDeviceId=$streamDeviceId matched=${matched != null} sinks=${sinks.map { it.type }} type=$type bluetooth=$isBluetoothOutput wired=$isWiredHeadphoneOutput gain=$routeGain"
            )
        }
    }

    /** Re-evaluate normalization for the tracks currently on the decks (route or developer tuning changed). */
    private fun reapplyDeckNormalization() {
        deckTrackIds.forEachIndexed { deckIndex, id ->
            if (id != null) tracksSnapshot.firstOrNull { it.id == id }?.let { applyDeckNormalization(deckIndex, it) }
        }
    }

    /** Called by the developer screen after [AudioTuning.update]. */
    fun onAudioTuningChanged() {
        audioEngine.applyTuning(AudioTuning.values)
        updateOutputRouteGain(quiet = true)
        reapplyDeckNormalization()
    }

    private fun deck(index: Int) = if (index == 0) deckA else deckB

    /**
     * Force the output sample rate / bit depth (rate 0 = default 48 kHz; format 0=float,
     * 1=16-bit, 2=24-bit, 3=32-bit). The engine tries the exact request first, then a
     * system-converted one, then falls back to the default. The current track is restarted
     * at the same position so the decoder's resampler matches the new output rate.
     */
    fun outputEngineStatus(): String = audioEngine.outputStatusDescription()

    suspend fun setOutputDeviceId(deviceId: Int): Boolean = withContext(Dispatchers.Main.immediate) {
        if (deviceId < -1) return@withContext false

        if (audioPrefs.getInt("out_device_id", -1) == deviceId) return@withContext true

        // A route callback can already be rebuilding because Android reported the
        // device change. Accept the user's selection immediately and fold it into
        // that rebuild (or schedule one follow-up if the current rebuild read the
        // previous preference already). Never make the first tap wait or fail.
        if (routeRestartInFlight || outputDeckRebuildInFlight) {
            audioPrefs.edit().putInt("out_device_id", deviceId).apply()
            routeRestartPending = true
            return@withContext true
        }

        // Before the engine starts, only persist the preferred device. There are no
        // live decoder clocks or PCM rings to rebuild yet.
        if (!engineStarted) {
            val saved = withContext(Dispatchers.IO) { audioEngine.setOutputDeviceId(deviceId) }
            return@withContext saved
        }

        routeRestartInFlight = true
        val wasPlaying = isPlaying || pendingResumePlayback
        pendingResumePlayback = false
        if (isPlaying) updatePlaybackPosition()
        if (isMixing) finishMix()
        val heldIndex = currentIndex
        val heldTrack = tracks.getOrNull(heldIndex)
        val heldPosition = positionMs.coerceAtLeast(0L)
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
        seekRequestId++
        status = "正在切换输出设备…"
        publishPlayerState()

        try {
            preparationToCancel?.cancelAndJoin()
            deckA.stopAndJoin()
            deckB.stopAndJoin()
            audioEngine.clearDeck(0)
            audioEngine.clearDeck(1)
            deckTrackIds[0] = null
            deckTrackIds[1] = null

            // Router performs a transactional device switch: if the requested route
            // cannot open, it restores the previous device before returning false.
            val changed = withContext(Dispatchers.IO) {
                audioEngine.setOutputDeviceId(deviceId)
            }
            if (!audioEngine.isNewEngineActive) {
                status = AUDIO_OUTPUT_UNAVAILABLE_STATUS
                if (heldTrack != null && pendingPlayRequest == null) {
                    pendingPlayRequest = PendingPlayRequest(
                        heldIndex, "device-switch-recovery", !wasPlaying, false,
                        heldPosition.coerceAtMost(heldTrack.durationMs), ++playRequestId
                    )
                }
                return@withContext false
            }

            audioEngine.setActiveDeck(activeDeck)
            audioEngine.setCrossfade(0f, false)
            audioEngine.setDeckGain(activeDeck, 1f)
            audioEngine.setDeckGain(1 - activeDeck, 0f)
            updateOutputRouteGain(quiet = true)

            if (heldTrack != null && heldIndex in tracks.indices) {
                val target = heldPosition.coerceIn(0L, heldTrack.durationMs.coerceAtLeast(0L))
                assignDeckTrack(activeDeck, heldTrack)
                analysisCoordinator.ensureQuickLoudness(heldTrack)
                positionMs = target
                positionBaseMs = target
                deckBPositionMs = 0L
                deck(activeDeck).start(heldTrack.uri, target) {
                    positionMs = 0L
                    positionBaseMs = 0L
                    positionAnchorFrames = (audioEngine.outputFrames() -
                        audioEngine.outputLatencyFrames()).coerceAtLeast(0L)
                    playbackViewModel.updateProgress(0L)
                }
                val primed = audioEngine.awaitDeckReady(activeDeck, minBufferMs = 180, maxWaitMs = 2_500L)
                if (!primed) AppLog.w("路由", "手动切换设备后 Deck $activeDeck 未达到预缓冲目标")
                positionMs = target
                positionBaseMs = target
                positionAnchorFrames = (audioEngine.outputFrames() -
                    audioEngine.outputLatencyFrames()).coerceAtLeast(0L)
                isPlaying = wasPlaying
                lastClock = if (wasPlaying) SystemClock.elapsedRealtime() else 0L
                audioEngine.setPaused(!wasPlaying)
                reapplyDeckNormalization()
                loadUpcoming()
            } else {
                audioEngine.setPaused(true)
            }

            outputDeckRebuildPending = false
            pendingResumePlayback = false
            isMixing = false
            mixLabelIndex = -1
            crossfadeValue = 0f
            mixCompleted = false
            manualOverrideForTrack = false
            mixRetryAfterElapsedMs = 0L
            status = when {
                !changed -> "目标设备不可用 · 已恢复原输出"
                wasPlaying -> "输出设备已切换 · 已继续播放"
                else -> "输出设备已切换 · 保持暂停"
            }
            syncMedia(forceState = true)
            publishPlayerState()
            AppLog.i("路由", "手动设备切换完成 requested=" + deviceId + " actual=" + audioEngine.outputDeviceId() + " rate=" + audioEngine.outputSampleRate() + "Hz")
            handler.removeCallbacks(routeRestartRunnable)
            routeRestartPending = false
            changed
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLog.e("路由", "手动设备切换失败: " + (error.message ?: error.javaClass.simpleName))
            status = AUDIO_OUTPUT_UNAVAILABLE_STATUS
            if (heldTrack != null && audioEngine.isOutputRunning() && pendingPlayRequest == null) {
                pendingPlayRequest = PendingPlayRequest(
                    heldIndex, "device-switch-recovery", !wasPlaying, false,
                    heldPosition.coerceAtMost(heldTrack.durationMs), ++playRequestId
                )
            }
            false
        } finally {
            routeRestartInFlight = false
            if (pendingPlayRequest != null && audioEngine.isOutputRunning()) {
                handleOutputAvailable()
            }
            if (routeRestartPending) {
                routeRestartPending = false
                restartOutputAfterRouteChange()
            }
        }
    }

    fun isNewEngineActive(): Boolean = audioEngine.isNewEngineActive

    fun setOutputConfig(rate: Int, format: Int, exclusive: Boolean) {
        audioPrefs.edit().putInt("out_rate", rate).putInt("out_format", format)
            .putBoolean("out_exclusive", exclusive).apply()
        AppLog.i("输出设置", "请求 rate=${if (rate == 0) "默认" else rate} format=$format 独占=$exclusive")
        activityScope.launch {
            val wasPlaying = isPlaying
            if (wasPlaying) updatePlaybackPosition()
            val heldPosition = positionMs
            val index = currentIndex
            val ok = withContext(Dispatchers.IO) {
                runCatching { audioEngine.setOutputConfig(rate, format, exclusive, engineStarted) }.getOrDefault(false)
            }
            AppLog.i("输出设置", "结果=${ok} 实际=${audioEngine.outputSampleRate()}Hz 格式=${audioEngine.outputFormat()} 状态=${audioEngine.outputConfigStatus()} | ${audioEngine.streamInfo()}")
            if (engineStarted && index in tracks.indices) {
                playIndex(index, "output-config", startPaused = !wasPlaying, persistTrackChange = false, startPositionMs = heldPosition)
            }
        }
    }

    override fun analyzeBpm() {
        val snapshot = tracksSnapshot.ifEmpty { tracks.toList() }
        if (snapshot.isEmpty()) {
            status = "曲库为空 · 请先扫描音乐"
            publishPlayerState()
            return
        }
        if (bpmAnalysisRunning) {
            status = "BPM 分析正在进行"
            publishPlayerState()
            return
        }
        status = "正在重新分析 ${snapshot.size} 首歌曲的 BPM…"
        analysisCoordinator.scheduleBpmAnalysis(snapshot, forceReanalyze = true)
    }

    override fun archiveMusic(destinationTreeUri: String) {
        if (archiveJob?.isActive == true) {
            status = "歌曲归档正在进行"
            publishPlayerState()
            return
        }
        val snapshot = tracksSnapshot.ifEmpty { tracks.toList() }
        if (snapshot.isEmpty()) {
            status = "曲库为空 · 请先扫描音乐"
            publishPlayerState()
            return
        }
        archiveJob = activityScope.launch {
            try {
                status = "正在整理归档目录…"
                publishPlayerState()
                val result = withContext(Dispatchers.IO) {
                    val archivePreferences = ctx.getSharedPreferences(
                        "sonicmix_library_settings", Context.MODE_PRIVATE
                    )
                    val excludeRecordings = archivePreferences.getBoolean("archive_exclude_system_recordings", true)
                    val categoryMode = archivePreferences.getString("archive_category_mode", MusicArchiver.CATEGORY_GENRE)
                        ?: MusicArchiver.CATEGORY_GENRE
                    MusicArchiver.archive(
                        ctx, snapshot, Uri.parse(destinationTreeUri),
                        excludeSystemRecordings = excludeRecordings,
                        categoryMode = categoryMode,
                        onProgress = { completed, total ->
                            val updateInterval = (total / 100).coerceAtLeast(1)
                            if (completed == total || completed % updateInterval == 0) {
                                activityScope.launch(Dispatchers.Main.immediate) {
                                    status = "正在分类歌曲 · $completed/$total"
                                    publishPlayerState()
                                }
                            }
                        }
                    )
                }
                result.destinationPath?.let { destinationPath ->
                    val preferences = ctx.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE)
                    val configuredFolders = preferences.getStringSet("scan_folders", emptySet()).orEmpty()
                    // An empty set means "scan everything"; do not turn that into a
                    // destination-only restriction after the first archive operation.
                    if (configuredFolders.isNotEmpty()) {
                        val folders = configuredFolders.toMutableSet()
                        folders += destinationPath.trimEnd('/') + "/"
                        preferences.edit().putStringSet("scan_folders", folders).apply()
                    }
                }
                status = buildString {
                    append("归档完成 · 已移动 ${result.moved} 首 · 跳过 ${result.skipped} 首")
                    if (result.alreadyInPlace > 0) append(" · 原本已归位 ${result.alreadyInPlace} 首")
                    if (result.renamed > 0) append(" · 重名改名 ${result.renamed} 首")
                    result.errors.firstOrNull()?.let { append(" · ").append(it) }
                }
                publishPlayerState()
                if (result.moved > 0) {
                    delay(800L)
                    scanMusic()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("SonicMixArchive", "Music archive failed", error)
                status = "归档失败 · 原文件已保留：${error.message ?: error.javaClass.simpleName}"
                publishPlayerState()
            } finally {
                if (archiveJob === currentCoroutineContext()[Job]) archiveJob = null
            }
        }
    }

    override fun refreshLibrary() {
        // 合并短时间内的多次通知
        handler.removeCallbacks(refreshRunnable)
        handler.postDelayed(refreshRunnable, 1_500L)
    }

    private fun hiddenIds(): Set<String> =
        ctx.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE)
            .getStringSet("removed_ids", emptySet()).orEmpty()

    private fun syncLibrary() {
        if (scanJob != null || refreshJob?.isActive == true || isMixing || pendingPlayRequest != null ||
            routeRestartInFlight || outputDeckRebuildInFlight
        ) {
            refreshLibrary()
            return
        }
        val before = tracksSnapshot
        if (!runCatching { libraryStore.hasSnapshot() }.getOrDefault(false)) return
        refreshJob = activityScope.launch {
            try {
                val found = withContext(Dispatchers.IO) {
                    // 有些编辑器改完标签不通知系统：文件时间对不上的，让系统重新读取（完成后会再触发同步）
                    val stale = before.filter {
                        val modified = File(it.filePath).lastModified() / 1000L
                        modified > 0L && modified != it.modifiedTimeSec &&
                            rescanRequested.add("${it.filePath}|$modified")
                    }.map { it.filePath }
                    if (stale.isNotEmpty()) {
                        MediaScannerConnection.scanFile(ctx, stale.toTypedArray(), null, null)
                    }
                    val hidden = hiddenIds()
                    MusicScanner.scan(ctx).filterNot { it.id.toString() in hidden }
                }
                // 查不到任何歌曲时（权限被收回、存储未挂载）保留原曲库
                if (found.isEmpty() || found == before) return@launch
                if (before !== tracksSnapshot || scanJob != null || isMixing || pendingPlayRequest != null ||
                    routeRestartInFlight || outputDeckRebuildInFlight
                ) {
                    refreshLibrary()
                    return@launch
                }
                applyLibraryUpdate(found)
                val snapshot = tracksSnapshot
                withContext(Dispatchers.IO) { libraryStore.replace(snapshot) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("SonicMixLibrary", "library sync failed", error)
            }
        }
    }

    /** 按曲目 ID 把队列和当前曲目映射到新列表上，播放不中断。 */
    private fun applyLibraryUpdate(found: List<Track>) {
        val old = tracks.toList()
        val current = old.getOrNull(currentIndex)
        // 正在播放的曲目即使查不到了，也先保留到下次同步
        val updated = if (current != null && found.none { it.id == current.id }) found + current else found
        val newIndex = updated.indices.associateBy { updated[it].id }
        fun remap(list: List<Int>) = list.mapNotNull { i -> old.getOrNull(i)?.let { newIndex[it.id] } }
        val oldIds = old.map { it.id }.toSet()
        val added = updated.indices.filter { updated[it].id !in oldIds }
        val source = remap(playlistQueueSource.toList())
        val queue = remap(queueOrder.toList()) + if (source.isEmpty()) added else emptyList()
        val pinned = remap(pinnedNext.toList())

        dropPreparedNext()
        mixLabelIndex = -1
        tracks.clear()
        tracks.addAll(updated)
        tracksSnapshot = updated.toList()
        queueOrder.clear()
        queueOrder.addAll(queue.distinct())
        playlistQueueSource.clear()
        playlistQueueSource.addAll(source)
        pinnedNext.clear()
        pinnedNext.addAll(pinned)
        currentIndex = current?.let { newIndex[it.id] } ?: -1
        refreshQueueSnapshots()

        val oldFiles = old.map { it.bpmCacheKey() }.toSet()
        if (updated.size != old.size || updated.any { it.bpmCacheKey() !in oldFiles }) {
            analysisCoordinator.scheduleBpmAnalysis(updated)
            analysisCoordinator.scheduleLoudnessAnalysis(updated)
        }
        val now = tracks.getOrNull(currentIndex)
        if (now != null && now != current) loadArtwork(now)
        if (isPlaying && playbackMode != PlaybackMode.REPEAT_ONE) loadUpcoming()
        saveSession()
        syncMedia(forceState = true)
        publishPlayerState()
    }

    override fun scanMusic() {
        scanJob?.cancel()
        refreshJob?.cancel()
        // 手动扫描会把移除过的歌曲重新找回来
        ctx.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE)
            .edit().remove("removed_ids").apply()
        status = "正在扫描曲库…"
        scanJob = activityScope.launch {
            val scanStartedAt = SystemClock.elapsedRealtime()
            try {
                val previous = tracksSnapshot.toList()
                val found = withContext(Dispatchers.IO) { MusicScanner.scan(ctx) }
                currentCoroutineContext().ensureActive()
                // Persist first and propagate database failures: never publish an unpersisted scan as successful.
                withContext(Dispatchers.IO) { libraryStore.replace(found) }
                currentCoroutineContext().ensureActive()
                val previousPaths = previous.map { it.filePath }.toSet()
                val foundPaths = found.map { it.filePath }.toSet()
                val addedCount = (foundPaths - previousPaths).size
                val removedCount = (previousPaths - foundPaths).size
                val scanDurationMs = (SystemClock.elapsedRealtime() - scanStartedAt).coerceAtLeast(0L)
                ctx.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE).edit()
                    .putLong("last_scan_at", System.currentTimeMillis())
                    .putLong("last_scan_duration_ms", scanDurationMs)
                    .putInt("last_scan_count", found.size)
                    .putInt("last_scan_added", addedCount)
                    .putInt("last_scan_removed", removedCount)
                    .apply()

                // Publish one complete scan result only after the latest scan succeeds.
                tracks.clear()
                tracks.addAll(found)
                tracksSnapshot = found.toList()
                queueOrder.clear()
                queueOrder.addAll(found.indices)
                playlistQueueSource.clear()
                pinnedNext.clear()
                refreshQueueSnapshots()
                bpmById.clear()
                bpmAnalyzing.clear()
                beatAnalysisById.clear()
                analysisCoordinator.refreshBpmSnapshots()
                analysisCoordinator.scheduleBpmAnalysis(found)
                analysisCoordinator.scheduleLoudnessAnalysis(found)
                sessionRestorer.restoreSessionAfterScan()
                status = if (found.isEmpty()) {
                    "当前扫描条件下没有找到音乐"
                } else {
                    "找到 ${found.size} 首歌曲（已去重）" +
                        if (loudnessTotal > 0) "，正在分析 $loudnessTotal 首的音量" else "，音量已就绪"
                }
                publishPlayerState()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("SonicMixLibrary", "Music scan failed", error)
                status = "扫描失败，已保留原曲库：${error.message ?: error.javaClass.simpleName}"
            } finally {
                if (scanJob === currentCoroutineContext()[Job]) scanJob = null
            }
        }
    }

    private fun beatCacheKey(track: Track) = "beat6:${track.filePath}:${track.modifiedTimeSec}"

    private fun encodeBeatAnalysis(value: TrackBeatAnalysis): String =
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

    private fun decodeBeatAnalysis(value: String?): TrackBeatAnalysis? {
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

    /**
     * Automatic loudness normalization; target, boost limit and limiter allowance come from the
     * developer-mode [AudioTuning] values (defaults: -11 LUFS like Spotify Loud).
     * Source priority: embedded ReplayGain track gain -> measured BS.1770 loudness -> unity until measured.
     * Quiet tracks are boosted (up to the configured max boost) only while the peak stays under the
     * limiter ceiling plus the configured allowance, so the limiter never shaves more than that.
     */
    private class Normalization(val gain: Float, val wantedGain: Float, val capped: Boolean, val peakOverDb: Float?)

    /** Route gain in dB currently applied after normalization (global gain is added separately). */
    @Volatile private var downstreamGainDb = 0f

    private fun normalization(track: Track): Normalization? {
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

    private fun normalizationGain(track: Track): Float = normalization(track)?.gain ?: 1f

    /** One-line status for the developer screen: what normalization is doing to the current track. */
    fun describeNormalization(): String {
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

    private fun hasReplayGainTag(track: Track): Boolean =
        track.replayGainTrackDb?.isFinite() == true ||
            track.replayGainAlbumDb?.isFinite() == true ||
            track.soundCheckGainDb?.isFinite() == true

    private fun applyDeckNormalization(deckIndex: Int, track: Track) {
        audioEngine.setNormalizationGain(deckIndex, normalizationGain(track))
    }

    private fun assignDeckTrack(deckIndex: Int, track: Track) {
        deckTrackIds[deckIndex] = track.id
        liveEnergyByDeck[deckIndex].reset()
        applyDeckNormalization(deckIndex, track)
    }

    private val chorusToChorusEnabled: Boolean
        get() = audioPrefs.getBoolean("chorus_to_chorus_enabled", false)

    /** Prepare lyrics while the current track is still playing; all decode/network work stays off Main. */
    private fun prepareChorusCandidate(track: Track) {
        if (!chorusToChorusEnabled || chorusCandidates.containsKey(track.id) ||
            track.id in chorusAnalysisAttempted || !chorusAnalysisInFlight.add(track.id)
        ) return
        val beat = beatAnalysisById[track.id]
        if (beat == null || beat.chorusStartMs == null) {
            chorusAnalysisInFlight.remove(track.id)
            return
        }
        chorusAnalysisAttempted.add(track.id)
        activityScope.launch {
            try {
                val candidate = withContext(Dispatchers.IO) {
                    ChorusToChorusAnalyzer.analyze(ctx, track, beat)
                }
                if (candidate != null && candidate.confidence >= 0.70f) {
                    chorusCandidates[track.id] = candidate
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.w("高潮接高潮", "track=${track.title} lyric analysis failed: ${error.message}")
            } finally {
                chorusAnalysisInFlight.remove(track.id)
            }
        }
    }

    private fun buildChorusToChorusPlan(
        current: Track,
        next: Track,
        fallback: AutoMixPlan
    ): AutoMixPlan {
        fun reject(reason: String): AutoMixPlan {
            val stableReason = reason.substringBefore(" ratio=").substringBefore(" timeMs=")
            val key = "${current.id}:${next.id}:$stableReason"
            if (lastChorusDecisionLogKey != key) {
                lastChorusDecisionLogKey = key
                AppLog.i("高潮接高潮", "out=${current.title} in=${next.title} result=fallback reason=$reason")
            }
            return fallback
        }
        if (!chorusToChorusEnabled || fallback.transitionMode == "vocal_cut" ||
            fallback.transitionMode == "custom") return fallback
        val outgoing = reliableBeatAnalysis(current) ?: return reject("旧歌节拍置信度不足")
        val incoming = reliableBeatAnalysis(next) ?: return reject("新歌节拍置信度不足")
        val candidate = chorusCandidates[next.id] ?: return reject("副歌歌词候选尚未就绪")
        if (outgoing.confidence < 0.30f || incoming.confidence < 0.30f ||
            outgoing.phraseConfidence < 0.18f || candidate.confidence < 0.70f
        ) return reject("副歌或节拍置信度不足")
        val speedDifference = kotlin.math.abs(fallback.speedRatio - 1f)
        if (speedDifference > 0.06f) return reject("速度差${"%.1f".format(speedDifference * 100f)}% 超过 6%")
        // 优先 8 小节（副歌前铺 4 小节）；慢歌放不下就用 4 小节。
        val beats = if (outgoing.lateBeatPeriodMs * 32 <= MIX_MAX_OVERLAP_MS) 32 else 16
        val barsBeforeHandoff = beats / 8
        val duration = (outgoing.lateBeatPeriodMs * beats).toLong()
        if (duration < 4_000L || duration > MIX_MAX_OVERLAP_MS) {
            return reject("过渡时长超出安全范围 durationMs=$duration")
        }
        val endLimit = minOf(
            edgesOf(current)?.soundEndMs ?: current.durationMs,
            current.durationMs - MIX_TAIL_GUARD_MS
        ).coerceAtLeast(0L)
        val start = outgoing.prevBarTimeMs((endLimit - duration).toDouble())
        if (deck(activeDeck).estimatedPlaybackPositionMs() > start.toLong() + 250L) {
            return reject("实时复核时已错过预定切入点")
        }
        if (start < current.durationMs / 2.0 || start + duration > endLimit + 1.0) {
            return reject("旧歌尾部空间不足")
        }

        val pairKey = "${current.id}:${next.id}"
        val position = deck(activeDeck).estimatedPlaybackPositionMs()
        if (position < start.toLong() - 6_000L) chorusEnergyRatioByPair.remove(pairKey)
        val energyRatio = chorusEnergyRatioByPair[pairKey] ?: run {
            val energy = liveEnergyByDeck[activeDeck]
            val ratio = if (energy.peakRms > 1e-5f) energy.currentRms / energy.peakRms else 0f
            // 离切入点还远时先按通过处理，到点前 6 秒再定。
            if (position >= start.toLong() - 6_000L) chorusEnergyRatioByPair[pairKey] = ratio
            ratio
        }
        if (position >= start.toLong() - 6_000L && energyRatio < CHORUS_MIN_ENERGY_RATIO) {
            return reject("旧歌结尾能量不够高 ratio=${"%.3f".format(energyRatio)}")
        }

        val energyChorus = incoming.chorusStartMs ?: return reject("新歌缺少能量副歌候选")
        if (kotlin.math.abs(candidate.startMs - energyChorus) >
            (incoming.beatPeriodMs * 32.0).toLong().coerceAtLeast(8_000L)
        ) return reject("歌词重复段与能量副歌不一致")
        val chorusBeat = incoming.nearestBeatIndex(candidate.startMs.toDouble())
        val chorusDownbeatIndex = chorusBeat - Math.floorMod(chorusBeat - incoming.barOffsetBeats, 4)
        val chorusDownbeat = incoming.beatTimeMs(chorusDownbeatIndex)
        val swapCenter = duration / 2L
        val wantedTarget = chorusDownbeat - swapCenter * fallback.tempoSpeed
        val target = incoming.prevBarTimeMs(wantedTarget)
        if (target < 0.0 || target > next.durationMs / 2.0 ||
            kotlin.math.abs((chorusDownbeat - target) - swapCenter * fallback.tempoSpeed) >
                incoming.beatPeriodMs * 1.5
        ) return reject("新歌副歌前没有足够的四小节定位空间")

        lastChorusDecisionLogKey = "${current.id}:${next.id}:accepted"
        AppLog.i(
            "高潮接高潮",
            "out=${current.title} in=${next.title} outroRmsRatio=${"%.3f".format(energyRatio)} " +
                "chorusMs=${chorusDownbeat.toLong()} lyricMs=${candidate.startMs} " +
                "lyricConfidence=${"%.3f".format(candidate.confidence)} speedDiff=${"%.2f".format(speedDifference * 100f)}% " +
                "barsBefore=$barsBeforeHandoff transitionMs=$duration bassHandoffMs=$swapCenter result=accepted evidence=${candidate.evidence}"
        )
        return AutoMixPlan(
            startPositionMs = start.toLong().coerceIn(0L, current.durationMs),
            durationMs = duration,
            targetStartMs = target.toLong().coerceIn(0L, next.durationMs / 2L),
            tempoSpeed = fallback.tempoSpeed,
            outgoingTempoSpeed = fallback.outgoingTempoSpeed,
            beatCount = beats,
            bassSwapCenterMs = swapCenter,
            bassSwapHalfWidthMs = (outgoing.lateBeatPeriodMs * 0.5).toLong(),
            transitionMode = "chorus_to_chorus",
            transitionReason = "旧歌尾部能量接近峰值；同步歌词重复验证副歌；副歌首拍对齐低频交接",
            speedRatio = fallback.speedRatio
        )
    }

    /**
     * Fast prefix estimate for the active/upcoming deck. Full scan measurement and
     * successful cache entries always win; this estimate is only a temporary fallback.
     */

    /** Starts at most two BPM decoders; queued tracks do not each create a waiting coroutine. */

    private fun refreshQueueSnapshots() {
        queueSnapshot = queueOrder.toList()
        queueTracksSnapshot = queueSnapshot.mapNotNull { tracksSnapshot.getOrNull(it) }
    }

    fun saveSession() {
        sessionRestorer.saveSession()
    }

    override fun selectTrack(index: Int) {
        if (index !in tracks.indices) return
        isPlaylistQueue = false
        playlistQueueSource.clear()
        rebuildQueueFrom(index, tracks.indices.toList(), preservePlayed = false)
        playIndex(index)
    }

    override fun playPlaylist(indices: List<Int>) {
        val valid = indices.distinct().filter { it in tracks.indices }
        if (valid.isEmpty()) {
            status = "这个播放列表还没有可播放的歌曲"
            return
        }
        isPlaylistQueue = true
        playlistQueueSource.clear()
        playlistQueueSource.addAll(valid)
        rebuildQueueFrom(valid.first(), valid, preservePlayed = false)
        playIndex(valid.first(), "playlist")
    }

    override fun setPlaybackMode(mode: PlaybackMode) {
        if (playbackMode == mode) return
        if (!isMixing && (manualTransitionRunning || crossfadeValue > 0f)) resetManualCrossfadeForCurrent()
        // Do not let a mode change reorder the incoming track underneath an active crossfade.
        if (isMixing) finishMix()
        val preparationToCancel = mixPreparationJob
        if (mixPreparing) {
            mixPreparationGeneration++
            preparationToCancel?.cancel()
            mixPreparationJob = null
            mixPreparing = false
            deck(mixTargetDeck).setTimeStretchRatio(1f)
        }
        smartQueueGeneration++
        smartQueueDebounceJob?.cancel()
        smartQueueDebounceJob = null
        playbackMode = mode
        if (currentIndex in tracks.indices) {
            val sourceOrder = if (isPlaylistQueue) {
                playlistQueueSource.ifEmpty { queueOrder.toList() }
            } else tracks.indices.toList()
            rebuildQueueFrom(currentIndex, sourceOrder, preservePlayed = true)
        } else if (tracks.isNotEmpty()) {
            rebuildQueueFrom(tracks.indices.first(), tracks.indices.toList(), preservePlayed = false)
        }
        if (isPlaying && mode != PlaybackMode.REPEAT_ONE) {
            loadUpcoming()
        } else if (mode == PlaybackMode.REPEAT_ONE) {
            val otherDeck = 1 - activeDeck
            deck(otherDeck).stop()
            deck(otherDeck).setTimeStretchRatio(1f)
            audioEngine.setCrossfade(0f, false)
            audioEngine.setDeckGain(activeDeck, 1f)
            audioEngine.setDeckGain(otherDeck, 0f)
            crossfadeValue = 0f
        }
        status = when (mode) {
            PlaybackMode.SEQUENTIAL -> "已切换为顺序播放 · 本轮歌曲不会重复"
            PlaybackMode.REPEAT_ONE -> "单曲循环已开启 · 当前歌曲结束后重新播放"
            PlaybackMode.SHUFFLE -> "已切换为随机播放 · 本轮歌曲不会重复"
            PlaybackMode.SMART_DJ -> "智能 DJ 已开启 · 按 BPM 安排未播放歌曲"
        }
        saveSession()
        publishPlayerState()
        if (mode == PlaybackMode.SMART_DJ && currentIndex in tracks.indices) rebuildSmartQueue(currentIndex)
    }

    /** 点播队列中的某一首：不重建队列，只移动当前位置。 */
    override fun playQueueItem(index: Int) {
        if (index !in tracks.indices || index !in queueOrder) return
        playIndex(index, "queue-select")
    }

    /** 拖动排序：位置均为 queueOrder 内的下标，只允许调整“当前曲目之后”的待播部分。 */
    override fun moveQueueItem(fromPosition: Int, toPosition: Int) {
        val current = queueOrder.indexOf(currentIndex)
        if (current < 0 || fromPosition == toPosition) return
        if (fromPosition <= current || toPosition <= current) return
        if (fromPosition !in queueOrder.indices || toPosition !in queueOrder.indices) return
        // 正在过渡 / 准备过渡时，下一首已经装载，不能再换掉它
        if ((isMixing || mixPreparing || manualTransitionRunning || crossfadeValue > 0f) &&
            (fromPosition == current + 1 || toPosition == current + 1)
        ) return
        val item = queueOrder.removeAt(fromPosition)
        queueOrder.add(toPosition, item)
        refreshQueueSnapshots()
        if (isPlaying && playbackMode != PlaybackMode.REPEAT_ONE) loadUpcoming()
        saveSession()
        publishPlayerState()
    }

    /** 清除当前曲目之后的所有待播歌曲；已播放的和正在播放的保留。 */
    override fun clearUpcomingQueue() {
        val current = queueOrder.indexOf(currentIndex)
        if (current < 0 || current >= queueOrder.lastIndex) return
        if (isMixing) {
            status = "正在过渡，结束后再清除队列"
            publishPlayerState()
            return
        }
        if (manualTransitionRunning) {
            status = "正在手动过渡，完成后再清除队列"
            publishPlayerState()
            return
        }
        if (crossfadeValue > 0f) resetManualCrossfadeForCurrent()
        val preparationToCancel = mixPreparationJob
        if (mixPreparing) {
            mixPreparationGeneration++
            preparationToCancel?.cancel()
            mixPreparationJob = null
            mixPreparing = false
            deck(mixTargetDeck).setTimeStretchRatio(1f)
        }
        smartQueueGeneration++
        smartQueueDebounceJob?.cancel()
        smartQueueDebounceJob = null
        while (queueOrder.size > current + 1) queueOrder.removeAt(queueOrder.lastIndex)
        pinnedNext.clear()
        // 已经预载到另一副碟的下一首作废
        val otherDeck = 1 - activeDeck
        deck(otherDeck).stop()
        deck(otherDeck).setTimeStretchRatio(1f)
        audioEngine.setCrossfade(0f, false)
        audioEngine.setDeckGain(activeDeck, 1f)
        audioEngine.setDeckGain(otherDeck, 0f)
        crossfadeValue = 0f
        refreshQueueSnapshots()
        status = "已清除待播队列"
        saveSession()
        publishPlayerState()
    }

    override fun playNext(trackId: Long) = enqueue(trackId, next = true)

    override fun addToQueue(trackId: Long) = enqueue(trackId, next = false)

    private fun enqueue(trackId: Long, next: Boolean) {
        val index = tracks.indexOfFirst { it.id == trackId }
        if (index < 0) return
        if (currentIndex !in tracks.indices) {
            playPlaylist(listOf(index))
            return
        }
        if (index == currentIndex) {
            status = "这首歌正在播放"
            publishPlayerState()
            return
        }
        if (isMixing) {
            status = "正在过渡，稍后再试"
            publishPlayerState()
            return
        }
        dropPreparedNext()
        queueOrder.remove(index)
        pinnedNext.remove(index)
        if (next) {
            queueOrder.add(queueOrder.indexOf(currentIndex) + 1, index)
            pinnedNext.add(0, index)
        } else {
            queueOrder.add(index)
        }
        if (isPlaylistQueue && index !in playlistQueueSource) playlistQueueSource.add(index)
        refreshQueueSnapshots()
        if (isPlaying && playbackMode != PlaybackMode.REPEAT_ONE) loadUpcoming()
        status = if (next) "下一首播放：${tracks[index].title}" else "已加入队列末尾：${tracks[index].title}"
        saveSession()
        publishPlayerState()
    }

    private fun applyPinnedNext() {
        val current = queueOrder.indexOf(currentIndex)
        if (current < 0) return
        val played = queueOrder.take(current + 1).toSet()
        pinnedNext.removeAll { it in played }
        val pinned = pinnedNext.filter { it in queueOrder }
        queueOrder.removeAll(pinned.toSet())
        queueOrder.addAll(current + 1, pinned)
    }

    /** 队列即将改变：取消正在准备的过渡，作废已预载的下一首。 */
    private fun dropPreparedNext() {
        if (mixPreparing) {
            mixPreparationGeneration++
            mixPreparationJob?.cancel()
            mixPreparationJob = null
            mixPreparing = false
        }
        smartQueueGeneration++
        smartQueueDebounceJob?.cancel()
        smartQueueDebounceJob = null
        val otherDeck = 1 - activeDeck
        deck(otherDeck).stop()
        deck(otherDeck).setTimeStretchRatio(1f)
        audioEngine.setCrossfade(0f, false)
        audioEngine.setDeckGain(activeDeck, 1f)
        audioEngine.setDeckGain(otherDeck, 0f)
        crossfadeValue = 0f
    }

    override fun removeTrack(trackId: Long) {
        // 切换输出设备期间有异步任务按下标持有曲目，等它结束再移除
        if (routeRestartInFlight || outputDeckRebuildInFlight) {
            handler.postDelayed({ removeTrack(trackId) }, 300L)
            return
        }
        if (isMixing) finishMix()
        val removed = tracks.indexOfFirst { it.id == trackId }
        if (removed < 0) return
        if (removed == nextTrackIndex() && (manualTransitionRunning || crossfadeValue > 0f)) {
            resetManualCrossfadeForCurrent()
        }
        ctx.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE).edit()
            .putStringSet("removed_ids", hiddenIds() + trackId.toString()).apply()
        val removingCurrent = removed == currentIndex
        val wasPlaying = isPlaying || pendingResumePlayback
        val nextId = if (removingCurrent) nextTrackIndex()?.let { tracks.getOrNull(it)?.id } else null
        dropPreparedNext()
        mixLabelIndex = -1
        if (removingCurrent) {
            playRequestId++
            seekRequestId++
            resumeRequestId++
            pendingPlayRequest = null
            pendingResumePlayback = false
            isPlaying = false
            lastClock = 0L
            audioEngine.setPaused(true)
            deck(activeDeck).stop()
            currentIndex = -1
            positionMs = 0L
            positionBaseMs = 0L
            deckBPositionMs = 0L
        }
        deckTrackIds[0] = null
        deckTrackIds[1] = null

        fun shift(i: Int) = if (i > removed) i - 1 else i
        fun remap(list: List<Int>) = list.filter { it != removed }.map { shift(it) }
        val queue = remap(queueOrder.toList())
        val source = remap(playlistQueueSource.toList())
        val pinned = remap(pinnedNext.toList())
        val newCurrent = if (currentIndex >= 0) shift(currentIndex) else -1
        pendingPlayRequest = pendingPlayRequest?.takeIf { it.index != removed }
            ?.let { it.copy(index = shift(it.index)) }

        tracks.removeAt(removed)
        tracksSnapshot = tracks.toList()
        queueOrder.clear()
        queueOrder.addAll(queue)
        playlistQueueSource.clear()
        playlistQueueSource.addAll(source)
        pinnedNext.clear()
        pinnedNext.addAll(pinned)
        currentIndex = newCurrent
        refreshQueueSnapshots()

        val snapshot = tracksSnapshot
        activityScope.launch(Dispatchers.IO) {
            runCatching { libraryStore.replace(snapshot) }
                .onFailure { Log.e("SonicMixLibrary", "remove track failed", it) }
        }
        val next = nextId?.let { id -> tracks.indexOfFirst { it.id == id } } ?: -1
        if (removingCurrent && next >= 0) {
            playIndex(next, "removed-current", startPaused = !wasPlaying)
        } else if (isPlaying && playbackMode != PlaybackMode.REPEAT_ONE) {
            loadUpcoming()
        }
        saveSession()
        syncMedia(forceState = true)
        publishPlayerState()
    }

    /** Preserve the already-played prefix; only reorder the unplayed tail. */
    private fun rebuildQueueFrom(startIndex: Int, candidates: List<Int>, preservePlayed: Boolean) {
        if (startIndex !in tracks.indices) return
        val currentPosition = if (preservePlayed) queueOrder.indexOf(currentIndex) else -1
        val playedPrefix = if (currentPosition > 0) queueOrder.take(currentPosition).distinct() else emptyList()
        val excluded = playedPrefix.toSet() + startIndex
        val remaining = candidates.distinct().filter { it in tracks.indices && it !in excluded }
        val future = when (playbackMode) {
            PlaybackMode.SEQUENTIAL, PlaybackMode.REPEAT_ONE -> remaining
            PlaybackMode.SHUFFLE -> remaining.shuffled()
            PlaybackMode.SMART_DJ -> queueManager.buildSmartQueue(
                tracks.toList(), bpmById.toMap(), startIndex, playedPrefix.toSet(), candidates
            ).drop(1)
        }
        queueOrder.clear()
        queueOrder.addAll((playedPrefix + startIndex + future).distinct())
        if (preservePlayed) applyPinnedNext() else pinnedNext.clear()
        refreshQueueSnapshots()
    }

    private fun rebuildSmartQueue(startIndex: Int, debounceMs: Long = 0L) {
        if (playbackMode != PlaybackMode.SMART_DJ || startIndex !in tracks.indices) return
        smartQueueDebounceJob?.cancel()
        val generation = ++smartQueueGeneration
        val queueBefore = queueOrder.toList()
        val currentPosition = queueBefore.indexOf(startIndex)
        val playedPrefix = if (currentPosition > 0) queueBefore.take(currentPosition).distinct() else emptyList()
        val candidates = if (isPlaylistQueue) {
            playlistQueueSource.ifEmpty { queueBefore }
        } else tracks.indices.toList()
        smartQueueDebounceJob = activityScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            if (generation != smartQueueGeneration || playbackMode != PlaybackMode.SMART_DJ) return@launch
            val trackSnapshot = tracks.toList()
            val bpmSnapshot = bpmById.toMap()
            val sorted = withContext(Dispatchers.Default) {
                queueManager.buildSmartQueue(trackSnapshot, bpmSnapshot, startIndex, playedPrefix.toSet(), candidates)
            }
            if (generation != smartQueueGeneration || playbackMode != PlaybackMode.SMART_DJ || sorted.isEmpty()) return@launch
            val previousNextId = nextTrackIndex()?.let { tracks.getOrNull(it)?.id }
            queueOrder.clear()
            queueOrder.addAll((playedPrefix + sorted).distinct())
            applyPinnedNext()
            refreshQueueSnapshots()
            val updatedNextId = nextTrackIndex()?.let { tracks.getOrNull(it)?.id }
            if (isPlaying && previousNextId != updatedNextId) loadUpcoming()
            smartQueueDebounceJob = null
            saveSession()
            publishPlayerState()
        }
    }

    private fun nextTrackIndex(): Int? =
        queueManager.nextTrackIndex(tracks.size, queueOrder, currentIndex)

    private fun previousTrackIndex(): Int? =
        queueManager.previousTrackIndex(tracks.size, queueOrder, currentIndex)

    private fun playIndex(
        index: Int,
        source: String = "select/previous",
        startPaused: Boolean = false,
        persistTrackChange: Boolean = true,
        startPositionMs: Long = 0L
    ) {
        if (index !in tracks.indices) return
        cancelManualTransition()
        manualCrossfadePreparedTrackId = Long.MIN_VALUE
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
            crossfadeValue = 0f
            mixCompleted = false
            deck(0).stop()
            deck(1).stop()
            activeDeck = 0
            audioEngine.setActiveDeck(activeDeck)
            audioEngine.setCrossfade(0f, false)
            mixTargetDeck = 1
            crossfadeValue = 0f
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

    private suspend fun ensureOutputReady(): Boolean {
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
                crossfadeValue = 0f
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
            } else if (crossfadeValue > 0f) {
                audioEngine.setCrossfade(crossfadeValue, true)
                audioEngine.setDeckGain(activeDeck, cos(crossfadeValue * PI / 2.0).toFloat())
                audioEngine.setDeckGain(1 - activeDeck, sin(crossfadeValue * PI / 2.0).toFloat())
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

    private fun handleOutputRecoveryState(state: Int, consecutiveFailures: Int) {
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

    private fun handleOutputAvailable() {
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
    private fun rebuildDeckAfterOutputRecovery(resume: Boolean) {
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
                crossfadeValue = 0f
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

    private fun resumePlaybackNow(message: String) {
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

    private fun requestResumePlayback(message: String) {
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

    override fun retryAudioOutput() {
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

    private fun onTrackChanged(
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

    private fun syncMedia(forceState: Boolean = false) {
        mediaSessionManager.sync(forceState)
    }

    private fun isConsecutiveAlbumTrack(current: Track, next: Track): Boolean =
        current.albumId > 0L && current.albumId == next.albumId &&
            current.trackNumber > 0 && next.trackNumber == current.trackNumber + 1

    private fun loadUpcoming() {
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

    private var chainTargetId = Long.MIN_VALUE
    private var chainEndWaitSince = 0L

    /** 不需要淡化的场景（同专辑连续曲目、AutoMix 关闭或本曲跳过）走采样级无缝衔接。 */
    private fun wantsGapless(current: Track): Boolean {
        if (isMixing || mixPreparing || playbackMode == PlaybackMode.REPEAT_ONE || tracks.size < 2) return false
        if (manualOverrideForTrack) return true
        val next = tracks.getOrNull(nextTrackIndex() ?: return false) ?: return false
        if (customRule(current, next) != null) return false
        if (!autoMixEnabled) return true
        return isConsecutiveAlbumTrack(current, next)
    }

    private fun armGapless(remaining: Long, now: Long) {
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
    private fun finishChainHandoff(chainFrame: Long) {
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
        crossfadeValue = 0f
        mixCompleted = false
        manualOverrideForTrack = false
        gaplessPreparedNextId = Long.MIN_VALUE
        onTrackChanged(next, nextIndex, "gapless", progressOriginMs = 0L)
        deck(oldDeck).stop()
        status = "无缝衔接 · ${next.title}"
        AppLog.i("无缝切歌", "采样级衔接 #$nextIndex ${next.title}")
        loadUpcoming()
    }
    /** 切歌或歌词设置变化时，在后台读取当前曲目的歌词。 */
    private fun edgeKey(track: Track): String {
        val prefs = ctx.getSharedPreferences("sonicmix_visual_preferences", Context.MODE_PRIVATE)
        val online = prefs.getBoolean("lyrics_online_enabled", true)
        val mode = LyricsSourceMode.fromKey(prefs.getString("lyrics_source_mode", null))
        return "${track.id}|${track.modifiedTimeSec}|$online|${mode.key}"
    }

    private fun edgesOf(track: Track): TrackEdges? = edgesByKey[edgeKey(track)]

    private fun ensureEdges(track: Track) {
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
                vocalEndMs = lyricEnd ?: tail?.vocalMs
            )
            edgesByKey[key] = edges
            edgeJobs.remove(key)
            AppLog.i("AutoMix", "edges track=${track.title} $edges durationMs=${track.durationMs}")
        }
    }

    /** Camelot-wheel compatibility: same slot, adjacent slot, or same slot A/B. */
    private fun areKeysHarmonicallyCompatible(first: Int, second: Int): Boolean {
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

    /** 普通模式：不变速，只有两首歌速度几乎一致时才做节拍锁定的重叠。 */
    private fun buildStandardTransitionPlan(current: Track, next: Track): AutoMixPlan =
        buildTransitionPlan(current, next, allowTempoShift = false)

    /** 智能 DJ 模式：两首歌速度在 ±6% 内时，新歌轻微变速去贴合旧歌的拍点。 */
    private fun buildAutoMixPlan(current: Track, next: Track): AutoMixPlan =
        buildTransitionPlan(current, next, allowTempoShift = true)

    private fun reliableBeatAnalysis(track: Track): TrackBeatAnalysis? =
        beatAnalysisById[track.id]?.takeIf {
            it.confidence >= 0.20f && it.bpm in 60.0..180.0 && it.beatPeriodMs > 0.0
        }

    /**
     * 统一的过渡规划：
     * - 节拍可锁定（两首歌网格可信且速度可对齐）：起点和终点都压在旧歌小节线上，时长取整小节拍数
     *   （32/16/8/4 拍），重叠可以比普通淡化更久；低频交接落在中段最近的下拍上，旧歌低音在下拍“让位”、新歌低音在下拍“接棒”。
     * - 否则（网格不可信 / 速度差太大，强行对拍只会打架）：退回一次平滑的等功率淡化，不做任何变速。
     */
    private fun buildTransitionPlan(current: Track, next: Track, allowTempoShift: Boolean): AutoMixPlan {
        val outgoingAnalysis = beatAnalysisById[current.id]
        val incomingAnalysis = beatAnalysisById[next.id]
        val outgoing = reliableBeatAnalysis(current)
        val incoming = reliableBeatAnalysis(next)
        val limitMs = transitionSeconds.coerceIn(2, 16) * 1_000L
        val currentEdges = edgesOf(current)
        val nextEdges = edgesOf(next)
        // 过渡以“实际听得见的结尾”为终点，尾部静音和很长的淡出不算进重叠里。
        val soundEndMs = (currentEdges?.soundEndMs ?: current.durationMs)
            .coerceIn(current.durationMs / 2, current.durationMs)
        customPlan(current, next)?.let { return it }
        // 新歌一开口就是人声：旧歌放完直接切入，不淡入淡出（40ms 只用来防爆音）。
        val incomingVocalStart = nextEdges?.vocalStartMs
        val incomingSoundStart = nextEdges?.soundStartMs ?: incomingAnalysis?.introSilenceMs ?: 0L
        if (incomingVocalStart != null && incomingVocalStart - incomingSoundStart <= VOCAL_OPENING_MS) {
            return AutoMixPlan(
                startPositionMs = minOf(soundEndMs - DIRECT_CUT_MS, current.durationMs - 120L).coerceAtLeast(0L),
                durationMs = DIRECT_CUT_MS,
                targetStartMs = minOf(incomingSoundStart, incomingVocalStart).coerceAtLeast(0L),
                tempoSpeed = 1f,
                beatCount = 0,
                transitionMode = "vocal_cut",
                transitionReason = "下一首开头即人声，直接切入"
            )
        }
        // 人声结束只是参考：唱到最后一刻的歌也要保证至少 minOverlap 的重叠，否则就是硬切。
        val vocalEnd = currentEdges?.vocalEndMs
        val minOverlapMs = minOf(limitMs, MIX_MIN_OVERLAP_MS)
        val earliestStartMs = minOf(vocalEnd ?: 0L, soundEndMs - minOverlapMs).coerceAtLeast(0L)

        // 速度兼容性：同时比较原速、半速和倍速解读，选与旧歌最接近的那一个。
        var tempoSpeed = 1f
        var outgoingTempoSpeed = 1f
        var measuredSpeedRatio = 1f
        var locked = false
        if (outgoing != null && incoming != null) {
            val equivalentIncomingBpm = listOf(incoming.bpm * 0.5, incoming.bpm, incoming.bpm * 2.0)
                .filter { it in 60.0..180.0 }
                .minByOrNull { kotlin.math.abs(60_000.0 / outgoing.lateBeatPeriodMs - it) }
            if (equivalentIncomingBpm != null) {
                // 重叠发生在旧歌结尾和新歌开头：用这两段各自的节拍周期算速度比，而不是全曲平均 BPM。
                val octave = equivalentIncomingBpm / incoming.bpm
                val rawSpeed = incoming.beatPeriodMs / (outgoing.lateBeatPeriodMs * octave)
                measuredSpeedRatio = rawSpeed.toFloat()
                if (allowTempoShift && rawSpeed in 0.94..1.06) {
                    // 把两首歌都推向共同的中间速度：新歌 sqrt(r)，旧歌 1/sqrt(r)。
                    // 两者的最终 BPM 相同，但各自需要调整的幅度都更小。
                    tempoSpeed = kotlin.math.sqrt(rawSpeed).toFloat()
                    outgoingTempoSpeed = (1.0 / kotlin.math.sqrt(rawSpeed)).toFloat()
                    locked = true
                } else if (!allowTempoShift && kotlin.math.abs(rawSpeed - 1.0) <= 0.012) {
                    locked = true
                }
            }
        }

        val audibleStartMs = maxOf(nextEdges?.soundStartMs ?: 0L, incomingAnalysis?.introSilenceMs ?: 0L)
        // 新歌从哪里切进来：让开唱点落在重叠的 entryOffsetMs 处（长前奏直接跳过）。
        fun incomingTarget(entryOffsetMs: Long): Long {
            val vocal = nextEdges?.vocalStartMs
                ?.takeIf { it <= minOf(MIX_MAX_SKIP_INTRO_MS, next.durationMs * 2 / 5) }
            val wanted = vocal?.let { it - (entryOffsetMs * tempoSpeed).toLong() } ?: 0L
            val target = if (locked) {
                val inc = incoming!!
                val floorMs = maxOf(audibleStartMs.toDouble(), inc.firstBeatMs)
                val bar = inc.prevBarTimeMs(wanted.toDouble())
                (if (bar >= floorMs) bar else inc.nextBarTimeMs(floorMs)).toLong()
            } else {
                maxOf(wanted, audibleStartMs)
            }
            return target.coerceIn(0L, next.durationMs)
        }
        // 旧歌还在唱时，新歌的开唱点往后让一点，但最晚不超过重叠的 3/4。
        fun entryOffset(startMs: Long, durationMs: Long, swapMs: Long): Long =
            ((vocalEnd ?: 0L) - startMs).coerceIn(swapMs, maxOf(swapMs, durationMs * 3 / 4))

        val phraseConfidence = max(
            outgoingAnalysis?.phraseConfidence ?: 0f,
            incomingAnalysis?.phraseConfidence ?: 0f
        )
        val hasSectionCue = outgoingAnalysis?.outroPhraseStartMs != null ||
            incomingAnalysis?.introEndMs != null || incomingAnalysis?.chorusStartMs != null
        val keyConflict = outgoingAnalysis?.let { out ->
            incomingAnalysis?.let { inc ->
                out.keyIndex in 0..23 && inc.keyIndex in 0..23 &&
                    out.keyConfidence >= 0.55f && inc.keyConfidence >= 0.55f &&
                    !areKeysHarmonicallyCompatible(out.keyIndex, inc.keyIndex)
            }
        } ?: false
        fun chooseMode(startMs: Long, durationMs: Long, swapMs: Long): Pair<String, String> {
            val incomingVocal = nextEdges?.vocalStartMs
            val incomingVocalEntryMs = incomingVocal?.let { vocalStart ->
                val target = incomingTarget(entryOffset(startMs, durationMs, swapMs))
                (vocalStart - target).coerceAtLeast(0L)
            }
            val outgoingVocalRemainingMs = vocalEnd?.let { (it - startMs).coerceAtLeast(0L) }
            val vocalOverlap = incomingVocalEntryMs != null && outgoingVocalRemainingMs != null &&
                incomingVocalEntryMs + 250L < outgoingVocalRemainingMs
            val tempoDifference = kotlin.math.abs(measuredSpeedRatio - 1f)
            return when {
                !locked -> "smooth_fade" to if (keyConflict)
                    "调性冲突，缩短平滑交接" else if (outgoing == null || incoming == null)
                    "节拍分析置信度不足，采用平滑淡化" else "两首速度差超出可锁定范围"
                keyConflict -> "short_cut" to "调性冲突，缩短节拍重叠"
                vocalOverlap -> "short_cut" to "两首人声会重叠，缩短交接"
                tempoDifference >= 0.035f -> "short_cut" to "速度差较大，缩短节拍重叠"
                phraseConfidence >= 0.18f && hasSectionCue && tempoDifference <= 0.025f ->
                    "long_mix" to "乐句边界明确且速度接近，延长乐句混合"
                phraseConfidence >= 0.18f && tempoDifference <= 0.025f ->
                    "long_mix" to "速度接近且节拍网格可靠，延长混合"
                else -> "short_cut" to "乐句置信度偏低，使用短节拍交接"
            }
        }

        if (locked) {
            val out = outgoing!!
            val period = out.lateBeatPeriodMs
            val endLimit = minOf(soundEndMs, current.durationMs - MIX_TAIL_GUARD_MS).coerceAtLeast(0L).toDouble()
            val modeProbeDuration = max(limitMs, MIX_LOCKED_MIN_OVERLAP_MS)
            val (selectedMode, selectedReason) = if (allowTempoShift) {
                chooseMode(
                    (endLimit - modeProbeDuration).toLong().coerceAtLeast(earliestStartMs),
                    modeProbeDuration,
                    modeProbeDuration / 2
                )
            } else {
                "short_cut" to "普通模式沿用原有节拍锁定过渡"
            }
            val preferredCounts = if (!allowTempoShift) intArrayOf(32, 16, 8, 4) else if (keyConflict) intArrayOf(4, 8) else when (selectedMode) {
                "long_mix" -> when {
                    transitionSeconds >= 12 -> intArrayOf(32, 16, 8, 4)
                    transitionSeconds >= 6 -> intArrayOf(16, 8, 32, 4)
                    else -> intArrayOf(16, 8, 32, 4)
                }
                else -> if (transitionSeconds >= 4) intArrayOf(16, 8, 4) else intArrayOf(8, 4, 16)
            }
            val maxLockedDurationMs = when {
                !allowTempoShift && vocalEnd == null -> limitMs
                !allowTempoShift -> maxOf(limitMs, MIX_LOCKED_MIN_OVERLAP_MS).coerceAtMost(MIX_MAX_OVERLAP_MS)
                selectedMode == "long_mix" -> MIX_MAX_OVERLAP_MS
                keyConflict -> 6_000L
                else -> maxOf(limitMs, 10_000L).coerceAtMost(12_000L)
            }
            for (count in preferredCounts) {
                val duration = period * count
                if (duration > maxLockedDurationMs) continue
                // 能量下降点可能只是安静的副歌或清唱，只有歌词能确认人声结束时才采用。
                val rawStart = outgoingAnalysis?.takeIf { it.phraseConfidence >= 0.18f }
                    ?.outroPhraseStartMs?.toDouble()
                    ?: (vocalEnd?.let { outgoingAnalysis?.energyDropStartMs?.toDouble() } ?: (endLimit - duration))
                val phraseStart = outgoingAnalysis?.takeIf { it.phraseConfidence >= 0.18f }
                    ?.phraseBoundariesMs?.filter { it >= rawStart - period * 4.0 && it <= rawStart + period * 8.0 }
                    ?.minByOrNull { kotlin.math.abs(it - rawStart) }
                val idealStart = phraseStart?.toDouble() ?: out.nextBarTimeMs(rawStart.coerceAtLeast(earliestStartMs.toDouble()))
                // 留不够尾巴就整小节地往前挪，保证终点也落在小节线上，而不是被硬截断。
                val start = if (idealStart + duration > endLimit) out.prevBarTimeMs(endLimit - duration) else idealStart
                // 对齐小节线时允许比参考起点早最多一个小节。
                if (start < earliestStartMs - period * 4.0 || start < 0.0 || start + duration > endLimit + 1.0) continue
                // 为了放下更长的重叠而提前太多（>2 小节）会把旧歌还很满的段落提前切走，此时改用更短的版本。
                if (count > 4 && idealStart - start > period * 8.0) continue
                // 低频交接点：中段内离中点最近的下拍；找不到下拍（4 拍的短过渡）就用中点（本身就在拍点上）。
                val mid = start + duration / 2.0
                val windowLo = start + duration * 0.25
                val windowHi = start + duration * 0.75
                val barBefore = out.prevBarTimeMs(mid)
                val barAfter = out.nextBarTimeMs(mid)
                val phraseSwap = outgoingAnalysis?.takeIf { it.phraseConfidence >= 0.18f }
                    ?.phraseBoundariesMs?.filter { it.toDouble() in windowLo..windowHi }
                    ?.minByOrNull { kotlin.math.abs(it.toDouble() - mid) }
                val swapBar = phraseSwap?.toDouble() ?: listOf(barBefore, barAfter)
                    .filter { it in windowLo..windowHi }.minByOrNull { kotlin.math.abs(it - mid) }
                val swapCenter = ((swapBar ?: mid) - start).toLong()
                val swapHalf = period.coerceIn(100.0, duration * 0.2).toLong()
                // 双唱：拍点已锁、调性不冲突，旧歌唱过重叠中点，新歌又有人声可接。
                val duet = allowTempoShift && !keyConflict && vocalEnd != null &&
                    nextEdges?.vocalStartMs != null && vocalEnd - start >= duration * 0.5
                return AutoMixPlan(
                    startPositionMs = start.toLong().coerceIn(0L, current.durationMs),
                    durationMs = duration.toLong().coerceAtLeast(500L),
                    // 双唱时让新歌在约 35% 处开口；否则等旧歌唱完再进。
                    targetStartMs = incomingTarget(
                        if (duet) (duration * 0.35).toLong()
                        else entryOffset(start.toLong(), duration.toLong(), swapCenter)
                    ),
                    duet = duet,
                    tempoSpeed = tempoSpeed,
                    outgoingTempoSpeed = outgoingTempoSpeed,
                    beatCount = count,
                    bassSwapCenterMs = swapCenter,
                    bassSwapHalfWidthMs = swapHalf,
                    transitionMode = selectedMode,
                    transitionReason = selectedReason,
                    speedRatio = measuredSpeedRatio
                )
            }
            // 一个整小节的版本都放不下（曲目尾巴太短）：落入下面的平滑淡化。
        }

        // Smooth fade is deliberately shorter when tempo grids cannot be locked.
        val fadeTargetMs = if (!allowTempoShift) maxOf(limitMs, 6_000L) else when {
            outgoing == null || incoming == null -> 6_000L
            kotlin.math.abs(measuredSpeedRatio - 1f) >= 0.08f -> 4_000L
            keyConflict -> 4_000L
            phraseConfidence >= 0.18f -> 7_000L
            else -> 6_000L
        }.coerceIn(1_500L, 10_000L)
        val fadePreferenceMs = transitionSeconds.coerceIn(2, 16) * 1_000L
        val fadeDurationTargetMs = if (!allowTempoShift) fadeTargetMs else if (fadePreferenceMs <= 4_000L) fadeTargetMs
            else minOf(fadeTargetMs + (fadePreferenceMs - 4_000L) / 2L, 10_000L)
        val fadeDurationMs = minOf(fadeDurationTargetMs, (soundEndMs - earliestStartMs).coerceAtLeast(500L))
        val rawStart = vocalEnd?.let { outgoingAnalysis?.energyDropStartMs }
            ?: (soundEndMs - fadeDurationMs)
        val startMs = rawStart.coerceAtMost(soundEndMs - fadeDurationMs).coerceAtLeast(earliestStartMs)
            .coerceIn(0L, current.durationMs)
        val durationMs = fadeDurationMs.coerceAtMost((soundEndMs - startMs).coerceAtLeast(500L)).coerceAtLeast(500L)
        return AutoMixPlan(
            startPositionMs = startMs,
            durationMs = durationMs,
            targetStartMs = incomingTarget(entryOffset(startMs, durationMs, durationMs / 2)),
            tempoSpeed = 1f,
            outgoingTempoSpeed = 1f,
            beatCount = 0,
            transitionMode = "smooth_fade",
            transitionReason = if (locked) "尾部空间不足，无法容纳完整小节" else
                if (outgoing == null || incoming == null) "节拍分析置信度不足" else "速度差超出锁定范围",
            speedRatio = measuredSpeedRatio
        )
    }

    private fun customRule(current: Track, next: Track) =
        PlaylistTransitions.activeRule(ctx, Favorites.keyOf(current), Favorites.keyOf(next))
            .takeIf { isPlaylistQueue }

    /** 歌单里手动指定的过渡：上一首在 leave 处结束，下一首的 enter 点同时响起。 */
    private fun customPlan(current: Track, next: Track): AutoMixPlan? {
        val rule = customRule(current, next) ?: return null
        val outgoing = reliableBeatAnalysis(current)
        val incoming = reliableBeatAnalysis(next)
        // 手点的时间不会很准，有节拍网格时吸附到最近的小节线。
        var leave = rule.leaveMs?.let { marked ->
            outgoing?.prevBarTimeMs(marked + outgoing.lateBeatPeriodMs * 2)?.toLong() ?: marked
        } ?: edgesOf(current)?.soundEndMs ?: current.durationMs
        leave = leave.coerceIn(minOf(1_000L, current.durationMs), (current.durationMs - 120L).coerceAtLeast(1_000L))
        val enter = rule.enterMs?.let { marked ->
            (incoming?.prevBarTimeMs(marked + incoming.beatPeriodMs * 2)?.toLong() ?: marked)
                .coerceIn(0L, next.durationMs)
        }
        val barMs = (outgoing?.lateBeatPeriodMs ?: 500.0) * 4
        var duration = if (rule.bars <= 0) DIRECT_CUT_MS else (barMs * rule.bars).toLong()
        duration = duration.coerceAtMost(leave)
        // 进入点前面的内容不够铺垫时缩短重叠，保证进入点仍然对准结束点。
        if (enter != null && rule.bars > 0) duration = duration.coerceAtMost(enter.coerceAtLeast(DIRECT_CUT_MS))
        val target = when {
            enter == null -> edgesOf(next)?.soundStartMs ?: 0L
            rule.bars <= 0 -> enter
            else -> (enter - duration).coerceAtLeast(0L)
        }
        val half = ((outgoing?.lateBeatPeriodMs ?: 500.0) * 0.5).toLong().coerceAtMost(duration / 4)
        return AutoMixPlan(
            startPositionMs = (leave - duration).coerceAtLeast(0L),
            durationMs = duration,
            targetStartMs = target,
            tempoSpeed = 1f,
            beatCount = 0,
            // 低频在结束点前半拍内交给新歌。
            bassSwapCenterMs = duration - half,
            bassSwapHalfWidthMs = half,
            transitionMode = "custom",
            transitionReason = "歌单手动过渡",
            duet = rule.bars > 0 && rule.style == TransitionStyle.DUET,
            bassSwap = rule.bars > 0 && rule.style != TransitionStyle.SMOOTH
        )
    }

    /** 从接缝前几秒开始播放，用来试听歌单过渡。 */
    fun previewTransition(indices: List<Int>) {
        if (indices.size < 2 || indices.any { it !in tracks.indices }) return
        isPlaylistQueue = true
        val plan = customPlan(tracks[indices[0]], tracks[indices[1]])
        playlistQueueSource.clear()
        playlistQueueSource.addAll(indices)
        rebuildQueueFrom(indices.first(), indices, preservePlayed = false)
        // 随机/智能模式会打乱顺序，试听时固定下一首。
        val start = plan?.startPositionMs ?: (tracks[indices[0]].durationMs - 20_000L)
        playIndex(indices.first(), "transition-preview", startPositionMs = (start - 6_000L).coerceAtLeast(0L))
        playNext(tracks[indices[1]].id)
    }

    /** 过渡编辑器用：一小节多长；没有可靠节拍分析时返回 null。 */
    fun barMsOf(trackId: Long, late: Boolean): Double? {
        val grid = tracks.firstOrNull { it.id == trackId }?.let { reliableBeatAnalysis(it) } ?: return null
        return (if (late) grid.lateBeatPeriodMs else grid.beatPeriodMs) * 4
    }

    /** 吸附到最近的小节线，算法与 customPlan 一致。 */
    fun snapToBar(trackId: Long, ms: Long, late: Boolean): Long {
        val track = tracks.firstOrNull { it.id == trackId } ?: return ms
        val grid = reliableBeatAnalysis(track) ?: return ms
        val period = if (late) grid.lateBeatPeriodMs else grid.beatPeriodMs
        return grid.prevBarTimeMs(ms + period * 2).toLong().coerceIn(0L, track.durationMs)
    }

    private fun beginMix(manual: Boolean) {
        if (!isPlaying || currentIndex !in tracks.indices || isMixing || mixPreparing) return
        val current = tracks.getOrNull(currentIndex) ?: return
        val nextIndex = nextTrackIndex() ?: return
        val next = tracks.getOrNull(nextIndex) ?: return
        cancelTempoGlide(resetRatio = true)
        mixTargetDeck = 1 - activeDeck
        val targetDeck = mixTargetDeck
        val currentId = current.id
        val basePlan = if (playbackMode == PlaybackMode.SMART_DJ) {
            buildAutoMixPlan(current, next)
        } else {
            buildStandardTransitionPlan(current, next)
        }
        // A user-triggered/manual transition must never jump into a chorus.
        val plan = if (!manual && playbackMode == PlaybackMode.SMART_DJ) {
            buildChorusToChorusPlan(current, next, basePlan)
        } else basePlan
        mixPreparing = true
        mixPreparationJob?.cancel()
        val preparationGeneration = ++mixPreparationGeneration
        mixPreparationJob = activityScope.launch {
            var actualTargetStartMs = plan.targetStartMs
            try {
                // Rebuild the incoming Deck so its ring starts at the detected first beat
                // and pre-buffered unity-speed PCM cannot bypass WSOLA.
                deck(targetDeck).stop()
                deck(targetDeck).setTimeStretchRatio(plan.tempoSpeed)
                audioEngine.setDeckGain(targetDeck, 0f)
                assignDeckTrack(targetDeck, next)
                deck(targetDeck).start(next.uri, plan.targetStartMs) {
                    actualTargetStartMs = 0L
                    status = "下一首首拍定位失败 · 已从头预载"
                }
                val primed = audioEngine.awaitDeckReady(targetDeck, minBufferMs = 120, maxWaitMs = 1_500L)
                if (preparationGeneration != mixPreparationGeneration || !primed || !isPlaying || currentIndex !in tracks.indices ||
                    tracks[currentIndex].id != currentId || nextTrackIndex() != nextIndex
                ) {
                    deck(targetDeck).stop()
                    deck(targetDeck).setTimeStretchRatio(1f)
                    if (preparationGeneration == mixPreparationGeneration && !primed &&
                        isPlaying && currentIndex in tracks.indices && tracks[currentIndex].id == currentId &&
                        nextTrackIndex() == nextIndex
                    ) {
                        // A transient decoder/ring-buffer delay must not permanently disable
                        // transitions for this track. Let the tick retry after a short cooldown.
                        mixRetryAfterElapsedMs = SystemClock.elapsedRealtime() + MIX_PREP_RETRY_DELAY_MS
                        status = "AutoMix 预载稍慢 · 正在重试"
                        AppLog.w("AutoMix", "incoming deck not primed; retrying in ${MIX_PREP_RETRY_DELAY_MS}ms")
                    }
                    return@launch
                }

                updatePlaybackPosition()
                val remainingNow = (current.durationMs - positionMs).coerceAtLeast(0L)
                if (remainingNow < 500L) {
                    deck(targetDeck).stop()
                    deck(targetDeck).setTimeStretchRatio(1f)
                    manualOverrideForTrack = true
                    return@launch
                }
                isMixing = true
                mixLabelIndex = -1
                crossfadeValue = 0f
                mixCompleted = false
                // The Deck is prepared several seconds before the scheduled fade.
                // Keep the planned start so preparation latency cannot push the
                // transition beyond the outgoing track's end.
                val outgoingTimelinePosition = deck(activeDeck).estimatedPlaybackPositionMs()
                    .coerceIn(0L, current.durationMs)
                mixStartPosition = max(plan.startPositionMs, outgoingTimelinePosition)
                val outgoingMediaDistanceMs = (mixStartPosition - outgoingTimelinePosition).coerceAtLeast(0L)
                val outgoingGlideMediaMs = if (
                    plan.outgoingTempoSpeed != 1f && outgoingMediaDistanceMs >= 500L
                ) outgoingMediaDistanceMs.coerceAtMost(4_000L) else 0L
                val outgoingGlideAverageRatio = (1f + plan.outgoingTempoSpeed) * 0.5f
                val outgoingGlideDurationMs = if (outgoingGlideMediaMs > 0L) {
                    (outgoingGlideMediaMs / outgoingGlideAverageRatio).toLong().coerceAtLeast(1L)
                } else 0L
                if (outgoingGlideDurationMs > 0L) {
                    startTempoGlide(
                        deckIndex = activeDeck,
                        trackId = currentId,
                        from = 1f,
                        to = plan.outgoingTempoSpeed,
                        durationMs = outgoingGlideDurationMs,
                        preMix = true
                    )
                }
                var beats = plan.beatCount
                var durationMs = plan.durationMs
                var transitionMode = plan.transitionMode
                var transitionReason = plan.transitionReason
                var swapCenterMs = plan.bassSwapCenterMs
                var swapHalfMs = plan.bassSwapHalfWidthMs
                val grid = reliableBeatAnalysis(current)
                if (beats > 0 && grid != null && mixStartPosition - plan.startPositionMs > LATE_START_TOLERANCE_MS) {
                    // 预载晚了：不能从半拍处开混，顺延到旧歌的下一个小节线，剩余长度不够就缩短拍数。
                    val bar = grid.nextBarTimeMs(mixStartPosition.toDouble())
                    val end = minOf(
                        edgesOf(current)?.soundEndMs ?: current.durationMs,
                        current.durationMs - MIX_TAIL_GUARD_MS
                    )
                    val fit = intArrayOf(32, 16, 8, 4).firstOrNull {
                        it <= beats && bar + grid.lateBeatPeriodMs * it <= end + 1.0
                    }
                    if (fit != null) {
                        mixStartPosition = bar.toLong()
                        beats = fit
                        durationMs = (grid.lateBeatPeriodMs * fit).toLong()
                        swapCenterMs = durationMs / 2
                        swapHalfMs = (grid.lateBeatPeriodMs * 0.5).toLong()
                        AppLog.i("AutoMix", "late preload, moved to next bar start=$mixStartPosition beats=$fit")
                    } else {
                        beats = 0
                        swapCenterMs = 0L
                        swapHalfMs = 0L
                        transitionMode = "smooth_fade"
                        transitionReason = "预载延迟后已无完整小节，降级为平滑淡化"
                        AppLog.w("AutoMix", "late preload, no bar left; using smooth fade")
                    }
                }
                mixTargetBaseMs = actualTargetStartMs
                mixRetryAfterElapsedMs = 0L
                mixDurationMs = durationMs.coerceAtMost((current.durationMs - mixStartPosition).coerceAtLeast(1L)).coerceAtLeast(1L)
                Log.i(
                    "SonicMixMix",
                    "prepared track=${current.title} positionMs=$positionMs scheduledStartMs=${plan.startPositionMs} " +
                        "fadeStartMs=$mixStartPosition durationMs=$mixDurationMs energyDropMs=${beatAnalysisById[current.id]?.energyDropStartMs}"
                )
                mixTempoSpeed = plan.tempoSpeed
                AppLog.i(
                    "AutoMix",
                    "transition startMs=$mixStartPosition durationMs=$mixDurationMs mode=$transitionMode " +
                        "beats=$beats speedRatio=${"%.4f".format(java.util.Locale.US, plan.speedRatio)} " +
                        "reason=$transitionReason incomingStartMs=$actualTargetStartMs"
                )
                val outputRate = audioEngine.outputSampleRate().coerceAtLeast(1)
                // 先按变速曲线积分出到达旧歌目标媒体位置所需的墙钟时间，再映射到输出帧。
                // smoothstep 的平均倍率为首尾倍率的均值；渐变结束后的剩余距离按目标倍率折算。
                val mediaAfterGlideMs = (outgoingMediaDistanceMs - outgoingGlideMediaMs).coerceAtLeast(0L)
                val wallDelayMs = if (outgoingGlideDurationMs > 0L) {
                    outgoingGlideDurationMs +
                        (mediaAfterGlideMs / plan.outgoingTempoSpeed.coerceAtLeast(0.01f)).toLong()
                } else {
                    outgoingMediaDistanceMs
                }
                val framesUntilFade = wallDelayMs * outputRate / 1_000L
                val scheduledStartFrame = audioEngine.outputFrames() + framesUntilFade
                mixTargetAnchorFrames = scheduledStartFrame
                deckBPositionMs = mixTargetBaseMs
                // Both decks are unity at the mixer input; native DSP owns the direction
                // and the per-sample gains. The incoming ring is not consumed before this frame.
                audioEngine.setDeckGain(activeDeck, 1f)
                audioEngine.setDeckGain(targetDeck, 1f)
                // 每次过渡都写一遍，避免沿用上一次的状态；降级为平滑淡化时不双唱。
                val duet = plan.duet
                audioEngine.setVocalBlend(duet)
                AppLog.i("AutoMix", "duet=$duet")
                audioEngine.setTransition(
                    scheduledStartFrame,
                    (mixDurationMs * outputRate / 1_000L).coerceAtLeast(1L),
                    activeDeck,
                    // 低频交接对所有过渡都启用：即使节拍没对齐，旧歌低频先留、新歌低频后进，也能避免两条低音线叠在一起发糊。
                    bassSwap = plan.bassSwap,
                    // 节拍锁定的过渡把交接点压在下拍上（卡点）；其余情况为 0，混音器用默认的“中点 ± 5%”。
                    bassSwapCenterFrames = swapCenterMs * outputRate / 1_000L,
                    bassSwapHalfWidthFrames = swapHalfMs * outputRate / 1_000L
                )
                status = when {
                    manual -> "手动节拍过渡"
                    transitionMode == "custom" -> "歌单过渡"
                    transitionMode == "vocal_cut" -> "AutoMix · 人声直接切入"
                    plan.tempoSpeed != 1f -> "AutoMix · 节拍匹配（轻微变速）"
                    beats > 0 -> "AutoMix · $beats 拍节拍过渡"
                    else -> "AutoMix · 平滑交叉淡化"
                }
                audioEngine.setPaused(false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                deck(targetDeck).setTimeStretchRatio(1f)
                if (preparationGeneration == mixPreparationGeneration && isPlaying && currentIndex in tracks.indices &&
                    tracks[currentIndex].id == currentId && nextTrackIndex() == nextIndex
                ) {
                    mixRetryAfterElapsedMs = SystemClock.elapsedRealtime() + MIX_PREP_RETRY_DELAY_MS
                    status = "AutoMix 准备失败 · 正在重试"
                    AppLog.w("AutoMix", "incoming deck preparation failed; retrying: ${error.message ?: error.javaClass.simpleName}")
                }
                Log.w("SonicMixMix", "Unable to prepare incoming Deck", error)
            } finally {
                if (preparationGeneration == mixPreparationGeneration) {
                    mixPreparing = false
                    mixPreparationJob = null
                }
            }
        }
    }

    /**
     * 过渡过半（新歌已明显盖过旧歌）时，把标题/封面/时长/进度/通知切到下一首，
     * 不再等整段淡入淡出结束才换标签。只改“展示”，音频与 finishMix 的收尾逻辑不变。
     */
    private fun flipMixLabel() {
        val idx = nextTrackIndex() ?: return
        if (idx !in tracks.indices) return
        mixLabelIndex = idx
        AppLog.i("切歌", "过渡过半，展示切到 #$idx ${tracks[idx].title}")
        loadArtwork(tracks[idx])
        syncMedia(forceState = true)
        publishPlayerState()
    }

    /** 过渡被取消（拖动进度、手动交叉淡化）时，把展示切回仍在播放的当前曲目。 */
    private fun cancelMixLabel() {
        if (mixLabelIndex < 0) return
        mixLabelIndex = -1
        tracks.getOrNull(currentIndex)?.let { loadArtwork(it) }
        syncMedia(forceState = true)
    }

    private fun finishMix() {
        if (!isMixing) return
        val nextIndex = nextTrackIndex() ?: run {
            isMixing = false
            mixLabelIndex = -1
            deck(mixTargetDeck).stop()
            deck(mixTargetDeck).setTimeStretchRatio(1f)
            audioEngine.setCrossfade(0f, false)
            audioEngine.setDeckGain(activeDeck, 1f)
            audioEngine.setDeckGain(mixTargetDeck, 0f)
            crossfadeValue = 0f
            manualOverrideForTrack = true
            return
        }
        val oldDeck = activeDeck
        activeDeck = mixTargetDeck
        audioEngine.setActiveDeck(activeDeck)
        audioEngine.setCrossfade(0f, false)
        val outputFrames = audioEngine.outputFrames()
        val latencyFrames = audioEngine.outputLatencyFrames()
        val sampleRate = audioEngine.outputSampleRate().coerceAtLeast(1)
        // The decoder timeline includes PCM still queued for output. Subtract that
        // remainder and hardware latency to preserve the audible position at handoff.
        // 不在这里把速度复位：过渡期间新歌一直锁在旧歌的速度上，下面用 startTempoGlide 平滑回正。
        val consumedPositionMs = deck(activeDeck).estimatedPlaybackPositionMs()
        val incomingPositionMs = (consumedPositionMs - latencyFrames * 1_000L / sampleRate).coerceAtLeast(0L)
        positionAnchorFrames = (outputFrames - latencyFrames).coerceAtLeast(0L)
        positionBaseMs = incomingPositionMs
        positionMs = incomingPositionMs
        deckBPositionMs = 0L
        onTrackChanged(tracks[nextIndex], nextIndex, "auto-mix", progressOriginMs = 0L)
        isMixing = false
        mixLabelIndex = -1
        manualOverrideForTrack = false
        manualCrossfadePreparedTrackId = Long.MIN_VALUE
        crossfadeValue = 0f
        mixCompleted = true
        deck(oldDeck).setTimeStretchRatio(1f)
        deck(oldDeck).stop()
        audioEngine.setDeckGain(oldDeck, 0f)
        audioEngine.setDeckGain(activeDeck, 1f)
        status = "无感过渡完成 · 已切换至下一首"
        val tempoDeviation = kotlin.math.abs(mixTempoSpeed - 1f)
        startTempoGlide(
            deckIndex = activeDeck,
            trackId = tracks[nextIndex].id,
            from = mixTempoSpeed,
            durationMs = (4_000f + tempoDeviation * 100f * 1_500f).toLong().coerceAtMost(12_000L)
        )
        loadUpcoming()
    }

    // ───────── 过渡后的变速回正 ─────────
    private var tempoGlideActive = false
    private var tempoGlideDeck = 0
    private var tempoGlideTrackId = Long.MIN_VALUE
    private var tempoGlideSeekId = 0
    private var tempoGlideFrom = 1f
    private var tempoGlideTo = 1f
    private var tempoGlidePreMix = false
    private var tempoGlideDurationMs = 1L
    private var tempoGlideElapsedMs = 0L
    private var tempoGlideLastTick = 0L
    private var tempoGlideDriftMs = 0.0

    /** 新歌在重叠期间贴着旧歌的速度，过渡结束后用几秒钟慢慢回到原速，听感上没有变速的痕迹。 */
    private fun startTempoGlide(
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
    private fun cancelTempoGlide(resetRatio: Boolean) {
        if (!tempoGlideActive) return
        tempoGlideActive = false
        if (resetRatio) deck(tempoGlideDeck).setTimeStretchRatio(1f)
    }

    private fun advanceTempoGlide(now: Long) {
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

    private fun finishQueueAtEnd() {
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

    override fun togglePlayback() {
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

    private fun updatePlaybackPosition() {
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

    override fun seekToPosition(targetMs: Long) {
        if (currentIndex !in tracks.indices) return
        cancelManualTransition()
        manualCrossfadePreparedTrackId = Long.MIN_VALUE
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
            crossfadeValue = 0f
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
                Log.i("SonicMixSeek", "complete id=$requestId targetMs=$target t=${SystemClock.elapsedRealtime()} outputFrames=${audioEngine.outputFrames()} playing=$isPlaying mixing=$isMixing crossfade=$crossfadeValue")
            } else {
                status = "跳转失败，请重试"
                Log.w("SonicMixSeek", "failed id=$requestId targetMs=$target")
            }
        }
    }

    private fun cancelManualTransition() {
        manualTransitionGeneration++
        manualTransitionJob?.cancel()
        manualTransitionJob = null
        manualTransitionRunning = false
    }

    private fun resetManualCrossfadeForCurrent() {
        cancelManualTransition()
        if (crossfadeValue > 0f) {
            audioEngine.setCrossfade(0f, false)
            audioEngine.setDeckGain(activeDeck, 1f)
            audioEngine.setDeckGain(1 - activeDeck, 0f)
            crossfadeValue = 0f
        }
        deck(activeDeck).setTimeStretchRatio(1f)
        deck(1 - activeDeck).setTimeStretchRatio(1f)
        manualSpeedTargetRatios[0] = 1f
        manualSpeedTargetRatios[1] = 1f
        manualCrossfadePreparedTrackId = Long.MIN_VALUE
        manualOverrideForTrack = false
    }

    private fun prepareManualDeckFromStart(nextTrack: Track, targetDeck: Int) {
        if (manualCrossfadePreparedTrackId == nextTrack.id &&
            deckTrackIds[targetDeck] == nextTrack.id &&
            deck(targetDeck).currentUri == nextTrack.uri &&
            deck(targetDeck).isWorkerRunning
        ) return
        deck(targetDeck).stop()
        assignDeckTrack(targetDeck, nextTrack)
        deck(targetDeck).start(nextTrack.uri)
        manualCrossfadePreparedTrackId = nextTrack.id
    }

    override fun setManualDeckEq(deck: Int, band: Int, db: Float) {
        if (deck !in 0..1) return
        val physicalDeck = if (deck == 0) activeDeck else 1 - activeDeck
        val value = db.coerceIn(-12f, 6f)
        when (physicalDeck) {
            0 -> when (band) { 0 -> eqLowA = value; 1 -> eqMidA = value; 2 -> eqHighA = value; else -> return }
            1 -> when (band) { 0 -> eqLowB = value; 1 -> eqMidB = value; 2 -> eqHighB = value; else -> return }
        }
        val low = if (physicalDeck == 0) eqLowA else eqLowB
        val mid = if (physicalDeck == 0) eqMidA else eqMidB
        val high = if (physicalDeck == 0) eqHighA else eqHighB
        audioEngine.setDeckEq(physicalDeck, low, mid, high)
        publishPlayerState()
    }

    override fun setManualFadeTiming(fadeOutStart: Float, fadeInStart: Float, fadeOutEnd: Float, fadeInEnd: Float) {
        manualFadeOutStart = fadeOutStart.coerceIn(0f, 0.98f)
        manualFadeInStart = fadeInStart.coerceIn(0f, 0.98f)
        manualFadeOutEnd = maxOf(manualFadeOutEnd, manualFadeOutStart + 0.02f).coerceAtMost(1f)
        manualFadeInEnd = maxOf(manualFadeInEnd, manualFadeInStart + 0.02f).coerceAtMost(1f)
        manualFadeOutEnd = fadeOutEnd.coerceIn(manualFadeOutStart + 0.02f, 1f)
        manualFadeInEnd = fadeInEnd.coerceIn(manualFadeInStart + 0.02f, 1f)
        publishPlayerState()
    }

    override fun setManualSpeedSettings(deckIndex: Int, amountPercent: Float, start: Float, curve: Float) {
        val amount = amountPercent.coerceIn(-6f, 6f)
        val startAt = start.coerceIn(0f, 0.98f)
        val exponent = curve.coerceIn(0.4f, 2.5f)
        if (deckIndex == 0) {
            manualSpeedAmountA = amount
            manualSpeedStartA = startAt
            manualSpeedCurveA = exponent
            manualSpeedPrefs.edit()
                .putFloat("manual_speed_a_amount", amount)
                .putFloat("manual_speed_a_start", startAt)
                .putFloat("manual_speed_a_curve", exponent)
                .apply()
        } else {
            manualSpeedAmountB = amount
            manualSpeedStartB = startAt
            manualSpeedCurveB = exponent
            manualSpeedPrefs.edit()
                .putFloat("manual_speed_b_amount", amount)
                .putFloat("manual_speed_b_start", startAt)
                .putFloat("manual_speed_b_curve", exponent)
                .remove("manual_speed_amount")
                .remove("manual_speed_start")
                .remove("manual_speed_curve")
                .apply()
        }
        publishPlayerState()
    }

    private fun applyManualSpeedValue(progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        val tA = ((p - manualSpeedStartA) / (1f - manualSpeedStartA).coerceAtLeast(0.02f)).coerceIn(0f, 1f)
        val tB = ((p - manualSpeedStartB) / (1f - manualSpeedStartB).coerceAtLeast(0.02f)).coerceIn(0f, 1f)
        val shapedA = tA.toDouble().pow(manualSpeedCurveA.toDouble()).toFloat()
        val shapedB = tB.toDouble().pow(manualSpeedCurveB.toDouble()).toFloat()
        manualSpeedTargetRatios[0] = (1f + manualSpeedAmountA / 100f * shapedA).coerceIn(0.94f, 1.06f)
        manualSpeedTargetRatios[1] = (1f + manualSpeedAmountB / 100f * shapedB).coerceIn(0.94f, 1.06f)
        deck(activeDeck).setTimeStretchRatio(manualSpeedTargetRatios[0])
        deck(1 - activeDeck).setTimeStretchRatio(manualSpeedTargetRatios[1])
    }

    private fun applyManualAutomationValue(progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        applyManualSpeedValue(p)
        val out = ((p - manualFadeOutStart) / (manualFadeOutEnd - manualFadeOutStart).coerceAtLeast(0.001f)).coerceIn(0f, 1f)
        val incoming = ((p - manualFadeInStart) / (manualFadeInEnd - manualFadeInStart).coerceAtLeast(0.001f)).coerceIn(0f, 1f)
        crossfadeValue = p
        val gainA = cos(out * PI / 2.0).toFloat()
        val gainB = sin(incoming * PI / 2.0).toFloat()
        audioEngine.setCrossfadeGains(p, if (activeDeck == 0) gainA else gainB, if (activeDeck == 0) gainB else gainA, true)
    }

    private fun applyManualCrossfadeValue(value: Float) {
        val x = value.coerceIn(0f, 1f)
        crossfadeValue = x
        applyManualSpeedValue(x)
        audioEngine.setCrossfade(x, true)
        // Equal-power gains: the midpoint remains at -3 dB per deck rather than dipping.
        audioEngine.setDeckGain(activeDeck, cos(x * PI / 2.0).toFloat())
        audioEngine.setDeckGain(1 - activeDeck, sin(x * PI / 2.0).toFloat())
    }

    override fun setManualCrossfade(value: Float) {
        val nextIndex = nextTrackIndex()
        val nextTrack = nextIndex?.let { tracks.getOrNull(it) }
        if (nextTrack == null) {
            cancelManualTransition()
            audioEngine.setCrossfade(0f, false)
            crossfadeValue = 0f
            audioEngine.setDeckGain(activeDeck, 1f)
            audioEngine.setDeckGain(1 - activeDeck, 0f)
            publishPlayerState()
            return
        }

        cancelManualTransition()
        val targetDeck = 1 - activeDeck
        if (mixPreparing) {
            mixPreparationGeneration++
            mixPreparationJob?.cancel()
            mixPreparationJob = null
            mixPreparing = false
            deck(mixTargetDeck).setTimeStretchRatio(1f)
        }
        if (isMixing) {
            isMixing = false
            deck(mixTargetDeck).setTimeStretchRatio(1f)
            audioEngine.setCrossfade(0f, false)
            audioEngine.setDeckGain(activeDeck, 1f)
            audioEngine.setDeckGain(mixTargetDeck, 0f)
            mixCompleted = false
            cancelMixLabel()
            status = "自动过渡已取消 · 手动交叉淡化"
        }
        manualOverrideForTrack = true
        val x = value.coerceIn(0f, 1f)
        if (x > 0.001f) prepareManualDeckFromStart(nextTrack, targetDeck)
        else manualCrossfadePreparedTrackId = Long.MIN_VALUE
        if (x >= 0.999f) {
            // Keep a little of Deck A audible while the final Deck B prebuffer completes.
            applyManualCrossfadeValue(0.98f)
            startManualPromotion(nextIndex, targetDeck)
        } else {
            applyManualCrossfadeValue(x)
        }
        publishPlayerState()
    }

    override fun updateManualCrossfadeSeconds(seconds: Int) {
        manualCrossfadeSeconds = seconds.coerceIn(0, 12)
        ctx.getSharedPreferences("sonicmix_playback_preferences", Context.MODE_PRIVATE)
            .edit().putInt("manual_crossfade_seconds", manualCrossfadeSeconds).apply()
        publishPlayerState()
    }

    override fun triggerManualTransition() {
        if (manualTransitionRunning || currentIndex !in tracks.indices) return
        val nextIndex = nextTrackIndex() ?: run {
            status = "没有可过渡的下一首"
            publishPlayerState()
            return
        }
        val nextTrack = tracks.getOrNull(nextIndex) ?: return
        val targetDeck = 1 - activeDeck
        if (mixPreparing) {
            mixPreparationGeneration++
            mixPreparationJob?.cancel()
            mixPreparationJob = null
            mixPreparing = false
            deck(mixTargetDeck).setTimeStretchRatio(1f)
        }
        if (isMixing) {
            isMixing = false
            deck(mixTargetDeck).setTimeStretchRatio(1f)
            audioEngine.setCrossfade(0f, false)
            audioEngine.setDeckGain(activeDeck, 1f)
            audioEngine.setDeckGain(mixTargetDeck, 0f)
            mixCompleted = false
            cancelMixLabel()
        }
        manualOverrideForTrack = true
        prepareManualDeckFromStart(nextTrack, targetDeck)
        mixTargetDeck = targetDeck
        val generation = ++manualTransitionGeneration
        manualTransitionRunning = true
        manualOverrideForTrack = true
        status = "正在手动过渡至「${nextTrack.title}」"
        publishPlayerState()
        manualTransitionJob = activityScope.launch {
            try {
                val primed = audioEngine.awaitDeckReady(targetDeck, minBufferMs = 120, maxWaitMs = 2_500L)
                if (!primed || generation != manualTransitionGeneration ||
                    currentIndex !in tracks.indices || nextTrackIndex() != nextIndex ||
                    tracks.getOrNull(nextIndex)?.id != nextTrack.id
                ) {
                    if (generation == manualTransitionGeneration) {
                        status = "下一首预载未完成 · 手动过渡已取消"
                        applyManualCrossfadeValue(0f)
                    }
                    return@launch
                }
                val start = crossfadeValue.coerceIn(0f, 1f)
                val durationMs = manualCrossfadeSeconds * 1_000L
                if (durationMs <= 0L) {
                    applyManualCrossfadeValue(1f)
                } else {
                    var elapsedMs = 0L
                    var lastTick = SystemClock.elapsedRealtime()
                    while (elapsedMs < durationMs && generation == manualTransitionGeneration) {
                        delay(16L)
                        val now = SystemClock.elapsedRealtime()
                        if (isPlaying) elapsedMs += (now - lastTick).coerceAtLeast(0L)
                        lastTick = now
                        if (currentIndex !in tracks.indices || nextTrackIndex() != nextIndex ||
                            tracks.getOrNull(nextIndex)?.id != nextTrack.id
                        ) return@launch
                        val linear = (elapsedMs.toFloat() / durationMs).coerceIn(0f, 1f)
                        val eased = linear * linear * (3f - 2f * linear)
                        applyManualAutomationValue(start + (1f - start) * eased)
                    }
                }
                if (generation == manualTransitionGeneration && crossfadeValue >= 0.999f) {
                    promoteManualDeck(nextIndex, targetDeck, nextTrack)
                }
            } finally {
                if (generation == manualTransitionGeneration) {
                    manualTransitionRunning = false
                    manualTransitionJob = null
                    publishPlayerState()
                }
            }
        }
    }

    private fun startManualPromotion(nextIndex: Int, targetDeck: Int) {
        if (manualTransitionRunning) return
        val nextTrack = tracks.getOrNull(nextIndex) ?: return
        prepareManualDeckFromStart(nextTrack, targetDeck)
        val generation = ++manualTransitionGeneration
        manualTransitionRunning = true
        manualTransitionJob = activityScope.launch {
            try {
                val primed = audioEngine.awaitDeckReady(targetDeck, minBufferMs = 120, maxWaitMs = 2_500L)
                if (primed && generation == manualTransitionGeneration &&
                    nextTrackIndex() == nextIndex && tracks.getOrNull(nextIndex)?.id == nextTrack.id
                ) {
                    applyManualCrossfadeValue(1f)
                    promoteManualDeck(nextIndex, targetDeck, nextTrack)
                } else if (generation == manualTransitionGeneration) {
                    applyManualCrossfadeValue(0f)
                    manualCrossfadePreparedTrackId = Long.MIN_VALUE
                    status = "下一首尚未准备好 · 已恢复当前歌曲"
                }
            } finally {
                if (generation == manualTransitionGeneration) {
                    manualTransitionRunning = false
                    manualTransitionJob = null
                    publishPlayerState()
                }
            }
        }
    }

    private fun promoteManualDeck(nextIndex: Int, targetDeck: Int, nextTrack: Track) {
        if (currentIndex !in tracks.indices || nextTrackIndex() != nextIndex ||
            tracks.getOrNull(nextIndex)?.id != nextTrack.id || targetDeck == activeDeck ||
            deckTrackIds[targetDeck] != nextTrack.id || deck(targetDeck).currentUri != nextTrack.uri
        ) return
        val oldDeck = activeDeck
        val outputFrames = audioEngine.outputFrames()
        val latencyFrames = audioEngine.outputLatencyFrames()
        val sampleRate = audioEngine.outputSampleRate().coerceAtLeast(1)
        val consumedPositionMs = deck(targetDeck).estimatedPlaybackPositionMs()
        val incomingPositionMs = (consumedPositionMs - latencyFrames * 1_000L / sampleRate).coerceAtLeast(0L)
        activeDeck = targetDeck
        mixTargetDeck = 1 - activeDeck
        audioEngine.setActiveDeck(activeDeck)
        audioEngine.setCrossfade(0f, false)
        positionAnchorFrames = (outputFrames - latencyFrames).coerceAtLeast(0L)
        positionBaseMs = incomingPositionMs
        positionMs = incomingPositionMs
        deckBPositionMs = 0L
        onTrackChanged(nextTrack, nextIndex, "manual-crossfade", progressOriginMs = 0L)
        // 手动过渡交接完成后立即恢复新曲原速，不再执行渐变恢复。
        deck(activeDeck).setTimeStretchRatio(1f)
        manualSpeedTargetRatios[0] = 1f
        manualSpeedTargetRatios[1] = 1f
        isMixing = false
        mixLabelIndex = -1
        manualOverrideForTrack = false
        crossfadeValue = 0f
        mixCompleted = true
        deck(oldDeck).setTimeStretchRatio(1f)
        deck(oldDeck).stop()
        audioEngine.setDeckGain(oldDeck, 0f)
        audioEngine.setDeckGain(activeDeck, 1f)
        status = "手动过渡完成 · 已切换至下一首"
        lastClock = if (isPlaying) SystemClock.elapsedRealtime() else 0L
        loadUpcoming()
        syncMedia(forceState = true)
        publishPlayerState()
    }

    override fun nextAction() {
        nextTrackIndex()?.let { next ->
            Log.i("SonicMixTrack", "manual-next -> playIndex($next)")
            playIndex(next, "manual-next")
        }
    }

    override fun previousAction() {
        if (currentIndex !in tracks.indices) return
        if (positionMs > 3_000L) seekToPosition(0L) else previousTrackIndex()?.let(::playIndex)
    }

    private fun loadArtwork(track: Track) {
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

    private fun restartOutputAfterRouteChange() {
        if (!engineStarted) return
        handler.removeCallbacks(routeRestartRunnable)
        handler.postDelayed(routeRestartRunnable, ROUTE_RESTART_DEBOUNCE_MS)
    }

    /**
     * Rebuild the complete playback route, not just the platform output stream.
     * MediaCodecDeck captures pcmOutput.sampleRate when decoding starts; keeping
     * old decks/ring data after a route reopen can cause speed and pitch changes.
     */
    private fun performOutputRestartAfterRouteChange() {
        if (!engineStarted) return
        if (routeRestartInFlight || outputDeckRebuildInFlight) {
            routeRestartPending = true
            return
        }
        routeRestartInFlight = true

        val wasPlaying = isPlaying || pendingResumePlayback
        pendingResumePlayback = false
        if (isPlaying) updatePlaybackPosition()
        val preparationToCancel = mixPreparationJob
        if (mixPreparing) {
            mixPreparationGeneration++
            preparationToCancel?.cancel()
            mixPreparationJob = null
            mixPreparing = false
            deck(mixTargetDeck).setTimeStretchRatio(1f)
        }
        if (isMixing) finishMix()

        val heldIndex = currentIndex
        val heldTrack = tracks.getOrNull(heldIndex)
        val heldPosition = positionMs.coerceAtLeast(0L)
        val requestGeneration = playRequestId

        // Quiesce both PCM producers and mute before destroying the platform stream.
        isPlaying = false
        lastClock = 0L
        audioEngine.setPaused(true)
        seekRequestId++
        deckTrackIds[0] = null
        deckTrackIds[1] = null
        isMixing = false
        mixLabelIndex = -1
        crossfadeValue = 0f
        mixCompleted = false
        manualOverrideForTrack = false
        mixRetryAfterElapsedMs = 0L
        audioEngine.setCrossfade(0f, false)
        audioEngine.setActiveDeck(activeDeck)
        audioEngine.setDeckGain(0, if (activeDeck == 0) 1f else 0f)
        audioEngine.setDeckGain(1, if (activeDeck == 1) 1f else 0f)
        deckA.setTimeStretchRatio(1f)
        deckB.setTimeStretchRatio(1f)
        status = "正在切换音频设备…"
        publishPlayerState()

        activityScope.launch {
            try {
                // Join the preparation coroutine and both producers before clearing rings.
                preparationToCancel?.cancelAndJoin()
                deckA.stopAndJoin()
                deckB.stopAndJoin()
                audioEngine.clearDeck(0)
                audioEngine.clearDeck(1)
                val requestedDeviceId = audioPrefs.getInt("out_device_id", -1)
                val requestedDeviceAvailable = requestedDeviceId < 0 ||
                    audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                        ?.any { it.isSink && it.id == requestedDeviceId } == true
                val restarted = withContext(Dispatchers.IO) {
                    if (requestedDeviceId >= 0 && !requestedDeviceAvailable) {
                        AppLog.w("路由", "已选输出设备已断开，回退到系统默认输出")
                        if (audioEngine.setOutputDeviceId(-1)) {
                            true
                        } else {
                            // The transactional setter restores the old preference on failure.
                            // Force the safe default before the recovery monitor retries.
                            audioPrefs.edit().putInt("out_device_id", -1).apply()
                            audioEngine.restartOutput()
                        }
                    } else {
                        audioEngine.restartOutput()
                    }
                }
                if (!restarted) {
                    AppLog.w("路由", "输出设备切换后重建失败")
                    status = AUDIO_OUTPUT_UNAVAILABLE_STATUS
                    if (heldTrack != null && pendingPlayRequest == null) {
                        pendingPlayRequest = PendingPlayRequest(
                            heldIndex, "route-change-recovery", !wasPlaying,
                            false, heldPosition.coerceAtMost(heldTrack.durationMs), ++playRequestId
                        )
                    }
                    return@launch
                }

                // A newer user track request wins over this route-change snapshot.
                if (requestGeneration != playRequestId || heldIndex != currentIndex ||
                    (heldTrack != null && tracks.getOrNull(currentIndex)?.id != heldTrack.id)
                ) {
                    AppLog.i("路由", "切换期间播放请求已更新，稍后执行新的播放请求")
                    return@launch
                }

                audioEngine.setActiveDeck(activeDeck)
                audioEngine.setCrossfade(0f, false)
                audioEngine.setDeckGain(activeDeck, 1f)
                audioEngine.setDeckGain(1 - activeDeck, 0f)
                updateOutputRouteGain(quiet = true)

                if (heldTrack == null || heldIndex !in tracks.indices) {
                    audioEngine.setPaused(true)
                    status = "音频输出设备已切换"
                    return@launch
                }

                val resumePosition = heldPosition.coerceIn(0L, heldTrack.durationMs.coerceAtLeast(0L))
                assignDeckTrack(activeDeck, heldTrack)
                analysisCoordinator.ensureQuickLoudness(heldTrack)
                positionMs = resumePosition
                positionBaseMs = resumePosition
                deckBPositionMs = 0L
                deck(activeDeck).start(heldTrack.uri, resumePosition) {
                    positionMs = 0L
                    positionBaseMs = 0L
                    positionAnchorFrames = (audioEngine.outputFrames() -
                        audioEngine.outputLatencyFrames()).coerceAtLeast(0L)
                    playbackViewModel.updateProgress(0L)
                    status = "设备已切换 · 进度恢复失败，已从头播放"
                    publishPlayerState()
                }

                val primed = audioEngine.awaitDeckReady(activeDeck, minBufferMs = 180, maxWaitMs = 2_500L)
                if (!primed) {
                    AppLog.w("路由", "设备切换后 Deck $activeDeck 未达到预缓冲目标")
                }
                positionBaseMs = positionMs
                positionAnchorFrames = (audioEngine.outputFrames() -
                    audioEngine.outputLatencyFrames()).coerceAtLeast(0L)
                outputDeckRebuildPending = false
                isPlaying = wasPlaying
                pendingResumePlayback = false
                lastClock = if (wasPlaying) SystemClock.elapsedRealtime() else 0L
                audioEngine.setPaused(!wasPlaying)
                status = if (wasPlaying) "音频设备已切换 · 已继续播放" else "音频设备已切换 · 保持暂停"
                reapplyDeckNormalization()
                loadUpcoming()
                syncMedia(forceState = true)
                publishPlayerState()
                AppLog.i("路由", "完整重建完成 track=" + heldTrack.id + " position=" + positionMs + "ms rate=" + audioEngine.outputSampleRate() + "Hz backend=" + audioEngine.actualBackend)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.e("路由", "完整重建异常: " + (error.message ?: error.javaClass.simpleName))
                status = AUDIO_OUTPUT_UNAVAILABLE_STATUS
                if (heldTrack != null) {
                    if (audioEngine.isOutputRunning()) {
                        playIndex(
                            heldIndex, "route-change-recovery", startPaused = !wasPlaying,
                            persistTrackChange = false,
                            startPositionMs = heldPosition.coerceAtMost(heldTrack.durationMs)
                        )
                    } else if (pendingPlayRequest == null) {
                        pendingPlayRequest = PendingPlayRequest(
                            heldIndex, "route-change-recovery", !wasPlaying,
                            false, heldPosition.coerceAtMost(heldTrack.durationMs), ++playRequestId
                        )
                    }
                }
            } finally {
                routeRestartInFlight = false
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

    fun hasNext(): Boolean = tracks.size > 1 && nextTrackIndex() != null

    override fun setAutoMix(enabled: Boolean) {
        autoMixEnabled = enabled
        saveSession()
        status = if (enabled) "AutoMix 已开启 · 将在人声结束后或曲目末尾自动衔接"
                 else "AutoMix 已关闭"
    }

    private fun publishPlayerState() {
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
            previous.manualCrossfadeSeconds == manualCrossfadeSeconds &&
            previous.manualSpeedAmountA == manualSpeedAmountA &&
            previous.manualSpeedStartA == manualSpeedStartA &&
            previous.manualSpeedCurveA == manualSpeedCurveA &&
            previous.manualSpeedAmountB == manualSpeedAmountB &&
            previous.manualSpeedStartB == manualSpeedStartB &&
            previous.manualSpeedCurveB == manualSpeedCurveB &&
            previous.eqLowA == (if (activeDeck == 0) eqLowA else eqLowB) &&
            previous.eqMidA == (if (activeDeck == 0) eqMidA else eqMidB) &&
            previous.eqHighA == (if (activeDeck == 0) eqHighA else eqHighB) &&
            previous.eqLowB == (if (activeDeck == 0) eqLowB else eqLowA) &&
            previous.eqMidB == (if (activeDeck == 0) eqMidB else eqMidA) &&
            previous.eqHighB == (if (activeDeck == 0) eqHighB else eqHighA) &&
            previous.fadeOutStart == manualFadeOutStart && previous.fadeInStart == manualFadeInStart &&
            previous.fadeOutEnd == manualFadeOutEnd && previous.fadeInEnd == manualFadeInEnd &&
            previous.manualTransitionRunning == manualTransitionRunning &&
            previous.crossfadeValue == crossfadeValue &&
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
            manualCrossfadeSeconds = manualCrossfadeSeconds,
            manualSpeedAmountA = manualSpeedAmountA,
            manualSpeedStartA = manualSpeedStartA,
            manualSpeedCurveA = manualSpeedCurveA,
            manualSpeedAmountB = manualSpeedAmountB,
            manualSpeedStartB = manualSpeedStartB,
            manualSpeedCurveB = manualSpeedCurveB,
            eqLowA = if (activeDeck == 0) eqLowA else eqLowB,
            eqMidA = if (activeDeck == 0) eqMidA else eqMidB,
            eqHighA = if (activeDeck == 0) eqHighA else eqHighB,
            eqLowB = if (activeDeck == 0) eqLowB else eqLowA,
            eqMidB = if (activeDeck == 0) eqMidB else eqMidA,
            eqHighB = if (activeDeck == 0) eqHighB else eqHighA,
            fadeOutStart = manualFadeOutStart, fadeInStart = manualFadeInStart,
            fadeOutEnd = manualFadeOutEnd, fadeInEnd = manualFadeInEnd,
            manualTransitionRunning = manualTransitionRunning,
            crossfadeValue = crossfadeValue,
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

    override fun setStatusText(text: String) { status = text }

    override fun hasTracks(): Boolean = tracks.isNotEmpty() || runCatching { libraryStore.hasSnapshot() }.getOrDefault(false)

    override fun setTransitionSeconds(seconds: Int) {
        transitionSeconds = seconds.coerceIn(2, 16).let { value -> (value / 2) * 2 }
        saveSession()
    }

    override fun onNotificationPermissionGranted() {
        mediaSessionManager.refreshNotification()
    }

    /** 只在服务被关闭（划掉任务且未在播放）时调用。 */
    fun release() {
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
        synchronized(Companion) { if (instance === this) instance = null }
    }

    companion object {
        private const val REPLAY_GAIN_REFERENCE_LUFS = -18f // ReplayGain 2.0 tag reference level
        private const val MIN_GAIN_DB = -30f
        private const val ROUTE_RESTART_DEBOUNCE_MS = 350L
        // Prepare/seek the incoming Deck before the energy-drop-aligned fade point.
        private const val MIX_PREP_LEAD_MS = 4_000L
        private const val MIX_PREP_RETRY_DELAY_MS = 1_000L
        /** AutoMix 过渡进行到这个比例时，界面与通知改为展示下一首。 */
        private const val MIX_LABEL_FLIP_FRACTION = 0.5f
        /** 节拍锁定的过渡至少允许重叠这么久（即使“过渡时长”设置得更短），对拍的重叠越久越丝滑。 */
        private const val MIX_LOCKED_MIN_OVERLAP_MS = 8_000L
        /** 节拍锁定重叠的上限。 */
        private const val MIX_MAX_OVERLAP_MS = 16_000L
        /** 过渡终点离旧歌结尾至少留这么多，避免 EOS 截断淡出。 */
        /** 新歌开声后这么久内就开唱，视为“开头是人声”。 */
        private const val CHORUS_MIN_ENERGY_RATIO = 0.55f
        private const val VOCAL_OPENING_MS = 1_500L
        private const val DIRECT_CUT_MS = 40L
        private const val MIX_TAIL_GUARD_MS = 400L
        private const val LATE_START_TOLERANCE_MS = 30L
        /** 即使人声唱到最后，也至少保留这么长的重叠。 */
        private const val MIX_MIN_OVERLAP_MS = 8_000L
        /** 为了切到人声，最多跳过新歌这么长的前奏。 */
        private const val MIX_MAX_SKIP_INTRO_MS = 60_000L
        @Volatile private var instance: PlaybackController? = null
        fun get(context: Context): PlaybackController =
            instance ?: synchronized(this) {
                instance ?: PlaybackController(context).also { instance = it }
            }
        fun peek(): PlaybackController? = instance
    }
}

