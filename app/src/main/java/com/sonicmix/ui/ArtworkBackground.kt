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
    Color(0xFF245A70), Color(0xFF4B315F), Color(0xFF142C3A),
    listOf(Color(0xFF2E8B8B), Color(0xFF8A4F9E), Color(0xFF3D6FA8)),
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
            val dominant = palette.dominantSwatch?.rgb ?: 0xFF31566A.toInt()
            val primary = palette.vibrantSwatch?.rgb ?: palette.lightVibrantSwatch?.rgb ?: dominant
            val secondary = palette.mutedSwatch?.rgb ?: palette.darkVibrantSwatch?.rgb ?: dominant
            val tertiary = palette.darkMutedSwatch?.rgb ?: palette.darkVibrantSwatch?.rgb ?: dominant
            val main = listOf(Color(primary), Color(secondary), Color(tertiary))
            ArtworkColors(main[0], main[1], main[2], pickExtraColors(palette, main))
        } finally {
            bitmap.recycle()
        }
    } catch (_: Throwable) {
        DefaultArtworkColors
    }
}

/** 从调色板里挑出与已选颜色色相/明度明显不同的几种颜色，不足 3 种时用主色的邻近色相补齐。 */
private fun pickExtraColors(palette: Palette, chosen: List<Color>): List<Color> {
    fun hsl(c: Color): FloatArray = FloatArray(3).also { androidx.core.graphics.ColorUtils.colorToHSL(c.toArgb(), it) }
    fun hueGap(a: Float, b: Float): Float { val d = kotlin.math.abs(a - b) % 360f; return minOf(d, 360f - d) }
    fun lift(c: Color): Color {
        val h = hsl(c)
        h[1] = h[1].coerceIn(.38f, .95f)      // 保证有足够的色彩饱和度
        h[2] = h[2].coerceIn(.34f, .66f)      // 不太黑也不太白，叠在背景上才看得出来
        return Color(androidx.core.graphics.ColorUtils.HSLToColor(h))
    }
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
        val h = floatArrayOf((base[0] + shift + 360f) % 360f, base[1].coerceIn(.4f, .9f), base[2].coerceIn(.38f, .62f))
        picked += Color(androidx.core.graphics.ColorUtils.HSLToColor(h)); k++
    }
    return picked
}
