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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NowPlayingSeekBar(
    positionMs: () -> Long,
    durationMs: Long,
    trackId: Long,
    onSeek: (Long) -> Unit,
    centerContent: (@Composable () -> Unit)? = null,
    isMixing: Boolean = false,
    glowColor: Color = Color.White,
    dense: Boolean = false,
) {
    val mixGlow = rememberMixGlow(isMixing)
    var isDragging by remember(trackId) { mutableStateOf(false) }
    var dragProgress by remember(trackId) { mutableFloatStateOf(0f) }
    var pendingSeekTarget by remember(trackId) { mutableStateOf<Float?>(null) }
    val playerPosition = positionMs()
    val playerProgress = if (durationMs > 0L) {
        (playerPosition.toFloat() / durationMs).coerceIn(0f, 1f)
    } else 0f
    val displayProgress = when {
        isDragging -> dragProgress
        pendingSeekTarget != null -> pendingSeekTarget!!
        else -> playerProgress
    }
    val seekInteraction = remember(trackId) { MutableInteractionSource() }
    val pressed by seekInteraction.collectIsPressedAsState()
    val dragged by seekInteraction.collectIsDraggedAsState()
    val showThumb = pressed || dragged
    val thumbAlpha by animateFloatAsState(
        targetValue = if (showThumb) 1f else 0f,
        animationSpec = tween(if (showThumb) 90 else 110),
        label = "seek-thumb-alpha",
    )
    val thumbWidth by animateDpAsState(
        targetValue = if (showThumb) 3.dp else 0.dp,
        animationSpec = tween(if (showThumb) 90 else 110),
        label = "seek-thumb-width",
    )
    val haptic = LocalHapticFeedback.current
    var seekHapticStarted by remember(trackId) { mutableStateOf(false) }
    val latestPlayerProgress by rememberUpdatedState(playerProgress)

    // Keep the optimistic target until the playback clock catches up, or for at most 500 ms.
    LaunchedEffect(pendingSeekTarget) {
        val target = pendingSeekTarget ?: return@LaunchedEffect
        if (kotlin.math.abs(latestPlayerProgress - target) < 0.01f) {
            pendingSeekTarget = null
            return@LaunchedEffect
        }
        kotlinx.coroutines.delay(500L)
        if (kotlin.math.abs(latestPlayerProgress - target) >= 0.01f) {
            pendingSeekTarget = null
        } else {
            pendingSeekTarget = null
        }
    }

    Slider(
        modifier = (if (dense) Modifier.height(30.dp) else Modifier).drawBehind {
            // 过渡期间沿已播放的进度段散发辉光（由内向外逐层变淡）
            if (mixGlow > 0.01f) {
                val cy = size.height / 2f
                val th = 3.5.dp.toPx()
                val x1 = (size.width * displayProgress).coerceAtLeast(th)
                for (k in 0..6) {
                    val e = k * 2.2.dp.toPx()
                    drawRoundRect(
                        color = glowColor.copy(alpha = (0.16f * mixGlow * (1f - k / 7f)).coerceIn(0f, 1f)),
                        topLeft = Offset(-e, cy - th / 2f - e),
                        size = Size(x1 + e * 2f, th + e * 2f),
                        cornerRadius = CornerRadius(th / 2f + e),
                    )
                }
            }
        },
        value = displayProgress,
        interactionSource = seekInteraction,
        onValueChange = { value ->
            if (!isDragging) {
                pendingSeekTarget = null
                isDragging = true
            }
            if (!seekHapticStarted) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                seekHapticStarted = true
            }
            dragProgress = value
        },
        onValueChangeFinished = {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            seekHapticStarted = false
            val target = dragProgress.coerceIn(0f, 1f)
            pendingSeekTarget = target
            onSeek((target * durationMs).toLong().coerceIn(0L, durationMs.coerceAtLeast(0L)))
            isDragging = false
        },
        colors = SliderDefaults.colors(
            activeTrackColor = TextMain,
            inactiveTrackColor = TextMain.copy(alpha = 0.16f),
        ),
        thumb = {
            Box(
                Modifier.width(thumbWidth)
                    .height(18.dp)
                    .graphicsLayer { alpha = thumbAlpha }
                    .background(TextMain, RoundedCornerShape(50)),
            )
        },
        track = { sliderState ->
            SliderDefaults.Track(
                sliderState = sliderState,
                modifier = Modifier.height(3.5.dp),
                drawStopIndicator = null,
                thumbTrackGapSize = 0.dp,
            )
        },
    )
    // 时间行整体上提，贴近进度条（Slider 自带 48dp 触控高度，轨道上下有留白）。
    // 中间放徽标：左右时间各占 weight(1f)，保证徽标严格居中。
    val pullUp = if (dense) 5.dp else 9.dp
    Row(
        Modifier.fillMaxWidth().layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            val shift = pullUp.roundToPx()
            layout(placeable.width, (placeable.height - shift).coerceAtLeast(0)) { placeable.place(0, -shift) }
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val shownPosition = if (isDragging) (dragProgress * durationMs).toLong() else (displayProgress * durationMs).toLong()
        Text(time(shownPosition), color = Muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
        centerContent?.invoke()
        Text(
            time(durationMs), color = Muted, fontSize = 11.sp,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}
