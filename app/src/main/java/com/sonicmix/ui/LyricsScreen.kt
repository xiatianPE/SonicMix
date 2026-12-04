package com.sonicmix.ui

import android.graphics.RenderEffect as PlatformRenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.animation.core.Animatable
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.library.LyricsResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.abs

private val LyricTextColor: Color @Composable get() = TextMain

/** 当前行在可视区域内的“焦点”位置（0 = 顶，1 = 底）。 */
private const val FOCUS_ANCHOR = 0.36f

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
    showTranslation: Boolean,
    flowMotion: Boolean = true,
    onToggleTranslation: () -> Unit,
    onBack: () -> Unit,
    onReload: () -> Unit,
    onSeek: (Long) -> Unit,
    onTogglePlayback: () -> Unit,
) {
    val listState = rememberLazyListState()
    val lines = result.lines
    val synced = result.synced
    var userBrowsing by remember(result) { mutableStateOf(false) }
    val focus = remember(result) { Animatable(0f) }
    // 仅由用户手势触发；程序自动跟随歌词时不关闭模糊。
    var userScrollInProgress by remember(listState) { mutableStateOf(false) }

    LaunchedEffect(userScrollInProgress, listState.isScrollInProgress) {
        if (userScrollInProgress && !listState.isScrollInProgress) {
            // 手指松开后等待惯性滚动完全结束，再延迟恢复模糊。
            delay(1_200L)
            userScrollInProgress = false
        }
    }
    val lightLyricBlur = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PlatformRenderEffect.createBlurEffect(2.5f, 2.5f, Shader.TileMode.CLAMP).asComposeRenderEffect() else null
    }
    val mediumLyricBlur = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PlatformRenderEffect.createBlurEffect(5f, 5f, Shader.TileMode.CLAMP).asComposeRenderEffect() else null
    }

    // 用户手指拖动歌词 → 暂停自动跟随；停手 3.5 秒后自动回到当前行
    LaunchedEffect(listState, result) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    userBrowsing = true
                    userScrollInProgress = true
                }
                // Stop/Cancel 不立即恢复：等待 listState 的惯性滚动结束。
                else -> Unit
            }
        }
    }
    LaunchedEffect(listState, result) {
        snapshotFlow { listState.isScrollInProgress }.collectLatest { scrolling ->
            if (!scrolling && userBrowsing) {
                delay(3_500)
                userBrowsing = false
            }
        }
    }
    // 焦点动画：整个列表共用一个连续的“当前行下标”
    LaunchedEffect(result) {
        snapshotFlow { activeIndex.value }.collect { index ->
            if (index < 0) return@collect
            if (abs(index - focus.value) > 2.5f) focus.snapTo(index.toFloat())
            else focus.animateTo(index.toFloat(), tween(420, easing = FastOutSlowInEasing))
        }
    }
    // 自动滚动：把当前行放到焦点位置
    LaunchedEffect(result) {
        snapshotFlow { activeIndex.value to userBrowsing }.collectLatest { (index, browsing) ->
            if (index >= 0 && !browsing && lines.isNotEmpty()) listState.centerOn(index)
        }
    }

    Box(Modifier.fillMaxSize()) {
        LyricsFlowBackground(primary, secondary, tertiary, flowMotion)
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    listOf(
                        Ink.copy(alpha = .03f),
                        Ink.copy(alpha = .22f),
                        Ink.copy(alpha = .66f)
                    )
                )
            )
        )
        Column(
            Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = 20.dp)
        ) {
            Row(Modifier.fillMaxWidth().height(54.dp), verticalAlignment = Alignment.CenterVertically) {
                GlassIconButton(Icons.Rounded.ArrowBack, "返回播放页", onBack, size = 40.dp)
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
                    GlassIconButton(
                        Icons.Rounded.Translate,
                        if (showTranslation) "隐藏译文" else "显示译文",
                        onToggleTranslation,
                        size = 40.dp,
                        tint = LyricTextColor.copy(alpha = if (showTranslation) 1f else .45f),
                    )
                    Spacer(Modifier.width(8.dp))
                }
                GlassIconButton(Icons.Rounded.Refresh, "刷新歌词", onReload, size = 40.dp, enabled = !loading)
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
                if (userBrowsing && synced) {
                    TextButton(
                        onClick = { userBrowsing = false },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Icon(Icons.Rounded.MyLocation, null, tint = TextMain.copy(alpha = .8f), modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("回到当前", color = TextMain.copy(alpha = .82f), fontSize = 10.sp)
                    }
                }
            }

            when {
                loading -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = DeckA)
                }
                lines.isEmpty() -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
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
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(top = 96.dp, bottom = 240.dp, start = 2.dp, end = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    itemsIndexed(lines, key = { index, _ -> index }) { index, line ->
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(enabled = synced) {
                                    onSeek(line.timeMs)
                                    userBrowsing = false
                                }
                                .graphicsLayer {
                                    if (synced) {
                                        val distance = abs(index - focus.value)
                                        val near = (1f - distance).coerceIn(0f, 1f)
                                        val far = (distance / 4f).coerceIn(0f, 1f)
                                        alpha = if (listState.isScrollInProgress) 1f else .62f - .30f * far + .38f * near
                                        val scale = if (listState.isScrollInProgress) 1f else .90f + .10f * near
                                        scaleX = scale
                                        scaleY = scale
                                        renderEffect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !userScrollInProgress && distance > 0.5f) {
                                            if (distance < 1.5f) lightLyricBlur else mediumLyricBlur
                                        } else null
                                    } else {
                                        alpha = if (listState.isScrollInProgress) 1f else .92f
                                        renderEffect = null
                                    }
                                    transformOrigin = TransformOrigin(0f, .5f)
                                }
                                .padding(vertical = 5.dp, horizontal = 4.dp)
                        ) {
                            Text(
                                text = line.originalText,
                                color = TextMain,
                                fontSize = 25.sp,
                                lineHeight = 33.sp,
                                fontWeight = FontWeight.Bold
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
                        }
                    }
                }
            }

            LyricsTransportControls(
                positionMs = positionMs,
                durationMs = durationMs,
                isPlaying = isPlaying,
                onSeek = onSeek,
                onTogglePlayback = onTogglePlayback
            )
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
    if (smooth) animateScrollBy(delta, tween(480, easing = FastOutSlowInEasing))
    else scrollBy(delta)
}

@Composable
private fun LyricsTransportControls(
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
        Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp)
            .glass(RoundedCornerShape(26.dp), elevation = 16.dp)
    ) {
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
private fun LyricsFlowBackground(primary: Color, secondary: Color, tertiary: Color, animate: Boolean) {
    val a = rememberUpdatedState(primary)
    val b = rememberUpdatedState(secondary)
    val c = rememberUpdatedState(tertiary)
    Box(Modifier.fillMaxSize().ambientBackground(a, b, c, animate = animate, strength = 1.25f))
}

private fun lyricTime(ms: Long): String {
    val s = ms.coerceAtLeast(0L) / 1000L
    return "%d:%02d".format(s / 60, s % 60)
}
