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
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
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

internal val PanelShape = RoundedCornerShape(20.dp)

/** 全应用唯一的 Haze 参数：与主界面底部液态玻璃胶囊使用同一套模糊算法和透明背景。 */
internal val SonicLiquidGlassHazeStyle = HazeStyle(
    backgroundColor = Color.Transparent,
    tints = emptyList(),
    blurRadius = 3.dp,
    noiseFactor = 0f,
    fallbackTint = HazeTint(Color.Transparent),
)

/** 提供后，[SurfacePanel] 会使用与主界面相同的液态玻璃（Haze 模糊 + 折射 + 高光描边）。 */
internal class LiquidGlassSpec(val state: dev.chrisbanes.haze.HazeState, val style: dev.chrisbanes.haze.HazeStyle)
internal val LocalLiquidGlass = staticCompositionLocalOf<LiquidGlassSpec?> { null }

/** 深色「纯黑 + 扁平炭灰大圆角卡片」模式（设置页）：开启后 [SurfacePanel] 不再画玻璃、描边和投影。 */
internal val LocalFlatCards = staticCompositionLocalOf { false }
/** 扁平卡片的圆角：参考图里的大圆角卡片。 */
internal val FlatCardShape = RoundedCornerShape(16.dp)

@Composable
internal fun SurfacePanel(
    modifier: Modifier = Modifier,
    shape: androidx.compose.ui.graphics.Shape = PanelShape,
    contentPadding: androidx.compose.ui.unit.Dp = 0.dp,
    elevation: androidx.compose.ui.unit.Dp = 0.dp,
    onClick: (() -> Unit)? = null,
    // 液态玻璃折射层的圆角必须和外框 shape 一致，否则大圆角面板的边缘会对不上
    backdropCornerRadius: androidx.compose.ui.unit.Dp = 20.dp,
    refraction: androidx.compose.ui.unit.Dp = 9.dp,
    backdropFadeIn: Boolean = false,
    // 水面反射强度；大面板设 0，避免四角出现斜向折痕
    backdropReflect: Float = 1f,
    content: @Composable ColumnScope.() -> Unit,
) {
    val liquid = LocalLiquidGlass.current
    if (LocalFlatCards.current) {
        // 参考图风格：纯色炭灰、大圆角、无描边无投影；点击时只有一层很淡的按压态。
        val flatShape = if (shape == PanelShape) FlatCardShape else shape
        Column(
            modifier
                .clip(flatShape)
                .background(LocalSonicPalette.current.glassSolid, flatShape)
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(contentPadding),
            content = content,
        )
    } else if (liquid == null) {
        Column(
            modifier
                .glass(shape, elevation = elevation)
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(contentPadding),
            content = content,
        )
    } else {
        Box(
            modifier
                .liquidGlassFrame(shape, elevation = 10.dp)
                // 浅色与深色统一使用无底色玻璃；仅保留细微轮廓，不铺白底或炭灰底。
                .border(0.5.dp, Hairline.copy(alpha = 0.42f), shape)
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
        ) {
            LiquidGlassBackdrop(liquid.state, liquid.style, cornerRadius = backdropCornerRadius, refraction = refraction, animated = false, fadeIn = backdropFadeIn, reflect = backdropReflect)
            Column(Modifier.padding(contentPadding), content = content)
        }
    }
}

/** iOS「设置」式图标块：纯色圆角方块 + 白色图标。 */
@Composable
internal fun SettingsIconBadge(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    color: Color,
    size: androidx.compose.ui.unit.Dp = 34.dp,
) {
    if (LocalFlatCards.current) {
        // 参考图：图标本身带色，没有底块。
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = color, modifier = Modifier.size(size * .78f))
        }
        return
    }
    Box(
        Modifier.size(size).clip(RoundedCornerShape(size * .28f)).background(color),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(size * .58f))
    }
}

/** iOS 样式开关：51×31 胶囊、白色圆形滑块、弹簧位移；开启色跟随主题强调色（Miuix 风格）。 */
@Composable
internal fun SonicSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val track by androidx.compose.animation.animateColorAsState(
        if (checked) DeckA else TextMain.copy(alpha = .18f), tween(220), label = "switch-track"
    )
    val thumbX by animateDpAsState(
        if (checked) 20.dp else 0.dp,
        spring(dampingRatio = .72f, stiffness = Spring.StiffnessMedium), label = "switch-thumb"
    )
    Box(
        modifier.size(width = 51.dp, height = 31.dp)
            .alpha(if (enabled) 1f else .45f)
            .clip(CircleShape)
            .background(track)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(2.dp)
    ) {
        Box(Modifier.offset(x = thumbX).size(27.dp).shadow(3.dp, CircleShape).background(Color.White, CircleShape))
    }
}

