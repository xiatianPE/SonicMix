package com.sonicmix.ui

import android.os.Build
import android.graphics.Paint as AndroidPaint
import android.graphics.BitmapShader
import android.graphics.RuntimeShader
import android.graphics.Shader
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
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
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

/** 流光背景的播放范围：仅播放页（含歌词页）/ 总是 / 关闭。 */
enum class FlowMode(val key: String, val label: String, val caption: String) {
    PLAYER_ONLY("player", "仅播放页", "播放页与歌词页流动"),
    ALWAYS("always", "总是", "所有页面都流动"),
    OFF("off", "关闭", "纯色底：浅色为灰白，深色为黑");

    /** 曲库、设置、歌单等普通页面是否让流光动起来。 */
    val animatesOnHome: Boolean get() = this == ALWAYS
    /** 播放页、歌词页是否让流光动起来。 */
    val animatesOnPlayer: Boolean get() = this != OFF

    companion object {
        fun load(prefs: android.content.SharedPreferences): FlowMode {
            prefs.getString("flow_mode", null)?.let { saved ->
                values().firstOrNull { it.key == saved }?.let { return it }
            }
            // 兼容旧版本的开关：开 = 总是，关 = 关闭
            return if (prefs.getBoolean("flow_motion", true)) ALWAYS else OFF
        }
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
    background = Color(0xFFF2F2F7),
    textMain = Color(0xFF14141A),
    textMuted = Color(0xFF6C6C78),
    accentA = Color(0xFFE5457A),
    accentB = Color(0xFF0FA9A1),
    glassTop = Color(0xCCFFFFFF),
    glassBottom = Color(0x85FFFFFF),
    glassSolid = Color(0xEBFFFFFF),
    rowFill = Color(0x94FFFFFF),
    borderStart = Color(0x14000000),
    borderEnd = Color(0x24000000),
    hairline = Color(0x1A000000),
    chipFill = Color(0x0F1B1B2F),
    shadow = Color(0x331B2038),
    playButton = Color(0xFF14141A),
    onPlayButton = Color.White,
    danger = Color(0xFFE5484D),
    menuSurface = Color(0xEBFFFFFF),
    orbA = Color(0xFFFF668C),
    orbB = Color(0xFF61E4DE),
    orbC = Color(0xFF9D8CFF),
)

private val DarkPalette = SonicPalette(
    dark = true,
    // 深色模式以纯黑作为画布，面板采用参考图中的炭灰色，而不是蓝灰半透明层。
    background = Color(0xFF000000),
    textMain = Color(0xFFF4F4F5),
    textMuted = Color(0xFFA6A6AA),
    accentA = Color(0xFFFF668C),
    accentB = Color(0xFF61E4DE),
    glassTop = Color(0xFF1B1B1B),
    glassBottom = Color(0xFF181818),
    glassSolid = Color(0xFF191919),
    rowFill = Color(0xFF191919),
    borderStart = Color(0xFF292929),
    borderEnd = Color(0xFF202020),
    hairline = Color(0xFF292929),
    chipFill = Color(0xFF252525),
    shadow = Color(0x99000000),
    playButton = Color.White,
    onPlayButton = Color(0xFF101010),
    danger = Color(0xFFFF7B86),
    menuSurface = Color(0xFF191919),
    orbA = Color(0xFFFF668C),
    orbB = Color(0xFF61E4DE),
    orbC = Color(0xFF7A5CFF),
)

// 用 compositionLocalOf：每个读到颜色的地方单独订阅，切换深浅色时不会漏刷新
internal val LocalSonicPalette = compositionLocalOf { DarkPalette }

/** 流光「关闭」时为 true：所有页面只保留纯色底（浅色=白，深色=深色），不再绘制任何流光。 */
internal val LocalFlatBackground = staticCompositionLocalOf { false }

/** 当前歌曲的模糊封面底图；为 null 时回退到色块流光。 */
internal val LocalArtworkBackdrop = staticCompositionLocalOf<ImageBitmap?> { null }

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
internal fun SonicTheme(mode: ThemeMode, forceLight: Boolean = false, backdrop: ImageBitmap? = null, flatBackground: Boolean = false, content: @Composable () -> Unit) {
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
    CompositionLocalProvider(LocalSonicPalette provides palette, LocalFlatBackground provides flatBackground) {
        MaterialTheme(colorScheme = palette.toColorScheme()) {
            CompositionLocalProvider(LocalContentColor provides palette.textMain, LocalArtworkBackdrop provides backdrop) {
                content()
            }
        }
    }
}

/** 流光里的一团色块：围绕 (cx, cy) 沿李萨如曲线缓慢漂移，频率取整数，循环首尾无缝衔接。 */
private class FlowOrb(
    val cx: Float, val cy: Float,
    val ax: Float, val ay: Float,
    val kx: Int, val ky: Int,
    val px: Float, val py: Float,
    val radius: Float, val alpha: Float,
)

// 色块数量少、半径大、边缘极柔：靠大面积的相互渗透产生“晕染”感，而不是一颗颗发光的球。
private val FlowOrbs = listOf(
    FlowOrb(.20f, .18f, .30f, .20f, 1, 1, .00f, .25f, 1.10f, .85f),
    FlowOrb(.82f, .28f, .26f, .24f, 1, 2, .30f, .00f, 1.05f, .80f),
    FlowOrb(.28f, .74f, .32f, .22f, 2, 1, .55f, .10f, 1.15f, .78f),
    FlowOrb(.80f, .84f, .26f, .22f, 1, 1, .80f, .60f, 1.00f, .72f),
    FlowOrb(.52f, .50f, .28f, .26f, 1, 1, .15f, .65f, .95f, .62f),
)


/**
 * Android 13+ AGSL flow field. Unlike independent radial blobs, this evaluates a
 * continuously warped color field so neighboring hues melt into each other.
 * Older Android versions keep the Compose blob renderer below as a fallback.
 */
private const val FLOW_FIELD_SHADER = """
uniform float2 uResolution;
uniform float uTime;
uniform float4 uColorA;
uniform float4 uColorB;
uniform float4 uColorC;
uniform float4 uColorD;
uniform float4 uColorE;
uniform float uDark;

float blob(float2 p, float2 center, float radius) {
    float d = length(p - center);
    return exp(-d * d / (radius * radius));
}

half4 main(float2 fragCoord) {
    float2 uv = fragCoord / uResolution;
    float aspect = uResolution.x / max(uResolution.y, 1.0);
    float2 p = float2((uv.x - 0.5) * aspect, uv.y - 0.5);
    float t = uTime;

    // Two low-frequency warp layers create slow, organic edge movement.
    float2 warp = float2(
        sin(p.y * 6.2 + t * 0.72) + 0.58 * sin(p.x * 3.8 - t * 0.43),
        cos(p.x * 5.0 - t * 0.58) + 0.52 * sin(p.y * 4.4 + t * 0.51)
    );
    p += warp * 0.095;

    float2 c0 = float2(-0.30 + 0.18 * sin(t * 0.42), -0.20 + 0.18 * cos(t * 0.31));
    float2 c1 = float2( 0.31 + 0.19 * cos(t * 0.34 + 1.1), -0.15 + 0.20 * sin(t * 0.29));
    float2 c2 = float2(-0.24 + 0.22 * cos(t * 0.27 + 2.0),  0.27 + 0.16 * sin(t * 0.38));
    float2 c3 = float2( 0.30 + 0.16 * sin(t * 0.31 + 2.4),  0.28 + 0.18 * cos(t * 0.25));
    float2 c4 = float2( 0.00 + 0.13 * sin(t * 0.22 + 0.7),  0.02 + 0.14 * cos(t * 0.33));

    // 更集中的色域权重，避免五种专辑色过度混合成一片灰/单色。
    float w0 = pow(blob(p, c0, 0.43), 1.65);
    float w1 = pow(blob(p, c1, 0.45), 1.65);
    float w2 = pow(blob(p, c2, 0.46), 1.65);
    float w3 = pow(blob(p, c3, 0.44), 1.65);
    float w4 = pow(blob(p, c4, 0.48), 1.65);
    float total = max(w0 + w1 + w2 + w3 + w4, 0.0001);
    float4 color = (uColorA * w0 + uColorB * w1 + uColorC * w2 +
                    uColorD * w3 + uColorE * w4) / total;

    float haze = smoothstep(0.025, 0.90, total);
    float3 base = mix(float3(0.965, 0.966, 0.978), float3(0.012, 0.012, 0.018), uDark);
    float intensity = mix(0.78, 0.88, uDark);
    float3 rgb = mix(base, color.rgb, haze * intensity);
    return half4(half3(rgb), 1.0);
}
"""

private fun setShaderColor(shader: RuntimeShader, name: String, color: Color) {
    shader.setFloatUniform(
        name,
        color.red,
        color.green,
        color.blue,
        color.alpha,
    )
}

private const val FLOW_PERIOD_MS = 16_000L
/** 流光相位最小更新间隔；改成 33_000_000L 约为 30fps，更省电。 */
private const val FLOW_MIN_FRAME_INTERVAL_NS = 16_000_000L

/** 所有流光背景共用同一个时钟：页面切换时光团位置一致，不会断层。 */
private fun flowClockPhase(pausedMs: Long = 0L): Float =
    ((android.os.SystemClock.uptimeMillis() - pausedMs) % FLOW_PERIOD_MS).toFloat() / FLOW_PERIOD_MS

/** 背景因“暂停”而累计停掉的毫秒数：恢复时从停下的位置接着流，不会因墙钟前进而突然跳位。 */
private class FlowPause { var offsetMs = 0L }

@Composable
private fun rememberFlowPhase(animate: Boolean, pause: FlowPause, pauseWhen: (() -> Boolean)?): State<Float>? {
    if (!animate) return null
    val phase = remember { mutableFloatStateOf(flowClockPhase(pause.offsetMs)) }
    val pauseWhenState = rememberUpdatedState(pauseWhen)
    LaunchedEffect(Unit) {
        var lastNanos = 0L
        var holdUntil = 0L
        var lastWrite = 0L
        while (true) withFrameNanos { now ->
            val dt = if (lastNanos == 0L) 0L else now - lastNanos
            lastNanos = now
            // 滚动期间暂停；停止后再等 180 ms 才恢复，避免手指一抬就闪回动画。
            if (pauseWhenState.value?.invoke() == true) holdUntil = now + 180_000_000L
            if (now < holdUntil) pause.offsetMs += dt / 1_000_000L   // 不写 phase：背景不重绘，GPU 腾给滚动
            // 流光漂移很慢：120Hz 屏上把重绘限到约 60fps，背景着色器和 Haze 重新模糊的负担减半；60Hz 屏不受影响。
            else if (now - lastWrite >= FLOW_MIN_FRAME_INTERVAL_NS) {
                lastWrite = now
                phase.floatValue = flowClockPhase(pause.offsetMs)
            }
        }
    }
    return phase
}

/**
 * 苹果式流光底景：大面积柔和色块缓慢漂移、相互晕染。
 *
 * - [tintA]/[tintB]/[tintC] 为空时使用当前主题色；传入封面取色则随歌曲变色。
 * - [idle] 为 true（没有音乐状态）时呈现「高级白」：近乎纯白，只有极淡的雾色缓慢变化。
 * - [animate] 为 false 时停在当前位置，不再重绘，省电。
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
    plain: Boolean = false,
    /** 返回 true 时暂停流动（例如列表正在滚动）；暂停期间背景不重绘，恢复后从原位置接着流。 */
    pauseWhen: (() -> Boolean)? = null,
): Modifier {
    val p = LocalSonicPalette.current
    val flat = LocalFlatBackground.current || plain
    val flowPause = remember { FlowPause() }
    val phase = rememberFlowPhase(animate && !flat, flowPause, pauseWhen)
    val frozen = remember { floatArrayOf(flowClockPhase()) }
    // RuntimeShader is available from API 33. The existing DrawScope renderer remains
    // the API 29–32 fallback and is also used when a device cannot create the shader.
    val flowShader = remember {
        if (Build.VERSION.SDK_INT >= 33) runCatching { RuntimeShader(FLOW_FIELD_SHADER) }.getOrNull()
        else null
    }
    val shaderPaint = remember { AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG) }
    // 封面流光（苹果式）：直接拿封面小图做多层旋转/扭曲采样。API 33+ 走 AGSL，其余走 Canvas 叠层。
    val artShader = remember {
        if (Build.VERSION.SDK_INT >= 33) runCatching { RuntimeShader(FLOW_ART_SHADER) }.getOrNull()
        else null
    }
    val artPaint = remember { AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG) }
    val slotA = remember { ArtShaderSlot() }
    val slotB = remember { ArtShaderSlot() }
    val frozenSec = remember { floatArrayOf(flowClockSeconds()) }
    val vivid = remember { Array(5) { VividTintSlot() } }
    return drawBehind {
        if (flat) {
            drawRect(p.background)
            return@drawBehind
        }
        val t = if (phase != null) phase.value.also { frozen[0] = it } else frozen[0]
        val ts = if (phase != null) flowClockSeconds(flowPause.offsetMs).also { frozenSec[0] = it } else frozenSec[0]
        if (idle) {
            drawIdleWhite(t)
            return@drawBehind
        }
        val artTo = FlowArt.to
        if (artTo != null) {
            val artFrom = FlowArt.from ?: artTo
            val mixV = FlowArt.mix.value
            if (artShader != null) {
                artShader.setInputShader("uArtA", slotA.shaderFor(artFrom))
                artShader.setInputShader("uArtB", slotB.shaderFor(artTo))
                artShader.setFloatUniform("uResolution", size.width, size.height)
                artShader.setFloatUniform("uArtSize", artTo.width.toFloat(), artTo.height.toFloat())
                artShader.setFloatUniform("uTime", ts)
                artShader.setFloatUniform("uMix", mixV)
                artShader.setFloatUniform("uDark", if (p.dark) 1f else 0f)
                artPaint.shader = artShader
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height, artPaint)
                }
            } else {
                drawArtFallback(artFrom, artTo, mixV, ts, p.dark)
                drawRect(p.background.copy(alpha = .45f))
            }
            return@drawBehind
        }
        val w = size.width
        val h = size.height
        val r = maxOf(w, h)
        val tau = (2.0 * PI).toFloat()
        // 逐帧绘制路径：取色只在封面颜色真正变化时才重算（vividTint 要分配数组并做 HSL 转换），
        // 其余帧直接读缓存，避免 60/120 fps 下每秒数百次的小对象分配与 GC 抖动。
        val dark = p.dark
        val a = vivid[0].get(tintA?.value ?: p.orbA, dark)
        val b = vivid[1].get(tintB?.value ?: p.orbB, dark)
        val c = vivid[2].get(tintC?.value ?: p.orbC, dark)
        val exList = extras?.value?.takeIf { it.size >= 3 }
        val hasEx = exList != null
        val e0 = if (hasEx) vivid[3].get(exList!![0], dark) else Color.Unspecified
        val e1 = if (hasEx) vivid[4].get(exList!![1], dark) else Color.Unspecified
        // 五个色位：有三枚副色时为 a, e0, b, e1, c；否则为 a, b, c, (a+b)/2, (b+c)/2
        val cB = if (hasEx) e0 else b
        val cC = if (hasEx) b else c
        val cD = if (hasEx) e1 else lerp(a, b, .5f)
        val cE = if (hasEx) c else lerp(b, c, .5f)
        if (flowShader != null) {
            flowShader.setFloatUniform("uResolution", w, h)
            flowShader.setFloatUniform("uTime", t * (2f * PI.toFloat()))
            setShaderColor(flowShader, "uColorA", a)
            setShaderColor(flowShader, "uColorB", cB)
            setShaderColor(flowShader, "uColorC", cC)
            setShaderColor(flowShader, "uColorD", cD)
            setShaderColor(flowShader, "uColorE", cE)
            flowShader.setFloatUniform("uDark", if (p.dark) 1f else 0f)
            shaderPaint.shader = flowShader
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawRect(0f, 0f, w, h, shaderPaint)
            }
            return@drawBehind
        }
        val cols = listOf(a, cB, cC, cD, cE)
        // 底色：深色模式用近黑，浅色模式用极浅的雾白，色块在上面晕染
        drawRect(if (p.dark) Color(0xFF060609) else Color(0xFFF7F7FA))
        val blend = if (p.dark) BlendMode.Screen else BlendMode.SrcOver
        val gain = (if (p.dark) .75f else .60f) * strength.coerceAtMost(1.3f)
        FlowOrbs.forEachIndexed { i, o ->
            val x = w * (o.cx + o.ax * sin(tau * (o.kx * t + o.px)))
            val y = h * (o.cy + o.ay * sin(tau * (o.ky * t + o.py)))
            val breathe = 1f + .06f * sin(tau * (2f * t + o.px))
            softBlob(cols[i % cols.size], Offset(x, y), r * o.radius * breathe, (o.alpha * gain).coerceAtMost(.9f), blend)
        }
    }
}


