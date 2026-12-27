package com.sonicmix

import androidx.lifecycle.ViewModel
import com.sonicmix.library.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class PlaybackMode(val title: String, val subtitle: String) {
    SEQUENTIAL("顺序", "按曲库顺序播放"),
    REPEAT_ONE("单曲循环", "重复播放当前歌曲"),
    SHUFFLE("随机", "随机排列本轮歌曲"),
    SMART_DJ("智能 DJ", "根据 BPM 与节拍安排顺序")
}

/** Shared status shown when Oboe cannot restore the output stream. */
const val AUDIO_OUTPUT_UNAVAILABLE_STATUS = "音频输出不可用 · 点击重试"

/** Service 对 Activity 暴露的播放状态快照。 */
data class PlayerState(
    val currentTrack: Track? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val queue: List<Track> = emptyList(),
    val index: Int = -1,
    val tracks: List<Track> = emptyList(),
    val isMixing: Boolean = false,
    val deckBPositionMs: Long = 0L,
    val transitionSeconds: Int = 4,
    val manualCrossfadeSeconds: Int = 4,
    val manualSpeedAmountA: Float = 0f,
    val manualSpeedStartA: Float = 0f,
    val manualSpeedCurveA: Float = 1f,
    val manualSpeedAmountB: Float = 0f,
    val manualSpeedStartB: Float = 0f,
    val manualSpeedCurveB: Float = 1f,
    val eqLowA: Float = 0f, val eqMidA: Float = 0f, val eqHighA: Float = 0f,
    val eqLowB: Float = 0f, val eqMidB: Float = 0f, val eqHighB: Float = 0f,
    val fadeOutStart: Float = 0f, val fadeInStart: Float = 0f,
    val fadeOutEnd: Float = 1f, val fadeInEnd: Float = 1f,
    val manualTransitionRunning: Boolean = false,
    val crossfadeValue: Float = 0f,
    val hasDeckB: Boolean = false,
    val status: String = "",
    val bpmById: Map<Long, Int> = emptyMap(),
    val bpmAnalyzing: Map<Long, Boolean> = emptyMap(),
    val bpmAnalysisDone: Int = 0,
    val bpmAnalysisTotal: Int = 0,
    val bpmAnalysisFound: Int = 0,
    val bpmAnalysisRunning: Boolean = false,
    val playbackMode: PlaybackMode = PlaybackMode.SEQUENTIAL,
    val autoMixEnabled: Boolean = true,
    val activeDeck: Int = 0,
    val displayOrder: List<Int> = emptyList(),
    val progressOriginMs: Long = 0L,
    val loudnessDone: Int = 0,
    val loudnessTotal: Int = 0
)

class PlaybackViewModel : ViewModel() {
    private val _currentTrack = MutableStateFlow<Track?>(null)
    val currentTrack: StateFlow<Track?> = _currentTrack.asStateFlow()
    private val _currentIndex = MutableStateFlow(-1)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()
    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()
    private val _progressMs = MutableStateFlow(0L)
    val progressMs: StateFlow<Long> = _progressMs.asStateFlow()
    private val _progressOriginMs = MutableStateFlow(0L)
    val progressOriginMs: StateFlow<Long> = _progressOriginMs.asStateFlow()
    private var progressOrigin = 0L

    fun onTrackChanged(track: Track, index: Int, progressOriginMs: Long = 0L) {
        _currentTrack.value = track
        _currentIndex.value = index
        _durationMs.value = track.durationMs
        progressOrigin = progressOriginMs.coerceAtLeast(0L)
        _progressOriginMs.value = progressOrigin
        _progressMs.value = 0L
    }

    fun updateProgress(actualPositionMs: Long) {
        _progressMs.value = (actualPositionMs - progressOrigin).coerceAtLeast(0L).coerceAtMost(_durationMs.value)
    }
}