@Composable
internal fun SettingsSwitchRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = DeckA, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(title, color = TextMain, fontWeight = FontWeight.Medium, fontSize = 15.sp)
            Text(description, color = Muted, fontSize = 12.sp, lineHeight = 17.sp)
        }
        SonicSwitch(checked, onCheckedChange)
    }
}

/** 设置页分组标题（iOS 分组列表页眉风格）：小号灰字，位于圆角面板上方并略微缩进；color 参数保留以兼容旧调用。 */
@Composable
internal fun SettingsSectionLabel(text: String, color: Color = DeckA, caption: String? = null) {
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
        Text(text, color = Muted, fontWeight = FontWeight.Medium, fontSize = 12.sp, letterSpacing = .4.sp)
        if (caption != null) {
            Text(caption, color = Muted.copy(alpha = .8f), fontSize = 10.5.sp, lineHeight = 14.sp, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

internal class ChoiceOption<T>(
    val value: T,
    val label: String,
    val caption: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
)

/** 并排的单选卡片：图标 + 标题 + 一行说明，选中项带强调色描边与底色。 */
@Composable
internal fun <T> SettingsChoiceCards(options: List<ChoiceOption<T>>, selected: T, onSelect: (T) -> Unit) {
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { option ->
            val isSelected = option.value == selected
            val shape = RoundedCornerShape(12.dp)
            val fillColor by androidx.compose.animation.animateColorAsState(
                if (isSelected) DeckA.copy(alpha = .14f) else ChipFill, tween(200), label = "choice-fill"
            )
            Column(
                Modifier.weight(1f).fillMaxHeight()
                    .clip(shape)
                    .background(fillColor)
                    .clickable { onSelect(option.value) }
                    .padding(horizontal = 6.dp, vertical = 13.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(option.icon, null, tint = if (isSelected) DeckA else Muted, modifier = Modifier.size(22.dp))
                Spacer(Modifier.height(7.dp))
                Text(
                    option.label,
                    color = if (isSelected) DeckA else TextMain,
                    fontSize = 12.5.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    option.caption,
                    color = Muted, fontSize = 9.5.sp, lineHeight = 13.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
    }
}

@Composable
internal fun ThemeModeSelector(selected: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    val options = listOf(
        Triple(ThemeMode.SYSTEM, "跟随系统", SettingsIcons.System),
        Triple(ThemeMode.LIGHT, "浅色", SettingsIcons.Light),
        Triple(ThemeMode.DARK, "深色", SettingsIcons.Dark),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (mode, label, icon) ->
            val isSelected = mode == selected
            val chipShape = RoundedCornerShape(12.dp)
            Column(
                Modifier.weight(1f)
                    .clip(chipShape)
                    .background(if (isSelected) DeckA.copy(alpha = .14f) else ChipFill)
                    .clickable { onSelect(mode) }
                    .padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(icon, null, tint = if (isSelected) DeckA else Muted, modifier = Modifier.size(20.dp))
                Spacer(Modifier.height(6.dp))
                Text(
                    label,
                    color = if (isSelected) DeckA else TextMain,
                    fontSize = 12.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
internal fun Cover(
    track: Track,
    size: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
    corner: androidx.compose.ui.unit.Dp = 15.dp,
    dynamicEnabled: Boolean = false,
) {
    Box(
        modifier.size(size).clip(RoundedCornerShape(corner)).background(SurfaceHigh),
        contentAlignment = Alignment.Center
    ) {
        if (track.albumArtUri != null) {
            AsyncImage(model = track.albumArtUri, contentDescription = "专辑封面",
                contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(Icons.Rounded.MusicNote, null, tint = Muted, modifier = Modifier.size(size * .42f))
        }
        if (dynamicEnabled && size >= 180.dp) {
            DynamicCoverArt(track, Modifier.fillMaxSize(), enabled = true)
        }
    }
}

@Composable
internal fun DeckLine(color: Color, track: Track?, active: Boolean, bpmById: Map<Long, Int>, positionMs: () -> Long) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(SurfaceHigh)
                .then(if (active) Modifier.border(1.5.dp, color.copy(alpha = .9f), RoundedCornerShape(12.dp)) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            if (track?.albumArtUri != null) {
                AsyncImage(
                    model = track.albumArtUri,
                    contentDescription = "${track.title} 专辑封面",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(Icons.Rounded.MusicNote, null, tint = Muted, modifier = Modifier.size(24.dp))
            }
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(track?.title ?: "空闲", color = TextMain, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(track?.artist ?: "等待下一首", color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(time(positionMs()), color = color.copy(alpha = .8f), fontSize = 10.sp)
        }
        track?.let { bpmById[it.id]?.let { bpm -> Text("$bpm BPM", color = Muted, fontSize = 10.sp) } }
    }
}

internal fun time(ms: Long): String {
    val s = ms.coerceAtLeast(0L) / 1000L
    return "%d:%02d".format(s / 60, s % 60)
}

@Composable
internal fun SpringPressActionButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.90f else 1f,
        animationSpec = spring(dampingRatio = 0.52f, stiffness = Spring.StiffnessMedium),
        label = "spring-press-action",
    )
    Box(
        modifier.graphicsLayer { scaleX = scale; scaleY = scale }
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

@Composable
internal fun PlaylistCover(playlist: UserPlaylist, tracks: List<Track>, size: androidx.compose.ui.unit.Dp) {
    val covers = playlist.trackIds.mapNotNull { id -> tracks.firstOrNull { it.id == id }?.albumArtUri }
    Box(Modifier.size(size).clip(RoundedCornerShape(14.dp)).background(SurfaceHigh)) {
        if (covers.isEmpty()) {
            Icon(Icons.Rounded.QueueMusic, null, tint = Muted, modifier = Modifier.align(Alignment.Center).size(size * .42f))
        } else {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.weight(1f)) {
                    PlaylistCoverCell(covers.getOrNull(0), Modifier.weight(1f).fillMaxHeight())
                    PlaylistCoverCell(covers.getOrNull(1), Modifier.weight(1f).fillMaxHeight())
                }
                Row(Modifier.weight(1f)) {
                    PlaylistCoverCell(covers.getOrNull(2), Modifier.weight(1f).fillMaxHeight())
                    PlaylistCoverCell(covers.getOrNull(3), Modifier.weight(1f).fillMaxHeight())
                }
            }
        }
    }
}

@Composable
internal fun PlaylistCoverCell(uri: android.net.Uri?, modifier: Modifier) {
    Box(modifier.background(SurfaceHigh), contentAlignment = Alignment.Center) {
        if (uri != null) AsyncImage(model = uri, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        else Icon(Icons.Rounded.MusicNote, null, tint = Muted.copy(alpha = .5f), modifier = Modifier.size(18.dp))
    }
}


/** 深色扁平风的圆形返回/关闭按钮：近黑底 + 细描边，对应参考图左上角的返回键。 */
@Composable
internal fun FlatCircleButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: androidx.compose.ui.unit.Dp = 48.dp,
) {
    Box(
        modifier.size(size)
            .clip(CircleShape)
            .background(LocalSonicPalette.current.glassSolid, CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription, tint = TextMain, modifier = Modifier.size(size * .5f))
    }
}

/** 设置卡片标题：图标 + 文字。 */
@Composable
internal fun SettingsTitle(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
    Row(Modifier.padding(bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = DeckA, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(12.dp))
        Text(text, color = TextMain, fontSize = 15.sp, fontWeight = FontWeight.Medium)
    }
}

/** 播放页大面板：与底部栏胶囊同一套液态玻璃，不叠任何主题底色或描边，深浅色一致。 */
@Composable
internal fun DockGlassPanel(hazeState: dev.chrisbanes.haze.HazeState, content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxWidth().liquidGlassFrame(RoundedCornerShape(22.dp))) {
        // 大面板关闭边缘镜面反射，否则四角会出现斜向折痕
        LiquidGlassBackdrop(hazeState, SonicLiquidGlassHazeStyle, cornerRadius = 22.dp, refraction = 14.dp, animated = false, reflect = 0f)
        Column(Modifier.padding(16.dp), content = content)
    }
}
