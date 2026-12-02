package com.sonicmix

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.pm.PackageManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.util.Log
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.ViewModelProvider
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.palette.graphics.Palette
import coil.compose.AsyncImage
import com.sonicmix.audio.NativeAudio
import com.sonicmix.library.MusicScanner
import com.sonicmix.library.Track
import com.sonicmix.playback.MediaCodecDeck
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

class MainActivity : ComponentActivity() {
    private lateinit var playbackViewModel: PlaybackViewModel
    private var notificationPermissionRequested = false
    private val notificationChannelId = "sonicmix_playback"
    private val playbackNotificationId = 4101
    private lateinit var playbackViewModel: PlaybackViewModel
    private val tracks = mutableStateListOf<Track>()
    private val queueOrder = mutableStateListOf<Int>()
    private val bpmById = mutableStateMapOf<Long, Int>()
    private val bpmAnalyzing = mutableStateMapOf<Long, Boolean>()
    private var smartDJEnabled by mutableStateOf(false)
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
    private val bpmPrefs by lazy { getSharedPreferences("sonicmix_bpm_cache", MODE_PRIVATE) }
    private var currentIndex by mutableIntStateOf(-1)
    private var isPlaying by mutableStateOf(false)
    private var isMixing by mutableStateOf(false)
    private var status by mutableStateOf("正在整理本地音乐…")
    private var positionMs by mutableLongStateOf(0L)
    private var deckBPositionMs by mutableLongStateOf(0L)
    private var positionBaseMs by mutableLongStateOf(0L)
    private var positionAnchorFrames by mutableLongStateOf(0L)
    private var mixTargetAnchorFrames by mutableLongStateOf(0L)
    private var transitionSeconds by mutableIntStateOf(4)
    private var crossfadeValue by mutableFloatStateOf(0f)
    private var manualOverrideForTrack = false
    private var accent by mutableStateOf(Color(0xFF6D5CE8))
    private var engineStarted = false
    private var playRequestId = 0
    private var seekRequestId = 0
    private var activeDeck = 0
    private var mixTargetDeck = 1
    private var mixStartPosition = 0L
    private var mixDurationMs = 4_000L
    private var mixStartPositionBase = 0L
    private var lastClock = 0L
    private var mixCompleted = false
    private var autoMixEnabled by mutableStateOf(true)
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
                    if (fraction >= 1f) finishMix()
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
            handler.postDelayed(this, 200L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        deckA = MediaCodecDeck(this, 0) { error ->
            if (error != null) runOnUiThread { status = "解码错误：$error" }
        }
        deckB = MediaCodecDeck(this, 1) { error ->
            if (error != null) runOnUiThread { status = "解码错误：$error" }
        }
        playbackViewModel = ViewModelProvider(this)[PlaybackViewModel::class.java]
        createPlaybackNotificationChannel()
        setContent {
            val currentTrack by playbackViewModel.currentTrack.collectAsState()
            val stateCurrentIndex by playbackViewModel.currentIndex.collectAsState()
            val currentDurationMs by playbackViewModel.durationMs.collectAsState()
            val currentProgressMs by playbackViewModel.progressMs.collectAsState()
            val currentProgressOriginMs by playbackViewModel.progressOriginMs.collectAsState()
            com.sonicmix.ui.SonicMixPlayerUi(
                tracks = tracks.toList(),
                currentIndex = stateCurrentIndex,
                currentSong = currentTrack,
                currentDurationMs = currentDurationMs,
                isPlaying = isPlaying,
                isMixing = isMixing,
                positionMs = currentProgressMs,
                deckBPositionMs = deckBPositionMs,
                transitionSeconds = transitionSeconds,
                crossfadeValue = crossfadeValue,
                hasDeckB = tracks.size > 1 && nextTrackIndex() != null,
                status = status,
                bpmById = bpmById.toMap(),
                bpmAnalyzing = bpmAnalyzing.toMap(),
                smartDjEnabled = smartDJEnabled,
                autoMixEnabled = autoMixEnabled,
                activeDeck = activeDeck,
                displayOrder = queueOrder.toList(),
                onToggleSmartDJ = ::setSmartDJ,
                onSelect = ::selectTrack,
                onPrevious = ::previousAction,
                onSeek = { targetMs -> seekToPosition(targetMs + currentProgressOriginMs) },
                onCrossfadeChange = ::setManualCrossfade,
                onTransitionSecondsChange = { transitionSeconds = it.coerceIn(2, 16).let { value -> (value / 2) * 2 } },
                onNext = { nextTrackIndex()?.let { next ->
                    Log.i("SonicMixTrack", "manual-next -> playIndex($next)")
                    playIndex(next, "manual-next")
                } },
                onTogglePlayback = ::togglePlayback,
                onAutoMixChange = {
                    autoMixEnabled = it
                    status = if (it) "AutoMix 已开启 · 将在曲目剩余 " + transitionSeconds + " 秒时自动衔接"
                             else "AutoMix 已关闭"
                },
                onRefresh = ::scanMusic,
            )
        }
        audioManager = getSystemService(AudioManager::class.java)
        val noisyFilter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(noisyReceiver, noisyFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(noisyReceiver, noisyFilter)
        }
        noisyReceiverRegistered = true
        audioManager?.registerAudioDeviceCallback(audioDeviceCallback, handler)
        requestAudioPermission()
        handler.post(tick)
    }

