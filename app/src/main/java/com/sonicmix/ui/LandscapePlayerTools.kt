@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.sonicmix.ui

import androidx.compose.foundation.combinedClickable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import com.sonicmix.R
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.delay

/**
 * 横屏播放页右上角的工具：挂机时只是一个应用图标；
 * 点开后图标换成 设备切换 / 翻译 / 重新加载 / 返回，4 秒不操作自动收起。
 */
@Composable
internal fun LandscapePlayerTools(
    hazeState: HazeState,
    translationOn: Boolean,
    /** 页面每被触摸一次就变化，用来重新计时。 */
    activity: Int,
    onDevices: () -> Unit,
    onToggleTranslation: () -> Unit,
    onTranslationMenu: () -> Unit,
    onReload: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    var token by remember { mutableIntStateOf(0) }
    LaunchedEffect(open, token) {
        if (open) {
            delay(4_000)
            open = false
        }
    }
    var dim by remember { mutableStateOf(false) }
    LaunchedEffect(open, activity) {
        dim = false
        delay(2_000)
        dim = true
    }
    val iconAlpha by animateFloatAsState(if (dim) .35f else 1f, tween(400), label = "tools-dim")
    AnimatedContent(
        targetState = open,
        modifier = modifier,
        transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) },
        contentAlignment = Alignment.TopEnd,
        label = "landscape-tools",
    ) { expanded ->
        if (!expanded) {
            Box(
                Modifier.size(42.dp).clip(CircleShape).clickable { open = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    ImageVector.vectorResource(R.drawable.ic_stat_sonicmix), "展开播放工具",
                    tint = TextMain.copy(alpha = iconAlpha), modifier = Modifier.size(26.dp),
                )
            }
        } else {
            Box(Modifier.liquidGlassFrame(CircleShape)) {
                LiquidGlassBackdrop(hazeState, SonicLiquidGlassHazeStyle, animated = false, reflect = .8f)
                Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    ToolButton(AirPlayAudioIcon, "切换设备") { open = false; onDevices() }
                    ToolButton(Icons.Rounded.Translate, if (translationOn) "隐藏译文" else "显示译文",
                        if (translationOn) 1f else .45f,
                        onLongClick = { open = false; onTranslationMenu() }) { token++; onToggleTranslation() }
                    ToolButton(Icons.Rounded.Refresh, "重新加载歌词") { token++; onReload() }
                    ToolButton(Icons.Rounded.KeyboardArrowDown, "返回") { open = false; onBack() }
                }
            }
        }
    }
}

@Composable
private fun ToolButton(
    icon: ImageVector,
    label: String,
    alpha: Float = 1f,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    Box(Modifier.size(42.dp).clip(CircleShape).combinedClickable(
        onClick = onClick,
        onLongClick = onLongClick?.let { menu ->
            {
                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                menu()
            }
        },
    ), contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = TextMain.copy(alpha = alpha), modifier = Modifier.size(22.dp))
    }
}
