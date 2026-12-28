package com.sonicmix.library

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri

/**
 * Persistent snapshot of the MediaStore library.
 * The snapshot is replaced only after an explicit successful scan.
 */
class MusicLibraryStore(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    "sonicmix_library.db",
    null,
    2
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE library_tracks (
                id INTEGER PRIMARY KEY,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                uri TEXT NOT NULL,
                duration_ms INTEGER NOT NULL,
                album_art_uri TEXT,
                file_path TEXT NOT NULL,
                file_size_bytes INTEGER NOT NULL,
                bitrate INTEGER NOT NULL,
                modified_time_sec INTEGER NOT NULL,
                album TEXT NOT NULL,
                replay_gain_track REAL,
                replay_gain_album REAL,
                replay_gain_track_peak REAL,
                replay_gain_album_peak REAL,
                sound_check_gain REAL,
                sound_check_peak REAL,
                genres TEXT NOT NULL DEFAULT ''
            )""".trimIndent()
        )
        db.execSQL("CREATE TABLE library_meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Preserve the user's existing library snapshot; only add optional genre metadata.
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE library_tracks ADD COLUMN genres TEXT NOT NULL DEFAULT ''")
        }
    }

    @Synchronized
    fun hasSnapshot(): Boolean = readableDatabase.query(
        "library_meta",
        arrayOf("value"),
        "key=?",
        arrayOf("snapshot_ready"),
        null,
        null,
        null
    ).use { it.moveToFirst() && it.getString(0) == "1" }

    @Synchronized
    fun load(): List<Track> {
        val result = ArrayList<Track>()
        readableDatabase.query(
            "library_tracks",
            null,
            null,
            null,
            null,
            null,
            "title COLLATE NOCASE ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result += Track(
                    id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
                    title = cursor.getString(cursor.getColumnIndexOrThrow("title")),
                    artist = cursor.getString(cursor.getColumnIndexOrThrow("artist"))
                        .let { if (it == "<unknown>" || it == "Unknown artist") "未知艺术家" else it },
                    uri = Uri.parse(cursor.getString(cursor.getColumnIndexOrThrow("uri"))),
                    durationMs = cursor.getLong(cursor.getColumnIndexOrThrow("duration_ms")),
                    albumArtUri = cursor.getString(cursor.getColumnIndexOrThrow("album_art_uri"))?.let { Uri.parse(it) },
                    filePath = cursor.getString(cursor.getColumnIndexOrThrow("file_path")),
                    fileSizeBytes = cursor.getLong(cursor.getColumnIndexOrThrow("file_size_bytes")),
                    bitrate = cursor.getLong(cursor.getColumnIndexOrThrow("bitrate")),
                    modifiedTimeSec = cursor.getLong(cursor.getColumnIndexOrThrow("modified_time_sec")),
                    album = cursor.getString(cursor.getColumnIndexOrThrow("album")),
                    replayGainTrackDb = cursor.floatOrNull("replay_gain_track"),
                    replayGainAlbumDb = cursor.floatOrNull("replay_gain_album"),
                    replayGainTrackPeak = cursor.floatOrNull("replay_gain_track_peak"),
                    replayGainAlbumPeak = cursor.floatOrNull("replay_gain_album_peak"),
                    soundCheckGainDb = cursor.floatOrNull("sound_check_gain"),
                    soundCheckPeak = cursor.floatOrNull("sound_check_peak"),
                    genres = cursor.getColumnIndex("genres").takeIf { it >= 0 }
                        ?.let { cursor.getString(it).orEmpty().split('\u001F').map(String::trim).filter(String::isNotEmpty) }
                        ?: emptyList()
                )
            }
        }
        return result
    }

    @Synchronized
    fun replace(tracks: List<Track>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("library_tracks", null, null)
            tracks.forEach { track ->
                val values = ContentValues().apply {
                    put("id", track.id)
                    put("title", track.title)
                    put("artist", track.artist)
                    put("uri", track.uri.toString())
                    put("duration_ms", track.durationMs)
                    put("album_art_uri", track.albumArtUri?.toString())
                    put("file_path", track.filePath)
                    put("file_size_bytes", track.fileSizeBytes)
                    put("bitrate", track.bitrate)
                    put("modified_time_sec", track.modifiedTimeSec)
                    put("album", track.album)
                    putNullable("replay_gain_track", track.replayGainTrackDb)
                    putNullable("replay_gain_album", track.replayGainAlbumDb)
                    putNullable("replay_gain_track_peak", track.replayGainTrackPeak)
                    putNullable("replay_gain_album_peak", track.replayGainAlbumPeak)
                    putNullable("sound_check_gain", track.soundCheckGainDb)
                    putNullable("sound_check_peak", track.soundCheckPeak)
                    put("genres", track.genres.joinToString("\u001F"))
                }
                db.insertOrThrow("library_tracks", null, values)
            }
            val metadata = ContentValues().apply {
                put("key", "snapshot_ready")
                put("value", "1")
            }
            db.insertWithOnConflict("library_meta", null, metadata, SQLiteDatabase.CONFLICT_REPLACE)
            val scannedAt = ContentValues().apply {
                put("key", "last_scan_ms")
                put("value", System.currentTimeMillis().toString())
            }
            db.insertWithOnConflict("library_meta", null, scannedAt, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun android.database.Cursor.floatOrNull(column: String): Float? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getFloat(index)
    }

    private fun ContentValues.putNullable(key: String, value: Float?) {
        if (value == null || !value.isFinite()) putNull(key) else put(key, value)
    }
}
