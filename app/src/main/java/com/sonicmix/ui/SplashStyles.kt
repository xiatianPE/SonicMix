package com.sonicmix.ui

import android.content.Context
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.graphics.asImageBitmap
import coil.imageLoader
import com.sonicmix.R
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

enum class SplashStyle(val label: String, val caption: String) {
    COVER("封面飞入", "上次歌曲的封面"),
    MIX("简约", "图标与名称"),
}

object SplashPrefs {
    private fun prefs(context: Context) = context.getSharedPreferences("sonicmix_splash", Context.MODE_PRIVATE)
    fun style(context: Context) =
        SplashStyle.entries.firstOrNull { it.name == prefs(context).getString("style", null) } ?: SplashStyle.COVER
    fun setStyle(context: Context, style: SplashStyle) = prefs(context).edit().putString("style", style.name).apply()
    private fun file(context: Context) = java.io.File(context.filesDir, "splash_cover.jpg")

    /** 本地小图，开屏首帧即可同步读出。 */
    fun cover(context: Context): android.graphics.Bitmap? =
        android.graphics.BitmapFactory.decodeFile(file(context).path)

    suspend fun setCover(context: Context, uri: android.net.Uri?) {
        val request = coil.request.ImageRequest.Builder(context).data(uri).size(720).allowHardware(false).build()
        val bitmap = (context.imageLoader.execute(request).drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (bitmap == null) file(context).delete()
            else file(context).outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
        }
    }

    /** 迷你播放器封面在屏幕上的位置，即飞入终点。 */
    var miniCover by mutableStateOf<Rect?>(null)
}

@Composable
fun Splash(ready: Boolean, onFinished: () -> Unit) {
    val context = LocalContext.current
    val style = remember { SplashPrefs.style(context) }
    val cover = remember { SplashPrefs.cover(context) }
    // 首次使用还没有封面时退回“简约”
    if (style == SplashStyle.COVER && cover != null) CoverSplash(cover, ready, onFinished)
    else LaunchSplash(ready, onFinished)
}

@Composable
private fun CoverSplash(cover: android.graphics.Bitmap, ready: Boolean, onFinished: () -> Unit) {
    val fly = remember { Animatable(0f) }
    val isReady = rememberUpdatedState(ready)
    val intro = remember { Animatable(.92f) }
    LaunchedEffect(Unit) { intro.animateTo(1f, tween(700, easing = FastOutSlowInEasing)) }
    val context = LocalContext.current
    val image = remember { cover.asImageBitmap() }
    // 缩成极小的图再拉满全屏，即虚化背景
    val ambient = remember { android.graphics.Bitmap.createScaledBitmap(cover, 24, 24, true).asImageBitmap() }
    var start by remember { mutableStateOf<Rect?>(null) }
    var target by remember { mutableStateOf<Rect?>(null) }
    LaunchedEffect(Unit) {
        SplashPrefs.miniCover = null
        snapshotFlow { isReady.value }.first { it }
        // 等上次的歌曲恢复、底栏排好版；超时就原地淡出
        withTimeoutOrNull(800) { snapshotFlow { SplashPrefs.miniCover }.first { it != null } }
        repeat(3) { withFrameNanos { } }
        target = SplashPrefs.miniCover
        fly.animateTo(1f, tween(480, easing = CubicBezierEasing(.3f, 0f, .1f, 1f)))
        onFinished()
    }
    Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } }, contentAlignment = Alignment.Center) {
        Box(Modifier.matchParentSize().graphicsLayer { alpha = 1f - fly.value }
            .background(colorResource(R.color.sonic_splash_background))) {
            androidx.compose.foundation.Image(ambient, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black.copy(alpha = .4f)))
        }
        androidx.compose.foundation.Image(
            bitmap = image,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxWidth(.76f).aspectRatio(1f)
                .onGloballyPositioned { if (fly.value == 0f) start = it.boundsInRoot() }
                .graphicsLayer {
                    val t = fly.value
                    val from = start
                    val to = target
                    scaleX = intro.value
                    scaleY = intro.value
                    shadowElevation = 28.dp.toPx() * (1f - t)
                    var corner = 24.dp
                    if (from != null && to != null) {
                        val s = intro.value + (to.width / from.width - intro.value) * t
                        // 缩小后圆角仍与迷你封面的 12dp 一致
                        corner = lerp(24.dp, 12.dp * (from.width / to.width), t)
                        scaleX = s
                        scaleY = s
                        translationX = (to.center.x - from.center.x) * t
                        // 纵向稍慢起步，走出一条弧线
                        translationY = (to.center.y - from.center.y) * t * t
                    } else alpha = 1f - t
                    shape = RoundedCornerShape(corner)
                    clip = true
                }
                .background(
                    androidx.compose.ui.graphics.Brush.linearGradient(
                        listOf(androidx.compose.ui.graphics.Color(0xFFA46BFF), androidx.compose.ui.graphics.Color(0xFF357DFF)),
                    ),
                ),
        )
    }
}
