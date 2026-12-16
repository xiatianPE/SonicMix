package com.sonicmix.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.PlaybackMode
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.sin

/** 播放模式的短名称：切换提示和播放队列底部的胶囊都用它。 */
internal fun PlaybackMode.shortLabel(): String = when (this) {
    PlaybackMode.SEQUENTIAL -> "顺序播放"
    PlaybackMode.REPEAT_ONE -> "单曲循环"
    PlaybackMode.SHUFFLE -> "随机播放"
    PlaybackMode.SMART_DJ -> "智能 DJ"
}

/** 顺序 → 单曲 → 随机 → 智能 DJ → 顺序。 */
internal fun nextPlaybackMode(mode: PlaybackMode): PlaybackMode = when (mode) {
    PlaybackMode.SEQUENTIAL -> PlaybackMode.REPEAT_ONE
    PlaybackMode.REPEAT_ONE -> PlaybackMode.SHUFFLE
    PlaybackMode.SHUFFLE -> PlaybackMode.SMART_DJ
    PlaybackMode.SMART_DJ -> PlaybackMode.SEQUENTIAL
}

/**
 * 网易云风格的底部控制行：
 * 播放模式（左）· 上一首 · 播放键（中）· 下一首 · 播放队列（右）。
 * 全部是纯图标，没有环、没有底。切换播放模式时，在控制行上方弹出一条短提示。
 */
@Composable
internal fun NetEaseTransportRow(
    isPlaying: Boolean,
    playbackMode: PlaybackMode,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onTogglePlayback: () -> Unit,
    onPlaybackModeChange: (PlaybackMode) -> Unit,
    onOpenQueue: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current

    // 连点时以“上一次请求的模式”为准，避免状态回传前重复算出同一个下一模式
    var requestedMode by remember { mutableStateOf(playbackMode) }
    LaunchedEffect(playbackMode) { requestedMode = playbackMode }

    var hintText by remember { mutableStateOf("") }
    var hintVisible by remember { mutableStateOf(false) }
    var hintToken by remember { mutableIntStateOf(0) }
    LaunchedEffect(hintToken) {
        if (hintToken > 0) {
            delay(1700)
            hintVisible = false
        }
    }

    Box(modifier.fillMaxWidth().height(68.dp)) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 播放模式
            SpringPressActionButton(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    val next = nextPlaybackMode(requestedMode)
                    requestedMode = next
                    onPlaybackModeChange(next)
                    hintText = next.shortLabel()
                    hintVisible = true
                    hintToken++
                },
                modifier = Modifier.size(44.dp),
            ) {
                AnimatedContent(
                    targetState = playbackMode,
                    transitionSpec = {
                        (fadeIn(tween(340, delayMillis = 60)) + scaleIn(initialScale = 0.7f, animationSpec = tween(420, easing = FastOutSlowInEasing))) togetherWith
                            (fadeOut(tween(220)) + scaleOut(targetScale = 0.7f, animationSpec = tween(280, easing = FastOutSlowInEasing)))
                    },
                    label = "netease-mode-icon",
                ) { mode ->
                    Icon(
                        imageVector = when (mode) {
                            PlaybackMode.SEQUENTIAL -> Icons.Rounded.Repeat
                            PlaybackMode.REPEAT_ONE -> Icons.Rounded.RepeatOne
                            PlaybackMode.SHUFFLE -> Icons.Rounded.Shuffle
                            PlaybackMode.SMART_DJ -> Icons.Rounded.GraphicEq
                        },
                        contentDescription = "${mode.shortLabel()}，点击切换",
                        tint = TextMain.copy(alpha = .82f),
                        modifier = Modifier.size(24.dp),
                    )
                }
            }

            // 上一首
            SpringPressActionButton(onClick = onPrevious, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Rounded.SkipPrevious, "上一首", tint = TextMain, modifier = Modifier.size(32.dp))
            }

            // 播放 / 暂停：纯图标，无环无底
            val playInteraction = remember { MutableInteractionSource() }
            val playPressed by playInteraction.collectIsPressedAsState()
            val playScale by animateFloatAsState(
                targetValue = if (playPressed) 0.91f else 1f,
                animationSpec = spring(dampingRatio = 0.52f, stiffness = Spring.StiffnessMedium),
                label = "netease-play-press",
            )
            Box(
                Modifier
                    .graphicsLayer { scaleX = playScale; scaleY = playScale }
                    .size(64.dp)
                    .clickable(interactionSource = playInteraction, indication = null) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onTogglePlayback()
                    },
                contentAlignment = Alignment.Center,
            ) {
                AnimatedContent(isPlaying, label = "netease-play-pause") { playing ->
                    Icon(
                        if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = if (playing) "暂停" else "播放",
                        tint = TextMain,
                        modifier = Modifier.size(46.dp),
                    )
                }
            }

            // 下一首
            SpringPressActionButton(onClick = onNext, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Rounded.SkipNext, "下一首", tint = TextMain, modifier = Modifier.size(32.dp))
            }

            // 播放队列
            SpringPressActionButton(onClick = onOpenQueue, modifier = Modifier.size(44.dp)) {
                Icon(Icons.Rounded.PlaylistPlay, "播放队列", tint = TextMain.copy(alpha = .82f), modifier = Modifier.size(26.dp))
            }
        }

        // 模式切换短提示：控制行上方居中，1.3 秒后淡出
        AnimatedVisibility(
            visible = hintVisible,
            modifier = Modifier.align(Alignment.TopCenter).offset(y = (-30).dp),
            enter = fadeIn(tween(300)) + scaleIn(initialScale = 0.88f, animationSpec = tween(360, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(480)),
        ) {
            Text(
                hintText,
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .background(Color.Black.copy(alpha = .62f), RoundedCornerShape(50))
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            )
        }
    }
}

