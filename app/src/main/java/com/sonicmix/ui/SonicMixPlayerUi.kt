package com.sonicmix.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.palette.graphics.Palette
import coil.compose.AsyncImage
import com.sonicmix.library.Track
import com.sonicmix.library.LyricLine
import com.sonicmix.library.LyricsRepository
import com.sonicmix.library.LyricsResult
import com.sonicmix.library.PlaylistStore
import com.sonicmix.library.UserPlaylist
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val Ink = Color(0xFF100F18)
private val SurfaceCard = Color(0xFF211D2B)
private val SurfaceHigh = Color(0xFF302A3D)
private val DeckA = Color(0xFFFF668C)
private val DeckB = Color(0xFF61E4DE)
private val TextMain = Color(0xFFF7F4FA)
private val Muted = Color(0xFFB5ACBF)
private val PanelShape = RoundedCornerShape(22.dp)

private data class ArtworkColors(val primary: Color, val secondary: Color, val tertiary: Color)
private val DefaultArtworkColors = ArtworkColors(Color(0xFF245A70), Color(0xFF4B315F), Color(0xFF142C3A))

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
    onPlayPlaylist: (List<Int>) -> Unit,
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
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showPlaylists by rememberSaveable { mutableStateOf(false) }
    var selectedPlaylistId by rememberSaveable { mutableStateOf<String?>(null) }
    var showCreatePlaylist by rememberSaveable { mutableStateOf(false) }
    var showAddTracks by rememberSaveable { mutableStateOf(false) }
    var renamingPlaylistId by rememberSaveable { mutableStateOf<String?>(null) }
    var playlistName by rememberSaveable { mutableStateOf("") }
    val context = LocalContext.current
    var selectedTrackIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var playlists by remember(context) { mutableStateOf(PlaylistStore.load(context)) }
    var showLyrics by rememberSaveable { mutableStateOf(false) }
    var lyricsReload by remember { mutableIntStateOf(0) }
    var lyricsResult by remember { mutableStateOf(LyricsResult(emptyList(), false, "尚未加载")) }
    var lyricsLoading by remember { mutableStateOf(false) }
    var artworkColors by remember { mutableStateOf(DefaultArtworkColors) }
    val artworkColorCache = remember(context) { mutableMapOf<String, ArtworkColors>() }
    val animatedPrimary by androidx.compose.animation.animateColorAsState(artworkColors.primary, tween(1100), label = "artwork-primary")
    val animatedSecondary by androidx.compose.animation.animateColorAsState(artworkColors.secondary, tween(1300), label = "artwork-secondary")
    val animatedTertiary by androidx.compose.animation.animateColorAsState(artworkColors.tertiary, tween(1500), label = "artwork-tertiary")
    LaunchedEffect(currentSong?.id, currentSong?.albumArtUri) {
        val key = currentSong?.albumArtUri?.toString().orEmpty()
        artworkColors = artworkColorCache[key] ?: withContext(Dispatchers.IO) {
            extractArtworkColors(context, currentSong?.albumArtUri)
        }.also { artworkColorCache[key] = it }
    }
    val preferences = remember(context) {
        context.getSharedPreferences("sonicmix_visual_preferences", Context.MODE_PRIVATE)
    }
    var coverMotion by remember { mutableStateOf(preferences.getBoolean("cover_motion", true)) }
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
    } else tracks.indices.firstOrNull { it != currentIndex } ?: -1
    val next = tracks.getOrNull(nextIndex)
    val filtered = remember(tracks, query) {
        if (query.isBlank()) tracks else tracks.filter {
            it.title.contains(query, true) || it.artist.contains(query, true)
        }
    }
    LaunchedEffect(current?.id, lyricsReload) {
        if (current != null) {
            lyricsLoading = true
            lyricsResult = withContext(Dispatchers.IO) { LyricsRepository.load(context, current) }
            lyricsLoading = false
        } else {
            lyricsResult = LyricsResult(emptyList(), false, "尚未加载")
        }
    }
    val lyricPositionState = rememberUpdatedState(positionMs)
    val currentLyricIndex by remember(lyricsResult.lines, lyricsResult.synced) {
        derivedStateOf {
            if (lyricsResult.synced) lyricsResult.lines.indexOfLast { it.timeMs <= lyricPositionState.value }.coerceAtLeast(0)
            else -1
        }
    }
    BackHandler(enabled = showLyrics || showSettings || showPlaylists || showNowPlaying) {
        when {
            showLyrics -> showLyrics = false
            showSettings -> showSettings = false
            showPlaylists && selectedPlaylistId != null -> selectedPlaylistId = null
            showPlaylists -> showPlaylists = false
            else -> showNowPlaying = false
        }
    }

    fun savePreference(key: String, value: Boolean) {
        preferences.edit().putBoolean(key, value).apply()
    }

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
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(key = "library-title") {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("SonicMix", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = TextMain)
                                Text("YOUR MUSIC, YOUR FLOW", fontSize = 9.sp, letterSpacing = 2.sp, color = Muted)
                            }
                            IconButton(onClick = { showPlaylists = true; selectedPlaylistId = null }) {
                                Icon(Icons.Rounded.PlaylistPlay, contentDescription = "播放列表", tint = TextMain)
                            }
                            IconButton(onClick = onRefresh) {
                                Icon(Icons.Rounded.Refresh, contentDescription = "重新扫描曲库", tint = TextMain)
                            }
                            IconButton(onClick = { showSettings = true }) {
                                Icon(Icons.Rounded.Tune, contentDescription = "设置", tint = TextMain)
                            }
                        }
                    }
                    item(key = "smart-dj") {
                        SurfacePanel(Modifier.fillMaxWidth()) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(Modifier.size(38.dp).clip(CircleShape).background(DeckA.copy(alpha = .18f)), contentAlignment = Alignment.Center) {
                                    Icon(Icons.Rounded.AutoAwesome, null, tint = DeckA)
                                }
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Text("智能 DJ", fontWeight = FontWeight.SemiBold, color = TextMain, fontSize = 14.sp)
                                    Text("根据 BPM 自动排列下一首", fontSize = 11.sp, color = Muted)
                                }
                                Switch(checked = smartDjEnabled, onCheckedChange = onToggleSmartDJ)
                            }
                        }
                    }
                    item(key = "library-count") {
                        Text("曲库 · ${filtered.size} 首", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp))
                    }
                    stickyHeader(key = "library-search") {
                        Box(Modifier.fillMaxWidth().background(Color.Transparent).padding(vertical = 4.dp)) {
                            OutlinedTextField(
                                value = query, onValueChange = { query = it },
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                                singleLine = true, placeholder = { Text("搜索歌名或歌手") },
                                leadingIcon = { Icon(Icons.Rounded.Search, null) }, shape = CircleShape,
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = DeckA, unfocusedBorderColor = Color.White.copy(alpha = .14f),
                                    focusedTextColor = TextMain, unfocusedTextColor = TextMain,
                                    focusedPlaceholderColor = Muted, unfocusedPlaceholderColor = Muted,
                                    focusedContainerColor = SurfaceCard.copy(alpha = .72f),
                                    unfocusedContainerColor = SurfaceCard.copy(alpha = .62f),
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
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                                .background(if (track.id == current?.id) DeckA.copy(alpha = .13f) else Color.White.copy(alpha = .025f))
                                .clickable { if (realIndex >= 0) onSelect(realIndex) }
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Cover(track, 54.dp)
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
                    SurfacePanel(Modifier.fillMaxWidth().clickable { showNowPlaying = true }, shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp), contentPadding = 12.dp) {
                        val progress = if (currentDurationMs > 0) (positionMs.toFloat() / currentDurationMs).coerceIn(0f, 1f) else 0f
                        Column {
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth().height(3.dp),
                                color = if (activeDeck == 0) DeckA else DeckB,
                                trackColor = Color.White.copy(alpha = .10f),
                                gapSize = 0.dp,
                                drawStopIndicator = {},
                            )
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 10.dp)) {
                                Cover(current, 46.dp)
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Text(current.title, color = TextMain, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                                    Text(current!!.artist, color = Muted, fontSize = 12.sp)
                                }
                                IconButton(onClick = onTogglePlayback) {
                                    AnimatedContent(isPlaying, label = "mini-play-pause") { playing ->
                                        Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                            contentDescription = if (playing) "暂停" else "播放", tint = DeckA)
                                    }
                                }
                                IconButton(onClick = onNext) { Icon(Icons.Rounded.SkipNext, "下一首", tint = TextMain) }
                            }
                        }
                    }
                }
            }

            AnimatedVisibility(
                visible = showNowPlaying && current != null && !showLyrics,
                enter = androidx.compose.animation.fadeIn(tween(260)) + androidx.compose.animation.slideInVertically(tween(360)) { it / 5 },
                exit = if (showLyrics) androidx.compose.animation.ExitTransition.None else androidx.compose.animation.fadeOut(tween(180)) + androidx.compose.animation.slideOutVertically(tween(240)) { it / 6 },
            ) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    ArtworkFlowBackground(animatedPrimary, animatedSecondary, animatedTertiary)
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .20f), Color(0xFF08090D).copy(alpha = .70f), Color(0xFF08090D)))))
                    val coverSize = minOf(maxWidth * .82f, maxHeight * .39f)
                    val coverScale by animateFloatAsState(
                        targetValue = if (isPlaying && coverMotion) 1f else .97f,
                        animationSpec = tween(900, easing = FastOutSlowInEasing),
                        label = "cover-breathe"
                    )
                    Column(
                        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 22.dp).padding(bottom = 18.dp)
                    ) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { showNowPlaying = false }) {
                                Icon(Icons.Rounded.KeyboardArrowDown, "收起", tint = TextMain)
                            }
                            Text("正在播放", color = TextMain, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.weight(1f))
                            Text(if (isMixing) "AUTO MIX" else "NOW PLAYING",
                                color = if (activeDeck == 0) DeckA else DeckB, fontSize = 9.sp, letterSpacing = 1.6.sp)
                        }
                        Spacer(Modifier.height(12.dp))
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Box(Modifier.graphicsLayer { scaleX = coverScale; scaleY = coverScale }) {
                                Cover(current!!, coverSize, Modifier.shadow(18.dp, RoundedCornerShape(26.dp)))
                            }
                        }
                        Spacer(Modifier.height(28.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(current!!.title, color = TextMain, fontSize = 24.sp, fontWeight = FontWeight.Bold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(current!!.artist, color = Muted, fontSize = 14.sp)
                            }
                            Box(Modifier.clip(CircleShape).background(Color.White.copy(alpha = .13f)).padding(horizontal = 12.dp, vertical = 7.dp)) {
                                Text(if (isMixing) "正在混音" else "Deck ${if (activeDeck == 0) "A" else "B"}", color = TextMain, fontSize = 11.sp)
                            }
                        }
                        bpmById[current!!.id]?.let { Text("$it BPM", color = DeckB, modifier = Modifier.padding(top = 7.dp), fontSize = 12.sp) }
                        Row(
                            Modifier.fillMaxWidth().padding(top = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val previewLine = lyricsResult.lines.getOrNull(currentLyricIndex)
                            Column(
                                Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                                    .clickable { showLyrics = true }.padding(vertical = 6.dp, horizontal = 4.dp)
                            ) {
                                Text(
                                    previewLine?.originalText ?: if (lyricsLoading) "正在获取歌词…" else "暂无实时歌词",
                                    color = TextMain.copy(alpha = if (previewLine == null) .58f else 1f),
                                    fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                                if (!previewLine?.translatedText.isNullOrBlank()) {
                                    Text(previewLine!!.translatedText, color = TextMain.copy(alpha = .72f),
                                        fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            TextButton(onClick = { showLyrics = true }) {
                                Icon(Icons.Rounded.Lyrics, null, tint = TextMain, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("查看歌词", color = TextMain)
                            }
                        }
                        Spacer(Modifier.height(18.dp))
                        val progress = if (currentDurationMs > 0) (positionMs.toFloat() / currentDurationMs).coerceIn(0f, 1f) else 0f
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
                            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color.White.copy(alpha = .24f)),
                            thumb = { Box(Modifier.size(if (seekDragged) 19.dp else 14.dp).clip(CircleShape).background(Color.White)) },
                            track = { sliderState -> SliderDefaults.Track(sliderState = sliderState, drawStopIndicator = null, thumbTrackGapSize = 0.dp) },
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(time(positionMs), color = Muted, fontSize = 11.sp)
                            Text(time(currentDurationMs), color = Muted, fontSize = 11.sp)
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(Modifier.fillMaxWidth().height(76.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = onPrevious, modifier = Modifier.size(52.dp)) { Icon(Icons.Rounded.SkipPrevious, "上一首", tint = TextMain, modifier = Modifier.size(32.dp)) }
                                FilledIconButton(
                                    onClick = onTogglePlayback, modifier = Modifier.size(68.dp),
                                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color.White, contentColor = Color(0xFF101010))
                                ) {
                                    AnimatedContent(isPlaying, label = "main-play-pause") { playing ->
                                        Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                            contentDescription = null, modifier = Modifier.size(34.dp))
                                    }
                                }
                                IconButton(onClick = onNext, modifier = Modifier.size(52.dp)) { Icon(Icons.Rounded.SkipNext, "下一首", tint = TextMain, modifier = Modifier.size(32.dp)) }
                            }
                        Spacer(Modifier.height(16.dp))
                        SurfacePanel(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), contentPadding = 16.dp) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("混音台", color = TextMain, fontWeight = FontWeight.SemiBold)
                                    Text("让两首歌自然衔接", color = Muted, fontSize = 11.sp)
                                }
                                Switch(checked = autoMixEnabled, onCheckedChange = onAutoMixChange)
                            }
                            Spacer(Modifier.height(12.dp))
                            DeckLine("A", DeckA, current!!, active = activeDeck == 0, bpmById = bpmById, positionMs = positionMs)
                            Spacer(Modifier.height(12.dp))
                            DeckLine("B", DeckB, next, active = isMixing || activeDeck == 1, bpmById = bpmById, positionMs = deckBPositionMs)
                            Spacer(Modifier.height(14.dp))
                            Text("交叉淡化", color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Slider(
                                value = crossfadeValue,
                                onValueChange = onCrossfadeChange,
                                enabled = hasDeckB && (!autoMixEnabled || isMixing),
                                colors = SliderDefaults.colors(thumbColor = DeckB, activeTrackColor = DeckB),
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("A", color = DeckA, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                                Text("B", color = DeckB, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("过渡时长", color = TextMain, fontSize = 13.sp)
                                Spacer(Modifier.weight(1f))
                                Text("${transitionSecondsUi.toInt()} 秒", color = Muted, fontSize = 11.sp)
                            }
                            Slider(
                                value = transitionSecondsUi,
                                onValueChange = { transitionSecondsUi = it },
                                onValueChangeFinished = { onTransitionSecondsChange(transitionSecondsUi.toInt()) },
                                valueRange = 2f..16f, steps = 6,
                                colors = SliderDefaults.colors(thumbColor = DeckB, activeTrackColor = DeckB),
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        if (status.isNotBlank() && status != "已暂停") Text(status, color = Muted, fontSize = 10.sp, maxLines = 2)
                    }
                }
            }

            AnimatedVisibility(
                visible = showLyrics && current != null,
                enter = androidx.compose.animation.fadeIn(tween(320)),
                exit = androidx.compose.animation.fadeOut(tween(220)),
            ) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val lyricLines = lyricsResult.lines
                    val activeLyricIndex = currentLyricIndex
                    val lyricListState = rememberLazyListState()
                    val density = androidx.compose.ui.platform.LocalDensity.current
                    var userBrowsing by remember(current?.id) { mutableStateOf(false) }
                    var autoScrolling by remember { mutableStateOf(false) }

                    LaunchedEffect(activeLyricIndex, lyricsResult.synced, userBrowsing) {
                        if (activeLyricIndex >= 0 && lyricLines.isNotEmpty() && !userBrowsing) {
                            autoScrolling = true
                            lyricListState.animateScrollToItem(
                                activeLyricIndex,
                                scrollOffset = -with(density) { 112.dp.roundToPx() }
                            )
                            autoScrolling = false
                        }
                    }
                    LaunchedEffect(lyricListState) {
                        snapshotFlow { lyricListState.isScrollInProgress }.collect { scrolling ->
                            if (scrolling && !autoScrolling) userBrowsing = true
                        }
                    }
                    LyricsFlowBackground(artworkColors.primary, artworkColors.secondary, artworkColors.tertiary)
                    Box(
                        Modifier.fillMaxSize().background(
                            Brush.verticalGradient(
                                listOf(
                                    Color.Black.copy(alpha = .12f),
                                    Color(0xFF090A10).copy(alpha = .34f),
                                    Color(0xFF07080D).copy(alpha = .78f)
                                )
                            )
                        )
                    )
                    Column(
                        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
                            .padding(horizontal = 20.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth().height(54.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(onClick = { showLyrics = false }, modifier = Modifier.size(44.dp)) {
                                Icon(Icons.Rounded.ArrowBack, "返回播放页", tint = TextMain)
                            }
                            Column(
                                Modifier.weight(1f).padding(horizontal = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    current!!.title,
                                    color = TextMain,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    current.artist,
                                    color = Color.White.copy(alpha = .62f),
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            IconButton(
                                onClick = { lyricsReload++ },
                                enabled = !lyricsLoading,
                                modifier = Modifier.size(44.dp)
                            ) {
                                Icon(Icons.Rounded.Refresh, "刷新歌词", tint = TextMain)
                            }
                        }

                        Row(
                            Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                when {
                                    lyricsLoading -> "正在获取歌词…"
                                    lyricsResult.isEmpty -> "暂时没有匹配到歌词"
                                    else -> lyricsResult.source
                                },
                                color = Color.White.copy(alpha = .52f),
                                fontSize = 10.sp,
                                modifier = Modifier.weight(1f)
                            )
                            if (userBrowsing && lyricsResult.synced) {
                                TextButton(
                                    onClick = {
                                        userBrowsing = false
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Icon(Icons.Rounded.MyLocation, null, tint = Color.White.copy(alpha = .8f), modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("回到当前", color = Color.White.copy(alpha = .82f), fontSize = 10.sp)
                                }
                            }
                        }

                        when {
                            lyricsLoading -> {
                                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(color = Color.White.copy(alpha = .9f))
                                }
                            }
                            lyricLines.isEmpty() -> {
                                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Icon(Icons.Rounded.MusicOff, null, tint = Color.White.copy(alpha = .62f), modifier = Modifier.size(42.dp))
                                        Spacer(Modifier.height(12.dp))
                                        Text("暂时没有匹配到歌词", color = TextMain, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            "检查网络，或在歌曲同目录放置同名 .lrc 文件",
                                            color = Color.White.copy(alpha = .58f),
                                            fontSize = 11.sp
                                        )
                                        TextButton(onClick = { lyricsReload++ }) {
                                            Text("重新获取", color = Color.White)
                                        }
                                    }
                                }
                            }
                            else -> {
                                LazyColumn(
                                    state = lyricListState,
                                    modifier = Modifier.weight(1f).fillMaxWidth(),
                                    contentPadding = PaddingValues(
                                        top = 104.dp,
                                        bottom = 112.dp,
                                        start = 2.dp,
                                        end = 2.dp
                                    ),
                                    verticalArrangement = Arrangement.spacedBy(22.dp)
                                ) {
                                    itemsIndexed(lyricLines) { index, line ->
                                        val active = index == activeLyricIndex
                                        val emphasis by animateFloatAsState(
                                            targetValue = if (active) 1f else 0f,
                                            animationSpec = spring(
                                                dampingRatio = Spring.DampingRatioNoBouncy,
                                                stiffness = Spring.StiffnessMediumLow
                                            ),
                                            label = "lyric-focus-$index"
                                        )
                                        Column(
                                            Modifier.fillMaxWidth()
                                                .clip(RoundedCornerShape(12.dp))
                                                .clickable(enabled = lyricsResult.synced) {
                                                    onSeek(line.timeMs)
                                                    userBrowsing = false
                                                }
                                                .graphicsLayer {
                                                    alpha = .35f + .65f * emphasis
                                                    scaleX = .985f + .015f * emphasis
                                                    scaleY = .985f + .015f * emphasis
                                                }
                                                .padding(vertical = 5.dp, horizontal = 4.dp)
                                        ) {
                                            Text(
                                                text = line.originalText,
                                                color = Color.White,
                                                fontSize = (19f + 8f * emphasis).sp,
                                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                                lineHeight = (28f + 8f * emphasis).sp
                                            )
                                            if (line.translatedText.isNotBlank()) {
                                                Text(
                                                    text = line.translatedText,
                                                    color = Color.White.copy(alpha = .75f),
                                                    fontSize = (14f + 7f * emphasis).sp,
                                                    fontWeight = FontWeight.Normal,
                                                    lineHeight = (21f + 5f * emphasis).sp
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        LyricsTransportControls(
                            positionMs = positionMs,
                            durationMs = currentDurationMs,
                            isPlaying = isPlaying,
                            onSeek = onSeek,
                            onTogglePlayback = onTogglePlayback
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = showPlaylists,
                enter = androidx.compose.animation.fadeIn(tween(180)) + androidx.compose.animation.slideInVertically(tween(260)) { it / 8 },
                exit = androidx.compose.animation.fadeOut(tween(140)),
            ) {
                val selectedPlaylist = playlists.firstOrNull { it.id == selectedPlaylistId }
                fun persistPlaylists(updated: List<UserPlaylist>) {
                    playlists = updated
                    PlaylistStore.save(context, updated)
                }
                Box(Modifier.fillMaxSize().background(Ink).statusBarsPadding().navigationBarsPadding()) {
                    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp)) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = {
                                if (selectedPlaylistId != null) selectedPlaylistId = null else showPlaylists = false
                            }) { Icon(Icons.Rounded.ArrowBack, "返回", tint = TextMain) }
                            Column(Modifier.weight(1f)) {
                                Text(if (selectedPlaylist == null) "你的播放列表" else selectedPlaylist.name,
                                    color = TextMain, fontSize = 21.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(if (selectedPlaylist == null) "PLAYLISTS" else "${selectedPlaylist.trackIds.size} 首歌曲",
                                    color = Muted, fontSize = 9.sp, letterSpacing = 1.5.sp)
                            }
                            if (selectedPlaylist == null) {
                                IconButton(onClick = { playlistName = ""; renamingPlaylistId = null; showCreatePlaylist = true }) {
                                    Icon(Icons.Rounded.Add, "新建播放列表", tint = TextMain)
                                }
                            } else {
                                IconButton(onClick = {
                                    playlistName = selectedPlaylist.name
                                    renamingPlaylistId = selectedPlaylist.id
                                    showCreatePlaylist = true
                                }) { Icon(Icons.Rounded.Edit, "重命名", tint = TextMain) }
                                IconButton(onClick = {
                                    persistPlaylists(playlists.filterNot { it.id == selectedPlaylist.id })
                                    selectedPlaylistId = null
                                }) { Icon(Icons.Rounded.DeleteOutline, "删除播放列表", tint = Color(0xFFFF7B86)) }
                            }
                        }
                        if (selectedPlaylist == null) {
                            if (playlists.isEmpty()) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Icon(Icons.Rounded.QueueMusic, null, tint = Muted, modifier = Modifier.size(48.dp))
                                        Spacer(Modifier.height(12.dp))
                                        Text("还没有播放列表", color = TextMain, fontWeight = FontWeight.SemiBold)
                                        Text("创建一个列表，整理你喜欢的音乐", color = Muted, fontSize = 12.sp)
                                        FilledTonalButton(onClick = { playlistName = ""; renamingPlaylistId = null; showCreatePlaylist = true }) {
                                            Icon(Icons.Rounded.Add, null); Spacer(Modifier.width(6.dp)); Text("创建播放列表")
                                        }
                                    }
                                }
                            } else {
                                LazyColumn(contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    itemsIndexed(playlists, key = { _, item -> item.id }) { _, playlist ->
                                        Row(
                                            Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                                                .background(SurfaceCard).clickable { selectedPlaylistId = playlist.id }
                                                .padding(12.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            PlaylistCover(playlist, tracks, 66.dp)
                                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                                Text(playlist.name, color = TextMain, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text("${playlist.trackIds.size} 首歌曲", color = Muted, fontSize = 11.sp)
                                            }
                                            Icon(Icons.Rounded.ChevronRight, null, tint = Muted)
                                        }
                                    }
                                }
                            }
                        } else {
                            val playlistTracks = selectedPlaylist.trackIds.mapNotNull { id -> tracks.firstOrNull { it.id == id } }
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                                PlaylistCover(selectedPlaylist, tracks, 112.dp)
                                Column(Modifier.weight(1f).padding(start = 16.dp)) {
                                    Text("由你创建", color = Muted, fontSize = 11.sp)
                                    Text("${playlistTracks.size} 首歌曲", color = TextMain, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        FilledIconButton(
                                            onClick = { onPlayPlaylist(playlistTracks.mapNotNull { track -> tracks.indexOfFirst { it.id == track.id }.takeIf { it >= 0 } }); showPlaylists = false; selectedPlaylistId = null },
                                            enabled = playlistTracks.isNotEmpty(),
                                            colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color.White, contentColor = Ink)
                                        ) { Icon(Icons.Rounded.PlayArrow, "播放列表") }
                                        Spacer(Modifier.width(10.dp))
                                        OutlinedButton(onClick = { selectedTrackIds = emptySet(); showAddTracks = true }) {
                                            Icon(Icons.Rounded.Add, null); Spacer(Modifier.width(4.dp)); Text("添加歌曲")
                                        }
                                    }
                                }
                            }
                            if (playlistTracks.isEmpty()) {
                                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    Text("这个列表还是空的，添加一些歌曲吧", color = Muted, fontSize = 12.sp)
                                }
                            } else {
                                LazyColumn(contentPadding = PaddingValues(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    itemsIndexed(playlistTracks, key = { _, track -> track.id }) { _, track ->
                                        val trackIndex = tracks.indexOfFirst { it.id == track.id }
                                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable { if (trackIndex >= 0) onSelect(trackIndex) }.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Cover(track, 46.dp)
                                            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                                                Text(track.title, color = TextMain, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                                                Text(track.artist, color = Muted, fontSize = 11.sp, maxLines = 1)
                                            }
                                            IconButton(onClick = {
                                                persistPlaylists(playlists.map { item ->
                                                    if (item.id == selectedPlaylist.id) item.copy(trackIds = item.trackIds.filterNot { it == track.id }) else item
                                                })
                                            }) { Icon(Icons.Rounded.Close, "从列表移除", tint = Muted) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (showCreatePlaylist) {
                    AlertDialog(
                        onDismissRequest = { showCreatePlaylist = false },
                        title = { Text(if (renamingPlaylistId == null) "新建播放列表" else "重命名播放列表") },
                        text = {
                            OutlinedTextField(value = playlistName, onValueChange = { playlistName = it },
                                singleLine = true, label = { Text("列表名称") })
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                val name = playlistName.trim()
                                if (name.isNotEmpty()) {
                                    val updated = if (renamingPlaylistId == null) playlists + PlaylistStore.create(name)
                                    else playlists.map { if (it.id == renamingPlaylistId) it.copy(name = name) else it }
                                    persistPlaylists(updated)
                                }
                                showCreatePlaylist = false
                            }) { Text("保存") }
                        },
                        dismissButton = { TextButton(onClick = { showCreatePlaylist = false }) { Text("取消") } }
                    )
                }
                if (showAddTracks && selectedPlaylist != null) {
                    AlertDialog(
                        onDismissRequest = { showAddTracks = false },
                        title = { Text("添加歌曲") },
                        text = {
                            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                                itemsIndexed(tracks, key = { _, track -> track.id }) { _, track ->
                                    val checked = track.id in selectedTrackIds || track.id in selectedPlaylist.trackIds
                                    Row(Modifier.fillMaxWidth().clickable {
                                        selectedTrackIds = if (track.id in selectedTrackIds) selectedTrackIds - track.id else selectedTrackIds + track.id
                                    }.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Cover(track, 38.dp)
                                        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                                            Text(track.title, color = TextMain, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                                            Text(track.artist, color = Muted, fontSize = 10.sp, maxLines = 1)
                                        }
                                        Checkbox(checked = checked, onCheckedChange = {
                                            selectedTrackIds = if (it) selectedTrackIds + track.id else selectedTrackIds - track.id
                                        }, enabled = track.id !in selectedPlaylist.trackIds)
                                    }
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                persistPlaylists(playlists.map { item ->
                                    if (item.id == selectedPlaylist.id) item.copy(trackIds = (item.trackIds + selectedTrackIds).distinct()) else item
                                })
                                showAddTracks = false
                            }) { Text("添加") }
                        },
                        dismissButton = { TextButton(onClick = { showAddTracks = false }) { Text("取消") } }
                    )
                }
            }

            AnimatedVisibility(
                visible = showSettings,
                enter = androidx.compose.animation.fadeIn(tween(220)) + androidx.compose.animation.slideInVertically(tween(300)) { it / 7 },
                exit = androidx.compose.animation.fadeOut(tween(160)) + androidx.compose.animation.slideOutVertically(tween(220)) { it / 7 },
            ) {
                Box(Modifier.fillMaxSize().background(Ink.copy(alpha = .98f))) {
                    Column(
                        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
                            .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
                    ) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { showSettings = false }) { Icon(Icons.Rounded.ArrowBack, "返回", tint = TextMain) }
                            Column(Modifier.weight(1f)) {
                                Text("外观与效果", color = TextMain, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                                Text("PERSONALIZE YOUR SONICMIX", color = Muted, fontSize = 9.sp, letterSpacing = 1.5.sp)
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Text("播放动效", color = DeckA, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        Spacer(Modifier.height(10.dp))
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            SettingsSwitchRow(
                                icon = Icons.Rounded.Album,
                                title = "封面呼吸动画",
                                description = "播放时封面轻微缩放",
                                checked = coverMotion,
                                onCheckedChange = { coverMotion = it; savePreference("cover_motion", it) }
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        Text("提示：关闭封面动画可减少视觉动效；设置会自动保存。", color = Muted, fontSize = 11.sp, lineHeight = 17.sp)
                        Spacer(Modifier.height(28.dp))
                    }
                }
            }
        }
    }
}


@Composable
private fun LyricsTransportControls(
    positionMs: Long,
    durationMs: Long,
    isPlaying: Boolean,
    onSeek: (Long) -> Unit,
    onTogglePlayback: () -> Unit
) {
    var seeking by remember { mutableStateOf(false) }
    var seekProgress by remember { mutableFloatStateOf(0f) }
    val progress = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    LaunchedEffect(positionMs, durationMs, seeking) {
        if (!seeking) seekProgress = progress
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp)
            .shadow(18.dp, RoundedCornerShape(24.dp)),
        shape = RoundedCornerShape(24.dp),
        color = Color.White.copy(alpha = .105f),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = .16f))
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Slider(
                value = if (seeking) seekProgress else progress,
                onValueChange = { seekProgress = it; seeking = true },
                onValueChangeFinished = {
                    onSeek((seekProgress * durationMs).toLong())
                    seeking = false
                },
                enabled = durationMs > 0L,
                modifier = Modifier.fillMaxWidth().height(26.dp),
                colors = SliderDefaults.colors(
                    thumbColor = Color.White,
                    activeTrackColor = Color.White,
                    inactiveTrackColor = Color.White.copy(alpha = .24f)
                )
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(time(if (seeking) (seekProgress * durationMs).toLong() else positionMs),
                    color = Color.White.copy(alpha = .66f), fontSize = 10.sp)
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onTogglePlayback, modifier = Modifier.size(42.dp)) {
                    Icon(if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        if (isPlaying) "暂停" else "播放", tint = Color.White, modifier = Modifier.size(28.dp))
                }
                Spacer(Modifier.weight(1f))
                Text(time(durationMs), color = Color.White.copy(alpha = .66f), fontSize = 10.sp)
            }
        }
    }
}

@Composable
private fun ArtworkFlowBackground(primary: Color, secondary: Color, tertiary: Color) {
    val motion = rememberInfiniteTransition(label = "artwork-flow")
    val phase by motion.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(16000, easing = LinearEasing), repeatMode = RepeatMode.Reverse),
        label = "artwork-flow-phase"
    )
    Canvas(Modifier.fillMaxSize()) {
        drawRect(Color(0xFF08090D))
        val w = size.width
        val h = size.height
        val driftX = w * (0.18f + phase * 0.36f)
        val driftY = h * (0.10f + (1f - phase) * 0.18f)
        drawRect(
            brush = Brush.linearGradient(
                colors = listOf(primary.copy(alpha = 0.52f), secondary.copy(alpha = 0.38f), tertiary.copy(alpha = 0.32f), Color(0xFF08090D)),
                start = Offset(driftX, 0f),
                end = Offset(w - driftX * 0.35f, h * 0.82f)
            )
        )
        drawCircle(
            brush = Brush.radialGradient(listOf(primary.copy(alpha = 0.34f), primary.copy(alpha = 0.10f), Color.Transparent), center = Offset(w * (0.18f + phase * 0.30f), h * 0.12f), radius = size.minDimension * 0.78f),
            radius = size.minDimension * 0.78f,
            center = Offset(w * (0.18f + phase * 0.30f), h * 0.12f)
        )
        drawCircle(
            brush = Brush.radialGradient(listOf(secondary.copy(alpha = 0.28f), secondary.copy(alpha = 0.08f), Color.Transparent), center = Offset(w * (0.88f - phase * 0.28f), h * 0.48f), radius = size.minDimension * 0.72f),
            radius = size.minDimension * 0.72f,
            center = Offset(w * (0.88f - phase * 0.28f), h * 0.48f)
        )
    }
}

