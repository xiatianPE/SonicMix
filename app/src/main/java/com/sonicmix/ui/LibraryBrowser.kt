package com.sonicmix.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeEffect
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.library.Track

private enum class LibraryTab(val label: String, val keyOf: (Track) -> String) {
    ALBUM("专辑", { it.album.ifBlank { "未知专辑" } }),
    ARTIST("歌手", { it.artist.ifBlank { "未知歌手" } }),
    FOLDER("文件夹", { it.filePath.substringBeforeLast('/', "").substringAfterLast('/').ifBlank { "其他" } }),
}

/** 资料库：按专辑 / 歌手 / 文件夹浏览。[onPlay] 收到曲目下标列表，从第一首开始播。 */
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
    var tab by rememberSaveable { mutableStateOf(LibraryTab.ALBUM) }
    var group by rememberSaveable { mutableStateOf<String?>(null) }
    val groups = remember(tracks, tab) {
        tracks.indices.groupBy { tab.keyOf(tracks[it]) }.toList().sortedBy { librarySortText(it.first) }
    }
    val songs = groups.firstOrNull { it.first == group }?.second
    val back = { if (group != null) group = null else onClose() }
    val listState = rememberLazyListState()
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) onScrollStarted()
    }
    BackHandler(onBack = back)

    Column(modifier.fillMaxSize().topBarsPadding()) {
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
        } else {
            Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                FlatCircleButton(Icons.Rounded.ArrowBack, "返回", onClick = back, size = 40.dp)
                Text(
                    group.orEmpty(), color = TextMain, fontSize = 22.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 14.dp),
                )
            }
        }
        if (group == null) {
            Row {
                LibraryTab.values().forEach {
                    Text(
                        it.label, color = if (it == tab) DeckA else Muted, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable { tab = it }.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }
        }
        }
        // 底部留白，让列表能滚到悬浮栏上方
        val bottom = PaddingValues(bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 92.dp)
        key(tab, group) {
            LazyColumn(state = listState, contentPadding = bottom) {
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
                    itemsIndexed(groups) { _, (name, list) ->
                        Row(
                            Modifier.fillMaxWidth().clickable { group = name }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Cover(tracks[list.first()], 46.dp, corner = 8.dp)
                            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                                Text(name, color = TextMain, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${list.size} 首", color = Muted, fontSize = 13.sp)
                            }
                            Icon(Icons.Rounded.ChevronRight, null, tint = Muted)
                        }
                    }
                }
            }
        }
    }
}
