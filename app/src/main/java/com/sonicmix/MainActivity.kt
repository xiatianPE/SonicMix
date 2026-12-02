package com.sonicmix

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

/**
 * 只负责界面和权限。播放引擎、MediaSession、通知都在 [PlaybackController]（由 [PlaybackService] 保活），
 * 所以这个 Activity 被销毁、重建，音乐都不会被打断。
 */
class MainActivity : ComponentActivity() {
    private lateinit var controller: PlaybackController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        controller = PlaybackController.get(this)
        setContent {
            val c = controller
            val currentTrack by c.playbackViewModel.currentTrack.collectAsState()
            val stateCurrentIndex by c.playbackViewModel.currentIndex.collectAsState()
            val currentDurationMs by c.playbackViewModel.durationMs.collectAsState()
            val currentProgressMs by c.playbackViewModel.progressMs.collectAsState()
            val currentProgressOriginMs by c.playbackViewModel.progressOriginMs.collectAsState()
            com.sonicmix.ui.SonicMixPlayerUi(
                tracks = c.tracks.toList(),
                currentIndex = stateCurrentIndex,
                currentSong = currentTrack,
                currentDurationMs = currentDurationMs,
                isPlaying = c.isPlaying,
                isMixing = c.isMixing,
                positionMs = currentProgressMs,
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
        requestPermissions()
    }

    private fun requestPermissions() {
        val audio = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
                    else Manifest.permission.READ_EXTERNAL_STORAGE
        val needNotification = Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (checkSelfPermission(audio) == PackageManager.PERMISSION_GRANTED) {
            if (controller.tracks.isEmpty()) controller.scanMusic()
            if (needNotification) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        } else if (needNotification) {
            // 结果顺序与请求顺序一致：第 0 个是音频权限
            requestPermissions(arrayOf(audio, Manifest.permission.POST_NOTIFICATIONS), 100)
        } else {
            requestPermissions(arrayOf(audio), 100)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when {
            requestCode == 100 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED -> {
                controller.scanMusic()
                if (grantResults.getOrNull(1) == PackageManager.PERMISSION_GRANTED) controller.onNotificationPermissionGranted()
            }
            requestCode == 100 -> controller.setStatusText("没有音乐读取权限")
            requestCode == 101 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED ->
                controller.onNotificationPermissionGranted()
        }
    }
}
