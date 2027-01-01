package com.sonicmix.ui

import androidx.compose.foundation.border
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.drawBehind
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.hazeEffect

/**
 * Screen-space liquid-glass capsule (AGSL, API 33+) —— 水滴质感版。
 *
 * "composable" 是 graphicsLayer 里被作用对象的内容（即 Haze 渲染出的、已做过高斯模糊的背景）。
 * 注意：RenderEffect 会在创建时快照 uniform，所以必须先 setFloatUniform，再 createRuntimeShaderEffect。
 *
 * 水滴立体感由四部分叠出来：
 *  1. 凸透镜折射：整体轻微放大 + 越靠边位移越大（带色散），像一颗水珠托着背景；
 *  2. 左上方的镜面高光（顶部一条柔和的长条光 + 左上一个小亮点）；
 *  3. 右下边缘的聚光带（光线穿过水滴后在对侧聚成的亮边 / caustic）；
 *  4. 底部与边缘轻微压暗，形成“厚度”。
 */
internal const val LiquidGlassAgsl = """
    uniform shader composable;
    uniform float2 resolution;
    uniform float cornerRadius;
    uniform float refraction;     // 边缘最大位移（px），建议 16~26
    uniform float edgeWidth;      // 折射带宽度（px），建议取高度的 0.5~0.6
    uniform float dispersion;     // RGB 通道分离距离（px），0 关闭
    uniform float lens;           // 整体放大（凸透镜），建议 0.03~0.07
    uniform float rimWidth;       // 描边光宽度（px）
    uniform float rimIntensity;   // 描边/高光整体强度，建议 0.4~0.7
    uniform float time;           // 秒，驱动水面波纹 / 焦散的缓慢流动
    uniform float reflectStrength; // 水面反射整体强度，0 关闭，1 默认
    uniform float edgeShade;       // 边缘压暗强度：浅色底靠它显出厚度

    float roundedRectDistance(float2 p, float2 halfSize, float radius) {
        float2 q = abs(p) - (halfSize - float2(radius));
        return length(max(q, float2(0.0))) +
               min(max(q.x, q.y), 0.0) - radius;
    }

    half4 main(float2 fragCoord) {
        float2 halfSize = resolution * 0.5;
        float2 p = fragCoord - halfSize;
        float sd = roundedRectDistance(p, halfSize, cornerRadius); // 内部为负

        // 有限差分求外法线
        float dx = roundedRectDistance(p + float2(1.0, 0.0), halfSize, cornerRadius) -
                   roundedRectDistance(p - float2(1.0, 0.0), halfSize, cornerRadius);
        float dy = roundedRectDistance(p + float2(0.0, 1.0), halfSize, cornerRadius) -
                   roundedRectDistance(p - float2(0.0, 1.0), halfSize, cornerRadius);
        float2 grad = float2(dx, dy);
        float2 normal = grad / max(length(grad), 0.0001);

        // edge: 内侧 0 -> 边缘 1；圆弧剖面让变形集中在边缘，中间区域保持平整通透
        float edge = clamp(1.0 - (-sd) / max(edgeWidth, 1.0), 0.0, 1.0);
        float bend = edge * edge;

        // 1) 折射：先整体向中心收一点（放大），再沿法线向内采样，RGB 位移不同 => 色散
        float2 offset = normal * bend * refraction;
        float2 lo = float2(0.5);
        float2 hi = resolution - float2(0.5);
        float2 base = halfSize + p * (1.0 - lens);
        // 色散采用独立的像素级 RGB 分离，避免乘法系数过小而完全看不见。
        float2 chromatic = normal * bend * dispersion;
        float2 pr = clamp(base - offset - chromatic, lo, hi);
        float2 pg = clamp(base - offset,             lo, hi);
        float2 pb = clamp(base - offset + chromatic, lo, hi);

        half4 cr = composable.eval(pr);
        half4 cg = composable.eval(pg);
        half4 cb = composable.eval(pb);
        half4 color = half4(cr.r, cg.g, cb.b, max(max(cr.a, cg.a), cb.a));

        // 4) 厚度：边缘与下半部轻微压暗（预乘 alpha，直接乘 rgb 即可）
        float2 lightDir2 = normalize(float2(-0.55, -0.83));          // 光从左上来
        float facing = dot(normal, lightDir2);                       // 朝光为正，背光为负
        float shade = edgeShade * bend * (0.55 - 0.45 * facing);
        shade += 0.008 * smoothstep(0.35, 1.0, (p.y / halfSize.y) * 0.5 + 0.5); // 底部再暗一点
        color.rgb *= half(1.0 - shade);

        // ───────── 镜面反射（边缘折叠） ─────────
        // 玻璃边缘一圈 band 宽的区域里，内容以 band 内侧边界为镜面「翻折」回来：
        // 边缘处看到的是更靠里的内容的镜像，向内逐渐过渡到原图，所以是连续的、没有接缝。
        // 再叠一点缓慢流动的波纹扰动，让反射像水面而不是死板的镜子。
        float wave = 0.50 * sin(p.x * 0.060 + time * 1.10)
                   + 0.35 * sin(p.x * 0.037 - p.y * 0.050 + time * 0.80)
                   + 0.15 * sin(p.y * 0.110 + time * 1.40);
        float band = max(min(halfSize.x, halfSize.y) * 0.45, 6.0);
        float dpx = max(-sd, 0.0);                               // 距边缘的像素深度
        float inBand = 1.0 - smoothstep(0.0, band, dpx);         // 边缘 1 -> band 内侧 0
        float2 foldP = p - normal * (2.0 * band - 2.0 * dpx) + float2(wave * 1.6, wave * 1.2);
        float2 foldPos = clamp(halfSize + foldP, lo, hi);
        half4 folded = composable.eval(foldPos);
        float mirrorW = clamp(pow(inBand, 0.8) * 0.90 * reflectStrength, 0.0, 0.95);
        color.rgb = mix(color.rgb, folded.rgb, half(mirrorW));

        // 全周边缘反射：不做方向性高光，只保留沿整个轮廓连续的 Fresnel 反射圈。
        // edgeDistance 在玻璃内侧从边缘向中心递增，因此反射自然贴着圆角轮廓收窄。
        float edgeDistance = max(-sd, 0.0);
        float rimOuter = 1.0 - smoothstep(0.0, max(rimWidth * 2.2, 1.0), edgeDistance);
        float rimInner = 1.0 - smoothstep(0.0, max(rimWidth * 0.55, 0.7), edgeDistance);
        float rim = max(rimOuter * 0.42, rimInner * 0.58);
        // 中性、低饱和反射，不按左上/右下分区，整圈亮度一致。
        color.rgb = clamp(color.rgb + half3(float3(0.88, 0.92, 1.0) * rim * rimIntensity), 0.0, 1.0);
        return color;
    }
"""


