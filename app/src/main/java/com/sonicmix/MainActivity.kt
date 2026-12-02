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

/**
 * Activity 只绑定 PlaybackService 并显示状态；解绑/旋转不会释放播放引擎。
 */
class MainActivity : ComponentActivity() {
    private var controller: PlaybackController? = null
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = binder as? PlaybackService.LocalBinder ?: return
            controller = local.getController()
            bound = true
            renderPlayer()
            requestPermissionsIfNeeded()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            controller = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        startService(Intent(this, PlaybackService::class.java))
        bound = bindService(Intent(this, PlaybackService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    private fun renderPlayer() {
        val c = controller ?: return
        setContent {
            val state by c.playerState.collectAsState()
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
        val audio = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
                    else Manifest.permission.READ_EXTERNAL_STORAGE
        val needNotification = Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (checkSelfPermission(audio) == PackageManager.PERMISSION_GRANTED) {
            if (c.tracks.isEmpty()) c.scanMusic()
            if (needNotification) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        } else if (needNotification) {
            requestPermissions(arrayOf(audio, Manifest.permission.POST_NOTIFICATIONS), 100)
        } else {
            requestPermissions(arrayOf(audio), 100)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val c = controller ?: return
        when {
            requestCode == 100 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED -> {
                c.scanMusic()
                if (grantResults.getOrNull(1) == PackageManager.PERMISSION_GRANTED) c.onNotificationPermissionGranted()
            }
            requestCode == 100 -> c.setStatusText("没有音乐读取权限")
            requestCode == 101 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED ->
                c.onNotificationPermissionGranted()
        }
    }

    override fun onDestroy() {
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }
}
