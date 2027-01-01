package com.sonicmix.ui

import dev.chrisbanes.haze.hazeSource
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.ViewColumn
import androidx.compose.material.icons.rounded.SortByAlpha
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Animatable
import kotlinx.coroutines.launch
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalConfiguration
import android.content.res.Configuration
import androidx.compose.material.icons.rounded.Sort
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.LibraryMusic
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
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
import com.sonicmix.PlaybackController
import com.sonicmix.library.PlaylistTransitions
import com.sonicmix.library.Track
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeEffect

internal enum class LibraryTab(val label: String, val icon: ImageVector, val grouped: Boolean, val keyOf: (Track) -> String) {
    // 只在横屏出现：合并进来的曲库
    SONG("歌曲", Icons.Rounded.MusicNote, false, { "" }),
    ALBUM("专辑", Icons.Rounded.Album, true, { it.album.ifBlank { "未知专辑" } }),
    ARTIST("歌手", Icons.Rounded.Person, true, { it.artist.ifBlank { "未知歌手" } }),
    // 用完整路径分组，不同位置的同名文件夹不会混在一起
    FOLDER("文件夹", Icons.Rounded.Folder, true, { it.filePath.substringBeforeLast('/', "") }),
    FAVORITE("收藏", Icons.Rounded.Favorite, false, { "" }),
    // 分组来自自建歌单，不按曲目字段归类
    PLAYLIST("歌单", Icons.Rounded.LibraryMusic, true, { "" }),
    RECENT("最近更新", Icons.Rounded.History, false, { "" }),
}

private const val RECENT_LIMIT = 100

/** 资料库的浏览状态。在资料库节点之外持有，节点重建或暂时离开都不丢。 */
internal class LibraryBrowserState(
    private val tabState: MutableState<LibraryTab>,
    private val groupState: MutableState<String?>,
    private val queryState: MutableState<String>,
    private val sortByCountState: MutableState<Boolean>,
    val rootStates: List<LazyListState>,
) {
    var tab by tabState
    var group by groupState
    var query by queryState
    var sortByCount by sortByCountState
    /** 从歌曲菜单“查看歌手 / 专辑”进来时非空：返回直接回到进来之前的页面。 */
    var returnTo by mutableStateOf<(() -> Unit)?>(null)
}

@Composable
internal fun rememberLibraryBrowserState(): LibraryBrowserState {
    val tab = rememberSaveable { mutableStateOf(LibraryTab.ALBUM) }
    val group = rememberSaveable { mutableStateOf<String?>(null) }
    val query = rememberSaveable { mutableStateOf("") }
    val sortByCount = rememberSaveable { mutableStateOf(false) }
    // 每个分类各记各的滚动位置
    val rootStates = LibraryTab.values().map { key(it) { rememberLazyListState() } }
    return remember { LibraryBrowserState(tab, group, query, sortByCount, rootStates) }
}

