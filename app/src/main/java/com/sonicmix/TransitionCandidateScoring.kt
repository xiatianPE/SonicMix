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
        val incomingPhrasePenalty: Double,
        val vocalClashPenalty: Double
    )

    /**
     * 两首歌人声同时出现的时间占整个过渡的比例（0..1）。
     * 两个时间都以过渡起点为零点；任一人声信息未知时记 0，不做猜测。
     */
    fun vocalClashRatio(
        durationMs: Double,
        outgoingVocalRemainingMs: Double?,
        incomingVocalEntryMs: Double?
    ): Double {
        if (durationMs <= 0.0 || outgoingVocalRemainingMs == null || incomingVocalEntryMs == null) return 0.0
        val overlapEnd = outgoingVocalRemainingMs.coerceIn(0.0, durationMs)
        val overlapStart = incomingVocalEntryMs.coerceIn(0.0, durationMs)
        return ((overlapEnd - overlapStart) / durationMs).coerceIn(0.0, 1.0)
    }

    fun score(
        durationMs: Double,
        preferredDurationMs: Double,
        beatPeriodMs: Double,
        outgoingPhraseDistanceMs: Double?,
        incomingPhraseDistanceMs: Double?,
        outgoingPhraseConfidence: Double,
        incomingPhraseConfidence: Double,
        vocalClashRatio: Double = 0.0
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
        val clashPenalty = vocalClashRatio.coerceIn(0.0, 1.0)
        return Breakdown(
            total = durationPenalty * 0.30 + outgoingPenalty * 0.35 + incomingPenalty * 0.35 +
                clashPenalty * 0.60,
            durationPenalty = durationPenalty,
            outgoingPhrasePenalty = outgoingPenalty,
            incomingPhrasePenalty = incomingPenalty,
            vocalClashPenalty = clashPenalty
        )
    }
}
