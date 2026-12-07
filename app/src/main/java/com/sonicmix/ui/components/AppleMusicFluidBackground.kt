@file:Suppress("UnusedImport")

package com.sonicmix.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.imageLoader
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max

/**
 * Apple Music 风格的动态流体网格背景。
 *
 * cover 接受：
 * - Bitmap / Bitmap?（包括 HARDWARE Bitmap）
 * - Coil 支持的任意 model：Uri、File、URL、资源 ID 等
 *
 * 组件只使用 Compose Canvas 绘制，不创建 AndroidView / SurfaceView；
 * 因此可以放在 Haze hazeSource 容器内部供上层采集。
 */
@Composable
fun AppleMusicFluidBackground(
    cover: Any?,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit = {}
) {
    val context = LocalContext.current
    val imageLoader = remember(context) { context.imageLoader }
    val lifecycleOwner = LocalLifecycleOwner.current

    // ON_PAUSE / ON_STOP 时移除无限动画，避免后台持续驱动 GPU。
    LifecycleActiveContent(lifecycleOwner) { isActive ->
        val processed by produceState<Bitmap?>(initialValue = null, cover, imageLoader) {
            value = null
            if (cover == null) return@produceState

            val source = try {
                withContext(Dispatchers.IO) {
                    when (cover) {
                        is Bitmap -> cover
                        else -> {
                            val request = ImageRequest.Builder(context)
                                .data(cover)
                                .allowHardware(false)
                                .build()
                            val result = imageLoader.execute(request)
                            result.drawable?.toSoftwareBitmap()
                        }
                    }
                }
            } catch (_: Exception) {
                null
            } ?: return@produceState

            value = try {
                withContext(Dispatchers.Default) {
                    createFluidThumbnail(source)
                }
            } finally {
                // 传入的 Bitmap 属于调用方，不回收；Coil 解码得到的临时 Bitmap 由本组件持有。
                if (cover !is Bitmap && !source.isRecycled) source.recycle()
            }
        }

        Box(modifier = modifier) {
            Crossfade(
                targetState = processed,
                animationSpec = tween(durationMillis = 1_100),
                label = "fluid-cover-crossfade"
            ) { bitmap ->
                if (bitmap == null) {
                    FallbackGradient(Modifier.fillMaxSize())
                } else if (isActive) {
                    val transition = rememberInfiniteTransition(label = "fluid-mesh")
                    val rotationA by transition.animateFloat(
                        initialValue = 0f,
                        targetValue = 360f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(26_000, easing = LinearEasing),
                            repeatMode = RepeatMode.Restart
                        ),
                        label = "fluid-rotation-a"
                    )
                    val rotationB by transition.animateFloat(
                        initialValue = 0f,
                        targetValue = -360f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(34_000, easing = LinearEasing),
                            repeatMode = RepeatMode.Restart
                        ),
                        label = "fluid-rotation-b"
                    )
                    val rotationC by transition.animateFloat(
                        initialValue = 0f,
                        targetValue = 360f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(42_000, easing = LinearEasing),
                            repeatMode = RepeatMode.Restart
                        ),
                        label = "fluid-rotation-c"
                    )
                    FluidMeshCanvas(
                        bitmap = bitmap,
                        rotationA = rotationA,
                        rotationB = rotationB,
                        rotationC = rotationC,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    FluidMeshCanvas(
                        bitmap = bitmap,
                        rotationA = 0f,
                        rotationB = 0f,
                        rotationC = 0f,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            // 保持白色歌词、播放控件的对比度。
            Canvas(Modifier.fillMaxSize()) {
                drawRect(
                    brush = Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.30f),
                        0.48f to Color.Black.copy(alpha = 0.38f),
                        1f to Color.Black.copy(alpha = 0.55f)
                    )
                )
            }

            content()
        }
    }
}

/** 监听 Lifecycle；ON_PAUSE 后停止无限动画。 */
@Composable
private fun LifecycleActiveContent(
    lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    content: @Composable (Boolean) -> Unit
) {
    val lifecycle = lifecycleOwner.lifecycle
    val activeState = androidx.compose.runtime.remember(lifecycleOwner) {
        androidx.compose.runtime.mutableStateOf(
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        )
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> activeState.value = true
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP,
                Lifecycle.Event.ON_DESTROY -> activeState.value = false
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    content(activeState.value)
}

@Composable
private fun FallbackGradient(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color(0xFF18181C),
                    Color(0xFF121216),
                    Color(0xFF0E0E10)
                )
            )
        )
    }
}

@Composable
private fun FluidMeshCanvas(
    bitmap: Bitmap,
    rotationA: Float,
    rotationB: Float,
    rotationC: Float,
    modifier: Modifier = Modifier
) {
    val image = remember(bitmap) { bitmap.asImageBitmap() }

    Canvas(modifier) {
        val canvasWidth = size.width
        val canvasHeight = size.height
        val center = Offset(canvasWidth / 2f, canvasHeight / 2f)

        // 每一层都大幅超出画布，旋转时不会露出未绘制边缘。
        drawFluidLayer(
            image = image,
            center = Offset(center.x - canvasWidth * 0.10f, center.y - canvasHeight * 0.08f),
            scale = 2.45f,
            rotation = rotationA,
            alpha = 1f
        )
        drawFluidLayer(
            image = image,
            center = Offset(center.x + canvasWidth * 0.12f, center.y + canvasHeight * 0.10f),
            scale = 2.30f,
            rotation = rotationB,
            alpha = 0.70f
        )
        drawFluidLayer(
            image = image,
            center = Offset(center.x, center.y - canvasHeight * 0.16f),
            scale = 2.60f,
            rotation = rotationC,
            alpha = 0.50f
        )
    }
}

