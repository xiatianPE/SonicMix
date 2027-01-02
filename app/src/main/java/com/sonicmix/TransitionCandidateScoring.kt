package com.sonicmix

import kotlin.math.abs

/**
 * 对可执行的节拍过渡候选进行轻量评分。
 * 分数越低越好；只负责排序，不改变可行性门槛或播放参数。
 */
internal object TransitionCandidateScoring {
    data class Breakdown(
        val total: Double,
        val durationPenalty: Double,
        val outgoingPhrasePenalty: Double,
        val incomingPhrasePenalty: Double
    )

    fun score(
        durationMs: Double,
        preferredDurationMs: Double,
        beatPeriodMs: Double,
        outgoingPhraseDistanceMs: Double?,
        incomingPhraseDistanceMs: Double?,
        outgoingPhraseConfidence: Double,
        incomingPhraseConfidence: Double
    ): Breakdown {
        val durationPenalty = if (preferredDurationMs > 0.0) {
            (abs(durationMs - preferredDurationMs) / preferredDurationMs).coerceIn(0.0, 1.0)
        } else 0.0
        val phraseWindowMs = (beatPeriodMs * 4.0).coerceAtLeast(1.0)
        fun phrasePenalty(distanceMs: Double?, confidence: Double): Double {
            if (distanceMs == null || !distanceMs.isFinite()) return 0.0
            return (distanceMs / phraseWindowMs).coerceIn(0.0, 1.0) *
                confidence.coerceIn(0.0, 1.0)
        }
        val outgoingPenalty = phrasePenalty(outgoingPhraseDistanceMs, outgoingPhraseConfidence)
        val incomingPenalty = phrasePenalty(incomingPhraseDistanceMs, incomingPhraseConfidence)
        return Breakdown(
            total = durationPenalty * 0.30 + outgoingPenalty * 0.35 + incomingPenalty * 0.35,
            durationPenalty = durationPenalty,
            outgoingPhrasePenalty = outgoingPenalty,
            incomingPhrasePenalty = incomingPenalty
        )
    }
}
