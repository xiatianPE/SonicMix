package com.sonicmix.library

import android.net.Uri

data class Track(
    val id: Long,
    val title: String,
    val artist: String,
    val uri: Uri,
    val durationMs: Long,
    val albumArtUri: Uri?,
    val filePath: String = uri.toString(),
    val fileSizeBytes: Long = 0L,
    val bitrate: Long = 0L,
    val modifiedTimeSec: Long = 0L,
    val album: String = "",
    val replayGainTrackDb: Float? = null,
    val replayGainAlbumDb: Float? = null,
    val replayGainTrackPeak: Float? = null,
    val replayGainAlbumPeak: Float? = null,
    val soundCheckGainDb: Float? = null,
    val soundCheckPeak: Float? = null,
    /** MediaStore album identity; album titles alone are not unique. */
    val albumId: Long = 0L,
    /** 1-based position within the album, when MediaStore has it. */
    val trackNumber: Int = 0,
    /** Normalized genre tags from MediaStore or embedded metadata. */
    val genres: List<String> = emptyList()
) {
    fun bpmCacheKey(): String = "$filePath|$modifiedTimeSec"

    override fun toString(): String = "$title · $artist"
}
