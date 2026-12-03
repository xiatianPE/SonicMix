package com.sonicmix.ui

import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * SonicMix 统一视觉系统：白色为主的浅色模式 + 纯黑深色模式，所有页面共用同一套「毛玻璃」材质。
 *
 * 材质由四层叠出来：
 *  1. [ambientBackground] —— 柔和的环境光斑（随封面取色微调）作为被“模糊”的底景；
 *  2. 半透明渐变填充 —— 模拟磨砂玻璃的通透感；
 *  3. 斜向高光描边 —— 左上亮、右下暗，勾出玻璃边缘；
 *  4. 柔和投影 —— 让悬浮面板和底景分层。
 */
enum class ThemeMode {
    SYSTEM, LIGHT, DARK;

    companion object {
        fun fromName(name: String?): ThemeMode = values().firstOrNull { it.name == name } ?: SYSTEM
    }
}

@Immutable
internal class SonicPalette(
    val dark: Boolean,
    val background: Color,
    val textMain: Color,
    val textMuted: Color,
    val accentA: Color,
    val accentB: Color,
    /** 玻璃面板填充：上 → 下渐变 */
    val glassTop: Color,
    val glassBottom: Color,
    /** 需要盖住下方滚动内容时使用的“更不透明”的玻璃（搜索框等） */
    val glassSolid: Color,
    /** 列表行等大量重复元素使用的轻量玻璃（单色，省性能） */
    val rowFill: Color,
    val borderStart: Color,
    val borderEnd: Color,
    val hairline: Color,
    val chipFill: Color,
    val shadow: Color,
    val playButton: Color,
    val onPlayButton: Color,
    val danger: Color,
    /** 下拉菜单、对话框用的不透明表面色 */
    val menuSurface: Color,
    val orbA: Color,
    val orbB: Color,
    val orbC: Color,
)

private val LightPalette = SonicPalette(
    dark = false,
    background = Color(0xFFF3F4F9),
    textMain = Color(0xFF14141A),
    textMuted = Color(0xFF6C6C78),
    accentA = Color(0xFFE5457A),
    accentB = Color(0xFF0FA9A1),
    glassTop = Color(0xCCFFFFFF),
    glassBottom = Color(0x85FFFFFF),
    glassSolid = Color(0xEBFFFFFF),
    rowFill = Color(0x94FFFFFF),
    borderStart = Color(0xF2FFFFFF),
    borderEnd = Color(0x1F8A8FA8),
    hairline = Color(0x14000000),
    chipFill = Color(0x0F1B1B2F),
    shadow = Color(0x331B2038),
    playButton = Color(0xFF14141A),
    onPlayButton = Color.White,
    danger = Color(0xFFE5484D),
    menuSurface = Color(0xFFFAFAFD),
    orbA = Color(0xFFFF668C),
    orbB = Color(0xFF61E4DE),
    orbC = Color(0xFF9D8CFF),
)

private val DarkPalette = SonicPalette(
    dark = true,
    background = Color(0xFF050507),
    textMain = Color(0xFFF5F5F7),
    textMuted = Color(0xFF9B9BA8),
    accentA = Color(0xFFFF668C),
    accentB = Color(0xFF61E4DE),
    glassTop = Color(0x24FFFFFF),
    glassBottom = Color(0x0FFFFFFF),
    glassSolid = Color(0xE61A1A20),
    rowFill = Color(0x0EFFFFFF),
    borderStart = Color(0x47FFFFFF),
    borderEnd = Color(0x0DFFFFFF),
    hairline = Color(0x1AFFFFFF),
    chipFill = Color(0x14FFFFFF),
    shadow = Color(0x80000000),
    playButton = Color.White,
    onPlayButton = Color(0xFF101010),
    danger = Color(0xFFFF7B86),
    menuSurface = Color(0xFF1B1B21),
    orbA = Color(0xFFFF668C),
    orbB = Color(0xFF61E4DE),
    orbC = Color(0xFF7A5CFF),
)

internal val LocalSonicPalette = staticCompositionLocalOf { DarkPalette }

// 为了让页面代码保持简洁，沿用原来的颜色名；它们现在会随主题自动切换。
internal val Ink: Color @Composable get() = LocalSonicPalette.current.background
internal val SurfaceCard: Color @Composable get() = LocalSonicPalette.current.glassSolid
internal val SurfaceHigh: Color @Composable get() = LocalSonicPalette.current.chipFill
internal val DeckA: Color @Composable get() = LocalSonicPalette.current.accentA
internal val DeckB: Color @Composable get() = LocalSonicPalette.current.accentB
internal val TextMain: Color @Composable get() = LocalSonicPalette.current.textMain
internal val Muted: Color @Composable get() = LocalSonicPalette.current.textMuted
internal val Hairline: Color @Composable get() = LocalSonicPalette.current.hairline
internal val ChipFill: Color @Composable get() = LocalSonicPalette.current.chipFill
internal val GlassSolid: Color @Composable get() = LocalSonicPalette.current.glassSolid
internal val GlassShadow: Color @Composable get() = LocalSonicPalette.current.shadow
internal val MenuSurface: Color @Composable get() = LocalSonicPalette.current.menuSurface
internal val Danger: Color @Composable get() = LocalSonicPalette.current.danger
internal val PlayButton: Color @Composable get() = LocalSonicPalette.current.playButton
internal val OnPlayButton: Color @Composable get() = LocalSonicPalette.current.onPlayButton

