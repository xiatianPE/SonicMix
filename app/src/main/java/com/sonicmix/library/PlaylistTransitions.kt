package com.sonicmix.library

import android.content.Context
import org.json.JSONObject

internal enum class TransitionStyle(val label: String) { SMOOTH("平滑"), BASS_SWAP("低频交换"), DUET("双唱") }

internal data class TransitionRule(
    /** 上一首在这里结束；null 表示放到结尾。 */
    val leaveMs: Long? = null,
    /** 下一首的这个位置正好在过渡结束时响起（标高潮就填高潮第一拍）；null 表示从头进。 */
    val enterMs: Long? = null,
    /** 重叠小节数，0 为硬切。 */
    val bars: Int = 4,
    val style: TransitionStyle = TransitionStyle.BASS_SWAP,
)

/** 歌单里相邻两首的手动过渡，按歌单保存。只对最近一次播放的歌单生效。 */
internal object PlaylistTransitions {
    private const val PREFS = "sonicmix_playlist_transitions"
    private const val ACTIVE = "active_playlist"
    private const val PLAYLISTS = "sonicmix_playlists"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun key(playlist: String, from: String, to: String) = "$playlist\u0001$from\u0001$to"

    fun setActive(context: Context, playlist: String?) =
        prefs(context).edit().putString(ACTIVE, playlist).apply()

    fun get(context: Context, playlist: String, from: String, to: String): TransitionRule? = runCatching {
        val json = JSONObject(prefs(context).getString(key(playlist, from, to), null) ?: return@runCatching null)
        TransitionRule(
            leaveMs = json.optLong("leave", -1L).takeIf { it >= 0L },
            enterMs = json.optLong("enter", -1L).takeIf { it >= 0L },
            bars = json.optInt("bars", 4),
            style = TransitionStyle.valueOf(json.optString("style", TransitionStyle.BASS_SWAP.name)),
        )
    }.getOrNull()

    fun put(context: Context, playlist: String, from: String, to: String, rule: TransitionRule?) {
        val editor = prefs(context).edit()
        if (rule == null) editor.remove(key(playlist, from, to))
        else editor.putString(
            key(playlist, from, to),
            JSONObject().put("leave", rule.leaveMs ?: -1L).put("enter", rule.enterMs ?: -1L)
                .put("bars", rule.bars).put("style", rule.style.name).toString()
        )
        editor.apply()
    }

    /** 当前播放的歌单里，from 紧接着就是 to 时返回对应设置。 */
    fun activeRule(context: Context, from: String, to: String, exists: (String) -> Boolean): TransitionRule? {
        val name = prefs(context).getString(ACTIVE, null) ?: return null
        val rule = get(context, name, from, to) ?: return null
        val adjacent = runCatching {
            val raw = context.getSharedPreferences(PLAYLISTS, Context.MODE_PRIVATE).getString("lists", "[]")
            val lists = org.json.JSONArray(raw)
            (0 until lists.length()).map { lists.getJSONObject(it) }.filter { it.getString("name") == name }
                .any { list ->
                    val keys = list.getJSONArray("keys")
                    val all = List(keys.length()) { keys.getString(it) }
                    val start = all.indexOf(from)
                    val end = all.indexOf(to)
                    start >= 0 && end > start && all.subList(start + 1, end).none(exists)
                }
        }.getOrDefault(false)
        return rule.takeIf { adjacent }
    }
}