/**
 * 位深 / 采样率徽标：玻璃胶囊 + 高光描边，放在进度条下方时间行的正中间。
 *
 * 高光参考 Apple Music：
 *  - 切歌 / 音频信息变化时，一道斜向镜面高光从左扫到右，同时描边会“亮一下”；
 *  - 过渡（混音）期间高光循环扫过，提示正在过渡。
 *
 * @param text     例如 “24-bit · 96.0 kHz”
 * @param isMixing 为 true 时文字换成“过渡中”，高光循环
 * @param trackKey 当前曲目 id，变化时重新扫一次高光
 */
@Composable
internal fun AudioFormatBadge(
    text: String,
    isMixing: Boolean,
    trackKey: Long,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(50)
    val liquid = LocalLiquidGlass.current
    val label = if (isMixing) "过渡中" else text

    // 0 → 1：高光从左扫到右；1 表示静止（不绘制）
    val sweep = remember { Animatable(1f) }
    LaunchedEffect(trackKey, label, isMixing) {
        do {
            sweep.snapTo(0f)
            sweep.animateTo(1f, tween(if (isMixing) 2400 else 1800, easing = FastOutSlowInEasing))
            if (isMixing) delay(600)
        } while (isMixing)
    }

    val rim = Brush.linearGradient(
        listOf(
            Color.White.copy(alpha = 0.62f),
            Color.White.copy(alpha = 0.10f),
            Color.White.copy(alpha = 0.30f),
        )
    )
    Box(
        modifier
            .shadow(6.dp, shape, clip = false, ambientColor = GlassShadow, spotColor = GlassShadow)
            .clip(shape)
            .drawWithContent {
                drawContent()
                val p = sweep.value
                if (p < 1f) {
                    val w = size.width
                    val h = size.height
                    val band = w * 0.5f
                    val cx = -band + (w + band * 2f) * p
                    // 一次扫过的亮度包络：两头淡、中间最亮
                    val env = sin(PI * p).toFloat().coerceIn(0f, 1f)
                    fun glint(peak: Float) = Brush.linearGradient(
                        colorStops = arrayOf(
                            0f to Color.Transparent,
                            0.5f to Color.White.copy(alpha = peak * env),
                            1f to Color.Transparent,
                        ),
                        start = Offset(cx - band / 2f, 0f),
                        end = Offset(cx + band / 2f, h * 0.7f),
                    )
                    // 内部的柔和高光
                    drawRect(glint(0.42f))
                    // 描边上更亮的一道，像光掠过玻璃边缘
                    val stroke = 1.4.dp.toPx()
                    drawRoundRect(
                        brush = glint(1f),
                        topLeft = Offset(stroke / 2f, stroke / 2f),
                        size = androidx.compose.ui.geometry.Size(w - stroke, h - stroke),
                        cornerRadius = CornerRadius(h / 2f),
                        style = Stroke(width = stroke),
                    )
                }
            }
            .border(1.dp, rim, shape),
        contentAlignment = Alignment.Center,
    ) {
        if (liquid != null) {
            LiquidGlassBackdrop(liquid.state, liquid.style, refraction = 9.dp)
        }
        // 玻璃底色：亮部叠一点主题文字色，浅色主题下也能看出胶囊
        Box(
            Modifier.matchParentSize().background(
                Brush.verticalGradient(listOf(Color.White.copy(alpha = .20f), TextMain.copy(alpha = .05f))),
                shape,
            )
        )
        AnimatedContent(
            targetState = label,
            transitionSpec = { fadeIn(tween(420, delayMillis = 80)) togetherWith fadeOut(tween(260)) },
            label = "audio-format-label",
        ) { shown ->
            Text(
                shown,
                color = TextMain.copy(alpha = .82f),
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 11.dp, vertical = 3.dp),
            )
        }
    }
}
