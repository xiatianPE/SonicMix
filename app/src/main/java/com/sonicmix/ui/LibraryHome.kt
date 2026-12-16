package com.sonicmix.ui

import androidx.compose.foundation.background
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
import androidx.compose.material.icons.rounded.Add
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.library.Track
import com.sonicmix.library.UserPlaylist
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import java.util.Locale

/** 无损音质标识：>= 1.4 Mbps 的无损 → HR（Hi-Res），其余无损 → SQ；有损格式不显示。 */
private fun qualityTag(track: Track): Pair<String, Color>? {
    val ext = track.filePath.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val lossless = ext in setOf("flac", "wav", "ape", "alac", "aiff", "aif", "wv", "dsf", "dff")
    return when {
        lossless && track.bitrate >= 1_400_000L -> "HR" to Color(0xFFF2A900)
        lossless -> "SQ" to Color(0xFF1E88E5)
        else -> null
    }
}

/**
 * 曲库歌曲行（参考 Salt Player）：46dp 小圆角封面 · 大字标题 · 第二行「音质标 + 歌手 - 专辑」·
 * 右侧「+」加入歌单、「⋮」更多。当前播放的歌曲整行文字用强调色，不再铺底色。
 */
@Composable
internal fun LibraryTrackRow(
    track: Track,
    isCurrent: Boolean,
    playlists: List<UserPlaylist>,
    onClick: () -> Unit,
    onAddToPlaylist: (UserPlaylist) -> Unit,
) {
    var addMenu by remember { mutableStateOf(false) }
    var moreMenu by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    val titleColor = if (isCurrent) DeckA else TextMain
    val subColor = if (isCurrent) DeckA.copy(alpha = .85f) else Muted
    val tag = qualityTag(track)
    val subtitle = if (track.album.isNotBlank()) "${track.artist} - ${track.album}" else track.artist

    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 6.dp, end = 2.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(track, 46.dp, corner = 8.dp)
        Column(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
            Text(track.title, color = titleColor, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (tag != null) {
                    Text(
                        tag.first, color = tag.second, fontSize = 9.5.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(end = 6.dp)
                            .background(tag.second.copy(alpha = .16f), RoundedCornerShape(3.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
                Text(subtitle, color = subColor, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Box {
            Box(
                Modifier.size(34.dp).clip(CircleShape).clickable { addMenu = true },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(24.dp).background(TextMain.copy(alpha = .08f), CircleShape), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Add, "加入播放列表", tint = Muted, modifier = Modifier.size(16.dp))
                }
            }
            DropdownMenu(expanded = addMenu, onDismissRequest = { addMenu = false }) {
                if (playlists.isEmpty()) {
                    DropdownMenuItem(text = { Text("还没有播放列表") }, onClick = { addMenu = false }, enabled = false)
                } else {
                    playlists.forEach { playlist ->
                        DropdownMenuItem(
                            text = { Text("加入「${playlist.name}」") },
                            onClick = { addMenu = false; onAddToPlaylist(playlist) },
                        )
                    }
                }
            }
        }
        Box {
            Box(
                Modifier.size(40.dp).clip(CircleShape).clickable { moreMenu = true },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.MoreVert, "更多", tint = TextMain, modifier = Modifier.size(22.dp)) }
            DropdownMenu(expanded = moreMenu, onDismissRequest = { moreMenu = false }) {
                DropdownMenuItem(text = { Text("播放") }, onClick = { moreMenu = false; onClick() })
                DropdownMenuItem(text = { Text("歌曲信息") }, onClick = { moreMenu = false; showInfo = true })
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
