package com.sonicmix.ui

import android.content.res.Configuration
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toSize
import com.sonicmix.PlaybackController
import com.sonicmix.library.PlaylistTransitions
import com.sonicmix.library.Track

/** 网格单元：封面在上，下面一行标题和一行小字。长按歌曲打开菜单。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CoverCell(
    cover: Track?,
    title: String,
    subtitle: String,
    highlighted: Boolean,
    onClick: () -> Unit,
    /** 非空 = 单元代表一首歌。 */
    menuTrack: Track? = null,
    bpm: Int? = null,
    /** 点击时回报单元在根布局里的位置，专辑详情从这里展开。 */
    onBounds: ((Rect) -> Unit)? = null,
) {
    val palette = LocalSonicPalette.current
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    Column(
        Modifier.fillMaxWidth()
            .onGloballyPositioned { coords = it }
            .combinedClickable(
                onClick = {
                    coords?.takeIf { it.isAttached }?.let { onBounds?.invoke(Rect(it.positionInRoot(), it.size.toSize())) }
                    onClick()
                },
                onLongClick = menuTrack?.let { track ->
                    {
                        coords?.takeIf { it.isAttached }?.let {
                            TrackRequests.menu = TrackMenuRequest(
                                track, Rect(it.positionInRoot(), it.size.toSize()), highlighted, bpm,
                                onClick, null, palette, isCover = true,
                            )
                        }
                        Unit
                    }
                },
            )
            .padding(vertical = 6.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (cover != null) Cover(cover, maxWidth, corner = 10.dp)
            else Box(Modifier.size(maxWidth).clip(RoundedCornerShape(10.dp)).background(SurfaceHigh))
        }
        Text(title, color = if (highlighted) DeckA else TextMain, fontSize = 13.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 5.dp))
        Text(subtitle, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun PillButton(icon: ImageVector, text: String, modifier: Modifier, onClick: () -> Unit) {
    Row(
        modifier.clip(RoundedCornerShape(12.dp)).background(TextMain.copy(alpha = .10f))
            .clickable(onClick = onClick).padding(vertical = 11.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = DeckA, modifier = Modifier.size(20.dp))
        Text(text, color = DeckA, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 6.dp))
    }
}

/**
 * 苹果音乐式的专辑 / 歌单 / 歌手详情：大封面、标题、播放与随机，下面是曲目表。
 * 竖屏上下排列；横屏封面信息在左、曲目在右。
 */
@Composable
internal fun CollectionDetail(
    title: String,
    isAlbum: Boolean,
    songs: List<Int>,
    tracks: List<Track>,
    currentId: Long?,
    bpmById: Map<Long, Int>,
    /** 非空 = 这是一个自建歌单。 */
    playlist: String?,
    showTransitions: Boolean,
    onPlay: (List<Int>) -> Unit,
    onBack: () -> Unit,
    onDelete: () -> Unit,
    onRemove: (String, Track) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var confirmDelete by remember(title) { mutableStateOf(false) }
    val play: (List<Int>) -> Unit = {
        PlaylistTransitions.setActive(context, playlist)
        onPlay(it)
    }
    val artists = songs.map { tracks[it].artist }.distinct()
    val subtitle = if (artists.size == 1) artists.first() else if (playlist != null) "歌单" else "群星"
    val minutes = songs.sumOf { tracks[it].durationMs } / 60_000
    val cover = songs.firstOrNull()?.let { tracks[it] }

    val info: @Composable (androidx.compose.ui.unit.Dp) -> Unit = { coverSize ->
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (cover != null) Cover(cover, coverSize, corner = 12.dp)
            Text(title, color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 10.dp))
            Text(subtitle, color = DeckA, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${songs.size} 首 · $minutes 分钟", color = Muted, fontSize = 12.sp)
            Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PillButton(Icons.Rounded.PlayArrow, "播放", Modifier.weight(1f)) { if (songs.isNotEmpty()) play(songs) }
                PillButton(Icons.Rounded.Shuffle, "随机", Modifier.weight(1f)) { if (songs.isNotEmpty()) play(songs.shuffled()) }
            }
            if (playlist != null) TextButton(onClick = { if (confirmDelete) onDelete() else confirmDelete = true }) {
                Text(if (confirmDelete) "确认删除" else "删除歌单")
            }
        }
    }
    val topBar: @Composable () -> Unit = {
        FlatCircleButton(Icons.Rounded.ArrowBack, "返回", onClick = onBack, size = 38.dp)
    }
    val bottom = PaddingValues(
        start = 16.dp, end = 12.dp,
        bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 92.dp,
    )
    val list: @Composable (Boolean, Modifier) -> Unit = { withHeader, listModifier ->
        LazyColumn(contentPadding = bottom, modifier = listModifier) {
            if (withHeader) item { Box(Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) { info(230.dp) } }
            itemsIndexed(songs) { position, index ->
                val track = tracks[index]
                val onClick = { play(songs.drop(position) + songs.take(position)) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 专辑按苹果样式带序号
                    if (isAlbum) Text("${position + 1}", color = Muted, fontSize = 14.sp,
                        textAlign = TextAlign.Center, modifier = Modifier.width(28.dp))
                    Box(Modifier.weight(1f)) {
                        LibraryTrackRow(
                            track = track, isCurrent = track.id == currentId, bpm = bpmById[track.id],
                            onClick = onClick,
                            onRemoveFromPlaylist = playlist?.let { name -> { onRemove(name, track) } },
                        )
                    }
                }
                val next = songs.getOrNull(position + 1)
                if (playlist != null && next != null && showTransitions) {
                    TransitionEntry(playlist, track, tracks[next]) {
                        PlaylistTransitions.setActive(context, playlist)
                        PlaybackController.peek()?.previewTransition(songs.drop(position))
                    }
                }
            }
        }
    }
    if (isLandscape) {
        Row(modifier) {
            Column(
                Modifier.width(240.dp).fillMaxHeight().verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp).padding(bottom = 16.dp),
            ) {
                topBar()
                info(150.dp)
            }
            list(false, Modifier.weight(1f).fillMaxHeight())
        }
    } else {
        Column(modifier) {
            Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { topBar() }
            list(true, Modifier.fillMaxSize())
        }
    }
}
