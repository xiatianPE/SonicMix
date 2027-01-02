package com.sonicmix.ui

import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import android.content.res.Configuration

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import com.sonicmix.library.LyricsRepository
import com.sonicmix.library.LyricsBlockList
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.MusicOff
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.sonicmix.library.Track
import coil.compose.AsyncImage
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.AppLog
import com.sonicmix.library.LyricLine
import com.sonicmix.library.LyricsResult
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.min

private val LyricTextColor: Color @Composable get() = TextMain
/** 对唱时，每位歌手的歌词在对侧留出的空白宽度。 */
private val DUET_INDENT = 44.dp

/** 歌词字体：大号粗体、紧字距，和 Apple Music 的歌词排版一致。 */
private val LyricTextStyle = TextStyle(
    fontSize = 28.sp,
    lineHeight = 36.sp,
    letterSpacing = (-0.3).sp,
    fontWeight = FontWeight.Bold,
    // 每行严格等于 lineHeight：普通行（Text）和逐字行（手动排版）的行距完全一致
    lineHeightStyle = LineHeightStyle(
        alignment = LineHeightStyle.Alignment.Center,
        trim = LineHeightStyle.Trim.None,
    ),
)

/** 歌词页与全应用共用主界面的液态玻璃参数。 */
private val LyricsCapsuleHazeStyle = SonicLiquidGlassHazeStyle

/**
 * 歌词页（Apple Music 风格）。动效参数见 [LyricsMotion.kt]，逐字渲染见 [LyricsLineViews.kt]。
 *
 * 性能要点：
 * 1. 播放进度是 `() -> Long`，只在绘制阶段读取，歌词列表不会随进度重组；
 * 2. 每一行的位移 / 缩放 / 亮度 / 模糊都在 graphicsLayer 里按“与焦点的距离”现算，
 *    整个列表共用一个 [focus] 动画值，切换歌词行时没有任何重组；
 * 3. 模糊用预先生成的一组 RenderEffect，每帧只是换档，不创建对象。
 */
