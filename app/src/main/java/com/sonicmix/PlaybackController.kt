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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
    private var tracksSnapshot: List<Track> = emptyList()
    private var queueSnapshot: List<Int> = emptyList()
    private var queueTracksSnapshot: List<Track> = emptyList()
    private var bpmByIdSnapshot: Map<Long, Int> = emptyMap()
    private var bpmAnalyzingSnapshot: Map<Long, Boolean> = emptyMap()
    private var audioManager: AudioManager? = null
    private var noisyReceiverRegistered = false
    private lateinit var audioFocusManager: AudioFocusManager
    private var lastUnderrunPoll = 0L
    private var lastAudioDiagPoll = 0L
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
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = restartOutputAfterRouteChange()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = restartOutputAfterRouteChange()
    }
    private val bpmPrefs by lazy { ctx.getSharedPreferences("sonicmix_bpm_cache", Context.MODE_PRIVATE) }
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
    private val tick = object : Runnable {
        override fun run() {
            val diagnosticNow = SystemClock.elapsedRealtime()
            if (BuildConfig.DEBUG && isPlaying && diagnosticNow - lastAudioDiagPoll >= 5_000L) {
                lastAudioDiagPoll = diagnosticNow
                for (deckIndex in 0..1) {
                    val stats = NativeAudio.nativeGetDeckStats(deckIndex)
                    Log.d("SonicMixOboe", "deck=$deckIndex readableFrames=${stats.getOrElse(2) { -1L }} underrunFrames=${NativeAudio.nativeGetUnderrunFrames(deckIndex)} gain=${NativeAudio.nativeGetGain(deckIndex)}")
                }
            }
            if (isPlaying && currentIndex in tracks.indices) {
                val now = SystemClock.elapsedRealtime()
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
            if (diagnosticNow - lastMediaSyncAt >= 1_000L) {
                lastMediaSyncAt = diagnosticNow
                syncMedia()
            }
            publishPlayerState()
            handler.postDelayed(this, 200L)
        }
    }


    init {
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
        status = "正在扫描曲库…"
        activityScope.launch {
            try {
                val found = withContext(Dispatchers.IO) { MusicScanner.scan(ctx) }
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
                status = "找到 ${found.size} 首歌曲（已去重，BPM 后台分析中）"
                if (found.isEmpty()) status = "没有找到时长达到 45 秒的音乐"
                publishPlayerState()
            } catch (t: Throwable) {
                status = "扫描失败：${t.message}"
            }
        }
    }

    private fun scheduleBpmAnalysis(items: List<Track>) {
        bpmGeneration++
        pendingBpmTracks.clear()
        items.forEach { track ->
            val cacheKey = "bpm:${track.filePath}:${track.modifiedTimeSec}"
            if (bpmPrefs.contains(cacheKey)) {
                val cached = bpmPrefs.getInt(cacheKey, -1)
                if (cached > 0) bpmById[track.id] = cached
            } else {
                bpmAnalyzing[track.id] = true
                pendingBpmTracks.addLast(track)
            }
        }
        refreshBpmSnapshots()
        pumpBpmWorkers()
    }

    /** Starts at most two BPM decoders; queued tracks do not each create a waiting coroutine. */
    private fun pumpBpmWorkers() {
        while (bpmWorkers < 2 && pendingBpmTracks.isNotEmpty()) {
            val track = pendingBpmTracks.removeFirst()
            val generation = bpmGeneration
            bpmWorkers++
            activityScope.launch {
                try {
                    val bpm = try {
                        withContext(Dispatchers.IO) {
                            com.sonicmix.library.BpmAnalyzer.analyze(ctx, track.uri)
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w("SonicMixBpm", "BPM analysis failed for ${track.title}", error)
                        null
                    }
                    if (generation == bpmGeneration) {
                        val cacheKey = "bpm:${track.filePath}:${track.modifiedTimeSec}"
                        bpmPrefs.edit().putInt(cacheKey, bpm ?: -1).apply()
                        bpmAnalyzing[track.id] = false
                        if (bpm != null) bpmById[track.id] = bpm
                        refreshBpmSnapshots()
                        if (smartDJEnabled && currentIndex in tracks.indices && !isMixing) {
                            rebuildSmartQueue(currentIndex)
                            if (isPlaying) loadUpcoming()
                        }
                    }
                } finally {
                    bpmWorkers = (bpmWorkers - 1).coerceAtLeast(0)
                    pumpBpmWorkers()
                }
            }
        }
    }

    private fun refreshQueueSnapshots() {
        queueSnapshot = queueOrder.toList()
        queueTracksSnapshot = queueSnapshot.mapNotNull { tracksSnapshot.getOrNull(it) }
    }

    private fun refreshBpmSnapshots() {
        bpmByIdSnapshot = bpmById.toMap()
        bpmAnalyzingSnapshot = bpmAnalyzing.toMap()
    }

    override fun selectTrack(index: Int) {
        if (smartDJEnabled) rebuildSmartQueue(index)
        playIndex(index)
    }

    override fun setSmartDJ(enabled: Boolean) {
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
    }

    private fun rebuildSmartQueue(startIndex: Int) {
        val sorted = queueManager.buildSmartQueue(tracks, bpmById, startIndex)
        if (sorted.isEmpty()) return
        queueOrder.clear()
        queueOrder.addAll(sorted)
        refreshQueueSnapshots()
    }

    private fun nextTrackIndex(): Int? =
        queueManager.nextTrackIndex(tracks.size, queueOrder, currentIndex)

    private fun previousTrackIndex(): Int? =
        queueManager.previousTrackIndex(tracks.size, queueOrder, currentIndex)

    private fun playIndex(index: Int, source: String = "select/previous") {
        if (index !in tracks.indices) return
        val track = tracks[index]
        if (!audioFocusManager.request()) {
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
            deck(activeDeck).start(track.uri)
            positionMs = 0L
            positionBaseMs = 0L
            positionAnchorFrames = (NativeAudio.nativeGetOutputFrames() - NativeAudio.nativeGetOutputLatencyFrames()).coerceAtLeast(0L)
            deckBPositionMs = 0L
            lastClock = SystemClock.elapsedRealtime()
            isPlaying = true
            onTrackChanged(track, index, source, progressOriginMs = 0L)
            NativeAudio.nativeSetPaused(false)
            status = "正在播放 · 下一首已加入自动队列"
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
        syncMedia(forceState = true)
        publishPlayerState()
    }

    private fun syncMedia(forceState: Boolean = false) {
        mediaSessionManager.sync(forceState)
    }

    private fun loadUpcoming() {
        if (tracks.size < 2) return
        val next = nextTrackIndex() ?: return
        mixTargetDeck = 1 - activeDeck
        NativeAudio.nativeSetGain(mixTargetDeck, 0f)
        deck(mixTargetDeck).start(tracks[next].uri)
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
        Thread {
            try {
                val uri = track.albumArtUri ?: return@Thread
                val raw = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return@Thread
                // 给通知 / 控制中心用的封面：最长边压到 512px，避免 Binder 传输过大
                val longest = max(raw.width, raw.height)
                val art = if (longest > 512) {
                    val scale = 512f / longest
                    Bitmap.createScaledBitmap(raw, (raw.width * scale).toInt().coerceAtLeast(1), (raw.height * scale).toInt().coerceAtLeast(1), true)
                } else raw
                if (art !== raw) raw.recycle()
                handler.post {
                    if (tracks.getOrNull(currentIndex)?.id == track.id) {
                        artworkBitmap = art
                        artworkTrackId = track.id
                        syncMedia()
                    }
                }
            } catch (_: Throwable) { }
        }.start()
    }

    private fun restartOutputAfterRouteChange() {
        if (!engineStarted) return
        if (isPlaying) updatePlaybackPosition()
        val heldPosition = positionMs
        activityScope.launch(Dispatchers.IO) {
            val restarted = NativeAudio.nativeRestartOutput()
            withContext(Dispatchers.Main.immediate) {
                if (!restarted) Log.w("SonicMix", "Oboe output restart failed after route change")
                else {
                    positionBaseMs = heldPosition
                    positionAnchorFrames = (NativeAudio.nativeGetOutputFrames() - NativeAudio.nativeGetOutputLatencyFrames()).coerceAtLeast(0L)
                }
            }
        }
    }

    fun hasNext(): Boolean = tracks.size > 1 && nextTrackIndex() != null

    override fun setAutoMix(enabled: Boolean) {
        autoMixEnabled = enabled
        status = if (enabled) "AutoMix 已开启 · 将在曲目剩余 " + transitionSeconds + " 秒时自动衔接"
                 else "AutoMix 已关闭"
    }

    private fun publishPlayerState() {
        val current = tracks.getOrNull(currentIndex)
        _playerState.value = PlayerState(
            currentTrack = current,
            isPlaying = isPlaying,
            positionMs = positionMs.coerceAtLeast(0L),
            durationMs = current?.durationMs ?: 0L,
            queue = queueTracksSnapshot,
            index = currentIndex,
            tracks = tracksSnapshot,
            isMixing = isMixing,
            deckBPositionMs = deckBPositionMs,
            transitionSeconds = transitionSeconds,
            crossfadeValue = crossfadeValue,
            hasDeckB = hasNext(),
            status = status,
            bpmById = bpmByIdSnapshot,
            bpmAnalyzing = bpmAnalyzingSnapshot,
            smartDjEnabled = smartDJEnabled,
            autoMixEnabled = autoMixEnabled,
            activeDeck = activeDeck,
            displayOrder = queueSnapshot,
            progressOriginMs = playbackViewModel.progressOriginMs.value
        )
    }

    override fun setStatusText(text: String) { status = text }

    override fun hasTracks(): Boolean = tracks.isNotEmpty()

    override fun setTransitionSeconds(seconds: Int) {
        transitionSeconds = seconds.coerceIn(2, 16).let { value -> (value / 2) * 2 }
    }

    override fun onNotificationPermissionGranted() {
        mediaSessionManager.refreshNotification()
    }

    /** 只在服务被关闭（划掉任务且未在播放）时调用。 */
    fun release() {
        handler.removeCallbacks(tick)
        if (controlReceiverRegistered) { ctx.unregisterReceiver(controlReceiver); controlReceiverRegistered = false }
        if (noisyReceiverRegistered) { ctx.unregisterReceiver(noisyReceiver); noisyReceiverRegistered = false }
        audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
        audioFocusManager.abandon()
        mediaSessionManager.release()
        NotificationManagerCompat.from(ctx).cancel(PlaybackService.NOTIFICATION_ID)
        bpmGeneration++
        pendingBpmTracks.clear()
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
        @Volatile private var instance: PlaybackController? = null
        fun get(context: Context): PlaybackController =
            instance ?: synchronized(this) {
                instance ?: PlaybackController(context).also { instance = it }
            }
        fun peek(): PlaybackController? = instance
    }
}

