package com.sonicmix.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import kotlinx.coroutines.delay
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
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
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** 长按歌曲行打开的菜单。bounds 是该行在根布局里的位置。 */
internal data class TrackMenuRequest(
    val track: Track,
    val bounds: Rect,
    val isCurrent: Boolean,
    val bpm: Int?,
    val onPlay: () -> Unit,
    val onRemoveFromPlaylist: (() -> Unit)?,
)

private val MenuText = Color(0xFFF2F2F2)
private val MenuDim = Color(0xFF9A9CA0)

/** 菜单玻璃的背景源：MainActivity 里整个界面是源，浮层是它的兄弟节点。 */
internal val TrackMenuHaze = HazeState()

/** 菜单玻璃比胶囊糊得更重并压一层暗色，保证背后的歌曲文字不干扰阅读。 */
private val MenuGlassStyle = HazeStyle(
    backgroundColor = Color(0xFF101114),
    tints = listOf(HazeTint(Color(0x732A2C32))),
    blurRadius = 22.dp,
    noiseFactor = 0f,
    fallbackTint = HazeTint(Color(0xE62A2C30)),
)

private var menuClosing by mutableStateOf(false)

/** 菜单打开时给整个界面加模糊（Android 12+；更低版本只有压暗）。 */
@Composable
internal fun Modifier.trackMenuBackdrop(): Modifier {
    val radius = androidx.compose.animation.core.animateDpAsState(
        if (TrackRequests.menu != null && !menuClosing) 24.dp else 0.dp, tween(220), label = "menu-blur",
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
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        menuClosing = false
        progress.animateTo(1f, spring(dampingRatio = .8f, stiffness = 420f))
    }

    // 先飞回原位，再移除浮层、执行动作
    fun run(action: () -> Unit) {
        if (menuClosing) return
        menuClosing = true
        scope.launch {
            progress.animateTo(0f, tween(200))
            TrackRequests.menu = null
            menuClosing = false
            action()
        }
    }
    fun close() = run {}
    BackHandler { if (page == "main") close() else page = "main" }

    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    BoxWithConstraints(
        Modifier.fillMaxSize()
            .background(Color.Black.copy(alpha = .55f * progress.value.coerceIn(0f, 1f)))
            .pointerInput(Unit) { detectTapGestures { close() } },
    ) {
        // 位置：整条尽量留在原处，下方放不下菜单时整体上移
        val gap = 10.dp
        val rowHeight = with(density) { request.bounds.height.toDp() }
        val minTop = with(density) { (topInset + 8.dp).toPx() }
        val maxBottom = with(density) { (maxHeight - bottomInset - 8.dp).toPx() }
        val menuMax = (maxHeight - topInset - bottomInset - rowHeight - gap - 16.dp)
            .coerceIn(120.dp, if (page == "info") 480.dp else 360.dp)
        val targetTop = request.bounds.top
            .coerceAtMost(maxBottom - request.bounds.height - with(density) { gap.toPx() } - contentHeight)
            .coerceAtLeast(minTop)
        val top by animateFloatAsState(targetTop, spring(dampingRatio = .85f, stiffness = 420f), label = "menu-top")
        val p = progress.value
        val shown = p.coerceIn(0f, 1f)
        // 浮起时左右各放大一点（改布局尺寸而不是缩放，玻璃的取样位置才不会错位）
        val grow = 4.dp * shown

        val rowShape = RoundedCornerShape(18.dp)
        Box(
            Modifier
                .offset {
                    IntOffset(
                        (request.bounds.left - grow.toPx()).roundToInt(),
                        (request.bounds.top + (top - request.bounds.top) * progress.value).roundToInt(),
                    )
                }
                .width(with(density) { request.bounds.width.toDp() } + grow * 2)
                .height(rowHeight)
                .liquidGlassFrame(rowShape, elevation = 14.dp * shown)
                .border(0.5.dp, Color.White.copy(alpha = .18f * shown), rowShape)
                .clickable { run(request.onPlay) },
        ) {
            Box(Modifier.matchParentSize().graphicsLayer { alpha = progress.value.coerceIn(0f, 1f) }) {
                LiquidGlassBackdrop(TrackMenuHaze, MenuGlassStyle, cornerRadius = 18.dp,
                    refraction = 14.dp, animated = false, reflect = 0f)
            }
            Row(
                Modifier.fillMaxSize().padding(start = 6.dp + grow, end = 2.dp + grow),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TrackRowInfo(track, request.isCurrent, request.bpm)
                // 浮起状态下再点三个点 = 收起
                Box(Modifier.size(40.dp).clip(CircleShape).clickable { close() }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.MoreVert, null, tint = MenuText, modifier = Modifier.size(22.dp))
                }
            }
        }

        // 歌曲信息页内容多，卡片加宽加高
        val menuWidth by animateDpAsState(
            if (page == "info") minOf(320.dp, maxWidth - 24.dp) else 248.dp, tween(220), label = "menu-width",
        )
        val shape = RoundedCornerShape(24.dp)
        Box(
            Modifier
                .offset {
                    val rowTop = request.bounds.top + (top - request.bounds.top) * progress.value
                    // 菜单从条目下沿滑出
                    val slide = -16.dp.toPx() * (1f - progress.value)
                    IntOffset(
                        request.bounds.left.roundToInt(),
                        (rowTop + request.bounds.height + gap.toPx() + slide).roundToInt(),
                    )
                }
                .width(menuWidth)
                .onSizeChanged { contentHeight = it.height }
                .graphicsLayer {
                    // 量出高度之前先不显示，避免跳一下
                    alpha = if (contentHeight == 0) 0f else progress.value.coerceIn(0f, 1f)
                }
                .liquidGlassFrame(shape)
                .border(0.5.dp, Color.White.copy(alpha = .18f), shape),
        ) {
            LiquidGlassBackdrop(TrackMenuHaze, MenuGlassStyle, cornerRadius = 24.dp,
                refraction = 18.dp, animated = false, reflect = 0f)
            AnimatedContent(
                targetState = page,
                modifier = Modifier.fillMaxWidth()
                    // 卡片空白处的点击不关闭菜单
                    .pointerInput(Unit) { detectTapGestures { } },
                transitionSpec = {
                    // 进下一级从右滑入，返回从左滑入
                    fun depth(name: String) = when (name) { "main" -> 0; "more" -> 1; else -> 2 }
                    val dir = if (depth(targetState) > depth(initialState)) 1 else -1
                    (slideInHorizontally(tween(240)) { dir * it / 3 } + fadeIn(tween(200, delayMillis = 40))) togetherWith
                        (slideOutHorizontally(tween(200)) { -dir * it / 3 } + fadeOut(tween(100)))
                },
                label = "menu-page",
            ) { target ->
                Column(
                    Modifier.fillMaxWidth()
                        .heightIn(max = menuMax)
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 6.dp),
                ) {
                    when (target) {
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
                                QuickAction(Icons.Rounded.Share, "分享", Modifier.weight(1f)) {
                                    run { shareTrackFile(context, track) }
                                }
                            }
                            MenuItem(Icons.Rounded.Person, "查看歌手", 0) {
                                run { TrackRequests.view = LibraryTab.ARTIST to LibraryTab.ARTIST.keyOf(track) }
                            }
                            MenuItem(Icons.Rounded.Album, "查看专辑", 1) {
                                run { TrackRequests.view = LibraryTab.ALBUM to LibraryTab.ALBUM.keyOf(track) }
                            }
                            MenuItem(Icons.Rounded.MoreHoriz, "更多操作", 2, trailing = true) { page = "more" }
                        }
                        "more" -> {
                            MenuItem(Icons.Rounded.ChevronLeft, "返回", 0) { page = "main" }
                            MenuItem(Icons.Rounded.SkipNext, "下一首播放", 1) { run { commands?.playNext(track.id) } }
                            MenuItem(Icons.AutoMirrored.Rounded.PlaylistAdd, "添加到歌单", 2) {
                                run { TrackRequests.addToPlaylist = track }
                            }
                            request.onRemoveFromPlaylist?.let { remove ->
                                MenuItem(Icons.Rounded.RemoveCircleOutline, "从歌单移除", 3) { run(remove) }
                            }
                            MenuItem(Icons.Rounded.Info, "歌曲信息", 4, trailing = true) { page = "info" }
                            MenuItem(Icons.Rounded.DeleteOutline, "删除本地文件", 5, tint = Color(0xFFFF6B6B)) {
                                run { TrackRequests.delete = track }
                            }
                        }
                        else -> {
                            MenuItem(Icons.Rounded.ChevronLeft, "返回", 0) { page = "more" }
                            TrackInfoList(track, request.bpm)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickAction(icon: ImageVector, label: String, modifier: Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .85f else 1f, spring(dampingRatio = .5f), label = "press")
    Column(
        modifier
            .clickable(interaction, LocalIndication.current, onClick = onClick)
            .padding(vertical = 10.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // 图标切换（如点“喜欢”）时弹一下
        AnimatedContent(
            targetState = icon,
            transitionSpec = {
                scaleIn(spring(dampingRatio = .45f), initialScale = .4f) togetherWith fadeOut(tween(90))
            },
            label = "quick-icon",
        ) { Icon(it, null, tint = MenuText, modifier = Modifier.size(26.dp)) }
        Spacer(Modifier.height(6.dp))
        Text(label, color = MenuText, fontSize = 12.sp, maxLines = 1)
    }
}

/** 图标 + 文字的菜单项；[index] 决定依次滑入的先后。 */
@Composable
private fun MenuItem(
    icon: ImageVector,
    label: String,
    index: Int,
    trailing: Boolean = false,
    tint: Color = MenuText,
    onClick: () -> Unit,
) {
    val enter = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        delay(index * 35L)
        enter.animateTo(1f, spring(dampingRatio = .75f, stiffness = 500f))
    }
    Row(
        Modifier.fillMaxWidth()
            .graphicsLayer {
                alpha = enter.value.coerceIn(0f, 1f)
                translationY = 10.dp.toPx() * (1f - enter.value)
            }
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp))
        Text(label, color = tint, fontSize = 15.sp, modifier = Modifier.weight(1f).padding(start = 14.dp))
        if (trailing) Icon(Icons.Rounded.ChevronRight, null, tint = MenuDim, modifier = Modifier.size(20.dp))
    }
}
