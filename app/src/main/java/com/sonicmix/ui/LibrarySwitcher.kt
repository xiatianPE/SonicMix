package com.sonicmix.ui

import android.graphics.RuntimeShader
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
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
 * 水滴透镜里的文字折射着色器（AGSL，API 33+）。
 *
 * content = 水滴内部那一层文字；坐标是水滴本地像素。
 *  - strength：凸透镜放大（中心放大、越靠边越接近原样，像一颗水珠托着字）
 *  - push：拖动速度（-1..1），让字像液体一样被拖拽拉扯：整体滞后 + 上下错切 + 波纹抖动
 * 所有采样点都被限制在水滴范围内，不会采到别的东西。
 */
private const val LensTextAgsl = """
    uniform shader content;
    uniform float2 size;
    uniform float strength;
    uniform float push;

    half4 main(float2 coord) {
        float2 halfSize = size * 0.5;
        float2 q = (coord - halfSize) / halfSize.y;          // y 方向归一化到 -1..1
        float aspect = halfSize.x / halfSize.y;
        // 胶囊的“到中轴线距离”：两端是半圆，中间是平的
        float2 c = float2(sign(q.x) * max(abs(q.x) - (aspect - 1.0), 0.0), q.y);
        float d = clamp(length(c), 0.0, 1.0);
        float bulge = 1.0 - d * d;                           // 中心 1 -> 边缘 0

        float s = 1.0 - strength * bulge;                    // <1 = 放大
        float2 sq = q * s;
        sq.x += push * 0.28 * bulge;                         // 文字滞后于水滴
        sq.x += push * 0.22 * q.y * bulge;                   // 上下错切
        sq.y += abs(push) * 0.05 * sin(q.x * 5.0 - push * 4.0) * bulge; // 波纹

        float2 sp = sq * halfSize.y + halfSize;
        sp = clamp(sp, float2(0.5), size - float2(0.5));
        return content.eval(sp);
    }
"""

private const val LENS_REST_STRENGTH = 0.10f   // 静止时文字的放大程度
private const val LENS_PRESS_STRENGTH = 0.24f  // 长按后额外增加的放大程度

/** 拖动过程中的非 UI 状态，放在普通对象里，避免触发重组。 */
private class LensDragSession {
    var active = false
    var fingerX by mutableFloatStateOf(0f)
    var fingerY by mutableFloatStateOf(0f)
    var longPressed = false
}

