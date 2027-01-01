package com.sonicmix.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.ui.draw.drawBehind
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
    compact: Boolean = false,
    dense: Boolean = false,
) {
    // 简化时两侧按钮只淡出、仍占位，中间三个按钮的位置保持不动
    val sideAlpha by animateFloatAsState(if (compact) 0f else 1f, tween(260), label = "side-buttons")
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

    Box(modifier.fillMaxWidth().height(if (dense) 50.dp else 68.dp)) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = if (dense) 0.dp else 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 播放模式
            SpringPressActionButton(
                onClick = onClick@{
                    if (compact) return@onClick
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    val next = nextPlaybackMode(requestedMode)
                    requestedMode = next
                    onPlaybackModeChange(next)
                    hintText = next.shortLabel()
                    hintVisible = true
                    hintToken++
                },
                modifier = Modifier.size(if (dense) 40.dp else 44.dp).graphicsLayer { alpha = sideAlpha },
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
            SpringPressActionButton(onClick = onPrevious, modifier = Modifier.size(if (dense) 44.dp else 48.dp)) {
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
                    .size(if (dense) 50.dp else 64.dp)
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
                        modifier = Modifier.size(if (dense) 40.dp else 46.dp),
                    )
                }
            }

            // 下一首
            SpringPressActionButton(onClick = onNext, modifier = Modifier.size(if (dense) 44.dp else 48.dp)) {
                Icon(Icons.Rounded.SkipNext, "下一首", tint = TextMain, modifier = Modifier.size(32.dp))
            }

            // 播放队列
            SpringPressActionButton(
                onClick = { if (!compact) onOpenQueue() },
                modifier = Modifier.size(if (dense) 40.dp else 44.dp).graphicsLayer { alpha = sideAlpha },
            ) {
                Icon(Icons.Rounded.PlaylistPlay, "播放队列", tint = TextMain.copy(alpha = .82f), modifier = Modifier.size(26.dp))
            }
        }

        // 模式切换短提示：控制行上方居中，1.3 秒后淡出
        if (!compact) AnimatedVisibility(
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
 * 过渡（混音）辉光强度 0..1：进入过渡时淡入并缓慢呼吸，结束后淡出。
 * 位深/采样率徽标和进度条共用，两者的呼吸节奏一致。
 */
@Composable
internal fun rememberMixGlow(isMixing: Boolean): Float {
    val fade = animateFloatAsState(if (isMixing) 1f else 0f, tween(450), label = "mix-glow-fade").value
    var pulse = 1f
    if (fade > 0.001f) {
        val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "mix-glow")
        pulse = transition.animateFloat(
            initialValue = 0.55f,
            targetValue = 1f,
            animationSpec = androidx.compose.animation.core.infiniteRepeatable(
                tween(1100, easing = FastOutSlowInEasing),
                androidx.compose.animation.core.RepeatMode.Reverse,
            ),
            label = "mix-glow-pulse",
        ).value
    }
    return fade * pulse
}

/**
 * 位深 / 采样率徽标：带圆角的矩形边框，平时是一圈静止的细边，没有高光。
 * 过渡（混音）期间边框染上辉光色，并向外散发缓慢呼吸的光晕。
 *
 * @param text     例如 “24-bit · 96.0 kHz”
 * @param isMixing 为 true 时文字换成“过渡中”，并散发辉光
 * @param glowColor 辉光颜色（通常取封面主色）
 */
@Composable
internal fun AudioFormatBadge(
    text: String,
    isMixing: Boolean,
    trackKey: Long,
    modifier: Modifier = Modifier,
    glowColor: Color = Color.White,
) {
    val shape = RoundedCornerShape(8.dp)
    val label = if (isMixing) "过渡中" else text
    val glow = rememberMixGlow(isMixing)
    val borderColor = androidx.compose.ui.graphics.lerp(
        TextMain.copy(alpha = .24f), glowColor.copy(alpha = .95f), glow.coerceIn(0f, 1f),
    )
    Box(
        modifier
            .drawBehind {
                if (glow > 0.01f) {
                    val r = 8.dp.toPx()
                    // 由内向外逐层放大、逐层变淡，叠出柔和的光晕
                    for (k in 0..6) {
                        val e = k * 3.dp.toPx()
                        drawRoundRect(
                            color = glowColor.copy(alpha = (0.11f * glow * (1f - k / 7f)).coerceIn(0f, 1f)),
                            topLeft = Offset(-e, -e),
                            size = androidx.compose.ui.geometry.Size(size.width + e * 2f, size.height + e * 2f),
                            cornerRadius = CornerRadius(r + e),
                        )
                    }
                }
            }
            .clip(shape)
            .background(TextMain.copy(alpha = .06f), shape)
            .border(1.dp, borderColor, shape),
        contentAlignment = Alignment.Center,
    ) {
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
