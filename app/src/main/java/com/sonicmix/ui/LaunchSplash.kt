package com.sonicmix.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.sonicmix.R
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first

/**
 * 开屏“对拍”：紫、蓝两路声波代表两个唱盘，起初错拍，逐渐合成一条；
 * 界面准备好后，从图标处扩散一圈声浪，把主界面揭开。首帧即有画面。
 */
@Composable
fun LaunchSplash(ready: Boolean, onFinished: () -> Unit) {
    val sync = remember { Animatable(0f) }
    val exit = remember { Animatable(0f) }
    val isReady = rememberUpdatedState(ready)
    val phase by rememberInfiniteTransition(label = "wave").animateFloat(
        0f, (2 * Math.PI).toFloat(),
        infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart), label = "phase",
    )
    LaunchedEffect(Unit) {
        coroutineScope {
            val mix = async { sync.animateTo(1f, tween(750, easing = FastOutSlowInEasing)) }
            snapshotFlow { isReady.value }.first { it }
            mix.await()
        }
        // 让主界面先完成首次排版，避免揭幕时掉帧
        repeat(2) { withFrameNanos { } }
        exit.animateTo(1f, tween(520, easing = FastOutSlowInEasing))
        onFinished()
    }
    val background = colorResource(R.color.sonic_window_background)
    val purple = Color(0xFFA46BFF)
    val blue = Color(0xFF357DFF)
    Box(
        Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) {
            drawRect(background)
            val t = exit.value
            val apart = 1f - sync.value
            listOf(purple to -1f, blue to 1f).forEach { (color, side) ->
                val path = Path()
                for (i in 0..96) {
                    val u = i / 96f
                    val envelope = kotlin.math.sin(u * Math.PI).toFloat()
                    val y = center.y + side * apart * 46.dp.toPx() +
                        kotlin.math.sin(u * 18f - phase + side * apart * 1.6f) * 34.dp.toPx() * envelope
                    if (i == 0) path.moveTo(0f, y) else path.lineTo(u * size.width, y)
                }
                drawPath(path, color.copy(alpha = .85f * (1f - t)), style = Stroke(3.dp.toPx(), cap = StrokeCap.Round))
            }
            if (t > 0f) {
                val radius = t * size.maxDimension * .75f
                drawCircle(Color.Black, radius, blendMode = BlendMode.Clear)
                drawCircle(purple.copy(alpha = 1f - t), radius, style = Stroke(10.dp.toPx()))
                drawCircle(blue.copy(alpha = 1f - t), radius + 14.dp.toPx(), style = Stroke(3.dp.toPx()))
            }
        }
        Box(
            Modifier.size(112.dp)
                .graphicsLayer {
                    alpha = (1f - exit.value * 2f).coerceAtLeast(0f)
                    // 合拍瞬间轻轻一跳
                    val beat = kotlin.math.sin(((sync.value - .7f) / .3f).coerceIn(0f, 1f) * Math.PI).toFloat()
                    val scale = 1f + .1f * beat + .25f * exit.value
                    scaleX = scale
                    scaleY = scale
                }
                .clip(RoundedCornerShape(28.dp))
                .background(Brush.linearGradient(listOf(purple, blue))),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painterResource(R.drawable.ic_local_foreground_v2), null,
                Modifier.size(112.dp).graphicsLayer { scaleX = 1.4f; scaleY = 1.4f },
            )
        }
    }
}
