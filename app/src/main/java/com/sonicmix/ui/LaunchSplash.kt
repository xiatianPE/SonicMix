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
import kotlinx.coroutines.delay

/** 开屏：图标淡入放大，稍停后整层淡出，露出下面已经排好版的界面。 */
@Composable
fun LaunchSplash(onFinished: () -> Unit) {
    val enter = remember { Animatable(0f) }
    val exit = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        enter.animateTo(1f, tween(360, easing = FastOutSlowInEasing))
        delay(250)
        exit.animateTo(1f, tween(380, easing = FastOutSlowInEasing))
        onFinished()
    }
    Box(
        Modifier.fillMaxSize()
            .graphicsLayer { alpha = 1f - exit.value }
            .background(colorResource(R.color.sonic_window_background))
            // 动画期间挡住误触
            .pointerInput(Unit) { detectTapGestures { } },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(112.dp)
                .graphicsLayer {
                    alpha = enter.value
                    val scale = .82f + .18f * enter.value + .14f * exit.value
                    scaleX = scale
                    scaleY = scale
                }
                .clip(RoundedCornerShape(28.dp))
                .background(Brush.linearGradient(listOf(Color(0xFFA46BFF), Color(0xFF357DFF)))),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painterResource(R.drawable.ic_local_foreground_v2), null,
                Modifier.size(112.dp).graphicsLayer { scaleX = 1.4f; scaleY = 1.4f },
            )
        }
    }
}
