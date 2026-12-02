package com.sonicmix.ui.model

import androidx.compose.runtime.Immutable

/**
 * UI-only track model. It deliberately contains no decoder or native handles.
 */
@Immutable
data class Track(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val bpm: Int? = null,
    val key: String? = null,
)

@Immutable
data class DeckUi(
    val track: Track?,
    val positionMs: Long = 0L,
    val isActive: Boolean = false,
)

@Immutable
data class PlayerUiState(
    val tracks: List<Track> = emptyList(),
    val currentTrack: Track? = null,
    val positionMs: Long = 0L,
    val isPlaying: Boolean = false,
    val shuffle: Boolean = false,
    val repeat: Boolean = false,
    val deckA: DeckUi? = null,
    val deckB: DeckUi? = null,
    /** 0f = Deck A, 1f = Deck B. Display-only until explicitly connected. */
    val crossfade: Float = 0f,
    val autoMix: Boolean = true,
    /** Existing playback core currently uses a fixed 4-second transition. */
    val transitionSeconds: Int = 4,
    val smartDjEnabled: Boolean = false,
    val status: String = "",
)

/**
 * UI command boundary. Activity remains the owner of MediaCodecDeck, Oboe and
 * all playback lifecycle/state; Compose never touches native playback directly.
 */
interface PlayerActions {
    fun onPlayPause()
    fun onNext()
    fun onPrevious()
    fun onSeek(positionMs: Long)
    fun onTrackClick(track: Track)
    fun onToggleShuffle()
    fun onToggleRepeat()
    fun onAutoMixChange(enabled: Boolean)
    fun onCrossfadeChange(value: Float)
    fun onTransitionSecondsChange(seconds: Int)
    fun onSmartDjChange(enabled: Boolean)
}

object NoOpPlayerActions : PlayerActions {
    override fun onPlayPause() = Unit
    override fun onNext() = Unit
    override fun onPrevious() = Unit
    override fun onSeek(positionMs: Long) = Unit
    override fun onTrackClick(track: Track) = Unit
    override fun onToggleShuffle() = Unit
    override fun onToggleRepeat() = Unit
    override fun onAutoMixChange(enabled: Boolean) = Unit
    override fun onCrossfadeChange(value: Float) = Unit
    override fun onTransitionSecondsChange(seconds: Int) = Unit
    override fun onSmartDjChange(enabled: Boolean) = Unit
}
