package com.sonicmix

/**
 * Owns playback-session persistence and restoration.
 *
 * PlaybackController continues to drive periodic saves from its existing tick and supplies
 * the small playback/deck operations needed to restore a paused decoder.
 */
internal class SessionRestorer(
    private val store: SessionStore,
    private val tracks: () -> List<com.sonicmix.library.Track>,
    private val queueOrder: MutableList<Int>,
    private val playlistQueueSource: MutableList<Int>,
    private val refreshQueueSnapshots: () -> Unit,
    private val applySessionSettings: (SessionStore.Session) -> Unit,
    private val restorePausedTrack: (Int, Long) -> Unit,
    private val clearCurrentTrack: () -> Unit,
    private val updatePlaybackPosition: () -> Unit,
    private val isPlaying: () -> Boolean,
    private val currentIndex: () -> Int,
    private val positionMs: () -> Long,
    private val currentTrackId: () -> Long,
    private val queueTrackIds: () -> List<Long>,
    private val playbackMode: () -> PlaybackMode,
    private val isPlaylistQueue: () -> Boolean,
    private val autoMixEnabled: () -> Boolean,
    private val transitionSeconds: () -> Int,
) {
    private var lastSessionSaveAt = 0L

    fun isSaveDue(nowElapsedRealtime: Long): Boolean =
        nowElapsedRealtime - lastSessionSaveAt >= SESSION_SAVE_INTERVAL_MS

    fun markSaved(nowElapsedRealtime: Long) {
        lastSessionSaveAt = nowElapsedRealtime
    }

    fun restoreSessionAfterScan() {
        val session = store.load() ?: return
        applySessionSettings(session)

        val currentTracks = tracks()
        val indexById = currentTracks.indices.associateBy { currentTracks[it].id }
        val restoredQueue = session.queueOrder.mapNotNull(indexById::get).distinct()
        val restoredIndex = indexById[session.currentTrackId]
        val baseQueue = if (session.isPlaylistQueue) restoredQueue else {
            (restoredQueue + currentTracks.indices.filterNot { it in restoredQueue }).distinct()
        }
        val normalizedQueue = if (restoredIndex != null && restoredIndex !in baseQueue) {
            listOf(restoredIndex) + baseQueue
        } else baseQueue

        queueOrder.clear()
        queueOrder.addAll(if (normalizedQueue.isEmpty()) currentTracks.indices.toList() else normalizedQueue)
        playlistQueueSource.clear()
        if (session.isPlaylistQueue) playlistQueueSource.addAll(queueOrder)
        refreshQueueSnapshots()

        if (restoredIndex != null) {
            restorePaused(restoredIndex, session.positionMs)
        } else {
            clearCurrentTrack()
        }
    }

    /** Restore the saved position while the output remains paused throughout decoder startup. */
    private fun restorePaused(index: Int, savedPositionMs: Long) {
        val currentTracks = tracks()
        if (index !in currentTracks.indices) return
        val durationMs = currentTracks[index].durationMs.coerceAtLeast(0L)
        val requestedPositionMs = savedPositionMs.coerceIn(0L, durationMs)
        val safePositionMs = if (
            requestedPositionMs < 3_000L ||
            durationMs - requestedPositionMs < 2_000L
        ) 0L else requestedPositionMs
        restorePausedTrack(index, safePositionMs)
    }

    fun saveSession() {
        if (isPlaying() && currentIndex() in tracks().indices) updatePlaybackPosition()
        store.save(
            SessionStore.Session(
                currentTrackId = currentTrackId(),
                positionMs = positionMs().coerceAtLeast(0L),
                queueOrder = queueTrackIds(),
                playbackMode = playbackMode().name,
                isPlaylistQueue = isPlaylistQueue(),
                autoMixEnabled = autoMixEnabled(),
                transitionSeconds = transitionSeconds()
            )
        )
    }

    companion object {
        private const val SESSION_SAVE_INTERVAL_MS = 10_000L
    }
}
