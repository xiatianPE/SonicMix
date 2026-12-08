package com.sonicmix.ui

import android.graphics.RenderEffect as PlatformRenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import com.sonicmix.library.LyricLine
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.MusicOff
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeSource
import androidx.compose.ui.unit.sp
import com.sonicmix.library.LyricsResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import com.sonicmix.AppLog
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.min

private val LyricTextColor: Color @Composable get() = TextMain

/** 当前行在可视区域内的“焦点”位置（0 = 顶，1 = 底）。 */
private const val FOCUS_ANCHOR = 0.36f

/** 与主界面 LYRIC_LOOKAHEAD_MS 保持一致：抵消显示/输出延迟，让高亮更跟手。 */
private const val WORD_LEAD_MS = 120L

/** 切行时，当前行之后的每一行比上一行晚多少毫秒开始弹起（Apple Music 式“瀑布”错峰）。 */
private const val STAGGER_MS = 42L
private const val STAGGER_MAX_MS = 320L

/** 歌词行位移用的弹簧：略带回弹，稳而不飘。 */
private val LineSpring = spring<Float>(dampingRatio = 0.86f, stiffness = 150f)

/** 逐字：当前字“弹起”与“落回”的弹簧。弹起更有弹性，落回更柔和。 */
private val WordRiseSpring = spring<Float>(dampingRatio = 0.46f, stiffness = 420f)
private val WordFallSpring = spring<Float>(dampingRatio = 0.82f, stiffness = 220f)

/** 与主界面底部胶囊一致的纯净 Haze 样式（只做高斯模糊，不叠色）。 */
private val LyricsCapsuleHazeStyle = HazeStyle(
    backgroundColor = Color.Transparent,
    tints = emptyList(),
    blurRadius = 14.dp,
    noiseFactor = 0f,
    fallbackTint = HazeTint(Color.Transparent),
)

/**
 * 歌词页。
 *
 * 性能要点（这页以前很卡的原因）：
 * 1. 播放进度不再作为普通参数传入，而是 `() -> Long`，只有进度条在“绘制/小组件”里读取，歌词列表不会随进度重组。
 * 2. 歌词行不再动画 fontSize/lineHeight（会让每一帧都重新排版），改为固定字号 + graphicsLayer 缩放/透明度。
 * 3. 每一行不再各自 animateFloatAsState，而是共用一个 [focus] 动画值，在 graphicsLayer 里按“与焦点的距离”算样式，
 *    切换歌词行时没有任何重组，只有图层重绘。
 */
