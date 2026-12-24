package com.sonicmix.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.library.Track
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback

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
    val divider = Hairline
    val haptic = LocalHapticFeedback.current
    val palette = LocalSonicPalette.current
    var rowCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    // 长按和右侧三个点打开同一个浮起菜单
    fun openMenu() {
        rowCoordinates?.takeIf { it.isAttached }?.let {
            TrackRequests.menu = TrackMenuRequest(
                track, Rect(it.positionInRoot(), it.size.toSize()), isCurrent, bpm,
                onClick, onRemoveFromPlaylist, palette,
            )
        }
    }
    Row(
        Modifier.fillMaxWidth()
            // 浮起时隐藏原行，看起来是整条被“提”了出来
            .graphicsLayer { alpha = if (TrackRequests.menu?.track?.id == track.id) 0f else 1f }
            .drawBehind {
                // 行间分隔线，从标题处起（让开封面）
                drawLine(divider, Offset(66.dp.toPx(), size.height), Offset(size.width, size.height), 1.dp.toPx())
            }
            .onGloballyPositioned { rowCoordinates = it }
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    openMenu()
                },
            )
            .padding(start = 6.dp, end = 2.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TrackRowInfo(track, isCurrent, bpm)
        Box(
            Modifier.size(40.dp).clip(CircleShape).clickable { openMenu() },
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Rounded.MoreVert, "更多", tint = TextMain, modifier = Modifier.size(22.dp)) }
    }
}

/** 歌曲行的封面、标题与 BPM；列表行和长按浮起的条目共用，保证两者一模一样。 */
@Composable
internal fun RowScope.TrackRowInfo(track: Track, isCurrent: Boolean, bpm: Int?) {
    val titleColor = if (isCurrent) DeckA else TextMain
    val subColor = if (isCurrent) DeckA.copy(alpha = .85f) else Muted
    val subtitle = if (track.album.isNotBlank()) "${track.artist} - ${track.album}" else track.artist
    Cover(track, 46.dp, corner = 8.dp)
    Column(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
        Text(track.title, color = titleColor, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(subtitle, color = subColor, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    Box(Modifier.width(56.dp), contentAlignment = Alignment.Center) {
        if (bpm != null && bpm > 0) {
            Text("$bpm BPM", color = DeckB, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}
