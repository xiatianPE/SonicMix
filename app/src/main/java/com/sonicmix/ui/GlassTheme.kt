package com.sonicmix.ui

import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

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
internal data class SonicPalette(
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

private fun SonicPalette.withSystemColors(system: ColorScheme): SonicPalette = copy(
    accentA = system.primary,
    accentB = system.tertiary,
    orbA = system.primary,
    orbB = system.tertiary,
    orbC = system.secondary,
)

@Composable
/**
 * @param forceLight 没有音乐状态（还没有选中任何歌曲）时为 true：整套界面（文字、状态栏图标、玻璃材质）
 *                   统一切到浅色，配合 [ambientBackground] 的 idle 模式呈现「高级白」。
 */
internal fun SonicTheme(mode: ThemeMode, forceLight: Boolean = false, content: @Composable () -> Unit) {
    val dark = if (forceLight) false else when (mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val context = LocalContext.current
    // Android 12+：强调色与主页光效取自系统主题色（Material You）；更低版本沿用品牌粉青色
    val palette = remember(dark, context) {
        val base = if (dark) DarkPalette else LightPalette
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            base.withSystemColors(if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context))
        } else base
    }
    val activity = context as? ComponentActivity
    // 状态栏/导航栏图标颜色跟随主题：浅色模式用深色图标，深色模式用浅色图标
    LaunchedEffect(dark, activity) {
        val transparent = android.graphics.Color.TRANSPARENT
        val style = if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent)
        activity?.enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        // 透明系统栏应直接显示 Compose 背景；关闭 Android 10+ 自动添加的对比度遮罩，
        // 否则部分 ROM 会给状态栏叠加一层偏色 scrim，导致它与播放页专辑流光背景不一致。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            activity?.window?.let { window ->
                window.isStatusBarContrastEnforced = false
                window.isNavigationBarContrastEnforced = false
            }
        }
    }
    CompositionLocalProvider(LocalSonicPalette provides palette) {
        MaterialTheme(colorScheme = palette.toColorScheme()) {
            CompositionLocalProvider(LocalContentColor provides palette.textMain) {
                content()
            }
        }
    }
}

/** 流光里的一团光：围绕 (cx, cy) 沿李萨如曲线漂移，频率取整数，循环时首尾无缝衔接。 */
private class FlowOrb(
    val cx: Float, val cy: Float,
    val ax: Float, val ay: Float,
    val kx: Int, val ky: Int,
    val px: Float, val py: Float,
    val radius: Float, val alpha: Float,
)

private val FlowOrbs = listOf(
    FlowOrb(.22f, .16f, .34f, .22f, 1, 1, .00f, .25f, .95f, .80f),
    FlowOrb(.82f, .30f, .26f, .28f, 1, 2, .30f, .00f, .90f, .76f),
    FlowOrb(.26f, .72f, .34f, .24f, 2, 1, .55f, .10f, .98f, .72f),
    FlowOrb(.80f, .86f, .28f, .24f, 1, 1, .80f, .60f, .85f, .68f),
    FlowOrb(.50f, .48f, .30f, .30f, 1, 1, .15f, .65f, .70f, .58f),
    FlowOrb(.12f, .50f, .30f, .26f, 2, 1, .40f, .20f, .75f, .62f),
    FlowOrb(.90f, .62f, .24f, .30f, 1, 2, .70f, .35f, .78f, .62f),
)

private const val FLOW_PERIOD_MS = 14_000L

/** 所有流光背景共用同一个时钟：主页、设置页、播放列表页在同一时刻的光团位置完全一致，页面切换时不会出现“断层”。 */
private fun flowClockPhase(): Float =
    (android.os.SystemClock.uptimeMillis() % FLOW_PERIOD_MS).toFloat() / FLOW_PERIOD_MS

@Composable
private fun rememberFlowPhase(animate: Boolean): State<Float>? {
    if (!animate) return null
    val phase = remember { mutableFloatStateOf(flowClockPhase()) }
    LaunchedEffect(Unit) {
        while (true) withFrameNanos { phase.floatValue = flowClockPhase() }
    }
    return phase
}

/**
 * 苹果式流光底景：几团大面积、柔边的彩色光在背景里缓慢漂移、呼吸、交融。
 *
 * - [tintA]/[tintB]/[tintC] 为空时使用当前主题的系统主题色；传入封面取色则光随歌曲变色。
 * - [idle] 为 true（没有音乐状态）时不画彩色光，而是呈现「高级白」：珍珠白底 + 极淡的冷暖柔光。
 * - [animate] 为 false 时停在当前位置，且不再触发重绘（被其它页面盖住或用户关闭动效时省电）。
 * - 相位与颜色都在绘制阶段读取：流动期间只重绘、不重组。
 */