@Composable
internal fun LyricsScreen(
    title: String,
    artist: String,
    result: LyricsResult,
    loading: Boolean,
    activeIndex: State<Int>,
    positionMs: () -> Long,
    durationMs: Long,
    isPlaying: Boolean,
    status: String = "",
    primary: Color,
    secondary: Color,
    tertiary: Color,
    extras: State<List<Color>>? = null,
    showTranslation: Boolean,
    flowMotion: Boolean = true,
    onToggleTranslation: () -> Unit,
    onBack: () -> Unit,
    onReload: () -> Unit,
    onSeek: (Long) -> Unit,
    onTogglePlayback: () -> Unit,
) {
    val listState = rememberLazyListState()
    // 歌词页自己的 Haze：流光背景 + 歌词列表都是模糊源，操作台就能折射它们
    val hazeState = remember { HazeState() }
    val lines = result.lines
    val synced = result.synced
    // userBrowsing：用户正在“浏览”歌词（暂停自动跟随，显示“回到当前”）
    var userBrowsing by remember(result) { mutableStateOf(false) }
    val focus = remember(result) { Animatable(0f) }
    // userScrolling：仅由用户手指拖动 / 其惯性滚动触发；程序自动跟随歌词时始终为 false，
    // 所以自动滚动期间模糊、缩放、透明度层次都保持不变。
    var userScrolling by remember(result) { mutableStateOf(false) }
    var dragToken by remember(result) { mutableIntStateOf(0) }
    // 0 = 正常（有模糊/层次），1 = 浏览中（全部清晰）。动画过渡，避免突变闪烁。
    val browse = animateFloatAsState(
        targetValue = if (userScrolling) 1f else 0f,
        animationSpec = tween(if (userScrolling) 220 else 480, easing = FastOutSlowInEasing),
        label = "lyricBrowse"
    )
    val blurLevels = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) listOf(1.5f, 3f, 4.5f, 6.5f, 9f).map {
            PlatformRenderEffect.createBlurEffect(it, it, Shader.TileMode.CLAMP).asComposeRenderEffect()
        } else null
    }

    // 只监听“手指拖动”开始；程序化 animateScrollBy 不会产生 DragInteraction。
    LaunchedEffect(listState, result) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                userBrowsing = true
                userScrolling = true
                dragToken++
            }
        }
    }
    // 每次拖动重启：等滚动（含惯性）完全停下 → 0.9s 后恢复模糊 → 再 2.6s 恢复自动跟随
    LaunchedEffect(dragToken) {
        if (dragToken == 0) return@LaunchedEffect
        withTimeoutOrNull(400) { snapshotFlow { listState.isScrollInProgress }.first { it } }
        snapshotFlow { listState.isScrollInProgress }.first { !it }
        delay(900)
        userScrolling = false
        delay(2_600)
        userBrowsing = false
    }
    // 焦点动画：整个列表共用一个连续的“当前行下标”
    LaunchedEffect(result) {
        snapshotFlow { activeIndex.value }.collect { index ->
            if (index < 0) return@collect
            if (abs(index - focus.value) > 2.5f) focus.snapTo(index.toFloat())
            else focus.animateTo(index.toFloat(), spring(dampingRatio = .88f, stiffness = 140f))
        }
    }
    // 每一行一个位移弹簧：切行时列表瞬间滚到位，再让每一行从“旧位置”带着错峰弹回 0，
    // 这就是 Apple Music 歌词那种一行一行弹上来的效果。
    val shifts = remember(result) { List(lines.size) { Animatable(0f) } }
    // 平滑后的播放进度（逐帧外推），逐字高亮靠它才能顺滑；原始进度只有 ~5fps
    val smoothPos = rememberSmoothPositionMs(positionMs, isPlaying, enabled = synced && lines.isNotEmpty() && !loading)
    // 自动滚动：把当前行放到焦点位置
    LaunchedEffect(result) {
        snapshotFlow { activeIndex.value to userBrowsing }.collectLatest { (index, browsing) ->
            if (index >= 0 && !browsing && lines.isNotEmpty()) listState.centerOn(index, shifts)
        }
    }

    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().hazeSource(state = hazeState)) {
        LyricsFlowBackground(primary, secondary, tertiary, flowMotion, extras)
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    listOf(
                        Ink.copy(alpha = .00f),
                        Ink.copy(alpha = .10f),
                        Ink.copy(alpha = .40f)
                    )
                )
            )
        )
        }
        Column(
            Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = 20.dp)
        ) {
            Row(Modifier.fillMaxWidth().height(54.dp), verticalAlignment = Alignment.CenterVertically) {
                LiquidGlassIconButton(
                    hazeState, LyricsCapsuleHazeStyle, Icons.Rounded.ArrowBack, "返回播放页", onBack,
                    size = 40.dp, iconSize = 19.dp
                )
                Column(
                    Modifier.weight(1f).padding(horizontal = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(title, color = LyricTextColor, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(artist, color = Muted, fontSize = 10.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (result.hasTranslation) {
                    LiquidGlassIconButton(
                        hazeState, LyricsCapsuleHazeStyle, Icons.Rounded.Translate,
                        if (showTranslation) "隐藏译文" else "显示译文",
                        onToggleTranslation,
                        size = 40.dp,
                        iconSize = 19.dp,
                        tint = LyricTextColor.copy(alpha = if (showTranslation) 1f else .45f),
                    )
                    Spacer(Modifier.width(8.dp))
                }
                LiquidGlassIconButton(
                    hazeState, LyricsCapsuleHazeStyle, Icons.Rounded.Refresh, "刷新歌词", onReload,
                    size = 40.dp, iconSize = 19.dp, enabled = !loading
                )
            }

            Row(Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        loading -> "正在获取歌词…"
                        result.isEmpty -> result.source.takeIf { it.isNotBlank() && it != "尚未加载" } ?: "暂时没有匹配到歌词"
                        else -> result.source
                    },
                    color = Muted,
                    fontSize = 10.sp,
                    modifier = Modifier.weight(1f)
                )
                AnimatedVisibility(
                    visible = userBrowsing && synced,
                    enter = fadeIn(tween(200)) + scaleIn(initialScale = .85f, animationSpec = tween(200)),
                    exit = fadeOut(tween(160)) + scaleOut(targetScale = .85f, animationSpec = tween(160))
                ) {
                    Row(
                        Modifier.clip(CircleShape)
                            .background(Color.White.copy(alpha = .14f))
                            .clickable { userBrowsing = false; userScrolling = false }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.MyLocation, null, tint = TextMain.copy(alpha = .9f), modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("回到当前", color = TextMain.copy(alpha = .9f), fontSize = 11.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }

            // 歌词列表铺满，操作台悬浮在底部：歌词滚到操作台下面时会被液态玻璃折射/模糊
            Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = DeckA)
                }
                lines.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Rounded.MusicOff, null, tint = Muted, modifier = Modifier.size(42.dp))
                        Spacer(Modifier.height(12.dp))
                        Text("暂时没有匹配到歌词", color = LyricTextColor, fontWeight = FontWeight.SemiBold)
                        Text("检查网络，或在歌曲同目录放置同名 .lrc 文件", color = Muted, fontSize = 11.sp)
                        TextButton(onClick = onReload) { Text("重新获取", color = DeckA) }
                    }
                }
                else -> LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize()
                        .hazeSource(state = hazeState)
                        // 顶部渐隐，歌词滑入更柔和（底部由操作台承接）
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        .drawWithContent {
                            drawContent()
                            drawRect(
                                Brush.verticalGradient(
                                    0f to Color.Transparent, .07f to Color.Black,
                                    1f to Color.Black
                                ),
                                blendMode = BlendMode.DstIn
                            )
                        },
                    contentPadding = PaddingValues(top = 96.dp, bottom = 240.dp, start = 2.dp, end = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    itemsIndexed(lines, key = { index, _ -> index }) { index, line ->
                        val bright = TextMain
                        val itemInteraction = remember { MutableInteractionSource() }
                        val pressed by itemInteraction.collectIsPressedAsState()
                        val pressScale by animateFloatAsState(
                            targetValue = if (pressed && synced) .965f else 1f,
                            animationSpec = spring(dampingRatio = .5f, stiffness = Spring.StiffnessMedium),
                            label = "lyricLinePress"
                        )
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(
                                    interactionSource = itemInteraction,
                                    indication = null,
                                    enabled = synced
                                ) {
                                    onSeek(line.timeMs)
                                    userBrowsing = false
                                }
                                .graphicsLayer {
                                    val b = browse.value
                                    translationY = shifts.getOrNull(index)?.value ?: 0f
                                    if (synced) {
                                        val distance = abs(index - focus.value)
                                        val near = (1f - distance).coerceIn(0f, 1f)
                                        val far = (distance / 5f).coerceIn(0f, 1f)
                                        val restAlpha = .52f - .24f * far + .48f * near
                                        val restScale = .86f + .14f * near
                                        // 浏览时平滑过渡到“全部清晰”，自动滚动时 b 恒为 0，层次保持
                                        alpha = (restAlpha + (.9f + .1f * near - restAlpha) * b).coerceIn(0f, 1f)
                                        val scale = (restScale + (1f - restScale) * b) * pressScale
                                        scaleX = scale
                                        scaleY = scale
                                        renderEffect = if (blurLevels != null && b < .5f && distance > 0.5f) {
                                            blurLevels[((distance - .5f) * 1.25f).toInt().coerceIn(0, blurLevels.lastIndex)]
                                        } else null
                                    } else {
                                        alpha = .92f
                                        scaleX = pressScale
                                        scaleY = pressScale
                                        renderEffect = null
                                    }
                                    transformOrigin = TransformOrigin(0f, .5f)
                                }
                                .padding(vertical = 5.dp, horizontal = 4.dp)
                        ) {
                            KaraokeLineText(
                                line = line,
                                nextLineStartMs = lines.getOrNull(index + 1)?.timeMs,
                                index = index,
                                synced = synced,
                                activeIndex = activeIndex,
                                smoothPos = smoothPos,
                                bright = bright,
                            )
                            if (showTranslation && line.translatedText.isNotBlank()) {
                                Text(
                                    text = line.translatedText,
                                    color = TextMain.copy(alpha = .72f),
                                    fontSize = 16.sp,
                                    lineHeight = 22.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(top = 3.dp)
                                )
                            }
                            if (synced) {
                                // 间奏：这一行唱完后到下一行之间空档 ≥5 秒，就显示三个呼吸小圆点（苹果歌词同款）
                                val nextStart = lines.getOrNull(index + 1)?.timeMs
                                val lineEnd = line.wordTimings.lastOrNull()?.let { it.timeMs + 1_200L }
                                    ?: (line.timeMs + maxOf(2_500L, line.originalText.length * 260L))
                                if (nextStart != null && nextStart - lineEnd >= INTERLUDE_MIN_GAP_MS) {
                                    InterludeDots(index, lineEnd, nextStart - 200L, activeIndex, smoothPos)
                                }
                            }
                        }
                    }
                }
            }

            LyricsTransportControls(
                modifier = Modifier.align(Alignment.BottomCenter),
                hazeState = hazeState,
                positionMs = positionMs,
                durationMs = durationMs,
                isPlaying = isPlaying,
                onSeek = onSeek,
                onTogglePlayback = onTogglePlayback
            )
            // 播放/恢复输出的状态在歌词页也要看得到，否则点了播放没有任何反馈
            if (status.isNotBlank() && status != "已暂停") {
                Text(
                    status, color = Muted, fontSize = 11.sp, maxLines = 1,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
            }
        }
    }
}


