package com.sonicmix.library

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.util.Locale

object MusicScanner {
    private const val SETTINGS = "sonicmix_library_settings"
    private const val KEY_FOLDERS = "scan_folders"
    private const val KEY_INCLUDE_SHORT = "include_short_audio"

    fun scan(context: Context): List<Track> {
        val preferences = context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)
        val includedFolders = preferences.getStringSet(KEY_FOLDERS, emptySet())
            .orEmpty()
            .map(::normalizeFolder)
            .filter(String::isNotBlank)
        val minimumDurationMs = if (preferences.getBoolean(KEY_INCLUDE_SHORT, false)) 0L else 45_000L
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
            MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.TRACK
        )
        val byFingerprint = LinkedHashMap<String, Track>()
        // 部分设备不会把 WAV 标记为 IS_MUSIC，显式放行 WAV MIME 类型。
        val selection = "(${MediaStore.Audio.Media.IS_MUSIC} != 0 OR ${MediaStore.Audio.Media.MIME_TYPE} IN ('audio/wav', 'audio/x-wav')) AND ${MediaStore.Audio.Media.DURATION} >= ?"
        val cursor = context.contentResolver.query(
            collection, projection, selection, arrayOf(minimumDurationMs.toString()),
            "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"
        ) ?: throw IllegalStateException("系统媒体库查询失败，请检查音乐读取权限后重试")
        cursor.use { cursor ->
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
            val trackNumberCol = longColumn(MediaStore.Audio.Media.TRACK)
            val mimeTypeCol = longColumn(MediaStore.Audio.Media.MIME_TYPE)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val albumId = cursor.getLong(albumIdCol)
                val mediaTitle = cursor.getString(titleCol)?.trim().orEmpty()
                val mediaArtist = cursor.getString(artistCol)?.trim()
                    ?.takeUnless { it.isEmpty() || it == MediaStore.UNKNOWN_STRING }.orEmpty()
                val mediaAlbum = cursor.getString(albumCol)?.trim().orEmpty()
                val uri = ContentUris.withAppendedId(collection, id)
                val path = if (pathCol >= 0) cursor.getString(pathCol)?.takeIf { it.isNotBlank() } ?: uri.toString() else uri.toString()
                if (includedFolders.isNotEmpty() && includedFolders.none { folder ->
                    path.startsWith(folder, ignoreCase = true)
                }) continue
                val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                val bitrate = if (bitrateCol >= 0 && !cursor.isNull(bitrateCol)) cursor.getLong(bitrateCol) else 0L
                val modified = if (modifiedCol >= 0 && !cursor.isNull(modifiedCol)) cursor.getLong(modifiedCol) else 0L
                val trackNumber = if (trackNumberCol >= 0 && !cursor.isNull(trackNumberCol)) {
                    (cursor.getInt(trackNumberCol) and 0xFFFF).coerceAtLeast(0)
                } else 0
                val duration = cursor.getLong(durationCol)
                val artUri: Uri = ContentUris.withAppendedId(
                    Uri.parse("content://media/external/audio/albumart"), albumId
                ).buildUpon()
                    // 专辑 ID 不变时换了封面，带上修改时间才不会命中旧的图片缓存
                    .appendQueryParameter("v", modified.toString())
                    .build()
                val mimeType = if (mimeTypeCol >= 0) cursor.getString(mimeTypeCol).orEmpty() else ""
                val isWave = path.endsWith(".wav", true) || path.endsWith(".wave", true) ||
                    mimeType.equals("audio/wav", true) || mimeType.equals("audio/x-wav", true)
                val waveTags = if (isWave) WaveTagReader.read(context, uri) else WaveTagReader.Tags()
                val fileTitle = path.substringAfterLast("/").substringBeforeLast(".").trim()
                val title = mediaTitle.takeUnless { it.isBlank() || it.equals("Unknown", true) ||
                    it.equals(MediaStore.UNKNOWN_STRING, true) || it.equals(fileTitle, true) }
                    ?: waveTags.title ?: mediaTitle.takeIf(String::isNotBlank)
                    ?: fileTitle.takeIf(String::isNotBlank) ?: "Unknown"
                val artist = mediaArtist.ifBlank { waveTags.artist ?: "未知艺术家" }
                val album = mediaAlbum.ifBlank { waveTags.album.orEmpty() }
                val resolvedTrackNumber = trackNumber.takeIf { it > 0 } ?: waveTags.trackNumber ?: 0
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
                    album = album,
                    albumId = albumId,
                    trackNumber = resolvedTrackNumber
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
        return byFingerprint.values.toList()
    }

    private fun normalizeFolder(folder: String): String {
        val normalized = folder.replace('\\', '/').trim()
        if (normalized.isBlank()) return ""
        return normalized.trimEnd('/') + "/"
    }

    private fun betterQuality(candidate: Track, existing: Track): Boolean {
        if (candidate.fileSizeBytes != existing.fileSizeBytes) {
            return candidate.fileSizeBytes > existing.fileSizeBytes
        }
        return candidate.bitrate > existing.bitrate
    }
}
