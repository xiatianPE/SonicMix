package com.sonicmix

/**
 * Commands exposed to the Activity by PlaybackService.
 * UI code depends on this contract rather than the playback engine implementation.
 */
interface PlaybackActions {
    fun scanMusic()
    fun selectTrack(index: Int)
    fun playPlaylist(indices: List<Int>)
    fun setSmartDJ(enabled: Boolean)
    fun previousAction()
    fun seekToPosition(targetMs: Long)
    fun setManualCrossfade(value: Float)
    fun setTransitionSeconds(seconds: Int)
    fun nextAction()
    fun togglePlayback()
    fun setAutoMix(enabled: Boolean)
    fun setReplayGainEnabled(enabled: Boolean)
    fun setReplayGainMode(mode: String)
    fun setReplayGainPreamp(db: Float)
    fun hasTracks(): Boolean
    fun onNotificationPermissionGranted()
    fun setStatusText(text: String)
}
