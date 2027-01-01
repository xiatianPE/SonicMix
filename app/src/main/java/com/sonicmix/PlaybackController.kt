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
class PlaybackController private constructor(context: Context) : PlaybackActions {
    internal val ctx: Context = context.applicationContext
    val playbackViewModel = PlaybackViewModel()
    internal val _playerState = MutableStateFlow(PlayerState())
    val playerState: StateFlow<PlayerState> = _playerState.asStateFlow()
    internal var controlReceiverRegistered = false
    internal var artworkBitmap: Bitmap? = null
    internal var artworkTrackId = Long.MIN_VALUE
    internal var artworkJob: Job? = null
    internal lateinit var mediaSessionManager: PlaybackMediaSessionManager
    // 通知栏按钮 → 同一套播放逻辑
    internal val controlReceiver = object : android.content.BroadcastReceiver() {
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
    internal val queueManager = PlaybackQueueManager()
    internal var isPlaylistQueue = false
    /** Stable playlist source order; queueOrder is the active playback permutation. */
    internal val playlistQueueSource = mutableListOf<Int>()
    /** 手动指定“下一首播放”的曲目，队列重排后仍排在当前曲目后面。 */
    internal val pinnedNext = mutableListOf<Int>()
    val bpmById = mutableStateMapOf<Long, Int>()
    val bpmAnalyzing = mutableStateMapOf<Long, Boolean>()
    @set:kotlin.jvm.JvmName("setPlaybackModeState")
    var playbackMode by mutableStateOf(PlaybackMode.SEQUENTIAL)
        internal set
    internal val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val beatAnalysisById = HashMap<Long, TrackBeatAnalysis>()
    internal var bpmAnalysisDone = 0
    internal var bpmAnalysisTotal = 0
    internal var bpmAnalysisFound = 0
    internal var bpmAnalysisRunning = false
    internal var smartQueueGeneration = 0
    internal var smartQueueDebounceJob: Job? = null
    internal var tracksSnapshot: List<Track> = emptyList()
    internal var queueSnapshot: List<Int> = emptyList()
    internal var queueTracksSnapshot: List<Track> = emptyList()
    internal var bpmByIdSnapshot: Map<Long, Int> = emptyMap()
    internal var bpmAnalyzingSnapshot: Map<Long, Boolean> = emptyMap()
    internal var audioManager: AudioManager? = null
    internal var noisyReceiverRegistered = false
    internal lateinit var audioFocusManager: AudioFocusManager
    internal var lastUnderrunPoll = 0L
    internal var lastNewEngineDiagnosticsAt = 0L
    internal var lastOutputHealthCheckAt = 0L
    internal var outputHealthCheckInFlight = false
    internal var lastOutputXRunCount = -1
    internal var lastMediaSyncAt = 0L
    internal val lastUnderrunFrames = LongArray(2)
    internal val noisyReceiver = object : android.content.BroadcastReceiver() {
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
    internal val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.any { it.isSink }) restartOutputAfterRouteChange()
        }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.isSink }) restartOutputAfterRouteChange()
        }
    }
    internal val bpmPrefs by lazy { ctx.getSharedPreferences("sonicmix_bpm_cache", Context.MODE_PRIVATE) }
    internal val sessionStore by lazy { SessionStore(ctx) }
    internal val sessionRestorer by lazy {
        SessionRestorer(
            store = sessionStore,
            tracks = { tracks.toList() },
            queueOrder = queueOrder,
            playlistQueueSource = playlistQueueSource,
            refreshQueueSnapshots = this::refreshQueueSnapshots,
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
            updatePlaybackPosition = this::updatePlaybackPosition,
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
    internal var scanJob: Job? = null
    internal var refreshJob: Job? = null
    /** 已请求系统重新读取过的文件，避免反复请求。 */
    internal val rescanRequested = mutableSetOf<String>()
    internal val refreshRunnable = Runnable { syncLibrary() }
    internal var archiveJob: Job? = null
    internal val libraryStore by lazy { MusicLibraryStore(ctx) }
    internal val deckTrackIds = arrayOfNulls<Long>(2)
    internal val liveEnergyByDeck = Array(2) { LiveEnergyState() }
    internal val chorusCandidates = ConcurrentHashMap<Long, ChorusCandidate>()
    internal val chorusAnalysisInFlight = HashSet<Long>()
    internal val chorusAnalysisAttempted = HashSet<Long>()
    internal var lastChorusDecisionLogKey = ""
    internal val chorusEnergyRatioByPair = HashMap<String, Float>()
    internal val audioPrefs by lazy { ctx.getSharedPreferences("sonicmix_audio_preferences", Context.MODE_PRIVATE) }
    internal val audioEngine by lazy { PlaybackAudioRouter(ctx, audioPrefs) }
    // Automatic loudness normalization (no user-adjustable settings).
    internal val loudnessStore by lazy { com.sonicmix.library.LoudnessStore(ctx) }
    internal val loudnessById = HashMap<Long, com.sonicmix.library.LoudnessResult>()
    // Quick estimates stay separate so they never suppress or stall the full-scan X/Y queue.
    internal val quickLoudnessById = HashMap<Long, com.sonicmix.library.LoudnessResult>()

    internal val analysisCoordinator by lazy {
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
            hasReplayGainTag = this::hasReplayGainTag,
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
            publishPlayerState = this::publishPlayerState,
        )
    }
    // Progress of the current scan's analysis batch (only tracks that actually need measuring).
    internal var loudnessTotal = 0
    internal var loudnessDone = 0
    var currentIndex by mutableIntStateOf(-1)
        internal set
    var isPlaying by mutableStateOf(false)
        internal set
    var isMixing by mutableStateOf(false)
        internal set
    var status by mutableStateOf("正在整理本地音乐…")
        internal set
    var positionMs by mutableLongStateOf(0L)
        internal set
    var deckBPositionMs by mutableLongStateOf(0L)
        internal set
    internal var positionBaseMs by mutableLongStateOf(0L)
    internal var positionAnchorFrames by mutableLongStateOf(0L)
    internal var mixTargetAnchorFrames by mutableLongStateOf(0L)
    @set:kotlin.jvm.JvmName("setTransitionSecondsState")
    var transitionSeconds by mutableIntStateOf(4)
        internal set
    internal var manualOverrideForTrack = false
    internal var engineStarted = false
    internal var playRequestId = 0
    internal var pendingPlayRequest: PendingPlayRequest? = null
    internal var pendingResumePlayback = false
    internal var resumeRequestId = 0
    internal var outputRetryInFlight = false
    internal var seekRequestId = 0
    var activeDeck = 0
        internal set
    internal var mixTargetDeck = 1
    internal var mixStartPosition = 0L
    internal var mixTargetBaseMs = 0L
    internal var mixTempoSpeed = 1f
    internal var mixPreparing = false
    internal var mixPreparationGeneration = 0
    internal var mixPreparationJob: Job? = null
    /** Retry a transient incoming-deck preparation failure without disabling AutoMix for the whole track. */
    internal var mixRetryAfterElapsedMs = 0L
    /** 当前曲目的人声结束时间（来自歌词）；null = 未知。 */
    /** 每首歌的头尾信息（有声范围、人声位置）；当前曲和下一首都会提前分析。只在主线程访问。 */
    internal val edgesByKey = HashMap<String, TrackEdges>()
    internal val edgeJobs = HashSet<String>()
    /** AutoMix 过渡过半后，界面/通知改为展示即将接棒的下一首；-1 表示仍展示当前曲目。仅影响“展示”，不影响播放。 */
    internal var mixLabelIndex = -1
    internal fun shownIndex(): Int =
        if (isMixing && mixLabelIndex in tracks.indices) mixLabelIndex else currentIndex
    internal var mixDurationMs = 4_000L
    internal var mixStartPositionBase = 0L
    internal var lastClock = 0L
    internal var mixCompleted = false
    internal var gaplessPreparedNextId = Long.MIN_VALUE
    internal var gaplessPreparingNextId = Long.MIN_VALUE
    internal var gaplessPreparationJob: Job? = null
    var autoMixEnabled by mutableStateOf(true)
    internal lateinit var deckA: MediaCodecDeck
    internal lateinit var deckB: MediaCodecDeck
    internal val handler = Handler(Looper.getMainLooper())
    internal val mediaObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = refreshLibrary()
    }
    internal val appLogInit = AppLog.init(context.applicationContext)
    internal var routeRestartInFlight = false
    internal var routeRestartPending = false
    internal var outputDeckRebuildPending = false
    internal var outputDeckRebuildInFlight = false
    internal val routeRestartRunnable = Runnable { performOutputRestartAfterRouteChange() }
    internal val tick = object : Runnable {
        override fun run() = runTick(this)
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
            onTogglePlayback = this::togglePlayback,
            onNext = ::nextAction,
            onPrevious = ::previousAction,
            onSeek = this::seekToPosition,
            playbackMode = { playbackMode },
            onCycleMode = { setPlaybackMode(com.sonicmix.ui.nextPlaybackMode(playbackMode)) }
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


    /** Called by the developer screen after [AudioTuning.update]. */
    fun onAudioTuningChanged() = onAudioTuningChangedImpl()

    internal fun deck(index: Int) = if (index == 0) deckA else deckB

    /**
     * Force the output sample rate / bit depth (rate 0 = default 48 kHz; format 0=float,
     * 1=16-bit, 2=24-bit, 3=32-bit). The engine tries the exact request first, then a
     * system-converted one, then falls back to the default. The current track is restarted
     * at the same position so the decoder's resampler matches the new output rate.
     */
    fun outputEngineStatus(): String = audioEngine.outputStatusDescription()

    suspend fun setOutputDeviceId(deviceId: Int): Boolean = setOutputDeviceIdImpl(deviceId)

    fun isNewEngineActive(): Boolean = audioEngine.isNewEngineActive

    fun setOutputConfig(rate: Int, format: Int, exclusive: Boolean) = setOutputConfigImpl(rate, format, exclusive)

    override fun analyzeBpm() = analyzeBpmImpl()

    override fun archiveMusic(destinationTreeUri: String) = archiveMusicImpl(destinationTreeUri)

    override fun refreshLibrary() = refreshLibraryImpl()

    override fun scanMusic() = scanMusicImpl()

    /** Route gain in dB currently applied after normalization (global gain is added separately). */
    @Volatile internal var downstreamGainDb = 0f

    /** One-line status for the developer screen: what normalization is doing to the current track. */
    fun describeNormalization(): String = describeNormalizationImpl()

    internal val chorusToChorusEnabled: Boolean
        get() = audioPrefs.getBoolean("chorus_to_chorus_enabled", false)

    fun saveSession() {
        sessionRestorer.saveSession()
    }

    override fun selectTrack(index: Int) = selectTrackImpl(index)

    override fun playPlaylist(indices: List<Int>) = playPlaylistImpl(indices)

    override fun setPlaybackMode(mode: PlaybackMode) = setPlaybackModeImpl(mode)

    /** 点播队列中的某一首：不重建队列，只移动当前位置。 */
    override fun playQueueItem(index: Int) = playQueueItemImpl(index)

    /** 拖动排序：位置均为 queueOrder 内的下标，只允许调整“当前曲目之后”的待播部分。 */
    override fun moveQueueItem(fromPosition: Int, toPosition: Int) = moveQueueItemImpl(fromPosition, toPosition)

    /** 清除当前曲目之后的所有待播歌曲；已播放的和正在播放的保留。 */
    override fun clearUpcomingQueue() = clearUpcomingQueueImpl()

    override fun playNext(trackId: Long) = enqueue(trackId, next = true)

    override fun addToQueue(trackId: Long) = enqueue(trackId, next = false)

    override fun removeTrack(trackId: Long) = removeTrackImpl(trackId)

    override fun retryAudioOutput() = retryAudioOutputImpl()

    internal var chainTargetId = Long.MIN_VALUE
    internal var chainEndWaitSince = 0L

    internal fun edgesOf(track: Track): TrackEdges? = edgesByKey[edgeKey(track)]

    /** 普通模式：不变速，只有两首歌速度几乎一致时才做节拍锁定的重叠。 */
    internal fun buildStandardTransitionPlan(current: Track, next: Track): AutoMixPlan =
        buildTransitionPlan(current, next, allowTempoShift = false)

    /** 智能 DJ 模式：两首歌速度在 ±6% 内时，新歌轻微变速去贴合旧歌的拍点。 */
    internal fun buildAutoMixPlan(current: Track, next: Track): AutoMixPlan =
        buildTransitionPlan(current, next, allowTempoShift = true)

    /** 从接缝前几秒开始播放，用来试听歌单过渡。 */
    fun previewTransition(indices: List<Int>) = previewTransitionImpl(indices)

    /** 过渡编辑器用：一小节多长；没有可靠节拍分析时返回 null。 */
    fun barMsOf(trackId: Long, late: Boolean): Double? = barMsOfImpl(trackId, late)

    /** 吸附到最近的小节线，算法与 customPlan 一致。 */
    fun snapToBar(trackId: Long, ms: Long, late: Boolean): Long = snapToBarImpl(trackId, ms, late)

    // ───────── 过渡后的变速回正 ─────────
    internal var tempoGlideActive = false
    internal var tempoGlideDeck = 0
    internal var tempoGlideTrackId = Long.MIN_VALUE
    internal var tempoGlideSeekId = 0
    internal var tempoGlideFrom = 1f
    internal var tempoGlideTo = 1f
    internal var tempoGlidePreMix = false
    internal var tempoGlideDurationMs = 1L
    internal var tempoGlideElapsedMs = 0L
    internal var tempoGlideLastTick = 0L
    internal var tempoGlideDriftMs = 0.0

    override fun togglePlayback() = togglePlaybackImpl()

    override fun seekToPosition(targetMs: Long) = seekToPositionImpl(targetMs)

    override fun nextAction() {
        nextTrackIndex()?.let { next ->
            Log.i("SonicMixTrack", "manual-next -> playIndex($next)")
            playIndex(next, "manual-next")
        }
    }

    override fun previousAction() {
        if (currentIndex !in tracks.indices) return
        if (positionMs > 3_000L) seekToPosition(0L) else previousTrackIndex()?.let(this::playIndex)
    }

    fun hasNext(): Boolean = tracks.size > 1 && nextTrackIndex() != null

    override fun setAutoMix(enabled: Boolean) {
        autoMixEnabled = enabled
        saveSession()
        status = if (enabled) "AutoMix 已开启 · 将在人声结束后或曲目末尾自动衔接"
                 else "AutoMix 已关闭"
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
    fun release() = releaseImpl()

    companion object {
        // Prepare/seek the incoming Deck before the energy-drop-aligned fade point.
        /** AutoMix 过渡进行到这个比例时，界面与通知改为展示下一首。 */
        /** 节拍锁定的过渡至少允许重叠这么久（即使“过渡时长”设置得更短），对拍的重叠越久越丝滑。 */
        /** 节拍锁定重叠的上限。 */
        /** 过渡终点离旧歌结尾至少留这么多，避免 EOS 截断淡出。 */
        /** 新歌开声后这么久内就开唱，视为“开头是人声”。 */
        /** 即使人声唱到最后，也至少保留这么长的重叠。 */
        /** 为了切到人声，最多跳过新歌这么长的前奏。 */
        @Volatile internal var instance: PlaybackController? = null
        fun get(context: Context): PlaybackController =
            instance ?: synchronized(this) {
                instance ?: PlaybackController(context).also { instance = it }
            }
        fun peek(): PlaybackController? = instance
    }
}
