package com.sonicmix

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log

/**
 * 前台服务：和 [PlaybackController]（播放引擎）同生命周期。
 *  1. 以 mediaPlayback 类型把进程提升为前台，Activity 被销毁、退到后台、锁屏都不会中断播放；
 *  2. 持有那条带 MediaStyle 的通知，让系统把它识别为"正在播放"的媒体通知。
 * 通知内容由 [PlaybackController] 构建并通过 [latestNotification] 传进来。
 */
class PlaybackService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        PlaybackController.get(this) // 保证引擎在服务存活期间一直在
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 从最近任务划掉：正在播放就继续播；已暂停就收工
        val controller = PlaybackController.peek()
        if (controller == null || !controller.isPlaying) {
            controller?.release()
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = latestNotification ?: fallbackNotification()
        try {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } catch (t: Throwable) {
            Log.w("SonicMixTrack", "startForeground failed: ${t.message}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun fallbackNotification(): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("SonicMix")
            .setOngoing(true)
            .build()

    companion object {
        const val NOTIFICATION_ID = 4101
        const val CHANNEL_ID = "sonicmix_playback"
        @Volatile
        var latestNotification: Notification? = null
    }
}
