package com.sonicmix.ui

import androidx.compose.material.icons.rounded.Sort
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Album
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.library.Track
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeEffect

private enum class LibraryTab(val label: String, val icon: ImageVector, val grouped: Boolean, val keyOf: (Track) -> String) {
    ALBUM("专辑", Icons.Rounded.Album, true, { it.album.ifBlank { "未知专辑" } }),
    ARTIST("歌手", Icons.Rounded.Person, true, { it.artist.ifBlank { "未知歌手" } }),
    // 用完整路径分组，不同位置的同名文件夹不会混在一起
    FOLDER("文件夹", Icons.Rounded.Folder, true, { it.filePath.substringBeforeLast('/', "") }),
    FAVORITE("收藏", Icons.Rounded.Favorite, false, { "" }),
    RECENT("最近更新", Icons.Rounded.History, false, { "" }),
}

private const val RECENT_LIMIT = 100

/** 资料库：专辑 / 歌手 / 文件夹 / 收藏 / 最近更新。[onPlay] 收到曲目下标列表，从第一首开始播。 */
@Composable
internal fun LibraryBrowser(
    tracks: List<Track>,
    currentId: Long?,
    bpmById: Map<Long, Int>,
    onPlay: (List<Int>) -> Unit,
    onClose: () -> Unit,
    onSwitch: (androidx.compose.ui.geometry.Offset) -> Unit,
    hazeState: HazeState,
    onScrollStarted: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var tab by rememberSaveable { mutableStateOf(LibraryTab.ALBUM) }
    var group by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var sortByCount by rememberSaveable { mutableStateOf(false) }

    fun label(key: String) =
        if (tab == LibraryTab.FOLDER) key.substringAfterLast('/').ifBlank { "其他" } else key
    fun matches(track: Track) = query.isBlank() || track.title.contains(query, true) ||
        track.artist.contains(query, true) || track.album.contains(query, true)

    val groups = remember(tracks, tab) {
        if (!tab.grouped) emptyList()
        else tracks.indices.groupBy { tab.keyOf(tracks[it]) }.toList()
            .map { (key, list) -> key to list.sortedBy { librarySortText(tracks[it].title) } }
            .sortedBy { librarySortText(label(it.first)) }
    }
    // 重新扫描后分组可能已经不存在，退回列表页
    LaunchedEffect(groups) {
        if (tracks.isNotEmpty() && group != null && groups.none { it.first == group }) group = null
    }
    val shownGroups = groups.filter { label(it.first).contains(query, true) }
        .let { list -> if (sortByCount) list.sortedByDescending { it.second.size } else list }
    // null 表示当前显示的是分组列表
    val songs: List<Int>? = when {
        group != null -> groups.firstOrNull { it.first == group }?.second.orEmpty()
        tab == LibraryTab.FAVORITE -> tracks.indices.filter { Favorites.contains(context, tracks[it]) }
            .sortedBy { librarySortText(tracks[it].title) }
        tab == LibraryTab.RECENT -> tracks.indices.sortedByDescending { tracks[it].modifiedTimeSec }
            .take(RECENT_LIMIT)
        else -> null
    }?.filter { matches(tracks[it]) }

    val back = {
        if (query.isNotEmpty()) query = ""
        else if (group != null) group = null
        else onClose()
    }
    // 每个分类各记各的滚动位置，进出详情页不丢
    val rootStates = LibraryTab.values().map { key(it) { rememberLazyListState() } }
    val detailState = key(group) { rememberLazyListState() }
    val listState = if (group == null) rootStates[tab.ordinal] else detailState
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) onScrollStarted()
    }
    BackHandler(onBack = back)

    Column(
        modifier.fillMaxSize()
            // 拦住空白处的点击，避免穿透到下面的曲库列表
            .pointerInput(Unit) { detectTapGestures { } }
            .topBarsPadding()
    ) {
        Column(
            Modifier.fillMaxWidth()
                .hazeEffect(state = hazeState, style = SonicLiquidGlassHazeStyle)
                .padding(horizontal = 16.dp)
        ) {
            if (group == null) {
                // 与曲库页同一位置：左上角大标题 + 切换入口
                Text(
                    "资料库", color = TextMain, fontSize = 26.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 2.dp, vertical = 4.dp),
                )
                LibrarySwitchLabel("资料库", onClick = onSwitch, modifier = Modifier.padding(start = 2.dp))
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    LibraryTab.values().forEach {
                        val color = if (it == tab) DeckA else Muted
                        Column(
                            Modifier.clickable { tab = it; query = "" }.padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(it.icon, null, tint = color, modifier = Modifier.size(22.dp))
                            Text(it.label, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            } else {
                Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    FlatCircleButton(
                        Icons.Rounded.ArrowBack, "返回",
                        onClick = { query = ""; group = null }, size = 40.dp,
                    )
                    Text(
                        label(group.orEmpty()), color = TextMain, fontSize = 22.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 14.dp),
                    )
                }
            }
            BasicTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                textStyle = TextStyle(color = TextMain, fontSize = 15.sp),
                cursorBrush = SolidColor(DeckA),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                decorationBox = { field ->
                    Box {
                        if (query.isEmpty()) Text("搜索当前列表", color = Muted, fontSize = 15.sp)
                        field()
                    }
                },
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (songs != null) "${songs.size} 首" else "${shownGroups.size} 个${tab.label}",
                    color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f).padding(start = 12.dp),
                )
                if (songs == null) {
                    TextButton(onClick = { sortByCount = !sortByCount }) {
                        Icon(Icons.Rounded.Sort, null, modifier = Modifier.size(18.dp))
                        Text(if (sortByCount) "按数量" else "按名称")
                    }
                } else {
                    TextButton(onClick = { onPlay(songs) }, enabled = songs.isNotEmpty()) {
                        Icon(Icons.Rounded.PlayArrow, null, modifier = Modifier.size(18.dp))
                        Text("播放全部")
                    }
                    TextButton(onClick = { onPlay(songs.shuffled()) }, enabled = songs.isNotEmpty()) {
                        Icon(Icons.Rounded.Shuffle, null, modifier = Modifier.size(18.dp))
                        Text("随机播放")
                    }
                }
            }
        }
        // 底部留白，让列表能滚到悬浮栏上方
        val bottom = PaddingValues(
            start = 12.dp, end = 12.dp,
            bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 92.dp +
                WindowInsets.ime.asPaddingValues().calculateBottomPadding(),
        )
        key(tab, group) {
            LazyColumn(state = listState, contentPadding = bottom, modifier = Modifier.fillMaxSize()) {
                if (songs?.isEmpty() == true || (songs == null && shownGroups.isEmpty())) {
                    item {
                        Text(
                            when {
                                query.isNotEmpty() -> "没有匹配的结果"
                                tab == LibraryTab.FAVORITE -> "还没有收藏。点歌曲右侧的“更多”即可收藏"
                                else -> "暂无歌曲"
                            },
                            color = Muted, fontSize = 14.sp, modifier = Modifier.padding(16.dp),
                        )
                    }
                }
                if (songs != null) {
                    itemsIndexed(songs) { position, index ->
                        val track = tracks[index]
                        LibraryTrackRow(
                            track = track, isCurrent = track.id == currentId, bpm = bpmById[track.id],
                            // 从点中的这首开始，播完本组后面的再回到开头
                            onClick = { onPlay(songs.drop(position) + songs.take(position)) },
                        )
                    }
                } else {
                    items(shownGroups) { (name, list) ->
                        Row(
                            Modifier.fillMaxWidth().clickable { query = ""; group = name }
                                .padding(horizontal = 6.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Cover(tracks[list.first()], 46.dp, corner = 8.dp)
                            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                                Text(label(name), color = TextMain, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val detail = when (tab) {
                                    LibraryTab.ALBUM -> list.map { tracks[it].artist }.distinct()
                                        .let { if (it.size == 1) it.first() else "群星" }
                                    LibraryTab.FOLDER -> name.removePrefix("/storage/emulated/0/")
                                    else -> ""
                                }
                                Text(
                                    if (detail.isBlank()) "${list.size} 首" else "${list.size} 首 · $detail",
                                    color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Icon(Icons.Rounded.ChevronRight, null, tint = Muted)
                        }
                    }
                }
            }
        }
    }
}