private fun extractArtworkColors(context: Context, uri: Uri?): ArtworkColors {
    if (uri == null) return DefaultArtworkColors
    return try {
        val options = BitmapFactory.Options().apply { inSampleSize = 4 }
        val bitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        } ?: return DefaultArtworkColors
        try {
            val palette = Palette.from(bitmap).maximumColorCount(16).generate()
            val dominant = palette.dominantSwatch?.rgb ?: 0xFF31566A.toInt()
            val primary = palette.vibrantSwatch?.rgb ?: palette.lightVibrantSwatch?.rgb ?: dominant
            val secondary = palette.mutedSwatch?.rgb ?: palette.darkVibrantSwatch?.rgb ?: dominant
            val tertiary = palette.darkMutedSwatch?.rgb ?: palette.darkVibrantSwatch?.rgb ?: dominant
            ArtworkColors(Color(primary), Color(secondary), Color(tertiary))
        } finally {
            bitmap.recycle()
        }
    } catch (_: Throwable) {
        DefaultArtworkColors
    }
}

@Composable
private fun LyricsFlowBackground(
    primary: Color,
    secondary: Color,
    tertiary: Color,
) {
    Canvas(Modifier.fillMaxSize()) {
        drawRect(Color(0xFF080910))
        val radius = size.maxDimension * .82f
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(primary.copy(alpha = .58f), primary.copy(alpha = .22f), Color.Transparent),
                center = Offset(size.width * .22f, size.height * .28f),
                radius = radius
            ),
            radius = radius,
            center = Offset(size.width * .22f, size.height * .28f)
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(secondary.copy(alpha = .48f), secondary.copy(alpha = .18f), Color.Transparent),
                center = Offset(size.width * .82f, size.height * .72f),
                radius = radius * .88f
            ),
            radius = radius * .88f,
            center = Offset(size.width * .82f, size.height * .72f)
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(tertiary.copy(alpha = .34f), Color.Transparent),
                center = Offset(size.width * .56f, size.height * .48f),
                radius = radius * .72f
            ),
            radius = radius * .72f,
            center = Offset(size.width * .56f, size.height * .48f)
        )
    }
}