@Composable
internal fun Modifier.ambientBackground(
    tintA: State<Color>? = null,
    tintB: State<Color>? = null,
    tintC: State<Color>? = null,
    animate: Boolean = true,
    strength: Float = 1f,
    extras: State<List<Color>>? = null,
    idle: Boolean = false,
): Modifier {
    val p = LocalSonicPalette.current
    val phase = rememberFlowPhase(animate)
    val frozen = remember { floatArrayOf(flowClockPhase()) }
    return drawBehind {
        val t = if (phase != null) phase.value.also { frozen[0] = it } else frozen[0]
        if (idle) {
            drawPremiumWhite(t)
            return@drawBehind
        }
        drawRect(p.background)
        val w = size.width
        val h = size.height
        val r = maxOf(w, h)
        val a = vividTint(tintA?.value ?: p.orbA, p.dark)
        val b = vividTint(tintB?.value ?: p.orbB, p.dark)
        val c = vividTint(tintC?.value ?: p.orbC, p.dark)
        val tau = (2.0 * PI).toFloat()
        val gain = if (p.dark) 1.35f else 1.2f
        // 深色模式用“滤色”叠加：光团重叠处越叠越亮，黑底上颜色更鲜明；浅色模式用常规叠加
        val blend = if (p.dark) BlendMode.Screen else BlendMode.SrcOver
        // 底色先铺一层淡淡的主题色渐变，避免光团之间露出大块纯黑/纯灰
        drawRect(Brush.verticalGradient(listOf(a.copy(alpha = if (p.dark) .30f else .20f), c.copy(alpha = if (p.dark) .24f else .16f))))
        val ex = extras?.value?.takeIf { it.size >= 3 }?.map { vividTint(it, p.dark) }
        // 有封面额外色时：相邻光团色相错开，7 团光至少用上 6 种颜色；否则沿用主题色的混合
        val cols = if (ex != null) listOf(a, ex[0], b, ex[1], c, ex[2], lerp(ex[0], ex[2], .5f))
                   else listOf(a, b, c, lerp(a, b, .5f), lerp(b, c, .5f), lerp(a, c, .5f), a)
        FlowOrbs.forEachIndexed { i, o ->
            val color = cols[i % cols.size]
            val x = w * (o.cx + o.ax * sin(tau * (o.kx * t + o.px)))
            val y = h * (o.cy + o.ay * sin(tau * (o.ky * t + o.py)))
            val breathe = 1f + .08f * sin(tau * (2f * t + o.px))
            drawOrb(color, Offset(x, y), r * o.radius * breathe, (o.alpha * strength * gain).coerceAtMost(.96f), blend)
        }
        // 斜向光带：沿对角线缓慢扫过整个界面，是“流光”最直观的部分
        val sweep = (t % 1f) * 1.8f - .4f
        val bandCenter = Offset(w * sweep, h * (1f - sweep))
        val bandHalf = r * .55f
        val bandColor = lerp(a, Color.White, if (p.dark) .30f else .55f)
        val bandAlpha = (if (p.dark) .42f else .46f) * strength.coerceAtMost(1.3f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(bandColor.copy(alpha = bandAlpha), bandColor.copy(alpha = bandAlpha * .35f), Color.Transparent),
                center = bandCenter,
                radius = bandHalf,
            ),
            radius = bandHalf,
            center = bandCenter,
            blendMode = blend,
        )
    }
}

/** 把封面取色统一调成“鲜明”：保证足够的饱和度，亮度落在既不发黑也不发白的区间；近乎灰色的颜色保持中性。 */
private fun vividTint(color: Color, dark: Boolean): Color {
    val hsl = FloatArray(3)
    androidx.core.graphics.ColorUtils.colorToHSL(color.toArgb(), hsl)
    if (hsl[1] > .08f) hsl[1] = hsl[1].coerceIn(.62f, .98f)
    hsl[2] = hsl[2].coerceIn(if (dark) .50f else .52f, if (dark) .66f else .68f)
    return Color(androidx.core.graphics.ColorUtils.HSLToColor(hsl))
}

