package com.sonicmix.library

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Independent genre cache; does not alter or rebuild the existing library database. */
internal class GenreCache(context: Context) : SQLiteOpenHelper(
    context.applicationContext, "sonicmix_genres.db", null, 1
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE genre_cache (file_key TEXT PRIMARY KEY NOT NULL, genres TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized
    fun getOrRead(track: Track, read: () -> List<String>): List<String> {
        val key = "${track.filePath}|${track.fileSizeBytes}|${track.modifiedTimeSec}"
        readableDatabase.query("genre_cache", arrayOf("genres"), "file_key=?", arrayOf(key), null, null, null).use {
            if (it.moveToFirst()) return decode(it.getString(0))
        }
        val genres = read().distinct()
        val values = ContentValues().apply {
            put("file_key", key)
            put("genres", genres.joinToString("\u001F"))
        }
        writableDatabase.insertWithOnConflict("genre_cache", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        return genres
    }

    private fun decode(value: String): List<String> =
        value.split('\u001F').map(String::trim).filter(String::isNotEmpty)
}