@Composable
private fun SurfacePanel(
    modifier: Modifier = Modifier,
    shape: androidx.compose.ui.graphics.Shape = PanelShape,
    contentPadding: androidx.compose.ui.unit.Dp = 0.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier.clip(shape)
            .background(SurfaceCard)
            .border(1.dp, Color.White.copy(alpha = .07f), shape)
            .padding(contentPadding),
        content = content,
    )
}

@Composable
private fun SettingsSwitchRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(38.dp).clip(RoundedCornerShape(13.dp)).background(DeckB.copy(alpha = .12f)), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = DeckB, modifier = Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(title, color = TextMain, fontWeight = FontWeight.Medium, fontSize = 13.sp)
            Text(description, color = Muted, fontSize = 10.sp, lineHeight = 14.sp)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun Cover(track: Track, size: androidx.compose.ui.unit.Dp, modifier: Modifier = Modifier) {
    Box(
        modifier.size(size).clip(RoundedCornerShape(15.dp)).background(SurfaceHigh),
        contentAlignment = Alignment.Center
    ) {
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
        Box(Modifier.size(30.dp).clip(CircleShape).background(color.copy(alpha = if (active) 1f else .28f)),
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
    val s = ms.coerceAtLeast(0L) / 1000L
    return "%d:%02d".format(s / 60, s % 60)
}

@Composable
private fun PlaylistCover(playlist: UserPlaylist, tracks: List<Track>, size: androidx.compose.ui.unit.Dp) {
    val covers = playlist.trackIds.mapNotNull { id -> tracks.firstOrNull { it.id == id }?.albumArtUri }
    Box(Modifier.size(size).clip(RoundedCornerShape(14.dp)).background(SurfaceHigh)) {
        if (covers.isEmpty()) {
            Icon(Icons.Rounded.QueueMusic, null, tint = Muted, modifier = Modifier.align(Alignment.Center).size(size * .42f))
        } else {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.weight(1f)) {
                    PlaylistCoverCell(covers.getOrNull(0), Modifier.weight(1f).fillMaxHeight())
                    PlaylistCoverCell(covers.getOrNull(1), Modifier.weight(1f).fillMaxHeight())
                }
                Row(Modifier.weight(1f)) {
                    PlaylistCoverCell(covers.getOrNull(2), Modifier.weight(1f).fillMaxHeight())
                    PlaylistCoverCell(covers.getOrNull(3), Modifier.weight(1f).fillMaxHeight())
                }
            }
        }
    }
}

@Composable
private fun PlaylistCoverCell(uri: android.net.Uri?, modifier: Modifier) {
    Box(modifier.background(SurfaceHigh), contentAlignment = Alignment.Center) {
        if (uri != null) AsyncImage(model = uri, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        else Icon(Icons.Rounded.MusicNote, null, tint = Muted.copy(alpha = .5f), modifier = Modifier.size(18.dp))
    }
}
