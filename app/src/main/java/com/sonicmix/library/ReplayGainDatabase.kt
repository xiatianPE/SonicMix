package com.sonicmix.library
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class ReplayGainDatabase(private val appContext: Context) : SQLiteOpenHelper(appContext.applicationContext, "sonicmix_replaygain.db", null, 3) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE replay_gain (file_key TEXT PRIMARY KEY NOT NULL, track_gain REAL, album_gain REAL, track_peak REAL, album_peak REAL, soundcheck_gain REAL, soundcheck_peak REAL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v2: parser fixes (lowercase MP4 keys, ID3 edge cases, decimal commas). Old rows may
        // hold "no tags" results produced by the buggy parser, so rebuild the cache.
        db.execSQL("DROP TABLE IF EXISTS replay_gain")
        onCreate(db)
    }
    fun getOrRead(track: Track): ReplayGainTags {
        val key = "${track.filePath}|${track.fileSizeBytes}|${track.modifiedTimeSec}"
        readableDatabase.query("replay_gain", arrayOf("track_gain","album_gain","track_peak","album_peak","soundcheck_gain","soundcheck_peak"), "file_key=?", arrayOf(key), null,null,null).use {
            if (it.moveToFirst()) return ReplayGainTags(it.f(0),it.f(1),it.f(2),it.f(3),it.f(4),it.f(5))
        }
        val tags = ReplayGainReader.read(appContext, track.uri) ?: ReplayGainTags()
        val values = ContentValues().apply {
            put("file_key",key)
            putN("track_gain",tags.trackGainDb); putN("album_gain",tags.albumGainDb)
            putN("track_peak",tags.trackPeak); putN("album_peak",tags.albumPeak)
            putN("soundcheck_gain",tags.soundCheckGainDb); putN("soundcheck_peak",tags.soundCheckPeak)
        }
        writableDatabase.insertWithOnConflict("replay_gain",null,values,SQLiteDatabase.CONFLICT_REPLACE)
        return tags
    }
    private fun android.database.Cursor.f(i:Int):Float? = if(isNull(i)) null else getFloat(i)
    private fun ContentValues.putN(k:String,v:Float?) { if(v==null || !v.isFinite()) putNull(k) else put(k,v) }
}