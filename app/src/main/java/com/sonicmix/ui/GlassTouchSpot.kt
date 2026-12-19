package com.sonicmix.ui

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp

/**
 * 触摸光斑的共享状态。位置用「根坐标」保存，每块玻璃各自换算成自己的本地坐标，
 * 再画在自己的裁切范围内 —— 光斑因此只会出现在玻璃里面，不会漏到玻璃之间的缝隙或外面。
 * 所有字段只在绘制阶段读取，手指移动不会触发重组。
 */
internal class GlassTouchSpot {
    var rootPosition by mutableStateOf(Offset.Zero)
    var alphaState: State<Float> = mutableFloatStateOf(0f)
}

internal val LocalGlassTouchSpot = compositionLocalOf<GlassTouchSpot?> { null }

/** 柔和的玻璃内光斑：白色高亮核心 + 偏冷的外晕，边缘自然淡出。 */
internal fun DrawScope.drawGlassSpot(center: Offset, alpha: Float, radius: Float) {
    if (alpha <= 0.001f) return
    drawCircle(
        brush = Brush.radialGradient(
            0.00f to Color.White.copy(alpha = 0.42f * alpha),
            0.35f to Color(0xFFCFE6FF).copy(alpha = 0.26f * alpha),
            0.70f to Color(0xFF9BCBFF).copy(alpha = 0.08f * alpha),
            1.00f to Color.Transparent,
            center = center,
            radius = radius,
        ),
        radius = radius,
        center = center,
    )
    drawCircle(
        brush = Brush.radialGradient(
            0.0f to Color.White.copy(alpha = 0.30f * alpha),
            1.0f to Color.Transparent,
            center = center,
            radius = radius * 0.28f,
        ),
        radius = radius * 0.28f,
        center = center,
    )
}

/**
 * 放在 liquidGlassFrame 之后使用（它已经把绘制裁成玻璃形状）：
 * 把共享光斑画进当前这块玻璃。没有共享状态（不在底栏里）时什么都不做。
 */
@Composable
internal fun Modifier.glassTouchSpot(radius: androidx.compose.ui.unit.Dp = 44.dp): Modifier {
    val spot = LocalGlassTouchSpot.current ?: return this
    var origin by remember { mutableStateOf(Offset.Zero) }
    return this
        .onGloballyPositioned { origin = it.positionInRoot() }
        .drawWithContent {
            drawContent()
            val a = spot.alphaState.value
            if (a > 0.001f) {
                drawGlassSpot(spot.rootPosition - origin, a, radius.toPx())
            }
        }
}
