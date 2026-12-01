package com.sonicmix.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.sonicmix.library.Track

private val Ink = Color(0xFF17111F)
private val SurfaceCard = Color(0xFF221A2E)
private val SurfaceHigh = Color(0xFF2E2440)
private val DeckA = Color(0xFFFF5C8A)
private val DeckB = Color(0xFF3DDBD9)
private val TextMain = Color(0xFFF2ECF7)
private val Muted = Color(0xFFA396B5)

@Composable
fun SonicMixPlayerUi(
    tracks: List<Track>,
    currentIndex: Int,
    isPlaying: Boolean,
    isMixing: Boolean,
    positionMs: Long,
    status: String,
    bpmById: Map<Long, Int>,
    bpmAnalyzing: Map<Long, Boolean>,
    smartDjEnabled: Boolean,
    autoMixEnabled: Boolean,
    activeDeck: Int,
    displayOrder: List<Int>,
    onToggleSmartDJ: (Boolean) -> Unit,
    onSelect: (Int) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onTogglePlayback: () -> Unit,
    onAutoMixChange: (Boolean) -> Unit,
    onRefresh: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var showNowPlaying by rememberSaveable { mutableStateOf(false) }
    var crossfadeUi by remember { mutableFloatStateOf(if (activeDeck == 0) 0f else 1f) }
    val current = tracks.getOrNull(currentIndex)
    val queuePosition = displayOrder.indexOf(currentIndex)
    val nextIndex = if (displayOrder.size > 1 && queuePosition >= 0) {
        displayOrder[(queuePosition + 1) % displayOrder.size]
    } else {
        tracks.indices.firstOrNull { it != currentIndex } ?: -1
    }
    val next = tracks.getOrNull(nextIndex)
    val filtered = remember(tracks, query) {
        if (query.isBlank()) tracks else tracks.filter {
            it.title.contains(query, true) || it.artist.contains(query, true)
        }
    }
    BackHandler(enabled = showNowPlaying) { showNowPlaying = false }

    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = DeckA, secondary = DeckB, background = Ink,
            surface = SurfaceCard, onSurface = TextMain,
            onBackground = TextMain, surfaceVariant = SurfaceHigh,
            onSurfaceVariant = Muted,
        )
    ) {
        Box(Modifier.fillMaxSize().background(Ink)) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 22.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("SonicMix", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = TextMain)
                        Text("LOCAL MUSIC · SMART MIX", fontSize = 10.sp, letterSpacing = 2.sp, color = Muted)
                    }
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "重新扫描曲库", tint = TextMain)
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(18.dp)).background(SurfaceCard).padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("SMART DJ", fontWeight = FontWeight.Bold, color = TextMain)
                        Text("根据 BPM 自动排列下一首", fontSize = 12.sp, color = Muted)
                    }
                    Switch(checked = smartDjEnabled, onCheckedChange = onToggleSmartDJ)
                }
                OutlinedTextField(
                    value = query, onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
                    singleLine = true, placeholder = { Text("搜索歌名或歌手") },
                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    shape = CircleShape,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = DeckA, unfocusedBorderColor = SurfaceHigh,
                        focusedTextColor = TextMain, unfocusedTextColor = TextMain,
                        focusedPlaceholderColor = Muted, unfocusedPlaceholderColor = Muted,
                    ),
                )
                Row(Modifier.padding(horizontal = 24.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("曲库", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = TextMain)
                    Spacer(Modifier.width(8.dp))
                    Text("${filtered.size} 首", color = Muted, fontSize = 12.sp)
                }
                if (status.isNotBlank()) {
                    Text(status, color = Muted, fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    itemsIndexed(filtered, key = { _, track -> track.id }) { _, track ->
                        val realIndex = tracks.indexOfFirst { it.id == track.id }
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                                .background(if (track.id == current?.id) SurfaceHigh else Color.Transparent)
                                .clickable { if (realIndex >= 0) onSelect(realIndex) }
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Cover(track, 52.dp)
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(track.title, color = if (track.id == current?.id) DeckA else TextMain,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                                Text(track.artist, color = Muted, fontSize = 12.sp,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            val bpm = bpmById[track.id]
                            Text(bpm?.let { "$it BPM" } ?: if (bpmAnalyzing[track.id] == true) "分析中" else time(track.durationMs),
                                color = Muted, fontSize = 11.sp)
                        }
                    }
                }
                if (current != null) {
                    Column(
                        Modifier.fillMaxWidth().background(SurfaceCard)
                            .clickable { showNowPlaying = true }.navigationBarsPadding().padding(12.dp)
                    ) {
                        val progress = if (current.durationMs > 0) (positionMs.toFloat() / current.durationMs).coerceIn(0f, 1f) else 0f
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(2.dp),
                            color = if (activeDeck == 0) DeckA else DeckB, trackColor = SurfaceHigh)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Cover(current, 44.dp)
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(current.title, color = TextMain, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(current.artist, color = Muted, fontSize = 12.sp)
                            }
                            IconButton(onClick = onTogglePlayback) {
                                Icon(if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    contentDescription = if (isPlaying) "暂停" else "播放", tint = DeckA)
                            }
                            IconButton(onClick = onNext) { Icon(Icons.Rounded.SkipNext, "下一首", tint = TextMain) }
                        }
                    }
                }
            }

            if (showNowPlaying && current != null) {
                Column(
                    Modifier.fillMaxSize().background(Ink).statusBarsPadding().navigationBarsPadding()
                        .padding(horizontal = 22.dp).padding(bottom = 12.dp)
                ) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { showNowPlaying = false }) {
                            Icon(Icons.Rounded.KeyboardArrowDown, "收起", tint = TextMain)
                        }
                        Text("正在播放", color = TextMain, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.weight(1f))
                        Text(if (isMixing) "CROSSFADE" else "DECK ${if (activeDeck == 0) "A" else "B"}",
                            color = if (activeDeck == 0) DeckA else DeckB, fontSize = 11.sp)
                    }
                    Spacer(Modifier.height(10.dp))
                    Cover(current, 270.dp, Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(28.dp)))
                    Spacer(Modifier.height(18.dp))
                    Text(current.title, color = TextMain, fontSize = 24.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(current.artist, color = Muted)
                    bpmById[current.id]?.let { Text("$it BPM", color = DeckB, modifier = Modifier.padding(top = 8.dp)) }
                    Spacer(Modifier.height(12.dp))
                    val progress = if (current.durationMs > 0) (positionMs.toFloat() / current.durationMs).coerceIn(0f, 1f) else 0f
                    // TODO: 尚未实现真正的 seek；MediaCodecDeck 目前没有安全的跳转管线。保持禁用，避免假装跳转成功。
                    Slider(value = progress, onValueChange = {}, enabled = false,
                        colors = SliderDefaults.colors(disabledThumbColor = DeckA, disabledActiveTrackColor = DeckA))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(time(positionMs), color = Muted, fontSize = 11.sp)
                        Text(time(current.durationMs), color = Muted, fontSize = 11.sp)
                    }
                    Text("进度为播放时钟估算；拖动跳转尚未实现", color = Muted, fontSize = 10.sp)
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onPrevious) { Icon(Icons.Rounded.SkipPrevious, "上一首", tint = TextMain, modifier = Modifier.size(34.dp)) }
                        FilledIconButton(onClick = onTogglePlayback, modifier = Modifier.size(68.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(containerColor = DeckA, contentColor = Ink)) {
                            Icon(if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = null, modifier = Modifier.size(38.dp))
                        }
                        IconButton(onClick = onNext) { Icon(Icons.Rounded.SkipNext, "下一首", tint = TextMain, modifier = Modifier.size(34.dp)) }
                    }
                    Spacer(Modifier.height(18.dp))
                    Column(Modifier.fillMaxWidth().weight(1f, fill = false)
                        .clip(RoundedCornerShape(22.dp)).background(SurfaceCard).padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("混音台", color = TextMain, fontWeight = FontWeight.SemiBold)
                                Text("曲目结尾自动与下一首衔接", color = Muted, fontSize = 11.sp)
                            }
                            Switch(checked = autoMixEnabled, onCheckedChange = onAutoMixChange)
                        }
                        Spacer(Modifier.height(12.dp))
                        DeckLine("A", DeckA, if (activeDeck == 0) current else next,
                            active = activeDeck == 0, bpmById = bpmById)
                        Spacer(Modifier.height(10.dp))
                        DeckLine("B", DeckB, if (activeDeck == 1) current else next,
                            active = activeDeck == 1, bpmById = bpmById)
                        Spacer(Modifier.height(14.dp))
                        Text("交叉淡化（仅保存界面值，尚未接入音频增益）", color = Muted, fontSize = 11.sp)
                        Slider(value = crossfadeUi, onValueChange = { crossfadeUi = it },
                            colors = SliderDefaults.colors(thumbColor = if (crossfadeUi < .5f) DeckA else DeckB,
                                activeTrackColor = if (crossfadeUi < .5f) DeckA else DeckB))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("A", color = DeckA, fontWeight = FontWeight.Bold)
                            Text("B", color = DeckB, fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("过渡时长", color = Muted, fontSize = 11.sp)
                            Text("4 秒（当前固定）", color = TextMain, fontSize = 11.sp)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    if (status.isNotBlank()) Text(status, color = Muted, fontSize = 10.sp, maxLines = 2)
                }
            }
        }
    }
}

@Composable
private fun Cover(track: Track, size: androidx.compose.ui.unit.Dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size).clip(RoundedCornerShape(12.dp)).background(SurfaceHigh), contentAlignment = Alignment.Center) {
        if (track.albumArtUri != null) {
            AsyncImage(model = track.albumArtUri, contentDescription = "专辑封面",
                contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(Icons.Rounded.MusicNote, null, tint = Muted, modifier = Modifier.size(size * .42f))
        }
    }
}

@Composable
private fun DeckLine(label: String, color: Color, track: Track?, active: Boolean, bpmById: Map<Long, Int>) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(30.dp).clip(CircleShape).background(color.copy(alpha = if (active) 1f else .3f)),
            contentAlignment = Alignment.Center) {
            Text(label, color = Ink, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(track?.title ?: "空闲", color = TextMain, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(track?.artist ?: "等待下一首", color = Muted, fontSize = 11.sp)
        }
        track?.let { bpmById[it.id]?.let { bpm -> Text("$bpm BPM", color = Muted, fontSize = 10.sp) } }
    }
}

private fun time(ms: Long): String {
    val s = (ms.coerceAtLeast(0L) / 1000L)
    return "%d:%02d".format(s / 60, s % 60)
}