/** 缓存封面小图对应的 BitmapShader（镜像平铺 + 线性过滤），避免每帧重建。 */
private class ArtShaderSlot {
    private var bmp: android.graphics.Bitmap? = null
    private var shader: BitmapShader? = null
    fun shaderFor(b: android.graphics.Bitmap): BitmapShader {
        val cached = shader
        if (cached != null && bmp === b) return cached
        return BitmapShader(b, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR).also {
            if (Build.VERSION.SDK_INT >= 33) it.filterMode = BitmapShader.FILTER_MODE_LINEAR
            bmp = b
            shader = it
        }
    }
}

/** 流光时钟（秒）：周期取 2 小时，缓慢的运动不会出现 16 秒一次的循环跳变。 */
private fun flowClockSeconds(pausedMs: Long = 0L): Float =
    ((android.os.SystemClock.uptimeMillis() - pausedMs) % 7_200_000L) / 1000f

/**
 * 苹果式封面流光：三层不同缩放/旋转速度的封面小图，叠加缓慢的域扭曲，
 * 再提升饱和度；深色主题压暗、浅色主题提亮，保证文字可读。
 * 两张封面（uArtA → uArtB）用 uMix 交叉过渡，切歌时颜色是“流”过去的而不是突变。
 */
private const val FLOW_ART_SHADER = """
uniform shader uArtA;
uniform shader uArtB;
uniform float2 uResolution;
uniform float2 uArtSize;
uniform float uTime;
uniform float uMix;
uniform float uDark;

float2 rot(float2 p, float a) {
    float s = sin(a);
    float c = cos(a);
    return float2(c * p.x - s * p.y, s * p.x + c * p.y);
}

float2 warpField(float2 p, float t) {
    return float2(
        sin(p.y * 2.3 + t * 0.31) + 0.5 * sin(p.y * 4.1 - t * 0.23 + p.x * 1.7),
        sin(p.x * 2.1 - t * 0.27) + 0.5 * sin(p.x * 3.7 + t * 0.19 + p.y * 1.3)
    );
}

float3 art(float2 uv) {
    float2 c = uv * uArtSize;
    float3 a = float3(uArtA.eval(c).rgb);
    float3 b = float3(uArtB.eval(c).rgb);
    return mix(a, b, uMix);
}

float hash12(float2 p) {
    float3 p3 = fract(float3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

half4 main(float2 fragCoord) {
    float2 uv = fragCoord / uResolution;
    float aspect = uResolution.x / max(uResolution.y, 1.0);
    float2 p = (uv - 0.5) * float2(aspect, 1.0);
    float t = uTime;

    float2 w1 = warpField(p, t);
    float2 w2 = warpField(p * 1.3 + 4.0, t * 0.8);
    float2 w3 = warpField(p * 0.8 + 9.0, t * 1.2);

    float2 q1 = rot(p, t * 0.045) * 0.90 + 0.5 + w1 * 0.13;
    float2 q2 = rot(p, -t * 0.062 + 1.3) * 1.40
        + float2(0.5 + 0.12 * sin(t * 0.09), 0.5 + 0.10 * cos(t * 0.07)) + w2 * 0.17;
    float2 q3 = rot(p, t * 0.033 + 2.4) * 0.65
        + float2(0.5, 0.5 + 0.12 * sin(t * 0.05)) + w3 * 0.11;

    float3 col = art(q1) * 0.46 + art(q2) * 0.32 + art(q3) * 0.22;

    float luma = dot(col, float3(0.299, 0.587, 0.114));
    col = clamp(mix(float3(luma), col, 1.7), 0.0, 1.0);

    float vignette = smoothstep(0.30, 0.95, length(p));
    float3 darkRgb = col * (0.80 - 0.18 * vignette) + 0.025;
    float3 lightRgb = mix(col, float3(1.0), 0.40 + 0.10 * vignette);
    // 限制背景亮度：深色模式不能太亮、浅色模式不能太暗，否则文字看不清
    float dl = dot(darkRgb, float3(0.299, 0.587, 0.114));
    darkRgb *= min(1.0, 0.28 / max(dl, 0.001));
    float ll = dot(lightRgb, float3(0.299, 0.587, 0.114));
    lightRgb = mix(lightRgb, float3(1.0), clamp((0.78 - ll) / max(1.0 - ll, 0.001), 0.0, 1.0));
    float3 rgb = mix(lightRgb, darkRgb, uDark);
    rgb += (hash12(fragCoord) - 0.5) / 255.0;
    return half4(half3(clamp(rgb, 0.0, 1.0)), 1.0);
}
"""