/**
 * 曲库 / 资料库切换弹窗。
 *
 * - 长按胶囊：水滴鼓起并吸附到手指下，之后可以左右拖动；
 * - 水滴内部是一层独立的文字，经 AGSL 做凸透镜放大 + 拖动拉扯扭曲；
 * - 松手后水滴弹簧回弹到最近的页面，并触发切换；
 * - 轻点任意一侧仍然直接切换。
 *
 * 位置 / 形变都只在 graphicsLayer、drawWithContent 里读取，拖动时不会重组整个弹窗。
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
    val indicatorWidth = 81.9.dp
    val indicatorHeight = 42.dp
    val rowPad = 4.dp
    val tabWidth = 84.dp

    val rowPadPx = with(density) { rowPad.toPx() }
    val tabWidthPx = with(density) { tabWidth.toPx() }
    val lensWpx = with(density) { indicatorWidth.toPx() }
    val lensHpx = with(density) { indicatorHeight.toPx() }
    val capsuleHpx = with(density) { capsuleHeight.toPx() }
    val spotRadiusPx = with(density) { 34.dp.toPx() }
    // 水滴中心在胶囊坐标系里的横向位置：两个标签中心之间移动
    val minCenterPx = rowPadPx + tabWidthPx * 0.5f
    val maxCenterPx = rowPadPx + tabWidthPx * 1.5f
    val midCenterPx = rowPadPx + tabWidthPx
    fun tabCenter(index: Int) = minCenterPx + index * tabWidthPx

    val initialIndex = if (showBrowser) 1 else 0
    val lensCenter = remember { Animatable(tabCenter(initialIndex)) }
    val pressScale = remember { Animatable(1f) }
    val stretchX = remember { Animatable(1f) }
    val stretchY = remember { Animatable(1f) }
    val push = remember { Animatable(0f) }
    var visualIndex by remember { mutableIntStateOf(initialIndex) }
    var dragging by remember { mutableStateOf(false) }
    val session = remember { LensDragSession() }
    val latestOnSelect by rememberUpdatedState(onSelect)
    val latestShowBrowser by rememberUpdatedState(showBrowser)

    val lensShader = remember {
        if (Build.VERSION.SDK_INT >= 33) runCatching { RuntimeShader(LensTextAgsl) }.getOrNull() else null
    }
    val lensClipPath = remember { Path() }

    val springMove = spring<Float>(dampingRatio = 0.72f, stiffness = 420f)

    fun settle(index: Int) {
        scope.launch { lensCenter.animateTo(tabCenter(index), springMove) }
        scope.launch { pressScale.animateTo(1f, spring(dampingRatio = 0.62f, stiffness = 500f)) }
        scope.launch { stretchX.animateTo(1f, spring(dampingRatio = 0.55f, stiffness = 300f)) }
        scope.launch { stretchY.animateTo(1f, spring(dampingRatio = 0.55f, stiffness = 300f)) }
        // 拉扯量用欠阻尼弹簧回零，文字会像果冻一样晃两下
        scope.launch { push.animateTo(0f, spring(dampingRatio = 0.38f, stiffness = 180f)) }
    }

    LaunchedEffect(showBrowser) {
        visualIndex = if (showBrowser) 1 else 0
        if (!session.active) lensCenter.animateTo(tabCenter(visualIndex), springMove)
    }

    // 拖动期间：每帧让水滴追向手指（指数平滑），并由速度算出拉伸 / 扭曲量
    LaunchedEffect(dragging) {
        if (!dragging) return@LaunchedEffect
        var last = withFrameNanos { it }
        var pushSmooth = 0f
        while (session.active) {
            val now = withFrameNanos { it }
            val dt = ((now - last) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            last = now
            if (!session.active) break
            val target = session.fingerX.coerceIn(minCenterPx, maxCenterPx)
            val cur = lensCenter.value
            val next = cur + (target - cur) * (1f - exp(-dt * 26f))
            val velocity = (next - cur) / dt
            pushSmooth += ((velocity / (tabWidthPx * 5f)).coerceIn(-1f, 1f) - pushSmooth) * 0.3f
            lensCenter.snapTo(next)
            push.snapTo(pushSmooth)
            stretchX.snapTo(1f + 0.14f * abs(pushSmooth))
            stretchY.snapTo(1f - 0.18f * abs(pushSmooth))
            val idx = if (next > midCenterPx) 1 else 0
            if (idx != visualIndex) {
                visualIndex = idx
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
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

        // 水滴之外的普通标签；被水滴盖住的部分裁掉，由水滴里的折射文字层绘制，避免重影。
        Row(
            Modifier.fillMaxSize().padding(horizontal = rowPad)
                .drawWithContent {
                    val w = lensWpx * pressScale.value * stretchX.value
                    val h = lensHpx * pressScale.value * stretchY.value
                    val cx = lensCenter.value - rowPadPx
                    val cy = size.height / 2f
                    lensClipPath.reset()
                    lensClipPath.addRoundRect(
                        RoundRect(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f, CornerRadius(h / 2f, h / 2f))
                    )
                    clipPath(lensClipPath, ClipOp.Difference) {
                        this@drawWithContent.drawContent()
                    }
                }
                // 轻点：直接切换
                .pointerInput(Unit) {
                    detectTapGestures(
                        onPress = { session.longPressed = false },
                        onTap = { offset ->
                            if (!session.longPressed) {
                                val index = if (offset.x < tabWidthPx) 0 else 1
                                visualIndex = index
                                latestOnSelect(index == 1)
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        },
                    )
                }
                // 长按之后才能拖动水滴
                .pointerInput(Unit) {
                    detectDragGesturesAfterLongPress(
                        onDragStart = { offset ->
                            session.longPressed = true
                            session.active = true
                            session.fingerX = offset.x + rowPadPx
                            session.fingerY = offset.y
                            dragging = true
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            scope.launch { pressScale.animateTo(1.20f, spring(dampingRatio = 0.62f, stiffness = 500f)) }
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            session.fingerX = change.position.x + rowPadPx
                            session.fingerY = change.position.y
                        },
                        onDragEnd = {
                            session.active = false
                            dragging = false
                            val settled = if (lensCenter.value > midCenterPx) 1 else 0
                            visualIndex = settled
                            latestOnSelect(settled == 1)
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            settle(settled)
                        },
                        onDragCancel = {
                            session.active = false
                            dragging = false
                            visualIndex = if (latestShowBrowser) 1 else 0
                            settle(visualIndex)
                        },
                    )
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf("曲库", "资料库").forEach { label ->
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    Text(label, color = TextMain, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // 水滴透镜：与胶囊使用同一 Haze / AGSL 着色器；位置、按压放大、拖动拉伸都在 graphicsLayer 里读取。
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .width(indicatorWidth)
                .height(indicatorHeight)
                .graphicsLayer {
                    translationX = lensCenter.value - lensWpx / 2f
                    scaleX = pressScale.value * stretchX.value
                    scaleY = pressScale.value * stretchY.value
                    transformOrigin = TransformOrigin.Center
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

            // 水滴里的文字层：把“整排标签”按真实位置平移进来（水滴正下方是什么字，这里就显示什么字），
            // 再用 AGSL 做凸透镜放大 + 拖动扭曲。所以水滴拖到两个标签之间时，两个字会一起被扭曲。
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        clip = true
                        if (Build.VERSION.SDK_INT >= 33 && lensShader != null) {
                            val bulge = ((pressScale.value - 1f) / 0.2f).coerceIn(0f, 1f)
                            lensShader.setFloatUniform("size", size.width, size.height)
                            lensShader.setFloatUniform(
                                "strength",
                                LENS_REST_STRENGTH + LENS_PRESS_STRENGTH * bulge,
                            )
                            lensShader.setFloatUniform("push", push.value)
                            // RenderEffect 创建时会快照 uniform，必须先 set 再 create
                            renderEffect = android.graphics.RenderEffect
                                .createRuntimeShaderEffect(lensShader, "content")
                                .asComposeRenderEffect()
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    Modifier
                        .requiredSize(tabWidth * 2, indicatorHeight)
                        .graphicsLayer {
                            // 行中心默认对齐水滴中心；平移到“水滴正下方”的那一段
                            translationX = (rowPadPx + tabWidthPx) - lensCenter.value
                            if (Build.VERSION.SDK_INT < 33 || lensShader == null) {
                                // 低版本没有 AGSL：退回成简单的放大 + 纵向压缩
                                scaleX = 1.10f * stretchX.value
                                scaleY = 0.92f * stretchY.value
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    listOf("曲库", "资料库").forEach { label ->
                        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                            Text(label, color = DeckA, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // 光斑：长按时出现在水滴里，跟随手指；整层被水滴的 clip 裁切，所以只会出现在玻璃里面。
            Box(
                Modifier.fillMaxSize().drawBehind {
                    val strength = ((pressScale.value - 1f) / 0.2f).coerceIn(0f, 1f)
                    if (strength > 0.01f) {
                        val sx = pressScale.value * stretchX.value
                        val sy = pressScale.value * stretchY.value
                        val fx = (session.fingerX - lensCenter.value) / sx + size.width / 2f
                        val fy = (session.fingerY - capsuleHpx / 2f) / sy + size.height / 2f
                        val center = Offset(
                            fx.coerceIn(size.width * 0.12f, size.width * 0.88f),
                            fy.coerceIn(size.height * 0.25f, size.height * 0.75f),
                        )
                        drawGlassSpot(center, strength * 0.95f, spotRadiusPx)
                    }
                }
            )
        }
    }
}