/**
 * 液态玻璃的“外框”：投影 + 裁切 + 斜向高光描边（描边画在内容之上）。
 * 与 [LiquidGlassBackdrop] 配合使用：外框负责形状，Backdrop 作为第一个子元素负责背景。
 */
@Composable
internal fun Modifier.liquidGlassFrame(shape: Shape, elevation: Dp = 12.dp): Modifier = this
    .shadow(elevation, shape, clip = false)
    .clip(shape)
    // 浅色底上透明玻璃几乎看不出轮廓，补一圈淡描边
    .then(if (LocalSonicPalette.current.dark) Modifier else Modifier.border(1.dp, Hairline, shape))

/**
 * 液态玻璃的背景层：Haze 高斯模糊 → （API 33+）AGSL 水滴折射 → 轻微压暗。
 *
 * 折射只作用在这一层的“背景”上，不会扭曲图标 / 文字 / 封面，所以必须作为外框里的**第一个子元素**，
 * 其余内容画在它上面。API 33 以下自动退化成纯 Haze 模糊。
 *
 * @param cornerRadius 外框圆角；null 表示胶囊（取短边的一半）。
 */
@Composable
internal fun BoxScope.LiquidGlassBackdrop(
    hazeState: HazeState,
    hazeStyle: HazeStyle,
    cornerRadius: Dp? = null,
    refraction: Dp = 9.dp,
    /** true：水面波纹/焦散缓慢流动（约 30fps）；false：静止的水面反射，省电（大面积面板用）。 */
    animated: Boolean = true,
    /** 水面反射强度，1 为默认，0 关闭。 */
    reflect: Float = 1f,
    /** 边缘扭曲强度（放大镜 + 色散）：1 为默认；顶部小按钮用 2 左右更明显。 */
    distortion: Float = 1f,
    /**
     * true：面板刚出现时先用一层不透明的占位底色，等 Haze 取到背景、AGSL 着色器画出第一帧后再淡入玻璃，
     * 避免“先透明/未折射的一帧 → 突然出现模糊折射”造成的整块闪一下（弹出面板用）。
     */
    fadeIn: Boolean = false,
    /** 玻璃材质保持无底色透明；文字与图标对比度由前景色自身保证。 */
    legibilityTint: Boolean = false,
) {
    val appear = remember { Animatable(if (fadeIn) 0f else 1f) }
    if (fadeIn) {
        LaunchedEffect(Unit) {
            withFrameNanos { }
            withFrameNanos { }
            appear.animateTo(1f, tween(260))
        }
    }
    val placeholder = LocalSonicPalette.current.glassSolid
    val light = !LocalSonicPalette.current.dark
    val shader = remember { if (Build.VERSION.SDK_INT >= 33) RuntimeShader(LiquidGlassAgsl) else null }
    val timeState = remember { mutableFloatStateOf(waterClockSeconds()) }
    if (animated && shader != null) {
        LaunchedEffect(Unit) {
            var last = 0L
            while (true) {
                withFrameNanos { now ->
                    if (now - last >= 33_000_000L) {
                        last = now
                        timeState.floatValue = waterClockSeconds()
                    }
                }
            }
        }
    }
    Box(
        Modifier.matchParentSize().drawBehind {
            val a = appear.value
            if (a < 1f) drawRect(placeholder.copy(alpha = 1f - a))
        }
    ) {
        Box(
            Modifier.matchParentSize()
                .graphicsLayer {
                    alpha = appear.value
                    if (shader != null && Build.VERSION.SDK_INT >= 33) {
                        val w = size.width
                        val h = size.height
                        renderEffect = liquidGlassEffect(
                            shader = shader,
                            w = w,
                            h = h,
                            corner = cornerRadius?.toPx() ?: (minOf(w, h) / 2f),
                            refraction = refraction.toPx(),
                            rim = 2.dp.toPx(),
                            time = timeState.floatValue,
                            reflect = reflect,
                            distortion = distortion,
                            edgeShade = if (light) 0.14f else 0.025f,
                        )
                    }
                }
                .hazeEffect(state = hazeState, style = hazeStyle) { blurEnabled = true }
        )
        // 浅色底上纯透明玻璃和背景融在一起：叠一层上亮下透的薄雾，让玻璃面看得出来
        if (light) {
            Box(
                Modifier.matchParentSize().background(
                    Brush.verticalGradient(listOf(Color.White.copy(alpha = .55f), Color.White.copy(alpha = .18f)))
                )
            )
        }
    }
}