private const val INTERLUDE_MIN_GAP_MS = 5_000L

/** 间奏呼吸小圆点：空档内依次点亮三个圆点并轻微“呼吸”，出现/消失时高度和缩放平滑过渡。 */
@Composable
private fun InterludeDots(
    index: Int,
    startMs: Long,
    endMs: Long,
    activeIndex: State<Int>,
    smoothPos: () -> Long,
) {
    val show by remember(index, startMs, endMs) {
        derivedStateOf {
            val now = smoothPos()
            activeIndex.value == index && now >= startMs && now < endMs
        }
    }
    val height by androidx.compose.animation.core.animateDpAsState(
        targetValue = if (show) 34.dp else 0.dp,
        animationSpec = spring(dampingRatio = .85f, stiffness = Spring.StiffnessMediumLow),
        label = "interludeHeight",
    )
    if (height < .5.dp) return
    val dotColor = TextMain
    Canvas(Modifier.fillMaxWidth().height(height).clipToBounds()) {
        val now = smoothPos()
        val span = (endMs - startMs).coerceAtLeast(1L)
        val p = ((now - startMs).toFloat() / span).coerceIn(0f, 1f)
        val appear = (height.toPx() / 34.dp.toPx()).coerceIn(0f, 1f)
        // 结尾 0.5 秒内整体略微缩小，给下一行让位
        val tail = ((endMs - now) / 500f).coerceIn(0f, 1f)
        val breath = 1f + .10f * kotlin.math.sin(now / 1000f * (2f * Math.PI.toFloat() / 3f))
        val scale = appear * (.75f + .25f * tail) * breath
        val r = 5.dp.toPx()
        val gap = 20.dp.toPx()
        val cy = size.height / 2f
        val x0 = 8.dp.toPx() + r
        val groupCenterX = x0 + gap
        for (k in 0..2) {
            val lit = (p * 3f - k).coerceIn(0f, 1f)
            val cx = groupCenterX + (k - 1) * gap * scale
            drawCircle(
                color = dotColor.copy(alpha = (.28f + .72f * lit) * appear),
                radius = r * scale,
                center = androidx.compose.ui.geometry.Offset(cx, cy),
            )
        }
    }
}

