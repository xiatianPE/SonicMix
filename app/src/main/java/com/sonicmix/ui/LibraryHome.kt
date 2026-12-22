package com.sonicmix.ui

import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.SortByAlpha
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.library.Track
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import java.util.Locale

/**
 * 曲库歌曲行：封面、标题、BPM 与歌手/专辑信息；右侧保留更多操作。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LibraryTrackRow(
    track: Track,
    isCurrent: Boolean,
    bpm: Int?,
    onClick: () -> Unit,
    /** 非空 = 这一行在某个歌单里，菜单显示“从歌单移除”。 */
    onRemoveFromPlaylist: (() -> Unit)? = null,
) {
    val commands = LocalPlaybackActions.current
    var moreMenu by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val favorite = Favorites.contains(context, track)
    val titleColor = if (isCurrent) DeckA else TextMain
    val subColor = if (isCurrent) DeckA.copy(alpha = .85f) else Muted
    val subtitle = if (track.album.isNotBlank()) "${track.artist} - ${track.album}" else track.artist

    val divider = Hairline
    val haptic = LocalHapticFeedback.current
    var rowCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    Row(
        Modifier.fillMaxWidth()
            .drawBehind {
                // 行间分隔线，从标题处起（让开封面）
                drawLine(divider, Offset(66.dp.toPx(), size.height), Offset(size.width, size.height), 1.dp.toPx())
            }
            .onGloballyPositioned { rowCoordinates = it }
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    rowCoordinates?.takeIf { it.isAttached }?.let {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        TrackRequests.menu = TrackMenuRequest(track, it.boundsInRoot(), onClick, onRemoveFromPlaylist)
                    }
                },
            )
            .padding(start = 6.dp, end = 2.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(track, 46.dp, corner = 8.dp)
        Column(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
            Text(track.title, color = titleColor, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = subColor, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(
            Modifier.width(56.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (bpm != null && bpm > 0) {
                Text(
                    "$bpm BPM",
                    color = DeckB,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
        Box {
            Box(
                Modifier.size(40.dp).clip(CircleShape).clickable { moreMenu = true },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.MoreVert, "更多", tint = TextMain, modifier = Modifier.size(22.dp)) }
            DropdownMenu(expanded = moreMenu, onDismissRequest = { moreMenu = false }) {
                DropdownMenuItem(
                    text = { Text("播放") },
                    leadingIcon = { Icon(Icons.Rounded.PlayArrow, null) },
                    onClick = { moreMenu = false; onClick() })
                DropdownMenuItem(
                    text = { Text("下一首播放") },
                    onClick = { moreMenu = false; commands?.playNext(track.id) })
                DropdownMenuItem(
                    text = { Text("加入队列") },
                    onClick = { moreMenu = false; commands?.addToQueue(track.id) })
                DropdownMenuItem(
                    text = { Text("添加到歌单") },
                    onClick = { moreMenu = false; TrackRequests.addToPlaylist = track })
                if (onRemoveFromPlaylist != null) DropdownMenuItem(
                    text = { Text("从歌单移除") },
                    onClick = { moreMenu = false; onRemoveFromPlaylist() })
                DropdownMenuItem(
                    text = { Text(if (favorite) "取消收藏" else "收藏") },
                    leadingIcon = { Icon(if (favorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder, null) },
                    onClick = { moreMenu = false; Favorites.toggle(context, track) },
                )
                DropdownMenuItem(
                    text = { Text("歌曲信息") },
                    leadingIcon = { Icon(Icons.Rounded.Info, null) },
                    onClick = { moreMenu = false; showInfo = true })
                DropdownMenuItem(
                    text = { Text("删除本地文件") },
                    onClick = { moreMenu = false; TrackRequests.delete = track })
            }
        }
    }

    if (showInfo) {
        AlertDialog(
            onDismissRequest = { showInfo = false },
            confirmButton = { TextButton(onClick = { showInfo = false }) { Text("关闭") } },
            title = { Text(track.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    Text("歌手：${track.artist}", fontSize = 13.sp)
                    if (track.album.isNotBlank()) Text("专辑：${track.album}", fontSize = 13.sp)
                    if (track.bitrate > 0L) Text("码率：${track.bitrate / 1000} kbps", fontSize = 13.sp)
                    Text("路径：${track.filePath}", fontSize = 12.sp)
                }
            },
        )
    }
}
