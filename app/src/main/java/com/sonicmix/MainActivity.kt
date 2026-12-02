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
    private var controller: PlaybackController? = null
    private var playerState: StateFlow<PlayerState>? = null
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val localBinder = service as? PlaybackService.LocalBinder ?: return
            controller = localBinder.getController()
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
        // Activity 位于前台时启动服务；Service 会在 onStartCommand 立即 startForeground。
        ContextCompat.startForegroundService(this, Intent(this, PlaybackService::class.java))
        bound = bindService(Intent(this, PlaybackService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    private fun renderPlayer() {
        val c = controller ?: return
        val serviceState = playerState ?: return
        setContent {
            val state by serviceState.collectAsState()
            val currentProgressOriginMs by c.playbackViewModel.progressOriginMs.collectAsState()
            com.sonicmix.ui.SonicMixPlayerUi(
                tracks = c.tracks.toList(),
                currentIndex = state.index,
                currentSong = state.currentTrack,
                currentDurationMs = state.durationMs,
                isPlaying = state.isPlaying,
                isMixing = c.isMixing,
                positionMs = state.positionMs,
                deckBPositionMs = c.deckBPositionMs,
                transitionSeconds = c.transitionSeconds,
                crossfadeValue = c.crossfadeValue,
                hasDeckB = c.hasNext(),
                status = c.status,
                bpmById = c.bpmById.toMap(),
                bpmAnalyzing = c.bpmAnalyzing.toMap(),
                smartDjEnabled = c.smartDJEnabled,
                autoMixEnabled = c.autoMixEnabled,
                activeDeck = c.activeDeck,
                displayOrder = c.queueOrder.toList(),
                onToggleSmartDJ = c::setSmartDJ,
                onSelect = c::selectTrack,
                onPrevious = c::previousAction,
                onSeek = { targetMs -> c.seekToPosition(targetMs + currentProgressOriginMs) },
                onCrossfadeChange = c::setManualCrossfade,
                onTransitionSecondsChange = { c.transitionSeconds = it.coerceIn(2, 16).let { value -> (value / 2) * 2 } },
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
            if (c.tracks.isEmpty()) c.scanMusic()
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
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_AUDIO = 100
        private const val REQUEST_NOTIFICATIONS = 101
    }
}