/** API 29–32 的封面流光：三层旋转缩放的封面小图叠加（双线性放大本身就是柔和的）。 */
private fun DrawScope.drawArtFallback(
    from: android.graphics.Bitmap,
    to: android.graphics.Bitmap,
    mixV: Float,
    ts: Float,
    dark: Boolean,
) {
    drawRect(if (dark) Color(0xFF060609) else Color(0xFFF7F7FA))
    val w = size.width
    val h = size.height
    val d = maxOf(w, h)
    val sat = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(1.5f) })
    fun layer(bmp: android.graphics.Bitmap, alpha: Float, scale: Float, speed: Float, phase: Float, ox: Float, oy: Float) {
        if (alpha <= 0.01f) return
        val side = (d * scale).toInt()
        val cx = w * (.5f + ox * sin(ts * .07f + phase))
        val cy = h * (.5f + oy * cos(ts * .05f + phase))
        rotate(degrees = ts * speed + phase * 57f, pivot = Offset(cx, cy)) {
            drawImage(
                bmp.asImageBitmap(),
                dstOffset = IntOffset((cx - side / 2f).toInt(), (cy - side / 2f).toInt()),
                dstSize = IntSize(side, side),
                alpha = alpha,
                colorFilter = sat,
                filterQuality = FilterQuality.Medium,
            )
        }
    }
    for ((bmp, k) in listOf(from to (1f - mixV), to to mixV)) {
        layer(bmp, k, 1.9f, 2.4f, 0f, .12f, .10f)
        layer(bmp, k * .75f, 1.4f, -3.1f, 2f, .15f, .12f)
        layer(bmp, k * .55f, 1.1f, 1.8f, 4f, .10f, .15f)
    }
    drawRect(if (dark) Color.Black.copy(alpha = .22f) else Color.White.copy(alpha = .38f))
}