    private fun deck(index: Int) = if (index == 0) deckA else deckB

    private fun requestAudioPermission() {
        val permission = if (Build.VERSION.SDK_INT >= 33)
            Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) scanMusic()
        else requestPermissions(arrayOf(permission), 100)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            scanMusic()
        } else if (requestCode == 101) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) refreshPlaybackNotification(playbackViewModel.currentTrack.value)
        } else if (requestCode == 100) {
            status = "没有音乐读取权限"
        }
    }

    private fun scanMusic() {
        status = "正在扫描曲库…"
        activityScope.launch {
            try {
                val found = withContext(Dispatchers.IO) { MusicScanner.scan(this@MainActivity) }
                tracks.clear()
                tracks.addAll(found)
                queueOrder.clear()
                queueOrder.addAll(found.indices)
                bpmById.clear()
                bpmAnalyzing.clear()
                scheduleBpmAnalysis(found)
                status = "找到 ${found.size} 首歌曲（已去重，BPM 后台分析中）"
                if (found.isEmpty()) status = "没有找到时长达到 45 秒的音乐"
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
                            com.sonicmix.library.BpmAnalyzer.analyze(this@MainActivity, track.uri)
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

    private fun selectTrack(index: Int) {
        if (smartDJEnabled) rebuildSmartQueue(index)
        playIndex(index)
    }

    private fun setSmartDJ(enabled: Boolean) {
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
        loadPalette(track)
        refreshPlaybackNotification(track)
    }

    private fun createPlaybackNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(notificationChannelId, "SonicMix 正在播放", NotificationManager.IMPORTANCE_LOW)
            channel.description = "显示当前播放曲目"
            channel.setShowBadge(false)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun refreshPlaybackNotification(track: Track?) {
        if (track == null) return
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            if (!notificationPermissionRequested) {
                notificationPermissionRequested = true
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
            return
        }
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(this, 0, launchIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, notificationChannelId)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(track.title)
            .setContentText(track.artist)
            .setContentIntent(contentIntent)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setOnlyAlertOnce(true)
            .setOngoing(isPlaying)
            .setShowWhen(false)
            .build()
        runCatching { NotificationManagerCompat.from(this).notify(playbackNotificationId, notification) }
            .onFailure { Log.w("SonicMixTrack", "notification refresh failed: ${it.message}") }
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
        mixDurationMs = transitionSeconds * 1_000L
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
        onTrackChanged(tracks[nextIndex], nextIndex, "auto-mix", progressOriginMs = positionMs)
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

    private fun togglePlayback() {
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

    private fun seekToPosition(targetMs: Long) {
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
                status = "已跳转至 " + (target / 1000L) + " 秒"
                Log.i("SonicMixSeek", "complete id=$requestId targetMs=$target t=${SystemClock.elapsedRealtime()} outputFrames=${NativeAudio.nativeGetOutputFrames()} playing=$isPlaying mixing=$isMixing crossfade=$crossfadeValue")
            } else {
                status = "跳转失败，请重试"
                Log.w("SonicMixSeek", "failed id=$requestId targetMs=$target")
            }
        }
    }

    private fun setManualCrossfade(value: Float) {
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

    private fun previousAction() {
        if (currentIndex !in tracks.indices) return
        if (positionMs > 3_000L) seekToPosition(0L) else previousTrackIndex()?.let(::playIndex)
    }

    private fun loadPalette(track: Track) {
        Thread {
            try {
                val uri = track.albumArtUri ?: return@Thread
                val bitmap = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return@Thread
                val swatch = Palette.from(bitmap).generate().dominantSwatch
                bitmap.recycle()
                swatch?.rgb?.let { rgb ->
                    runOnUiThread { accent = Color(rgb).copy(alpha = 1f) }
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

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        if (noisyReceiverRegistered) {
            unregisterReceiver(noisyReceiver)
            noisyReceiverRegistered = false
        }
        audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
        abandonAudioFocus()
        activityScope.cancel()
        deckA.release()
        deckB.release()
        if (engineStarted) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { NativeAudio.nativeStop() }
            engineStarted = false
        }
        super.onDestroy()
    }
}

@Composable
private fun SonicMixTheme(accent: Color, content: @Composable () -> Unit) {
    val scheme = darkColorScheme(
        primary = accent,
        secondary = accent.copy(alpha = 0.78f),
        background = Color(0xFF090A12),
        surface = Color(0xFF171925),
        onSurface = Color(0xFFF4F2FA)
    )
    MaterialTheme(colorScheme = scheme, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlayerScreen(
    tracks: List<Track>,
    displayOrder: List<Int>,
    bpmById: Map<Long, Int>,
    bpmAnalyzing: Map<Long, Boolean>,
    smartDJEnabled: Boolean,
    onToggleSmartDJ: () -> Unit,
    currentIndex: Int,
    isPlaying: Boolean,
    isMixing: Boolean,
    positionMs: Long,
    status: String,
    accent: Color,
    onSelect: (Int) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onToggle: () -> Unit,
    onTestMix: () -> Unit,
    onRefresh: () -> Unit
) {
    val current = tracks.getOrNull(currentIndex)
    val progress = if (current != null && current.durationMs > 0)
        (positionMs.toFloat() / current.durationMs).coerceIn(0f, 1f) else 0f
    val animatedProgress by animateFloatAsState(progress, tween(250, easing = FastOutSlowInEasing), label = "progress")
    Box(Modifier.fillMaxSize().background(Color(0xFF080912))) {
        Box(
            Modifier.fillMaxWidth().height(480.dp).align(Alignment.TopCenter)
                .background(Brush.verticalGradient(listOf(accent.copy(alpha = 0.48f), Color(0xFF151526), Color(0xFF080912))))
                .blur(38.dp)
        )
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("SonicMix", color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.Bold)
                    Text("本地音乐 · 自动混音", color = Color.White.copy(alpha = .55f), fontSize = 10.sp, letterSpacing = 2.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(
                        selected = smartDJEnabled,
                        onClick = onToggleSmartDJ,
                        label = { Text("智能 DJ", fontSize = 11.sp) }
                    )
                    Spacer(Modifier.width(6.dp))
                    TextButton(onClick = onRefresh) { Text("刷新曲库") }
                }
            }
            if (current != null) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 18.dp).clip(RoundedCornerShape(30.dp))
                        .background(Color(0xB51C1E2C)).padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    AsyncImage(
                        model = current.albumArtUri,
                        contentDescription = "专辑封面",
                        modifier = Modifier.fillMaxWidth(.76f).aspectRatio(1f).clip(RoundedCornerShape(22.dp)),
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop
                    )
                    Spacer(Modifier.height(18.dp))
                    Text(current.title, color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(current.artist, color = Color.White.copy(alpha = .62f), fontSize = 14.sp, maxLines = 1)
                    Spacer(Modifier.height(14.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            if (isMixing) "正在对齐节拍 · 低音互换中"
                            else "${bpmById[current.id]?.let { "$it BPM" } ?: if (bpmAnalyzing[current.id] == true) "BPM 分析中" else "BPM —"} · AutoMix 就绪",
                            color = accent, fontSize = 11.sp
                        )
                        Text(formatTime(positionMs) + " / " + formatTime(current.durationMs), color = Color.White.copy(alpha = .62f), fontSize = 11.sp)
                    }
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(Color.White.copy(alpha = .12f))) {
                        Box(Modifier.fillMaxWidth(animatedProgress).fillMaxHeight().background(accent, CircleShape))
                        val zoneStart = ((current.durationMs - 16_000L).coerceAtLeast(0L).toFloat() / current.durationMs).coerceIn(0f, 1f)
                        Box(Modifier.fillMaxWidth(1f - zoneStart).fillMaxHeight().align(Alignment.CenterEnd).background(Color(0x66FFFFFF)))
                    }
                    Spacer(Modifier.height(15.dp))
                    Text(status, color = Color.White.copy(alpha = .66f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(14.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceEvenly) {
                        IconButton(onClick = onPrevious) { Icon(Icons.Default.SkipPrevious, null, tint = Color.White, modifier = Modifier.size(30.dp)) }
                        FilledIconButton(onClick = onToggle, modifier = Modifier.size(58.dp), shape = CircleShape) {
                            Icon(if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, null, modifier = Modifier.size(34.dp))
                        }
                        IconButton(onClick = onNext) { Icon(Icons.Default.SkipNext, null, tint = Color.White, modifier = Modifier.size(30.dp)) }
                        OutlinedButton(onClick = onTestMix, enabled = isPlaying && tracks.size > 1 && !isMixing) {
                            Text("立即测试过渡", fontSize = 11.sp)
                        }
                    }
                }
            } else {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Text("选择一首歌曲，开始你的 SonicMix", color = Color.White.copy(alpha = .65f))
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("接下来播放", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, modifier = Modifier.weight(1f))
                Text("${tracks.size} 首", color = Color.White.copy(alpha = .5f), fontSize = 12.sp)
            }
            LazyColumn(Modifier.weight(1f).padding(horizontal = 12.dp), contentPadding = PaddingValues(bottom = 12.dp)) {
                itemsIndexed(
                    if (displayOrder.isEmpty()) tracks.indices.toList() else displayOrder,
                    key = { _, trackIndex -> tracks[trackIndex].id }
                ) { _, index ->
                    val track = tracks[index]
                    val selected = index == currentIndex
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp))
                            .background(if (selected) accent.copy(alpha = .18f) else Color.Transparent)
                            .clickable { onSelect(index) }.padding(horizontal = 10.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AsyncImage(
                            model = track.albumArtUri,
                            contentDescription = null,
                            modifier = Modifier.size(48.dp).clip(RoundedCornerShape(10.dp)),
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(track.title, color = if (selected) accent else Color.White, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(track.artist, color = Color.White.copy(alpha = .52f), fontSize = 12.sp, maxLines = 1)
                        }
                        val bpm = bpmById[track.id]
                        Text(
                            when {
                                bpm != null -> "$bpm BPM"
                                bpmAnalyzing[track.id] == true -> "···"
                                else -> "—"
                            },
                            color = if (selected) accent else Color.White.copy(alpha = .55f),
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }
    }
}

private fun formatTime(ms: Long): String {
    val seconds = (ms / 1000L).coerceAtLeast(0L)
    return String.format(Locale.getDefault(), "%d:%02d", seconds / 60, seconds % 60)
}
