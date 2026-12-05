package com.sonicmix.library

import android.content.Context

/** Persistent cache for LoudnessAnalyzer results, keyed by file path + size + mtime. */
class LoudnessStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("sonicmix_loudness_cache", Context.MODE_PRIVATE)

    // Bump the prefix if the measurement algorithm ever changes; old entries are then ignored.
    private fun key(t: Track) = "v1:${t.filePath}|${t.fileSizeBytes}|${t.modifiedTimeSec}"

    fun get(track: Track): LoudnessResult? {
        val parts = prefs.getString(key(track), null)?.split('|') ?: return null
        if (parts.size != 2) return null
        val lufs = parts[0].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
        val peak = parts[1].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
        return LoudnessResult(lufs, peak)
    }

    fun put(track: Track, result: LoudnessResult) {
        prefs.edit().putString(key(track), "${result.integratedLufs}|${result.samplePeak}").apply()
    }

    /** Undecodable / silent files: remembered so every rescan does not retry them. */
    fun markFailed(track: Track) { prefs.edit().putString(key(track), "x").apply() }

    fun isFailed(track: Track): Boolean = prefs.getString(key(track), null) == "x"
}
