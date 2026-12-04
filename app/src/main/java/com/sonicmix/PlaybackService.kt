package com.sonicmix

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.flow.StateFlow

/**
 * PlaybackService 是播放引擎的生命周期所有者。
 * Activity 只通过 LocalBinder 访问控制器；解绑或重建 Activity 不会释放引擎。
 */
class PlaybackService : Service() {
    inner class LocalBinder : Binder() {
        fun getActions(): PlaybackActions = controller
        fun getPlayerState(): StateFlow<PlayerState> = playerState
    }

    private val binder = LocalBinder()
    private lateinit var controller: PlaybackController
    val playerState: StateFlow<PlayerState>
        get() = controller.playerState
    private var foreground = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var foregroundRetryAttempts = 0
    private var foregroundRetryScheduled = false
    private val foregroundRetry = Runnable {
        foregroundRetryScheduled = false
        if (!foreground) ensureForeground(latestNotification ?: fallbackNotification())
    }

    override fun onCreate() {
        super.onCreate()
        serviceInstance = this
        ensureNotificationChannel()
        // 在初始化两个解码 Deck / MediaSession 之前先提升前台，留足 Android 的 5 秒期限。
        ensureForeground(latestNotification ?: fallbackNotification())
        controller = PlaybackController.get(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService() 后尽快提升前台；曲目就绪后再替换占位通知。
        if (!foreground) ensureForeground(latestNotification ?: fallbackNotification())
        // 不自动恢复已被系统杀死的播放：当前播放位置/队列没有持久化，
        // START_STICKY 只会重建一个空控制器，反而可能造成错误的“恢复播放”假象。
        return START_NOT_STICKY
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "SonicMix 正在播放", NotificationManager.IMPORTANCE_LOW).apply {
                description = "显示当前播放曲目与播放控制"
                setShowBadge(false)
                setSound(null, null)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun promoteToForeground(notification: Notification): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foreground = true
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to promote playback service: ${t.message}", t)
            false
        }
    }

    private fun ensureForeground(notification: Notification) {
        if (foreground) return
        if (promoteToForeground(notification)) {
            foregroundRetryAttempts = 0
            foregroundRetryScheduled = false
            mainHandler.removeCallbacks(foregroundRetry)
        } else {
            scheduleForegroundRetry()
        }
    }

    private fun scheduleForegroundRetry() {
        if (foregroundRetryScheduled) return
        if (foregroundRetryAttempts >= MAX_FOREGROUND_RETRIES) {
            Log.e(TAG, "Foreground promotion retries exhausted; stopping service safely")
            stopSelf()
            return
        }
        val delay = FOREGROUND_RETRY_DELAYS_MS[
            foregroundRetryAttempts.coerceAtMost(FOREGROUND_RETRY_DELAYS_MS.lastIndex)
        ]
        foregroundRetryAttempts++
        foregroundRetryScheduled = true
        mainHandler.postDelayed(foregroundRetry, delay)
        Log.w(TAG, "Foreground promotion retry scheduled in ${delay}ms")
    }

    private fun fallbackNotification(): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("SonicMix")
            .setContentText("播放器已就绪")
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setOngoing(true)
            .build()

    private fun updatePlaybackNotification(notification: Notification, playing: Boolean) {
        latestNotification = notification
        if (playing) {
            if (foreground) {
                runCatching {
                    NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
                }.onFailure { Log.w(TAG, "Notification update unavailable: ${it.message}") }
            } else {
                ensureForeground(notification)
            }
        } else {
            // 暂停后保留媒体通知，让用户仍可从通知栏恢复播放。
            runCatching {
                NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
            }.onFailure { Log.w(TAG, "Paused notification unavailable: ${it.message}") }
            if (foreground) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_DETACH)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(false)
                }
                foreground = false
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (::controller.isInitialized) controller.saveSession()
        // 正在播放时保留 started foreground service；暂停或停止时结束服务并在 onDestroy 释放引擎。
        if (!::controller.isInitialized || !controller.isPlaying) stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(foregroundRetry)
        foregroundRetryScheduled = false
        if (::controller.isInitialized) {
            controller.saveSession()
            controller.release()
        }
        if (foreground) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        foreground = false
        latestNotification = null
        if (serviceInstance === this) serviceInstance = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SonicMixService"
        private const val MAX_FOREGROUND_RETRIES = 3
        private val FOREGROUND_RETRY_DELAYS_MS = longArrayOf(500L, 1_000L, 2_000L)
        const val NOTIFICATION_ID = 4101
        const val CHANNEL_ID = "sonicmix_playback"

        @Volatile
        var latestNotification: Notification? = null
            private set

        @Volatile
        private var serviceInstance: PlaybackService? = null

        fun updateNotification(notification: Notification, playing: Boolean) {
            latestNotification = notification
            serviceInstance?.updatePlaybackNotification(notification, playing)
        }
    }
}
