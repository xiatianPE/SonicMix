package com.sonicmix.library

import android.content.Context

/** 用户长按屏蔽的歌词行。带“标签:”的按标签记（同类行一起屏蔽），其余按整行记。 */
object LyricsBlockList {
    private const val PREFS = "lyrics_block"
    private const val KEY = "keys"
    private val SPEAKERS = setOf("男", "女", "合", "rap", "男声", "女声", "合唱", "齐")
    /** 当前句最多把下一句的切换推迟这么久，避免长和声让歌词一直不动。 */
    private const val MAX_HOLD_MS = 4_000L

    private fun keyOf(text: String): String {
        val t = text.replace('：', ':').filterNot(Char::isWhitespace).lowercase()
        val colon = t.indexOf(':')
        return if (colon in 1..24 && t.substring(0, colon) !in SPEAKERS) "L:" + t.substring(0, colon) else "T:" + t
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun keys(context: Context): Set<String> = prefs(context).getStringSet(KEY, emptySet()).orEmpty()

    fun count(context: Context): Int = keys(context).size

    fun add(context: Context, text: String) {
        prefs(context).edit().putStringSet(KEY, keys(context) + keyOf(text)).apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().remove(KEY).apply()
    }

    /** 所有歌词来源的统一出口：先去掉屏蔽行，再处理前后句重叠。 */
    fun apply(context: Context, result: LyricsResult): LyricsResult {
        val blocked = keys(context)
        val kept = if (blocked.isEmpty()) result.lines
            else result.lines.filterNot { keyOf(it.text) in blocked }.ifEmpty { result.lines }
        val lines = if (result.synced) holdUntilSung(kept) else kept
        return if (lines == result.lines) result else result.copy(lines = lines)
    }

    /**
     * 上一句还没唱完、下一句就开始了时，把下一句的“切行时间”推迟到上一句唱完。
     * 只改行时间，逐字时间不变；上一句没有逐字时间时无法得知何时唱完，保持原样。
     */
    private fun holdUntilSung(lines: List<LyricLine>): List<LyricLine> {
        var previousEnd = 0L
        var previousTime = -1L
        return lines.map { line ->
            val ownEnd = line.wordTimings.maxOfOrNull { it.timeMs + it.durationMs }
            var time = line.timeMs
            if (previousEnd > time) {
                var held = minOf(previousEnd, time + MAX_HOLD_MS)
                // 下一句自己很短时，也要在它唱完前切过去。
                if (ownEnd != null) held = minOf(held, ownEnd - 300L)
                time = maxOf(time, held)
            }
            time = maxOf(time, previousTime + 1L)
            previousTime = time
            previousEnd = ownEnd ?: 0L
            if (time == line.timeMs) line else line.copy(timeMs = time)
        }
    }
}
