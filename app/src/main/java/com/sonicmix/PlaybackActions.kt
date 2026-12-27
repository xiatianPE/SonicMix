package com.sonicmix

/**
 * Commands exposed to the Activity by PlaybackService.
 * UI code depends on this contract rather than the playback engine implementation.
 */
interface PlaybackActions {
    fun scanMusic()
    /** 静默同步系统媒体库的改动（标签、封面、新增、删除），不打断播放。 */
    fun refreshLibrary()
    fun archiveMusic(destinationTreeUri: String)
    fun analyzeBpm()
    fun selectTrack(index: Int)
    fun playPlaylist(indices: List<Int>)
    /** 播放队列里的某一首：保持队列顺序不变。 */
    fun playQueueItem(index: Int)
    /** 拖动排序：位置是队列（displayOrder）内的下标，只允许调整当前曲目之后的部分。 */
    fun moveQueueItem(fromPosition: Int, toPosition: Int)
    /** 清除当前曲目之后的待播队列。 */
    fun clearUpcomingQueue()
    /** 插到当前曲目后面。 */
    fun playNext(trackId: Long)
    /** 移到队列末尾。 */
    fun addToQueue(trackId: Long)
    /** 文件已删除：从曲库和队列里移除。 */
    fun removeTrack(trackId: Long)
    fun setPlaybackMode(mode: PlaybackMode)
    fun previousAction()
    fun seekToPosition(targetMs: Long)
    fun setManualCrossfade(value: Float)
    fun updateManualCrossfadeSeconds(seconds: Int)
    fun setManualDeckEq(deck: Int, band: Int, db: Float)
    fun setManualFadeTiming(fadeOutStart: Float, fadeInStart: Float, fadeOutEnd: Float, fadeInEnd: Float)
    fun setManualSpeedSettings(deckIndex: Int, amountPercent: Float, start: Float, curve: Float)
    fun triggerManualTransition()
    fun setTransitionSeconds(seconds: Int)
    fun nextAction()
    fun togglePlayback()
    fun retryAudioOutput()
    fun setAutoMix(enabled: Boolean)
    fun hasTracks(): Boolean
    fun onNotificationPermissionGranted()
    fun setStatusText(text: String)
}
