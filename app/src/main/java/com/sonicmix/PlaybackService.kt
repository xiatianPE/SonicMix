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
import android.util.Log
import androidx.core.app.NotificationManagerCompat

/**
 * PlaybackController（Oboe/MediaCodec/MediaSession）的生命周期所有者。
 * Activity 只通过 LocalBinder 获取控制器并发送命令；解绑不会停止服务或释放引擎。
 */
class PlaybackService : Service() {
    inner class LocalBinder : Binder() {
        fun getController(): PlaybackController = controller
    }

    private val binder = LocalBinder()
    private lateinit var controller: PlaybackController
    private var foreground = false

    override fun onCreate() {
        super.onCreate()
        serviceInstance = this
        controller = PlaybackController.get(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = latestNotification ?: fallbackNotification()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foreground = true
        } catch (t: Throwable) {
            Log.w("SonicMixService", "startForeground failed: ${t.message}", t)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun fallbackNotification(): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("SonicMix")
            .setContentText("正在准备播放器")
            .setOngoing(true)
            .build()

    private fun applyNotification(notification: Notification, playing: Boolean) {
        latestNotification = notification
        if (playing) {
            try {
                if (!foreground) {
                    if (Build.VERSION.SDK_INT >= 29) {
                        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                    } else startForeground(NOTIFICATION_ID, notification)
                    foreground = true
                } else {
                    runCatching { NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification) }
                .onFailure { Log.w("SonicMixService", "notification update blocked: ${it.message}") }
                }
            } catch (t: Throwable) {
                Log.w("SonicMixService", "foreground promotion failed: ${t.message}", t)
            }
        } else {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
            if (foreground) {
                if (Build.VERSION.SDK_INT >= 24) {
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
        if (!::controller.isInitialized || !controller.isPlaying) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (::controller.isInitialized) controller.release()
        if (foreground) {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        foreground = false
        if (serviceInstance === this) serviceInstance = null
        super.onDestroy()
    }

    companion object {
        const val NOTIFICATION_ID = 4101
        const val CHANNEL_ID = "sonicmix_playback"
        @Volatile var latestNotification: Notification? = null
        @Volatile private var serviceInstance: PlaybackService? = null

        fun updateNotification(notification: Notification, playing: Boolean) {
            serviceInstance?.applyNotification(notification, playing)
        }
    }
}
