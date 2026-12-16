package com.sonicmix.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.net.Uri
import android.os.Build
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaExtractor
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.palette.graphics.Palette
import coil.compose.AsyncImage
import com.sonicmix.AUDIO_OUTPUT_UNAVAILABLE_STATUS
import com.sonicmix.library.Track
import com.sonicmix.library.LyricLine
import com.sonicmix.library.LyricsRepository
import com.sonicmix.library.LyricsResult
import com.sonicmix.library.activeIndexAt
import com.sonicmix.library.PlaylistStore
import com.sonicmix.library.UserPlaylist
import com.sonicmix.playback.DecoderCatalog
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 菜单里的统一行样式：40dp 图标块 + 14sp 标题 + 11sp 副标题。
 * 设备行、分享行都用它，选中态用 DeckB 高亮；[accent] 给“动作行”（如分享）一个常驻的强调色图标块；
 * [chevron] 在行尾显示一个箭头，表示点击后会跳到别处。
 */
@Composable
internal fun OutputDeviceMenuRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean = true,
    accent: Boolean = false,
    chevron: Boolean = false,
    onClick: () -> Unit,
) {
    val lit = selected || accent
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (selected) DeckB.copy(alpha = 0.13f) else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(12.dp))
                .background(if (lit) DeckB.copy(alpha = 0.16f) else SurfaceHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = if (lit) DeckB else TextMain.copy(alpha = 0.82f), modifier = Modifier.size(21.dp))
        }
        Column(Modifier.weight(1f).padding(start = 12.dp, end = 6.dp)) {
            Text(title, color = if (selected) DeckB else TextMain.copy(alpha = if (enabled) 1f else .45f), fontSize = 14.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (selected) {
            Icon(Icons.Rounded.CheckCircle, null, tint = DeckB, modifier = Modifier.size(20.dp))
        } else if (chevron) {
            Icon(Icons.Rounded.ChevronRight, null, tint = Muted, modifier = Modifier.size(20.dp))
        }
    }
}

// ---- 输出设备类型 ----
// 下面几个类型的常量在较新的 SDK 才公开，这里直接写数值（编译期内联，低版本系统上也安全）
private const val TYPE_ECHO_REFERENCE = 28
private const val TYPE_BLE_BROADCAST = 30
private const val TYPE_DOCK_ANALOG = 31

/** 这些“输出”并不是用户能选来播放音乐的设备：通话、FM、远程子混音、回声参考。 */
private val hiddenOutputTypes = setOf(
    AudioDeviceInfo.TYPE_TELEPHONY,
    AudioDeviceInfo.TYPE_FM,
    AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
    TYPE_ECHO_REFERENCE,
)

/** 菜单里的排序：手机自身 → 无线 → 有线 / USB / 底座 → HDMI、网络、车载等其他。 */
private fun outputDeviceRank(device: AudioDeviceInfo): Int = when (device.type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> 0
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER,
    TYPE_BLE_BROADCAST,
    AudioDeviceInfo.TYPE_HEARING_AID -> 1
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_USB_DEVICE,
    AudioDeviceInfo.TYPE_USB_ACCESSORY,
    AudioDeviceInfo.TYPE_LINE_ANALOG,
    AudioDeviceInfo.TYPE_LINE_DIGITAL,
    AudioDeviceInfo.TYPE_AUX_LINE,
    AudioDeviceInfo.TYPE_DOCK,
    TYPE_DOCK_ANALOG -> 2
    else -> 3
}

/** 过滤并排序系统返回的输出设备；同一台蓝牙设备同时有 A2DP 与 SCO（通话）时只留 A2DP。 */
internal fun selectableOutputDevices(all: List<AudioDeviceInfo>): List<AudioDeviceInfo> {
    val visible = all.filter { it.isSink && it.type !in hiddenOutputTypes }
    val a2dpAddresses = visible
        .filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && it.address.isNotBlank() }
        .map { it.address }
        .toSet()
    return visible
        .filterNot { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && it.address in a2dpAddresses }
        .distinctBy { it.id }
        .sortedWith(compareBy({ outputDeviceRank(it) }, { it.productName?.toString().orEmpty() }))
}