/** 把第 [index] 行滚动到焦点位置。滚动瞬间完成，每一行从旧位置用弹簧弹回新位置，并按距离错峰。 */
private suspend fun LazyListState.centerOn(index: Int, shifts: List<Animatable<Float, AnimationVector1D>>) {
    val visibleBefore = layoutInfo.visibleItemsInfo.map { it.index }
    var item = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
    if (item == null) {
        // 目标不在屏幕内：直接跳过去，不做弹簧位移
        shifts.forEach { it.snapTo(0f) }
        scrollToItem(index)
        item = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return
        val start = layoutInfo.viewportStartOffset
        val end = layoutInfo.viewportEndOffset
        val target = start + (end - start) * FOCUS_ANCHOR
        val fix = item.offset + item.size / 2f - target
        if (abs(fix) >= 1f) scrollBy(fix)
        return
    }
    val start = layoutInfo.viewportStartOffset
    val end = layoutInfo.viewportEndOffset
    val target = start + (end - start) * FOCUS_ANCHOR
    val delta = item.offset + item.size / 2f - target
    if (abs(delta) < 1f) return
    // 先把可见行“钉”在旧位置，再瞬间滚动；随后每行弹回 0
    visibleBefore.forEach { i -> shifts.getOrNull(i)?.snapTo(-delta) }
    scrollBy(delta)
    coroutineScope {
        visibleBefore.forEach { i ->
            val anim = shifts.getOrNull(i) ?: return@forEach
            launch {
                if (i > index) delay(min((i - index) * STAGGER_MS, STAGGER_MAX_MS))
                anim.animateTo(0f, LineSpring)
            }
        }
    }
}