/** 「高级白」：珍珠白底，叠几团极淡的冷蓝 / 粉雾 / 薄荷光斑缓慢漂移，再扫过一道高光——干净、通透、有质感，但不带任何鲜艳色。 */
private fun DrawScope.drawPremiumWhite(t: Float) {
    val w = size.width
    val h = size.height
    val r = maxOf(w, h)
    val tau = (2.0 * PI).toFloat()
    drawRect(Brush.verticalGradient(listOf(Color(0xFFFFFFFF), Color(0xFFF6F7FC), Color(0xFFFCFCFE))))
    drawOrb(Color(0xFFD9E2F7), Offset(w * (.88f + .06f * sin(tau * t)), h * (.16f + .05f * sin(tau * (t + .25f)))), r * .78f, .60f)
    drawOrb(Color(0xFFF2E3F1), Offset(w * (.10f + .06f * sin(tau * (t + .50f))), h * (.80f + .05f * sin(tau * (t + .10f)))), r * .82f, .58f)
    drawOrb(Color(0xFFDDF0EF), Offset(w * (.55f + .08f * sin(tau * (t + .75f))), h * (.52f + .06f * sin(tau * (2f * t)))), r * .60f, .40f)
    val sweep = (t % 1f) * 1.8f - .4f
    val center = Offset(w * sweep, h * (1f - sweep))
    val half = r * .50f
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(Color.White.copy(alpha = .95f), Color.White.copy(alpha = .30f), Color.Transparent),
            center = center,
            radius = half,
        ),
        radius = half,
        center = center,
    )
}

private fun DrawScope.drawOrb(color: Color, center: Offset, radius: Float, alpha: Float, blend: BlendMode = BlendMode.SrcOver) {
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(color.copy(alpha = alpha), color.copy(alpha = alpha * .62f), color.copy(alpha = alpha * .22f), Color.Transparent),
            center = center,
            radius = radius,
        ),
        radius = radius,
        center = center,
        blendMode = blend,
    )
}

/**
 * 让滚动内容在状态栏区域内渐隐，而不是在状态栏下沿被“一刀切”裁断。
 * 内容可以一直滚到屏幕顶端（真正的沉浸式），进入状态栏时逐渐透明，状态栏与页面背景浑然一体。
 * 必须放在 verticalScroll / LazyColumn 之前（外层），这样遮罩作用在视口而不是随内容滚动。
 */
@Composable
internal fun Modifier.statusBarFade(extra: Dp = 14.dp): Modifier {
    val topPx = with(LocalDensity.current) { WindowInsets.statusBars.asPaddingValues().calculateTopPadding().toPx() }
    val extraPx = with(LocalDensity.current) { extra.toPx() }
    if (topPx <= 0f) return this
    return this
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val end = topPx + extraPx
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(Color.Transparent, Color.Black),
                    startY = topPx * .45f,
                    endY = end,
                ),
                size = Size(size.width, end),
                blendMode = BlendMode.DstIn,
            )
        }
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


/**
 * 液态玻璃：高通透、带专辑色的凸面玻璃，用于底部悬浮播放胶囊。
 * 与明/暗主题无关（颜色统一取自专辑色），材质自上而下叠出：
 *  1. 专辑色横向渐变（低不透明度，下方内容仍然能透出来）；
 *  2. 纵向“凸面”光泽：顶部提亮、底部压暗；
 *  3. 顶部一条镜面高光；
 *  4. 斜向高光描边 + 柔和彩色投影。
 */
internal fun Modifier.liquidGlass(
    shape: Shape,
    tintA: Color,
    tintB: Color,
    elevation: Dp = 18.dp,
): Modifier = this
    .shadow(elevation, shape, clip = false, ambientColor = tintA.copy(alpha = .55f), spotColor = tintA.copy(alpha = .55f))
    .clip(shape)
    .background(Brush.horizontalGradient(listOf(tintA.copy(alpha = .58f), tintB.copy(alpha = .50f))), shape)
    .background(
        Brush.verticalGradient(
            listOf(Color.White.copy(alpha = .30f), Color.White.copy(alpha = .04f), Color.Black.copy(alpha = .16f)),
        ),
        shape,
    )
    .drawBehind {
        val h = size.height
        val inset = h * .30f
        drawRoundRect(
            brush = Brush.horizontalGradient(
                listOf(Color.Transparent, Color.White.copy(alpha = .55f), Color.White.copy(alpha = .20f), Color.Transparent),
            ),
            topLeft = Offset(inset, 2.5.dp.toPx()),
            size = androidx.compose.ui.geometry.Size(size.width - inset * 2, 2.dp.toPx()),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(1.dp.toPx()),
        )
    }
    .border(
        1.dp,
        Brush.linearGradient(listOf(Color.White.copy(alpha = .75f), Color.White.copy(alpha = .08f), Color.White.copy(alpha = .38f))),
        shape,
    )
