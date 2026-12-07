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
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clipToBounds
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import coil.compose.AsyncImage
import com.sonicmix.AUDIO_OUTPUT_UNAVAILABLE_STATUS
import com.sonicmix.audio.NativeAudio
import com.sonicmix.library.Track
import com.sonicmix.library.LyricLine
import com.sonicmix.library.LyricsRepository
import com.sonicmix.library.LyricsResult
import com.sonicmix.library.activeIndexAt
import com.sonicmix.library.PlaylistStore
import com.sonicmix.library.UserPlaylist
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

internal data class ArtworkColors(
    val primary: Color,
    val secondary: Color,
    val tertiary: Color,
    /** 封面里其余的显著色（色相与前三色拉开），让流光不止三种颜色。 */
    val extras: List<Color> = emptyList(),
)

internal val DefaultArtworkColors = ArtworkColors(
    Color(0xFFFF4D8D), Color(0xFF18C8E0), Color(0xFF8B5CFF),
    listOf(Color(0xFFFFA23A), Color(0xFF3DDC97), Color(0xFF3D7BFF)),
)

@Composable
internal fun ArtworkFlowBackground(
    primaryState: State<Color>,
    secondaryState: State<Color>,
    tertiaryState: State<Color>,
    animate: Boolean,
    extras: State<List<Color>>? = null,
) {
    Box(Modifier.fillMaxSize().ambientBackground(primaryState, secondaryState, tertiaryState, animate = animate, strength = 1.3f, extras = extras))
}

internal fun extractArtworkColors(context: Context, uri: Uri?): ArtworkColors {
    if (uri == null) return DefaultArtworkColors
    return try {
        val options = BitmapFactory.Options().apply { inSampleSize = 4 }
        val bitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        } ?: return DefaultArtworkColors
        try {
            val palette = Palette.from(bitmap).maximumColorCount(24).generate()
            val dominant = palette.dominantSwatch?.rgb ?: 0xFF3D7BFF.toInt()
            // 优先取“鲜艳”系色板；暗淡系（muted）只作后备，再统一提亮提饱和，避免流光发灰发暗
            val primary = palette.vibrantSwatch?.rgb ?: palette.lightVibrantSwatch?.rgb ?: palette.darkVibrantSwatch?.rgb ?: dominant
            val secondary = palette.lightVibrantSwatch?.rgb ?: palette.mutedSwatch?.rgb ?: palette.darkVibrantSwatch?.rgb ?: dominant
            val tertiary = palette.darkVibrantSwatch?.rgb ?: palette.darkMutedSwatch?.rgb ?: palette.mutedSwatch?.rgb ?: dominant
            val main = listOf(Color(primary), Color(secondary), Color(tertiary)).map { vividColor(it) }
            ArtworkColors(main[0], main[1], main[2], pickExtraColors(palette, main))
        } finally {
            bitmap.recycle()
        }
    } catch (_: Throwable) {
        DefaultArtworkColors
    }
}

/**
 * 生成“模糊封面”底图：把封面缩到 24×24 再由绘制时双线性放大，得到不依赖 GPU 模糊的柔和晕染（与苹果/B 站歌词页同源）。
 */
internal fun loadBlurredArtwork(context: Context, uri: Uri?): ImageBitmap? {
    if (uri == null) return null
    return try {
        val options = BitmapFactory.Options().apply { inSampleSize = 8 }
        val src = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: return null
        val small = android.graphics.Bitmap.createScaledBitmap(src, 24, 24, true)
        if (small !== src) src.recycle()
        small.asImageBitmap()
    } catch (_: Throwable) {
        null
    }
}

/** 提亮并拉高饱和度：流光颜色要鲜明，既不发黑也不发白；近乎灰色的封面颜色保持中性、只提亮。 */
internal fun vividColor(c: Color): Color {
    val h = FloatArray(3).also { androidx.core.graphics.ColorUtils.colorToHSL(c.toArgb(), it) }
    if (h[1] > .08f) h[1] = h[1].coerceIn(.62f, .98f)
    h[2] = h[2].coerceIn(.50f, .64f)
    return Color(androidx.core.graphics.ColorUtils.HSLToColor(h))
}

