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
import androidx.compose.foundation.layout.offset
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first

/** 简约开屏：图标与名称轻轻浮现，界面准备好后整体柔和淡出。首帧即可见图标。 */
@Composable
fun LaunchSplash(ready: Boolean, onFinished: () -> Unit) {
    val enter = remember { Animatable(0f) }
    val exit = remember { Animatable(0f) }
    val isReady = rememberUpdatedState(ready)
    LaunchedEffect(Unit) {
        enter.animateTo(1f, tween(600, easing = FastOutSlowInEasing))
        snapshotFlow { isReady.value }.first { it }
        repeat(2) { withFrameNanos { } }
        exit.animateTo(1f, tween(360, easing = FastOutSlowInEasing))
        onFinished()
    }
    Box(
        Modifier.fillMaxSize()
            .graphicsLayer { alpha = 1f - exit.value }
            .background(colorResource(R.color.sonic_window_background))
            .pointerInput(Unit) { detectTapGestures { } },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(96.dp)
                .graphicsLayer {
                    val scale = .9f + .1f * enter.value + .08f * exit.value
                    scaleX = scale
                    scaleY = scale
                }
                .clip(RoundedCornerShape(24.dp))
                .background(Brush.linearGradient(listOf(Color(0xFFA46BFF), Color(0xFF357DFF)))),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painterResource(R.drawable.ic_local_foreground_v2), null,
                Modifier.size(96.dp).graphicsLayer { scaleX = 1.4f; scaleY = 1.4f },
            )
        }
        androidx.compose.foundation.text.BasicText(
            "SonicMix",
            Modifier.offset(y = 84.dp).graphicsLayer {
                alpha = enter.value
                translationY = 10.dp.toPx() * (1f - enter.value)
            },
            style = androidx.compose.ui.text.TextStyle(
                color = Color(0xFF8C82E8),
                fontSize = androidx.compose.ui.unit.TextUnit(20f, androidx.compose.ui.unit.TextUnitType.Sp),
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
            ),
        )
    }
}
