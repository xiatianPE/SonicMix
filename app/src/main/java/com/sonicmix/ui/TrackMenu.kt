package com.sonicmix.ui

import androidx.compose.ui.text.style.TextOverflow
import android.os.Build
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.offset
import kotlinx.coroutines.flow.first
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
    /** 打开菜单那一行的配色；浮层在主题外面，需要带过来。 */
    val palette: SonicPalette,
    /** true：来自封面网格，飞出的是封面本身而不是列表行。 */
    val isCover: Boolean = false,
)

private val MenuText: Color @Composable get() = TextMain
private val MenuDim: Color @Composable get() = Muted

/** 菜单玻璃的背景源：MainActivity 里整个界面是源，浮层是它的兄弟节点。 */
internal val TrackMenuHaze = HazeState()

/** 玻璃压色跟随主题：浅色主题用白色磨砂配深色字，深色主题用暗色磨砂配浅色字。 */
private fun menuGlassStyle(dark: Boolean): HazeStyle {
    val base = if (dark) Color(0xFF202228) else Color.White
    return HazeStyle(
        backgroundColor = Color.Transparent,
        tints = listOf(HazeTint(base.copy(alpha = if (dark) .55f else .68f))),
        blurRadius = 16.dp,
        noiseFactor = 0f,
        fallbackTint = HazeTint(base.copy(alpha = .92f)),
    )
}

private var menuClosing = false

/** 浮起进度：背景模糊只在绘制阶段读取它，动画期间不触发重组。 */
private val menuProgress = mutableFloatStateOf(0f)

/** 飞出：带一点回弹。 */
private val FlyOutSpec = spring(dampingRatio = .72f, stiffness = 380f, visibilityThreshold = .001f)

/** 飞回：不回弹，稳稳落回原行。 */
private val FlyBackSpec = spring(dampingRatio = 1f, stiffness = 550f, visibilityThreshold = .002f)

/** 菜单打开时给整个界面加模糊（Android 12+；更低版本只有压暗），与飞出/飞回同步。 */
internal fun Modifier.trackMenuBackdrop(): Modifier = graphicsLayer {
    val radius = 24.dp.toPx() * menuProgress.floatValue.coerceIn(0f, 1f)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && radius > .5f) {
        renderEffect = BlurEffect(radius, radius, TileMode.Clamp)
        clip = true
    }
}

