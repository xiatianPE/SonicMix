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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.StateFlow

/**
 * Activity 只绑定 PlaybackService，显示状态并发送播放命令。
 * Activity 销毁/旋转时解绑，不会释放 Service 持有的播放引擎。
 */
class MainActivity : ComponentActivity() {
    private var controller: PlaybackActions? = null
    private var playerState: StateFlow<PlayerState>? = null
    private var bound = false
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
            requestPermissionsIfNeeded()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            controller = null
            playerState = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        // Activity 位于前台时启动服务；Service 会尽快调用 startForeground。
        // startForegroundService 本身若被系统拒绝，则进行有限次数重试。
        startPlaybackService()
        bound = bindService(Intent(this, PlaybackService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    private fun renderPlayer() {
        val c = controller ?: return
        val serviceState = playerState ?: return
        setContent {
            val state by serviceState.collectAsState()
            com.sonicmix.ui.SonicMixPlayerUi(
                tracks = state.tracks,
                currentIndex = state.index,
                currentSong = state.currentTrack,
                currentDurationMs = state.durationMs,
                isPlaying = state.isPlaying,
                isMixing = state.isMixing,
                positionMs = state.positionMs,
                deckBPositionMs = state.deckBPositionMs,
                transitionSeconds = state.transitionSeconds,
                crossfadeValue = state.crossfadeValue,
                hasDeckB = state.hasDeckB,
                status = state.status,
                bpmById = state.bpmById,
                bpmAnalyzing = state.bpmAnalyzing,
                smartDjEnabled = state.smartDjEnabled,
                autoMixEnabled = state.autoMixEnabled,
                activeDeck = state.activeDeck,
                displayOrder = state.displayOrder,
                onToggleSmartDJ = c::setSmartDJ,
                onSelect = c::selectTrack,
                onPlayPlaylist = c::playPlaylist,
                onPrevious = c::previousAction,
                onSeek = { targetMs -> c.seekToPosition(targetMs + state.progressOriginMs) },
                onCrossfadeChange = c::setManualCrossfade,
                onTransitionSecondsChange = c::setTransitionSeconds,
                onNext = c::nextAction,
                onTogglePlayback = c::togglePlayback,
                onAutoMixChange = c::setAutoMix,
                onRefresh = c::scanMusic,
            )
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
                    c.scanMusic()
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
