package com.sonicmix

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * 播放引擎 + MediaSession + 通知 的唯一持有者。
 * 生命周期跟进程 / PlaybackService 走，而不是跟 Activity：
 * Activity 被销毁（甚至从最近任务划掉前）音乐都不会中断，Activity 只是它的一个界面。
 */
class PlaybackController private constructor(context: Context) {
    private val ctx: Context = context.applicationContext
    val playbackViewModel = PlaybackViewModel()
    private val _playerState = MutableStateFlow(PlayerState())
    val playerState: StateFlow<PlayerState> = _playerState.asStateFlow()
    private val notificationChannelId = "sonicmix_playback"
    private val playbackNotificationId = PlaybackService.NOTIFICATION_ID
    private var mediaSession: MediaSession? = null
    private var playbackServiceStarted = false
    private var controlReceiverRegistered = false
    private var artworkBitmap: Bitmap? = null
    private var artworkTrackId = Long.MIN_VALUE
    private var syncedTrackId = Long.MIN_VALUE
    private var syncedPlaying = false
    private var syncedArt: Bitmap? = null
    private var lastStateSyncAt = 0L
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
    val bpmById = mutableStateMapOf<Long, Int>()
    val bpmAnalyzing = mutableStateMapOf<Long, Boolean>()
    var smartDJEnabled by mutableStateOf(false)
        private set
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val bpmSemaphore = Semaphore(2)
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var focusWasPlaying = false
    private var noisyReceiverRegistered = false
    private var lastUnderrunPoll = 0L
    private var lastAudioDiagPoll = 0L
    private val lastDiagUnderrunFrames = LongArray(2)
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
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                focusWasPlaying = false
                if (isPlaying) {
                    updatePlaybackPosition()
                    positionBaseMs = positionMs
                    isPlaying = false
                    lastClock = 0L
                    NativeAudio.nativeSetPaused(true)
                }
                NativeAudio.nativeSetMasterGain(1f)
                status = "音频焦点已被其他应用占用"
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                focusWasPlaying = isPlaying
                if (isPlaying) {
                    updatePlaybackPosition()
                    positionBaseMs = positionMs
                    isPlaying = false
                    lastClock = 0L
                    NativeAudio.nativeSetPaused(true)
                }
                status = "音频焦点暂时丢失 · 已暂停"
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                NativeAudio.nativeSetMasterGain(0.20f)
                status = "其他应用播放 · 已自动降低音量"
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                NativeAudio.nativeSetMasterGain(1f)
                if (focusWasPlaying) {
                    focusWasPlaying = false
                    isPlaying = true
                    positionAnchorFrames = (NativeAudio.nativeGetOutputFrames() - NativeAudio.nativeGetOutputLatencyFrames()).coerceAtLeast(0L)
                    lastClock = SystemClock.elapsedRealtime()
                    NativeAudio.nativeSetPaused(false)
                    status = "已恢复播放"
                }
            }
        }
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
    var transitionSeconds by mutableIntStateOf(4)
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
            if (engineStarted && diagnosticNow - lastAudioDiagPoll >= 1_000L) {
                lastAudioDiagPoll = diagnosticNow
                for (deckIndex in 0..1) {
                    val stats = NativeAudio.nativeGetDeckStats(deckIndex)
                    val underruns = NativeAudio.nativeGetUnderrunFrames(deckIndex)
                    val underrunDelta = (underruns - lastDiagUnderrunFrames[deckIndex]).coerceAtLeast(0L)
                    lastDiagUnderrunFrames[deckIndex] = underruns
                    val gain = NativeAudio.nativeGetGain(deckIndex)
                    Log.i("SonicMixOboe", "t=$diagnosticNow streamState=${NativeAudio.nativeGetStreamState()} deck=$deckIndex readIndex=${stats.getOrElse(0) { -1L }} writeIndex=${stats.getOrElse(1) { -1L }} readableFrames=${stats.getOrElse(2) { -1L }} underrunDeltaFrames=$underrunDelta underrunTotalFrames=$underruns gain=$gain autoMixActive=$isMixing crossfade=$crossfadeValue activeDeck=$activeDeck")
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
            syncMedia()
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
        createPlaybackNotificationChannel()
        setupMediaSession()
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

    fun scanMusic() {
        status = "正在扫描曲库…"
        activityScope.launch {
            try {
                val found = withContext(Dispatchers.IO) { MusicScanner.scan(ctx) }
                tracks.clear()
                tracks.addAll(found)
                queueOrder.clear()
                queueOrder.addAll(found.indices)
                bpmById.clear()
                bpmAnalyzing.clear()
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
        items.forEach { track ->
            val cacheKey = "bpm:${track.filePath}:${track.modifiedTimeSec}"
            if (bpmPrefs.contains(cacheKey)) {
                val cached = bpmPrefs.getInt(cacheKey, -1)
                if (cached > 0) bpmById[track.id] = cached
            } else {
                bpmAnalyzing[track.id] = true
                activityScope.launch {
                    val bpm = bpmSemaphore.withPermit {
                        withContext(Dispatchers.IO) {
                            com.sonicmix.library.BpmAnalyzer.analyze(ctx, track.uri)
                        }
                    }
                    bpmPrefs.edit().putInt(cacheKey, bpm ?: -1).apply()
                    bpmAnalyzing[track.id] = false
                    if (bpm != null) bpmById[track.id] = bpm
                    if (smartDJEnabled && currentIndex in tracks.indices && !isMixing) {
                        rebuildSmartQueue(currentIndex)
                        if (isPlaying) loadUpcoming()
                    }
                }
            }
        }
    }

    fun selectTrack(index: Int) {
        if (smartDJEnabled) rebuildSmartQueue(index)
        playIndex(index)
    }

    fun setSmartDJ(enabled: Boolean) {
        smartDJEnabled = enabled
        if (!enabled) {
            queueOrder.clear()
            queueOrder.addAll(tracks.indices)
            status = "智能 DJ 已关闭 · 恢复曲库默认顺序"
        } else {
            if (currentIndex in tracks.indices) rebuildSmartQueue(currentIndex)
            else {
                queueOrder.clear()
                queueOrder.addAll(tracks.indices)
            }
            status = "智能 DJ 已开启 · BPM 最近邻排序"
        }
    }

    private fun rebuildSmartQueue(startIndex: Int) {
        if (startIndex !in tracks.indices) return
        val remaining = tracks.indices.filter { it != startIndex }.toMutableList()
        val sorted = mutableListOf(startIndex)
        var cursor = startIndex
        while (remaining.isNotEmpty()) {
            val currentBpm = bpmById[tracks[cursor].id]
            val next = if (currentBpm == null) {
                remaining.minOrNull()!!
            } else {
                remaining.minWithOrNull(
                    compareBy<Int> { candidate ->
                        val candidateBpm = bpmById[tracks[candidate].id]
                        if (candidateBpm == null) Int.MAX_VALUE
                        else minOf(
                            abs(currentBpm - candidateBpm),
                            abs(currentBpm * 2 - candidateBpm),
                            abs(currentBpm - candidateBpm * 2)
                        )
                    }.thenBy { it }
                )!!
            }
            sorted += next
            remaining.remove(next)
            cursor = next
        }
        queueOrder.clear()
        queueOrder.addAll(sorted)
    }

    private fun nextTrackIndex(): Int? {
        if (tracks.isEmpty()) return null
        val order = if (queueOrder.isEmpty()) tracks.indices.toList() else queueOrder
        val position = order.indexOf(currentIndex)
        return if (position < 0) order.firstOrNull() else order[(position + 1) % order.size]
    }

    private fun previousTrackIndex(): Int? {
        if (tracks.isEmpty()) return null
        val order = if (queueOrder.isEmpty()) tracks.indices.toList() else queueOrder
        val position = order.indexOf(currentIndex)
        return if (position < 0) order.firstOrNull() else order[(position - 1 + order.size) % order.size]
    }

    private fun playIndex(index: Int, source: String = "select/previous") {
        if (index !in tracks.indices) return
        val track = tracks[index]
        if (!requestAudioFocus()) {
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

    private fun createPlaybackNotificationChannel() {
        val channel = NotificationChannel(notificationChannelId, "SonicMix 正在播放", NotificationManager.IMPORTANCE_LOW)
        channel.description = "显示当前播放曲目与播放控制"
        channel.setShowBadge(false)
        channel.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun contentPendingIntent(): PendingIntent {
        val launchIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(ctx, 0, launchIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun actionPendingIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, requestCode,
            Intent(action).setPackage(ctx.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    // ---- MediaSession：系统控制中心 / 锁屏 / 耳机按键 都从这里接入 ----
    private fun setupMediaSession() {
        val session = MediaSession(ctx, "SonicMixSession")
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { if (!isPlaying) togglePlayback() }
            override fun onPause() { if (isPlaying) togglePlayback() }
            override fun onStop() { if (isPlaying) togglePlayback() }
            override fun onSkipToNext() = nextAction()
            override fun onSkipToPrevious() = previousAction()
            override fun onSeekTo(pos: Long) = seekToPosition(pos)
        }, handler)
        session.setSessionActivity(contentPendingIntent())
        mediaSession = session
    }

    private fun currentArtwork(track: Track): Bitmap? =
        if (artworkTrackId == track.id) artworkBitmap else null

    private fun buildMetadata(track: Track): MediaMetadata {
        val builder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, track.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, track.artist)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, track.durationMs)
        currentArtwork(track)?.let {
            builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it)
            builder.putBitmap(MediaMetadata.METADATA_KEY_ART, it)
        }
        return builder.build()
    }

    private fun updatePlaybackState() {
        val session = mediaSession ?: return
        val track = tracks.getOrNull(currentIndex)
        val state = when {
            track == null -> PlaybackState.STATE_NONE
            isPlaying -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        }
        val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SEEK_TO
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(state, positionMs.coerceAtLeast(0L), if (isPlaying) 1f else 0f, SystemClock.elapsedRealtime())
                .build()
        )
    }

    /**
     * 把"当前曲目 / 播放状态 / 进度 / 封面"同步给 MediaSession 和通知。
     * 每 200ms 由 tick 调用一次，只有真的变了才会重建通知。
     */
    private fun syncMedia(forceState: Boolean = false) {
        val session = mediaSession ?: return
        val track = tracks.getOrNull(currentIndex) ?: return
        val art = currentArtwork(track)
        val trackChanged = track.id != syncedTrackId
        val playingChanged = isPlaying != syncedPlaying
        val artChanged = art !== syncedArt
        val now = SystemClock.elapsedRealtime()
        if (!session.isActive) session.isActive = true
        if (trackChanged || artChanged) session.setMetadata(buildMetadata(track))
        if (forceState || trackChanged || playingChanged || (isPlaying && now - lastStateSyncAt >= 3_000L)) {
            updatePlaybackState()
            lastStateSyncAt = now
        }
        if (trackChanged || playingChanged || artChanged) refreshPlaybackNotification(track)
        syncedTrackId = track.id
        syncedPlaying = isPlaying
        syncedArt = art
    }

    private fun buildPlaybackNotification(track: Track): Notification {
        val session = mediaSession
        fun action(iconRes: Int, title: String, action: String, code: Int) =
            Notification.Action.Builder(Icon.createWithResource(ctx, iconRes), title, actionPendingIntent(action, code)).build()
        val builder = Notification.Builder(ctx, notificationChannelId)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(track.title)
            .setContentText(track.artist)
            .setContentIntent(contentPendingIntent())
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(isPlaying)
            .setShowWhen(false)
            .addAction(action(android.R.drawable.ic_media_previous, "上一首", ACTION_PREVIOUS, 1))
            .addAction(
                if (isPlaying) action(android.R.drawable.ic_media_pause, "暂停", ACTION_TOGGLE, 2)
                else action(android.R.drawable.ic_media_play, "播放", ACTION_TOGGLE, 2)
            )
            .addAction(action(android.R.drawable.ic_media_next, "下一首", ACTION_NEXT, 3))
        currentArtwork(track)?.let { builder.setLargeIcon(it) }
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        val style = Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2)
        if (session != null) style.setMediaSession(session.sessionToken)
        builder.setStyle(style)
        return builder.build()
    }

    private fun refreshPlaybackNotification(track: Track?) {
        if (track == null) return
        val notification = buildPlaybackNotification(track)
        PlaybackService.latestNotification = notification
        if (!playbackServiceStarted) {
            playbackServiceStarted = runCatching {
                ContextCompat.startForegroundService(ctx, Intent(ctx, PlaybackService::class.java))
            }.onFailure { Log.w("SonicMixTrack", "start PlaybackService failed: ${it.message}") }.isSuccess
        } else {
            PlaybackService.updateNotification(notification, isPlaying)
        }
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

    fun togglePlayback() {
        if (currentIndex !in tracks.indices) {
            if (tracks.isNotEmpty()) playIndex(0)
            return
        }
        if (isPlaying) updatePlaybackPosition()
        val resume = !isPlaying
        if (resume && !requestAudioFocus()) {
            status = "无法获得音频焦点"
            return
        }
        if (resume) focusWasPlaying = false
        isPlaying = resume
        if (resume) positionAnchorFrames = (NativeAudio.nativeGetOutputFrames() - NativeAudio.nativeGetOutputLatencyFrames()).coerceAtLeast(0L)
        positionBaseMs = positionMs
        NativeAudio.nativeSetPaused(!isPlaying)
        lastClock = if (isPlaying) SystemClock.elapsedRealtime() else 0L
        status = if (isPlaying) "继续播放" else "已暂停"
        syncMedia(forceState = true)
        publishPlayerState()
        refreshPlaybackNotification(tracks.getOrNull(currentIndex))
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

    fun seekToPosition(targetMs: Long) {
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
                publishPlayerState()
                status = "已跳转至 " + (target / 1000L) + " 秒"
                Log.i("SonicMixSeek", "complete id=$requestId targetMs=$target t=${SystemClock.elapsedRealtime()} outputFrames=${NativeAudio.nativeGetOutputFrames()} playing=$isPlaying mixing=$isMixing crossfade=$crossfadeValue")
            } else {
                status = "跳转失败，请重试"
                Log.w("SonicMixSeek", "failed id=$requestId targetMs=$target")
            }
        }
    }

    fun setManualCrossfade(value: Float) {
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

    fun nextAction() {
        nextTrackIndex()?.let { next ->
            Log.i("SonicMixTrack", "manual-next -> playIndex($next)")
            playIndex(next, "manual-next")
        }
    }

    fun previousAction() {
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

    private fun requestAudioFocus(): Boolean {
        val manager = audioManager ?: return false
        return if (Build.VERSION.SDK_INT >= 26) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusListener, handler)
                .setAcceptsDelayedFocusGain(false)
                .build()
            audioFocusRequest = request
            manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            manager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) ==
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonAudioFocus() {
        val manager = audioManager ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            audioFocusRequest?.let { manager.abandonAudioFocusRequest(it) }
            audioFocusRequest = null
        } else {
            @Suppress("DEPRECATION")
            manager.abandonAudioFocus(focusListener)
        }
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

    fun setAutoMix(enabled: Boolean) {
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
            queue = queueOrder.mapNotNull { tracks.getOrNull(it) }.ifEmpty { tracks.toList() },
            index = currentIndex
        )
    }

    fun setStatusText(text: String) { status = text; publishPlayerState() }

    fun onNotificationPermissionGranted() {
        tracks.getOrNull(currentIndex)?.let { refreshPlaybackNotification(it) }
    }

    /** 只在服务被关闭（划掉任务且未在播放）时调用。 */
    fun release() {
        handler.removeCallbacks(tick)
        if (controlReceiverRegistered) { ctx.unregisterReceiver(controlReceiver); controlReceiverRegistered = false }
        if (noisyReceiverRegistered) { ctx.unregisterReceiver(noisyReceiver); noisyReceiverRegistered = false }
        audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
        abandonAudioFocus()
        mediaSession?.let { it.isActive = false; it.release() }
        mediaSession = null
        PlaybackService.latestNotification = null
        NotificationManagerCompat.from(ctx).cancel(playbackNotificationId)
        playbackServiceStarted = false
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

private const val ACTION_PREVIOUS = "com.sonicmix.action.PREVIOUS"
private const val ACTION_TOGGLE = "com.sonicmix.action.TOGGLE"
private const val ACTION_NEXT = "com.sonicmix.action.NEXT"
