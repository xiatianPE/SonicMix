package com.sonicmix.ui.model

import com.sonicmix.library.Track as LibraryTrack

/**
 * Maps the existing MediaStore library and Activity-owned playback clock into
 * immutable Compose state. The playback clock is the current app estimate;
 * this mapper does not pretend it is a hardware speaker playhead.
 */
object PlayerUiMapper {
    fun mapTrack(track: LibraryTrack, bpm: Int? = null): Track = Track(
        id = track.id,
        title = track.title,
        artist = track.artist,
        // MusicScanner currently stores album-art URI but not album title.
        album = "",
        durationMs = track.durationMs,
        bpm = bpm,
        key = null,
    )

    fun mapLibrary(
        tracks: List<LibraryTrack>,
        bpmById: Map<Long, Int>,
    ): List<Track> = tracks.map { mapTrack(it, bpmById[it.id]) }

    fun buildState(
        tracks: List<LibraryTrack>,
        bpmById: Map<Long, Int>,
        currentIndex: Int,
        positionMs: Long,
        isPlaying: Boolean,
        isMixing: Boolean,
        activeDeck: Int,
        autoMixEnabled: Boolean,
        smartDjEnabled: Boolean,
        status: String,
        crossfade: Float = if (activeDeck == 0) 0f else 1f,
    ): PlayerUiState {
        val mapped = mapLibrary(tracks, bpmById)
        val current = mapped.getOrNull(currentIndex)
        val nextIndex = if (tracks.size > 1 && currentIndex in tracks.indices) {
            (currentIndex + 1) % tracks.size
        } else {
            -1
        }
        val next = mapped.getOrNull(nextIndex)
        val deckA = if (activeDeck == 0) {
            DeckUi(current, positionMs, isActive = true)
        } else {
            DeckUi(next, 0L, isActive = false)
        }
        val deckB = if (activeDeck == 1) {
            DeckUi(current, positionMs, isActive = true)
        } else {
            DeckUi(next, 0L, isActive = false)
        }
        return PlayerUiState(
            tracks = mapped,
            currentTrack = current,
            positionMs = positionMs,
            isPlaying = isPlaying,
            deckA = deckA,
            deckB = deckB,
            crossfade = crossfade.coerceIn(0f, 1f),
            autoMix = autoMixEnabled,
            transitionSeconds = 4,
            smartDjEnabled = smartDjEnabled,
            status = status + if (isMixing) " · 正在混音" else "",
        )
    }
}
