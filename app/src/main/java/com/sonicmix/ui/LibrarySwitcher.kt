package com.sonicmix.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** 标题下方的「曲库 ▾ / 资料库 ▾」；点击时回报自己左下角的位置，胶囊就从这里弹出。 */
@Composable
internal fun LibrarySwitchLabel(text: String, onClick: (Offset) -> Unit, modifier: Modifier = Modifier) {
    var anchor by remember { mutableStateOf(Offset.Zero) }
    Row(
        modifier
            .onGloballyPositioned { anchor = it.positionInRoot() + Offset(0f, it.size.height.toFloat()) }
            .clip(RoundedCornerShape(50))
            .clickable { onClick(anchor) }
            .padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = Muted, fontSize = 12.sp)
        Icon(Icons.Rounded.ExpandMore, "切换页面", tint = Muted, modifier = Modifier.size(16.dp))
    }
}

/**
 * 曲库 / 资料库切换弹窗。
 *
 * 指示器直接复用 LiquidGlassBackdrop 的 Haze + AGSL 管线；拖动状态只在 graphicsLayer
 * 中读取，拖动过程中不会因为每个像素的位置变化而重组整个弹窗。
 */
@Composable
internal fun LibrarySwitchCapsule(
    anchor: Offset,
    hazeState: HazeState,
    showBrowser: Boolean,
    onSelect: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val shape = RoundedCornerShape(50)
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val capsuleWidth = 176.dp
    val capsuleHeight = 48.dp
    val indicatorWidth = 81.9.dp // 比胶囊内的基础指示区域大约 5%，只放大透镜本身
    val indicatorHeight = 42.dp
    val tabWidthPx = with(density) { 84.dp.toPx() }
    val indicatorInsetPx = with(density) { 3.dp.toPx() }

    val initialIndex = if (showBrowser) 1 else 0
    val indicatorX = remember { Animatable(indicatorInsetPx + initialIndex * tabWidthPx) }
    val pressScale = remember { Animatable(1f) }
    val stretchX = remember { Animatable(1f) }
    val stretchY = remember { Animatable(1f) }
    var visualIndex by remember { mutableIntStateOf(initialIndex) }
    var dragging by remember { mutableStateOf(false) }
    val latestOnSelect by rememberUpdatedState(onSelect)

    LaunchedEffect(showBrowser) {
        visualIndex = if (showBrowser) 1 else 0
        if (!dragging) {
            indicatorX.animateTo(
                indicatorInsetPx + visualIndex * tabWidthPx,
                spring(dampingRatio = 0.72f, stiffness = 420f),
            )
        }
    }

    // 点击弹窗外部收起
    Box(
        Modifier.fillMaxSize()
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragEnd = onDismiss,
                    onDragCancel = onDismiss,
                ) { change, _ -> change.consume() }
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            )
    )

    Box(
        Modifier
            .offset { IntOffset(anchor.x.roundToInt(), anchor.y.roundToInt() + 4.dp.roundToPx()) }
            .width(capsuleWidth)
            .height(capsuleHeight)
            .liquidGlassFrame(shape, elevation = 10.dp)
            .clipToBounds()
            .onSizeChanged { /* 固定胶囊尺寸，避免测量状态参与拖动动画 */ }
    ) {
        // 胶囊本体：保留透明玻璃，不使用灰色占位底。
        LiquidGlassBackdrop(
            hazeState = hazeState,
            hazeStyle = SonicLiquidGlassHazeStyle,
            animated = false,
            reflect = 0.82f,
            distortion = 1.05f,
            fadeIn = false,
            legibilityTint = true,
        )

        // 水滴透镜：与胶囊使用同一 Haze / AGSL 着色器，位置与形变独立动画。
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .padding(start = 0.dp)
                .width(indicatorWidth)
                .height(indicatorHeight)
                .graphicsLayer {
                    translationX = indicatorX.value - with(density) { 1.95.dp.toPx() }
                    scaleX = pressScale.value * stretchX.value
                    scaleY = pressScale.value * stretchY.value
                    transformOrigin = androidx.compose.ui.graphics.TransformOrigin.Center
                }
                .clip(shape)

        ) {
            LiquidGlassBackdrop(
                hazeState = hazeState,
                hazeStyle = SonicLiquidGlassHazeStyle,
                refraction = 12.dp,
                animated = false,
                reflect = 1f,
                distortion = 1.12f,
                fadeIn = false,
                legibilityTint = false,
            )
        }

        // 被水滴吸附的选中标签：与透镜共用位置、按压和拖动形变，
        // 通过轻微放大与纵向压缩模拟凸透镜对文字的吸附折射。
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .width(indicatorWidth)
                .height(indicatorHeight)
                .graphicsLayer {
                    translationX = indicatorX.value - with(density) { 1.95.dp.toPx() }
                    scaleX = pressScale.value * stretchX.value
                    scaleY = pressScale.value * stretchY.value
                    transformOrigin = androidx.compose.ui.graphics.TransformOrigin.Center
                }
                .clip(shape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (visualIndex == 1) "资料库" else "曲库",
                color = DeckA,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.graphicsLayer {
                    // 文字中心略微聚拢，边缘随水滴横向拉伸，形成透镜吸附感。
                    scaleX = 1.10f * stretchX.value
                    scaleY = 0.92f * stretchY.value
                    rotationY = if (dragging) {
                        (stretchX.value - 1f) * 42f
                    } else 0f
                    cameraDistance = 24f * density.density
                },
            )
        }

        Row(
            Modifier.fillMaxSize().padding(horizontal = 4.dp)
                .pointerInput(tabWidthPx, indicatorInsetPx) {
                    val tracker = VelocityTracker()
                    detectDragGestures(
                        onDragStart = {
                            dragging = true
                            tracker.resetTracking()
                            scope.launch {
                                pressScale.animateTo(
                                    1.20f,
                                    spring(dampingRatio = 0.62f, stiffness = 500f),
                                )
                            }
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            tracker.addPosition(change.uptimeMillis, change.position)
                            val maxX = indicatorInsetPx + tabWidthPx
                            val nextX = (indicatorX.value + dragAmount.x)
                                .coerceIn(indicatorInsetPx, maxX)
                            scope.launch { indicatorX.snapTo(nextX) }

                            val centerX = nextX + with(density) { indicatorWidth.toPx() } / 2f
                            val nextIndex = ((centerX - indicatorInsetPx) / tabWidthPx)
                                .roundToInt().coerceIn(0, 1)
                            if (nextIndex != visualIndex) {
                                visualIndex = nextIndex
                            }

                            val speed = abs(tracker.calculateVelocity().x)
                            val amount = (speed / 9000f).coerceIn(0f, 0.12f)
                            scope.launch {
                                stretchX.snapTo(1f + amount)
                                stretchY.snapTo(1f - amount * 1.55f)
                            }
                        },
                        onDragEnd = {
                            dragging = false
                            val settledIndex = visualIndex
                            latestOnSelect(settledIndex == 1)
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            scope.launch {
                                indicatorX.animateTo(
                                    indicatorInsetPx + settledIndex * tabWidthPx,
                                    spring(dampingRatio = 0.72f, stiffness = 420f),
                                )
                            }
                            scope.launch {
                                pressScale.animateTo(1f, spring(dampingRatio = 0.62f, stiffness = 500f))
                            }
                            scope.launch {
                                stretchX.animateTo(1f, spring(dampingRatio = 0.72f, stiffness = 380f))
                                stretchY.animateTo(1f, spring(dampingRatio = 0.72f, stiffness = 380f))
                            }
                        },
                        onDragCancel = {
                            dragging = false
                            visualIndex = if (showBrowser) 1 else 0
                            scope.launch {
                                indicatorX.animateTo(
                                    indicatorInsetPx + visualIndex * tabWidthPx,
                                    spring(dampingRatio = 0.72f, stiffness = 420f),
                                )
                            }
                            scope.launch {
                                pressScale.animateTo(1f, spring(dampingRatio = 0.62f, stiffness = 500f))
                                stretchX.animateTo(1f, spring(dampingRatio = 0.72f, stiffness = 380f))
                                stretchY.animateTo(1f, spring(dampingRatio = 0.72f, stiffness = 380f))
                            }
                        },
                    )
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf(false to "曲库", true to "资料库").forEachIndexed { index, (browser, label) ->
                Box(
                    Modifier.weight(1f).fillMaxHeight().clip(shape).clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        visualIndex = index
                        latestOnSelect(browser)
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        // 当前标签由水滴内的折射文字层绘制，避免与原文字重影。
                        color = if (index == visualIndex) Color.Transparent else TextMain,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}
