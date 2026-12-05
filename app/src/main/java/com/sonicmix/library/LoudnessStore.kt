package com.sonicmix.library

import android.content.Context

/** Successful results persist by path + size + mtime; failures are retryable after 24 hours. */
class LoudnessStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("sonicmix_loudness_cache", Context.MODE_PRIVATE)
    private fun key(t: Track) = "v1:${t.filePath}|${t.fileSizeBytes}|${t.modifiedTimeSec}"
    private fun failedKey(t: Track) = "failed:${key(t)}"

    fun get(track: Track): LoudnessResult? {
        val parts = prefs.getString(key(track), null)?.split('|') ?: return null
        // Force one remeasurement after the analyzer pipeline change without changing the cache key.
        if (parts.size != 3 || parts[0] != CACHE_FORMAT_VERSION) return null
        val lufs = parts[1].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
        val peak = parts[2].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
        return LoudnessResult(lufs, peak)
    }

    fun put(track: Track, result: LoudnessResult) {
        prefs.edit().putString(key(track), "$CACHE_FORMAT_VERSION|${result.integratedLufs}|${result.samplePeak}").remove(failedKey(track)).apply()
    }

    fun markFailed(track: Track) { prefs.edit().putLong(failedKey(track), System.currentTimeMillis()).apply() }

    fun isFailed(track: Track): Boolean {
        val failedAt = prefs.getLong(failedKey(track), 0L)
        if (failedAt <= 0L) return false
        if (System.currentTimeMillis() - failedAt >= FAILURE_TTL_MS) {
            prefs.edit().remove(failedKey(track)).apply()
            return false
        }
        return true
    }

    companion object {
        private const val CACHE_FORMAT_VERSION = "2"
        private const val FAILURE_TTL_MS = 24L * 60L * 60L * 1000L
    }
}