/** 资料库：专辑 / 歌手 / 文件夹 / 收藏 / 最近更新。[onPlay] 收到曲目下标列表，从第一首开始播。 */
@Composable
internal fun LibraryBrowser(
    state: LibraryBrowserState,
    /** 底部搜索框的关键词；null 表示底部搜索未打开。 */
    searchQuery: String?,
    backEnabled: Boolean,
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
    var tab by state::tab
    var group by state::group
    var query by state::query
    var sortByCount by state::sortByCount
    val filterText = searchQuery ?: query
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var mergedOnce by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(isLandscape) {
        if (isLandscape && !mergedOnce && group == null && state.returnTo == null) { tab = LibraryTab.SONG; mergedOnce = true }
        if (!isLandscape && tab == LibraryTab.SONG) { tab = LibraryTab.ALBUM; mergedOnce = false }
    }
    val sortPrefs = remember { context.getSharedPreferences("sonicmix_library_settings", android.content.Context.MODE_PRIVATE) }
    var sortMode by remember { mutableStateOf(sortPrefs.getString("library_sort_mode", "title") ?: "title") }
    var ascending by rememberSaveable { mutableStateOf(true) }
    var sortMenu by remember { mutableStateOf(false) }
    var viewMode by remember { mutableStateOf(sortPrefs.getString("library_view_mode", "grid") ?: "grid") }
    val viewModes = listOf("grid" to "封面网格", "double" to "双列列表", "single" to "单列列表")
    fun changeView(mode: String) {
        viewMode = mode
        sortPrefs.edit().putString("library_view_mode", mode).apply()
    }
    val allSongs = remember(tracks, sortMode, ascending) {
        val sorted = when (sortMode) {
            "artist" -> tracks.indices.sortedBy { librarySortText(tracks[it].artist) }
            "recent" -> tracks.indices.sortedByDescending { tracks[it].modifiedTimeSec }
            "duration" -> tracks.indices.sortedBy { tracks[it].durationMs }
            else -> tracks.indices.sortedBy { librarySortText(tracks[it].title) }
        }
        if (ascending) sorted else sorted.reversed()
    }

    fun label(key: String) =
        if (tab == LibraryTab.FOLDER) key.substringAfterLast('/').ifBlank { "其他" } else key
    fun matches(track: Track) = filterText.isBlank() || track.title.contains(filterText, true) ||
        track.artist.contains(filterText, true) || track.album.contains(filterText, true)

    var creatingPlaylist by remember { mutableStateOf(false) }
    val playlists = if (tab == LibraryTab.PLAYLIST) Playlists.all(context) else emptyList()
    val groups = remember(tracks, tab, playlists) {
        if (tab == LibraryTab.PLAYLIST) Playlists.groups(context, tracks)
        else if (!tab.grouped) emptyList()
        else tracks.indices.groupBy { tab.keyOf(tracks[it]) }.toList()
            .map { (key, list) -> key to list.sortedBy { librarySortText(tracks[it].title) } }
            .sortedBy { librarySortText(label(it.first)) }
    }
    // 重新扫描后分组可能已经不存在，退回列表页
    LaunchedEffect(groups) {
        if (tracks.isNotEmpty() && group != null && groups.none { it.first == group }) group = null
    }
    // 分组名匹配，或组内有匹配的歌曲
    val shownGroups = groups.filter { (name, list) ->
        label(name).contains(filterText, true) || list.any { matches(tracks[it]) }
    }
        .let { list -> if (sortByCount) list.sortedByDescending { it.second.size } else list }
    // null 表示当前显示的是分组列表
    val songs: List<Int>? = when {
        group != null -> groups.firstOrNull { it.first == group }?.second.orEmpty()
        tab == LibraryTab.SONG -> allSongs
        tab == LibraryTab.FAVORITE -> tracks.indices.filter { Favorites.contains(context, tracks[it]) }
            .sortedBy { librarySortText(tracks[it].title) }
        tab == LibraryTab.RECENT -> tracks.indices.sortedByDescending { tracks[it].modifiedTimeSec }
            .take(RECENT_LIMIT)
        else -> null
    }?.filter {
        // 按分组名搜到的分组，点进去显示组内全部歌曲
        matches(tracks[it]) || group?.let { name -> label(name).contains(filterText, true) } == true
    }

    val back = {
        if (query.isNotEmpty()) query = ""
        else state.returnTo?.invoke() ?: run { if (group != null) group = null else onClose() }
    }
    val listState = state.rootStates[tab.ordinal]
    // 详情页盖在列表上面，列表本身始终按“没有进入分组”来画，收回时才有东西可落
    val listSongs = if (group != null) null else songs

    // 专辑展开 / 收回
    var shownGroup by remember { mutableStateOf(group) }
    var origin by remember { mutableStateOf<Rect?>(null) }
    var containerPos by remember { mutableStateOf(Offset.Zero) }
    val reveal = remember { Animatable(if (group != null) 1f else 0f) }
    LaunchedEffect(group) {
        if (group != null) {
            shownGroup = group
            reveal.animateTo(1f, tween(380, easing = FastOutSlowInEasing))
        } else if (shownGroup != null) {
            reveal.animateTo(0f, tween(320, easing = FastOutSlowInEasing))
            shownGroup = null
            origin = null
        }
    }
    val covered by remember { derivedStateOf { reveal.value >= 1f } }
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) onScrollStarted()
    }
    BackHandler(enabled = backEnabled, onBack = back)

    val screenWidth = LocalConfiguration.current.screenWidthDp
    val columns = when (viewMode) {
        // 横屏要扣掉左侧分类栏
        "grid" -> ((screenWidth - if (isLandscape) 184 else 0) / if (isLandscape) 140 else 118).coerceIn(2, 7)
        "double" -> 2
        else -> 1
    }
    // 字母索引：和曲库页同一套分组规则，只在列表按名称排列时显示
    val indexNames: List<String>? = when {
        listSongs == null -> if (sortByCount) null else shownGroups.map { label(it.first) }
        tab == LibraryTab.SONG && sortMode == "artist" -> listSongs.map { tracks[it].artist }
        (tab == LibraryTab.RECENT || (tab == LibraryTab.SONG && sortMode != "title")) -> null
        tab == LibraryTab.PLAYLIST -> null
        else -> listSongs.map { tracks[it].title }
    }
    val letters = LinkedHashMap<String, Int>().also { map ->
        indexNames?.forEachIndexed { i, name -> map.getOrPut(libraryIndexKey(name)) { i } }
    }
    val indexScope = rememberCoroutineScope()
    val alphabet: @Composable BoxScope.() -> Unit = {
        if (letters.size > 1) {
            val keys = letters.keys.toList()
            BoxWithConstraints(
                Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(22.dp)
                    .padding(top = if (isLandscape) 56.dp else 8.dp, bottom = if (isLandscape) 72.dp else 104.dp),
            ) {
                val slot = minOf(14.dp, maxHeight / keys.size)
                val size = with(LocalDensity.current) { minOf(9.sp.toPx(), slot.toPx() * .85f).toSp() }
                val top = (maxHeight - slot * keys.size) / 2
                Column(
                    Modifier.fillMaxSize().pointerInput(letters, columns, slot) {
                        awaitEachGesture {
                            fun pick(y: Float) {
                                val key = keys[((y - top.toPx()) / slot.toPx()).toInt().coerceIn(keys.indices)]
                                val target = letters.getValue(key) / columns
                                indexScope.launch { listState.scrollToItem(target) }
                            }
                            val down = awaitFirstDown()
                            down.consume()
                            pick(down.position.y)
                            while (true) {
                                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) break
                                change.consume()
                                pick(change.position.y)
                            }
                        }
                    },
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    keys.forEach {
                        Box(Modifier.height(slot), contentAlignment = Alignment.Center) {
                            Text(it, color = Muted, fontSize = size, lineHeight = size)
                        }
                    }
                }
            }
        }
    }
    // 横屏右上角：排序 + 显示方式合在一枚玻璃胶囊里
    val listHaze = remember { HazeState() }
    val sortBall: @Composable BoxScope.() -> Unit = {
        val canSort = listSongs == null || tab == LibraryTab.SONG
        Box(
            Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 10.dp)
                .liquidGlassFrame(CircleShape, elevation = 6.dp),
        ) {
            LiquidGlassBackdrop(listHaze, SonicLiquidGlassHazeStyle, animated = false, reflect = .8f)
            Row(Modifier.padding(horizontal = 6.dp)) {
                if (canSort) Box {
                    CapsuleAction(Icons.Rounded.SortByAlpha, "排序") { sortMenu = true }
                    DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                        if (listSongs == null) {
                            listOf(false to "按名称", true to "按数量").forEach { (byCount, name) ->
                                DropdownMenuItem(text = { Text(if (byCount == sortByCount) "$name ✓" else name) },
                                    onClick = { sortByCount = byCount; sortMenu = false })
                            }
                        } else {
                            listOf("title" to "标题", "artist" to "歌手", "recent" to "最近更新", "duration" to "时长").forEach { (mode, name) ->
                                DropdownMenuItem(
                                    text = { Text(if (mode != sortMode) name else if (ascending) "$name ↓" else "$name ↑") },
                                    onClick = {
                                        ascending = if (mode == sortMode) !ascending else true
                                        sortMode = mode
                                        sortPrefs.edit().putString("library_sort_mode", mode).apply()
                                        sortMenu = false
                                        indexScope.launch { listState.scrollToItem(0) }
                                    })
                            }
                        }
                    }
                }
                // 点一下切到下一种排列，图标显示当前是哪一种
                val index = viewModes.indexOfFirst { it.first == viewMode }.coerceAtLeast(0)
                val icon = when (viewModes[index].first) {
                    "grid" -> Icons.Rounded.GridView
                    "double" -> Icons.Rounded.ViewColumn
                    else -> Icons.AutoMirrored.Rounded.ViewList
                }
                CapsuleAction(icon, "排列方式：${viewModes[index].second}") {
                    changeView(viewModes[(index + 1) % viewModes.size].first)
                }
            }
        }
    }
    val header: @Composable () -> Unit = {
        Column(
            (if (isLandscape) Modifier.fillMaxHeight().verticalScroll(rememberScrollState()) else Modifier)
                .fillMaxWidth()
                .hazeEffect(state = hazeState, style = SonicLiquidGlassHazeStyle)
                .padding(horizontal = 16.dp)
        ) {
            run {
                // 与曲库页同一位置：左上角大标题 + 切换入口
                Text(
                    if (isLandscape) "SonicMix" else "资料库", color = TextMain, fontSize = 26.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 2.dp, vertical = 4.dp),
                )
                if (!isLandscape) LibrarySwitchLabel("资料库", onClick = onSwitch, modifier = Modifier.padding(start = 2.dp))
                if (isLandscape) {
                    LibraryTab.values().forEach {
                        val color = if (it == tab) DeckA else Muted
                        Row(
                            Modifier.fillMaxWidth().clickable { tab = it; query = ""; state.returnTo = null }
                                .padding(horizontal = 4.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(it.icon, null, tint = color, modifier = Modifier.size(20.dp))
                            Text(it.label, color = color, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(start = 10.dp))
                        }
                    }
                } else Row(Modifier.horizontalScroll(rememberScrollState())) {
                    LibraryTab.values().filter { it != LibraryTab.SONG }.forEach {
                        val color = if (it == tab) DeckA else Muted
                        Column(
                            Modifier.clickable { tab = it; query = ""; state.returnTo = null }.padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(it.icon, null, tint = color, modifier = Modifier.size(22.dp))
                            Text(it.label, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
            // 底部搜索打开时用底部的关键词，不同时显示两个搜索框
            if (searchQuery == null) BasicTextField(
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
            val countText: @Composable (Modifier) -> Unit = { countModifier ->
                Text(
                    if (listSongs != null) "${listSongs.size} 首" else "${shownGroups.size} 个${tab.label}",
                    color = Muted, fontSize = 13.sp, modifier = countModifier.padding(start = 12.dp),
                )
            }
            val actions: @Composable () -> Unit = {
                if (!isLandscape) TextButton(onClick = {
                    val i = viewModes.indexOfFirst { it.first == viewMode }
                    changeView(viewModes[(i + 1) % viewModes.size].first)
                }) { Text(viewModes.first { it.first == viewMode }.second) }
                if (listSongs == null) {
                    if (tab == LibraryTab.PLAYLIST) TextButton(onClick = { creatingPlaylist = true }) { Text("新建歌单") }
                    if (!isLandscape) TextButton(onClick = { sortByCount = !sortByCount }) {
                        Icon(Icons.Rounded.Sort, null, modifier = Modifier.size(18.dp))
                        Text(if (sortByCount) "按数量" else "按名称")
                    }
                } else {
                    TextButton(onClick = { PlaylistTransitions.setActive(context, null); onPlay(listSongs) }, enabled = listSongs.isNotEmpty()) {
                        Icon(Icons.Rounded.PlayArrow, null, modifier = Modifier.size(18.dp))
                        Text("播放全部")
                    }
                    TextButton(onClick = { PlaylistTransitions.setActive(context, null); onPlay(listSongs.shuffled()) }, enabled = listSongs.isNotEmpty()) {
                        Icon(Icons.Rounded.Shuffle, null, modifier = Modifier.size(18.dp))
                        Text("随机播放")
                    }
                }
            }
            if (isLandscape) {
                countText(Modifier.padding(vertical = 4.dp))
                actions()
            } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                countText(Modifier.weight(1f))
                actions()
            }
        }
    }
    val content: @Composable () -> Unit = {
        // 底部留白，让列表能滚到悬浮栏上方
        val bottom = PaddingValues(
            // 横屏列表可以滚到右上角胶囊下面，玻璃才有东西可折射
            top = if (isLandscape) 52.dp else 0.dp,
            start = 12.dp, end = 22.dp,
            bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 92.dp +
                WindowInsets.ime.asPaddingValues().calculateBottomPadding(),
        )
        key(tab) {
            LazyColumn(state = listState, contentPadding = bottom, modifier = Modifier.fillMaxSize()) {
                if (listSongs?.isEmpty() == true || (listSongs == null && shownGroups.isEmpty())) {
                    item {
                        Text(
                            when {
                                filterText.isNotEmpty() -> "没有匹配的结果"
                                tab == LibraryTab.FAVORITE -> "还没有收藏。点歌曲右侧的“更多”即可收藏"
                                tab == LibraryTab.PLAYLIST -> "还没有歌单，点“新建歌单”创建"
                                tab == LibraryTab.PLAYLIST -> "歌单是空的。在歌曲的“更多”里添加"
                                else -> "暂无歌曲"
                            },
                            color = Muted, fontSize = 14.sp, modifier = Modifier.padding(16.dp),
                        )
                    }
                }
                if (listSongs != null) {
                    items(listSongs.indices.toList().chunked(columns)) { positions ->
                      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                       positions.forEach { position ->
                        Box(Modifier.weight(1f)) {
                            val track = tracks[listSongs[position]]
                            // 从点中的这首开始，播完后面的再回到开头
                            val play = {
                                PlaylistTransitions.setActive(context, null)
                                onPlay(listSongs.drop(position) + listSongs.take(position))
                            }
                            if (viewMode == "grid") CoverCell(
                                track, track.title, track.artist, track.id == currentId, play,
                                menuTrack = track, bpm = bpmById[track.id],
                            ) else LibraryTrackRow(
                                track = track, isCurrent = track.id == currentId, bpm = bpmById[track.id], onClick = play,
                            )
                        }
                       }
                       repeat(columns - positions.size) { Spacer(Modifier.weight(1f)) }
                      }
                    }
                } else {
                    items(shownGroups.chunked(columns)) { rowGroups ->
                      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                       rowGroups.forEach { (name, list) ->
                        var rowBounds by remember { mutableStateOf<Rect?>(null) }
                        if (viewMode == "grid") Box(Modifier.weight(1f)) {
                            CoverCell(list.firstOrNull()?.let { tracks[it] }, label(name), "${list.size} 首", false,
                                onClick = { query = ""; group = name },
                                onBounds = { origin = it.translate(-containerPos) })
                        } else Row(
                            Modifier.weight(1f)
                                .onGloballyPositioned { rowBounds = Rect(it.positionInRoot(), it.size.toSize()) }
                                .clickable { origin = rowBounds?.translate(-containerPos); query = ""; group = name }
                                .padding(horizontal = 6.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val first = list.firstOrNull()
                            if (first != null) Cover(tracks[first], 46.dp, corner = 8.dp)
                            else Icon(Icons.Rounded.LibraryMusic, null, tint = Muted, modifier = Modifier.size(46.dp))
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
                       repeat(columns - rowGroups.size) { Spacer(Modifier.weight(1f)) }
                      }
                    }
                }
            }
        }
    }
    val rootModifier = modifier.fillMaxSize()
        // 拦住空白处的点击，避免穿透到下面的曲库列表
        .pointerInput(Unit) { detectTapGestures { } }
        .topBarsPadding()
    Box(modifier.fillMaxSize().onGloballyPositioned { containerPos = it.positionInRoot() }) {
        if (!covered || group == null) {
            val fade = Modifier.graphicsLayer { alpha = (1f - reveal.value * 2f).coerceIn(0f, 1f) }
            if (isLandscape) {
                Row(rootModifier.then(fade)) {
                    Box(Modifier.width(184.dp).fillMaxHeight()) { header() }
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        Column(Modifier.fillMaxSize().hazeSource(listHaze)) { content() }
                        alphabet()
                        sortBall()
                    }
                }
            } else {
                Column(rootModifier.then(fade)) {
                    header()
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        Column(Modifier.fillMaxSize()) { content() }
                        alphabet()
                    }
                }
            }
        }
        val openGroup = group ?: shownGroup
        if (openGroup != null) {
            val backdrop = Ink
            Box(
                Modifier.fillMaxSize().graphicsLayer {
                    val p = reveal.value.coerceIn(0f, 1f)
                    // 没有点击位置（比如从歌曲菜单进来）时从正中展开
                    val from = origin ?: Rect(size.width * .25f, size.height * .25f, size.width * .75f, size.height * .75f)
                    val k = lerp(from.width / size.width, 1f, p).coerceAtLeast(.01f)
                    transformOrigin = TransformOrigin(0f, 0f)
                    scaleX = k
                    scaleY = k
                    translationX = from.left * (1f - p)
                    translationY = from.top * (1f - p)
                    alpha = (p * 4f).coerceIn(0f, 1f)
                    val visible = lerp(from.height, size.height, p) / k
                    val radius = CornerRadius(14.dp.toPx() * (1f - p) / k)
                    clip = p < 1f
                    shape = GenericShape { s, _ -> addRoundRect(RoundRect(0f, 0f, s.width, visible, radius)) }
                }.drawBehind { drawRect(backdrop, alpha = ((1f - reveal.value) * 4f).coerceIn(0f, 1f)) },
            ) {
                CollectionDetail(
                    title = label(openGroup),
                    isAlbum = tab == LibraryTab.ALBUM,
                    songs = groups.firstOrNull { it.first == openGroup }?.second.orEmpty(),
                    tracks = tracks,
                    currentId = currentId,
                    bpmById = bpmById,
                    playlist = openGroup.takeIf { tab == LibraryTab.PLAYLIST },
                    showTransitions = filterText.isEmpty(),
                    onPlay = onPlay,
                    onBack = {
                        query = ""
                        val returnTo = state.returnTo
                        if (returnTo != null) returnTo() else group = null
                    },
                    onDelete = { Playlists.delete(context, openGroup); group = null },
                    onRemove = { name, track -> Playlists.remove(context, name, track) },
                    modifier = rootModifier,
                )
            }
        }
    }

    if (creatingPlaylist) NewPlaylistDialog(
        onDismiss = { creatingPlaylist = false },
        onCreated = { creatingPlaylist = false },
    )
}

@Composable
private fun CapsuleAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = TextMain, modifier = Modifier.size(22.dp))
    }
}

private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
