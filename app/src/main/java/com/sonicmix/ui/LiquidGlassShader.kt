package com.sonicmix.ui

/**
 * Screen-space approximation of a clear liquid-glass capsule.
 * The Haze-rendered content is supplied through the "composable" shader input.
 */
internal const val LiquidGlassAgsl = """
    uniform shader composable;
    uniform float2 resolution;
    uniform float cornerRadius;
    uniform float refraction;
    uniform float edgeWidth;
    uniform float rimWidth;
    uniform float rimIntensity;

    float roundedRectDistance(float2 p, float2 halfSize, float radius) {
        float2 q = abs(p) - (halfSize - float2(radius));
        return length(max(q, float2(0.0))) +
               min(max(q.x, q.y), 0.0) - radius;
    }

    half4 main(float2 fragCoord) {
        float2 center = resolution * 0.5;
        float2 halfSize = resolution * 0.5;
        float distanceToEdge = roundedRectDistance(fragCoord - center, halfSize, cornerRadius);

        // Finite-difference gradient keeps the edge normal stable across device GPUs.
        float2 localPoint = fragCoord - center;
        float dx = roundedRectDistance(localPoint + float2(1.0, 0.0), halfSize, cornerRadius) -
                   roundedRectDistance(localPoint - float2(1.0, 0.0), halfSize, cornerRadius);
        float dy = roundedRectDistance(localPoint + float2(0.0, 1.0), halfSize, cornerRadius) -
                   roundedRectDistance(localPoint - float2(0.0, 1.0), halfSize, cornerRadius);
        float2 gradient = float2(dx, dy);
        float2 normal = gradient / max(length(gradient), 0.0001);

        float edgeMask = 1.0 - smoothstep(-edgeWidth, 0.0, distanceToEdge);
        float2 samplePoint = clamp(
            fragCoord + normal * edgeMask * refraction,
            float2(0.0),
            resolution
        );
        half4 color = composable.eval(samplePoint);

        float rimMask = 1.0 - smoothstep(-rimWidth, 0.0, distanceToEdge);
        float3 lightDirection = normalize(float3(-0.35, -0.92, 0.25));
        float highlight = max(dot(float3(normal, 0.25), lightDirection), 0.0);
        float topRim = rimMask * (0.22 + 0.78 * highlight) * rimIntensity;
        float lowerRim = rimMask * max(dot(float3(normal, -0.15), float3(0.25, 0.85, 0.35)), 0.0)
                         * rimIntensity * 0.16;

        color.rgb = min(color.rgb + half3(topRim + lowerRim), half3(1.0));
        return color;
    }
"""
