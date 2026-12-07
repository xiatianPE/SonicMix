package com.sonicmix.ui

import android.graphics.RenderEffect as PlatformRenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import com.sonicmix.library.LyricLine
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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

private val LyricTextColor: Color @Composable get() = TextMain

/** 当前行在可视区域内的“焦点”位置（0 = 顶，1 = 底）。 */
private const val FOCUS_ANCHOR = 0.36f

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
            else focus.animateTo(index.toFloat(), spring(dampingRatio = .88f, stiffness = Spring.StiffnessLow))
        }
    }
    // 自动滚动：把当前行放到焦点位置
    LaunchedEffect(result) {
        snapshotFlow { activeIndex.value to userBrowsing }.collectLatest { (index, browsing) ->
            if (index >= 0 && !browsing && lines.isNotEmpty()) listState.centerOn(index)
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
                        val sweepEdgeColor = TextMain
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(enabled = synced) {
                                    onSeek(line.timeMs)
                                    userBrowsing = false
                                }
                                .graphicsLayer {
                                    val b = browse.value
                                    if (synced) {
                                        val distance = abs(index - focus.value)
                                        val near = (1f - distance).coerceIn(0f, 1f)
                                        val far = (distance / 5f).coerceIn(0f, 1f)
                                        val restAlpha = .52f - .24f * far + .48f * near
                                        val restScale = .93f + .07f * near
                                        // 浏览时平滑过渡到“全部清晰”，自动滚动时 b 恒为 0，层次保持
                                        alpha = restAlpha + (.9f + .1f * near - restAlpha) * b
                                        val scale = restScale + (1f - restScale) * b
                                        scaleX = scale
                                        scaleY = scale
                                        renderEffect = if (blurLevels != null && b < .5f && distance > 0.5f) {
                                            blurLevels[((distance - .5f) * 1.25f).toInt().coerceIn(0, blurLevels.lastIndex)]
                                        } else null
                                    } else {
                                        alpha = .92f
                                        renderEffect = null
                                    }
                                    transformOrigin = TransformOrigin(0f, .5f)
                                }
                                .padding(vertical = 5.dp, horizontal = 4.dp)
                        ) {
                            Box {
                                // 底层：未唱到的暗色字
                                Text(
                                    text = line.originalText,
                                    color = TextMain.copy(alpha = .35f),
                                    fontSize = 26.sp,
                                    lineHeight = 34.sp,
                                    letterSpacing = (-0.2).sp,
                                    fontWeight = FontWeight.Bold
                                )
                                // 上层：按进度裁切的亮色字，只在绘制阶段读取进度，不触发重组
                                Text(
                                    text = line.originalText,
                                    color = TextMain,
                                    fontSize = 26.sp,
                                    lineHeight = 34.sp,
                                    letterSpacing = (-0.2).sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.drawWithContent {
                                        val fill = karaokeFill(index, lines, activeIndex, positionMs, synced)
                                        val revealRight = size.width * fill
                                        // 逐行高亮保留原有的低成本裁切；在扫光前沿加一条柔和的
                                        // 羽化亮边，让文字高亮不再像硬切遮罩。
                                        clipRect(right = revealRight) {
                                            this@drawWithContent.drawContent()
                                        }
                                        if (synced && activeIndex.value == index && fill > 0f && fill < 1f) {
                                            val edgeWidth = 18.dp.toPx()
                                            val edgeLeft = (revealRight - edgeWidth).coerceAtLeast(0f)
                                            drawRect(
                                                brush = Brush.horizontalGradient(
                                                    colors = listOf(
                                                        Color.Transparent,
                                                        sweepEdgeColor.copy(alpha = .10f),
                                                        sweepEdgeColor.copy(alpha = .22f),
                                                        Color.Transparent
                                                    ),
                                                    startX = edgeLeft,
                                                    endX = revealRight + edgeWidth * .35f
                                                ),
                                                topLeft = Offset(edgeLeft, 0f),
                                                size = androidx.compose.ui.geometry.Size(
                                                    (edgeWidth * 1.35f).coerceAtMost(size.width - edgeLeft),
                                                    size.height
                                                )
                                            )
                                        }
                                    }
                                )
                            }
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
            }
        }
    }
}

/** 把第 [index] 行滚动到列表“焦点位置”；不在屏幕内时先跳转再微调。 */
private suspend fun LazyListState.centerOn(index: Int) {
    var smooth = true
    var item = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
    if (item == null) {
        scrollToItem(index)
        item = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return
        smooth = false
    }
    val start = layoutInfo.viewportStartOffset
    val end = layoutInfo.viewportEndOffset
    val target = start + (end - start) * FOCUS_ANCHOR
    val delta = item.offset + item.size / 2f - target
    if (abs(delta) < 1f) return
    if (smooth) animateScrollBy(delta, spring(dampingRatio = .9f, stiffness = Spring.StiffnessLow))
    else scrollBy(delta)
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
                IconButton(onClick = onTogglePlayback, modifier = Modifier.size(42.dp)) {
                    Icon(if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        if (isPlaying) "暂停" else "播放", tint = TextMain, modifier = Modifier.size(28.dp))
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

/** 当前行演唱进度 0..1。优先按真实逐字时间戳推进；普通 LRC 回退为整行时间估算。 */
private fun karaokeFill(
    index: Int,
    lines: List<LyricLine>,
    active: State<Int>,
    positionMs: () -> Long,
    synced: Boolean,
): Float {
    if (!synced || active.value != index) return 1f
    val line = lines[index]
    val now = positionMs() + 120L
    val words = line.wordTimings
    if (words.isNotEmpty()) {
        val totalWeight = words.sumOf { it.text.length.coerceAtLeast(1) }.toFloat()
        if (totalWeight <= 0f) return 1f
        var completedWeight = 0f
        words.forEachIndexed { wordIndex, word ->
            val weight = word.text.length.coerceAtLeast(1).toFloat()
            val nextStart = words.getOrNull(wordIndex + 1)?.timeMs
                ?: (lines.getOrNull(index + 1)?.timeMs ?: (word.timeMs + 1_000L))
            when {
                now >= nextStart || nextStart <= word.timeMs -> completedWeight += weight
                now >= word.timeMs -> {
                    val wordProgress = ((now - word.timeMs).toFloat() /
                        (nextStart - word.timeMs).coerceAtLeast(1L)).coerceIn(0f, 1f)
                    completedWeight += weight * wordProgress
                }
            }
        }
        return (completedWeight / totalWeight).coerceIn(0f, 1f)
    }
    val start = line.timeMs
    val end = lines.getOrNull(index + 1)?.timeMs ?: (start + 4_000L)
    if (end <= start) return 1f
    return ((now - start).toFloat() / (end - start)).coerceIn(0f, 1f)
}

private fun lyricTime(ms: Long): String {
    val s = ms.coerceAtLeast(0L) / 1000L
    return "%d:%02d".format(s / 60, s % 60)
}
