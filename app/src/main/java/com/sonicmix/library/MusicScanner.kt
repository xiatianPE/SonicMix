package com.sonicmix.library

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.util.Locale

object MusicScanner {
    fun scan(context: Context): List<Track> {
        val replayGainDatabase = ReplayGainDatabase(context)
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.BITRATE,
            MediaStore.Audio.Media.DATE_MODIFIED
        )
        val byFingerprint = LinkedHashMap<String, Track>()
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0 AND ${MediaStore.Audio.Media.DURATION} >= ?"
        context.contentResolver.query(
            collection, projection, selection, arrayOf("45000"),
            "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val albumIdCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            fun longColumn(name: String): Int = cursor.getColumnIndex(name)
            val pathCol = longColumn(MediaStore.Audio.Media.DATA)
            val sizeCol = longColumn(MediaStore.Audio.Media.SIZE)
            val bitrateCol = longColumn(MediaStore.Audio.Media.BITRATE)
            val modifiedCol = longColumn(MediaStore.Audio.Media.DATE_MODIFIED)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val albumId = cursor.getLong(albumIdCol)
                val title = cursor.getString(titleCol)?.trim()?.ifEmpty { "Unknown" } ?: "Unknown"
                val artist = cursor.getString(artistCol)?.trim()?.ifEmpty { "Unknown artist" } ?: "Unknown artist"
                val album = cursor.getString(albumCol)?.trim().orEmpty()
                val uri = ContentUris.withAppendedId(collection, id)
                val path = if (pathCol >= 0) cursor.getString(pathCol)?.takeIf { it.isNotBlank() } ?: uri.toString() else uri.toString()
                val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                val bitrate = if (bitrateCol >= 0 && !cursor.isNull(bitrateCol)) cursor.getLong(bitrateCol) else 0L
                val modified = if (modifiedCol >= 0 && !cursor.isNull(modifiedCol)) cursor.getLong(modifiedCol) else 0L
                val duration = cursor.getLong(durationCol)
                val artUri: Uri = ContentUris.withAppendedId(
                    Uri.parse("content://media/external/audio/albumart"), albumId
                )
                val metadataTrack = Track(
                    id = id,
                    title = title,
                    artist = artist,
                    uri = uri,
                    durationMs = duration,
                    albumArtUri = artUri,
                    filePath = path,
                    fileSizeBytes = size,
                    bitrate = bitrate,
                    modifiedTimeSec = modified,
                    album = album
                )
                val replayGain = replayGainDatabase.getOrRead(metadataTrack)
                val track = metadataTrack.copy(
                    replayGainTrackDb = replayGain.trackGainDb,
                    replayGainAlbumDb = replayGain.albumGainDb,
                    replayGainTrackPeak = replayGain.trackPeak,
                    replayGainAlbumPeak = replayGain.albumPeak,
                    soundCheckGainDb = replayGain.soundCheckGainDb,
                    soundCheckPeak = replayGain.soundCheckPeak
                )
                val fingerprint = "${title.trim().lowercase(Locale.ROOT)}_${artist.trim().lowercase(Locale.ROOT)}_${duration / 2000L}"
                val existing = byFingerprint[fingerprint]
                if (existing == null || betterQuality(track, existing)) {
                    byFingerprint[fingerprint] = track
                }
            }
        }
        // MediaStore already returns rows ordered by title; LinkedHashMap preserves that order.
        return byFingerprint.values.toList()
    }

    private fun betterQuality(candidate: Track, existing: Track): Boolean {
        if (candidate.fileSizeBytes != existing.fileSizeBytes) {
            return candidate.fileSizeBytes > existing.fileSizeBytes
        }
        return candidate.bitrate > existing.bitrate
    }
}