/** 从调色板里挑出与已选颜色色相/明度明显不同的几种颜色，不足 3 种时用主色的邻近色相补齐。 */
private fun pickExtraColors(palette: Palette, chosen: List<Color>): List<Color> {
    fun hsl(c: Color): FloatArray = FloatArray(3).also { androidx.core.graphics.ColorUtils.colorToHSL(c.toArgb(), it) }
    fun hueGap(a: Float, b: Float): Float { val d = kotlin.math.abs(a - b) % 360f; return minOf(d, 360f - d) }
    fun lift(c: Color): Color = vividColor(c)
    val picked = mutableListOf<Color>()
    val refs = chosen.toMutableList()
    for (sw in palette.swatches.sortedByDescending { it.population }) {
        if (picked.size >= 3) break
        val c = Color(sw.rgb)
        val h = hsl(c)
        if (h[1] < .12f) continue             // 灰色/黑白不当作流光色
        val far = refs.all { hueGap(hsl(it)[0], h[0]) >= 22f || kotlin.math.abs(hsl(it)[2] - h[2]) >= .28f }
        if (far) { val l = lift(c); picked += l; refs += l }
    }
    var k = 0
    while (picked.size < 3) {                 // 封面颜色很单一时：在主色色相上左右偏移，得到邻近色
        val base = hsl(chosen[0])
        val shift = if (k % 2 == 0) 32f * (k / 2 + 1) else -32f * (k / 2 + 1)
        val h = floatArrayOf((base[0] + shift + 360f) % 360f, base[1].coerceIn(.62f, .95f), base[2].coerceIn(.50f, .64f))
        picked += Color(androidx.core.graphics.ColorUtils.HSLToColor(h)); k++
    }
    return picked
}

/**
 * 流光底图：把封面缩到 64×64 后做几遍盒式模糊，得到“只剩大块色彩”的平滑小图。
 * 流光着色器拿它做多层旋转/扭曲采样（与苹果音乐播放页同一思路），颜色直接来自封面本身，
 * 而不是从调色板里挑几个色再调和，所以和专辑封面一致。
 */
internal fun loadFlowArtwork(context: Context, uri: Uri?): android.graphics.Bitmap? {
    if (uri == null) return null
    return try {
        val options = BitmapFactory.Options().apply { inSampleSize = 4 }
        val src = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: return null
        val side = 64
        val small = android.graphics.Bitmap.createScaledBitmap(src, side, side, true)
        if (small !== src) src.recycle()
        val px = IntArray(side * side)
        small.getPixels(px, 0, side, 0, 0, side, side)
        small.recycle()
        repeat(3) { boxBlur(px, side, side, 4) }
        android.graphics.Bitmap.createBitmap(px, side, side, android.graphics.Bitmap.Config.ARGB_8888)
    } catch (_: Throwable) {
        null
    }
}

/** 水平+垂直的简易盒式模糊（边缘取最近像素），只用于 64×64 的小图，开销可以忽略。 */
private fun boxBlur(px: IntArray, w: Int, h: Int, radius: Int) {
    val tmp = IntArray(px.size)
    val div = radius * 2 + 1
    fun pass(src: IntArray, dst: IntArray, horizontal: Boolean) {
        val lines = if (horizontal) h else w
        val len = if (horizontal) w else h
        for (line in 0 until lines) {
            fun at(i: Int): Int {
                val k = i.coerceIn(0, len - 1)
                return if (horizontal) src[line * w + k] else src[k * w + line]
            }
            var r = 0; var g = 0; var b = 0
            for (i in -radius..radius) {
                val c = at(i); r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF
            }
            for (i in 0 until len) {
                val out = (0xFF shl 24) or ((r / div) shl 16) or ((g / div) shl 8) or (b / div)
                if (horizontal) dst[line * w + i] = out else dst[i * w + line] = out
                val add = at(i + radius + 1); val sub = at(i - radius)
                r += ((add shr 16) and 0xFF) - ((sub shr 16) and 0xFF)
                g += ((add shr 8) and 0xFF) - ((sub shr 8) and 0xFF)
                b += (add and 0xFF) - (sub and 0xFF)
            }
        }
    }
    pass(px, tmp, true)
    pass(tmp, px, false)
}

/**
 * 全局共享的流光封面状态：切歌时新旧封面在 [mix] 上做 1.4 秒的交叉过渡，
 * 所有页面（曲库 / 播放页 / 歌词页）读同一份，背景因此在页面之间保持一致。
 */
internal class FlowArtState {
    var from by mutableStateOf<android.graphics.Bitmap?>(null)
        private set
    var to by mutableStateOf<android.graphics.Bitmap?>(null)
        private set
    val mix = Animatable(1f)

    suspend fun transitionTo(next: android.graphics.Bitmap?) {
        if (next === to) return
        // 过渡进行到一半又切歌时，以当前“看起来更像”的那张作为起点
        from = if (mix.value < .5f) (from ?: to) else to
        to = next
        mix.snapTo(0f)
        mix.animateTo(1f, tween(1400, easing = FastOutSlowInEasing))
    }
}

internal val FlowArt = FlowArtState()
