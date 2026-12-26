package com.sonicmix.library

/** 根据带时间轴的歌词估算“最后一句唱完”的时间；无法判断时返回 null。 */
internal object VocalEnd {
    private const val WORD_PAD_MS = 800L   // 尾音 / 缺少结束时间的最后一个字
    private const val LINE_PAD_MS = 500L
    private const val MIN_LINE_MS = 4_000L
    private const val MAX_LINE_MS = 10_000L
    private const val CJK_CHAR_MS = 550L
    private const val LATIN_WORD_MS = 600L
    private val LATIN_WORD = Regex("[A-Za-z0-9']+")

    fun estimate(lyrics: LyricsResult): Long? {
        if (!lyrics.synced) return null
        return lyrics.lines.filter { it.originalText.isNotBlank() }.maxOfOrNull { endOf(it) }
    }

    /** 第一句开唱的时间；没有时间轴歌词时返回 null。 */
    fun estimateStart(lyrics: LyricsResult): Long? {
        if (!lyrics.synced) return null
        val first = lyrics.lines.filter {
            // 开头的“歌名 - 歌手”标题行不算开唱。
            it.originalText.isNotBlank() && !(it.timeMs < 1_000L && " - " in it.originalText)
        }.minByOrNull { it.timeMs } ?: return null
        return first.wordTimings.minOfOrNull { it.timeMs } ?: first.timeMs
    }

    private fun endOf(line: LyricLine): Long {
        if (line.wordTimings.isNotEmpty()) {
            return line.wordTimings.maxOf { it.timeMs + it.durationMs } + WORD_PAD_MS
        }
        // 逐行歌词只有起点：按字数估算这一句要唱多久，宁可偏长。
        val words = LATIN_WORD.findAll(line.originalText).count()
        val others = LATIN_WORD.replace(line.originalText, "").count { it.isLetter() }
        val sung = (words * LATIN_WORD_MS + others * CJK_CHAR_MS).coerceIn(MIN_LINE_MS, MAX_LINE_MS)
        return line.timeMs + sung + LINE_PAD_MS
    }
}
