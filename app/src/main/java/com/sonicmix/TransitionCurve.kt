package com.sonicmix

/** 过渡曲线，id 要和 PrototypeMixer 的 curveGains 对应。 */
internal enum class TransitionCurve(val id: Int) {
    DEFAULT(0),
    LATE_ENTRY(1),
    NATURAL_TAIL(2),
    QUIET_INTRO(3),
    SHORT_BLEND(4),
    OVERLAP(5),
    RING_OUT(6),
}

private const val STEP_DB = 6f
private const val TAIL_DB = 12f
private const val END_SLACK_MS = 200L

/** 按两首歌在重叠段里的实际响度选曲线；数据不够时一律用默认曲线。 */
internal fun chooseTransitionCurve(
    mode: String,
    duet: Boolean,
    lateEntry: Boolean,
    beats: Int,
    outgoing: TrackEdges?,
    incoming: TrackEdges?,
    outStartMs: Long,
    inStartMs: Long,
    durationMs: Long
): TransitionCurve {
    // 歌单自定义、直接切入、副歌接副歌和双唱保持原样。
    if (duet || mode !in setOf("smooth_fade", "short_cut", "long_mix")) return TransitionCurve.DEFAULT
    if (lateEntry) return TransitionCurve.LATE_ENTRY

    val third = durationMs / 3
    val out = outgoing?.tailLevels
    val outEarly = out?.mean(outStartMs, outStartMs + third)
    val outLate = out?.mean(outStartMs + durationMs - third, outStartMs + durationMs)
    val head = incoming?.headLevels
    val intro = head?.mean(inStartMs, inStartMs + durationMs / 2)

    // 旧歌不压音量的两种曲线：重叠段必须走到旧歌实际结束处、结尾已经很轻，否则收尾会被切断。
    val soundEnd = outgoing?.soundEndMs
    if (intro != null && outLate != null && soundEnd != null &&
        outStartMs + durationMs >= soundEnd - END_SLACK_MS && outLate <= -TAIL_DB
    ) return if (intro <= -STEP_DB) TransitionCurve.OVERLAP else TransitionCurve.RING_OUT

    if (outEarly != null && outLate != null && outLate <= outEarly - STEP_DB) {
        return TransitionCurve.NATURAL_TAIL
    }

    val after = head?.mean(inStartMs + durationMs, inStartMs + durationMs * 2)
    if (intro != null && after != null && intro <= after - STEP_DB) return TransitionCurve.QUIET_INTRO

    // 对不上拍、两边又都很满时缩短叠在一起的时间；要求新歌前奏够长，避免吞掉开头的人声。
    val outLevel = out?.mean(outStartMs, outStartMs + durationMs)
    val vocal = incoming?.vocalStartMs
    if (beats == 0 && outLevel != null && intro != null && outLevel >= -STEP_DB && intro >= -STEP_DB &&
        vocal != null && vocal - inStartMs >= durationMs * 7 / 10
    ) return TransitionCurve.SHORT_BLEND

    return TransitionCurve.DEFAULT
}