internal fun outputDeviceIcon(device: AudioDeviceInfo): androidx.compose.ui.graphics.vector.ImageVector {
    return when (device.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> Icons.Rounded.Speaker
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> Icons.Rounded.Smartphone
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET -> Icons.Rounded.Headphones
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> Icons.Rounded.HeadsetMic
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET -> Icons.Rounded.BluetoothAudio
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        TYPE_BLE_BROADCAST -> Icons.Rounded.Bluetooth
        AudioDeviceInfo.TYPE_HEARING_AID -> Icons.Rounded.Hearing
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> Icons.Rounded.Usb
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_AUX_LINE -> Icons.Rounded.Cable
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> Icons.Rounded.SettingsInputComponent
        AudioDeviceInfo.TYPE_DOCK,
        TYPE_DOCK_ANALOG -> Icons.Rounded.Dock
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_HDMI_EARC -> Icons.Rounded.Tv
        AudioDeviceInfo.TYPE_IP -> Icons.Rounded.Cast
        AudioDeviceInfo.TYPE_BUS -> Icons.Rounded.DirectionsCar
        else -> Icons.Rounded.Devices
    }
}

internal fun outputDeviceDescription(device: AudioDeviceInfo): String {
    return when (device.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "内置扬声器"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "手机听筒"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳麦"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "蓝牙音频"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙通话音频"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "LE Audio 耳机"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "LE Audio 音箱"
        TYPE_BLE_BROADCAST -> "LE Audio 广播"
        AudioDeviceInfo.TYPE_HEARING_AID -> "助听器"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 耳机"
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB 音频设备"
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_AUX_LINE -> "模拟线路输出"
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> "数字线路输出"
        AudioDeviceInfo.TYPE_DOCK,
        TYPE_DOCK_ANALOG -> "底座音频"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI 音频输出"
        AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI ARC 音频输出"
        AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI eARC 音频输出"
        AudioDeviceInfo.TYPE_IP -> "网络音频设备"
        AudioDeviceInfo.TYPE_BUS -> "车载音频"
        else -> "外部音频设备"
    }
}

internal fun outputDeviceLabel(device: AudioDeviceInfo): String {
    val name = device.productName?.toString()?.takeIf { it.isNotBlank() }
    return when (device.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "手机扬声器"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "听筒"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳麦"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙音频" + (name?.let { " · $it" } ?: "")
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        TYPE_BLE_BROADCAST -> "LE Audio" + (name?.let { " · $it" } ?: "")
        AudioDeviceInfo.TYPE_HEARING_AID -> "助听器" + (name?.let { " · $it" } ?: "")
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB 音频" + (name?.let { " · $it" } ?: "")
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI" + (name?.let { " · $it" } ?: "")
        AudioDeviceInfo.TYPE_IP -> "网络音频" + (name?.let { " · $it" } ?: "")
        AudioDeviceInfo.TYPE_BUS -> "车载音频" + (name?.let { " · $it" } ?: "")
        else -> name ?: "音频设备"
    }
}

@Composable
internal fun AudioOutputUnavailableBanner(onRetry: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0x22FF6B6B))
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "音频输出不可用",
            color = Color(0xFFFFB4AB),
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
        )
        Spacer(Modifier.weight(1f))
        Text(
            "点击重试",
            color = DeckB,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clickable(onClick = onRetry).padding(4.dp),
        )
    }
}

internal fun readAudioInfo(context: Context, uri: Uri): String {
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(context, uri, null)
        var audioFormat: android.media.MediaFormat? = null
        for (index in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(index)
            if ((format.getString(android.media.MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                audioFormat = format
                break
            }
        }
        val format = audioFormat ?: return "音频信息不可用"
        val sampleRate = if (format.containsKey(android.media.MediaFormat.KEY_SAMPLE_RATE))
            format.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE) else 0
        val bitDepth = when {
            format.containsKey("bits-per-sample") -> format.getInteger("bits-per-sample")
            format.containsKey(android.media.MediaFormat.KEY_PCM_ENCODING) -> when (format.getInteger(android.media.MediaFormat.KEY_PCM_ENCODING)) {
                android.media.AudioFormat.ENCODING_PCM_8BIT -> 8
                android.media.AudioFormat.ENCODING_PCM_16BIT -> 16
                android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
                android.media.AudioFormat.ENCODING_PCM_32BIT -> 32
                android.media.AudioFormat.ENCODING_PCM_FLOAT -> 32
                else -> 0
            }
            else -> 0
        }
        val depthText = if (bitDepth > 0) "${bitDepth}-bit" else "位深未知"
        val rateText = if (sampleRate > 0) "${(sampleRate / 1000f).let { String.format(java.util.Locale.ROOT, "%.1f", it) }} kHz" else "采样率未知"
        "$depthText · $rateText"
    } catch (_: Exception) {
        "音频信息不可用"
    } finally {
        extractor.release()
    }
}
