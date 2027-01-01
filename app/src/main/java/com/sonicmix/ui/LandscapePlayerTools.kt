package com.sonicmix.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import kotlinx.coroutines.delay

/**
 * 横屏播放页右上角的工具：挂机时只是一个应用图标；
 * 点开后图标换成 设备切换 / 翻译 / 重新加载 / 返回，4 秒不操作自动收起。
 */
@Composable
internal fun LandscapePlayerTools(
    translationOn: Boolean,
    onDevices: () -> Unit,
    onToggleTranslation: () -> Unit,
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
    val context = LocalContext.current
    val appIcon = remember { context.packageManager.getApplicationIcon(context.applicationInfo) }
    AnimatedContent(
        targetState = open,
        modifier = modifier,
        transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) },
        contentAlignment = Alignment.TopEnd,
        label = "landscape-tools",
    ) { expanded ->
        if (!expanded) {
            AsyncImage(
                model = appIcon,
                contentDescription = "展开播放工具",
                modifier = Modifier.size(36.dp).clip(CircleShape).clickable { open = true },
            )
        } else {
            Row(
                Modifier.clip(CircleShape).background(Color.Black.copy(alpha = .45f)).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ToolButton(AirPlayAudioIcon, "切换设备") { open = false; onDevices() }
                ToolButton(Icons.Rounded.Translate, if (translationOn) "隐藏译文" else "显示译文",
                    if (translationOn) 1f else .45f) { token++; onToggleTranslation() }
                ToolButton(Icons.Rounded.Refresh, "重新加载歌词") { token++; onReload() }
                ToolButton(Icons.Rounded.KeyboardArrowDown, "返回") { open = false; onBack() }
            }
        }
    }
}

@Composable
private fun ToolButton(icon: ImageVector, label: String, alpha: Float = 1f, onClick: () -> Unit) {
    Box(Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = Color.White.copy(alpha = alpha), modifier = Modifier.size(22.dp))
    }
}