/**
 * 平滑播放进度：播放时每帧外推（进度原本约 200ms 才更新一次，逐字动画会一顿一顿），
 * 暂停或拖动时直接跟随真实进度。只在绘制阶段读取，不会触发歌词列表重组。
 */
@Composable
private fun rememberSmoothPositionMs(positionMs: () -> Long, isPlaying: Boolean, enabled: Boolean): () -> Long {
    val smooth = remember { mutableLongStateOf(0L) }
    LaunchedEffect(isPlaying, enabled) {
        if (!enabled) return@LaunchedEffect
        if (!isPlaying) {
            snapshotFlow { positionMs() }.collect { smooth.longValue = it }
            return@LaunchedEffect
        }
        var anchorPos = positionMs()
        var anchorNanos = -1L
        smooth.longValue = anchorPos
        while (true) {
            withFrameNanos { now ->
                val raw = positionMs()
                if (anchorNanos < 0L || raw != anchorPos) {
                    anchorPos = raw
                    anchorNanos = now
                }
                val elapsedMs = ((now - anchorNanos) / 1_000_000L).coerceIn(0L, 400L)
                smooth.longValue = anchorPos + elapsedMs
            }
        }
    }
    return { smooth.longValue }
}

/** 逐字高亮行。有逐字时间戳：每个字独立扫光，并在开唱时“弹起”；普通 LRC 退化为整行扫光。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KaraokeLineText(
    line: LyricLine,
    nextLineStartMs: Long?,
    index: Int,
    synced: Boolean,
    activeIndex: State<Int>,
    smoothPos: () -> Long,
    bright: Color,
) {
    val style = TextStyle(
        fontSize = 26.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.2).sp,
        fontWeight = FontWeight.Bold,
    )
    val words = line.wordTimings

    if (words.isEmpty()) {
        Box {
            Text(line.originalText, color = bright.copy(alpha = .35f), style = style)
            Text(
                line.originalText, color = bright, style = style,
                modifier = Modifier
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        val fill = lineFill(index, activeIndex, synced, line, nextLineStartMs, smoothPos())
                        softFill(fill, 28.dp.toPx()) { drawContent() }
                    }
            )
        }
        return
    }

    // 每个字一个弹簧：开唱时放大、上浮，再弹回。只在有逐字时间戳时启用。
    val pops = remember(line) { List(words.size) { Animatable(0f) } }
    LaunchedEffect(line, synced) {
        if (!synced) return@LaunchedEffect
        var started = -1
        snapshotFlow { if (activeIndex.value == index) smoothPos() else Long.MIN_VALUE }
            .collect { now ->
                if (now == Long.MIN_VALUE) return@collect
                val count = words.count { it.timeMs <= now + WORD_LEAD_MS }
                if (started < 0) {
                    // 第一次进入（或从中间 seek 进来）：已唱过的字不再弹
                    started = count
                    return@collect
                }
                if (count < started) {
                    // 回拖：把弹起的字复位
                    started = count
                    pops.forEach { it.snapTo(0f) }
                    return@collect
                }
                while (started < count) {
                    val i = started++
                    launch {
                        pops[i].animateTo(1f, WordRiseSpring)
                        pops[i].animateTo(0f, WordFallSpring)
                    }
                }
            }
    }

    FlowRow {
        words.forEachIndexed { wi, word ->
            if (wi > 0 && needsSpace(words[wi - 1].text, word.text)) Spacer(Modifier.width(6.dp))
            val nextStart = words.getOrNull(wi + 1)?.timeMs
                ?: nextLineStartMs ?: (word.timeMs + 1_000L)
            Box(
                Modifier.graphicsLayer {
                    val p = pops[wi].value
                    val s = 1f + .07f * p
                    scaleX = s
                    scaleY = s
                    translationY = -3.dp.toPx() * p
                    transformOrigin = TransformOrigin(.5f, 1f)
                }
            ) {
                Text(word.text, color = bright.copy(alpha = .35f), style = style)
                Text(
                    word.text, color = bright, style = style,
                    modifier = Modifier
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        .drawWithContent {
                            val fill = wordFill(index, activeIndex, synced, word.timeMs, nextStart, smoothPos())
                            softFill(fill, 10.dp.toPx()) { drawContent() }
                        }
                )
            }
        }
    }
}

/** 带柔和渐变边缘的扫光（苹果歌词那种“光扫过去”，而不是硬切）。fill=0 不画，fill=1 直接整画。 */
private inline fun ContentDrawScope.softFill(fill: Float, edge: Float, drawText: () -> Unit) {
    if (fill <= 0f) return
    if (fill >= 1f) { drawText(); return }
    drawText()
    val e = minOf(edge, size.width * .6f).coerceAtLeast(1f)
    val head = fill * (size.width + e)
    drawRect(
        Brush.horizontalGradient(0f to Color.Black, 1f to Color.Transparent, startX = head - e, endX = head),
        blendMode = BlendMode.DstIn,
    )
}

