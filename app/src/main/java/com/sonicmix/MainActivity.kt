package com.sonicmix

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.sonicmix.ui.Splash
import com.sonicmix.ui.TrackMenuOverlay
import com.sonicmix.ui.trackMenuBackdrop
import dev.chrisbanes.haze.hazeSource
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Activity 只绑定 PlaybackService，显示状态并发送播放命令。
 * Activity 销毁/旋转时解绑，不会释放 Service 持有的播放引擎。
 */
class MainActivity : ComponentActivity() {
    private var controller: PlaybackActions? = null
    private var playerState: StateFlow<PlayerState>? = null
    private var bound = false
    private var showSplash by mutableStateOf(false)
    private val serviceStartHandler = Handler(Looper.getMainLooper())
    private var serviceStartAttempts = 0
    private val serviceStartRetry = Runnable { startPlaybackService() }

    private fun startPlaybackService() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, PlaybackService::class.java))
            serviceStartAttempts = 0
            serviceStartHandler.removeCallbacks(serviceStartRetry)
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to request playback service start (attempt ${serviceStartAttempts + 1})", t)
            if (serviceStartAttempts < MAX_SERVICE_START_RETRIES) {
                val delay = SERVICE_START_RETRY_DELAYS_MS[serviceStartAttempts.coerceAtMost(SERVICE_START_RETRY_DELAYS_MS.lastIndex)]
                serviceStartAttempts++
                serviceStartHandler.removeCallbacks(serviceStartRetry)
                serviceStartHandler.postDelayed(serviceStartRetry, delay)
            } else {
                Log.e(TAG, "Playback service start retries exhausted")
            }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val localBinder = service as? PlaybackService.LocalBinder ?: return
            controller = localBinder.getActions()
            playerState = localBinder.getPlayerState()
            bound = true
            renderPlayer()
            controller?.refreshLibrary()
            requestPermissionsIfNeeded()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            controller = null
            playerState = null
            bound = false
        }
    }

    override fun onStart() {
        super.onStart()
        // 从标签编辑器等应用切回来时同步一次
        controller?.refreshLibrary()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 只在冷启动时放开屏动画，旋转/恢复界面不重复放
        showSplash = savedInstanceState == null
        // 首帧先跟随系统明暗；进入 Compose 后由 SonicTheme 按 App 内主题设置再次校正。
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        // Activity 位于前台时启动服务；Service 会尽快调用 startForeground。
        // startForegroundService 本身若被系统拒绝，则进行有限次数重试。
        setContent {
            Box(Modifier.fillMaxSize()) {
                PlayerContent()
                if (showSplash) Splash(ready = session != null, onFinished = { showSplash = false })
            }
        }
        // 启动窗口用深色避免白闪；之后换回跟随明暗的底色
        window.setBackgroundDrawableResource(R.color.sonic_window_background)
        startPlaybackService()
        bound = bindService(Intent(this, PlaybackService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    /** 服务连上后才有值；开屏层不等它，首帧就开始画。 */
    private var session by mutableStateOf<Pair<PlaybackActions, StateFlow<PlayerState>>?>(null)

    private fun renderPlayer() {
        session = (controller ?: return) to (playerState ?: return)
    }

    @androidx.compose.runtime.Composable
    private fun PlayerContent() {
        val (c, serviceState) = session ?: return
            // 播放进度每 200ms 刷新一次。若整份 PlayerState 带着进度一起订阅，整个界面会以 5Hz 重组（这是卡顿的主因）。
            // 所以把“进度类字段”拆成独立的 State，只让真正显示进度的小组件去读取它们。
            val state by remember(serviceState) {
                serviceState.map { it.copy(positionMs = 0L, deckBPositionMs = 0L) }.distinctUntilChanged()
            }.collectAsState(initial = serviceState.value.copy(positionMs = 0L, deckBPositionMs = 0L))
            val positionState = remember(serviceState) {
                serviceState.map { it.positionMs }.distinctUntilChanged()
            }.collectAsState(initial = serviceState.value.positionMs)
            val deckBPositionState = remember(serviceState) {
                serviceState.map { it.deckBPositionMs }.distinctUntilChanged()
            }.collectAsState(initial = serviceState.value.deckBPositionMs)
            // 歌词页播放键单独订阅播放/暂停状态，避免被进度快照的 distinctUntilChanged 链路影响。
            val lyricPlaybackState = remember(serviceState) {
                serviceState.map { it.isPlaying }.distinctUntilChanged()
            }.collectAsState(initial = serviceState.value.isPlaying)
            val positionProvider = remember(positionState) { { positionState.value } }
            val deckBPositionProvider = remember(deckBPositionState) { { deckBPositionState.value } }
            // 记下当前封面，供下次开屏使用
            androidx.compose.runtime.LaunchedEffect(state.currentTrack?.id) {
                state.currentTrack?.let { com.sonicmix.ui.SplashPrefs.setCover(this@MainActivity, it.albumArtUri) }
            }
            CompositionLocalProvider(com.sonicmix.ui.LocalPlaybackActions provides c) {
            Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().trackMenuBackdrop().hazeSource(com.sonicmix.ui.TrackMenuHaze)) {
            com.sonicmix.ui.SonicMixPlayerUi(
                tracks = state.tracks,
                currentIndex = state.index,
                currentSong = state.currentTrack,
                currentDurationMs = state.durationMs,
                loudnessDone = state.loudnessDone,
                loudnessTotal = state.loudnessTotal,
                isPlaying = state.isPlaying,
                lyricPlaybackState = lyricPlaybackState,
                isMixing = state.isMixing,
                positionMs = positionProvider,
                deckBPositionMs = deckBPositionProvider,
                transitionSeconds = state.transitionSeconds,
                manualCrossfadeSeconds = state.manualCrossfadeSeconds,
                manualSpeedAmountA = state.manualSpeedAmountA,
                manualSpeedStartA = state.manualSpeedStartA,
                manualSpeedCurveA = state.manualSpeedCurveA,
                manualSpeedAmountB = state.manualSpeedAmountB,
                manualSpeedStartB = state.manualSpeedStartB,
                manualSpeedCurveB = state.manualSpeedCurveB,
                eqLowA = state.eqLowA, eqMidA = state.eqMidA, eqHighA = state.eqHighA,
                eqLowB = state.eqLowB, eqMidB = state.eqMidB, eqHighB = state.eqHighB,
                fadeOutStart = state.fadeOutStart, fadeInStart = state.fadeInStart,
                fadeOutEnd = state.fadeOutEnd, fadeInEnd = state.fadeInEnd,
                onManualEqChange = c::setManualDeckEq,
                onManualFadeTimingChange = c::setManualFadeTiming,
                onManualSpeedSettingsChange = c::setManualSpeedSettings,
                manualTransitionRunning = state.manualTransitionRunning,
                crossfadeValue = state.crossfadeValue,
                hasDeckB = state.hasDeckB,
                status = state.status,
                bpmById = state.bpmById,
                bpmAnalyzing = state.bpmAnalyzing,
                bpmAnalysisDone = state.bpmAnalysisDone,
                bpmAnalysisTotal = state.bpmAnalysisTotal,
                bpmAnalysisFound = state.bpmAnalysisFound,
                bpmAnalysisRunning = state.bpmAnalysisRunning,
                playbackMode = state.playbackMode,
                autoMixEnabled = state.autoMixEnabled,
                activeDeck = state.activeDeck,
                displayOrder = state.displayOrder,
                onPlaybackModeChange = c::setPlaybackMode,
                onSelect = c::selectTrack,
                onPlayPlaylist = c::playPlaylist,
                onPlayQueueItem = c::playQueueItem,
                onMoveQueueItem = c::moveQueueItem,
                onClearQueue = c::clearUpcomingQueue,
                onPrevious = c::previousAction,
                // 界面上的进度本身就是歌曲内的绝对位置，跳转目标不能再叠加 progressOriginMs
                onSeek = { targetMs -> c.seekToPosition(targetMs) },
                onCrossfadeChange = c::setManualCrossfade,
                onTriggerManualTransition = c::triggerManualTransition,
                onManualCrossfadeSecondsChange = c::updateManualCrossfadeSeconds,
                onTransitionSecondsChange = c::setTransitionSeconds,
                onNext = c::nextAction,
                onTogglePlayback = c::togglePlayback,
                onAutoMixChange = c::setAutoMix,
                onRetryAudioOutput = c::retryAudioOutput,
                onRefresh = c::scanMusic,
                onAnalyzeBpm = c::analyzeBpm,
                onArchiveMusic = c::archiveMusic,
            )
            }
            TrackMenuOverlay()
            }
            }
    }

    private fun requestPermissionsIfNeeded() {
        val c = controller ?: return
        val audioPermission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
            else Manifest.permission.READ_EXTERNAL_STORAGE
        val needsNotifications = Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

        if (checkSelfPermission(audioPermission) == PackageManager.PERMISSION_GRANTED) {
            if (!c.hasTracks()) c.scanMusic()
            if (needsNotifications) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        } else {
            val requested = if (needsNotifications) arrayOf(audioPermission, Manifest.permission.POST_NOTIFICATIONS)
                else arrayOf(audioPermission)
            requestPermissions(requested, REQUEST_AUDIO)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val c = controller ?: return
        when (requestCode) {
            REQUEST_AUDIO -> {
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                    if (!c.hasTracks()) c.scanMusic()
                    if (grantResults.getOrNull(1) == PackageManager.PERMISSION_GRANTED) c.onNotificationPermissionGranted()
                } else {
                    c.setStatusText("没有音乐读取权限")
                }
            }
            REQUEST_NOTIFICATIONS -> {
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) c.onNotificationPermissionGranted()
            }
        }
    }

    override fun onDestroy() {
        serviceStartHandler.removeCallbacks(serviceStartRetry)
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SonicMixActivity"
        private const val REQUEST_AUDIO = 100
        private const val REQUEST_NOTIFICATIONS = 101
        private const val MAX_SERVICE_START_RETRIES = 3
        private val SERVICE_START_RETRY_DELAYS_MS = longArrayOf(500L, 1_000L, 2_000L)
    }
}
