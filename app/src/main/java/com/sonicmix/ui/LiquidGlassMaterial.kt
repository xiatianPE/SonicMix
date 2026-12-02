package com.sonicmix.ui

import android.graphics.Paint
import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp

/**
 * GPU-rendered optical glass face.
 *
 * Android 13+ uses AGSL/RuntimeShader for animated Fresnel rims, flowing
 * specular highlights and subtle chromatic edge separation. Older Android
 * versions use a layered Compose fallback so API 29 remains supported.
 */
@Composable
internal fun LiquidGlassLayer(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    if (!enabled) {
        Canvas(modifier.fillMaxSize()) {
            drawRect(Color.White.copy(alpha = 0.035f))
        }
        return
    }

    val transition = rememberInfiniteTransition(label = "liquid-glass-optics")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (Math.PI.toFloat() * 2f),
        animationSpec = infiniteRepeatable(
            animation = tween(7200, easing = FastOutSlowInEasing),
            repeatMode = androidx.compose.animation.core.RepeatMode.Restart,
        ),
        label = "liquid-glass-phase",
    )

    val runtimeShader = remember {
        if (Build.VERSION.SDK_INT >= 33) RuntimeShader(OPTICAL_GLASS_SHADER) else null
    }
    val paint = remember(runtimeShader) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            if (runtimeShader != null) shader = runtimeShader
        }
    }

    Canvas(modifier.fillMaxSize()) {
        if (runtimeShader != null && Build.VERSION.SDK_INT >= 33) {
            runtimeShader.setFloatUniform("resolution", size.width, size.height)
            runtimeShader.setFloatUniform("time", phase)
            runtimeShader.setFloatUniform("tint", 0.28f, 0.32f, 0.43f, 0.24f)
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height, paint)
            }
        } else {
            drawRect(
                Brush.linearGradient(
                    listOf(
                        Color.White.copy(alpha = 0.19f),
                        Color(0xFFB8DFFF).copy(alpha = 0.075f),
                        Color(0xFFB8A8FF).copy(alpha = 0.11f),
                        Color.White.copy(alpha = 0.045f),
                    )
                )
            )
            drawRect(
                Brush.verticalGradient(
                    0f to Color.White.copy(alpha = 0.17f),
                    0.16f to Color.White.copy(alpha = 0.035f),
                    0.72f to Color.Transparent,
                    1f to Color(0xFF8BD8FF).copy(alpha = 0.12f),
                )
            )
        }
    }
}

private val OPTICAL_GLASS_SHADER = """
uniform float2 resolution;
uniform float time;
uniform float4 tint;

half4 main(float2 fragCoord) {
    float2 uv = fragCoord / resolution;
    float2 p = uv * 2.0 - 1.0;

    float edge = min(min(uv.x, 1.0 - uv.x), min(uv.y, 1.0 - uv.y));
    float rim = 1.0 - smoothstep(0.0, 0.075, edge);
    float innerRim = 1.0 - smoothstep(0.015, 0.16, edge);

    float flowA = sin((uv.x * 1.35 + uv.y * 0.72) * 6.283 + time);
    float flowB = cos((uv.x * 0.48 - uv.y * 1.55) * 6.283 - time * 0.73);
    float bandY = 0.12 + 0.055 * flowA;
    float specular = pow(max(0.0, 1.0 - abs(uv.y - bandY) * 15.0), 13.0);
    float movingSheen = pow(max(0.0, 1.0 - abs(uv.x - (0.18 + 0.12 * flowB)) * 9.0), 18.0);

    float3 base = tint.rgb + float3(0.035 * flowA, 0.045 * flowB, 0.065 * flowA);
    float3 coolEdge = float3(0.52, 0.82, 1.0);
    float3 warmEdge = float3(1.0, 0.72, 0.84);
    float chroma = 0.5 + 0.5 * sin((uv.x + uv.y) * 5.0 + time * 0.4);

    float3 color = base;
    color += mix(coolEdge, warmEdge, chroma) * (rim * 0.22 + innerRim * 0.035);
    color += float3(1.0, 1.0, 1.0) * (specular * 0.24 + movingSheen * 0.11);
    color += float3(0.20, 0.34, 0.48) * (0.035 * (1.0 - abs(p.x * p.y)));

    return half4(clamp(color, 0.0, 1.0), 0.64);
}
""".trimIndent()
