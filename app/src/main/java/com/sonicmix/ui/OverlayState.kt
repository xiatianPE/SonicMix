package com.sonicmix.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

/**
 * 播放器主界面的“页面 / 覆盖层”状态：搜索、播放页、设置、开发者页、歌单、歌词等。
 *
 * 每个字段仍由 rememberSaveable 持有（旋转 / 进程重建后保持原有的恢复行为），
 * 这里只是把散落在 SonicMixPlayerUi 里的 11 个独立状态和它们之间的联动规则收拢到一处。
 */
internal class OverlayState(
    private val queryState: MutableState<String>,
    private val showSearchState: MutableState<Boolean>,
    private val showNowPlayingState: MutableState<Boolean>,
    private val showSettingsState: MutableState<Boolean>,
    private val showDeveloperState: MutableState<Boolean>,
    private val showPlaylistsState: MutableState<Boolean>,
    private val selectedPlaylistIdState: MutableState<String?>,
    private val showCreatePlaylistState: MutableState<Boolean>,
    private val showAddTracksState: MutableState<Boolean>,
    private val renamingPlaylistIdState: MutableState<String?>,
    private val playlistNameState: MutableState<String>,
    private val showLyricsState: MutableState<Boolean>,
) {
    var query by queryState
    var showSearch by showSearchState
    var showNowPlaying by showNowPlayingState
    var showSettings by showSettingsState
    var showDeveloper by showDeveloperState
    var showPlaylists by showPlaylistsState
    var selectedPlaylistId by selectedPlaylistIdState
    var showCreatePlaylist by showCreatePlaylistState
    var showAddTracks by showAddTracksState
    var renamingPlaylistId by renamingPlaylistIdState
    var playlistName by playlistNameState
    var showLyrics by showLyricsState

    /** 是否有任何覆盖层打开（决定系统返回键是否由我们接管）。 */
    val hasOverlay: Boolean
        get() = showSearch || showLyrics || showDeveloper || showSettings || showPlaylists || showNowPlaying

    fun closeSearch() {
        showSearch = false
        query = ""
    }

    /** 系统返回键：按层级从最上层的覆盖层开始逐层关闭。 */
    fun back() {
        when {
            showDeveloper -> showDeveloper = false
            showSearch -> closeSearch()
            showLyrics -> showLyrics = false
            showSettings -> showSettings = false
            showPlaylists && selectedPlaylistId != null -> selectedPlaylistId = null
            showPlaylists -> showPlaylists = false
            else -> showNowPlaying = false
        }
    }
}

@Composable
internal fun rememberOverlayState(): OverlayState {
    val query = rememberSaveable { mutableStateOf("") }
    val showSearch = rememberSaveable { mutableStateOf(false) }
    val showNowPlaying = rememberSaveable { mutableStateOf(false) }
    val showSettings = rememberSaveable { mutableStateOf(false) }
    val showDeveloper = rememberSaveable { mutableStateOf(false) }
    val showPlaylists = rememberSaveable { mutableStateOf(false) }
    val selectedPlaylistId = rememberSaveable { mutableStateOf<String?>(null) }
    val showCreatePlaylist = rememberSaveable { mutableStateOf(false) }
    val showAddTracks = rememberSaveable { mutableStateOf(false) }
    val renamingPlaylistId = rememberSaveable { mutableStateOf<String?>(null) }
    val playlistName = rememberSaveable { mutableStateOf("") }
    val showLyrics = rememberSaveable { mutableStateOf(false) }
    return remember {
        OverlayState(
            query, showSearch, showNowPlaying, showSettings, showDeveloper, showPlaylists,
            selectedPlaylistId, showCreatePlaylist, showAddTracks, renamingPlaylistId, playlistName, showLyrics,
        )
    }
}
