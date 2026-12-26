package com.sonicmix.library

import android.content.Context
import com.sonicmix.AppLog
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

data class ChorusCandidate(
    val startMs: Long,
    val confidence: Float,
    val repeatedLines: Int,
    val evidence: String
)

/**
 * Combines the existing PCM phrase/energy candidate with repeated, time-synchronised lyrics.
 * Network/local lyric loading is done by the caller on Dispatchers.IO, never by the audio callback.
 */
object ChorusToChorusAnalyzer {
    suspend fun analyze(
        context: Context,
        track: Track,
        beat: TrackBeatAnalysis
    ): ChorusCandidate? {
        val energyStart = beat.chorusStartMs ?: return null
        if (beat.confidence < 0.20f || beat.phraseConfidence < 0.18f ||
            beat.beatPeriodMs <= 0.0 || beat.bpm !in 60.0..180.0
        ) return null

        val lyricPreferences = context.getSharedPreferences("sonicmix_visual_preferences", Context.MODE_PRIVATE)
        val allowOnline = lyricPreferences.getBoolean("lyrics_online_enabled", true)
        val sourceMode = LyricsSourceMode.fromKey(lyricPreferences.getString("lyrics_source_mode", null))
        val lyrics = withTimeoutOrNull(8_000L) {
            LyricsRepository.load(context, track, allowOnline = allowOnline, mode = sourceMode)
        } ?: return null
        if (!lyrics.synced || lyrics.lines.size < 8) return null

        val lines = lyrics.lines
            .filter { it.timeMs >= 0L && it.originalText.isNotBlank() }
            .sortedBy { it.timeMs }
        if (lines.size < 8) return null

        fun normalize(value: String): String = value
            .lowercase()
            .replace(Regex("[（(【\\[].*?[）)】\\]]"), "")
            .filter { it.isLetterOrDigit() }

        val toleranceMs = (beat.beatPeriodMs * 4.0 * 8.0).toLong().coerceAtLeast(8_000L)
        data class Repeat(val firstMs: Long, val secondMs: Long, val count: Int, val gapMs: Long)
        val repeats = ArrayList<Repeat>()
        for (span in 2..4) {
            val firstByKey = HashMap<String, Int>()
            for (index in 0..(lines.size - span)) {
                val phrase = lines.subList(index, index + span)
                val tokens = phrase.map { normalize(it.originalText) }
                if (tokens.any { it.length < 2 }) continue
                val key = tokens.joinToString("|")
                val previous = firstByKey.putIfAbsent(key, index)
                if (previous != null) {
                    val firstMs = lines[previous].timeMs
                    val secondMs = lines[index].timeMs
                    val gap = secondMs - firstMs
                    if (gap in 12_000L..240_000L) {
                        repeats += Repeat(firstMs, secondMs, span, gap)
                    }
                }
            }
        }
        if (repeats.isEmpty()) {
            AppLog.i("高潮接高潮", "track=${track.title} syncedLyrics=true repeatedPhrase=false")
            return null
        }

        val best = repeats.minByOrNull { minOf(abs(it.firstMs - energyStart), abs(it.secondMs - energyStart)) } ?: return null
        val matchedStart = if (abs(best.firstMs - energyStart) <= abs(best.secondMs - energyStart)) {
            best.firstMs
        } else best.secondMs
        val distance = abs(matchedStart - energyStart)
        if (distance > toleranceMs) {
            AppLog.i(
                "高潮接高潮",
                "track=${track.title} energyChorusMs=$energyStart repeatedLyricMs=${best.firstMs}/${best.secondMs} " +
                    "distanceMs=$distance toleranceMs=$toleranceMs result=reject"
            )
            return null
        }
        val alignment = (1.0 - distance.toDouble() / toleranceMs.coerceAtLeast(1L)).toFloat()
        val repetition = (0.72f + (best.count - 2) * 0.06f).coerceAtMost(0.88f)
        val confidence = (repetition * 0.75f + alignment * 0.25f)
            .coerceIn(0f, 1f)
        val result = ChorusCandidate(
            startMs = matchedStart,
            confidence = confidence,
            repeatedLines = best.count,
            evidence = "重复${best.count}行，间隔${best.gapMs}ms；能量候选偏差${distance}ms"
        )
        AppLog.i(
            "高潮接高潮",
            "track=${track.title} energyChorusMs=$energyStart lyricChorusMs=${result.startMs} " +
                "repeat=${result.repeatedLines} confidence=${"%.3f".format(java.util.Locale.US, result.confidence)} " +
                "evidence=${result.evidence}"
        )
        return result
    }
}
