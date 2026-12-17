package com.sonicmix.ui

import android.app.Activity
import android.content.ClipData
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.library.Track
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint

/**
 * 苹果 AirPlay（音频）风格的图标：两圈同心环 + 中心圆点 + 底部三角。
 * 环在底部留出缺口，三角正好落在缺口里，看起来像一台雷达。
 * 24×24 视口，颜色由 Icon 的 tint 统一着色。
 */
internal val AirPlayAudioIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "AirPlayAudio",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        // 外环、中环：圆心 (12, 10.2)，从 125° 顺时针画到 55°，底部留 70° 缺口
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.7f,
            strokeLineCap = StrokeCap.Round,
        ) {
            moveTo(6.61f, 17.90f)
            arcTo(9.4f, 9.4f, 0f, true, true, 17.39f, 17.90f)
            moveTo(8.79f, 14.79f)
            arcTo(5.6f, 5.6f, 0f, true, true, 15.21f, 14.79f)
        }
        // 中心圆点
        path(fill = SolidColor(Color.Black)) {
            moveTo(13.9f, 10.2f)
            arcTo(1.9f, 1.9f, 0f, true, true, 10.1f, 10.2f)
            arcTo(1.9f, 1.9f, 0f, true, true, 13.9f, 10.2f)
            close()
        }
        // 底部三角：描一圈同色细边，让三个角圆润一点
        path(
            fill = SolidColor(Color.Black),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.2f,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(12f, 14.2f)
            lineTo(15.8f, 21.2f)
            lineTo(8.2f, 21.2f)
            close()
        }
    }.build()
}

/**
 * 播放页右上角的统一面板：设备切换 + 分享合二为一。
 *
 * 不再用 DropdownMenu（它是独立窗口，自带一层方形底色，四角会露出来，也没法用应用的玻璃材质），
 * 而是直接在页面里叠一张 [SurfacePanel]，和底部“下一首该播放什么？”那张卡片是同一套液态玻璃。
 * 从右上角按钮处缩放展开，点面板外的任意位置收起。
 *
 *  ┌ 当前歌曲（封面 / 标题 / 歌手）
 *  ├ 分享音乐文件 ›          ← 调起系统分享面板，发送的是音乐文件本身
 *  └ 播放到：系统默认 / 手机扬声器 / 蓝牙 / LE Audio / USB / 有线 / HDMI / 网络 / 车载 …
 *
 * 面板打开期间会监听设备插拔，列表实时刷新。
 * 调用处应传入 `Modifier.fillMaxSize()`（遮罩铺满含状态栏），面板会贴在按钮下方、与页面右边距对齐。
 */