/** [vividTint] 的单色位缓存：输入颜色和明暗没变就直接返回上次的结果。 */
private class VividTintSlot {
    private var src = Color.Unspecified
    private var darkTheme = false
    private var out = Color.Unspecified
    fun get(color: Color, dark: Boolean): Color {
        if (out == Color.Unspecified || color != src || dark != darkTheme) {
            src = color; darkTheme = dark; out = vividTint(color, dark)
        }
        return out
    }
}

/** 把封面取色统一调成鲜明但不刺眼：保证饱和度，亮度落在合适区间；近乎灰色的颜色保持中性。 */
private fun vividTint(color: Color, dark: Boolean): Color {
    val hsl = FloatArray(3)
    androidx.core.graphics.ColorUtils.colorToHSL(color.toArgb(), hsl)
    if (hsl[1] > .08f) hsl[1] = hsl[1].coerceIn(.55f, .95f)
    hsl[2] = hsl[2].coerceIn(if (dark) .50f else .58f, if (dark) .66f else .72f)
    return Color(androidx.core.graphics.ColorUtils.HSLToColor(hsl))
}

/**
 * 柔和色块：多级缓动衰减（而不是两三个停止点的线性渐变），边缘没有可见的圆形轮廓，
 * 这是“苹果式”晕染和普通径向渐变球最大的区别。
 */
