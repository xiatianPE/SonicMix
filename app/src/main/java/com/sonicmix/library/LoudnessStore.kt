package com.sonicmix.library

import android.content.Context

/** Persists successful measurements only; failed/cancelled probes are deliberately retryable. */
class LoudnessStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("sonicmix_loudness_cache", Context.MODE_PRIVATE)
    private fun key(t: Track) = "v1:${t.filePath}|${t.fileSizeBytes}|${t.modifiedTimeSec}"

    fun get(track: Track): LoudnessResult? {
        val parts = prefs.getString(key(track), null)?.split('|') ?: return null
        if (parts.size != 7 || parts[0] != CACHE_FORMAT_VERSION) return null
        val lufs = parts[1].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
        val peak = parts[2].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
        val sampleRate = parts[3].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val channels = parts[4].toIntOrNull()?.takeIf { it in 1..8 } ?: return null
        val encoding = parts[5].toIntOrNull() ?: return null
        val decodeMs = parts[6].toLongOrNull()?.coerceAtLeast(0L) ?: return null
        if (lufs !in -65f..6f || peak < 0f) return null
        return LoudnessResult(lufs, peak, decodeMs, sampleRate, channels, encoding)
    }

    fun put(track: Track, result: LoudnessResult) {
        if (!result.integratedLufs.isFinite() || result.integratedLufs !in -65f..6f ||
            !result.samplePeak.isFinite() || result.samplePeak < 0f ||
            result.sampleRate <= 0 || result.channels !in 1..8) return
        prefs.edit().putString(
            key(track),
            "$CACHE_FORMAT_VERSION|${result.integratedLufs}|${result.samplePeak}|${result.sampleRate}|${result.channels}|${result.pcmEncoding}|${result.decodeMs}"
        ).apply()
    }

    companion object {
        // v4: retain measurement format and decode duration for reproducible LoudnessPerf cache logs.
        private const val CACHE_FORMAT_VERSION = "4"
    }
}
