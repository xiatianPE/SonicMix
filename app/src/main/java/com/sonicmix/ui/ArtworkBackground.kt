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

internal data class ArtworkColors(val primary: Color, val secondary: Color, val tertiary: Color)

internal val DefaultArtworkColors = ArtworkColors(Color(0xFF245A70), Color(0xFF4B315F), Color(0xFF142C3A))

@Composable
internal fun ArtworkFlowBackground(
    primaryState: State<Color>,
    secondaryState: State<Color>,
    tertiaryState: State<Color>,
    animate: Boolean,
) {
    Box(Modifier.fillMaxSize().ambientBackground(primaryState, secondaryState, tertiaryState, animate = animate, strength = 1.3f))
}

internal fun extractArtworkColors(context: Context, uri: Uri?): ArtworkColors {
    if (uri == null) return DefaultArtworkColors
    return try {
        val options = BitmapFactory.Options().apply { inSampleSize = 4 }
        val bitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        } ?: return DefaultArtworkColors
        try {
            val palette = Palette.from(bitmap).maximumColorCount(16).generate()
            val dominant = palette.dominantSwatch?.rgb ?: 0xFF31566A.toInt()
            val primary = palette.vibrantSwatch?.rgb ?: palette.lightVibrantSwatch?.rgb ?: dominant
            val secondary = palette.mutedSwatch?.rgb ?: palette.darkVibrantSwatch?.rgb ?: dominant
            val tertiary = palette.darkMutedSwatch?.rgb ?: palette.darkVibrantSwatch?.rgb ?: dominant
            ArtworkColors(Color(primary), Color(secondary), Color(tertiary))
        } finally {
            bitmap.recycle()
        }
    } catch (_: Throwable) {
        DefaultArtworkColors
    }
}
