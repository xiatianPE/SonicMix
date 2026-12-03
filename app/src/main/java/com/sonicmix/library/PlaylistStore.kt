package com.sonicmix.library

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class UserPlaylist(
    val id: String,
    val name: String,
    val trackIds: List<Long>
)

object PlaylistStore {
    private const val PREFS = "sonicmix_playlists"
    private const val KEY = "items"

    fun load(context: Context): List<UserPlaylist> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val ids = item.optJSONArray("trackIds") ?: JSONArray()
                    add(
                        UserPlaylist(
                            id = item.optString("id").ifBlank { UUID.randomUUID().toString() },
                            name = item.optString("name").ifBlank { "未命名列表" },
                            trackIds = (0 until ids.length()).mapNotNull { index ->
                                ids.optLong(index).takeIf { it > 0L }
                            }.distinct()
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun save(context: Context, playlists: List<UserPlaylist>) {
        val array = JSONArray()
        playlists.forEach { playlist ->
            array.put(
                JSONObject()
                    .put("id", playlist.id)
                    .put("name", playlist.name)
                    .put("trackIds", JSONArray(playlist.trackIds.distinct()))
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, array.toString()).apply()
    }

    fun create(name: String): UserPlaylist = UserPlaylist(
        id = UUID.randomUUID().toString(),
        name = name.trim().ifBlank { "我的播放列表" },
        trackIds = emptyList()
    )
}
