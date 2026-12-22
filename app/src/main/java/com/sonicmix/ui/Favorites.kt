package com.sonicmix.ui

import android.content.Context
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import com.sonicmix.library.Track

/** 收藏的歌曲。按标题、歌手、时长记录，归档移动文件后收藏不丢。 */
internal object Favorites {
    private const val PREFS = "sonicmix_favorites"
    private const val KEY = "songs"
    private var cache: MutableState<Set<String>>? = null

    private fun keyOf(track: Track) = "${track.title}|${track.artist}|${track.durationMs / 1000}"

    private fun state(context: Context): MutableState<Set<String>> = cache ?: mutableStateOf<Set<String>>(
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY, emptySet()).orEmpty().toSet()
    ).also { cache = it }

    fun contains(context: Context, track: Track): Boolean = keyOf(track) in state(context).value

    fun toggle(context: Context, track: Track) {
        val state = state(context)
        val key = keyOf(track)
        state.value = if (key in state.value) state.value - key else state.value + key
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet(KEY, state.value).apply()
    }
}
