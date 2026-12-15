package com.sonicmix

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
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
import com.sonicmix.library.MusicLibraryStore
import com.sonicmix.library.Track
import com.sonicmix.library.TrackBeatAnalysis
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
import kotlinx.coroutines.withTimeoutOrNull
import java.util.ArrayDeque
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.roundToInt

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

private data class AutoMixPlan(
    val startPositionMs: Long,
    val durationMs: Long,
    val targetStartMs: Long,
    val tempoSpeed: Float,
    val beatCount: Int,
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
    val bpmById = mutableStateMapOf<Long, Int>()
    val bpmAnalyzing = mutableStateMapOf<Long, Boolean>()
    @set:kotlin.jvm.JvmName("setPlaybackModeState")
    var playbackMode by mutableStateOf(PlaybackMode.SEQUENTIAL)
        private set
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val pendingBpmTracks = ArrayDeque<Track>()
    private val beatAnalysisById = HashMap<Long, TrackBeatAnalysis>()
    private var bpmWorkers = 0
    private var bpmGeneration = 0
    private var bpmAnalysisDone = 0
    private var bpmAnalysisTotal = 0
    private var bpmAnalysisFound = 0
    private var bpmAnalysisRunning = false
    private var smartQueueGeneration = 0
    private var smartQueueDebounceJob: Job? = null
    private val bpmWorkerJobs = mutableSetOf<Job>()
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
    private var lastSessionSaveAt = 0L
    private var scanJob: Job? = null
    private val libraryStore by lazy { MusicLibraryStore(ctx) }
    private val deckTrackIds = arrayOfNulls<Long>(2)
    private val audioPrefs by lazy { ctx.getSharedPreferences("sonicmix_audio_preferences", Context.MODE_PRIVATE) }
    private val audioEngine by lazy { PlaybackAudioRouter(ctx, audioPrefs) }
    // Automatic loudness normalization (no user-adjustable settings).
    private val loudnessStore by lazy { com.sonicmix.library.LoudnessStore(ctx) }
    private val loudnessById = HashMap<Long, com.sonicmix.library.LoudnessResult>()
    // Quick estimates stay separate so they never suppress or stall the full-scan X/Y queue.
    private val quickLoudnessById = HashMap<Long, com.sonicmix.library.LoudnessResult>()
    private val pendingLoudnessTracks = ArrayDeque<Track>()
    private val loudnessInFlight = HashSet<Long>()
    private val loudnessJobs = mutableSetOf<Job>()
    private val quickLoudnessJobs = HashMap<Long, Job>()
    private var loudnessWorkers = 0
    private var loudnessGeneration = 0
    // Progress of the current scan's analysis batch (only tracks that actually need measuring).
    private val loudnessBatch = HashSet<Long>()
    private var loudnessTotal = 0
    private var loudnessDone = 0
    private var loudnessCacheHits = 0
    private var loudnessSuccesses = 0
    private var loudnessAnalyzedSuccesses = 0
    private var loudnessFailures = 0
    private var loudnessDecodeMsTotal = 0L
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
    /** AutoMix 过渡过半后，界面/通知改为展示即将接棒的下一首；-1 表示仍展示当前曲目。仅影响“展示”，不影响播放。 */
    private var mixLabelIndex = -1
    private fun shownIndex(): Int =
        if (isMixing && mixLabelIndex in tracks.indices) mixLabelIndex else currentIndex
    private var mixDurationMs = 4_000L
    private var mixStartPositionBase = 0L
    private var lastClock = 0L
    private var mixCompleted = false
    var autoMixEnabled by mutableStateOf(true)
    private lateinit var deckA: MediaCodecDeck
    private lateinit var deckB: MediaCodecDeck
    private val handler = Handler(Looper.getMainLooper())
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
                updatePlaybackPosition()
                lastClock = now
                if (now - lastSessionSaveAt >= SESSION_SAVE_INTERVAL_MS) {
                    saveSession()
                    lastSessionSaveAt = now
                }
                val current = tracks[currentIndex]
                val remaining = current.durationMs - positionMs
                if (isMixing) {
                    val outputRate = audioEngine.outputSampleRate().coerceAtLeast(1)
                    val elapsedMixFrames = (audioEngine.outputFrames() - mixTargetAnchorFrames).coerceAtLeast(0L)
                    val fraction = (elapsedMixFrames.toDouble() * 1_000.0 /
                        (outputRate.toDouble() * mixDurationMs.coerceAtLeast(1L))).toFloat().coerceIn(0f, 1f)
                    // Native DSP evaluates the equal-power curve per output sample.
                    // Only the decoder's WSOLA ratio is updated here, with a smoothstep ramp.
                    val queuedLeadMs = if (audioEngine.outputFrames() >= mixTargetAnchorFrames) {
                        audioEngine.bufferedFrames(mixTargetDeck).coerceAtLeast(0).toDouble() *
                            1_000.0 / outputRate
                    } else 0.0
                    val elapsedMixMs = elapsedMixFrames.toDouble() * 1_000.0 / outputRate
                    val stretchProgress = ((elapsedMixMs + queuedLeadMs) /
                        mixDurationMs.coerceAtLeast(1L)).toFloat().coerceIn(0f, 1f)
                    val eased = stretchProgress * stretchProgress * (3f - 2f * stretchProgress)
                    deck(mixTargetDeck).setTimeStretchRatio(
                        (mixTempoSpeed + (1f - mixTempoSpeed) * eased).coerceIn(0.94f, 1.06f)
                    )
                    crossfadeValue = fraction
                    if (fraction >= 1f || remaining <= 0L) finishMix()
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
                } else if (autoMixEnabled && !manualOverrideForTrack && tracks.size > 1) {
                    val nextIndex = nextTrackIndex()
                    val nextTrack = nextIndex?.let { tracks.getOrNull(it) }
                    val plan = nextTrack?.let {
                        if (playbackMode == PlaybackMode.SMART_DJ) buildAutoMixPlan(current, it)
                        else buildStandardTransitionPlan(current, it)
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
        deckA = MediaCodecDeck(ctx, 0, pcmOutput = routedPcmOutput) { error ->
            if (error != null) handler.post { status = "解码错误：$error" }
        }
        deckB = MediaCodecDeck(ctx, 1, pcmOutput = routedPcmOutput) { error ->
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
        handler.post(tick)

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
            refreshBpmSnapshots()
            if (cachedTracks.isNotEmpty()) {
                scheduleBpmAnalysis(cachedTracks)
                scheduleLoudnessAnalysis(cachedTracks)
                restoreSessionAfterScan()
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
        if (routeRestartInFlight || outputDeckRebuildInFlight) return@withContext false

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
                ensureQuickLoudness(heldTrack)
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
        scheduleBpmAnalysis(snapshot, forceReanalyze = true)
    }

    override fun scanMusic() {
        scanJob?.cancel()
        status = "正在扫描曲库…"
        scanJob = activityScope.launch {
            val scanStartedAt = SystemClock.elapsedRealtime()
            try {
                val found = withContext(Dispatchers.IO) { MusicScanner.scan(ctx) }
                currentCoroutineContext().ensureActive()
                val scanDurationMs = (SystemClock.elapsedRealtime() - scanStartedAt).coerceAtLeast(0L)
                ctx.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE).edit()
                    .putLong("last_scan_at", System.currentTimeMillis())
                    .putLong("last_scan_duration_ms", scanDurationMs)
                    .putInt("last_scan_count", found.size)
                    .apply()
                // Persist only a completed, current scan. A failed scan never replaces the last good snapshot.
                withContext(Dispatchers.IO) {
                    runCatching { libraryStore.replace(found) }
                        .onFailure { Log.e("SonicMixLibrary", "Unable to persist library snapshot", it) }
                }
                currentCoroutineContext().ensureActive()

                // Publish one complete scan result only after the latest scan succeeds.
                tracks.clear()
                tracks.addAll(found)
                tracksSnapshot = found.toList()
                queueOrder.clear()
                queueOrder.addAll(found.indices)
                playlistQueueSource.clear()
                refreshQueueSnapshots()
                bpmById.clear()
                bpmAnalyzing.clear()
                beatAnalysisById.clear()
                refreshBpmSnapshots()
                scheduleBpmAnalysis(found)
                scheduleLoudnessAnalysis(found)
                restoreSessionAfterScan()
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
                status = "扫描失败：${error.message ?: error.javaClass.simpleName}"
            } finally {
                if (scanJob === currentCoroutineContext()[Job]) scanJob = null
            }
        }
    }

    private fun beatCacheKey(track: Track) = "beat2:${track.filePath}:${track.modifiedTimeSec}"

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
            value.introSilenceMs
        ).joinToString(",")

    private fun decodeBeatAnalysis(value: String?): TrackBeatAnalysis? {
        return runCatching {
            val fields = value?.split(",") ?: return@runCatching null
            if (fields.size != 11) return@runCatching null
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
            val hasBeatGrid = bpm in 60.0..180.0 && period > 0.0 && latePeriod > 0.0
            val energyOnly = bpm == 0.0 && period == 0.0
            if ((!hasBeatGrid && !energyOnly) || firstBeat < 0.0 || !firstBeat.isFinite()) return@runCatching null
            TrackBeatAnalysis(
                bpm, period, firstBeat, outro, energyDrop, confidence.coerceIn(0f, 1f),
                latePeriod, lateAnchor, lateIndex, barOffset, introSilence
            )
        }.getOrNull()
    }

    private fun scheduleBpmAnalysis(items: List<Track>, forceReanalyze: Boolean = false) {
        bpmGeneration++
        smartQueueGeneration++
        smartQueueDebounceJob?.cancel()
        smartQueueDebounceJob = null
        bpmWorkerJobs.toList().forEach { it.cancel() }
        bpmWorkerJobs.clear()
        // Workers from the previous generation must not consume slots in this batch.
        bpmWorkers = 0
        pendingBpmTracks.clear()
        beatAnalysisById.clear()
        bpmById.clear()
        bpmAnalyzing.clear()
        bpmAnalysisDone = 0
        bpmAnalysisTotal = items.size
        bpmAnalysisFound = 0
        bpmAnalysisRunning = items.isNotEmpty()
        items.forEach { track ->
            val cachedAnalysis = if (forceReanalyze) null
                else decodeBeatAnalysis(bpmPrefs.getString(beatCacheKey(track), null))
            if (cachedAnalysis != null) {
                beatAnalysisById[track.id] = cachedAnalysis
                if (cachedAnalysis.bpm in 60.0..180.0 && cachedAnalysis.confidence >= 0.10f) {
                    bpmById[track.id] = cachedAnalysis.bpm.roundToInt()
                    bpmAnalysisFound++
                }
                bpmAnalyzing[track.id] = false
                bpmAnalysisDone++
            } else {
                bpmAnalyzing[track.id] = true
                pendingBpmTracks.addLast(track)
            }
        }
        refreshBpmSnapshots()
        pumpBpmWorkers()
        if (pendingBpmTracks.isEmpty() && bpmWorkers == 0) bpmAnalysisRunning = false
        publishPlayerState()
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
        applyDeckNormalization(deckIndex, track)
    }

    private fun scheduleLoudnessAnalysis(items: List<Track>) {
        loudnessGeneration++
        loudnessJobs.toList().forEach { it.cancel() }
        loudnessJobs.clear()
        quickLoudnessJobs.values.toList().forEach { it.cancel() }
        quickLoudnessJobs.clear()
        pendingLoudnessTracks.clear()
        loudnessInFlight.clear()
        loudnessById.clear()
        quickLoudnessById.clear()
        loudnessBatch.clear()
        loudnessDone = 0
        loudnessCacheHits = 0
        loudnessSuccesses = 0
        loudnessAnalyzedSuccesses = 0
        loudnessFailures = 0
        loudnessDecodeMsTotal = 0L
        items.forEach { track ->
            val cached = loudnessStore.get(track)
            when {
                cached != null -> {
                    loudnessById[track.id] = cached
                    loudnessCacheHits++
                    loudnessSuccesses++
                    val cachedNorm = normalization(track)
                    val cacheLine = "path=${track.filePath} sampleRate=${cached.sampleRate} channels=${cached.channels} pcmEncoding=${cached.pcmEncoding} lufs=${cached.integratedLufs} peak=${cached.samplePeak} appliedGain=${cachedNorm?.gain ?: 1f} limiterMaxCompressionDb=${cachedNorm?.peakOverDb ?: 0f} decodeMs=${cached.decodeMs} computeMs=0 totalMs=0 cacheHit=true status=ok"
                    Log.i("LoudnessPerf", cacheLine)
                    AppLog.i("LoudnessPerf", cacheLine)
                }
                hasReplayGainTag(track) -> {
                    loudnessSuccesses++
                    val n = normalization(track)
                    val line = "path=${track.filePath} sampleRate=0 channels=0 pcmEncoding=tag lufs=null peak=${track.replayGainTrackPeak ?: track.replayGainAlbumPeak ?: track.soundCheckPeak ?: "null"} appliedGain=${n?.gain ?: 1f} limiterMaxCompressionDb=${n?.peakOverDb ?: 0f} decodeMs=0 totalMs=0 source=tag status=ok"
                    Log.i("LoudnessPerf", line)
                    AppLog.i("LoudnessPerf", line)
                }
                else -> { pendingLoudnessTracks.addLast(track); loudnessBatch.add(track.id) }
            }
        }
        loudnessTotal = loudnessBatch.size
        if (loudnessBatch.isEmpty()) logLoudnessScanSummary(items.size)
        pumpLoudnessWorkers()
    }

    private fun logLoudnessScanSummary(total: Int) {
        val hitRate = if (total == 0) 0.0 else loudnessCacheHits * 100.0 / total
        val averageDecodeMs = if (loudnessAnalyzedSuccesses == 0) 0.0 else loudnessDecodeMsTotal.toDouble() / loudnessAnalyzedSuccesses
        Log.i("LoudnessPerf", "scanSummary total=" + total + " success=" + loudnessSuccesses + " fail=" + loudnessFailures + " cacheHits=" + loudnessCacheHits + " cacheHitRate=" + String.format(java.util.Locale.US, "%.1f", hitRate) + "% averageDecodeMs=" + String.format(java.util.Locale.US, "%.1f", averageDecodeMs))
    }

    /**
     * Fast prefix estimate for the active/upcoming deck. Full scan measurement and
     * successful cache entries always win; this estimate is only a temporary fallback.
     */
    private fun ensureQuickLoudness(track: Track) {
        if (hasReplayGainTag(track) || loudnessById.containsKey(track.id) ||
            quickLoudnessById.containsKey(track.id) || quickLoudnessJobs.containsKey(track.id)) return
        val cached = loudnessStore.get(track)
        if (cached != null) {
            loudnessById[track.id] = cached
            return
        }
        val generation = loudnessGeneration
        val job = activityScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    withTimeoutOrNull(2_500L) {
                        com.sonicmix.library.LoudnessAnalyzer.analyze(
                            ctx, track.uri, track.filePath, track.durationMs,
                            prefixDurationMs = 12_000L,
                            minimumActiveSeconds = 2.0
                        )
                    }
                }
                if (generation == loudnessGeneration && result != null &&
                    result.integratedLufs in -65f..6f &&
                    result.samplePeak.isFinite() && result.samplePeak > 0f &&
                    !loudnessById.containsKey(track.id)) {
                    // Keep quick results separate: the full-scan queue must still process this track.
                    quickLoudnessById[track.id] = result
                    deckTrackIds.forEachIndexed { deckIndex, id ->
                        if (id == track.id) applyDeckNormalization(deckIndex, track)
                    }
                    AppLog.i(
                        "LoudnessPerf",
                        "path=${track.filePath} source=quick-prefix prefixMs=12000 lufs=${result.integratedLufs} peak=${result.samplePeak} status=accepted"
                    )
                } else if (result == null) {
                    AppLog.i("LoudnessPerf", "path=${track.filePath} source=quick-prefix status=insufficient-or-timeout; retryable")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.w("LoudnessPerf", "path=${track.filePath} source=quick-prefix status=failed: ${error.message}")
            } finally {
                if (quickLoudnessJobs[track.id] === currentCoroutineContext()[Job]) {
                    quickLoudnessJobs.remove(track.id)
                }
            }
        }
        quickLoudnessJobs[track.id] = job
    }

    private fun pumpLoudnessWorkers() {
        while (loudnessWorkers < 2 && pendingLoudnessTracks.isNotEmpty()) {
            val track = pendingLoudnessTracks.removeFirst()
            if (loudnessById.containsKey(track.id) || !loudnessInFlight.add(track.id)) continue
            launchLoudnessWorker(track, counted = true)
        }
    }

    private fun launchLoudnessWorker(track: Track, counted: Boolean) {
        val generation = loudnessGeneration
        if (counted) loudnessWorkers++
        val worker = activityScope.launch {
            try {
                val result = try {
                    withContext(Dispatchers.IO) {
                        withTimeoutOrNull(90000L) {
                            com.sonicmix.library.LoudnessAnalyzer.analyze(ctx, track.uri, track.filePath, track.durationMs)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w("LoudnessPerf", "analysis failed path=" + track.filePath, error)
                    null
                }
                if (generation == loudnessGeneration) {
                    if (result != null) {
                        loudnessStore.put(track, result)
                        loudnessById[track.id] = result
                        quickLoudnessById.remove(track.id)
                        loudnessSuccesses++
                        loudnessAnalyzedSuccesses++
                        loudnessDecodeMsTotal += result.decodeMs
                        // If this track is on a deck right now, move its gain to the measured value.
                        deckTrackIds.forEachIndexed { deckIndex, id ->
                            if (id == track.id) applyDeckNormalization(deckIndex, track)
                        }
                    } else {
                        // Failures are not persisted; later scans and playback may retry.
                        loudnessFailures++
                    }
                    if (loudnessBatch.remove(track.id)) {
                        loudnessDone++
                        if (loudnessDone >= loudnessTotal) logLoudnessScanSummary(tracksSnapshot.size)
                        publishPlayerState()
                    }
                }
            } finally {
                if (generation == loudnessGeneration) loudnessInFlight.remove(track.id)
                if (counted) loudnessWorkers = (loudnessWorkers - 1).coerceAtLeast(0)
                loudnessJobs.remove(currentCoroutineContext()[Job])
                if (counted) pumpLoudnessWorkers()
            }
        }
        loudnessJobs.add(worker)
    }

    /** Starts at most two BPM decoders; queued tracks do not each create a waiting coroutine. */
    private fun pumpBpmWorkers() {
        while (bpmWorkers < 2 && pendingBpmTracks.isNotEmpty()) {
            val track = pendingBpmTracks.removeFirst()
            val generation = bpmGeneration
            bpmWorkers++
            val worker = activityScope.launch {
                try {
                    val analysis = try {
                        withContext(Dispatchers.IO) {
                            com.sonicmix.library.BpmAnalyzer.analyzeDetailed(ctx, track.uri, track.durationMs)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w("SonicMixBpm", "Beat analysis failed for ${track.title}", error)
                        null
                    }
                    if (generation == bpmGeneration) {
                        bpmAnalyzing[track.id] = false
                        bpmAnalysisDone = (bpmAnalysisDone + 1).coerceAtMost(bpmAnalysisTotal)
                        if (analysis != null) {
                            beatAnalysisById[track.id] = analysis
                            if (analysis.bpm in 60.0..180.0 && analysis.confidence >= 0.10f) {
                                bpmById[track.id] = analysis.bpm.roundToInt()
                                bpmAnalysisFound++
                            } else {
                                bpmById.remove(track.id)
                            }
                            bpmPrefs.edit()
                                .putInt("bpm2:${track.filePath}:${track.modifiedTimeSec}", analysis.bpm.roundToInt())
                                .putString(beatCacheKey(track), encodeBeatAnalysis(analysis))
                                .apply()
                        } else {
                            bpmById.remove(track.id)
                        }
                        refreshBpmSnapshots()
                        if (playbackMode == PlaybackMode.SMART_DJ && currentIndex in tracks.indices && !isMixing) {
                            rebuildSmartQueue(currentIndex, debounceMs = 800L)
                        }
                        publishPlayerState()
                    }
                } finally {
                    bpmWorkerJobs.remove(currentCoroutineContext()[Job])
                    if (generation == bpmGeneration) {
                        bpmWorkers = (bpmWorkers - 1).coerceAtLeast(0)
                        if (pendingBpmTracks.isEmpty() && bpmWorkers == 0) {
                            bpmAnalysisRunning = false
                        }
                        publishPlayerState()
                        pumpBpmWorkers()
                    }
                }
            }
            bpmWorkerJobs.add(worker)
        }
    }

    private fun refreshQueueSnapshots() {
        queueSnapshot = queueOrder.toList()
        queueTracksSnapshot = queueSnapshot.mapNotNull { tracksSnapshot.getOrNull(it) }
    }

    private fun restoreSessionAfterScan() {
        val session = sessionStore.load() ?: return
        playbackMode = runCatching { PlaybackMode.valueOf(session.playbackMode) }.getOrDefault(PlaybackMode.SEQUENTIAL)
        autoMixEnabled = session.autoMixEnabled
        transitionSeconds = session.transitionSeconds.coerceIn(2, 16).let { value -> (value / 2) * 2 }

        val indexById = tracks.indices.associateBy { tracks[it].id }
        isPlaylistQueue = session.isPlaylistQueue
        val restoredQueue = session.queueOrder.mapNotNull(indexById::get).distinct()
        val restoredIndex = indexById[session.currentTrackId]
        val baseQueue = if (isPlaylistQueue) restoredQueue else {
            (restoredQueue + tracks.indices.filterNot { it in restoredQueue }).distinct()
        }
        val normalizedQueue = if (restoredIndex != null && restoredIndex !in baseQueue) {
            listOf(restoredIndex) + baseQueue
        } else baseQueue
        queueOrder.clear()
        queueOrder.addAll(if (normalizedQueue.isEmpty()) tracks.indices.toList() else normalizedQueue)
        playlistQueueSource.clear()
        if (isPlaylistQueue) playlistQueueSource.addAll(queueOrder)
        refreshQueueSnapshots()
        if (restoredIndex != null) {
            restorePaused(restoredIndex, session.positionMs)
        } else {
            currentIndex = -1
            positionMs = 0L
            positionBaseMs = 0L
        }
    }

    /** Restore a saved position while keeping the output paused throughout decoder startup. */
    private fun restorePaused(index: Int, positionMs: Long) {
        if (index !in tracks.indices) return
        val durationMs = tracks[index].durationMs.coerceAtLeast(0L)
        val requestedPositionMs = positionMs.coerceIn(0L, durationMs)
        val safePositionMs = if (
            requestedPositionMs < 3_000L ||
            durationMs - requestedPositionMs < 2_000L
        ) 0L else requestedPositionMs
        playIndex(
            index,
            "session-restore",
            startPaused = true,
            persistTrackChange = false,
            startPositionMs = safePositionMs
        )
    }

    fun saveSession() {
        if (isPlaying && currentIndex in tracks.indices) updatePlaybackPosition()
        val currentTrackId = tracks.getOrNull(currentIndex)?.id ?: -1L
        sessionStore.save(
            SessionStore.Session(
                currentTrackId = currentTrackId,
                positionMs = positionMs.coerceAtLeast(0L),
                queueOrder = queueOrder.mapNotNull { tracks.getOrNull(it)?.id },
                playbackMode = playbackMode.name,
                isPlaylistQueue = isPlaylistQueue,
                autoMixEnabled = autoMixEnabled,
                transitionSeconds = transitionSeconds
            )
        )
    }

    private fun refreshBpmSnapshots() {
        bpmByIdSnapshot = bpmById.toMap()
        bpmAnalyzingSnapshot = bpmAnalyzing.toMap()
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
        if (routeRestartInFlight || outputDeckRebuildInFlight) {
            pendingPlayRequest = PendingPlayRequest(
                index, source, startPaused, persistTrackChange, startPositionMs, ++playRequestId
            )
            status = "正在切换音频设备…"
            publishPlayerState()
            return
        }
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
            ensureQuickLoudness(track)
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

    private fun loadUpcoming() {
        if (tracks.size < 2) return
        val next = nextTrackIndex() ?: return
        val nextTrack = tracks[next]
        val targetDeck = 1 - activeDeck
        val target = deck(targetDeck)
        if (target.currentUri == nextTrack.uri && target.isWorkerRunning) return
        mixTargetDeck = targetDeck
        audioEngine.setDeckGain(mixTargetDeck, 0f)
        ensureQuickLoudness(nextTrack)
        assignDeckTrack(mixTargetDeck, nextTrack)
        target.start(nextTrack.uri)
    }

    private fun buildStandardTransitionPlan(current: Track, next: Track): AutoMixPlan {
        val requestedDurationMs = (transitionSeconds.coerceIn(2, 16) * 1_000L)
            .coerceAtMost(current.durationMs.coerceAtLeast(500L))
            .coerceAtLeast(500L)
        val outgoing = beatAnalysisById[current.id]?.takeIf {
            it.confidence >= 0.20f && it.bpm in 60.0..180.0 && it.beatPeriodMs > 0.0
        }
        val incoming = beatAnalysisById[next.id]?.takeIf {
            it.confidence >= 0.20f && it.bpm in 60.0..180.0 && it.beatPeriodMs > 0.0
        }
        val beatAligned = outgoing != null && incoming != null
        val nominalStart = (current.durationMs - requestedDurationMs).coerceAtLeast(0L)
        val energyStart = beatAnalysisById[current.id]?.energyDropStartMs ?: nominalStart
        val start = if (beatAligned) outgoing!!.nextBarTimeMs(energyStart.toDouble()).toLong() else energyStart
        val duration = requestedDurationMs.coerceAtMost((current.durationMs - start).coerceAtLeast(1L))
        val targetStart = if (beatAligned) {
            incoming!!.nextBarTimeMs(max(incoming!!.introSilenceMs.toDouble(), incoming!!.firstBeatMs)).toLong()
        } else incoming?.introSilenceMs ?: beatAnalysisById[next.id]?.introSilenceMs ?: 0L
        return AutoMixPlan(
            startPositionMs = start.coerceIn(0L, current.durationMs),
            durationMs = duration.coerceAtLeast(1L),
            targetStartMs = targetStart.coerceIn(0L, next.durationMs),
            tempoSpeed = 1f,
            beatCount = if (beatAligned) 4 else 0
        )
    }

    private fun buildAutoMixPlan(current: Track, next: Track): AutoMixPlan {
        val outgoingAnalysis = beatAnalysisById[current.id]
        val incomingAnalysis = beatAnalysisById[next.id]
        val outgoing = outgoingAnalysis?.takeIf {
            it.confidence >= 0.20f && it.bpm in 60.0..180.0 && it.beatPeriodMs > 0.0
        }
        val incoming = incomingAnalysis?.takeIf {
            it.confidence >= 0.20f && it.bpm in 60.0..180.0 && it.beatPeriodMs > 0.0
        }
        val limitMs = transitionSeconds.coerceIn(2, 16) * 1_000L
        val beatAligned = outgoing != null && incoming != null
        val beatCount = if (beatAligned) {
            listOf(16, 8, 4).firstOrNull { count -> outgoing!!.beatPeriodMs * count <= limitMs } ?: 0
        } else 0
        val beatDurationMs = if (beatCount > 0 && outgoing != null) {
            (outgoing.beatPeriodMs * beatCount).toLong()
        } else limitMs
        val detectedDrop = outgoingAnalysis?.energyDropStartMs
        val rawStart = detectedDrop?.toDouble()
            ?: (current.durationMs - beatDurationMs).coerceAtLeast(0L).toDouble()
        // Both tracks need trustworthy grids. Otherwise use the energy point and
        // keep an ordinary equal-power fade without tempo or bass switching.
        val startMs = if (beatAligned) outgoing!!.nextBarTimeMs(rawStart).toLong() else rawStart.toLong()
        val durationMs = beatDurationMs.coerceAtMost(limitMs).coerceAtLeast(500L)

        // Compare normal, half-time and double-time interpretations. Only apply
        // WSOLA when both grids are reliable and the selected ratio is within +/-6%.
        val equivalentIncomingBpm = if (beatAligned) {
            listOf(incoming!!.bpm * 0.5, incoming!!.bpm, incoming!!.bpm * 2.0)
                .filter { it in 60.0..180.0 }
                .minByOrNull { kotlin.math.abs(outgoing!!.bpm - it) }
        } else null
        val rawSpeed = if (beatAligned && equivalentIncomingBpm != null) {
            outgoing!!.bpm / equivalentIncomingBpm
        } else 1.0
        val tempoSpeed = if (rawSpeed in 0.94..1.06) rawSpeed.toFloat() else 1f
        val targetStartMs = if (beatAligned) {
            incoming!!.nextBarTimeMs(max(incoming!!.introSilenceMs.toDouble(), incoming!!.firstBeatMs)).toLong()
        } else {
            incomingAnalysis?.introSilenceMs ?: 0L
        }.coerceIn(0L, next.durationMs)
        return AutoMixPlan(startMs.coerceIn(0L, current.durationMs), durationMs, targetStartMs, tempoSpeed, beatCount)
    }

    private fun beginMix(manual: Boolean) {
        if (!isPlaying || currentIndex !in tracks.indices || isMixing || mixPreparing) return
        val current = tracks.getOrNull(currentIndex) ?: return
        val nextIndex = nextTrackIndex() ?: return
        val next = tracks.getOrNull(nextIndex) ?: return
        mixTargetDeck = 1 - activeDeck
        val targetDeck = mixTargetDeck
        val currentId = current.id
        val plan = if (playbackMode == PlaybackMode.SMART_DJ) {
            buildAutoMixPlan(current, next)
        } else {
            buildStandardTransitionPlan(current, next)
        }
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
                mixTargetBaseMs = actualTargetStartMs
                mixRetryAfterElapsedMs = 0L
                mixDurationMs = plan.durationMs.coerceAtMost((current.durationMs - mixStartPosition).coerceAtLeast(1L)).coerceAtLeast(1L)
                Log.i(
                    "SonicMixMix",
                    "prepared track=${current.title} positionMs=$positionMs scheduledStartMs=${plan.startPositionMs} " +
                        "fadeStartMs=$mixStartPosition durationMs=$mixDurationMs energyDropMs=${beatAnalysisById[current.id]?.energyDropStartMs}"
                )
                mixTempoSpeed = plan.tempoSpeed
                val outputRate = audioEngine.outputSampleRate().coerceAtLeast(1)
                val framesUntilFade = ((mixStartPosition - outgoingTimelinePosition).coerceAtLeast(0L) * outputRate / 1_000L)
                val scheduledStartFrame = audioEngine.outputFrames() + framesUntilFade
                mixTargetAnchorFrames = scheduledStartFrame
                deckBPositionMs = mixTargetBaseMs
                // Both decks are unity at the mixer input; native DSP owns the direction
                // and the per-sample gains. The incoming ring is not consumed before this frame.
                audioEngine.setDeckGain(activeDeck, 1f)
                audioEngine.setDeckGain(targetDeck, 1f)
                audioEngine.setTransition(
                    scheduledStartFrame,
                    (mixDurationMs * outputRate / 1_000L).coerceAtLeast(1L),
                    activeDeck,
                    bassSwap = plan.beatCount > 0
                )
                status = when {
                    manual -> "手动节拍过渡"
                    plan.tempoSpeed != 1f -> "AutoMix · 节拍匹配（轻微变速）"
                    plan.beatCount > 0 -> "AutoMix · ${plan.beatCount} 拍节拍过渡"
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
        deck(activeDeck).setTimeStretchRatio(1f)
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
        crossfadeValue = 0f
        mixCompleted = true
        deck(oldDeck).setTimeStretchRatio(1f)
        deck(activeDeck).setTimeStretchRatio(1f)
        deck(oldDeck).stop()
        audioEngine.setDeckGain(oldDeck, 0f)
        audioEngine.setDeckGain(activeDeck, 1f)
        status = "无感过渡完成 · 已切换至下一首"
        loadUpcoming()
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

    override fun setManualCrossfade(value: Float) {
        val hasSecondDeck = tracks.size > 1 && nextTrackIndex() != null
        if (!hasSecondDeck) {
            audioEngine.setCrossfade(0f, false)
            crossfadeValue = 0f
            audioEngine.setDeckGain(activeDeck, 1f)
            audioEngine.setDeckGain(1 - activeDeck, 0f)
            return
        }
        val x = value.coerceIn(0f, 1f)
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
            cancelMixLabel()
            manualOverrideForTrack = true
            status = "自动过渡已取消 · 手动交叉淡化"
        }
        crossfadeValue = x
        audioEngine.setCrossfade(x, true)
        audioEngine.setDeckGain(activeDeck, cos(x * PI / 2.0).toFloat())
        audioEngine.setDeckGain(1 - activeDeck, sin(x * PI / 2.0).toFloat())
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
                ensureQuickLoudness(heldTrack)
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
        status = if (enabled) "AutoMix 已开启 · 将在曲目剩余 " + transitionSeconds + " 秒时自动衔接"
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
        handler.removeCallbacks(tick)
        handler.removeCallbacks(routeRestartRunnable)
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
        bpmGeneration++
        smartQueueGeneration++
        smartQueueDebounceJob?.cancel()
        smartQueueDebounceJob = null
        pendingBpmTracks.clear()
        bpmWorkerJobs.toList().forEach { it.cancel() }
        bpmWorkerJobs.clear()
        loudnessGeneration++
        quickLoudnessJobs.values.toList().forEach { it.cancel() }
        quickLoudnessJobs.clear()
        pendingLoudnessTracks.clear()
        loudnessJobs.toList().forEach { it.cancel() }
        loudnessJobs.clear()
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
        private const val SESSION_SAVE_INTERVAL_MS = 10_000L
        // Prepare/seek the incoming Deck before the energy-drop-aligned fade point.
        private const val MIX_PREP_LEAD_MS = 4_000L
        private const val MIX_PREP_RETRY_DELAY_MS = 1_000L
        /** AutoMix 过渡进行到这个比例时，界面与通知改为展示下一首。 */
        private const val MIX_LABEL_FLIP_FRACTION = 0.4f
        @Volatile private var instance: PlaybackController? = null
        fun get(context: Context): PlaybackController =
            instance ?: synchronized(this) {
                instance ?: PlaybackController(context).also { instance = it }
            }
        fun peek(): PlaybackController? = instance
    }
}