@Composable
internal fun OutputShareMenu(
    expanded: Boolean,
    track: Track?,
    selectedDeviceId: Int,
    switching: Boolean,
    onDismiss: () -> Unit,
    onSelectDevice: (Int) -> Unit,
    onShare: () -> Unit,
    modifier: Modifier = Modifier,
    /** 播放页背景（Haze 源）的状态；有了它，面板才能和主界面一样做真正的液态玻璃（模糊 + 折射 + 高光描边）。 */
    hazeState: HazeState? = null,
) {
    val context = LocalContext.current
    // 面板盖在封面和大标题上，需要强模糊 + 主题底色，保证深浅主题下文字都清晰
    val panelColor = LocalSonicPalette.current.glassSolid
    val glassSpec = hazeState?.let { state ->
        remember(state, panelColor) {
            LiquidGlassSpec(
                state,
                HazeStyle(
                    backgroundColor = panelColor.copy(alpha = 1f),
                    tints = listOf(HazeTint(panelColor.copy(alpha = 0.82f))),
                    blurRadius = 28.dp,
                    noiseFactor = 0f,
                    fallbackTint = HazeTint(panelColor.copy(alpha = 0.96f)),
                ),
            )
        }
    }
    var devices by remember { mutableStateOf<List<AudioDeviceInfo>>(emptyList()) }

    DisposableEffect(expanded) {
        if (!expanded) {
            onDispose { }
        } else {
            val audioManager = context.getSystemService(AudioManager::class.java)
            fun refresh() {
                devices = selectableOutputDevices(audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList())
            }
            refresh()
            val callback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = refresh()
                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = refresh()
            }
            audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
            onDispose { audioManager.unregisterAudioDeviceCallback(callback) }
        }
    }

    Box(modifier) {
        // 轻微压暗页面，点击空白处收起
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(tween(320)),
            exit = fadeOut(tween(280)),
        ) {
            Box(
                Modifier.fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.22f))
                    .pointerInput(Unit) { detectTapGestures { onDismiss() } }
            )
        }

        AnimatedVisibility(
            visible = expanded,
            modifier = Modifier.align(Alignment.TopEnd).topBarsPadding().padding(top = 58.dp, end = 22.dp),
            enter = fadeIn(tween(320)) + scaleIn(
                initialScale = 0.82f,
                transformOrigin = TransformOrigin(1f, 0f),
                animationSpec = tween(480, easing = CubicBezierEasing(0.32f, 0.72f, 0f, 1f)),
            ),
            exit = fadeOut(tween(260)) + scaleOut(
                targetScale = 0.9f,
                transformOrigin = TransformOrigin(1f, 0f),
                animationSpec = tween(320, easing = FastOutSlowInEasing),
            ),
        ) {
            CompositionLocalProvider(LocalLiquidGlass provides glassSpec) {
            SurfacePanel(
                Modifier
                    .width(316.dp)
                    // 面板自己吃掉点击，避免落到下面的“点空白处收起”上
                    .pointerInput(Unit) { detectTapGestures { } },
                shape = RoundedCornerShape(28.dp),
                contentPadding = 14.dp,
                elevation = 14.dp,
                backdropCornerRadius = 28.dp,
                refraction = 9.dp,
                backdropFadeIn = true,
                backdropReflect = 0f,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    // 当前歌曲
                    if (track != null) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                            Cover(track, 50.dp, corner = 12.dp)
                            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                Text(
                                    track.title, color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.Bold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    track.artist.ifBlank { "未知艺术家" }, color = Muted, fontSize = 13.sp,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        HorizontalDivider(color = Hairline)
                        Spacer(Modifier.height(6.dp))
                    }

                    // 分享：直接调起系统分享，发送音乐文件
                    OutputDeviceMenuRow(
                        icon = Icons.Rounded.Share,
                        title = "分享音乐文件",
                        subtitle = if (track != null) "通过系统分享发送原文件" else "当前没有可分享的歌曲",
                        selected = false,
                        enabled = track != null,
                        chevron = true,
                        onClick = onShare,
                    )

                    Spacer(Modifier.height(6.dp))
                    HorizontalDivider(color = Hairline)
                    Spacer(Modifier.height(10.dp))

                    // 播放设备
                    Text(
                        if (switching) "正在切换输出设备…" else "播放到",
                        color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(start = 8.dp, bottom = 4.dp),
                    )
                    OutputDeviceMenuRow(
                        icon = Icons.Rounded.VolumeUp,
                        title = "系统默认",
                        subtitle = "由 Android 自动选择当前输出",
                        selected = selectedDeviceId == -1,
                        enabled = !switching,
                        onClick = { onSelectDevice(-1) },
                    )
                    devices.forEach { device ->
                        OutputDeviceMenuRow(
                            icon = outputDeviceIcon(device),
                            title = outputDeviceLabel(device),
                            subtitle = outputDeviceDescription(device),
                            selected = selectedDeviceId == device.id,
                            enabled = !switching,
                            onClick = { onSelectDevice(device.id) },
                        )
                    }
                    if (devices.isEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.Info, null, tint = Muted, modifier = Modifier.size(18.dp))
                            Text("暂未发现其他输出设备", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(start = 10.dp))
                        }
                    }
                }
            }
            }
        }
    }
}

/**
 * 用系统分享面板发送这首歌的音乐文件本身。
 * 优先用曲目自带的 content:// 地址；不是 content 时按 MediaStore id 重新构造。
 */
internal fun shareTrackFile(context: Context, track: Track): Boolean {
    val uri: Uri = if (track.uri.scheme == "content") {
        track.uri
    } else {
        ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, track.id)
    }
    val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        ?.takeIf { it.startsWith("audio/") || it == "application/ogg" }
        ?: "audio/*"
    return try {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, track.title)
            putExtra(Intent.EXTRA_SUBJECT, "${track.title} - ${track.artist}")
            // ClipData + 读权限：让系统分享面板和目标应用都能读到这个文件
            clipData = ClipData.newRawUri(track.title, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "分享音乐文件").apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        true
    } catch (_: Exception) {
        Toast.makeText(context, "无法分享这个文件", Toast.LENGTH_SHORT).show()
        false
    }
}
