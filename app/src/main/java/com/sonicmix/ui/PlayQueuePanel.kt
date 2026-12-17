package com.sonicmix.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.sonicmix.PlaybackMode
import com.sonicmix.library.Track
import kotlin.math.roundToInt

/** 每一行固定高度：拖动排序按“行数”换算位置，不依赖布局回读。 */
private val QueueRowHeight = 66.dp

/**
 * 真正的播放队列（不是歌单）：
 *  - 顶部是当前歌曲，下面一行 “第几首 / 共几首 · 播放队列 · 清除”；
 *  - 列表就是 displayOrder，当前曲目高亮，点哪首播哪首（队列顺序不变）；
 *  - 长按行拖动排序，只能调整当前曲目之后的待播部分；
 *  - 底部左边是播放模式胶囊（点击切换），右边是操作提示；
 *  - 在头部区域下滑即可返回。
 */
@Composable
internal fun PlayQueueScreen(
    tracks: List<Track>,
    displayOrder: List<Int>,
    currentIndex: Int,
    playbackMode: PlaybackMode,
    onPlayAt: (Int) -> Unit,
    onMove: (fromPosition: Int, toPosition: Int) -> Unit,
    onClear: () -> Unit,
    onPlaybackModeChange: (PlaybackMode) -> Unit,
    onClose: () -> Unit,
    reveal: () -> Float,
    coverVisible: () -> Boolean,
    onCoverBounds: (Rect) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val rowPx = with(LocalDensity.current) { QueueRowHeight.toPx() }
    val listState = rememberLazyListState()
    val latestDisplayOrder by rememberUpdatedState(displayOrder)

    // 本地副本：拖动过程中只改它，松手后一次性提交给播放控制器
    var order by remember { mutableStateOf(displayOrder) }
    var draggingTrack by remember { mutableIntStateOf(-1) }
    var dragStartPos by remember { mutableIntStateOf(-1) }
    var dragTotal by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(displayOrder) { if (draggingTrack < 0) order = displayOrder }

    // 打开 / 关闭时：封面先飞，文字、列表、底栏稍后再淡入并上浮
    val staged: GraphicsLayerScope.() -> Unit = {
        val r = ((reveal() - 0.30f) / 0.70f).coerceIn(0f, 1f)
        alpha = r
        translationY = (1f - r) * 44.dp.toPx()
    }
    val textLayer: GraphicsLayerScope.() -> Unit = {
        alpha = ((reveal() - 0.45f) / 0.55f).coerceIn(0f, 1f)
    }

    val currentTrack = tracks.getOrNull(currentIndex)
    val currentPos = order.indexOf(currentIndex)
    val hasUpcoming = currentPos in 0 until order.lastIndex

    // 打开时把当前曲目滚到靠上的位置
    LaunchedEffect(Unit) {
        val pos = order.indexOf(currentIndex)
        if (pos > 1) listState.scrollToItem(pos - 1)
    }

    Column(modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } }) {
        // ---------- 头部：当前歌曲 + 标题行（下滑返回） ----------
        Column(
            Modifier.pointerInput(Unit) {
                var acc = 0f
                detectVerticalDragGestures(
                    onDragStart = { acc = 0f },
                    onDragEnd = { if (acc > 80.dp.toPx()) onClose() },
                    onDragCancel = { acc = 0f },
                ) { change, amount ->
                    change.consume()
                    acc += amount
                }
            }
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (currentTrack != null) {
                    Cover(
                        currentTrack, 60.dp,
                        Modifier
                            .graphicsLayer { alpha = if (coverVisible()) 1f else 0f }
                            .onGloballyPositioned { onCoverBounds(it.boundsInRoot()) },
                        corner = 12.dp,
                    )
                } else Spacer(Modifier.size(60.dp))
                Column(Modifier.weight(1f).padding(start = 16.dp).graphicsLayer(textLayer)) {
                    Text(
                        currentTrack?.title ?: "没有正在播放的歌曲",
                        color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (currentTrack != null) {
                        Text(
                            trackSubtitle(currentTrack),
                            color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Box(
                Modifier.fillMaxWidth().padding(horizontal = 22.dp).height(52.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "${if (currentPos >= 0) currentPos + 1 else 0} / ${order.size}",
                    color = Muted, fontSize = 14.sp,
                    modifier = Modifier.align(Alignment.CenterStart),
                )
                Text("播放队列", color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Text(
                    "清除",
                    color = Muted.copy(alpha = if (hasUpcoming) 1f else .4f),
                    fontSize = 14.sp,
                    modifier = Modifier.align(Alignment.CenterEnd)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = hasUpcoming) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onClear()
                        }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
            HorizontalDivider(Modifier.padding(horizontal = 22.dp), color = Hairline)
        }

        // ---------- 队列 ----------
        if (order.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("队列是空的，从曲库选择歌曲开始播放", color = Muted, fontSize = 13.sp)
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth().graphicsLayer(staged),
                contentPadding = PaddingValues(horizontal = 22.dp, vertical = 8.dp),
            ) {
                itemsIndexed(order, key = { _, trackIndex -> trackIndex }) { pos, trackIndex ->
                    val track = tracks.getOrNull(trackIndex) ?: return@itemsIndexed
                    val isCurrent = trackIndex == currentIndex
                    val draggable = currentPos in 0 until pos
                    val isDragging = draggingTrack == trackIndex
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(QueueRowHeight)
                            .then(if (isDragging) Modifier else Modifier.animateItem())
                            .zIndex(if (isDragging) 1f else 0f)
                            .graphicsLayer {
                                if (isDragging) {
                                    // 总位移减去“已经换过的行数”，手指下面始终是被拖动的那一行
                                    translationY = dragTotal - (order.indexOf(trackIndex) - dragStartPos) * rowPx
                                    scaleX = 1.02f
                                    scaleY = 1.02f
                                }
                            }
                            // 队列行保持真正透明：不套用全局 rowFill/玻璃底色，让页面流光背景直接透出。
                            .clip(RoundedCornerShape(20.dp))
                            .then(
                                when {
                                    isDragging -> Modifier.background(TextMain.copy(alpha = .10f), RoundedCornerShape(20.dp))
                                    isCurrent -> Modifier.background(TextMain.copy(alpha = .055f), RoundedCornerShape(20.dp))
                                    else -> Modifier
                                }
                            )
                            .clickable { onPlayAt(trackIndex) }
                            .then(
                                if (draggable) Modifier.pointerInput(trackIndex, draggable) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            draggingTrack = trackIndex
                                            dragStartPos = order.indexOf(trackIndex)
                                            dragTotal = 0f
                                        },
                                        onDrag = { change, amount ->
                                            change.consume()
                                            dragTotal += amount.y
                                            val minPos = (order.indexOf(currentIndex) + 1).coerceAtLeast(0)
                                            val target = (dragStartPos + (dragTotal / rowPx).roundToInt())
                                                .coerceIn(minPos, order.lastIndex)
                                            val from = order.indexOf(trackIndex)
                                            if (from >= 0 && target != from) {
                                                order = order.toMutableList().apply {
                                                    removeAt(from)
                                                    add(target, trackIndex)
                                                }
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                        },
                                        onDragEnd = {
                                            val from = dragStartPos
                                            val to = order.indexOf(trackIndex)
                                            draggingTrack = -1
                                            dragStartPos = -1
                                            dragTotal = 0f
                                            if (from >= 0 && to >= 0 && from != to) onMove(from, to)
                                        },
                                        onDragCancel = {
                                            draggingTrack = -1
                                            dragStartPos = -1
                                            dragTotal = 0f
                                            order = latestDisplayOrder
                                        },
                                    )
                                } else Modifier
                            )
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                track.title,
                                color = TextMain, fontSize = 16.sp,
                                fontWeight = if (isCurrent) FontWeight.Medium else FontWeight.Normal,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                trackSubtitle(track),
                                color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        // 拖动把手：一条短横线；不能拖动的行（已播放 / 当前）更淡
                        Box(
                            Modifier.width(16.dp).height(2.dp).clip(CircleShape)
                                .background(TextMain.copy(alpha = if (draggable) .55f else .25f))
                        )
                    }
                }
            }
        }

        // ---------- 底部：模式胶囊 + 操作提示 ----------
        HorizontalDivider(Modifier.padding(horizontal = 22.dp), color = Hairline)
        Row(
            Modifier.fillMaxWidth().graphicsLayer(staged).padding(horizontal = 22.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onPlaybackModeChange(nextPlaybackMode(playbackMode))
                    }
                    .padding(horizontal = 18.dp, vertical = 10.dp),
            ) {
                Text(playbackMode.shortLabel(), color = TextMain, fontSize = 14.sp)
            }
            Spacer(Modifier.weight(1f))
            Text("长按拖动排序 · 下滑返回", color = Muted, fontSize = 12.sp)
        }
    }
}

private fun trackSubtitle(track: Track): String =
    listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "未知艺术家" }
