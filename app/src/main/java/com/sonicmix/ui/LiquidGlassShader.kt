package com.sonicmix.ui

/**
 * Screen-space liquid-glass capsule (AGSL, API 33+).
 *
 * "composable" 是 graphicsLayer 里被作用对象的内容（即 Haze 渲染出的背景）。
 * 注意：RenderEffect 会在创建时快照 uniform，所以必须先 setFloatUniform，再 createRuntimeShaderEffect。
 */
internal const val LiquidGlassAgsl = """
    uniform shader composable;
    uniform float2 resolution;
    uniform float cornerRadius;
    uniform float refraction;     // 边缘最大位移（px），建议 18~32
    uniform float edgeWidth;      // 折射带宽度（px），建议取高度的 0.4~0.5
    uniform float dispersion;     // 色散强度，0 关闭，建议 0.04~0.08
    uniform float rimWidth;
    uniform float rimIntensity;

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

        // 越靠边折射越强：t 从内侧 0 增长到边缘 1，平方曲线让变形集中在边缘
        float t = clamp(1.0 - (-sd) / max(edgeWidth, 1.0), 0.0, 1.0);
        float bend = t * t;

        // 向内采样（保证采样点落在图层内），RGB 三通道位移不同 => 色散
        float2 offset = normal * bend * refraction;
        float2 lo = float2(0.5);
        float2 hi = resolution - float2(0.5);
        float2 pr = clamp(fragCoord - offset * (1.0 + dispersion), lo, hi);
        float2 pg = clamp(fragCoord - offset,                      lo, hi);
        float2 pb = clamp(fragCoord - offset * (1.0 - dispersion), lo, hi);

        half4 cr = composable.eval(pr);
        half4 cg = composable.eval(pg);
        half4 cb = composable.eval(pb);
        half4 color = half4(cr.r, cg.g, cb.b, cg.a);

        // 边缘高光（顶部偏亮，底部微弱反光），按 alpha 预乘
        float rimMask = 1.0 - smoothstep(-rimWidth, 0.0, sd);
        float3 lightDirection = normalize(float3(-0.35, -0.92, 0.25));
        float highlight = max(dot(float3(normal, 0.25), lightDirection), 0.0);
        float topRim = rimMask * (0.22 + 0.78 * highlight) * rimIntensity;
        float lowerRim = rimMask * max(dot(float3(normal, -0.15), float3(0.25, 0.85, 0.35)), 0.0)
                         * rimIntensity * 0.16;
        // 折射带内整体略提亮，增加“厚玻璃”质感
        float body = bend * 0.05;

        half add = half(topRim + lowerRim + body) * color.a;
        color.rgb = min(color.rgb + half3(add), half3(color.a));
        return color;
    }
"""
