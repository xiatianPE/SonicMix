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
import com.sonicmix.audio.NativeAudio
import com.sonicmix.library.MusicScanner
import com.sonicmix.library.Track
import com.sonicmix.playback.MediaCodecDeck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.ArrayDeque
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * 播放引擎 + MediaSession + 通知 的唯一持有者。
 * 生命周期跟进程 / PlaybackService 走，而不是跟 Activity：
 * Activity 被销毁（甚至从最近任务划掉前）音乐都不会中断，Activity 只是它的一个界面。
 */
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
    val bpmById = mutableStateMapOf<Long, Int>()
    val bpmAnalyzing = mutableStateMapOf<Long, Boolean>()
    var smartDJEnabled by mutableStateOf(false)
        private set
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val pendingBpmTracks = ArrayDeque<Track>()
    private var bpmWorkers = 0
    private var bpmGeneration = 0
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
    private var lastMediaSyncAt = 0L
    private val lastUnderrunFrames = LongArray(2)
    private val noisyReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && isPlaying) {
                updatePlaybackPosition()
                positionBaseMs = positionMs
                isPlaying = false
                lastClock = 0L
                NativeAudio.nativeSetPaused(true)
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
    private val loudnessPrefs by lazy { ctx.getSharedPreferences("sonicmix_loudness_cache", Context.MODE_PRIVATE) }
    private val replayGainPrefs by lazy { ctx.getSharedPreferences("sonicmix_replaygain_cache", Context.MODE_PRIVATE) }
    private val sessionStore by lazy { SessionStore(ctx) }
    private var lastSessionSaveAt = 0L
    private val pendingLoudnessTracks = ArrayDeque<Track>()
    private var loudnessGeneration = 0
    private var loudnessWorker: Job? = null
    private var scanJob: Job? = null
    private val deckTrackIds = arrayOfNulls<Long>(2)
    private val audioPrefs by lazy { ctx.getSharedPreferences("sonicmix_audio_preferences", Context.MODE_PRIVATE) }
    private var userMasterGainState by mutableFloatStateOf(1.0f)
    val userMasterGain: Float get() = userMasterGainState
    private var targetLufsState by mutableFloatStateOf(-14f)
    val targetLufs: Float get() = targetLufsState
    private var normalizationEnabledState by mutableStateOf(true)
    val normalizationEnabled: Boolean get() = normalizationEnabledState
    private var replayGainModeState by mutableStateOf("off")
    val replayGainMode: String get() = replayGainModeState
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
    private var seekRequestId = 0
    var activeDeck = 0
        private set
    private var mixTargetDeck = 1
    private var mixStartPosition = 0L
    private var mixDurationMs = 4_000L
    private var mixStartPositionBase = 0L
    private var lastClock = 0L
    private var mixCompleted = false
    var autoMixEnabled by mutableStateOf(true)
    private lateinit var deckA: MediaCodecDeck
    private lateinit var deckB: MediaCodecDeck
    private val handler = Handler(Looper.getMainLooper())
    private var routeRestartInFlight = false
    private var routeRestartPending = false
    private val routeRestartRunnable = Runnable { performOutputRestartAfterRouteChange() }
    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (isPlaying && currentIndex in tracks.indices) {
                if (now - lastUnderrunPoll >= 5_000L) {
                    lastUnderrunPoll = now
                    for (deckIndex in 0..1) {
                        val count = NativeAudio.nativeGetUnderrunFrames(deckIndex)
                        if (count > lastUnderrunFrames[deckIndex]) {
                            Log.w("SonicMixAudio", "Deck $deckIndex underrun +${count - lastUnderrunFrames[deckIndex]} frames (total=$count)")
                            lastUnderrunFrames[deckIndex] = count
                        }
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
                    val fraction = ((positionMs - mixStartPosition) / mixDurationMs.toFloat()).coerceIn(0f, 1f)
                    val oldDeck = activeDeck
                    val outgoing = cos(fraction * PI / 2.0).toFloat()
                    val incoming = sin(fraction * PI / 2.0).toFloat()
                    NativeAudio.nativeSetGain(oldDeck, outgoing)
                    NativeAudio.nativeSetGain(mixTargetDeck, incoming)
                    crossfadeValue = fraction
                    // remaining <= 0 作为兜底：position 被钳在曲目时长上，不能只靠 fraction 判断结束
                    if (fraction >= 1f || remaining <= 0L) finishMix()
                } else if (autoMixEnabled && !manualOverrideForTrack && remaining <= transitionSeconds * 1_000L && tracks.size > 1) {
                    beginMix(false)
                } else if (remaining <= 0L) {
                    if (tracks.size > 1) nextTrackIndex()?.let { next ->
                        Log.i("SonicMixTrack", "auto-end -> playIndex($next)")
                        playIndex(next, "auto-end")
                    }
                    else {
                        isPlaying = false
                        status = "播放列表已结束"
                        NativeAudio.nativeSetPaused(true)
                    }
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
        val savedMasterGain = audioPrefs.getFloat("master_gain", 1.0f)
        userMasterGainState = if (savedMasterGain.isFinite() && savedMasterGain <= 2.0f) {
            savedMasterGain.coerceIn(1.0f, 2.0f)
        } else {
            1.0f
        }
        // Discard the previous temporary diagnostic value (4x) instead of
        // silently carrying it forward as the new 2x maximum.
        if (!savedMasterGain.isFinite() || savedMasterGain > 2.0f) {
            audioPrefs.edit().putFloat("master_gain", 1.0f).apply()
        }
        targetLufsState = audioPrefs.getFloat("target_lufs", -14f).coerceIn(-18f, -10f)
        normalizationEnabledState = audioPrefs.getBoolean("normalization_enabled", true)
        replayGainModeState = audioPrefs.getString("replaygain_mode", "off")?.takeIf { it in setOf("off", "track", "album") } ?: "off"
        NativeAudio.nativeSetUserPreGain(userMasterGain)
        deckA = MediaCodecDeck(ctx, 0) { error ->
            if (error != null) handler.post { status = "解码错误：$error" }
        }
        deckB = MediaCodecDeck(ctx, 1) { error ->
            if (error != null) handler.post { status = "解码错误：$error" }
        }
        mediaSessionManager = PlaybackMediaSessionManager(
            context = ctx,
            handler = handler,
            currentTrack = { tracks.getOrNull(currentIndex) },
            isPlaying = { isPlaying },
            positionMs = { positionMs },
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
                NativeAudio.nativeSetPaused(true)
                status = message
                saveSession()
                syncMedia(forceState = true)
                publishPlayerState()
            },
            resumePlayback = {
                isPlaying = true
                positionAnchorFrames = (
                    NativeAudio.nativeGetOutputFrames() -
                        NativeAudio.nativeGetOutputLatencyFrames()
                    ).coerceAtLeast(0L)
                lastClock = SystemClock.elapsedRealtime()
                NativeAudio.nativeSetPaused(false)
                status = "已恢复播放"
                syncMedia(forceState = true)
                publishPlayerState()
            },
            setMasterGain = { gain -> NativeAudio.nativeSetMasterGain(gain) },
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
    }


    private fun deck(index: Int) = if (index == 0) deckA else deckB

    override fun scanMusic() {
        scanJob?.cancel()
        status = "正在扫描曲库…"
        scanJob = activityScope.launch {
            try {
                val found = withContext(Dispatchers.IO) { MusicScanner.scan(ctx) }
                currentCoroutineContext().ensureActive()

                // Publish one complete scan result only after the latest scan succeeds.
                tracks.clear()
                tracks.addAll(found)
                tracksSnapshot = found.toList()
                queueOrder.clear()
                queueOrder.addAll(found.indices)
                refreshQueueSnapshots()
                bpmById.clear()
                bpmAnalyzing.clear()
                refreshBpmSnapshots()
                scheduleBpmAnalysis(found)
                scheduleLoudnessAnalysis(found)
                restoreSessionAfterScan()
                status = if (found.isEmpty()) {
                    "没有找到时长达到 45 秒的音乐"
                } else {
                    "找到 ${found.size} 首歌曲（已去重，BPM 与音量一致性后台分析中）"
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

    private fun scheduleBpmAnalysis(items: List<Track>) {
        bpmGeneration++
        smartQueueGeneration++
        smartQueueDebounceJob?.cancel()
        smartQueueDebounceJob = null
        bpmWorkerJobs.toList().forEach { it.cancel() }
        pendingBpmTracks.clear()
        items.forEach { track ->
            val cacheKey = "bpm:${track.filePath}:${track.modifiedTimeSec}"
            val cached = if (bpmPrefs.contains(cacheKey)) bpmPrefs.getInt(cacheKey, -1) else -1
            if (cached > 0) {
                bpmById[track.id] = cached
            } else {
                if (bpmPrefs.contains(cacheKey)) bpmPrefs.edit().remove(cacheKey).apply()
                bpmAnalyzing[track.id] = true
                pendingBpmTracks.addLast(track)
            }
        }
        refreshBpmSnapshots()
        pumpBpmWorkers()
    }

    private fun loudnessCacheKey(track: Track): String =
        "v1:${track.filePath}:${track.fileSizeBytes}:${track.modifiedTimeSec}"

    private fun replayGainCacheKey(track: Track): String =
        "v1:${track.filePath}:${track.fileSizeBytes}:${track.modifiedTimeSec}"

    private fun normalizationGain(track: Track): Float {
        val key = loudnessCacheKey(track)
        val lufs = loudnessPrefs.getFloat("$key:lufs", Float.NaN)
        val peak = loudnessPrefs.getFloat("$key:peak", 0f)
        var gain = 1f
        if (normalizationEnabledState && lufs.isFinite() && peak > 0f) {
            val wantedDb = targetLufsState - lufs
            val peakDb = 20f * kotlin.math.log10(peak.coerceAtLeast(0.000001f))
            val peakLimitedDb = minOf(wantedDb, 12f, -1f - peakDb).coerceIn(-12f, 12f)
            gain *= Math.pow(10.0, peakLimitedDb.toDouble() / 20.0).toFloat()
        }

        if (replayGainModeState != "off") {
            val rgKey = replayGainCacheKey(track)
            if (replayGainPrefs.getBoolean("$rgKey:read", false)) {
                val dbKey = if (replayGainModeState == "album") "$rgKey:album_db" else "$rgKey:track_db"
                val replayGainDb = replayGainPrefs.getFloat(dbKey, Float.NaN)
                if (replayGainDb.isFinite()) {
                    gain *= Math.pow(10.0, replayGainDb.coerceIn(-12f, 12f).toDouble() / 20.0).toFloat()
                }
            }
        }
        return gain.coerceIn(0.25118864f, 3.9810717f)
    }

    private fun applyDeckNormalization(deckIndex: Int, track: Track) {
        NativeAudio.nativeSetNormalizationGain(deckIndex, normalizationGain(track))
    }

    private fun loadReplayGainForDeck(deckIndex: Int, track: Track) {
        val key = replayGainCacheKey(track)
        if (replayGainPrefs.getBoolean("$key:read", false)) {
            applyDeckNormalization(deckIndex, track)
            return
        }
        activityScope.launch {
            val tags = withContext(Dispatchers.IO) {
                com.sonicmix.library.ReplayGainReader.read(ctx, track.uri)
            }
            if (deckTrackIds[deckIndex] != track.id) return@launch
            replayGainPrefs.edit()
                .putBoolean("$key:read", true)
                .putFloat("$key:track_db", tags?.trackGainDb ?: Float.NaN)
                .putFloat("$key:album_db", tags?.albumGainDb ?: Float.NaN)
                .apply()
            applyDeckNormalization(deckIndex, track)
            Log.i("SonicMixReplayGain", "read ${track.title}: track=${tags?.trackGainDb} dB album=${tags?.albumGainDb} dB")
        }
    }

    private fun assignDeckTrack(deckIndex: Int, track: Track) {
        deckTrackIds[deckIndex] = track.id
        applyDeckNormalization(deckIndex, track)
        if (replayGainModeState != "off") loadReplayGainForDeck(deckIndex, track)
    }

    /** One background decoder at a time; never shares a live playback decoder. */
    private fun scheduleLoudnessAnalysis(items: List<Track>) {
        loudnessGeneration++
        val generation = loudnessGeneration
        loudnessWorker?.cancel()
        pendingLoudnessTracks.clear()
        items.forEach { track ->
            val key = loudnessCacheKey(track)
            val lufs = loudnessPrefs.getFloat("$key:lufs", Float.NaN)
            val peak = loudnessPrefs.getFloat("$key:peak", 0f)
            if (!lufs.isFinite() || peak <= 0f) pendingLoudnessTracks.addLast(track)
        }
        loudnessWorker = activityScope.launch {
            while (pendingLoudnessTracks.isNotEmpty() && generation == loudnessGeneration) {
                val track = pendingLoudnessTracks.removeFirst()
                try {
                    val result = withContext(Dispatchers.IO) {
                        com.sonicmix.library.LoudnessAnalyzer.analyze(ctx, track.uri)
                    }
                    if (generation != loudnessGeneration) break
                    if (result != null) {
                        val key = loudnessCacheKey(track)
                        loudnessPrefs.edit()
                            .putFloat("$key:lufs", result.integratedLufs)
                            .putFloat("$key:peak", result.samplePeak)
                            .apply()
                        for (deckIndex in 0..1) {
                            if (deckTrackIds[deckIndex] == track.id) {
                                applyDeckNormalization(deckIndex, track)
                            }
                        }
                        Log.i("SonicMixLoudness", "cached ${track.title}: ${result.integratedLufs} LUFS peak=${result.samplePeak}")
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    Log.w("SonicMixLoudness", "Analysis failed for ${track.title}", error)
                }
            }
        }
    }

    /** Starts at most two BPM decoders; queued tracks do not each create a waiting coroutine. */
    private fun pumpBpmWorkers() {
        while (bpmWorkers < 2 && pendingBpmTracks.isNotEmpty()) {
            val track = pendingBpmTracks.removeFirst()
            val generation = bpmGeneration
            bpmWorkers++
            val worker = activityScope.launch {
                try {
                    val bpm = try {
                        withContext(Dispatchers.IO) {
                            com.sonicmix.library.BpmAnalyzer.analyze(ctx, track.uri)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w("SonicMixBpm", "BPM analysis failed for ${track.title}", error)
                        null
                    }
                    if (generation == bpmGeneration) {
                        val cacheKey = "bpm:${track.filePath}:${track.modifiedTimeSec}"
                        if (bpm != null) bpmPrefs.edit().putInt(cacheKey, bpm).apply()
                        bpmAnalyzing[track.id] = false
                        if (bpm != null) bpmById[track.id] = bpm
                        refreshBpmSnapshots()
                        if (smartDJEnabled && currentIndex in tracks.indices && !isMixing) {
                            rebuildSmartQueue(currentIndex, debounceMs = 800L)
                        }
                    }
                } finally {
                    bpmWorkers = (bpmWorkers - 1).coerceAtLeast(0)
                    bpmWorkerJobs.remove(currentCoroutineContext()[Job])
                    pumpBpmWorkers()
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
        smartDJEnabled = session.smartDjEnabled
        autoMixEnabled = session.autoMixEnabled
        transitionSeconds = session.transitionSeconds.coerceIn(2, 16).let { value -> (value / 2) * 2 }

        val indexById = tracks.indices.associateBy { tracks[it].id }
        val restoredQueue = session.queueOrder.mapNotNull(indexById::get).distinct()
        queueOrder.clear()
        queueOrder.addAll(if (restoredQueue.isEmpty()) tracks.indices.toList() else restoredQueue)
        refreshQueueSnapshots()

        val restoredIndex = indexById[session.currentTrackId]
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
                smartDjEnabled = smartDJEnabled,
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
        if (smartDJEnabled) rebuildSmartQueue(index)
        playIndex(index)
    }

    override fun playPlaylist(indices: List<Int>) {
        val valid = indices.distinct().filter { it in tracks.indices }
        if (valid.isEmpty()) {
            status = "这个播放列表还没有可播放的歌曲"
            return
        }
        smartDJEnabled = false
        queueOrder.clear()
        queueOrder.addAll(valid)
        refreshQueueSnapshots()
        playIndex(valid.first(), "playlist")
    }

    override fun setSmartDJ(enabled: Boolean) {
        if (!enabled) {
            smartQueueGeneration++
            smartQueueDebounceJob?.cancel()
            smartQueueDebounceJob = null
        }
        smartDJEnabled = enabled
        if (!enabled) {
            queueOrder.clear()
            queueOrder.addAll(tracks.indices)
            refreshQueueSnapshots()
            status = "智能 DJ 已关闭 · 恢复曲库默认顺序"
        } else {
            if (currentIndex in tracks.indices) rebuildSmartQueue(currentIndex)
            else {
                queueOrder.clear()
                queueOrder.addAll(tracks.indices)
            }
            refreshQueueSnapshots()
            status = "智能 DJ 已开启 · BPM 最近邻排序"
        }
        saveSession()
    }

    private fun rebuildSmartQueue(startIndex: Int, debounceMs: Long = 0L) {
        smartQueueDebounceJob?.cancel()
        val generation = ++smartQueueGeneration
        smartQueueDebounceJob = activityScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            if (generation != smartQueueGeneration || !smartDJEnabled) return@launch

            val trackSnapshot = tracks.toList()
            val bpmSnapshot = bpmById.toMap()
            val sorted = withContext(Dispatchers.Default) {
                queueManager.buildSmartQueue(trackSnapshot, bpmSnapshot, startIndex)
            }

            if (generation != smartQueueGeneration || !smartDJEnabled || sorted.isEmpty()) return@launch

            val previousNextId = nextTrackIndex()?.let { tracks.getOrNull(it)?.id }
            queueOrder.clear()
            queueOrder.addAll(sorted)
            refreshQueueSnapshots()
            val updatedNextId = nextTrackIndex()?.let { tracks.getOrNull(it)?.id }
            if (isPlaying && previousNextId != updatedNextId) loadUpcoming()
            smartQueueDebounceJob = null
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
        if (persistTrackChange && currentIndex in tracks.indices) saveSession()
        val track = tracks[index]
        if (!startPaused && !audioFocusManager.request()) {
            status = "无法获得音频焦点"
            return
        }
        val requestId = ++playRequestId
        seekRequestId++ // invalidate any seek still completing for the previous track
        // Opening/reopening Oboe may block while Android selects an output route.
        // Keep that work on Dispatchers.IO; all UI and Compose state stays on Main.
        isPlaying = false
        lastClock = 0L
        if (engineStarted) NativeAudio.nativeSetPaused(true)
        status = "正在启动音频输出…"
        activityScope.launch {
            val started = if (engineStarted) true else withContext(Dispatchers.IO) {
                NativeAudio.nativeStart()
            }
            if (requestId != playRequestId) return@launch
            if (!started) {
                status = "音频引擎启动失败"
                return@launch
            }
            engineStarted = true
            if (startPaused) NativeAudio.nativeSetPaused(true)
            isMixing = false
            manualOverrideForTrack = false
            crossfadeValue = 0f
            mixCompleted = false
            deck(0).stop()
            deck(1).stop()
            activeDeck = 0
            mixTargetDeck = 1
            crossfadeValue = 0f
            NativeAudio.nativeSetGain(0, 1f)
            NativeAudio.nativeSetGain(1, 0f)
            deckTrackIds[0] = null
            deckTrackIds[1] = null
            NativeAudio.nativeSetNormalizationGain(0, 1f)
            NativeAudio.nativeSetNormalizationGain(1, 1f)
            assignDeckTrack(activeDeck, track)
            positionMs = startPositionMs.coerceIn(0L, track.durationMs.coerceAtLeast(0L))
            positionBaseMs = positionMs
            positionAnchorFrames = NativeAudio.nativeGetOutputFrames()
            deckBPositionMs = 0L
            lastClock = if (startPaused) 0L else SystemClock.elapsedRealtime()
            isPlaying = !startPaused
            if (startPaused) NativeAudio.nativeSetPaused(true)
            deck(activeDeck).start(track.uri, positionMs) {
                // A non-zero extractor start failed; the deck has restarted from zero.
                positionMs = 0L
                positionBaseMs = 0L
                positionAnchorFrames = NativeAudio.nativeGetOutputFrames()
                playbackViewModel.updateProgress(0L)
                status = "上次进度恢复失败 · 已从头暂停"
                syncMedia(forceState = true)
                publishPlayerState()
            }
            onTrackChanged(track, index, source, progressOriginMs = positionMs)
            NativeAudio.nativeSetPaused(startPaused)
            status = if (startPaused) "已恢复上次曲目 · 暂停状态" else "正在播放 · 下一首已加入自动队列"
            loadUpcoming()
        }
    }

    private fun onTrackChanged(track: Track, index: Int, source: String, progressOriginMs: Long) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { onTrackChanged(track, index, source, progressOriginMs) }
            return
        }
        if (index !in tracks.indices || tracks[index].id != track.id) return
        currentIndex = index
        playbackViewModel.onTrackChanged(track, index, progressOriginMs)
        Log.i("SonicMixTrack", "onTrackChanged reached source=$source index=$index id=${track.id} durationMs=${track.durationMs} progressReset=true")
        loadArtwork(track)
        if (source != "session-restore") saveSession()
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
        NativeAudio.nativeSetGain(mixTargetDeck, 0f)
        assignDeckTrack(mixTargetDeck, nextTrack)
        target.start(nextTrack.uri)
    }

    private fun beginMix(manual: Boolean) {
        if (!isPlaying || currentIndex !in tracks.indices || isMixing) return
        if (tracks.size < 2) {
            status = "已经是列表最后一首"
            return
        }
        val next = nextTrackIndex() ?: return
        mixTargetDeck = 1 - activeDeck
        isMixing = true
        crossfadeValue = 0f
        mixCompleted = false
        mixStartPosition = positionMs
        // 过渡时长不能超过当前曲目剩余时间，否则 positionMs 到顶(=曲目时长)时 fraction 永远到不了 1，
        // finishMix 永远不触发，界面就停在旧歌上
        val remainingNow = (tracks[currentIndex].durationMs - positionMs).coerceAtLeast(0L)
        mixDurationMs = (transitionSeconds * 1_000L).coerceAtMost(remainingNow).coerceAtLeast(500L)
        mixTargetAnchorFrames = (NativeAudio.nativeGetOutputFrames() - NativeAudio.nativeGetOutputLatencyFrames()).coerceAtLeast(0L)
        deckBPositionMs = 0L
        status = if (manual) "手动过渡 · 8 拍渐变（120 BPM 预设）" else "AutoMix · 8 拍渐变（120 BPM 预设）"
        NativeAudio.nativeSetGain(mixTargetDeck, 0f)
        NativeAudio.nativeSetPaused(false)
    }

    private fun finishMix() {
        if (!isMixing) return
        val oldDeck = activeDeck
        val oldTrackDuration = tracks[currentIndex].durationMs
        activeDeck = mixTargetDeck
        val nextIndex = nextTrackIndex() ?: ((currentIndex + 1) % tracks.size)
        val outputFrames = NativeAudio.nativeGetOutputFrames()
        val latencyFrames = NativeAudio.nativeGetOutputLatencyFrames()
        val sampleRate = NativeAudio.nativeGetOutputSampleRate().coerceAtLeast(1)
        positionAnchorFrames = mixTargetAnchorFrames
        positionBaseMs = 0L
        positionMs = ((outputFrames - mixTargetAnchorFrames - latencyFrames).coerceAtLeast(0L) * 1_000L) / sampleRate
        deckBPositionMs = 0L
        onTrackChanged(tracks[nextIndex], nextIndex, "auto-mix", progressOriginMs = 0L)
        isMixing = false
        manualOverrideForTrack = false
        crossfadeValue = 0f
        mixCompleted = true
        deck(oldDeck).stop()
        NativeAudio.nativeSetGain(oldDeck, 0f)
        NativeAudio.nativeSetGain(activeDeck, 1f)
        status = "无感过渡完成 · 已切换至下一首"
        loadUpcoming()
    }

    override fun togglePlayback() {
        if (currentIndex !in tracks.indices) {
            if (tracks.isNotEmpty()) playIndex(0)
            return
        }
        if (isPlaying) updatePlaybackPosition()
        val resume = !isPlaying
        if (resume && !audioFocusManager.request()) {
            status = "无法获得音频焦点"
            return
        }
        isPlaying = resume
        if (resume) positionAnchorFrames = (NativeAudio.nativeGetOutputFrames() - NativeAudio.nativeGetOutputLatencyFrames()).coerceAtLeast(0L)
        positionBaseMs = positionMs
        NativeAudio.nativeSetPaused(!isPlaying)
        lastClock = if (isPlaying) SystemClock.elapsedRealtime() else 0L
        status = if (isPlaying) "继续播放" else "已暂停"
        if (!isPlaying) saveSession()
        syncMedia(forceState = true)
    }

    private fun updatePlaybackPosition() {
        if (currentIndex !in tracks.indices) return
        val frames = NativeAudio.nativeGetOutputFrames()
        val latency = NativeAudio.nativeGetOutputLatencyFrames()
        val rate = NativeAudio.nativeGetOutputSampleRate().coerceAtLeast(1)
        val elapsedFrames = (frames - positionAnchorFrames - latency).coerceAtLeast(0L)
        positionMs = (positionBaseMs + elapsedFrames * 1_000L / rate).coerceIn(0L, tracks[currentIndex].durationMs)
        playbackViewModel.updateProgress(positionMs)
        deckBPositionMs = if (isMixing) ((frames - mixTargetAnchorFrames - latency).coerceAtLeast(0L) * 1_000L) / rate else 0L
    }

    override fun seekToPosition(targetMs: Long) {
        if (currentIndex !in tracks.indices) return
        val target = targetMs.coerceIn(0L, tracks[currentIndex].durationMs)
        val requestId = ++seekRequestId
        Log.i("SonicMixSeek", "request id=$requestId deck=$activeDeck targetMs=$target t=${SystemClock.elapsedRealtime()} playing=$isPlaying mixing=$isMixing")
        activityScope.launch {
            if (isMixing) {
                isMixing = false
                deck(mixTargetDeck).stop()
            }
            // A manual crossfade can also leave the active deck at zero gain.
            // Every seek returns the output to the current deck before decoding.
            crossfadeValue = 0f
            NativeAudio.nativeSetGain(activeDeck, 1f)
            NativeAudio.nativeSetGain(1 - activeDeck, 0f)
            val success = runCatching { deck(activeDeck).seekTo(target, requestId.toLong()) }.getOrDefault(false)
            if (requestId != seekRequestId) return@launch
            if (success) {
                positionBaseMs = target
                positionAnchorFrames = (NativeAudio.nativeGetOutputFrames() - NativeAudio.nativeGetOutputLatencyFrames()).coerceAtLeast(0L)
                positionMs = target
                playbackViewModel.updateProgress(positionMs)
                deckBPositionMs = 0L
                lastClock = if (isPlaying) SystemClock.elapsedRealtime() else 0L
                loadUpcoming()
                syncMedia(forceState = true)
                status = "已跳转至 " + (target / 1000L) + " 秒"
                Log.i("SonicMixSeek", "complete id=$requestId targetMs=$target t=${SystemClock.elapsedRealtime()} outputFrames=${NativeAudio.nativeGetOutputFrames()} playing=$isPlaying mixing=$isMixing crossfade=$crossfadeValue")
            } else {
                status = "跳转失败，请重试"
                Log.w("SonicMixSeek", "failed id=$requestId targetMs=$target")
            }
        }
    }

    override fun setManualCrossfade(value: Float) {
        val hasSecondDeck = tracks.size > 1 && nextTrackIndex() != null
        if (!hasSecondDeck) {
            crossfadeValue = 0f
            NativeAudio.nativeSetGain(activeDeck, 1f)
            NativeAudio.nativeSetGain(1 - activeDeck, 0f)
            return
        }
        val x = value.coerceIn(0f, 1f)
        if (isMixing) {
            isMixing = false
            manualOverrideForTrack = true
            status = "自动过渡已取消 · 手动交叉淡化"
        }
        crossfadeValue = x
        NativeAudio.nativeSetGain(activeDeck, cos(x * PI / 2.0).toFloat())
        NativeAudio.nativeSetGain(1 - activeDeck, sin(x * PI / 2.0).toFloat())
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

    private fun performOutputRestartAfterRouteChange() {
        if (!engineStarted) return
        if (routeRestartInFlight) {
            routeRestartPending = true
            return
        }
        routeRestartInFlight = true
        if (isPlaying) updatePlaybackPosition()
        val heldPosition = positionMs
        activityScope.launch {
            val restarted = try {
                withContext(Dispatchers.IO) { NativeAudio.nativeRestartOutput() }
            } catch (cancelled: CancellationException) {
                routeRestartInFlight = false
                throw cancelled
            } catch (error: Exception) {
                Log.w("SonicMix", "Oboe output restart threw after route change", error)
                false
            }
            routeRestartInFlight = false
            if (!restarted) {
                Log.w("SonicMix", "Oboe output restart failed after route change")
            } else {
                positionBaseMs = heldPosition
                positionAnchorFrames = (NativeAudio.nativeGetOutputFrames() - NativeAudio.nativeGetOutputLatencyFrames()).coerceAtLeast(0L)
            }
            if (routeRestartPending) {
                routeRestartPending = false
                restartOutputAfterRouteChange()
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
        val current = tracks.getOrNull(currentIndex)
        val currentPosition = positionMs.coerceAtLeast(0L)
        val hasDeckB = hasNext()
        val progressOrigin = playbackViewModel.progressOriginMs.value
        val currentMasterGain = userMasterGain
        val currentTargetLufs = targetLufs
        val previous = _playerState.value

        // The tick runs every 200 ms during playback and every 500 ms while idle.
        // Avoid allocating a new snapshot when the observable state has not changed.
        if (
            previous.currentTrack === current &&
            previous.isPlaying == isPlaying &&
            previous.positionMs == currentPosition &&
            previous.durationMs == (current?.durationMs ?: 0L) &&
            previous.queue === queueTracksSnapshot &&
            previous.index == currentIndex &&
            previous.tracks === tracksSnapshot &&
            previous.isMixing == isMixing &&
            previous.deckBPositionMs == deckBPositionMs &&
            previous.transitionSeconds == transitionSeconds &&
            previous.crossfadeValue == crossfadeValue &&
            previous.hasDeckB == hasDeckB &&
            previous.status == status &&
            previous.bpmById === bpmByIdSnapshot &&
            previous.bpmAnalyzing === bpmAnalyzingSnapshot &&
            previous.smartDjEnabled == smartDJEnabled &&
            previous.autoMixEnabled == autoMixEnabled &&
            previous.activeDeck == activeDeck &&
            previous.displayOrder === queueSnapshot &&
            previous.progressOriginMs == progressOrigin &&
            previous.masterGain == currentMasterGain &&
            previous.targetLufs == currentTargetLufs &&
            previous.normalizationEnabled == normalizationEnabledState &&
            previous.replayGainMode == replayGainModeState
        ) return

        _playerState.value = PlayerState(
            currentTrack = current,
            isPlaying = isPlaying,
            positionMs = currentPosition,
            durationMs = current?.durationMs ?: 0L,
            queue = queueTracksSnapshot,
            index = currentIndex,
            tracks = tracksSnapshot,
            isMixing = isMixing,
            deckBPositionMs = deckBPositionMs,
            transitionSeconds = transitionSeconds,
            crossfadeValue = crossfadeValue,
            hasDeckB = hasDeckB,
            status = status,
            bpmById = bpmByIdSnapshot,
            bpmAnalyzing = bpmAnalyzingSnapshot,
            smartDjEnabled = smartDJEnabled,
            autoMixEnabled = autoMixEnabled,
            activeDeck = activeDeck,
            displayOrder = queueSnapshot,
            progressOriginMs = progressOrigin,
            masterGain = currentMasterGain,
            targetLufs = currentTargetLufs,
            normalizationEnabled = normalizationEnabledState,
            replayGainMode = replayGainModeState
        )
    }

    override fun setStatusText(text: String) { status = text }

    override fun setUserMasterGain(gain: Float) {
        val value = gain.coerceIn(1f, 2f)
        userMasterGainState = value
        audioPrefs.edit().putFloat("master_gain", value).apply()
        NativeAudio.nativeSetUserPreGain(value)
    }

    override fun setTargetLufs(lufs: Float) {
        val value = lufs.coerceIn(-18f, -10f)
        targetLufsState = value
        audioPrefs.edit().putFloat("target_lufs", value).apply()
        deckTrackIds.forEachIndexed { deckIndex, trackId ->
            val track = tracks.firstOrNull { it.id == trackId }
            if (track != null) applyDeckNormalization(deckIndex, track)
        }
    }

    override fun setReplayGainMode(mode: String) {
        val value = mode.takeIf { it in setOf("off", "track", "album") } ?: "off"
        replayGainModeState = value
        audioPrefs.edit().putString("replaygain_mode", value).apply()
        deckTrackIds.forEachIndexed { deckIndex, trackId ->
            val track = tracks.firstOrNull { it.id == trackId }
            if (track != null) {
                if (value == "off") applyDeckNormalization(deckIndex, track)
                else loadReplayGainForDeck(deckIndex, track)
            }
        }
        publishPlayerState()
    }

    override fun setNormalizationEnabled(enabled: Boolean) {
        normalizationEnabledState = enabled
        audioPrefs.edit().putBoolean("normalization_enabled", enabled).apply()
        deckTrackIds.forEachIndexed { deckIndex, trackId ->
            val track = tracks.firstOrNull { it.id == trackId }
            if (track != null) applyDeckNormalization(deckIndex, track)
        }
    }

    override fun hasTracks(): Boolean = tracks.isNotEmpty()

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
        loudnessWorker?.cancel()
        loudnessWorker = null
        pendingLoudnessTracks.clear()
        activityScope.cancel()
        deckA.release()
        deckB.release()
        if (engineStarted) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { NativeAudio.nativeStop() }
            engineStarted = false
        }
        synchronized(Companion) { if (instance === this) instance = null }
    }

    companion object {
        private const val ROUTE_RESTART_DEBOUNCE_MS = 350L
        private const val SESSION_SAVE_INTERVAL_MS = 10_000L
        @Volatile private var instance: PlaybackController? = null
        fun get(context: Context): PlaybackController =
            instance ?: synchronized(this) {
                instance ?: PlaybackController(context).also { instance = it }
            }
        fun peek(): PlaybackController? = instance
    }
}