private fun DrawScope.drawFluidLayer(
    image: androidx.compose.ui.graphics.ImageBitmap,
    center: Offset,
    scale: Float,
    rotation: Float,
    alpha: Float
) {
    val dstSize = IntSize(size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1))
    withTransform({
        translate(left = center.x - size.width / 2f, top = center.y - size.height / 2f)
        rotate(degrees = rotation, pivot = Offset(size.width / 2f, size.height / 2f))
        scale(scaleX = scale, scaleY = scale, pivot = Offset(size.width / 2f, size.height / 2f))
    }) {
        drawImage(
            image = image,
            dstOffset = IntOffset.Zero,
            dstSize = dstSize,
            alpha = alpha,
            filterQuality = FilterQuality.Medium
        )
    }
}

/** 将封面预处理成 80x80 的高饱和软件位图，再执行快速模糊。 */
private fun createFluidThumbnail(input: Bitmap): Bitmap {
    val software = input.copy(Bitmap.Config.ARGB_8888, false)
        ?: error("Unable to copy cover bitmap to ARGB_8888")

    var scaled: Bitmap? = null
    var saturated: Bitmap? = null
    try {
        scaled = Bitmap.createScaledBitmap(software, 80, 80, true)
        saturated = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)

        val saturation = ColorMatrix().apply { setSaturation(1.35f) }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(saturation)
        }
        AndroidCanvas(saturated).drawBitmap(scaled, 0f, 0f, paint)

        return fastBlur(saturated, radius = 22)
    } finally {
        if (scaled !== software && scaled?.isRecycled == false) scaled?.recycle()
        if (saturated?.isRecycled == false) saturated?.recycle()
        if (!software.isRecycled) software.recycle()
    }
}

/**
 * 纯 Kotlin 三轮可分离滑动窗口 Box Blur。
 *
 * - O(width * height) 每轮，适合 80x80 缩略图。
 * - 三轮 box blur 近似高斯/StackBlur 的柔和扩散效果。
 * - 输入 Bitmap 不会被回收；返回新的 ARGB_8888 Bitmap。
 * - HARDWARE / 非 ARGB_8888 输入会先复制为软件位图。
 */
fun fastBlur(bitmap: Bitmap, radius: Int): Bitmap {
    require(radius >= 0) { "radius must be >= 0" }
    val sourceBitmap = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        ?: error("Unable to create software ARGB_8888 bitmap")
    try {
        if (radius == 0) {
            return sourceBitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: error("Unable to copy bitmap")
        }

        val width = sourceBitmap.width
        val height = sourceBitmap.height
        val pixelCount = width * height
        val pixels = IntArray(pixelCount)
        sourceBitmap.getPixels(pixels, 0, width, 0, 0, width, height)

        val scratch = IntArray(pixelCount)
        val safeRadius = radius.coerceAtMost(max(width, height))
        repeat(3) {
            boxBlurPass(pixels, scratch, width, height, safeRadius, horizontal = true)
            boxBlurPass(scratch, pixels, width, height, safeRadius, horizontal = false)
        }

        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        output.setPixels(pixels, 0, width, 0, 0, width, height)
        pixels.fill(0)
        scratch.fill(0)
        return output
    } finally {
        sourceBitmap.recycle()
    }
}

private fun boxBlurPass(
    source: IntArray,
    destination: IntArray,
    width: Int,
    height: Int,
    radius: Int,
    horizontal: Boolean
) {
    val lineLength = if (horizontal) width else height
    val lineCount = if (horizontal) height else width
    val windowSize = radius * 2 + 1

    for (line in 0 until lineCount) {
        var sumA = 0L
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L

        fun pixelAt(position: Int): Int {
            val clamped = position.coerceIn(0, lineLength - 1)
            val index = if (horizontal) line * width + clamped else clamped * width + line
            return source[index]
        }

        for (offset in -radius..radius) {
            val color = pixelAt(offset)
            sumA += (color ushr 24) and 0xFF
            sumR += (color ushr 16) and 0xFF
            sumG += (color ushr 8) and 0xFF
            sumB += color and 0xFF
        }

        for (position in 0 until lineLength) {
            val outputColor =
                ((sumA / windowSize).toInt().coerceIn(0, 255) shl 24) or
                ((sumR / windowSize).toInt().coerceIn(0, 255) shl 16) or
                ((sumG / windowSize).toInt().coerceIn(0, 255) shl 8) or
                (sumB / windowSize).toInt().coerceIn(0, 255)

            val outputIndex = if (horizontal) line * width + position else position * width + line
            destination[outputIndex] = outputColor

            val outgoing = pixelAt(position - radius)
            val incoming = pixelAt(position + radius + 1)
            sumA += ((incoming ushr 24) and 0xFF) - ((outgoing ushr 24) and 0xFF)
            sumR += ((incoming ushr 16) and 0xFF) - ((outgoing ushr 16) and 0xFF)
            sumG += ((incoming ushr 8) and 0xFF) - ((outgoing ushr 8) and 0xFF)
            sumB += (incoming and 0xFF) - (outgoing and 0xFF)
        }
    }
}

private fun android.graphics.drawable.Drawable.toSoftwareBitmap(): Bitmap {
    if (this is android.graphics.drawable.BitmapDrawable) {
        return bitmap.copy(Bitmap.Config.ARGB_8888, false)
            ?: error("Unable to copy Coil bitmap")
    }
    val width = intrinsicWidth.coerceAtLeast(1)
    val height = intrinsicHeight.coerceAtLeast(1)
    val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = AndroidCanvas(output)
    setBounds(0, 0, width, height)
    draw(canvas)
    return output
}
