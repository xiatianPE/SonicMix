package com.sonicmix.ui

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
    uniform float dispersion;     // 色散强度，0 关闭，建议 0.03~0.06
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
        float2 pr = clamp(base - offset * (1.0 + dispersion), lo, hi);
        float2 pg = clamp(base - offset,                      lo, hi);
        float2 pb = clamp(base - offset * (1.0 - dispersion), lo, hi);

        half4 cr = composable.eval(pr);
        half4 cg = composable.eval(pg);
        half4 cb = composable.eval(pb);
        half4 color = half4(cr.r, cg.g, cb.b, max(max(cr.a, cg.a), cb.a));

        // 4) 厚度：边缘与下半部轻微压暗（预乘 alpha，直接乘 rgb 即可）
        float2 lightDir2 = normalize(float2(-0.55, -0.83));          // 光从左上来
        float facing = dot(normal, lightDir2);                       // 朝光为正，背光为负
        float shade = 0.16 * bend * (0.55 - 0.45 * facing);
        shade += 0.07 * smoothstep(0.35, 1.0, (p.y / halfSize.y) * 0.5 + 0.5); // 底部再暗一点
        color.rgb *= half(1.0 - shade);

        // 2) 左上镜面高光：贴着边缘的亮带
        float rimMask = 1.0 - smoothstep(-rimWidth * 1.6, 0.0, sd);
        float lit = max(facing, 0.0);
        float topRim = rimMask * (0.20 + 0.80 * lit * lit) * rimIntensity;

        // 3) 右下聚光带：背光一侧、略往内的一条亮边（水滴里的 caustic）
        float causticMask = smoothstep(-rimWidth * 3.5, -rimWidth * 1.2, sd) *
                            (1.0 - smoothstep(-rimWidth * 1.2, 0.0, sd));
        float backLit = max(-facing, 0.0);
        float caustic = causticMask * backLit * backLit * rimIntensity * 0.30;

        // 顶部柔和长条光泽：只贴在最上缘（不压到标题文字），再加左上一个很小的亮点
        float2 uv = fragCoord / resolution;
        float2 g = (uv - float2(0.52, 0.07)) / float2(0.36, 0.06);
        float gloss = exp(-dot(g, g)) * 0.075 * rimIntensity * 2.0;
        float2 s = (fragCoord - float2(resolution.x * 0.10, resolution.y * 0.20)) / (resolution.y * 0.10);
        float spec = exp(-dot(s, s) * 2.5) * 0.16 * rimIntensity * 2.0;

        // 折射带内整体略提亮，增加“厚玻璃”质感
        float body = bend * 0.015;

        half add = half(topRim + caustic + gloss + spec + body) * color.a;
        color.rgb = min(color.rgb + half3(add), half3(color.a));
        return color;
    }
"""