@Composable
internal fun LyricsScreen(
    title: String,
    artist: String,
    coverTrack: Track? = null,
    coverModifier: Modifier = Modifier,
    titleModifier: Modifier = Modifier,
    artistModifier: Modifier = Modifier,
    result: LyricsResult,
    loading: Boolean,
    activeIndex: State<Int>,
    positionMs: () -> Long,
    durationMs: Long,
    trackId: Long,
    isPlaying: State<Boolean>,
    /** 外部共享的平滑进度（行切换与逐字扫光用同一个时钟）；不传则自己建一个。 */
    sharedSmoothPos: (() -> Long)? = null,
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
    embedded: Boolean = false,
    embeddedModifier: Modifier = Modifier,
    onBlocked: () -> Unit = {},
) {
    val blockContext = LocalContext.current
    var blockTarget by remember { mutableStateOf<String?>(null) }
    blockTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { blockTarget = null },
            title = { Text("屏蔽这类歌词行？") },
            text = { Text(target) },
            confirmButton = {
                TextButton(onClick = {
                    LyricsBlockList.add(blockContext, target)
                    LyricsRepository.clearPreloaded()
                    blockTarget = null
                    onBlocked()
                }) { Text("屏蔽") }
            },
            dismissButton = {
                Row {
                    if (LyricsBlockList.count(blockContext) > 0) {
                        TextButton(onClick = {
                            LyricsBlockList.clear(blockContext)
                            LyricsRepository.clearPreloaded()
                            blockTarget = null
                            onBlocked()
                        }) { Text("清空屏蔽记录") }
                    }
                    TextButton(onClick = { blockTarget = null }) { Text("取消") }
                }
            },
        )
    }
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    // 列表状态必须跟着“曲目 + 歌词”走：否则切歌后滚动位置 / 上一次的布局信息会留在上一首，
    // 自动对齐拿到过期的行位置，表现为歌词页还停在上一首的状态。
    val listState = remember(trackId, result) { LazyListState() }
    // 歌词页自己的 Haze：流光背景 + 歌词列表都是模糊源，操作台就能折射它们
    val hazeState = remember { HazeState() }
    val lines = result.lines
    val synced = result.synced
    // 对唱歌曲：左右分区（第二位歌手整体靠右，两侧各留出一段空白，像 Apple Music 那样错开）
    val duet = remember(result) { result.lines.any { it.alignEnd } }
    LyricsRomanPref.load(blockContext)
    val showRoman = LyricsRomanPref.on
    var layerMenu by remember(trackId) { mutableStateOf(false) }
    // 在歌词页内部直接读取独立 StateFlow，播放状态变化会明确触发此页面重组。
    val playing = isPlaying.value

    // userBrowsing：用户在“浏览”歌词（暂停自动跟随，显示“回到当前”）
    var userBrowsing by remember(trackId, result) { mutableStateOf(false) }
    // userScrolling：仅由手指拖动 / 其惯性滚动触发；程序自动滚动时始终为 false，
    // 所以自动跟随期间的模糊、缩放、亮度层次保持不变。
    var userScrolling by remember(trackId, result) { mutableStateOf(false) }
    var dragToken by remember(trackId, result) { mutableIntStateOf(0) }
    // 0 = 聚焦（有模糊/层次），1 = 浏览中（全部清晰）。动画过渡，避免突变闪烁。
    val browse = animateFloatAsState(
        targetValue = if (userScrolling) 1f else 0f,
        animationSpec = tween(if (userScrolling) 220 else 520, easing = FastOutSlowInEasing),
        label = "lyricBrowse",
    )

    // 整个列表共用一个连续的“当前行下标”，每一行按与它的距离决定样式
    val focus = remember(trackId, result) { Animatable(activeIndex.value.coerceAtLeast(0).toFloat()) }
    // 每一行一个位移补偿弹簧（Apple Music 式“瀑布”弹起的来源）
    val shifts = remember(trackId, result) { List(lines.size) { Animatable(0f) } }
    // 入场：对齐完成后，歌词从下往上依次浮现
    val reveal = remember(trackId, result) { Animatable(0f) }
    var aligned by remember(trackId, result) { mutableStateOf(false) }
    // 锚点像素位置（由下方 BoxWithConstraints 在布局时写入；不需要触发重组，所以不是 State）
    val anchorHolder = remember { floatArrayOf(0f) }

    val blurEffects = rememberLyricBlurEffects()
    val ownSmoothPos = rememberSmoothPositionMs(
        positionMs, playing,
        enabled = sharedSmoothPos == null && synced && lines.isNotEmpty() && !loading,
    )
    val smoothPos = sharedSmoothPos ?: ownSmoothPos

    // 只监听“手指拖动”开始；程序化滚动不会产生 DragInteraction。
    LaunchedEffect(listState, trackId, result) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                userBrowsing = true
                userScrolling = true
                dragToken++
            }
        }
    }
    // 每次拖动重启：等滚动（含惯性）完全停下 → 0.9s 后恢复聚焦 → 再 2.6s 恢复自动跟随
    LaunchedEffect(dragToken) {
        if (dragToken == 0) return@LaunchedEffect
        withTimeoutOrNull(400) { snapshotFlow { listState.isScrollInProgress }.first { it } }
        snapshotFlow { listState.isScrollInProgress }.first { !it }
        delay(900)
        userScrolling = false
        delay(2_600)
        userBrowsing = false
    }
    // 焦点动画：当前行一变，焦点弹簧滑向它；距离很远（seek）就直接跳
    LaunchedEffect(trackId, result) {
        snapshotFlow { activeIndex.value }.collectLatest { index ->
            val target = index.coerceAtLeast(0).toFloat()
            if (abs(target - focus.value) > 2.5f) focus.snapTo(target) else focus.animateTo(target, LyricFocusSpring)
        }
    }
    // 自动跟随：把当前行放到锚点；第一次对齐是瞬间的，之后才有弹簧 + 错峰
    LaunchedEffect(trackId, result, loading) {
        if (loading || lines.isEmpty()) return@LaunchedEffect
        // 等列表完成第一次测量，否则拿不到行的位置
        withTimeoutOrNull(1_500) {
            snapshotFlow { listState.layoutInfo.visibleItemsInfo.isNotEmpty() }.first { it }
        }
        var first = true
        snapshotFlow { activeIndex.value to userBrowsing }.collectLatest { (index, browsing) ->
            if (browsing) {
                settleLyricShifts(shifts)
                return@collectLatest
            }
            if (synced) listState.alignLyricTo(index.coerceAtLeast(0), anchorHolder[0], shifts, instant = first)
            first = false
            aligned = true
        }
    }
    LaunchedEffect(aligned) {
        if (!aligned) return@LaunchedEffect
        reveal.snapTo(0f)
        reveal.animateTo(1f, tween(900, easing = LinearOutSlowInEasing))
    }

    @Composable
    fun LyricsList(modifier: Modifier) {
        BoxWithConstraints(modifier) {
            val density = LocalDensity.current
            val anchorDp = maxHeight * LYRIC_ANCHOR
            anchorHolder[0] = with(density) { anchorDp.toPx() }
            // 横屏右栏缩小字号：手机用 20sp，平板用 24sp
            val lineStyle = when {
                !embedded -> LyricTextStyle
                maxHeight < 560.dp -> LyricTextStyle.copy(fontSize = 26.sp, lineHeight = 34.sp)
                else -> LyricTextStyle.copy(fontSize = 28.sp, lineHeight = 37.sp)
            }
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
                    contentPadding = PaddingValues(
                        top = anchorDp,
                        bottom = (maxHeight - anchorDp).coerceAtLeast(0.dp),
                        start = 10.dp, end = 10.dp,
                    ),
                ) {
                    itemsIndexed(lines, key = { index, _ -> index }) { index, line ->
                        LyricsLineItem(
                            index = index,
                            line = line,
                            lineStyle = lineStyle,
                            nextLineStartMs = lines.getOrNull(index + 1)?.timeMs,
                            nextAlignEnd = lines.getOrNull(index + 1)?.alignEnd == true,
                            synced = synced,
                            duet = duet,
                            showTranslation = showTranslation,
                            showRoman = showRoman,
                            activeIndex = activeIndex,
                            focus = focus,
                            shift = shifts.getOrNull(index),
                            reveal = reveal,
                            browse = browse,
                            blurEffects = blurEffects,
                            smoothPos = smoothPos,
                            onLongClick = { blockTarget = line.text },
                            onClick = {
                                onSeek(line.timeMs)
                                userBrowsing = false
                                userScrolling = false
                            },
                        )
                    }
                }
            }
        }
    }

    // 嵌入播放页右栏时只画歌词列表，背景和控件由播放页提供
    if (embedded) {
        LyricsList(embeddedModifier)
        return
    }

    Box(Modifier.fillMaxSize().blockTouchesBehind()) {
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
            (if (isLandscape) {
                Modifier.fillMaxHeight().widthIn(max = 1040.dp).fillMaxWidth().align(Alignment.TopCenter)
            } else if (LocalConfiguration.current.screenWidthDp >= 600) {
                Modifier.fillMaxHeight().widthIn(max = 680.dp).fillMaxWidth().align(Alignment.TopCenter)
            } else {
                Modifier.fillMaxSize()
            }).then(if (isLandscape) Modifier else Modifier.verticalScroll(rememberScrollState()))
                .topBarsPadding().navigationBarsPadding().padding(horizontal = if (isLandscape) 28.dp else 20.dp)
        ) {
            Row(Modifier.fillMaxWidth().height(54.dp), verticalAlignment = Alignment.CenterVertically) {
                LiquidGlassIconButton(
                    hazeState, LyricsCapsuleHazeStyle, Icons.Rounded.ArrowBack, "返回播放页", onBack,
                    size = 40.dp, iconSize = 19.dp
                )
                if (!isLandscape && coverTrack != null) {
                    Spacer(Modifier.width(8.dp))
                    AsyncImage(
                        model = coverTrack.albumArtUri,
                        contentDescription = "专辑封面",
                        contentScale = ContentScale.Crop,
                        modifier = coverModifier.size(40.dp).clip(RoundedCornerShape(10.dp)),
                    )
                }
                Column(
                    Modifier.weight(1f).padding(horizontal = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(title, color = LyricTextColor, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = titleModifier)
                    Text(artist, color = Muted, fontSize = 10.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = artistModifier)
                }
                if (result.hasTranslation || result.hasRoman) {
                    val on = (result.hasTranslation && showTranslation) || (result.hasRoman && showRoman)
                    LiquidGlassIconButton(
                        hazeState, LyricsCapsuleHazeStyle, Icons.Rounded.Translate,
                        "译文与音译，长按打开菜单",
                        onClick = {
                            if (result.hasTranslation) onToggleTranslation()
                            else LyricsRomanPref.set(blockContext, !showRoman)
                        },
                        size = 40.dp,
                        iconSize = 19.dp,
                        tint = LyricTextColor.copy(alpha = if (on) 1f else .45f),
                        onLongClick = { layerMenu = true },
                    )
                    Spacer(Modifier.width(8.dp))
                }
                LiquidGlassIconButton(
                    hazeState, LyricsCapsuleHazeStyle, Icons.Rounded.Refresh, "刷新歌词", onReload,
                    size = 40.dp, iconSize = 19.dp, enabled = !loading
                )
            }

            Row(
                Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                AnimatedVisibility(
                    visible = userBrowsing && synced,
                    enter = fadeIn(tween(200)) + scaleIn(initialScale = .85f, animationSpec = tween(200)),
                    exit = fadeOut(tween(160)) + scaleOut(targetScale = .85f, animationSpec = tween(160))
                ) {
                    Row(
                        Modifier.clip(CircleShape)
                            .background(ChipFill)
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

            if (isLandscape) {
                Row(
                    Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BoxWithConstraints(
                        Modifier.weight(.82f).fillMaxHeight(),
                        contentAlignment = Alignment.Center,
                    ) {
                        val coverSize = minOf(maxHeight * .78f, maxWidth * .86f)
                        AsyncImage(
                            model = coverTrack?.albumArtUri,
                            contentDescription = "专辑封面",
                            contentScale = ContentScale.Crop,
                            modifier = coverModifier.size(coverSize).clip(RoundedCornerShape(26.dp)),
                        )
                    }
                    LyricsList(Modifier.weight(1.18f).fillMaxHeight())
                }
                Column(
                    Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp),
                    verticalArrangement = Arrangement.Bottom,
                ) {
                    if (!loading && lines.isNotEmpty() && result.source.isNotBlank()) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            LyricsSourceBadge(source = result.source, hazeState = hazeState)
                        }
                    }
                    LyricsTransportControls(
                        modifier = Modifier.fillMaxWidth(),
                        hazeState = hazeState,
                        positionMs = positionMs,
                        durationMs = durationMs,
                        trackId = trackId,
                        isPlaying = playing,
                        onSeek = onSeek,
                        onTogglePlayback = onTogglePlayback
                    )
                    if (status.isNotBlank() && status != "已暂停") {
                        Text(
                            status, color = Muted, fontSize = 11.sp, maxLines = 1,
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            } else {
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    val density = LocalDensity.current
                    val anchorDp = maxHeight * LYRIC_ANCHOR
                    anchorHolder[0] = with(density) { anchorDp.toPx() }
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
                            // 顶部留出锚点高度：第一行刚好停在锚点；底部留足，最后一行也能滚到锚点
                            contentPadding = PaddingValues(
                                top = anchorDp,
                                bottom = (maxHeight - anchorDp).coerceAtLeast(220.dp),
                                start = 10.dp, end = 10.dp,
                            ),
                        ) {
                            itemsIndexed(lines, key = { index, _ -> index }) { index, line ->
                                LyricsLineItem(
                                    index = index,
                                    line = line,
                                    nextLineStartMs = lines.getOrNull(index + 1)?.timeMs,
                                    nextAlignEnd = lines.getOrNull(index + 1)?.alignEnd == true,
                                    synced = synced,
                                    duet = duet,
                                    showTranslation = showTranslation,
                                    showRoman = showRoman,
                                    activeIndex = activeIndex,
                                    focus = focus,
                                    shift = shifts.getOrNull(index),
                                    reveal = reveal,
                                    browse = browse,
                                    blurEffects = blurEffects,
                                    smoothPos = smoothPos,
                                    onLongClick = { blockTarget = line.text },
                                    onClick = {
                                        onSeek(line.timeMs)
                                        userBrowsing = false
                                        userScrolling = false
                                    },
                                )
                            }
                        }
                    }
    
    
                    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                        // 右下角：歌词来源（图标 + 名称），贴在操作台上方
                        if (!loading && lines.isNotEmpty() && result.source.isNotBlank()) {
                            Row(Modifier.fillMaxWidth().padding(end = 6.dp), horizontalArrangement = Arrangement.End) {
                                LyricsSourceBadge(source = result.source, hazeState = hazeState)
                            }
                        }
                        LyricsTransportControls(
                            modifier = Modifier,
                            hazeState = hazeState,
                            positionMs = positionMs,
                            durationMs = durationMs,
                            trackId = trackId,
                            isPlaying = playing,
                            onSeek = onSeek,
                            onTogglePlayback = onTogglePlayback
                        )
                    }
    
                    // 播放/恢复输出的状态在歌词页也要看得到，否则点了播放没有任何反馈
                    if (status.isNotBlank() && status != "已暂停") {
                        Text(
                            status, color = Muted, fontSize = 11.sp, maxLines = 1,
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
        LyricsLayerMenu(
            expanded = layerMenu,
            hazeState = hazeState,
            hasTranslation = result.hasTranslation,
            translationOn = showTranslation,
            onToggleTranslation = onToggleTranslation,
            hasRoman = result.hasRoman,
            romanOn = showRoman,
            onToggleRoman = { LyricsRomanPref.set(blockContext, !showRoman) },
            onDismiss = { layerMenu = false },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * 一行歌词。所有随焦点变化的样式（位移、缩放、亮度、模糊、入场）都在 graphicsLayer / drawBehind 里计算，
 * 即读取动画值只触发重绘，不触发重组。
 */
/** 歌词页进出场进度 0..1（进场升到 1，退场降回 0）；横屏内嵌歌词不提供。 */
internal val LocalLyricsFlight = androidx.compose.runtime.staticCompositionLocalOf<State<Float>?> { null }

/** 播放页那一行歌词在窗口里的左上角，作为当前行飞入 / 飞回的起点。 */
internal object LyricsHeroAnchor {
    var origin: androidx.compose.ui.geometry.Offset? = null
    var target by mutableStateOf<androidx.compose.ui.geometry.Offset?>(null)
    var width by mutableStateOf(0)
    var text by mutableStateOf("")
    var style by mutableStateOf(TextStyle.Default)
    var flight by mutableStateOf<State<Float>?>(null)
    val flying by derivedStateOf { target != null && (flight?.value ?: 1f) < 1f }

    fun clear() { flight = null; target = null }
}

/** 飞行中的那一句：画在页面之上，不跟着歌词页淡入淡出，也不会被列表裁掉。 */
@Composable
internal fun LyricsHeroOverlay() {
    val hero = LyricsHeroAnchor
    if (!hero.flying) return
    val density = androidx.compose.ui.platform.LocalDensity.current
    Text(
        hero.text,
        style = hero.style,
        fontWeight = FontWeight.ExtraBold,
        color = Color.White,
        modifier = Modifier
            .width(with(density) { hero.width.toDp() })
            .graphicsLayer {
                val from = hero.origin ?: return@graphicsLayer
                val to = hero.target ?: return@graphicsLayer
                val move = androidx.compose.animation.core.FastOutSlowInEasing.transform(hero.flight?.value ?: 1f)
                val startScale = 14.sp.toPx() / hero.style.fontSize.toPx()
                transformOrigin = TransformOrigin(0f, 0f)
                translationX = mix(from.x, to.x, move)
                translationY = mix(from.y, to.y, move)
                scaleX = mix(startScale, 1f, move)
                scaleY = scaleX
            },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LyricsLineItem(
    index: Int,
    line: LyricLine,
    lineStyle: TextStyle = LyricTextStyle,
    nextLineStartMs: Long?,
    nextAlignEnd: Boolean,
    synced: Boolean,
    duet: Boolean,
    showTranslation: Boolean,
    showRoman: Boolean,
    activeIndex: State<Int>,
    focus: Animatable<Float, AnimationVector1D>,
    shift: Animatable<Float, AnimationVector1D>?,
    reveal: Animatable<Float, AnimationVector1D>,
    browse: State<Float>,
    blurEffects: Array<RenderEffect?>?,
    smoothPos: () -> Long,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val bright = TextMain
    val wordSynced = synced && line.wordTimings.any { it.text.isNotBlank() }
    val lineEnd = remember(line) { lyricLineEndMs(line) }
    // 译文开启时，从左到右把灰字实时扫成白字；关闭时交给 AnimatedVisibility 收起。
    val translationSweep = remember(line) { Animatable(0f) }
    LaunchedEffect(showTranslation, line) {
        if (showTranslation && line.translatedText.isNotBlank()) {
            translationSweep.snapTo(0f)
            translationSweep.animateTo(
                targetValue = 1f,
                animationSpec = tween(720, easing = LinearOutSlowInEasing),
            )
        }
    }
    // 这一行唱完到下一行开始之间有长空档 → 在这一行下面显示间奏圆点
    val gapStart = if (synced && nextLineStartMs != null && nextLineStartMs - lineEnd >= LYRIC_INTERLUDE_MIN_GAP_MS) lineEnd else -1L
    // 第一行：前奏期间保持暗淡，开唱时才点亮
    val introStart = if (synced && index == 0) line.timeMs else -1L

    // 0..1：这一行当前多“活跃”。焦点动画 + 间奏/前奏时的淡出，全部在读取处现算
    val activeness: () -> Float = remember(index, focus, smoothPos, gapStart, introStart) {
        {
            var a = smooth01(1f - abs(index - focus.value))
            if (a > 0f && introStart >= 0L) a *= smooth01((smoothPos() - introStart + 280L) / 280f)
            if (a > 0f && gapStart >= 0L) a *= 1f - smooth01((smoothPos() - gapStart) / 420f)
            a
        }
    }
    val dimAlpha: () -> Float = remember(browse) {
        { mix(LYRIC_DIM_ALPHA, LYRIC_BROWSE_DIM_ALPHA, browse.value) }
    }

    // 0..1：这一行按自己的逐字时间是否正在唱。唱着的行即使不是当前行，也不模糊、不缩小、不压暗。
    // derivedStateOf：进度每帧在变，但只有强度变化时才让图层重绘。
    val singingSpan = remember(line, nextLineStartMs, wordSynced) {
        if (wordSynced) lyricSingingSpan(line, nextLineStartMs) else LongRange.EMPTY
    }
    val singing = remember(singingSpan, smoothPos) {
        derivedStateOf { lyricSingingAmount(smoothPos() + LYRIC_WORD_LEAD_MS, singingSpan) }
    }

    val flight = LocalLyricsFlight.current
    // 转场结束后模糊才渐渐加上：飞行途中每帧重算模糊是掉帧的大头
    val landed = remember(flight) { derivedStateOf { flight == null || flight.value >= 1f } }
    val blurIn = animateFloatAsState(if (landed.value) 1f else 0f, tween(220), label = "lyricBlurIn")
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressAnim = animateFloatAsState(
        targetValue = if (pressed && synced) 1f else 0f,
        animationSpec = spring(dampingRatio = .55f, stiffness = Spring.StiffnessMedium),
        label = "lyricLinePress",
    )

    Column(
        Modifier.fillMaxWidth()
            .graphicsLayer {
                val b = browse.value
                val d = abs(index - focus.value)
                var ty = shift?.value ?: 0f
                var alpha = 1f
                var scale = 1f
                var effect: RenderEffect? = null
                if (synced) {
                    val s = singing.value
                    val a = maxOf(activeness(), s)
                    // 越远越暗一点（浏览时取消），逐字行自己处理“已唱/未唱”的明暗
                    val far = 1f - .4f * smooth01((d - 1f) / 4f) * (1f - b) * (1f - s)
                    alpha = (if (wordSynced) 1f else mix(mix(LYRIC_DIM_ALPHA, LYRIC_BROWSE_DIM_ALPHA, b), 1f, a)) * far
                    scale = mix(mix(LYRIC_INACTIVE_SCALE, 1f, a), 1f, b)
                    // 渐进式模糊：离当前行越远越糊，当前行清晰；浏览时平滑过渡到全部清晰
                    val blurDp = if (d < 0.001f) 0f
                    else min(LYRIC_MAX_BLUR_DP, d * LYRIC_BLUR_PER_LINE_DP) * (1f - b) * (1f - s) * blurIn.value
                    effect = blurEffects?.getOrNull(blurStepFor(blurDp))
                } else {
                    alpha = .92f
                }
                // 入场：离当前行近的先浮现，从下方升起
                val t = (reveal.value * 1.7f - min(d, 7f) * .1f).coerceIn(0f, 1f)
                val r = 1f - (1f - t) * (1f - t) * (1f - t)
                ty += (1f - r) * 36.dp.toPx()
                alpha *= r
                // 其他行等飞行行过半再浮现，避免和它交叉
                val f = flight?.value ?: 1f
                val k = ((f - .45f) * 2.4f - min(d, 5f) * .08f).coerceIn(0f, 1f)
                ty += (1f - k) * 40.dp.toPx()
                alpha *= k
                if (f < 1f && d < .5f) {
                    // 当前行由 LyricsHeroOverlay 代画；自身不位移，量到的落点才准确
                    translationY = 0f
                    this.alpha = 0f
                }
            }
            // 按下时的圆角高亮
            .drawBehind {
                val p = pressAnim.value.coerceIn(0f, 1f)
                if (p > .01f) drawRoundRect(Color.White.copy(alpha = .11f * p), cornerRadius = CornerRadius(18.dp.toPx()))
            }
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onLongClick = onLongClick,
                onClick = { if (synced) onClick() },
            )
            .padding(
                start = 10.dp + if (duet && line.alignEnd) DUET_INDENT else 0.dp,
                end = 10.dp + if (duet && !line.alignEnd) DUET_INDENT else 0.dp,
                top = if (lineStyle.fontSize.value < 22f) 6.dp else 9.dp,
                bottom = if (lineStyle.fontSize.value < 22f) 6.dp else 9.dp,
            )
            .onGloballyPositioned {
                if (flight != null && abs(index - focus.value) < .5f) {
                    LyricsHeroAnchor.target = it.positionInRoot()
                    LyricsHeroAnchor.width = it.size.width
                    LyricsHeroAnchor.text = line.originalText
                    LyricsHeroAnchor.style = lineStyle
                }
            }
    ) {
        if (wordSynced) {
            WordSyncedText(
                line = line,
                nextLineStartMs = nextLineStartMs,
                style = lineStyle,
                bright = bright,
                activeness = activeness,
                dimAlpha = dimAlpha,
                smoothPos = smoothPos,
                alignEnd = line.alignEnd,
            )
        } else {
            Text(
                line.originalText, style = lineStyle, color = bright,
                modifier = if (line.alignEnd) Modifier.fillMaxWidth() else Modifier,
                textAlign = if (line.alignEnd) TextAlign.End else null,
            )
        }
        if (showRoman && line.romanText.isNotBlank()) {
            Text(
                line.romanText,
                color = bright.copy(alpha = .48f),
                fontSize = lineStyle.fontSize * .55f,
                lineHeight = lineStyle.lineHeight * .6f,
                fontWeight = FontWeight.Medium,
                textAlign = if (line.alignEnd) TextAlign.End else null,
                modifier = Modifier.padding(top = 2.dp)
                    .then(if (line.alignEnd) Modifier.fillMaxWidth() else Modifier)
                    // 和译文一样：逐字行整体不随行变暗，音译自己跟着明暗走
                    .then(if (wordSynced) Modifier.graphicsLayer { alpha = mix(dimAlpha(), 1f, maxOf(activeness(), singing.value)) } else Modifier),
            )
        }
        if (line.translatedText.isNotBlank()) {
            val sweep = translationSweep.value.coerceIn(0f, 1f)
            val translationBright = bright.copy(alpha = .48f)
            val translationDim = bright.copy(alpha = .28f)
            val sweepEdge = .075f
            val translationBrush = when {
                sweep <= 0f -> Brush.horizontalGradient(listOf(translationDim, translationDim))
                sweep >= 1f -> Brush.horizontalGradient(listOf(translationBright, translationBright))
                else -> Brush.horizontalGradient(
                    colorStops = arrayOf(
                        0f to translationBright,
                        (sweep - sweepEdge).coerceAtLeast(0f) to translationBright,
                        (sweep + sweepEdge).coerceAtMost(1f) to translationDim,
                        1f to translationDim,
                    )
                )
            }
            AnimatedVisibility(
                visible = showTranslation,
                enter = fadeIn(tween(220, easing = FastOutSlowInEasing)) +
                    expandVertically(
                        expandFrom = Alignment.Top,
                        animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow),
                    ),
                exit = fadeOut(tween(160, easing = FastOutSlowInEasing)) +
                    shrinkVertically(
                        shrinkTowards = Alignment.Top,
                        animationSpec = spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMedium),
                    ),
            ) {
                Text(
                    text = line.translatedText,
                    color = Color.Unspecified,
                    style = TextStyle(
                        brush = translationBrush,
                        fontSize = lineStyle.fontSize * .65f,
                        lineHeight = lineStyle.lineHeight * .68f,
                        fontWeight = FontWeight.Medium,
                    ),
                    textAlign = if (line.alignEnd) TextAlign.End else null,
                    modifier = Modifier.padding(top = 4.dp).then(
                        if (line.alignEnd) Modifier.fillMaxWidth() else Modifier
                    ).then(
                        // 逐字行整体不随行变暗，译文要自己跟着明暗走
                        if (wordSynced) Modifier.graphicsLayer { alpha = mix(dimAlpha(), 1f, maxOf(activeness(), singing.value)) } else Modifier
                    )
                )
            }
        }
        if (gapStart >= 0L && nextLineStartMs != null) {
            InterludeDots(
                index = index,
                startMs = gapStart,
                endMs = nextLineStartMs - LYRIC_INTERLUDE_LEAD_OUT_MS,
                activeIndex = activeIndex,
                smoothPos = smoothPos,
                color = bright,
                alignEnd = duet && nextAlignEnd,
            )
        }
    }
}

/** 歌词来源对应的图标：按来源文字里的关键字挑。 */
private fun lyricsSourceIcon(source: String): ImageVector = when {
    source.contains("AMLL", ignoreCase = true) -> Icons.Rounded.AutoAwesome
    source.contains("网易云") -> Icons.Rounded.Cloud
    source.contains("LRCLIB", ignoreCase = true) -> Icons.Rounded.Public
    source.contains("内嵌") -> Icons.Rounded.AudioFile
    source.contains("本地") || source.contains("同名") -> Icons.Rounded.Folder
    else -> Icons.Rounded.MusicNote
}

/** 歌词页右下角的来源小胶囊：液态玻璃底 + 图标 + 来源名（如“AMLL TTML DB · 逐字”）。 */
@Composable
private fun LyricsSourceBadge(source: String, hazeState: HazeState) {
    Box(Modifier.padding(bottom = 2.dp).liquidGlassFrame(CircleShape, elevation = 6.dp)) {
        LiquidGlassBackdrop(hazeState, LyricsCapsuleHazeStyle)
        Row(
            Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(lyricsSourceIcon(source), null, tint = LyricTextColor.copy(alpha = .85f), modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(5.dp))
            Text(
                source, color = LyricTextColor.copy(alpha = .85f), fontSize = 10.sp,
                fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 220.dp)
            )
        }
    }
}

@Composable
private fun LyricsTransportControls(
    modifier: Modifier,
    hazeState: HazeState,
    positionMs: () -> Long,
    durationMs: Long,
    trackId: Long,
    isPlaying: Boolean,
    onSeek: (Long) -> Unit,
    onTogglePlayback: () -> Unit
) {
    // 与主界面进度条共用同一套“乐观跳转”状态：松手后先停在目标位置，等播放时钟追上再恢复，避免回弹/闪跳
    val seek = rememberSeekState(trackId = trackId, positionMs = positionMs, durationMs = durationMs)
    val position = positionMs()
    val progress = if (durationMs > 0L) (position.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val shownProgress = seek.displayProgress(progress)
    val latestOnToggle by rememberUpdatedState(onTogglePlayback)
    val haptic = LocalHapticFeedback.current
    Box(
        modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp)
            .liquidGlassFrame(RoundedCornerShape(30.dp))
    ) {
        LiquidGlassBackdrop(hazeState, LyricsCapsuleHazeStyle, cornerRadius = 30.dp)
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Slider(
                value = shownProgress,
                onValueChange = { seek.onValueChange(it) },
                onValueChangeFinished = { seek.finish(durationMs, onSeek) },
                enabled = durationMs > 0L,
                modifier = Modifier.fillMaxWidth().height(26.dp),
                colors = SliderDefaults.colors(
                    thumbColor = TextMain,
                    activeTrackColor = TextMain,
                    inactiveTrackColor = TextMain.copy(alpha = .16f),
                    disabledThumbColor = TextMain.copy(alpha = .3f),
                    disabledActiveTrackColor = TextMain.copy(alpha = .3f),
                    disabledInactiveTrackColor = TextMain.copy(alpha = .12f),
                )
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(lyricTime(seek.displayedPosition(durationMs, position)), color = Muted, fontSize = 10.sp,
                    modifier = Modifier.width(44.dp))
                Spacer(Modifier.weight(1f))
                // 独立的点击区域：用 rememberUpdatedState 取最新回调，进度 5Hz 重组时不会丢掉正在进行的按压
                val playInteraction = remember { MutableInteractionSource() }
                val playPressed by playInteraction.collectIsPressedAsState()
                val playScale by animateFloatAsState(
                    targetValue = if (playPressed) .88f else 1f,
                    animationSpec = spring(dampingRatio = .52f, stiffness = Spring.StiffnessMedium),
                    label = "lyrics-play-press",
                )
                Box(
                    Modifier.size(52.dp)
                        .graphicsLayer { scaleX = playScale; scaleY = playScale }
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = playInteraction,
                            indication = null,
                            role = androidx.compose.ui.semantics.Role.Button,
                            onClickLabel = if (isPlaying) "暂停" else "播放",
                        ) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            AppLog.i("歌词页", "点击播放键 isPlaying=$isPlaying")
                            latestOnToggle()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    AnimatedContent(
                        targetState = isPlaying,
                        transitionSpec = {
                            (fadeIn(tween(130)) + scaleIn(initialScale = .78f)) togetherWith
                                (fadeOut(tween(90)) + scaleOut(targetScale = .78f))
                        },
                        label = "lyrics-play-pause-icon",
                    ) { playing ->
                        Icon(
                            imageVector = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (playing) "暂停" else "播放",
                            tint = TextMain,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                Text(lyricTime(durationMs), color = Muted, fontSize = 10.sp,
                    modifier = Modifier.width(44.dp), textAlign = TextAlign.End)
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

/**
 * 歌词页是全屏覆盖层。Compose 里没有任何指针处理器的区域（顶栏空白、标题、状态栏、歌词之间的空隙）
 * 会把触摸“漏”给下层的兄弟节点，点到后面首页的列表 / 顶栏按钮 / 底部胶囊。
 * 这里挂一个只“占位”不消费的指针处理器：整页都算命中，下层不再收到事件，
 * 而子控件（按钮、歌词行、滑块、列表滚动）照常先处理自己的手势。
 */
private fun Modifier.blockTouchesBehind(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope { while (true) awaitPointerEvent() }
}

private fun lyricTime(ms: Long): String {
    val s = ms.coerceAtLeast(0L) / 1000L
    return "%d:%02d".format(s / 60, s % 60)
}