private fun needsSpace(prev: String, next: String): Boolean {
    if (prev.isEmpty() || next.isEmpty()) return false
    val a = prev.last()
    val b = next.first()
    return a.code < 128 && b.code < 128 && a.isLetterOrDigit() && b.isLetterOrDigit()
}

/** 整行扫光的比例：已唱过的行全亮，未唱的行全暗，当前行按时间线性推进。 */
private fun lineFill(
    index: Int, active: State<Int>, synced: Boolean, line: LyricLine, nextStart: Long?, positionMs: Long,
): Float {
    if (!synced) return 1f
    val cur = active.value
    if (index < cur) return 1f
    if (index > cur) return 0f
    val start = line.timeMs
    val end = nextStart ?: (start + 4_000L)
    if (end <= start) return 1f
    return ((positionMs + WORD_LEAD_MS - start).toFloat() / (end - start)).coerceIn(0f, 1f)
}

/** 单个字的扫光比例。 */
private fun wordFill(
    index: Int, active: State<Int>, synced: Boolean, wordStart: Long, wordEnd: Long, positionMs: Long,
): Float {
    if (!synced) return 1f
    val cur = active.value
    if (index < cur) return 1f
    if (index > cur) return 0f
    val now = positionMs + WORD_LEAD_MS
    if (now >= wordEnd) return 1f
    if (now <= wordStart) return 0f
    return ((now - wordStart).toFloat() / (wordEnd - wordStart).coerceAtLeast(1L)).coerceIn(0f, 1f)
}

