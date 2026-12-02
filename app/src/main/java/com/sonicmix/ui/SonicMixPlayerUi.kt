package com.sonicmix.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun SonicMixPlayerUi(
    tracks: List<Track>,
    currentIndex: Int,
    currentSong: Track?,
    currentDurationMs: Long,
    isPlaying: Boolean,
    isMixing: Boolean,
    positionMs: Long,
    deckBPositionMs: Long,
    transitionSeconds: Int,
    crossfadeValue: Float,
    hasDeckB: Boolean,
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
    onSeek: (Long) -> Unit,
    onTransitionSecondsChange: (Int) -> Unit,
    onCrossfadeChange: (Float) -> Unit,
    onTogglePlayback: () -> Unit,
    onAutoMixChange: (Boolean) -> Unit,
    onRefresh: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var showNowPlaying by rememberSaveable { mutableStateOf(false) }
    val crossfadeUi = crossfadeValue
    var transitionSecondsUi by remember(transitionSeconds) { mutableFloatStateOf(transitionSeconds.toFloat()) }
    var seeking by remember { mutableStateOf(false) }
    var seekProgress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(currentSong?.id) {
        seeking = false
        seekProgress = 0f
    }
    val current = currentSong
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
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    item(key = "library-title") {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("SonicMix", modifier = Modifier.weight(1f), fontSize = 26.sp, fontWeight = FontWeight.Bold, color = TextMain)
                            IconButton(onClick = onRefresh) { Icon(Icons.Rounded.Refresh, contentDescription = "重新扫描曲库", tint = TextMain) }
                        }
                    }
                    item(key = "smart-dj") {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("智能 DJ", fontWeight = FontWeight.SemiBold, color = TextMain, fontSize = 14.sp)
                                Text("根据 BPM 自动排列下一首", fontSize = 11.sp, color = Muted)
                            }
                            Switch(checked = smartDjEnabled, onCheckedChange = onToggleSmartDJ)
                        }
                    }
                    item(key = "library-count") {
                        Text("曲库 · ${filtered.size} 首", color = Muted, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                    }
                    stickyHeader(key = "library-search") {
                        Box(Modifier.fillMaxWidth().background(Ink).padding(vertical = 4.dp)) {
                            OutlinedTextField(
                                value = query, onValueChange = { query = it },
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                                singleLine = true, placeholder = { Text("搜索歌名或歌手") },
                                leadingIcon = { Icon(Icons.Rounded.Search, null) }, shape = CircleShape,
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = DeckA, unfocusedBorderColor = SurfaceHigh,
                                    focusedTextColor = TextMain, unfocusedTextColor = TextMain,
                                    focusedPlaceholderColor = Muted, unfocusedPlaceholderColor = Muted,
                                ),
                            )
                        }
                    }
                    if (status.isNotBlank() && status != "已暂停") {
                        item(key = "library-status") {
                            Text(status, color = Muted, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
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
                            .clickable { showNowPlaying = true }.padding(12.dp)
                    ) {
                        val progress = if (currentDurationMs > 0) (positionMs.toFloat() / currentDurationMs).coerceIn(0f, 1f) else 0f
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth().height(2.dp),
                            color = if (activeDeck == 0) DeckA else DeckB,
                            trackColor = SurfaceHigh,
                            gapSize = 0.dp,
                            drawStopIndicator = {},
                        )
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
                BoxWithConstraints(
                    Modifier.fillMaxSize().background(Ink)
                ) {
                    val coverSize = minOf(maxWidth * 0.78f, maxHeight * 0.38f)
                    Column(
                        Modifier.fillMaxSize()
                            .statusBarsPadding()
                            .navigationBarsPadding()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 22.dp)
                            .padding(bottom = 16.dp)
                    ) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { showNowPlaying = false }) {
                                Icon(Icons.Rounded.KeyboardArrowDown, "收起", tint = TextMain)
                            }
                            Text("正在播放", color = TextMain, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.weight(1f))
                            Text(
                                if (isMixing) "交叉淡化" else "Deck A · 主曲目",
                                color = if (activeDeck == 0) DeckA else DeckB, fontSize = 11.sp
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Cover(current, coverSize, Modifier.align(Alignment.CenterHorizontally))
                        Spacer(Modifier.height(14.dp))
                        Text(current.title, color = TextMain, fontSize = 22.sp, fontWeight = FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(current.artist, color = Muted)
                        bpmById[current.id]?.let { Text("$it BPM", color = DeckB, modifier = Modifier.padding(top = 6.dp)) }
                        Spacer(Modifier.height(8.dp))
                        val progress = if (current.durationMs > 0) (positionMs.toFloat() / current.durationMs).coerceIn(0f, 1f) else 0f
                        val seekInteraction = remember { MutableInteractionSource() }
                        val seekDragged by seekInteraction.collectIsDraggedAsState()
                        Slider(
                            value = if (seeking) seekProgress else progress,
                            interactionSource = seekInteraction,
                            onValueChange = { seekProgress = it; seeking = true },
                            onValueChangeFinished = {
                                onSeek((seekProgress * currentDurationMs).toLong())
                                seeking = false
                            },
                            colors = SliderDefaults.colors(thumbColor = DeckA, activeTrackColor = DeckA),
                            thumb = {
                                Box(Modifier.size(if (seekDragged) 20.dp else 16.dp).clip(CircleShape).background(DeckA))
                            },
                            track = { sliderState ->
                                SliderDefaults.Track(
                                    sliderState = sliderState,
                                    drawStopIndicator = null,
                                    thumbTrackGapSize = 0.dp,
                                )
                            },
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(time(positionMs), color = Muted, fontSize = 11.sp)
                            Text(time(currentDurationMs), color = Muted, fontSize = 11.sp)
                        }
                        Spacer(Modifier.height(4.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = onPrevious) { Icon(Icons.Rounded.SkipPrevious, "上一首", tint = TextMain, modifier = Modifier.size(34.dp)) }
                            FilledIconButton(onClick = onTogglePlayback, modifier = Modifier.size(68.dp),
                                colors = IconButtonDefaults.filledIconButtonColors(containerColor = DeckA, contentColor = Ink)) {
                                Icon(if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    contentDescription = null, modifier = Modifier.size(38.dp))
                            }
                            IconButton(onClick = onNext) { Icon(Icons.Rounded.SkipNext, "下一首", tint = TextMain, modifier = Modifier.size(34.dp)) }
                        }
                        Spacer(Modifier.height(14.dp))

                        // Mixer is deliberately vertical: the AutoMix switch has its own header row,
                        // separate from both sliders, so it cannot cover a slider thumb or track.
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(22.dp))
                                .background(SurfaceCard)
                                .padding(16.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("混音台", color = TextMain, fontWeight = FontWeight.SemiBold)
                                    Text("曲目结尾自动与下一首衔接", color = Muted, fontSize = 11.sp)
                                }
                                Switch(checked = autoMixEnabled, onCheckedChange = onAutoMixChange)
                            }
                            Spacer(Modifier.height(14.dp))
                            DeckLine("A", DeckA, current,
                                active = true, bpmById = bpmById, positionMs = positionMs)
                            Spacer(Modifier.height(12.dp))
                            DeckLine("B", DeckB, next,
                                active = isMixing, bpmById = bpmById, positionMs = deckBPositionMs)
                            Spacer(Modifier.height(16.dp))

                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("交叉淡化", color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                Spacer(Modifier.width(8.dp))
                            }
                            Slider(
                                value = crossfadeUi,
                                onValueChange = onCrossfadeChange,
                                enabled = hasDeckB && (!autoMixEnabled || isMixing),
                                colors = SliderDefaults.colors(
                                    thumbColor = if (crossfadeUi < .5f) DeckA else DeckB,
                                    activeTrackColor = if (crossfadeUi < .5f) DeckA else DeckB
                                ),
                                thumb = {
                                    Box(Modifier.size(16.dp).clip(RoundedCornerShape(3.dp))
                                        .background(if (crossfadeUi < .5f) DeckA else DeckB))
                                },
                                track = { sliderState ->
                                    SliderDefaults.Track(
                                        sliderState = sliderState,
                                        drawStopIndicator = null,
                                        thumbTrackGapSize = 0.dp,
                                    )
                                },
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("A", color = DeckA, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                                Text("B", color = DeckB, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                            }
                            Spacer(Modifier.height(14.dp))

                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("过渡时长", color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                Spacer(Modifier.width(8.dp))
                                Spacer(Modifier.weight(1f))
                                Text("${transitionSecondsUi.toInt()} 秒", color = TextMain, fontSize = 11.sp)
                            }
                            Slider(
                                value = transitionSecondsUi,
                                onValueChange = { transitionSecondsUi = it },
                                onValueChangeFinished = { onTransitionSecondsChange(transitionSecondsUi.toInt()) },
                                valueRange = 2f..16f,
                                steps = 6,
                                colors = SliderDefaults.colors(thumbColor = DeckB, activeTrackColor = DeckB),
                                thumb = {
                                    Box(Modifier.size(16.dp).clip(CircleShape).background(DeckB))
                                },
                                track = { sliderState ->
                                    SliderDefaults.Track(
                                        sliderState = sliderState,
                                        drawStopIndicator = null,
                                        thumbTrackGapSize = 0.dp,
                                    )
                                },
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        if (status.isNotBlank() && status != "已暂停") {
                            Text(status, color = Muted, fontSize = 10.sp, maxLines = 2)
                        }
                    }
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
private fun DeckLine(label: String, color: Color, track: Track?, active: Boolean, bpmById: Map<Long, Int>, positionMs: Long) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(30.dp).clip(CircleShape).background(color.copy(alpha = if (active) 1f else .3f)),
            contentAlignment = Alignment.Center) {
            Text(label, color = Ink, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(track?.title ?: "空闲", color = TextMain, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(track?.artist ?: "等待下一首", color = Muted, fontSize = 11.sp)
            Text(time(positionMs), color = color.copy(alpha = .8f), fontSize = 10.sp)
        }
        track?.let { bpmById[it.id]?.let { bpm -> Text("$bpm BPM", color = Muted, fontSize = 10.sp) } }
    }
}

private fun time(ms: Long): String {
    val s = (ms.coerceAtLeast(0L) / 1000L)
    return "%d:%02d".format(s / 60, s % 60)
}
