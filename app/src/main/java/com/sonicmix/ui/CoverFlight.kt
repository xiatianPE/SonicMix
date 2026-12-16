package com.sonicmix.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import com.sonicmix.library.Track
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 播放页大封面 ⇄ 播放队列头部小封面 的“共享元素”状态。
 *
 *  - [coords]：播放页大封面的布局坐标。点击打开 / 关闭队列的那一刻才读取一次边界，
 *    这样大封面的呼吸缩放也被算进去，起飞时不会有尺寸跳变；
 *  - [targetBounds]：队列头部封面落点，由队列面板布局后上报。
 */
internal class CoverFlightState {
    var coords: LayoutCoordinates? = null
    var sourceBounds: Rect? = null
    var targetBounds by mutableStateOf<Rect?>(null)

    fun captureSource() {
        val c = coords ?: return
        if (c.isAttached) sourceBounds = c.boundsInRoot()
    }
}

/**
 * 飞行中的封面：只在 progress 处于 (0, 1) 时绘制，叠在所有层之上。
 * 位置、尺寸、圆角、投影都随 progress 线性插值；progress 本身已经带缓动曲线。
 *
 * 封面始终以较大的那个尺寸渲染一次，再用 graphicsLayer 缩放，
 * 避免每帧尺寸变化导致图片重新请求而闪一下。
 */
@Composable
internal fun QueueCoverFlight(
    track: Track?,
    progress: () -> Float,
    flight: CoverFlightState,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    Box(modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }) {
        val p = progress()
        val src = flight.sourceBounds
        val dst = flight.targetBounds ?: src
        if (track != null && src != null && dst != null && p > 0f && p < 1f) {
            val curPx = src.width + (dst.width - src.width) * p
            val left = src.left + (dst.left - src.left) * p
            val top = src.top + (dst.top - src.top) * p
            val corner = lerp(28.dp, 12.dp, p)
            val maxDp = with(density) { max(src.width, dst.width).toDp() }
            val curDp = with(density) { curPx.toDp() }
            val scale = curPx / max(src.width, dst.width)
            Box(
                Modifier
                    .offset { IntOffset((left - origin.x).roundToInt(), (top - origin.y).roundToInt()) }
                    .size(curDp)
                    .shadow(lerp(26.dp, 0.dp, p), RoundedCornerShape(corner), ambientColor = GlassShadow, spotColor = GlassShadow)
                    .clip(RoundedCornerShape(corner)),
            ) {
                Box(
                    Modifier
                        .wrapContentSize(Alignment.TopStart, unbounded = true)
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            transformOrigin = TransformOrigin(0f, 0f)
                        },
                ) {
                    Cover(track, maxDp, corner = 0.dp)
                }
            }
        }
    }
}
