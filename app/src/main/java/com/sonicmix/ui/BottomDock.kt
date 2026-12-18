package com.sonicmix.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.net.Uri
import android.os.Build
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaExtractor
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.palette.graphics.Palette
import coil.compose.AsyncImage
import com.sonicmix.AUDIO_OUTPUT_UNAVAILABLE_STATUS
import com.sonicmix.library.Track
import com.sonicmix.library.LyricLine
import com.sonicmix.library.LyricsRepository
import com.sonicmix.library.LyricsResult
import com.sonicmix.library.activeIndexAt
import com.sonicmix.playback.DecoderCatalog
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 底部悬浮栏：左侧设置键 + 中央迷你播放器胶囊 + 右侧搜索键 / 展开的搜索胶囊。
 * 从 SonicMixPlayerUi 原样抽出，状态全部由调用方传入（写操作通过回调）。
 * 需要 SharedTransitionScope（迷你胶囊与全屏播放页做共享元素转场）。
 */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class, ExperimentalSharedTransitionApi::class)
@Composable
internal fun SharedTransitionScope.BottomDock(
    modifier: Modifier,
    hazeState: HazeState,
    capsuleHazeStyle: HazeStyle,
    navBottom: androidx.compose.ui.unit.Dp,
    showSearch: Boolean,
    showSettings: Boolean,
    query: String,
    current: Track?,
    showNowPlaying: Boolean,
    isPlaying: Boolean,
    miniSubtitleText: String,
    miniSubtitleMode: String,
    trackChangeDirection: Int,
    tracks: List<Track>,
    hapticFeedback: androidx.compose.ui.hapticfeedback.HapticFeedback,
    uiScope: kotlinx.coroutines.CoroutineScope,
    onOpenSettings: () -> Unit,
    onOpenSearch: () -> Unit,
    onCloseSearch: () -> Unit,
    onQueryChange: (String) -> Unit,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayback: () -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrevious: () -> Unit,
) {
        // 一颗共享的触摸光斑覆盖整个底部悬浮栏：从设置键连续跟随到搜索键/展开搜索框。
        // 位置状态只在 drawBehind 中读取，手指移动不会触发底栏内容重组。
        var dockTouchActive by remember { mutableStateOf(false) }
        var dockTouchPosition by remember { mutableStateOf(Offset.Zero) }
        val dockGlowAlpha by animateFloatAsState(
            targetValue = if (dockTouchActive) 0.78f else 0f,
            animationSpec = tween(durationMillis = if (dockTouchActive) 85 else 420),
            label = "dock-touch-glow-alpha",
        )
        val dockEdgeWidth = with(LocalDensity.current) { 66.dp.toPx() }
        // 键盘弹出时只把底部栏抬到键盘上方，画面本身不动
        val ime = androidx.compose.foundation.layout.WindowInsets.ime
        Box(
            modifier
                .offset {
                    val lift = if (showSearch) (ime.getBottom(this) - navBottom.roundToPx()).coerceAtLeast(0) else 0
                    androidx.compose.ui.unit.IntOffset(0, -lift)
                }
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 0.dp)
                .padding(bottom = navBottom + 8.dp)
                .drawWithContent {
                    drawContent()
                    if (dockGlowAlpha > 0.001f) {
                        val radius = 76.dp.toPx()
                        val center = dockTouchPosition
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = 0.24f * dockGlowAlpha),
                                    Color(0xFF9BCBFF).copy(alpha = 0.15f * dockGlowAlpha),
                                    Color.Transparent,
                                ),
                                center = center,
                                radius = radius,
                            ),
                            radius = radius,
                            center = center,
                        )
                        drawCircle(
                            color = Color.White.copy(alpha = 0.075f * dockGlowAlpha),
                            radius = 27.dp.toPx(),
                            center = center,
                        )
                    }
                }
                .pointerInput(hapticFeedback, dockEdgeWidth) {
                    awaitEachGesture {
                        val down = awaitFirstDown(
                            requireUnconsumed = false,
                            pass = PointerEventPass.Initial,
                        )
                        dockTouchPosition = down.position
                        dockTouchActive = true
                        if (down.position.x <= dockEdgeWidth ||
                            down.position.x >= size.width - dockEdgeWidth
                        ) {
                            hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            dockTouchPosition = change.position
                        } while (change.pressed)
                        dockTouchActive = false
                    }
                }
        ) {
            val dockContentProgress by animateFloatAsState(
                targetValue = if (showSearch) 0f else 1f,
                animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
                label = "dock-content-collapse",
            )
            // 底部悬浮栏的玻璃节点在搜索期间被淡出到 alpha=0，返回后其 Haze/AGSL 图层可能失效；
            // 搜索开合时重建底部玻璃节点，确保 alpha 恢复后 Haze/AGSL 效果重新附着。
            // 搜索期间开始播放时 current 由 null 变为非空，胶囊的玻璃节点是在 alpha≈0 的图层里首次创建的，
            // 返回后 Haze 不会重新取景；因此把 current 是否存在也加入 key，并且 alpha 不再降到 0
            // （alpha==0 时整层被跳过绘制，Haze/AGSL 的缓存图层得不到刷新）。
            key(showSearch, current != null) {
            Row(
                Modifier.fillMaxWidth().graphicsLayer {
                    alpha = dockContentProgress.coerceAtLeast(0.01f)
                    scaleX = 0.96f + 0.04f * dockContentProgress
                    scaleY = 0.96f + 0.04f * dockContentProgress
                    translationY = (1f - dockContentProgress) * 5.dp.toPx()
                },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AnimatedVisibility(
                    visible = !showSettings,
                    enter = androidx.compose.animation.EnterTransition.None,
                    exit = androidx.compose.animation.ExitTransition.None,
                ) {
                    val settingsButtonVisibilityScope = this
                    Box(
                        Modifier.size(52.dp).sharedBounds(
                            sharedContentState = rememberSharedContentState(key = "settings_container"),
                            animatedVisibilityScope = settingsButtonVisibilityScope,
                            boundsTransform = { _, _ -> tween(520, easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f)) },
                            enter = androidx.compose.animation.fadeIn(tween(180)),
                            exit = androidx.compose.animation.fadeOut(tween(180)),
                        )
                    ) {
                        LiquidGlassIconButton(
                            hazeState = hazeState,
                            hazeStyle = capsuleHazeStyle,
                            icon = Icons.Rounded.Tune,
                            contentDescription = "设置",
                            onClick = onOpenSettings,
                            size = 52.dp,
                            refraction = 14.dp, distortion = 2.3f, reflect = 1.9f,
                        )
                    }
                }
                if (current != null) {
                    val capsuleShape = RoundedCornerShape(50)
                    val miniOffset = remember(current.id) { Animatable(0f) }
                    AnimatedVisibility(
                        visible = !showNowPlaying,
                        modifier = Modifier.weight(1f),
                        enter = androidx.compose.animation.EnterTransition.None,
                        exit = androidx.compose.animation.ExitTransition.None,
                    ) {
                        val visibilityScope = this
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(56.dp)
                                .sharedBounds(
                                    sharedContentState = rememberSharedContentState(key = "player_container"),
                                    animatedVisibilityScope = visibilityScope,
                                    boundsTransform = { _, _ -> tween(480, easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f)) },
                                    enter = androidx.compose.animation.fadeIn(tween(240)),
                                    exit = androidx.compose.animation.fadeOut(tween(240)),
                                )
                                .liquidGlassFrame(capsuleShape)
                                .clipToBounds()
                                .pointerInput(current.id) {
                                    var dragDistance = 0f
                                    var thresholdReached = false
                                    val threshold = 60.dp.toPx()
                                    detectHorizontalDragGestures(
                                        onDragStart = {
                                            dragDistance = 0f
                                            thresholdReached = false
                                        },
                                        onHorizontalDrag = { change, dragAmount ->
                                            change.consume()
                                            dragDistance += dragAmount
                                            uiScope.launch { miniOffset.snapTo(miniOffset.value + dragAmount * 0.72f) }
                                            if (!thresholdReached && kotlin.math.abs(dragDistance) >= threshold) {
                                                thresholdReached = true
                                                hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                        },
                                        onDragEnd = {
                                            val direction = when {
                                                dragDistance <= -threshold -> -1
                                                dragDistance >= threshold -> 1
                                                else -> 0
                                            }
                                            uiScope.launch {
                                                if (direction == 0) {
                                                    miniOffset.animateTo(0f, spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessLow))
                                                } else {
                                                    miniOffset.animateTo(
                                                        direction * size.width * 0.42f,
                                                        tween(110, easing = FastOutSlowInEasing)
                                                    )
                                                    if (direction < 0) onSkipNext() else onSkipPrevious()
                                                    miniOffset.snapTo(-direction * size.width * 0.18f)
                                                    miniOffset.animateTo(0f, spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow))
                                                }
                                            }
                                            dragDistance = 0f
                                            thresholdReached = false
                                        },
                                        onDragCancel = {
                                            uiScope.launch { miniOffset.animateTo(0f, spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow)) }
                                            dragDistance = 0f
                                        },
                                    )
                                },
                                contentAlignment = Alignment.CenterStart,
                        ) {
                            LiquidGlassBackdrop(hazeState, capsuleHazeStyle)
                            Row(
                                Modifier.fillMaxSize()
                                    .graphicsLayer {
                                        translationX = miniOffset.value
                                        alpha = (1f - kotlin.math.abs(miniOffset.value) / (size.width.toFloat() * 1.8f)).coerceIn(0.55f, 1f)
                                    }
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                AnimatedContent(
                                    modifier = Modifier.weight(1f),
                                    targetState = current.id,
                                    transitionSpec = {
                                        if (trackChangeDirection >= 0) {
                                            androidx.compose.animation.slideInHorizontally(
                                                spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow)
                                            ) { it } togetherWith
                                                androidx.compose.animation.slideOutHorizontally(tween(170)) { -it }
                                        } else {
                                            androidx.compose.animation.slideInHorizontally(
                                                spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow)
                                            ) { -it } togetherWith
                                                androidx.compose.animation.slideOutHorizontally(tween(170)) { it }
                                        }
                                    },
                                    label = "mini-track-swipe",
                                ) { trackId ->
                                    val displayTrack = tracks.firstOrNull { it.id == trackId } ?: current
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) { onOpenNowPlaying() },
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Cover(
                                            displayTrack, 40.dp,
                                            Modifier.sharedElement(
                                                state = rememberSharedContentState(key = "album_art_${displayTrack.id}"),
                                                animatedVisibilityScope = visibilityScope,
                                                boundsTransform = { _, _ -> tween(480, easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f)) },
                                            ),
                                            corner = 12.dp,
                                        )
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                                            Text(displayTrack.title, color = TextMain, maxLines = 1,
                                                overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                            val subtitle = if (displayTrack.id == current?.id) miniSubtitleText else displayTrack.artist
                                            Text(subtitle, color = Muted, maxLines = if (miniSubtitleMode == "bilingual" && displayTrack.id == current?.id) 2 else 1,
                                                overflow = TextOverflow.Ellipsis, fontSize = 10.sp, lineHeight = 11.sp)
                                        }
                                    }
                                }
                                Box(
                                    Modifier.size(40.dp)
                                        .clip(CircleShape)
                                        .background(Color.Transparent)
                                        .clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) {
                                            hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                            onTogglePlayback()
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                        if (isPlaying) "暂停" else "播放",
                                        tint = TextMain,
                                        modifier = Modifier.size(23.dp),
                                    )
                                }
                            }
                        }
                    }
                } else {
                    val emptyShape = RoundedCornerShape(50)
                    Box(Modifier.weight(1f).height(56.dp).liquidGlassFrame(emptyShape)) {
                    LiquidGlassBackdrop(hazeState, capsuleHazeStyle)
                    Row(
                        Modifier.fillMaxSize().padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(SurfaceHigh),
                            contentAlignment = Alignment.Center,
                        ) { Icon(Icons.Rounded.MusicNote, null, tint = Muted, modifier = Modifier.size(21.dp)) }
                        Column(Modifier.weight(1f).padding(start = 10.dp)) {
                            Text("暂无正在播放的音乐", color = TextMain, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                            Text("从曲库选择一首歌曲", color = Muted, fontSize = 10.sp, maxLines = 1)
                        }
                        Icon(Icons.Rounded.PlayArrow, "暂无歌曲", tint = Muted.copy(alpha = .55f), modifier = Modifier.size(24.dp))
                    }
                    }
                }
                Column(
                    modifier = Modifier.width(52.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Bottom,
                ) {
    LiquidGlassIconButton(
                        hazeState = hazeState,
                        hazeStyle = capsuleHazeStyle,
                        icon = Icons.Rounded.Search,
                        contentDescription = "搜索",
                        onClick = onOpenSearch,
                        size = 52.dp,
                    refraction = 14.dp, distortion = 2.3f, reflect = 1.9f,
                    )
                }
            }
            }
            // 搜索胶囊锚定在右侧（与搜索按钮同一右边缘），从按钮大小(52dp)向左展开；
            // 之前用 Alignment.Center 会让「正在变宽的容器」居中，看起来像从中间弹出。
            val searchButtonWidthPx = with(LocalDensity.current) { 52.dp.roundToPx() }
            AnimatedVisibility(
                visible = showSearch,
                modifier = Modifier.align(Alignment.CenterEnd).clipToBounds(),
                enter = androidx.compose.animation.expandHorizontally(
                    expandFrom = Alignment.End,
                    initialWidth = { searchButtonWidthPx },
                    animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
                ) + androidx.compose.animation.fadeIn(tween(150)),
                exit = androidx.compose.animation.shrinkHorizontally(
                    shrinkTowards = Alignment.End,
                    targetWidth = { searchButtonWidthPx },
                    animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMedium),
                ) + androidx.compose.animation.fadeOut(tween(110)),
            ) {
                Box(Modifier.fillMaxWidth().height(56.dp).clipToBounds().liquidGlassFrame(RoundedCornerShape(50))) {
                LiquidGlassBackdrop(hazeState, capsuleHazeStyle)
                Row(
                    Modifier.fillMaxSize().padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Search, null, tint = Muted, modifier = Modifier.padding(start = 7.dp).size(20.dp))
                    OutlinedTextField(
                        value = query,
                        onValueChange = onQueryChange,
                        modifier = Modifier.weight(1f).height(56.dp),
                        singleLine = true,
                        placeholder = { Text("搜索歌名或歌手", fontSize = 12.sp) },
                        shape = CircleShape,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Color.Transparent,
                            unfocusedBorderColor = Color.Transparent,
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            focusedTextColor = TextMain,
                            unfocusedTextColor = TextMain,
                        ),
                    )
                    IconButton(onClick = {
                        hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onCloseSearch()
                    }) { Icon(Icons.Rounded.Close, "收起搜索", tint = TextMain) }
                }
                }
            }
        }
}
