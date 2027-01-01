package com.sonicmix

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.MediaDescription
import android.media.browse.MediaBrowser.MediaItem
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.service.media.MediaBrowserService
import androidx.core.content.ContextCompat
import com.sonicmix.library.PlaylistTransitions
import com.sonicmix.library.Track
import com.sonicmix.ui.Favorites
import com.sonicmix.ui.Playlists
import com.sonicmix.ui.librarySortText

private const val ROOT = "root"
private const val SONGS = "songs"
private const val ALBUMS = "albums"
private const val ARTISTS = "artists"
private const val LISTS = "lists"
private const val FAVORITES = "favorites"
private const val ALBUM = "album/"
private const val ARTIST = "artist/"
private const val LIST = "list/"
private const val PLAY = "play|"

/** 单次返回的条目上限：结果要跨进程传输，太大会直接失败。 */
private const val MAX_ITEMS = 500

private val ALLOWED_CLIENTS = setOf(
    "com.google.android.projection.gearhead", // Android Auto
    "com.google.android.googlequicksearchbox", // 语音助手
    "com.android.systemui",
)

/**
 * 给车机（Android Auto）浏览曲库用的服务。播放仍由 [PlaybackService] 持有的控制器完成，
 * 这里只提供目录，并把点播请求转过去。
 */
class CarBrowserService : MediaBrowserService() {
    private var bound = false
    private var ready = false
    private val waiting = mutableListOf<Pair<String, Result<MutableList<MediaItem>>>>()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val controller = PlaybackController.get(applicationContext)
            controller.mediaSessionManager.prepareForBrowser()
            if (sessionToken == null) controller.mediaSessionManager.sessionToken?.let { sessionToken = it }
            ready = true
            waiting.forEach { (id, result) -> result.sendResult(children(id)) }
            waiting.clear()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            ready = false
        }
    }

    override fun onCreate() {
        super.onCreate()
        bound = bindService(Intent(this, PlaybackService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    override fun onDestroy() {
        if (bound) unbindService(connection)
        bound = false
        super.onDestroy()
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot? {
        val owned = packageManager.getPackagesForUid(clientUid)?.contains(clientPackageName) == true
        val allowed = clientUid == Process.myUid() || clientUid == Process.SYSTEM_UID ||
            (owned && clientPackageName in ALLOWED_CLIENTS)
        return if (allowed) BrowserRoot(ROOT, null) else null
    }

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaItem>>) {
        if (ready) {
            result.sendResult(children(parentId))
        } else {
            result.detach()
            waiting += parentId to result
        }
    }

    private fun children(parentId: String): MutableList<MediaItem> {
        val tracks = PlaybackController.get(applicationContext).tracksSnapshot
        val items = when (parentId) {
            // 车机顶部最多放 4 个分页
            ROOT -> listOf(
                folder(SONGS, "歌曲"), folder(ALBUMS, "专辑"),
                folder(ARTISTS, "歌手"), folder(LISTS, "歌单"),
            )
            ALBUMS -> tracks.map { it.album }.filter { it.isNotBlank() }.distinct()
                .sortedBy { librarySortText(it) }.map { folder(ALBUM + it, it) }
            ARTISTS -> tracks.map { it.artist }.filter { it.isNotBlank() }.distinct()
                .sortedBy { librarySortText(it) }.map { folder(ARTIST + it, it) }
            LISTS -> listOf(folder(FAVORITES, "我喜欢")) +
                Playlists.all(this).map { folder(LIST + it.name, it.name) }
            else -> CarLibrary.indices(this, tracks, parentId).map { song(tracks[it], parentId) }
        }
        return items.take(MAX_ITEMS).toMutableList()
    }

    private fun folder(id: String, title: String) = MediaItem(
        MediaDescription.Builder().setMediaId(id).setTitle(title).build(),
        MediaItem.FLAG_BROWSABLE,
    )

    private fun song(track: Track, parentId: String) = MediaItem(
        MediaDescription.Builder()
            .setMediaId("$PLAY${track.id}|$parentId")
            .setTitle(track.title)
            .setSubtitle(track.artist)
            .setIconUri(track.albumArtUri)
            .build(),
        MediaItem.FLAG_PLAYABLE,
    )
}

/** 目录与点播共用的取歌逻辑。 */
internal object CarLibrary {
    fun indices(context: Context, tracks: List<Track>, parentId: String): List<Int> = when {
        parentId == SONGS -> tracks.indices.sortedBy { librarySortText(tracks[it].title) }
        parentId == FAVORITES -> tracks.indices.filter { Favorites.contains(context, tracks[it]) }
        parentId.startsWith(ALBUM) -> tracks.indices.filter { tracks[it].album == parentId.removePrefix(ALBUM) }
        parentId.startsWith(ARTIST) -> tracks.indices.filter { tracks[it].artist == parentId.removePrefix(ARTIST) }
        parentId.startsWith(LIST) -> Playlists.groups(context, tracks)
            .firstOrNull { it.first == parentId.removePrefix(LIST) }?.second.orEmpty()
        else -> emptyList()
    }

    /** 车机点了一首歌：从这首开始播所在的列表。 */
    fun playMediaId(context: Context, mediaId: String) {
        val parts = mediaId.removePrefix(PLAY).split('|', limit = 2)
        if (!mediaId.startsWith(PLAY) || parts.size != 2) return
        val tracks = PlaybackController.get(context).tracksSnapshot
        val list = indices(context, tracks, parts[1])
        val start = list.indexOfFirst { tracks[it].id.toString() == parts[0] }
        if (start < 0) return
        val playlist = if (parts[1].startsWith(LIST)) parts[1].removePrefix(LIST) else null
        play(context, list.drop(start) + list.take(start), playlist)
    }

    /** 语音点歌；没说具体内容就播全部。 */
    fun playSearch(context: Context, query: String) {
        val tracks = PlaybackController.get(context).tracksSnapshot
        val found = tracks.indices.filter {
            val track = tracks[it]
            query.isBlank() || track.title.contains(query, true) ||
                track.artist.contains(query, true) || track.album.contains(query, true)
        }
        if (found.isNotEmpty()) play(context, found, null)
    }

    private fun play(context: Context, indices: List<Int>, playlist: String?) {
        // 让播放服务进入“已启动”状态，车机断开浏览连接后仍能继续播
        runCatching { ContextCompat.startForegroundService(context, Intent(context, PlaybackService::class.java)) }
        PlaylistTransitions.setActive(context, playlist)
        PlaybackController.get(context).playPlaylist(indices)
    }
}
