package com.sonicmix
import androidx.lifecycle.ViewModel
import com.sonicmix.library.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
class PlaybackViewModel : ViewModel() {
    private val _currentTrack = MutableStateFlow<Track?>(null)
    val currentTrack: StateFlow<Track?> = _currentTrack.asStateFlow()
    private val _currentIndex = MutableStateFlow(-1)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()
    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()
    private val _progressMs = MutableStateFlow(0L)
    val progressMs: StateFlow<Long> = _progressMs.asStateFlow()
    private var progressOriginMs = 0L
    fun onTrackChanged(track: Track, index: Int, progressOriginMs: Long = 0L) {
        _currentTrack.value = track
        _currentIndex.value = index
        _durationMs.value = track.durationMs
        this.progressOriginMs = progressOriginMs.coerceAtLeast(0L)
        _progressMs.value = 0L
    }
    fun updateProgress(actualPositionMs: Long) {
        _progressMs.value = (actualPositionMs - progressOriginMs).coerceAtLeast(0L).coerceAtMost(_durationMs.value)
    }
}
