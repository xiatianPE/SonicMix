package com.sonicmix

import androidx.lifecycle.ViewModel
import com.sonicmix.library.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Holds the track currently presented by the player UI.
 * The Oboe/MediaCodec playback engine remains owned by MainActivity.
 */
class PlaybackViewModel : ViewModel() {
    private val _currentSong = MutableStateFlow<Track?>(null)
    val currentSong: StateFlow<Track?> = _currentSong.asStateFlow()

    fun setCurrentSong(song: Track?) {
        _currentSong.value = song
    }
}
