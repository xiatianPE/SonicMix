package com.sonicmix.library

import android.content.Context

/** 用户长按屏蔽的歌词行。带“标签:”的按标签记（同类行一起屏蔽），其余按整行记。 */
object LyricsBlockList {
    private const val PREFS = "lyrics_block"
    private const val KEY = "keys"
    private val SPEAKERS = setOf("男", "女", "合", "rap", "男声", "女声", "合唱", "齐")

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

    fun apply(context: Context, result: LyricsResult): LyricsResult {
        val blocked = keys(context)
        if (blocked.isEmpty()) return result
        val kept = result.lines.filterNot { keyOf(it.text) in blocked }
        return if (kept.isEmpty() || kept.size == result.lines.size) result else result.copy(lines = kept)
    }
}