private fun SonicPalette.toColorScheme() = if (dark) {
    darkColorScheme(
        primary = accentA,
        onPrimary = Color.White,
        secondary = accentB,
        onSecondary = Color(0xFF06201F),
        background = background,
        onBackground = textMain,
        surface = background,
        onSurface = textMain,
        surfaceVariant = Color(0xFF26262D),
        onSurfaceVariant = textMuted,
        outline = Color(0xFF5A5A66),
        outlineVariant = hairline,
        secondaryContainer = Color(0xFF34343C),
        onSecondaryContainer = textMain,
        surfaceContainer = menuSurface,
        surfaceContainerHigh = menuSurface,
        surfaceContainerHighest = Color(0xFF2A2A31),
    )
} else {
    lightColorScheme(
        primary = accentA,
        onPrimary = Color.White,
        secondary = accentB,
        onSecondary = Color.White,
        background = background,
        onBackground = textMain,
        surface = background,
        onSurface = textMain,
        surfaceVariant = Color(0xFFE6E7EF),
        onSurfaceVariant = textMuted,
        outline = Color(0xFFB8B9C6),
        outlineVariant = hairline,
        secondaryContainer = Color(0xFFE1E2EA),
        onSecondaryContainer = textMain,
        surfaceContainer = menuSurface,
        surfaceContainerHigh = menuSurface,
        surfaceContainerHighest = Color(0xFFE3E4EC),
    )
}

@Composable
internal fun SonicTheme(mode: ThemeMode, content: @Composable () -> Unit) {
    val dark = when (mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val palette = if (dark) DarkPalette else LightPalette
    val activity = LocalContext.current as? ComponentActivity
    // 状态栏/导航栏图标颜色跟随主题：浅色模式用深色图标，深色模式用浅色图标
    LaunchedEffect(dark, activity) {
        val transparent = android.graphics.Color.TRANSPARENT
        val style = if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent)
        activity?.enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }
    CompositionLocalProvider(LocalSonicPalette provides palette) {
        MaterialTheme(colorScheme = palette.toColorScheme()) {
            CompositionLocalProvider(LocalContentColor provides palette.textMain) {
                content()
            }
        }
    }
}

/**
 * 环境光底景：纯色底 + 三团柔和的色晕。色晕会随当前封面取色缓慢变化，
 * 颜色在绘制阶段读取，取色动画期间只重绘、不重组。
 */
@Composable
internal fun Modifier.ambientBackground(
    tintA: State<Color>? = null,
    tintB: State<Color>? = null,
): Modifier {
    val p = LocalSonicPalette.current
    return drawBehind {
        drawRect(p.background)
        val w = size.width
        val h = size.height
        val r = maxOf(w, h)
        val a = softTint(tintA?.value ?: p.orbA, p.dark)
        val b = softTint(tintB?.value ?: p.orbB, p.dark)
        val c = softTint(p.orbC, p.dark)
        drawOrb(a, Offset(w * .08f, h * .06f), r * .80f, if (p.dark) .30f else .38f)
        drawOrb(b, Offset(w * .98f, h * .52f), r * .78f, if (p.dark) .24f else .32f)
        drawOrb(c, Offset(w * .30f, h * 1.00f), r * .74f, if (p.dark) .20f else .26f)
    }
}

private fun softTint(color: Color, dark: Boolean): Color =
    lerp(color, Color.White, if (dark) .10f else .50f)

private fun DrawScope.drawOrb(color: Color, center: Offset, radius: Float, alpha: Float) {
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(color.copy(alpha = alpha), color.copy(alpha = alpha * .38f), Color.Transparent),
            center = center,
            radius = radius,
        ),
        radius = radius,
        center = center,
    )
}

/**
 * 毛玻璃材质。
 *
 * @param lite   列表行等大量重复元素用：单色填充 + 细描边，开销更小。
 * @param solid  需要遮住下方滚动内容时用：更不透明的玻璃。
 * @param tint   叠加一层强调色（例如当前播放行）。
 * @param elevation 悬浮面板的柔和投影。
 */
@Composable
internal fun Modifier.glass(
    shape: Shape = RoundedCornerShape(24.dp),
    elevation: Dp = 0.dp,
    lite: Boolean = false,
    solid: Boolean = false,
    tint: Color = Color.Unspecified,
): Modifier {
    val p = LocalSonicPalette.current
    var m: Modifier = this
    if (elevation > 0.dp) {
        m = m.shadow(elevation, shape, clip = false, ambientColor = p.shadow, spotColor = p.shadow)
    }
    m = m.clip(shape)
    m = when {
        lite -> m.background(p.rowFill, shape)
        solid -> m.background(p.glassSolid, shape)
        else -> m.background(Brush.verticalGradient(listOf(p.glassTop, p.glassBottom)), shape)
    }
    if (tint != Color.Unspecified) m = m.background(tint, shape)
    return if (lite) {
        m.border(1.dp, p.hairline, shape)
    } else {
        m.border(1.dp, Brush.linearGradient(listOf(p.borderStart, p.borderEnd)), shape)
    }
}

/** 圆形毛玻璃图标按钮：全应用统一的顶部操作按钮样式。 */
@Composable
internal fun GlassIconButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 42.dp,
    tint: Color = Color.Unspecified,
    enabled: Boolean = true,
) {
    val iconTint = if (tint == Color.Unspecified) TextMain else tint
    Box(
        modifier
            .size(size)
            .glass(CircleShape, lite = true)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription,
            tint = if (enabled) iconTint else iconTint.copy(alpha = .38f),
            modifier = Modifier.size(size * .5f),
        )
    }
}
