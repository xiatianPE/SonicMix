package com.sonicmix

import android.content.Context
import org.json.JSONArray

/** Persists playback session; queue entries are stable MediaStore IDs. */
internal class SessionStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    data class Session(
        val currentTrackId: Long,
        val positionMs: Long,
        val queueOrder: List<Long>,
        val playbackMode: String,
        val isPlaylistQueue: Boolean,
        val autoMixEnabled: Boolean,
        val transitionSeconds: Int
    )

    fun load(): Session? {
        if (!preferences.contains(KEY_CURRENT_TRACK_ID)) return null
        val queueJson = preferences.getString(KEY_QUEUE_ORDER, null)
        val queue = if (queueJson.isNullOrBlank()) emptyList() else runCatching {
            val array = JSONArray(queueJson)
            List(array.length()) { array.getLong(it) }.distinct()
        }.getOrDefault(emptyList())
        val legacyMode = if (preferences.getBoolean(KEY_SMART_DJ_ENABLED, false)) PlaybackMode.SMART_DJ.name else PlaybackMode.SEQUENTIAL.name
        return Session(
            currentTrackId = preferences.getLong(KEY_CURRENT_TRACK_ID, INVALID_TRACK_ID),
            positionMs = preferences.getLong(KEY_POSITION_MS, 0L).coerceAtLeast(0L),
            queueOrder = queue,
            playbackMode = preferences.getString(KEY_PLAYBACK_MODE, legacyMode) ?: legacyMode,
            isPlaylistQueue = preferences.getBoolean(KEY_IS_PLAYLIST_QUEUE, false),
            autoMixEnabled = preferences.getBoolean(KEY_AUTO_MIX_ENABLED, true),
            transitionSeconds = preferences.getInt(KEY_TRANSITION_SECONDS, 4)
        )
    }

    fun save(session: Session) {
        val queueJson = JSONArray().apply { session.queueOrder.distinct().forEach { put(it) } }.toString()
        preferences.edit()
            .putLong(KEY_CURRENT_TRACK_ID, session.currentTrackId)
            .putLong(KEY_POSITION_MS, session.positionMs.coerceAtLeast(0L))
            .putString(KEY_QUEUE_ORDER, queueJson)
            .putString(KEY_PLAYBACK_MODE, session.playbackMode)
            .putBoolean(KEY_IS_PLAYLIST_QUEUE, session.isPlaylistQueue)
            .putBoolean(KEY_AUTO_MIX_ENABLED, session.autoMixEnabled)
            .putInt(KEY_TRANSITION_SECONDS, session.transitionSeconds)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "sonicmix_session"
        private const val KEY_CURRENT_TRACK_ID = "current_track_id"
        private const val KEY_POSITION_MS = "position_ms"
        private const val KEY_QUEUE_ORDER = "queue_order"
        private const val KEY_PLAYBACK_MODE = "playback_mode"
        private const val KEY_IS_PLAYLIST_QUEUE = "is_playlist_queue"
        private const val KEY_SMART_DJ_ENABLED = "smart_dj_enabled"
        private const val KEY_AUTO_MIX_ENABLED = "auto_mix_enabled"
        private const val KEY_TRANSITION_SECONDS = "transition_seconds"
        private const val INVALID_TRACK_ID = -1L
    }
}
