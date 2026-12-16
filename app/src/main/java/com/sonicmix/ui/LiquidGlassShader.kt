package com.sonicmix.ui

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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
        float shade = 0.025 * bend * (0.55 - 0.45 * facing);
        shade += 0.008 * smoothstep(0.35, 1.0, (p.y / halfSize.y) * 0.5 + 0.5); // 底部再暗一点
        color.rgb *= half(1.0 - shade);

        // 边缘镜面反射：左上主光带 + 右下较弱的反射焦散。
        // 距离边缘越近越亮，且只作用于玻璃背景层，不影响文字和图标。
        float edgeDistance = max(-sd, 0.0);
        float rimBand = 1.0 - smoothstep(0.0, max(rimWidth, 1.0), edgeDistance);
        float topLight = smoothstep(-0.35, 0.85, facing);
        float lowerReflection = smoothstep(0.15, 0.95, -facing);
        float grazing = pow(clamp(1.0 - abs(facing), 0.0, 1.0), 1.7);
        float rimLight = rimBand * (
            0.72 * topLight +
            0.30 * lowerReflection +
            0.18 * grazing
        );
        // 顶部左侧略强、右下略冷，形成有厚度的玻璃边缘。
        float upperArc = smoothstep(-0.95, 0.25, -normal.y) *
                         smoothstep(-0.95, 0.10, -normal.x);
        float3 rimColor = mix(float3(0.78, 0.86, 1.0), float3(1.0), upperArc);
        color.rgb = clamp(color.rgb + half3(rimColor * rimLight * rimIntensity), 0.0, 1.0);

        // 细窄外沿反射，避免只剩普通白色描边。
        float innerLine = (1.0 - smoothstep(0.0, max(rimWidth * 0.42, 0.8), edgeDistance));
        color.rgb = clamp(color.rgb + half3(float3(1.0) * innerLine * rimIntensity * 0.22), 0.0, 1.0);
        return color;
    }
"""


/**
 * 液态玻璃的“外框”：投影 + 裁切 + 斜向高光描边（描边画在内容之上）。
 * 与 [LiquidGlassBackdrop] 配合使用：外框负责形状，Backdrop 作为第一个子元素负责背景。
 */
internal fun Modifier.liquidGlassFrame(shape: Shape, elevation: Dp = 12.dp): Modifier = this
    .shadow(elevation, shape, clip = false)
    .clip(shape)
    .border(
        1.2.dp,
        Brush.linearGradient(
            listOf(Color.White.copy(alpha = 0.38f), Color.White.copy(alpha = 0.07f), Color.White.copy(alpha = 0.20f))
        ),
        shape,
    )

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
) {
    val shader = remember { if (Build.VERSION.SDK_INT >= 33) RuntimeShader(LiquidGlassAgsl) else null }
    Box(Modifier.matchParentSize()) {
        Box(
            Modifier.matchParentSize()
                .graphicsLayer {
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
                        )
                    }
                }
                .hazeEffect(state = hazeState, style = hazeStyle) { blurEnabled = true }
        )
        Box(
            Modifier.matchParentSize().background(
                Brush.verticalGradient(
                    0f to Color.White.copy(alpha = 0.055f),
                    0.38f to Color.Transparent,
                    1f to Color.White.copy(alpha = 0.018f),
                )
            )
        )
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
): androidx.compose.ui.graphics.RenderEffect? {
    if (w <= 1f || h <= 1f) return null
    // RenderEffect 创建时会快照 uniform，所以必须先设置再创建
    shader.setFloatUniform("resolution", w, h)
    shader.setFloatUniform("cornerRadius", corner)
    shader.setFloatUniform("refraction", refraction)
    shader.setFloatUniform("edgeWidth", minOf(w, h) * 0.46f)
    shader.setFloatUniform("dispersion", 1.7f)
    shader.setFloatUniform("lens", 0.022f)
    shader.setFloatUniform("rimWidth", rim)
    shader.setFloatUniform("rimIntensity", 0.62f)
    return android.graphics.RenderEffect.createRuntimeShaderEffect(shader, "composable").asComposeRenderEffect()
}
