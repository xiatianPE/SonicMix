package com.sonicmix.library

import android.content.Context

/** Persists successful measurements only; failed/cancelled probes are deliberately retryable. */
class LoudnessStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("sonicmix_loudness_cache", Context.MODE_PRIVATE)
    private fun key(t: Track) = "v1:${t.filePath}|${t.fileSizeBytes}|${t.modifiedTimeSec}"

    fun get(track: Track): LoudnessResult? {
        val parts = prefs.getString(key(track), null)?.split('|') ?: return null
        if (parts.size != 3 || parts[0] != CACHE_FORMAT_VERSION) return null
        val lufs = parts[1].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
        val peak = parts[2].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
        if (lufs !in -65f..6f || peak < 0f) return null
        return LoudnessResult(lufs, peak)
    }

    fun put(track: Track, result: LoudnessResult) {
        if (!result.integratedLufs.isFinite() || result.integratedLufs !in -65f..6f ||
            !result.samplePeak.isFinite() || result.samplePeak < 0f) return
        prefs.edit().putString(
            key(track),
            "$CACHE_FORMAT_VERSION|${result.integratedLufs}|${result.samplePeak}"
        ).apply()
    }

    companion object {
        // v3: stereo-preserving, native-rate BS.1770-4 analysis.
        private const val CACHE_FORMAT_VERSION = "3"
    }
}
