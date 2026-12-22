package com.sonicmix.ui

import android.content.Context
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import com.sonicmix.library.Track
import org.json.JSONArray
import org.json.JSONObject

internal data class Playlist(val name: String, val keys: List<String>)

/** 自建歌单。歌曲按与收藏相同的键记录，归档移动文件后不丢。 */
internal object Playlists {
    private const val PREFS = "sonicmix_playlists"
    private const val KEY = "lists"
    private var cache: MutableState<List<Playlist>>? = null

    private fun state(context: Context): MutableState<List<Playlist>> =
        cache ?: mutableStateOf(load(context)).also { cache = it }

    private fun load(context: Context): List<Playlist> = runCatching {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: "[]"
        val array = JSONArray(raw)
        List(array.length()) { i ->
            val item = array.getJSONObject(i)
            val keys = item.getJSONArray("keys")
            Playlist(item.getString("name"), List(keys.length()) { keys.getString(it) })
        }
    }.getOrDefault(emptyList())

    private fun save(context: Context, lists: List<Playlist>) {
        state(context).value = lists
        val array = JSONArray()
        lists.forEach { array.put(JSONObject().put("name", it.name).put("keys", JSONArray(it.keys))) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, array.toString()).apply()
    }

    fun all(context: Context): List<Playlist> = state(context).value

    /** 名称为空或重名时返回 false。 */
    fun create(context: Context, name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || all(context).any { it.name == trimmed }) return false
        save(context, all(context) + Playlist(trimmed, emptyList()))
        return true
    }

    fun delete(context: Context, name: String) = save(context, all(context).filterNot { it.name == name })

    fun add(context: Context, name: String, track: Track) {
        val key = Favorites.keyOf(track)
        save(context, all(context).map {
            if (it.name == name && key !in it.keys) it.copy(keys = it.keys + key) else it
        })
    }

    fun remove(context: Context, name: String, track: Track) {
        val key = Favorites.keyOf(track)
        save(context, all(context).map { if (it.name == name) it.copy(keys = it.keys - key) else it })
    }

    /** 每个歌单对应的曲库下标，按添加顺序；已不在曲库里的歌跳过。 */
    fun groups(context: Context, tracks: List<Track>): List<Pair<String, List<Int>>> {
        val indexByKey = HashMap<String, Int>()
        tracks.forEachIndexed { index, track -> indexByKey.getOrPut(Favorites.keyOf(track)) { index } }
        return all(context).map { list -> list.name to list.keys.mapNotNull { indexByKey[it] } }
    }
}
