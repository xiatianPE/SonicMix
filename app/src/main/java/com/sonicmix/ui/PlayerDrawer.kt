package com.sonicmix.ui

import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.library.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val PREFS = "sonicmix_player_drawer"
private const val KEY_SCREEN_ON = "keep_screen_on"

/** 播放页打开期间按抽屉里的开关保持屏幕常亮；离开播放页即恢复。返回值：当前状态与切换方法。 */
@Composable
internal fun rememberKeepScreenOn(playerVisible: Boolean): Pair<Boolean, () -> Unit> {
    val context = LocalContext.current
    val view = LocalView.current
    val prefs = remember { context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE) }
    var on by remember { mutableStateOf(prefs.getBoolean(KEY_SCREEN_ON, false)) }
    DisposableEffect(on, playerVisible) {
        view.keepScreenOn = on && playerVisible
        onDispose { view.keepScreenOn = false }
    }
    return on to {
        on = !on
        prefs.edit().putBoolean(KEY_SCREEN_ON, on).apply()
    }
}

/**
 * 播放页右拉出来的侧边抽屉：快捷开关、音频信息、专辑、歌手。
 * 左滑或返回键收起。
 */
@Composable
internal fun PlayerDrawer(
    track: Track,
    tracks: List<Track>,
    keepScreenOn: Boolean,
    onToggleKeepScreenOn: () -> Unit,
    onDevices: () -> Unit,
    /** 抽屉上左右拖动的像素量，跟手移动。 */
    onDrag: (Float) -> Unit,
    onDragEnd: () -> Unit,
    onClose: () -> Unit,
    backEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    BackHandler(enabled = backEnabled, onBack = onClose)
    val audio by produceState("读取中…" to "", track.id) {
        value = withContext(Dispatchers.IO) { readAudioSummary(context.applicationContext, track) }
    }
    val artistCount = remember(tracks, track.artist) { tracks.count { it.artist == track.artist } }
    val favorite = Favorites.contains(context, track)

    val drag by rememberUpdatedState(onDrag)
    val dragEnd by rememberUpdatedState(onDragEnd)
    val shape = RoundedCornerShape(topEnd = 24.dp, bottomEnd = 24.dp)
    Column(
        modifier
            .clip(shape)
            .background(Ink.copy(alpha = .96f))
            // 吃掉点击，避免落到被盖住的封面和按钮上
            .pointerInput(Unit) { detectTapGestures { } }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragEnd = { dragEnd() },
                    onDragCancel = { dragEnd() },
                ) { change, amount -> change.consume(); drag(amount) }
            }
            .statusBarsPadding().navigationBarsPadding()
            .padding(horizontal = 16.dp).padding(bottom = 12.dp),
    ) {
        Column(Modifier.padding(vertical = 10.dp)) {
            Text(track.title, color = TextMain, fontSize = 22.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(track.artist.ifBlank { "未知艺术家" }, color = Muted, fontSize = 13.sp, maxLines = 1)
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Tile(Icons.Rounded.LightMode, if (keepScreenOn) "常亮：开" else "常亮：关", keepScreenOn, onToggleKeepScreenOn)
                Tile(
                    if (favorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    if (favorite) "已喜欢" else "喜欢", favorite,
                ) { Favorites.toggle(context, track) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Tile(Icons.AutoMirrored.Rounded.PlaylistAdd, "添加到歌单", false) { TrackRequests.addToPlaylist = track }
                Tile(AirPlayAudioIcon, "设备与分享", false, onDevices)
            }
            DrawerCard("音频信息") {
                Text(audio.first, color = Muted, fontSize = 13.sp)
                if (audio.second.isNotEmpty()) Text(audio.second, color = Muted, fontSize = 13.sp)
            }
            DrawerCard("出自专辑", onClick = {
                TrackRequests.view = LibraryTab.ALBUM to LibraryTab.ALBUM.keyOf(track)
            }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Cover(track, 48.dp, corner = 8.dp)
                    Text(track.album.ifBlank { "未知专辑" }, color = TextMain, fontSize = 15.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 12.dp))
                }
            }
            DrawerCard("歌手", onClick = {
                TrackRequests.view = LibraryTab.ARTIST to LibraryTab.ARTIST.keyOf(track)
            }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Cover(track, 48.dp, Modifier.clip(CircleShape), corner = 24.dp)
                    Column(Modifier.padding(start = 12.dp)) {
                        Text(track.artist.ifBlank { "未知艺术家" }, color = TextMain, fontSize = 15.sp, maxLines = 1)
                        Text("$artistCount 首", color = Muted, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun RowScope.Tile(icon: ImageVector, label: String, active: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(TextMain.copy(alpha = if (active) .18f else .08f))
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = TextMain, modifier = Modifier.size(20.dp))
        Text(label, color = TextMain, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 10.dp))
    }
}

@Composable
private fun DrawerCard(title: String, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(TextMain.copy(alpha = .08f))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(14.dp),
    ) {
        Text(title, color = TextMain, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(bottom = 8.dp))
        content()
    }
}

/** 格式一行、声道/采样率/码率一行；读不到的项目省略。 */
private fun readAudioSummary(context: android.content.Context, track: Track): Pair<String, String> {
    var channels: Int? = null
    var rate: Int? = null
    val extractor = MediaExtractor()
    runCatching {
        extractor.setDataSource(context, track.uri, null)
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            if (format.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") != true) continue
            if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            break
        }
    }
    runCatching { extractor.release() }
    val type = track.filePath.substringAfterLast('.', "").uppercase().ifBlank { "未知格式" }
    val detail = listOfNotNull(
        channels?.let { "$it 声道" },
        rate?.let { "$it Hz" },
        track.bitrate.takeIf { it > 0 }?.let { "${it / 1000} kbps" },
    ).joinToString("    ")
    return type to detail
}