@Composable
internal fun TrackMenuOverlay() {
    val request = TrackRequests.menu ?: return
    key(request) {
        CompositionLocalProvider(LocalSonicPalette provides request.palette) { TrackMenuContent(request) }
    }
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
        // 量出菜单高度后再起飞，落点从第一帧就是对的，不会中途拐弯
        snapshotFlow { contentHeight }.first { it > 0 }
        if (!menuClosing) progress.animateTo(1f, FlyOutSpec) { menuProgress.floatValue = value }
    }
    DisposableEffect(Unit) { onDispose { menuProgress.floatValue = 0f } }

    // 先飞回原位，再移除浮层、执行动作
    fun run(action: () -> Unit) {
        if (menuClosing) return
        menuClosing = true
        scope.launch {
            progress.animateTo(0f, FlyBackSpec) { menuProgress.floatValue = value }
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
            .drawBehind { drawRect(Color.Black, alpha = .55f * progress.value.coerceIn(0f, 1f)) }
            .pointerInput(Unit) { detectTapGestures { close() } },
    ) {
        // 位置：条目在原处附近浮起，不离开手指；下方放不下时菜单改为向上弹出
        val gap = 10.dp
        val rowHeight = with(density) { request.bounds.height.toDp() }
        val minTop = with(density) { (topInset + 8.dp).toPx() }
        val maxBottom = with(density) { (maxHeight - bottomInset - 8.dp).toPx() }
        // 横屏的封面：高度不够上下摆，菜单放到封面旁边
        val sideways = request.isCover && maxWidth > maxHeight
        val screenW = constraints.maxWidth.toFloat()
        val menuMax = (maxHeight - topInset - bottomInset - (if (sideways) 0.dp else rowHeight + gap) - 16.dp)
            .coerceIn(120.dp, if (page == "info") 480.dp else 360.dp)
        val gapPx = with(density) { gap.toPx() }
        val rowPx = request.bounds.height
        // 靠上的条目向下飘、菜单开在下面；靠下的向上飘、菜单开在上面。整组一起向屏幕中间靠拢
        val above = remember { request.bounds.center.y > (minTop + maxBottom) / 2f }
        val menuSpan = gapPx + contentHeight
        val groupHeight = rowPx + menuSpan
        val naturalTop = if (above) request.bounds.top - menuSpan else request.bounds.top
        val centeredTop = (minTop + maxBottom - groupHeight) / 2f
        // .6 是靠拢程度：0 为原地弹出，1 为正中央
        val groupTop = (naturalTop + (centeredTop - naturalTop) * .6f)
            .coerceAtMost(maxBottom - groupHeight).coerceAtLeast(minTop)
        val targetTop = if (above) groupTop + menuSpan else groupTop
        val top = remember { Animatable(request.bounds.top) }
        var placed by remember { mutableStateOf(false) }
        LaunchedEffect(targetTop, contentHeight > 0) {
            if (contentHeight == 0) return@LaunchedEffect
            if (!placed) {
                top.snapTo(targetTop)
                placed = true
            } else {
                top.animateTo(targetTop, spring(dampingRatio = .85f, stiffness = 420f))
            }
        }
        fun rowTop() = request.bounds.top + (top.value - request.bounds.top) * progress.value

        val coverScale = if (sideways) minOf(1.15f, (maxBottom - minTop) / rowPx) else 1f
        val coverW = request.bounds.width * coverScale
        val sideMenuW = with(density) { 248.dp.toPx() }
        val edge = with(density) { 12.dp.toPx() }
        val menuRight = remember { request.bounds.center.x < screenW / 2f }
        val sideGroupW = coverW + gapPx + sideMenuW
        val naturalLeft = if (menuRight) request.bounds.center.x - coverW / 2f
            else request.bounds.center.x + coverW / 2f - sideGroupW
        val groupLeft = (naturalLeft + ((screenW - sideGroupW) / 2f - naturalLeft) * .6f)
            .coerceAtMost(screenW - sideGroupW - edge).coerceAtLeast(edge)
        val coverLeft = if (menuRight) groupLeft else groupLeft + sideMenuW + gapPx
        val coverTop = (request.bounds.center.y - rowPx * coverScale / 2f)
            .coerceAtMost(maxBottom - rowPx * coverScale).coerceAtLeast(minTop)
        fun coverX() = request.bounds.left + (coverLeft - request.bounds.left) * progress.value
        fun coverY() = request.bounds.top + (coverTop - request.bounds.top) * progress.value
        fun coverS() = 1f + (coverScale - 1f) * progress.value

        val rowShape = RoundedCornerShape(18.dp)
        val dark = LocalSonicPalette.current.dark
        val glassStyle = menuGlassStyle(dark)
        // 刚起飞和快落地时不挂玻璃层，避免原行位置闪出一块灰框
        val showGlass by remember { derivedStateOf { progress.value > .12f } }
        if (request.isCover) {
            Column(
                Modifier
                    .offset {
                        if (sideways) IntOffset(coverX().roundToInt(), coverY().roundToInt())
                        else IntOffset(request.bounds.left.roundToInt(), rowTop().roundToInt())
                    }
                    .width(with(density) { request.bounds.width.toDp() })
                    .graphicsLayer {
                        val k = if (sideways) coverS() else 1f + .06f * progress.value
                        scaleX = k
                        scaleY = k
                        transformOrigin = if (sideways) TransformOrigin(0f, 0f) else TransformOrigin.Center
                    }
                    .clickable { run(request.onPlay) }
                    .padding(vertical = 6.dp),
            ) {
                Cover(track, with(density) { request.bounds.width.toDp() }, corner = 10.dp)
                Text(track.title, color = MenuText, fontSize = 13.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 5.dp))
                Text(track.artist, color = MenuDim, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        } else {
            Box(
                Modifier
                    .offset {
                        val grow = 6.dp.toPx() * progress.value.coerceIn(0f, 1f)
                        IntOffset((request.bounds.left - grow).roundToInt(), rowTop().roundToInt())
                    }
                    // 浮起时左右放大一点（改布局尺寸而不是缩放，玻璃的取样位置才不会错位）
                    .layout { measurable, _ ->
                        val grow = 6.dp.toPx() * progress.value.coerceIn(0f, 1f)
                        val width = (request.bounds.width + grow * 2).roundToInt()
                        val height = request.bounds.height.roundToInt()
                        val placeable = measurable.measure(Constraints.fixed(width, height))
                        layout(width, height) { placeable.place(0, 0) }
                    }
                    .graphicsLayer {
                        shadowElevation = 18.dp.toPx() * progress.value.coerceIn(0f, 1f)
                        shape = rowShape
                        clip = true
                    }
                    .then(if (dark) Modifier else Modifier.border(1.dp, Hairline, rowShape))
                    .clickable { run(request.onPlay) },
            ) {
                Box(Modifier.matchParentSize().graphicsLayer { alpha = progress.value.coerceIn(0f, 1f) }) {
                    if (showGlass) LiquidGlassBackdrop(TrackMenuHaze, glassStyle, cornerRadius = 18.dp,
                        refraction = 20.dp, animated = false, reflect = .35f, distortion = 1.2f)
                    Box(Modifier.matchParentSize().border(0.5.dp, Color.White.copy(alpha = .18f), rowShape))
                }
                Row(
                    Modifier.fillMaxSize()
                        .layout { measurable, constraints ->
                            // 内容左右边距跟着放大量走，封面和文字在屏幕上保持不动
                            val grow = (6.dp.toPx() * progress.value.coerceIn(0f, 1f)).roundToInt()
                            val placeable = measurable.measure(constraints.offset(horizontal = -grow * 2))
                            layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(grow, 0) }
                        }
                        .padding(start = 6.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TrackRowInfo(track, request.isCurrent, request.bpm)
                    // 浮起状态下再点三个点 = 收起
                    Box(Modifier.size(40.dp).clip(CircleShape).clickable { close() }, contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.MoreVert, null, tint = MenuText, modifier = Modifier.size(22.dp))
                    }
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
                    // 菜单从条目下沿飞出，收起时飞回去
                    val slide = (if (above) 24 else -24).dp.toPx() * (1f - progress.value)
                    if (sideways) {
                        val w = menuWidth.toPx()
                        val x = if (menuRight) coverX() + request.bounds.width * coverS() + gap.toPx()
                            else coverX() - gap.toPx() - w
                        val y = (coverY() + rowPx * coverS() / 2f - contentHeight / 2f)
                            .coerceAtMost(maxBottom - contentHeight).coerceAtLeast(minTop)
                        return@offset IntOffset(x.coerceIn(0f, (screenW - w).coerceAtLeast(0f)).roundToInt(), y.roundToInt())
                    }
                    IntOffset(
                        (request.bounds.left + (request.bounds.width - menuWidth.toPx()) / 2f)
                            .coerceIn(0f, (screenW - menuWidth.toPx()).coerceAtLeast(0f)).roundToInt(),
                        (if (above) {
                            rowTop() - gap.toPx() - contentHeight + slide
                        } else {
                            rowTop() + request.bounds.height + gap.toPx() + slide
                        }).roundToInt(),
                    )
                }
                .width(menuWidth)
                .onSizeChanged { contentHeight = it.height }
                .graphicsLayer {
                    val p = progress.value
                    alpha = (p * 1.6f).coerceIn(0f, 1f)
                    val scale = .55f + .45f * p
                    scaleX = scale
                    scaleY = scale
                    transformOrigin = if (sideways) TransformOrigin(if (menuRight) 0f else 1f, .5f)
                        else TransformOrigin(.5f, if (above) 1f else 0f)
                }
                .liquidGlassFrame(shape)
                .border(0.5.dp, Color.White.copy(alpha = .18f), shape),
        ) {
            LiquidGlassBackdrop(TrackMenuHaze, glassStyle, cornerRadius = 24.dp,
                refraction = 24.dp, animated = false, reflect = .35f, distortion = 1.2f)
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
