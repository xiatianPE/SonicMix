package com.sonicmix

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import com.sonicmix.library.Track
import com.sonicmix.ui.Favorites

internal const val ACTION_PREVIOUS = "com.sonicmix.action.PREVIOUS"
internal const val ACTION_TOGGLE = "com.sonicmix.action.TOGGLE"
internal const val ACTION_NEXT = "com.sonicmix.action.NEXT"
private const val CUSTOM_MODE = "com.sonicmix.custom.MODE"
private const val CUSTOM_FAVORITE = "com.sonicmix.custom.FAVORITE"

/**
 * Owns Android's media-session metadata/state and the playback notification.
 * Playback decisions remain in PlaybackController and are supplied as callbacks.
 */
internal class PlaybackMediaSessionManager(
    context: Context,
    private val handler: Handler,
    private val currentTrack: () -> Track?,
    private val isPlaying: () -> Boolean,
    private val positionMs: () -> Long,
    private val currentArtwork: (Track) -> Bitmap?,
    private val onTogglePlayback: () -> Unit,
    private val onNext: () -> Unit,
    private val onPrevious: () -> Unit,
    private val onSeek: (Long) -> Unit,
    private val playbackMode: () -> PlaybackMode,
    private val onCycleMode: () -> Unit
) {
    private val appContext = context.applicationContext
    private val channelId = PlaybackService.CHANNEL_ID
    private var mediaSession: MediaSession? = null
    private var syncedTrackId = Long.MIN_VALUE
    private var syncedPlaying = false
    private var syncedArt: Bitmap? = null
    private var lastStateSyncAt = 0L

    init {
        createNotificationChannel()
        createMediaSession()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            channelId,
            "SonicMix 正在播放",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "显示当前播放曲目与播放控制"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        appContext.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    private fun contentPendingIntent(): PendingIntent {
        val launchIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            appContext,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun actionPendingIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getBroadcast(
            appContext,
            requestCode,
            Intent(action).setPackage(appContext.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun createMediaSession() {
        val session = MediaSession(appContext, "SonicMixSession")
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() {
                if (!isPlaying()) onTogglePlayback()
            }

            override fun onPause() {
                if (isPlaying()) onTogglePlayback()
            }

            // Preserve the existing behavior: system STOP pauses playback.
            override fun onStop() {
                if (isPlaying()) onTogglePlayback()
            }

            // 车机点歌与语音点歌
            override fun onPlayFromMediaId(mediaId: String, extras: android.os.Bundle?) =
                CarLibrary.playMediaId(appContext, mediaId)

            override fun onPlayFromSearch(query: String, extras: android.os.Bundle?) =
                CarLibrary.playSearch(appContext, query)

            override fun onSkipToNext() = onNext()
            override fun onSkipToPrevious() = onPrevious()
            override fun onSeekTo(pos: Long) = onSeek(pos)
            override fun onCustomAction(action: String, extras: android.os.Bundle?) {
                when (action) {
                    CUSTOM_MODE -> onCycleMode()
                    CUSTOM_FAVORITE -> currentTrack()?.let { Favorites.toggle(appContext, it) }
                }
                sync(forceState = true)
                refreshNotification()
            }
        }, handler)
        session.setSessionActivity(contentPendingIntent())
        mediaSession = session
    }

    val sessionToken: MediaSession.Token?
        get() = mediaSession?.sessionToken

    /** 车机连接时调用：还没开始播放也要让会话处于可点播状态。 */
    fun prepareForBrowser() {
        val session = mediaSession ?: return
        session.isActive = true
        if (currentTrack() != null) sync(forceState = true)
        else updatePlaybackState(isPlaying(), 0L)
    }

    fun sync(forceState: Boolean = false) {
        val session = mediaSession ?: return
        val track = currentTrack() ?: return
        val art = currentArtwork(track)
        val trackChanged = track.id != syncedTrackId
        val playingNow = isPlaying()
        val playingChanged = playingNow != syncedPlaying
        val artChanged = art !== syncedArt
        val now = SystemClock.elapsedRealtime()

        if (!session.isActive) session.isActive = true
        if (trackChanged || artChanged) session.setMetadata(buildMetadata(track, art))
        if (forceState || trackChanged || playingChanged ||
            (playingNow && now - lastStateSyncAt >= 3_000L)
        ) {
            updatePlaybackState(playingNow, positionMs())
            lastStateSyncAt = now
        }
        if (trackChanged || playingChanged || artChanged) {
            refreshNotification(track, playingNow, art, session)
        }

        syncedTrackId = track.id
        syncedPlaying = playingNow
        syncedArt = art
    }

    fun refreshNotification() {
        val track = currentTrack() ?: return
        refreshNotification(track, isPlaying(), currentArtwork(track), mediaSession)
    }

    private fun buildMetadata(track: Track, artwork: Bitmap?): MediaMetadata {
        val builder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, track.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, track.artist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, track.album)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, track.durationMs)
        artwork?.let {
            builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it)
            builder.putBitmap(MediaMetadata.METADATA_KEY_ART, it)
        }
        return builder.build()
    }

    private fun updatePlaybackState(playing: Boolean, position: Long) {
        val session = mediaSession ?: return
        val state = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SEEK_TO or
            PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or PlaybackState.ACTION_PLAY_FROM_SEARCH
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                // Android 13+ 的系统媒体卡片用这两个自定义按钮填满五个位置
                .addCustomAction(CUSTOM_MODE, modeTitle(), modeIcon())
                .apply {
                    currentTrack()?.let {
                        val favorite = Favorites.contains(appContext, it)
                        addCustomAction(
                            CUSTOM_FAVORITE, if (favorite) "取消收藏" else "收藏",
                            if (favorite) R.drawable.ic_media_favorite else R.drawable.ic_media_favorite_border
                        )
                    }
                }
                .setState(
                    state,
                    position.coerceAtLeast(0L),
                    if (playing) 1f else 0f,
                    SystemClock.elapsedRealtime()
                )
                .build()
        )
    }

    private fun modeTitle(): String = when (playbackMode()) {
        PlaybackMode.SEQUENTIAL -> "顺序播放"
        PlaybackMode.REPEAT_ONE -> "单曲循环"
        PlaybackMode.SHUFFLE -> "随机播放"
        PlaybackMode.SMART_DJ -> "智能 DJ"
    }

    private fun modeIcon(): Int = when (playbackMode()) {
        PlaybackMode.SEQUENTIAL -> R.drawable.ic_media_repeat
        PlaybackMode.REPEAT_ONE -> R.drawable.ic_media_repeat_one
        PlaybackMode.SHUFFLE -> R.drawable.ic_media_shuffle
        PlaybackMode.SMART_DJ -> R.drawable.ic_media_smart
    }

    private fun buildNotification(
        track: Track,
        playing: Boolean,
        artwork: Bitmap?,
        session: MediaSession?
    ): Notification {
        fun action(iconRes: Int, title: String, action: String, code: Int) =
            Notification.Action.Builder(
                Icon.createWithResource(appContext, iconRes),
                title,
                actionPendingIntent(action, code)
            ).build()

        val builder = Notification.Builder(appContext, channelId)
            .setSmallIcon(R.drawable.ic_stat_sonicmix)
            .setContentTitle(track.title)
            .setContentText(track.artist)
            .setContentIntent(contentPendingIntent())
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(playing)
            .setShowWhen(false)
            .addAction(action(android.R.drawable.ic_media_previous, "上一首", ACTION_PREVIOUS, 1))
            .addAction(
                if (playing) action(android.R.drawable.ic_media_pause, "暂停", ACTION_TOGGLE, 2)
                else action(android.R.drawable.ic_media_play, "播放", ACTION_TOGGLE, 2)
            )
            .addAction(action(android.R.drawable.ic_media_next, "下一首", ACTION_NEXT, 3))

        artwork?.let { builder.setLargeIcon(it) }
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        val style = Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2)
        if (session != null) style.setMediaSession(session.sessionToken)
        builder.setStyle(style)
        return builder.build()
    }

    private fun refreshNotification(
        track: Track,
        playing: Boolean,
        artwork: Bitmap?,
        session: MediaSession?
    ) {
        PlaybackService.updateNotification(
            buildNotification(track, playing, artwork, session),
            playing
        )
    }

    fun release() {
        mediaSession?.let {
            it.isActive = false
            it.release()
        }
        mediaSession = null
        syncedTrackId = Long.MIN_VALUE
        syncedPlaying = false
        syncedArt = null
        lastStateSyncAt = 0L
    }
}