@RequiresApi(33)
private fun liquidGlassEffect(
    shader: RuntimeShader,
    w: Float,
    h: Float,
    corner: Float,
    refraction: Float,
    rim: Float,
    time: Float,
    reflect: Float,
    distortion: Float,
    edgeShade: Float,
): androidx.compose.ui.graphics.RenderEffect? {
    if (w <= 1f || h <= 1f) return null
    // RenderEffect 创建时会快照 uniform，所以必须先设置再创建
    shader.setFloatUniform("resolution", w, h)
    shader.setFloatUniform("cornerRadius", corner)
    shader.setFloatUniform("refraction", refraction)
    shader.setFloatUniform("edgeWidth", minOf(w, h) * 0.46f)
    shader.setFloatUniform("dispersion", 1.7f * distortion)
    shader.setFloatUniform("lens", (0.022f * distortion).coerceAtMost(0.12f))
    shader.setFloatUniform("rimWidth", rim)
    shader.setFloatUniform("rimIntensity", 0.20f)
    shader.setFloatUniform("time", time)
    shader.setFloatUniform("reflectStrength", reflect)
    shader.setFloatUniform("edgeShade", edgeShade)
    return android.graphics.RenderEffect.createRuntimeShaderEffect(shader, "composable").asComposeRenderEffect()
}

/** 水面时钟（秒）：周期 10 分钟，避免 float 精度随运行时间变差。 */
private fun waterClockSeconds(): Float = (android.os.SystemClock.uptimeMillis() % 600_000L) / 1000f