private fun DrawScope.softBlob(color: Color, center: Offset, radius: Float, alpha: Float, blend: BlendMode) {
    drawCircle(
        brush = Brush.radialGradient(
            colorStops = arrayOf(
                0f to color.copy(alpha = alpha),
                .35f to color.copy(alpha = alpha * .72f),
                .60f to color.copy(alpha = alpha * .34f),
                .82f to color.copy(alpha = alpha * .09f),
                1f to color.copy(alpha = 0f),
            ),
            center = center,
            radius = radius,
        ),
        radius = radius,
        center = center,
        blendMode = blend,
    )
}

/** 「高级白」：近乎纯白，只有两团极淡的冷雾与暖雾缓慢呼吸，几乎察觉不到颜色，干净而有层次。 */
private fun DrawScope.drawIdleWhite(t: Float) {
    val w = size.width
    val h = size.height
    val r = maxOf(w, h)
    val tau = (2.0 * PI).toFloat()
    drawRect(Color.White)
    softBlob(Color(0xFFE6ECF8), Offset(w * (.85f + .04f * sin(tau * t)), h * (.12f + .03f * sin(tau * (t + .3f)))), r * .85f, .45f, BlendMode.SrcOver)
    softBlob(Color(0xFFF6EAF2), Offset(w * (.12f + .04f * sin(tau * (t + .6f))), h * (.86f + .03f * sin(tau * t))), r * .90f, .40f, BlendMode.SrcOver)
}

/**
 * 顶部系统区域 = 状态栏 ∪ 刘海/挖孔。
 * 沉浸式隐藏状态栏后 statusBars 的高度为 0，若只用它，内容会顶进刘海里；取并集后，
 * 状态栏可见时与原先完全一致，隐藏时仍会避开刘海。
 */
internal val TopSystemInsets: WindowInsets
    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    @Composable get() = WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top)

@Composable
internal fun Modifier.topBarsPadding(): Modifier = this.windowInsetsPadding(TopSystemInsets)

/**
 * 让滚动内容在状态栏区域内渐隐，而不是在状态栏下沿被“一刀切”裁断。
 * 内容可以一直滚到屏幕顶端（真正的沉浸式），进入状态栏时逐渐透明，状态栏与页面背景浑然一体。
 * 必须放在 verticalScroll / LazyColumn 之前（外层），这样遮罩作用在视口而不是随内容滚动。
 */
@Composable
internal fun Modifier.statusBarFade(extra: Dp = 14.dp): Modifier {
    val topPx = with(LocalDensity.current) { TopSystemInsets.asPaddingValues().calculateTopPadding().toPx() }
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