@Composable
private fun LyricsTransportControls(
    modifier: Modifier,
    hazeState: HazeState,
    positionMs: () -> Long,
    durationMs: Long,
    isPlaying: Boolean,
    onSeek: (Long) -> Unit,
    onTogglePlayback: () -> Unit
) {
    var seeking by remember { mutableStateOf(false) }
    var seekProgress by remember { mutableFloatStateOf(0f) }
    val position = positionMs()
    val progress = if (durationMs > 0L) (position.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    Box(
        modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp)
            .liquidGlassFrame(RoundedCornerShape(30.dp))
    ) {
        LiquidGlassBackdrop(hazeState, LyricsCapsuleHazeStyle, cornerRadius = 30.dp)
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Slider(
                value = if (seeking) seekProgress else progress,
                onValueChange = { seekProgress = it; seeking = true },
                onValueChangeFinished = {
                    onSeek((seekProgress * durationMs).toLong())
                    seeking = false
                },
                enabled = durationMs > 0L,
                modifier = Modifier.fillMaxWidth().height(26.dp),
                colors = SliderDefaults.colors(
                    thumbColor = TextMain,
                    activeTrackColor = TextMain,
                    inactiveTrackColor = TextMain.copy(alpha = .16f)
                )
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(lyricTime(if (seeking) (seekProgress * durationMs).toLong() else position),
                    color = Muted, fontSize = 10.sp)
                Spacer(Modifier.weight(1f))
                val haptic = LocalHapticFeedback.current
                SpringPressActionButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        AppLog.i("歌词页", "点击播放键 isPlaying=$isPlaying")
                        onTogglePlayback()
                    },
                    modifier = Modifier.size(48.dp),
                ) {
                    androidx.compose.animation.AnimatedContent(
                        targetState = isPlaying,
                        transitionSpec = {
                            (fadeIn(tween(160, delayMillis = 40)) + scaleIn(initialScale = .6f, animationSpec = spring(dampingRatio = .55f, stiffness = Spring.StiffnessMedium))) togetherWith
                                (fadeOut(tween(110)) + scaleOut(targetScale = .6f, animationSpec = tween(110)))
                        },
                        label = "lyrics-play-pause",
                    ) { playing ->
                        Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            if (playing) "暂停" else "播放", tint = TextMain, modifier = Modifier.size(32.dp))
                    }
                }
                Spacer(Modifier.weight(1f))
                Text(lyricTime(durationMs), color = Muted, fontSize = 10.sp)
            }
        }
    }
}

@Composable
private fun LyricsFlowBackground(primary: Color, secondary: Color, tertiary: Color, animate: Boolean, extras: State<List<Color>>? = null) {
    val a = rememberUpdatedState(primary)
    val b = rememberUpdatedState(secondary)
    val c = rememberUpdatedState(tertiary)
    Box(Modifier.fillMaxSize().ambientBackground(a, b, c, animate = animate, strength = 1.25f, extras = extras))
}

private fun lyricTime(ms: Long): String {
    val s = ms.coerceAtLeast(0L) / 1000L
    return "%d:%02d".format(s / 60, s % 60)
}
