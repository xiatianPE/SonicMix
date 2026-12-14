package com.sonicmix

/**
 * Commands exposed to the Activity by PlaybackService.
 * UI code depends on this contract rather than the playback engine implementation.
 */
interface PlaybackActions {
    fun scanMusic()
    fun analyzeBpm()
    fun selectTrack(index: Int)
    fun playPlaylist(indices: List<Int>)
    fun setPlaybackMode(mode: PlaybackMode)
    fun previousAction()
    fun seekToPosition(targetMs: Long)
    fun setManualCrossfade(value: Float)
    fun setTransitionSeconds(seconds: Int)
    fun nextAction()
    fun togglePlayback()
    fun retryAudioOutput()
    fun setAutoMix(enabled: Boolean)
    fun hasTracks(): Boolean
    fun onNotificationPermissionGranted()
    fun setStatusText(text: String)
}
