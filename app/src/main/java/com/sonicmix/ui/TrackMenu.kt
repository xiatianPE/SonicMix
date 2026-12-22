package com.sonicmix.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.library.Track
import kotlin.math.roundToInt

/** 长按歌曲行打开的菜单。bounds 是该行在根布局里的位置。 */
internal data class TrackMenuRequest(
    val track: Track,
    val bounds: Rect,
    val onPlay: () -> Unit,
    val onRemoveFromPlaylist: (() -> Unit)?,
)

private val MenuText = Color(0xFFF2F2F2)
private val MenuDim = Color(0xFF9A9CA0)

/** 菜单打开时给整个界面加模糊（Android 12+；更低版本只有压暗）。 */
@Composable
internal fun Modifier.trackMenuBackdrop(): Modifier {
    val radius = androidx.compose.animation.core.animateDpAsState(
        if (TrackRequests.menu != null) 24.dp else 0.dp, tween(220), label = "menu-blur",
    ).value
    return if (radius > 0.dp) blur(radius) else this
}

@Composable
internal fun TrackMenuOverlay() {
    val request = TrackRequests.menu ?: return
    key(request) { TrackMenuContent(request) }
}

@Composable
private fun TrackMenuContent(request: TrackMenuRequest) {
    val track = request.track
    val context = LocalContext.current
    val commands = LocalPlaybackActions.current
    val density = LocalDensity.current
    var page by remember { mutableStateOf("main") }
    var contentHeight by remember { mutableIntStateOf(0) }
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) { progress.animateTo(1f, spring(dampingRatio = .8f, stiffness = 420f)) }

    fun close() { TrackRequests.menu = null }
    fun run(action: () -> Unit) { close(); action() }
    BackHandler { if (page == "main") close() else page = "main" }

    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    BoxWithConstraints(
        Modifier.fillMaxSize()
            .background(Color.Black.copy(alpha = .55f * progress.value.coerceIn(0f, 1f)))
            .pointerInput(Unit) { detectTapGestures { close() } },
    ) {
        // 位置：尽量跟着被长按的行，放不下时向上收
        val minTop = with(density) { (topInset + 8.dp).toPx() }
        val maxBottom = with(density) { (maxHeight - bottomInset - 8.dp).toPx() }
        val top = request.bounds.top.coerceAtMost(maxBottom - contentHeight).coerceAtLeast(minTop)
        val left = with(density) { 40.dp.toPx() }
        // 起点是行里的小封面，终点是浮起的大封面
        val startX = request.bounds.left + with(density) { 6.dp.toPx() }
        val startY = request.bounds.top + with(density) { 10.dp.toPx() }

        Column(
            Modifier
                .offset {
                    val p = progress.value
                    IntOffset((startX + (left - startX) * p).roundToInt(), (startY + (top - startY) * p).roundToInt())
                }
                .width(220.dp)
                .onSizeChanged { contentHeight = it.height }
                .graphicsLayer {
                    val scale = 46f / 150f + (1f - 46f / 150f) * progress.value
                    scaleX = scale
                    scaleY = scale
                    transformOrigin = TransformOrigin(0f, 0f)
                    // 量出高度之前先不显示，避免跳一下
                    alpha = if (contentHeight == 0) 0f else 1f
                },
        ) {
            Cover(track, 150.dp, corner = 18.dp)
            Spacer(Modifier.height(10.dp))
            val shape = RoundedCornerShape(24.dp)
            Column(
                Modifier.fillMaxWidth()
                    .graphicsLayer { alpha = progress.value.coerceIn(0f, 1f) }
                    .clip(shape)
                    .background(Color(0xD92A2C30))
                    .border(1.dp, Color.White.copy(alpha = .14f), shape)
                    // 卡片空白处的点击不关闭菜单
                    .pointerInput(Unit) { detectTapGestures { } }
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 6.dp),
            ) {
                when (page) {
                    "main" -> {
                        val favorite = Favorites.contains(context, track)
                        Row(Modifier.fillMaxWidth()) {
                            QuickAction(Icons.Rounded.PlayArrow, "播放", Modifier.weight(1f)) { run(request.onPlay) }
                            QuickAction(
                                if (favorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                if (favorite) "已喜欢" else "喜欢", Modifier.weight(1f),
                            ) { Favorites.toggle(context, track) }
                            QuickAction(Icons.AutoMirrored.Rounded.FormatListBulleted, "加入队列", Modifier.weight(1f)) {
                                run { commands?.addToQueue(track.id) }
                            }
                        }
                        MenuItem("查看歌手") { run { TrackRequests.view = LibraryTab.ARTIST to LibraryTab.ARTIST.keyOf(track) } }
                        MenuItem("查看专辑") { run { TrackRequests.view = LibraryTab.ALBUM to LibraryTab.ALBUM.keyOf(track) } }
                        MenuItem("更多操作", trailing = true) { page = "more" }
                    }
                    "more" -> {
                        MenuItem("返回", leading = true) { page = "main" }
                        MenuItem("下一首播放") { run { commands?.playNext(track.id) } }
                        MenuItem("添加到歌单") { run { TrackRequests.addToPlaylist = track } }
                        request.onRemoveFromPlaylist?.let { remove -> MenuItem("从歌单移除") { run(remove) } }
                        MenuItem("歌曲信息", trailing = true) { page = "info" }
                        MenuItem("删除本地文件") { run { TrackRequests.delete = track } }
                    }
                    else -> {
                        MenuItem("返回", leading = true) { page = "more" }
                        val lines = buildList {
                            add(track.title)
                            add("歌手：${track.artist}")
                            if (track.album.isNotBlank()) add("专辑：${track.album}")
                            if (track.bitrate > 0L) add("码率：${track.bitrate / 1000} kbps")
                            add("路径：${track.filePath}")
                        }
                        lines.forEach {
                            Text(it, color = MenuText, fontSize = 13.sp,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickAction(icon: ImageVector, label: String, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.clickable(onClick = onClick).padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, tint = MenuText, modifier = Modifier.size(26.dp))
        Spacer(Modifier.height(6.dp))
        Text(label, color = MenuText, fontSize = 12.sp, maxLines = 1)
    }
}

@Composable
private fun MenuItem(label: String, leading: Boolean = false, trailing: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading) Icon(Icons.Rounded.ChevronLeft, null, tint = MenuDim, modifier = Modifier.size(20.dp))
        Text(label, color = MenuText, fontSize = 15.sp, modifier = Modifier.weight(1f))
        if (trailing) Icon(Icons.Rounded.ChevronRight, null, tint = MenuDim, modifier = Modifier.size(20.dp))
    }
}
