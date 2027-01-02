package com.sonicmix.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint

/** 音译开关：歌词页和横屏右栏共用一份状态，并记住用户的选择。 */
internal object LyricsRomanPref {
    var on by mutableStateOf(true)
        private set
    private var loaded = false

    private fun prefs(context: Context) = context.getSharedPreferences("lyrics_display", Context.MODE_PRIVATE)

    fun load(context: Context) {
        if (loaded) return
        on = prefs(context).getBoolean("roman", true)
        loaded = true
    }

    fun set(context: Context, value: Boolean) {
        on = value
        prefs(context).edit().putBoolean("roman", value).apply()
    }
}

/** 长按翻译键弹出的下拉菜单，材质和动画与播放设备面板一致。必须放在 Haze 源的兄弟节点上。 */
@Composable
internal fun LyricsLayerMenu(
    expanded: Boolean,
    hazeState: HazeState,
    hasTranslation: Boolean,
    translationOn: Boolean,
    onToggleTranslation: () -> Unit,
    hasRoman: Boolean,
    romanOn: Boolean,
    onToggleRoman: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val panelColor = LocalSonicPalette.current.glassSolid
    val glass = remember(hazeState, panelColor) {
        LiquidGlassSpec(
            hazeState,
            HazeStyle(
                backgroundColor = panelColor.copy(alpha = 1f),
                tints = listOf(HazeTint(panelColor.copy(alpha = .82f))),
                blurRadius = 28.dp,
                noiseFactor = 0f,
                fallbackTint = HazeTint(panelColor.copy(alpha = .96f)),
            ),
        )
    }
    BackHandler(enabled = expanded) { onDismiss() }
    Box(modifier) {
        AnimatedVisibility(expanded, enter = fadeIn(tween(320)), exit = fadeOut(tween(280))) {
            Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = .22f))
                    .pointerInput(onDismiss) { detectTapGestures { onDismiss() } }
            )
        }
        AnimatedVisibility(
            visible = expanded,
            modifier = Modifier.align(Alignment.TopEnd).topBarsPadding().padding(top = 58.dp, end = 22.dp),
            enter = fadeIn(tween(320)) + scaleIn(
                initialScale = .82f,
                transformOrigin = TransformOrigin(1f, 0f),
                animationSpec = tween(480, easing = CubicBezierEasing(.32f, .72f, 0f, 1f)),
            ),
            exit = fadeOut(tween(260)) + scaleOut(
                targetScale = .9f,
                transformOrigin = TransformOrigin(1f, 0f),
                animationSpec = tween(320, easing = FastOutSlowInEasing),
            ),
        ) {
            CompositionLocalProvider(LocalLiquidGlass provides glass) {
                SurfacePanel(
                    Modifier.width(220.dp).pointerInput(Unit) { detectTapGestures { } },
                    shape = RoundedCornerShape(28.dp),
                    contentPadding = 10.dp,
                    elevation = 14.dp,
                    backdropCornerRadius = 28.dp,
                    refraction = 9.dp,
                    backdropFadeIn = true,
                    backdropReflect = 0f,
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        LayerRow("显示译文", translationOn && hasTranslation, hasTranslation, onToggleTranslation)
                        LayerRow("显示音译", romanOn && hasRoman, hasRoman, onToggleRoman)
                    }
                }
            }
        }
    }
}

@Composable
private fun LayerRow(label: String, checked: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
            .toggleable(value = checked, enabled = enabled, role = Role.Switch) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onToggle()
            }
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = TextMain.copy(alpha = if (enabled) 1f else .38f), fontSize = 15.sp,
            modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
