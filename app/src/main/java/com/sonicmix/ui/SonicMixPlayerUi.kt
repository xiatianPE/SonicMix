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
import com.sonicmix.audio.NativeAudio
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

private val PanelShape = RoundedCornerShape(24.dp)
private const val LYRIC_LOOKAHEAD_MS = 120L

private data class ArtworkColors(val primary: Color, val secondary: Color, val tertiary: Color)
private val DefaultArtworkColors = ArtworkColors(Color(0xFF245A70), Color(0xFF4B315F), Color(0xFF142C3A))

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class, ExperimentalSharedTransitionApi::class)
@Composable
fun SonicMixPlayerUi(
    tracks: List<Track>,
    currentIndex: Int,
    currentSong: Track?,
    currentDurationMs: Long,
    loudnessDone: Int = 0,
    loudnessTotal: Int = 0,
    isPlaying: Boolean,
    isMixing: Boolean,
    /** 以 lambda 传入：只有真正显示进度的小组件去读取，避免整个界面随播放进度每 200ms 重组。 */
    positionMs: () -> Long,
    deckBPositionMs: () -> Long,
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
    onRetryAudioOutput: () -> Unit,
    onRefresh: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var showSearch by rememberSaveable { mutableStateOf(false) }
    var showNowPlaying by rememberSaveable { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showDeveloper by rememberSaveable { mutableStateOf(false) }
    var showPlaylists by rememberSaveable { mutableStateOf(false) }
    var selectedPlaylistId by rememberSaveable { mutableStateOf<String?>(null) }
    var showCreatePlaylist by rememberSaveable { mutableStateOf(false) }
    var showAddTracks by rememberSaveable { mutableStateOf(false) }
    var renamingPlaylistId by rememberSaveable { mutableStateOf<String?>(null) }
    var playlistName by rememberSaveable { mutableStateOf("") }
    val context = LocalContext.current
    val hapticFeedback = LocalHapticFeedback.current
    var trackChangeDirection by remember { mutableIntStateOf(1) }
    // HazeState 在页面生命周期内保持稳定，搜索展开/收起只改变覆盖层，不重建背景渲染树。
    val hazeState = remember { HazeState() }
    val libraryListState = rememberLazyListState() // 提到 key 外面，重建列表时滚动位置不丢
    var selectedTrackIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var playlists by remember(context) { mutableStateOf(PlaylistStore.load(context)) }
    var showLyrics by rememberSaveable { mutableStateOf(false) }
    var showOutputDeviceMenu by remember { mutableStateOf(false) }
    var selectedOutputDeviceId by rememberSaveable { mutableIntStateOf(-1) }
    var switchingOutputDevice by remember { mutableStateOf(false) }
    val uiScope = rememberCoroutineScope()
    var lyricsReload by remember { mutableIntStateOf(0) }
    var lyricsResult by remember { mutableStateOf(LyricsResult(emptyList(), false, "尚未加载")) }
    var lyricsLoading by remember { mutableStateOf(false) }
    var artworkColors by remember { mutableStateOf(DefaultArtworkColors) }
    val artworkColorCache = remember(context) { mutableMapOf<String, ArtworkColors>() }
    val animatedPrimary = androidx.compose.animation.animateColorAsState(artworkColors.primary, tween(1100), label = "artwork-primary")
    val animatedSecondary = androidx.compose.animation.animateColorAsState(artworkColors.secondary, tween(1300), label = "artwork-secondary")
    val animatedTertiary = androidx.compose.animation.animateColorAsState(artworkColors.tertiary, tween(1500), label = "artwork-tertiary")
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
    var showTranslation by remember { mutableStateOf(preferences.getBoolean("lyrics_translation", true)) }
    var miniSubtitleMode by remember {
        mutableStateOf(preferences.getString("mini_subtitle_mode", "artist") ?: "artist")
    }
    var showSubtitleOptions by rememberSaveable { mutableStateOf(false) }
    var flowMotion by remember { mutableStateOf(preferences.getBoolean("flow_motion", true)) }
    var themeMode by remember { mutableStateOf(ThemeMode.fromName(preferences.getString("theme_mode", null))) }
    val audioPreferences = remember(context) {
        context.getSharedPreferences("sonicmix_audio_preferences", Context.MODE_PRIVATE)
    }
    val newEngineRouteMode by produceState(false) {
        while (true) {
            value = com.sonicmix.PlaybackController.peek()?.isNewEngineActive() == true ||
                audioPreferences.getString("playback_engine", "legacy") == "new"
            kotlinx.coroutines.delay(1000)
        }
    }
    var decoderMode by remember(context) { mutableStateOf(DecoderCatalog.readMode(context)) }
    val availableAudioDecoders = remember { DecoderCatalog.listAudioDecoders() }
    var showDecoderList by rememberSaveable { mutableStateOf(false) }
    var transitionSecondsUi by remember(transitionSeconds) { mutableFloatStateOf(transitionSeconds.toFloat()) }
    val current = currentSong
    var audioInfo by remember(current?.id) { mutableStateOf("正在读取音频信息…") }
    LaunchedEffect(current?.id, current?.uri) {
        audioInfo = if (current == null) "暂无音频信息" else withContext(Dispatchers.IO) {
            readAudioInfo(context, current.uri)
        }
    }
    val queuePosition = displayOrder.indexOf(currentIndex)
    val nextIndex = if (displayOrder.size > 1 && queuePosition >= 0) {
        displayOrder[(queuePosition + 1) % displayOrder.size]
    } else tracks.indices.firstOrNull { it != currentIndex } ?: -1
    val next = tracks.getOrNull(nextIndex)
    val indexById = remember(tracks) {
        HashMap<Long, Int>(tracks.size * 2).also { map -> tracks.forEachIndexed { index, track -> map[track.id] = index } }
    }
    val filtered = remember(tracks, query) {
        if (query.isBlank()) tracks else tracks.filter {
            it.title.contains(query, true) || it.artist.contains(query, true)
        }
    }
    LaunchedEffect(current?.id, lyricsReload) {
        // 先清空，避免切歌后（或网络较慢时）还显示上一首的歌词
        lyricsResult = LyricsResult(emptyList(), false, "尚未加载")
        if (current != null) {
            lyricsLoading = true
            lyricsResult = withContext(Dispatchers.IO) { LyricsRepository.load(context, current) }
            lyricsLoading = false
        } else {
            lyricsLoading = false
        }
    }
    val positionProvider by rememberUpdatedState(positionMs)
    // derivedStateOf：进度每 200ms 变化，但只有“当前行”真的换了，读取它的地方才会更新
    val lyricIndexState = remember(lyricsResult) {
        derivedStateOf {
            if (lyricsResult.synced) {
                // 进度 200ms 刷新一次，提前 120ms 取行，抵消平均延迟，让高亮更跟手
                lyricsResult.lines.activeIndexAt(positionProvider() + LYRIC_LOOKAHEAD_MS).coerceAtLeast(0)
            } else -1
        }
    }
    val currentLyricLine = lyricsResult.lines.getOrNull(lyricIndexState.value)
    val miniSubtitleText = when (miniSubtitleMode) {
        "lyrics" -> currentLyricLine?.originalText ?: if (lyricsLoading) "正在获取歌词…" else "暂无实时歌词"
        "translation" -> currentLyricLine?.translatedText?.takeIf { it.isNotBlank() }
            ?: currentLyricLine?.originalText?.takeIf { it.isNotBlank() }
            ?: if (lyricsLoading) "正在获取歌词…" else "暂无实时歌词"
        "bilingual" -> listOfNotNull(
            currentLyricLine?.originalText?.takeIf { it.isNotBlank() },
            currentLyricLine?.translatedText?.takeIf { it.isNotBlank() },
        ).joinToString("\n").ifBlank { if (lyricsLoading) "正在获取歌词…" else "暂无双语歌词" }
        else -> current?.artist.orEmpty()
    }
    fun closeSearch() {
        showSearch = false
        query = ""
    }

    BackHandler(enabled = showSearch || showLyrics || showDeveloper || showSettings || showPlaylists || showNowPlaying) {
        when {
            showDeveloper -> showDeveloper = false
            showSearch -> closeSearch()
            showLyrics -> showLyrics = false
            showSettings -> showSettings = false
            showPlaylists && selectedPlaylistId != null -> selectedPlaylistId = null
            showPlaylists -> showPlaylists = false
            else -> showNowPlaying = false
        }
    }

    fun skipNextWithFeedback() {
        trackChangeDirection = 1
        hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onNext()
    }

    fun skipPreviousWithFeedback() {
        trackChangeDirection = -1
        hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onPrevious()
    }

    fun savePreference(key: String, value: Boolean) {
        preferences.edit().putBoolean(key, value).apply()
    }

    SonicTheme(themeMode) {
        SharedTransitionLayout {
        // 纯净 Haze：不叠加白色/黑色/专辑色 Tint，让胶囊中心只显示实时模糊背景。
        val capsuleHazeStyle = HazeStyle(
            backgroundColor = Color.Transparent,
            tints = emptyList(),
            blurRadius = 3.dp,
            noiseFactor = 0f,
            fallbackTint = HazeTint(Color.Transparent),
        )
        // 非均匀边缘光：只描边，不向胶囊内部铺设渐变或光晕。
        val capsuleHighlight = Brush.linearGradient(
            listOf(
                Color.White.copy(alpha = 0.16f),
                Color.White.copy(alpha = 0.10f),
                Color.White.copy(alpha = 0.13f),
            )
        )
        Box(Modifier.fillMaxSize()) {
            // 流光底景同时作为 Haze 源：胶囊后面始终有不透明的彩色内容可供高斯模糊与折射。
            key(Unit) {
            Box(
                Modifier.fillMaxSize()
                    .hazeSource(state = hazeState)
                    .ambientBackground(
                        // 与播放页/歌词页统一：流光随专辑封面取色；没有正在播放的歌时回退系统主题色
                        tintA = if (current != null) animatedPrimary else null,
                        tintB = if (current != null) animatedSecondary else null,
                        tintC = if (current != null) animatedTertiary else null,
                        animate = flowMotion && !(showNowPlaying || showSettings || showPlaylists || showLyrics),
                        strength = 1.3f,
                    )
            )
            }
            val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            Box(Modifier.fillMaxSize().statusBarsPadding()) {
                key(Unit) {
                LazyColumn(
                    state = libraryListState,
                    modifier = Modifier.fillMaxSize().hazeSource(state = hazeState),
                    // 底部留出胶囊播放器的高度，列表可以滚到胶囊下面被它“透出”
                    contentPadding = PaddingValues(
                        start = 12.dp, end = 12.dp,
                        bottom = navBottom + 92.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    item(key = "library-title") {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("SonicMix", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = TextMain, letterSpacing = (-0.5).sp)
                            }
                        }
                    }
                    item(key = "library-count") {
                        Text("曲库 · ${filtered.size} 首", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                    }
                    if (status == AUDIO_OUTPUT_UNAVAILABLE_STATUS) {
                        item(key = "library-output-unavailable") {
                            AudioOutputUnavailableBanner(onRetryAudioOutput)
                        }
                    } else if (status.isNotBlank() && status != "已暂停") {
                        item(key = "library-status") {
                            Text(status, color = Muted, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    itemsIndexed(filtered, key = { _, track -> track.id }) { _, track ->
                        val realIndex = indexById[track.id] ?: -1
                        val isCurrentTrack = track.id == current?.id
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (isCurrentTrack) DeckA.copy(alpha = .14f) else Color.Transparent)
                                .clickable { if (realIndex >= 0) onSelect(realIndex) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Cover(track, 48.dp, corner = 12.dp)
                            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                                Text(track.title, color = if (track.id == current?.id) DeckA else TextMain,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium, fontSize = 15.sp)
                                Text(track.artist, color = Muted, fontSize = 12.sp,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            val bpm = bpmById[track.id]
                            Text(bpm?.let { "$it BPM" } ?: if (bpmAnalyzing[track.id] == true) "分析中" else time(track.durationMs),
                                color = Muted, fontSize = 10.sp)
                        }
                    }
                }
                }
                // 三段式对称悬浮栏：左右圆形控制键 + 中央弹性胶囊。
            Box(
                Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 0.dp)
                    .padding(bottom = navBottom + 8.dp)
            ) {
                val dockContentProgress by animateFloatAsState(
                    targetValue = if (showSearch) 0f else 1f,
                    animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
                    label = "dock-content-collapse",
                )
                // 底部悬浮栏的玻璃节点在搜索期间被淡出到 alpha=0，返回后其 Haze/AGSL 图层可能失效；
                // 搜索开合时重建底部玻璃节点，确保 alpha 恢复后 Haze/AGSL 效果重新附着。
                // 搜索期间开始播放时 current 由 null 变为非空，胶囊的玻璃节点是在 alpha≈0 的图层里首次创建的，
                // 返回后 Haze 不会重新取景；因此把 current 是否存在也加入 key，并且 alpha 不再降到 0
                // （alpha==0 时整层被跳过绘制，Haze/AGSL 的缓存图层得不到刷新）。
                key(showSearch, current != null) {
                Row(
                    Modifier.fillMaxWidth().graphicsLayer {
                        alpha = dockContentProgress.coerceAtLeast(0.01f)
                        scaleX = 0.96f + 0.04f * dockContentProgress
                        scaleY = 0.96f + 0.04f * dockContentProgress
                        translationY = (1f - dockContentProgress) * 5.dp.toPx()
                    },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    LiquidGlassIconButton(
                        hazeState = hazeState,
                        hazeStyle = capsuleHazeStyle,
                        icon = Icons.Rounded.Tune,
                        contentDescription = "设置",
                        onClick = { showSettings = true },
                        size = 52.dp,
                    )
                    if (current != null) {
                        val capsuleShape = RoundedCornerShape(50)
                        val miniOffset = remember(current.id) { Animatable(0f) }
                        AnimatedVisibility(
                            visible = !showNowPlaying,
                            modifier = Modifier.weight(1f),
                            enter = androidx.compose.animation.EnterTransition.None,
                            exit = androidx.compose.animation.ExitTransition.None,
                        ) {
                            val visibilityScope = this
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(56.dp)
                                    .sharedBounds(
                                        sharedContentState = rememberSharedContentState(key = "player_container"),
                                        animatedVisibilityScope = visibilityScope,
                                        boundsTransform = { _, _ -> spring(dampingRatio = 0.92f, stiffness = 320f) },
                                    )
                                    .liquidGlassFrame(capsuleShape)
                                    .clipToBounds()
                                    .pointerInput(current.id) {
                                        var dragDistance = 0f
                                        var thresholdReached = false
                                        val threshold = 60.dp.toPx()
                                        detectHorizontalDragGestures(
                                            onDragStart = {
                                                dragDistance = 0f
                                                thresholdReached = false
                                            },
                                            onHorizontalDrag = { change, dragAmount ->
                                                change.consume()
                                                dragDistance += dragAmount
                                                uiScope.launch { miniOffset.snapTo(miniOffset.value + dragAmount * 0.72f) }
                                                if (!thresholdReached && kotlin.math.abs(dragDistance) >= threshold) {
                                                    thresholdReached = true
                                                    hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                }
                                            },
                                            onDragEnd = {
                                                val direction = when {
                                                    dragDistance <= -threshold -> -1
                                                    dragDistance >= threshold -> 1
                                                    else -> 0
                                                }
                                                uiScope.launch {
                                                    if (direction == 0) {
                                                        miniOffset.animateTo(0f, spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessLow))
                                                    } else {
                                                        miniOffset.animateTo(
                                                            direction * size.width * 0.42f,
                                                            tween(110, easing = FastOutSlowInEasing)
                                                        )
                                                        if (direction < 0) skipNextWithFeedback() else skipPreviousWithFeedback()
                                                        miniOffset.snapTo(-direction * size.width * 0.18f)
                                                        miniOffset.animateTo(0f, spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow))
                                                    }
                                                }
                                                dragDistance = 0f
                                                thresholdReached = false
                                            },
                                            onDragCancel = {
                                                uiScope.launch { miniOffset.animateTo(0f, spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow)) }
                                                dragDistance = 0f
                                            },
                                        )
                                    },
                                    contentAlignment = Alignment.CenterStart,
                            ) {
                                LiquidGlassBackdrop(hazeState, capsuleHazeStyle)
                                Row(
                                    Modifier.fillMaxSize()
                                        .graphicsLayer {
                                            translationX = miniOffset.value
                                            alpha = (1f - kotlin.math.abs(miniOffset.value) / (size.width.toFloat() * 1.8f)).coerceIn(0.55f, 1f)
                                        }
                                        .padding(horizontal = 8.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    AnimatedContent(
                                        modifier = Modifier.weight(1f),
                                        targetState = current.id,
                                        transitionSpec = {
                                            if (trackChangeDirection >= 0) {
                                                androidx.compose.animation.slideInHorizontally(
                                                    spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow)
                                                ) { it } togetherWith
                                                    androidx.compose.animation.slideOutHorizontally(tween(170)) { -it }
                                            } else {
                                                androidx.compose.animation.slideInHorizontally(
                                                    spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow)
                                                ) { -it } togetherWith
                                                    androidx.compose.animation.slideOutHorizontally(tween(170)) { it }
                                            }
                                        },
                                        label = "mini-track-swipe",
                                    ) { trackId ->
                                        val displayTrack = tracks.firstOrNull { it.id == trackId } ?: current
                                        Row(
                                            Modifier.fillMaxWidth()
                                                .clickable { showNowPlaying = true },
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Cover(
                                                displayTrack, 40.dp,
                                                Modifier.sharedElement(
                                                    state = rememberSharedContentState(key = "album_art_${displayTrack.id}"),
                                                    animatedVisibilityScope = visibilityScope,
                                                    boundsTransform = { _, _ -> spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow) },
                                                ),
                                                corner = 12.dp,
                                            )
                                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                                                Text(displayTrack.title, color = TextMain, maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                                val subtitle = if (displayTrack.id == current?.id) miniSubtitleText else displayTrack.artist
                                                Text(subtitle, color = Muted, maxLines = if (miniSubtitleMode == "bilingual" && displayTrack.id == current?.id) 2 else 1,
                                                    overflow = TextOverflow.Ellipsis, fontSize = 10.sp, lineHeight = 11.sp)
                                            }
                                        }
                                    }
                                    Box(
                                        Modifier.size(40.dp)
                                            .clip(CircleShape)
                                            .background(Color.Transparent)
                                            .clickable {
                                                hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                                onTogglePlayback()
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                            if (isPlaying) "暂停" else "播放",
                                            tint = TextMain,
                                            modifier = Modifier.size(23.dp),
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        val emptyShape = RoundedCornerShape(50)
                        Box(Modifier.weight(1f).height(56.dp).liquidGlassFrame(emptyShape)) {
                        LiquidGlassBackdrop(hazeState, capsuleHazeStyle)
                        Row(
                            Modifier.fillMaxSize().padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(SurfaceHigh),
                                contentAlignment = Alignment.Center,
                            ) { Icon(Icons.Rounded.MusicNote, null, tint = Muted, modifier = Modifier.size(21.dp)) }
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text("暂无正在播放的音乐", color = TextMain, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                                Text("从曲库选择一首歌曲", color = Muted, fontSize = 10.sp, maxLines = 1)
                            }
                            Icon(Icons.Rounded.PlayArrow, "暂无歌曲", tint = Muted.copy(alpha = .55f), modifier = Modifier.size(24.dp))
                        }
                        }
                    }
                    Column(
                        modifier = Modifier.width(52.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Bottom,
                    ) {
LiquidGlassIconButton(
                            hazeState = hazeState,
                            hazeStyle = capsuleHazeStyle,
                            icon = Icons.Rounded.Search,
                            contentDescription = "搜索",
                            onClick = {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                showSearch = true
                            },
                            size = 52.dp,
                        )
                    }
                }
                }
                // 搜索胶囊锚定在右侧（与搜索按钮同一右边缘），从按钮大小(52dp)向左展开；
                // 之前用 Alignment.Center 会让「正在变宽的容器」居中，看起来像从中间弹出。
                val searchButtonWidthPx = with(LocalDensity.current) { 52.dp.roundToPx() }
                AnimatedVisibility(
                    visible = showSearch,
                    modifier = Modifier.align(Alignment.CenterEnd).clipToBounds(),
                    enter = androidx.compose.animation.expandHorizontally(
                        expandFrom = Alignment.End,
                        initialWidth = { searchButtonWidthPx },
                        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
                    ) + androidx.compose.animation.fadeIn(tween(150)),
                    exit = androidx.compose.animation.shrinkHorizontally(
                        shrinkTowards = Alignment.End,
                        targetWidth = { searchButtonWidthPx },
                        animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMedium),
                    ) + androidx.compose.animation.fadeOut(tween(110)),
                ) {
                    Box(Modifier.fillMaxWidth().height(56.dp).clipToBounds().liquidGlassFrame(RoundedCornerShape(50))) {
                    LiquidGlassBackdrop(hazeState, capsuleHazeStyle)
                    Row(
                        Modifier.fillMaxSize().padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.Search, null, tint = Muted, modifier = Modifier.padding(start = 7.dp).size(20.dp))
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            modifier = Modifier.weight(1f).height(56.dp),
                            singleLine = true,
                            placeholder = { Text("搜索歌名或歌手", fontSize = 12.sp) },
                            shape = CircleShape,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Color.Transparent,
                                unfocusedBorderColor = Color.Transparent,
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                focusedTextColor = TextMain,
                                unfocusedTextColor = TextMain,
                            ),
                        )
                        IconButton(onClick = {
                            hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            closeSearch()
                        }) { Icon(Icons.Rounded.Close, "收起搜索", tint = TextMain) }
                    }
                    }
                }
            }

            AnimatedVisibility(
                visible = showNowPlaying && current != null && !showLyrics,
                enter = androidx.compose.animation.EnterTransition.None,
                exit = androidx.compose.animation.ExitTransition.None,
            ) {
                val fullPlayerVisibilityScope = this
                BoxWithConstraints(
                    Modifier.fillMaxSize().sharedBounds(
                        sharedContentState = rememberSharedContentState(key = "player_container"),
                        animatedVisibilityScope = fullPlayerVisibilityScope,
                        boundsTransform = { _, _ -> spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow) },
                    )
                ) {
                    ArtworkFlowBackground(animatedPrimary, animatedSecondary, animatedTertiary, animate = flowMotion)
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Ink.copy(alpha = .04f), Ink.copy(alpha = .40f), Ink.copy(alpha = .88f)))))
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
                            GlassIconButton(Icons.Rounded.KeyboardArrowDown, "收起", {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                showNowPlaying = false
                            })
                            Spacer(Modifier.weight(1f))
                            Box {
                                GlassIconButton(Icons.Rounded.Speaker, "切换播放设备", {
                                    hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    showOutputDeviceMenu = true
                                })
                                val audioManager = remember(context) {
                                    context.getSystemService(AudioManager::class.java)
                                }
                                val outputDevices = remember(showOutputDeviceMenu) {
                                    if (showOutputDeviceMenu) audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
                                    else emptyList()
                                }
                                DropdownMenu(
                                    expanded = showOutputDeviceMenu,
                                    onDismissRequest = { showOutputDeviceMenu = false },
                                    modifier = Modifier
                                        .width(304.dp)
                                        .background(MenuSurface, RoundedCornerShape(22.dp))
                                        .border(1.dp, Hairline, RoundedCornerShape(22.dp)),
                                ) {
                                    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Box(
                                                Modifier.size(38.dp).clip(RoundedCornerShape(12.dp))
                                                    .background(DeckB.copy(alpha = 0.14f)),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(Icons.Rounded.GraphicEq, null, tint = DeckB, modifier = Modifier.size(21.dp))
                                            }
                                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                                Text("播放输出", color = TextMain, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                                Text(if (switchingOutputDevice) "正在切换输出设备…" else if (newEngineRouteMode) "新引擎跟随系统默认输出" else "选择声音播放到的设备", color = Muted, fontSize = 10.sp)
                                            }
                                            Text(if (switchingOutputDevice) "…" else if (newEngineRouteMode) "默认" else "${outputDevices.size + 1}", color = Muted, fontSize = 10.sp)
                                        }
                                        Spacer(Modifier.height(10.dp))
                                        HorizontalDivider(color = Hairline)
                                        Spacer(Modifier.height(7.dp))
                                        Text("推荐输出", color = Muted, fontSize = 10.sp, modifier = Modifier.padding(start = 5.dp, bottom = 4.dp))
                                        OutputDeviceMenuRow(
                                            icon = Icons.Rounded.VolumeUp,
                                            title = "系统默认",
                                            subtitle = "由 Android 自动选择当前输出",
                                            selected = newEngineRouteMode || selectedOutputDeviceId == -1,
                                            enabled = !switchingOutputDevice && !newEngineRouteMode,
                                            onClick = {
                                                if (!switchingOutputDevice && !newEngineRouteMode) {
                                                    switchingOutputDevice = true
                                                    uiScope.launch {
                                                        val changed = try {
                                                            withContext(Dispatchers.IO) { NativeAudio.nativeSetOutputDeviceId(-1) }
                                                        } catch (cancelled: CancellationException) {
                                                            throw cancelled
                                                        } catch (_: Exception) {
                                                            false
                                                        }
                                                        switchingOutputDevice = false
                                                        if (changed) selectedOutputDeviceId = -1
                                                        else android.widget.Toast.makeText(context, "切换播放设备失败，已尝试恢复原设备", android.widget.Toast.LENGTH_SHORT).show()
                                                        showOutputDeviceMenu = false
                                                    }
                                                }
                                            },
                                        )
                                        Spacer(Modifier.height(7.dp))
                                        HorizontalDivider(color = Hairline)
                                        Spacer(Modifier.height(7.dp))
                                        Text("可用设备", color = Muted, fontSize = 10.sp, modifier = Modifier.padding(start = 5.dp, bottom = 4.dp))
                                        if (newEngineRouteMode) {
                                            Text(
                                                "新引擎将使用 Android 系统默认输出设备；手动指定设备仅在旧引擎下可用。",
                                                color = Muted, fontSize = 11.sp, lineHeight = 16.sp,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp)
                                            )
                                        } else if (outputDevices.isEmpty()) {
                                            Row(
                                                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 14.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Icon(Icons.Rounded.Info, null, tint = Muted, modifier = Modifier.size(18.dp))
                                                Text("暂未发现其他输出设备", color = Muted, fontSize = 11.sp, modifier = Modifier.padding(start = 9.dp))
                                            }
                                        } else {
                                            outputDevices.forEach { device ->
                                                OutputDeviceMenuRow(
                                                    icon = outputDeviceIcon(device),
                                                    title = outputDeviceLabel(device),
                                                    subtitle = outputDeviceDescription(device),
                                                    selected = selectedOutputDeviceId == device.id,
                                                    enabled = !switchingOutputDevice,
                                                    onClick = {
                                                        if (!switchingOutputDevice) {
                                                            switchingOutputDevice = true
                                                            uiScope.launch {
                                                                val changed = try {
                                                                    withContext(Dispatchers.IO) { NativeAudio.nativeSetOutputDeviceId(device.id) }
                                                                } catch (cancelled: CancellationException) {
                                                                    throw cancelled
                                                                } catch (_: Exception) {
                                                                    false
                                                                }
                                                                switchingOutputDevice = false
                                                                if (changed) selectedOutputDeviceId = device.id
                                                                else android.widget.Toast.makeText(context, "该设备不可用，已尝试恢复原设备", android.widget.Toast.LENGTH_SHORT).show()
                                                                showOutputDeviceMenu = false
                                                            }
                                                        }
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Box(
                            Modifier.fillMaxWidth().pointerInput(current!!.id) {
                                var dragDistance = 0f
                                detectHorizontalDragGestures(
                                    onHorizontalDrag = { change, dragAmount ->
                                        change.consume()
                                        dragDistance += dragAmount
                                    },
                                    onDragEnd = {
                                        val threshold = 56.dp.toPx()
                                        when {
                                            dragDistance <= -threshold -> skipNextWithFeedback()
                                            dragDistance >= threshold -> skipPreviousWithFeedback()
                                        }
                                        dragDistance = 0f
                                    },
                                    onDragCancel = { dragDistance = 0f },
                                )
                            },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.graphicsLayer { scaleX = coverScale; scaleY = coverScale }) {
                                AnimatedContent(
                                    targetState = current!!.id,
                                    transitionSpec = {
                                        if (trackChangeDirection >= 0) {
                                            androidx.compose.animation.slideInHorizontally(
                                                animationSpec = spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow)
                                            ) { it } togetherWith
                                                androidx.compose.animation.slideOutHorizontally(
                                                    animationSpec = tween(210, easing = FastOutSlowInEasing)
                                                ) { -it }
                                        } else {
                                            androidx.compose.animation.slideInHorizontally(
                                                animationSpec = spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow)
                                            ) { -it } togetherWith
                                                androidx.compose.animation.slideOutHorizontally(
                                                    animationSpec = tween(210, easing = FastOutSlowInEasing)
                                                ) { it }
                                        }
                                    },
                                    label = "track-artwork-swipe",
                                ) { animatedTrackId ->
                                    val animatedTrack = tracks.firstOrNull { it.id == animatedTrackId } ?: current!!
                                    Cover(
                                        animatedTrack, coverSize,
                                        Modifier.shadow(26.dp, RoundedCornerShape(28.dp), ambientColor = GlassShadow, spotColor = GlassShadow)
                                            .sharedElement(
                                                state = rememberSharedContentState(key = "album_art_${animatedTrackId}"),
                                                animatedVisibilityScope = fullPlayerVisibilityScope,
                                                boundsTransform = { _, _ -> tween(300) },
                                            ),
                                        corner = 28.dp,
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(18.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            AnimatedContent(
                                targetState = current!!.id,
                                transitionSpec = {
                                    if (trackChangeDirection >= 0) {
                                        androidx.compose.animation.slideInVertically(
                                            animationSpec = spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow)
                                        ) { it / 2 } togetherWith
                                            androidx.compose.animation.slideOutVertically(tween(180)) { -it / 2 }
                                    } else {
                                        androidx.compose.animation.slideInVertically(
                                            animationSpec = spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow)
                                        ) { -it / 2 } togetherWith
                                            androidx.compose.animation.slideOutVertically(tween(180)) { it / 2 }
                                    }
                                },
                                label = "track-metadata-swipe",
                            ) { trackId ->
                                val displayTrack = tracks.firstOrNull { it.id == trackId } ?: current!!
                                Column(Modifier.weight(1f)) {
                                    Text(displayTrack.title, color = TextMain, fontSize = 24.sp, fontWeight = FontWeight.Bold,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(displayTrack.artist, color = Muted, fontSize = 14.sp)
                                }
                            }
                        }
                        bpmById[current!!.id]?.let { Text("$it BPM", color = DeckB, modifier = Modifier.padding(top = 7.dp), fontSize = 12.sp) }
                        val previewLine = lyricsResult.lines.getOrNull(lyricIndexState.value)
                        Column(
                            Modifier.fillMaxWidth().padding(top = 10.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    showLyrics = true
                                }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                previewLine?.originalText ?: if (lyricsLoading) "正在获取歌词…" else "暂无实时歌词",
                                color = TextMain.copy(alpha = if (previewLine == null) .58f else 1f),
                                fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (showTranslation && !previewLine?.translatedText.isNullOrBlank()) {
                                Text(previewLine!!.translatedText, color = TextMain.copy(alpha = .72f),
                                    fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.fillMaxWidth())
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        NowPlayingSeekBar(positionMs = positionMs, durationMs = currentDurationMs, trackId = current!!.id, onSeek = onSeek)
                        Text(
                            if (isMixing) "过渡中" else audioInfo,
                            modifier = Modifier.fillMaxWidth().padding(top = 0.dp),
                            color = Muted,
                            fontSize = 11.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
                        Spacer(Modifier.height(2.dp))
                        val playbackInteraction = remember { MutableInteractionSource() }
                        val playbackPressed by playbackInteraction.collectIsPressedAsState()
                        val playbackButtonScale by animateFloatAsState(
                            targetValue = if (playbackPressed) 0.91f else 1f,
                            animationSpec = spring(dampingRatio = 0.52f, stiffness = Spring.StiffnessMedium),
                            label = "playback-button-press",
                        )
                        Row(Modifier.fillMaxWidth().height(52.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                            SpringPressActionButton(
                                onClick = ::skipPreviousWithFeedback,
                                modifier = Modifier.size(42.dp),
                            ) {
                                Icon(Icons.Rounded.SkipPrevious, "上一首", tint = TextMain, modifier = Modifier.size(25.dp))
                            }
                            FilledIconButton(
                                onClick = {
                                    hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onTogglePlayback()
                                },
                                modifier = Modifier.graphicsLayer { scaleX = playbackButtonScale; scaleY = playbackButtonScale }
                                    .size(54.dp).shadow(12.dp, CircleShape, ambientColor = GlassShadow, spotColor = GlassShadow),
                                interactionSource = playbackInteraction,
                                colors = IconButtonDefaults.filledIconButtonColors(containerColor = PlayButton, contentColor = OnPlayButton)
                            ) {
                                AnimatedContent(isPlaying, label = "main-play-pause") { playing ->
                                    Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                        contentDescription = null, modifier = Modifier.size(27.dp))
                                }
                            }
                            SpringPressActionButton(
                                onClick = ::skipNextWithFeedback,
                                modifier = Modifier.size(46.dp),
                            ) {
                                Icon(Icons.Rounded.SkipNext, "下一首", tint = TextMain, modifier = Modifier.size(25.dp))
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        SurfacePanel(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), contentPadding = 16.dp) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("混音台", color = TextMain, fontWeight = FontWeight.SemiBold)
                                    Text("让两首歌自然衔接", color = Muted, fontSize = 11.sp)
                                }
                                Switch(checked = autoMixEnabled, onCheckedChange = onAutoMixChange)
                            }
                            Spacer(Modifier.height(12.dp))
                            DeckLine(DeckA, current, active = activeDeck == 0, bpmById = bpmById, positionMs = positionMs)
                            Spacer(Modifier.height(12.dp))
                            DeckLine(DeckB, next, active = isMixing || activeDeck == 1, bpmById = bpmById, positionMs = deckBPositionMs)
                            Spacer(Modifier.height(14.dp))
                            Text("交叉淡化", color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Slider(
                                value = crossfadeValue,
                                onValueChange = onCrossfadeChange,
                                enabled = hasDeckB && (!autoMixEnabled || isMixing),
                                colors = SliderDefaults.colors(thumbColor = DeckB, activeTrackColor = DeckB),
                            )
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
                        if (status == AUDIO_OUTPUT_UNAVAILABLE_STATUS) {
                            AudioOutputUnavailableBanner(onRetryAudioOutput)
                        } else if (status.isNotBlank() && status != "已暂停") {
                            Text(status, color = Muted, fontSize = 10.sp, maxLines = 2)
                        }
                    }
                }
            }

            AnimatedVisibility(
                visible = showLyrics && current != null,
                enter = androidx.compose.animation.fadeIn(tween(320)),
                exit = androidx.compose.animation.fadeOut(tween(220)),
            ) {
                LyricsScreen(
                    title = current?.title.orEmpty(),
                    artist = current?.artist.orEmpty(),
                    result = lyricsResult,
                    loading = lyricsLoading,
                    activeIndex = lyricIndexState,
                    positionMs = positionMs,
                    durationMs = currentDurationMs,
                    isPlaying = isPlaying,
                    primary = artworkColors.primary,
                    secondary = artworkColors.secondary,
                    tertiary = artworkColors.tertiary,
                    showTranslation = miniSubtitleMode == "translation" || miniSubtitleMode == "bilingual",
                    flowMotion = flowMotion,
                    onToggleTranslation = {
                        val nextMode = if (miniSubtitleMode == "translation" || miniSubtitleMode == "bilingual") "lyrics" else "bilingual"
                        miniSubtitleMode = nextMode
                        preferences.edit().putString("mini_subtitle_mode", nextMode).apply()
                    },
                    onBack = { showLyrics = false },
                    onReload = { lyricsReload++ },
                    onSeek = onSeek,
                    onTogglePlayback = onTogglePlayback,
                )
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
                Box(Modifier.fillMaxSize().ambientBackground(animatedPrimary, animatedSecondary, animatedTertiary, animate = flowMotion).statusBarsPadding().navigationBarsPadding()) {
                    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp)) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            GlassIconButton(Icons.Rounded.ArrowBack, "返回", {
                                if (selectedPlaylistId != null) selectedPlaylistId = null else showPlaylists = false
                            })
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(if (selectedPlaylist == null) "你的播放列表" else selectedPlaylist.name,
                                    color = TextMain, fontSize = 21.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(if (selectedPlaylist == null) "PLAYLISTS" else "${selectedPlaylist.trackIds.size} 首歌曲",
                                    color = Muted, fontSize = 9.sp, letterSpacing = 1.5.sp)
                            }
                            if (selectedPlaylist == null) {
                                GlassIconButton(Icons.Rounded.Add, "新建播放列表", { playlistName = ""; renamingPlaylistId = null; showCreatePlaylist = true })
                            } else {
                                GlassIconButton(Icons.Rounded.Edit, "重命名", {
                                    playlistName = selectedPlaylist.name
                                    renamingPlaylistId = selectedPlaylist.id
                                    showCreatePlaylist = true
                                })
                                Spacer(Modifier.width(8.dp))
                                GlassIconButton(Icons.Rounded.DeleteOutline, "删除播放列表", {
                                    persistPlaylists(playlists.filterNot { it.id == selectedPlaylist.id })
                                    selectedPlaylistId = null
                                }, tint = Danger)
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
                                            Modifier.fillMaxWidth()
                                                .glass(RoundedCornerShape(22.dp), lite = true)
                                                .clickable { selectedPlaylistId = playlist.id }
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
                                            colors = IconButtonDefaults.filledIconButtonColors(containerColor = PlayButton, contentColor = OnPlayButton)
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
                        containerColor = MenuSurface, shape = RoundedCornerShape(28.dp),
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
                        containerColor = MenuSurface, shape = RoundedCornerShape(28.dp),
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
                Box(Modifier.fillMaxSize().ambientBackground(animatedPrimary, animatedSecondary, animatedTertiary, animate = flowMotion)) {
                    Column(
                        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
                            .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
                    ) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            GlassIconButton(Icons.Rounded.ArrowBack, "返回", { showSettings = false })
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text("设置", color = TextMain, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                                Text("SONICMIX PREFERENCES", color = Muted, fontSize = 9.sp, letterSpacing = 1.5.sp)
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Text("曲库与播放", color = DeckA, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        Spacer(Modifier.height(10.dp))
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.PlaylistPlay, null, tint = DeckA)
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Text("播放列表", color = TextMain, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                    Text("管理和播放你的歌单", color = Muted, fontSize = 11.sp)
                                }
                                TextButton(onClick = { showSettings = false; showPlaylists = true; selectedPlaylistId = null }) { Text("打开") }
                            }
                            HorizontalDivider(color = Hairline)
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Refresh, null, tint = DeckA)
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Text("重新扫描曲库", color = TextMain, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                    Text("刷新本机音乐文件", color = Muted, fontSize = 11.sp)
                                }
                                TextButton(onClick = onRefresh) { Text("扫描") }
                            }
                            HorizontalDivider(color = Hairline)
                            SettingsSwitchRow(
                                Icons.Rounded.AutoAwesome, "智能 DJ", "根据 BPM 自动排列下一首",
                                smartDjEnabled, onToggleSmartDJ,
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        Text("主题", color = DeckA, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        Spacer(Modifier.height(10.dp))
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            ThemeModeSelector(themeMode) {
                                themeMode = it
                                preferences.edit().putString("theme_mode", it.name).apply()
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                        Text("歌词与副标题", color = DeckA, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        Spacer(Modifier.height(10.dp))
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            val subtitleOptions = listOf(
                                "artist" to "显示歌手",
                                "lyrics" to "显示原文",
                                "translation" to "显示翻译",
                                "bilingual" to "显示双语",
                            )
                            val selectedLabel = subtitleOptions.firstOrNull { it.first == miniSubtitleMode }?.second ?: "显示歌手"
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                    .clickable { showSubtitleOptions = !showSubtitleOptions }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Rounded.Subtitles, null, tint = DeckA, modifier = Modifier.size(22.dp))
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Text("歌词显示方式", color = TextMain, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                    Text(selectedLabel, color = Muted, fontSize = 11.sp)
                                }
                                Icon(if (showSubtitleOptions) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, "展开选择", tint = Muted)
                            }
                            AnimatedVisibility(
                                visible = showSubtitleOptions,
                                enter = androidx.compose.animation.expandVertically(tween(220)) + androidx.compose.animation.fadeIn(tween(180)),
                                exit = androidx.compose.animation.shrinkVertically(tween(180)) + androidx.compose.animation.fadeOut(tween(120)),
                            ) {
                                Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                                    subtitleOptions.forEach { (mode, label) ->
                                        Row(
                                            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                                .clickable {
                                                    miniSubtitleMode = mode
                                                    preferences.edit().putString("mini_subtitle_mode", mode).apply()
                                                    showSubtitleOptions = false
                                                }
                                                .padding(vertical = 7.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            RadioButton(
                                                selected = miniSubtitleMode == mode,
                                                onClick = {
                                                    miniSubtitleMode = mode
                                                    preferences.edit().putString("mini_subtitle_mode", mode).apply()
                                                    showSubtitleOptions = false
                                                },
                                            )
                                            Text(label, color = TextMain, fontSize = 13.sp)
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(24.dp))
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
                            HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 12.dp))
                            SettingsSwitchRow(
                                icon = Icons.Rounded.AutoAwesome,
                                title = "流光背景动效",
                                description = "背景光晕缓慢流动；关闭可省电",
                                checked = flowMotion,
                                onCheckedChange = { flowMotion = it; savePreference("flow_motion", it) }
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        Text("音频输出", color = DeckB, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        Spacer(Modifier.height(10.dp))
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.VolumeUp, contentDescription = null, tint = DeckB)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text("自动音量平衡", color = TextMain, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                    Text("自动匹配各首歌的响度（目标 -14 LUFS），偏小的歌会自动提升，无需手动调节。首次需在后台分析，完成后永久缓存。", color = Muted, fontSize = 11.sp, lineHeight = 16.sp)
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        when {
                                            loudnessTotal <= 0 -> "音量已全部就绪"
                                            loudnessDone < loudnessTotal -> "正在分析：$loudnessDone / $loudnessTotal 首"
                                            else -> "分析完成：共 $loudnessTotal 首"
                                        },
                                        color = DeckB, fontWeight = FontWeight.Medium, fontSize = 12.sp
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        var playbackEngine by remember {
                            mutableStateOf(audioPreferences.getString("playback_engine", "legacy") ?: "legacy")
                        }
                        var outputBackend by remember {
                            mutableStateOf(audioPreferences.getString("new_output_backend", "oboe") ?: "oboe")
                        }
                        val newEngineSelected = playbackEngine == "new"
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Text("播放引擎", color = TextMain, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text("默认保留旧引擎。新引擎为实验模式，启动失败会依次回退到 Oboe 和旧引擎。", color = Muted, fontSize = 11.sp, lineHeight = 16.sp)
                            listOf("legacy" to "旧引擎（默认）", "new" to "新引擎（实验）").forEach { (value, label) ->
                                Row(
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                        .clickable {
                                            playbackEngine = value
                                            audioPreferences.edit().putString("playback_engine", value).apply()
                                        }
                                        .padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(selected = playbackEngine == value, onClick = {
                                        playbackEngine = value
                                        audioPreferences.edit().putString("playback_engine", value).apply()
                                    })
                                    Text(label, color = TextMain, fontSize = 13.sp)
                                }
                            }
                            if (newEngineSelected) {
                                HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 8.dp))
                                Text("新引擎输出后端", color = DeckB, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                listOf(
                                    "oboe" to "Oboe（低延迟回调）",
                                    "aaudio" to "AAudio（原生低延迟回调）",
                                    "audiotrack" to "AudioTrack（独立高优先级线程）"
                                ).forEach { (value, label) ->
                                    Row(
                                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                            .clickable {
                                                outputBackend = value
                                                audioPreferences.edit().putString("new_output_backend", value).apply()
                                            }
                                            .padding(vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        RadioButton(selected = outputBackend == value, onClick = {
                                            outputBackend = value
                                            audioPreferences.edit().putString("new_output_backend", value).apply()
                                        })
                                        Text(label, color = TextMain, fontSize = 13.sp)
                                    }
                                }
                            } else {
                                Text("输出后端选择仅对新引擎生效；旧引擎继续使用原有 Oboe 输出。", color = Muted, fontSize = 11.sp)
                            }
                            Spacer(Modifier.height(6.dp))
                            Text("切换在暂停后恢复播放或切歌时生效，不会在播放过程中热切换。", color = DeckB, fontSize = 11.sp)
                        }
                        Spacer(Modifier.height(18.dp))
                        var outRate by remember { mutableIntStateOf(audioPreferences.getInt("out_rate", 0)) }
                        var outFormat by remember { mutableIntStateOf(audioPreferences.getInt("out_format", 0)) }
                        var outExclusive by remember { mutableStateOf(audioPreferences.getBoolean("out_exclusive", false)) }
                        val outStatus by produceState("") {
                            while (true) {
                                value = com.sonicmix.PlaybackController.peek()?.outputEngineStatus()
                                    ?: "尚未启动播放器"
                                kotlinx.coroutines.delay(1000)
                            }
                        }
                        val applyOutput = {
                            audioPreferences.edit().putInt("out_rate", outRate).putInt("out_format", outFormat)
                                .putBoolean("out_exclusive", outExclusive).apply()
                            com.sonicmix.PlaybackController.peek()?.setOutputConfig(outRate, outFormat, outExclusive)
                            Unit
                        }
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Text("输出格式", color = TextMain, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text(
                                if (newEngineSelected) "新引擎固定使用 PCM_FLOAT / 32-bit；采样率可在下方指定。修改后会从当前位置重新开始播放。"
                                else "强制指定采样率和位深，系统不支持时自动回退。修改后会从当前位置重新开始播放。蓝牙的采样率和位深由耳机编码决定，此处只对有线耳机、USB 解码器和扬声器有意义。",
                                color = Muted, fontSize = 11.sp, lineHeight = 16.sp
                            )
                            Spacer(Modifier.height(10.dp))
                            Text("采样率", color = DeckB, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                            listOf(0 to "自动（48 kHz）", 44100 to "44.1 kHz", 48000 to "48 kHz", 96000 to "96 kHz", 192000 to "192 kHz").forEach { (value, label) ->
                                Row(
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                        .clickable { if (outRate != value) { outRate = value; applyOutput() } }
                                        .padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(selected = outRate == value, onClick = { if (outRate != value) { outRate = value; applyOutput() } })
                                    Text(label, color = TextMain, fontSize = 13.sp)
                                }
                            }
                            if (!newEngineSelected) {
                                HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 8.dp))
                                Text("位深", color = DeckB, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                listOf(0 to "32 位浮点（默认）", 1 to "16 位整数", 2 to "24 位整数", 3 to "32 位整数").forEach { (value, label) ->
                                    Row(
                                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                            .clickable { if (outFormat != value) { outFormat = value; applyOutput() } }
                                            .padding(vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        RadioButton(selected = outFormat == value, onClick = { if (outFormat != value) { outFormat = value; applyOutput() } })
                                        Text(label, color = TextMain, fontSize = 13.sp)
                                    }
                                }
                                HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 8.dp))
                                SettingsSwitchRow(
                                    icon = Icons.Rounded.VolumeUp,
                                    title = "独占模式",
                                    description = "绕过系统混音直连设备，适合 USB 解码器；其他 App 可能暂时无声，不支持时自动回退",
                                    checked = outExclusive,
                                    onCheckedChange = { outExclusive = it; applyOutput() }
                                )
    
                            } else {
                                HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 8.dp))
                                Text("新引擎固定输出 PCM_FLOAT / 32-bit，不启用独占模式。", color = Muted, fontSize = 11.sp, lineHeight = 16.sp)
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(outStatus, color = DeckB, fontWeight = FontWeight.Medium, fontSize = 12.sp)
                        }
                        Spacer(Modifier.height(18.dp))
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp, onClick = { showDeveloper = true }) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Tune, null, tint = DeckA)
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Text("开发者模式", color = TextMain, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                    Text("实时调节响度归一化、限幅器和输出增益", color = Muted, fontSize = 11.sp)
                                }
                                Icon(Icons.Rounded.ChevronRight, null, tint = Muted)
                            }
                        }
                        Spacer(Modifier.height(18.dp))
                        var showRunLog by remember { mutableStateOf(false) }
                        var runLogText by remember { mutableStateOf("") }
                        val logContext = LocalContext.current
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Text("运行日志", color = TextMain, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text("记录输出路由、缓冲、欠载（卡顿）等信息。卡顿时打开查看，或复制后发给开发者排查。", color = Muted, fontSize = 11.sp, lineHeight = 16.sp)
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { runLogText = com.sonicmix.AppLog.dump(); showRunLog = true }) { Text("查看") }
                                TextButton(onClick = {
                                    val cm = logContext.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                    cm.setPrimaryClip(android.content.ClipData.newPlainText("SonicMix log", com.sonicmix.AppLog.dump()))
                                    android.widget.Toast.makeText(logContext, "日志已复制", android.widget.Toast.LENGTH_SHORT).show()
                                }) { Text("复制全部") }
                                TextButton(onClick = { com.sonicmix.AppLog.clear(); runLogText = "" }) { Text("清空") }
                            }
                        }
                        if (showRunLog) {
                            AlertDialog(
                                onDismissRequest = { showRunLog = false },
                                confirmButton = { TextButton(onClick = { showRunLog = false }) { Text("关闭") } },
                                title = { Text("运行日志") },
                                text = {
                                    androidx.compose.foundation.text.selection.SelectionContainer {
                                        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                                            Text(
                                                runLogText.ifEmpty { "（暂无日志）" },
                                                fontSize = 9.sp, lineHeight = 12.sp,
                                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                                            )
                                        }
                                    }
                                }
                            )
                        }
                        Spacer(Modifier.height(18.dp))
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Text("解码器选择", color = TextMain, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text("切换后对之后新启动的解码任务生效；已开始预解码的下一首不会中途切换。", color = Muted, fontSize = 11.sp, lineHeight = 16.sp)
                            Spacer(Modifier.height(10.dp))
                            DecoderCatalog.Mode.values().forEach { mode ->
                                Row(
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                        .clickable {
                                            decoderMode = mode
                                            audioPreferences.edit().putString(DecoderCatalog.PREF_KEY, mode.name).apply()
                                        }
                                        .padding(vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(
                                        selected = decoderMode == mode,
                                        onClick = {
                                            decoderMode = mode
                                            audioPreferences.edit().putString(DecoderCatalog.PREF_KEY, mode.name).apply()
                                        }
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(mode.title, color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                        Text(mode.description, color = Muted, fontSize = 10.sp, lineHeight = 14.sp)
                                    }
                                }
                            }
                            HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 8.dp))
                            Row(
                                Modifier.fillMaxWidth().clickable { showDecoderList = !showDecoderList },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("本机支持的音频解码器", color = TextMain, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                    Text("检测到 ${availableAudioDecoders.size} 个解码器", color = Muted, fontSize = 10.sp)
                                }
                                Text(if (showDecoderList) "收起" else "查看", color = DeckB, fontSize = 12.sp)
                            }
                            if (showDecoderList) {
                                Spacer(Modifier.height(8.dp))
                                if (availableAudioDecoders.isEmpty()) {
                                    Text("未能读取系统解码器列表", color = Muted, fontSize = 11.sp)
                                } else {
                                    availableAudioDecoders.forEach { decoder ->
                                        Column(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
                                            Text(decoder.name, color = TextMain, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                                            val kind = when {
                                                decoder.hardwareAccelerated -> "硬件加速"
                                                decoder.softwareOnly -> "软件解码"
                                                else -> "类型未标记"
                                            }
                                            Text(
                                                "$kind · ${if (decoder.vendor) "厂商" else "Android/第三方"} · ${decoder.mimeTypes.joinToString()}",
                                                color = Muted, fontSize = 9.sp, lineHeight = 13.sp
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                        Text("预增益会在现有限幅器之前应用；遇到峰值过高的片段时，限幅器会自动控制峰值。", color = Muted, fontSize = 11.sp, lineHeight = 17.sp)
                        Spacer(Modifier.height(28.dp))
                    }
                }
            }

            AnimatedVisibility(
                visible = showDeveloper,
                enter = androidx.compose.animation.fadeIn(tween(220)) + androidx.compose.animation.slideInHorizontally(tween(300)) { it / 6 },
                exit = androidx.compose.animation.fadeOut(tween(160)) + androidx.compose.animation.slideOutHorizontally(tween(220)) { it / 6 },
            ) {
                DeveloperScreen(
                    onBack = { showDeveloper = false },
                    modifier = Modifier.ambientBackground(animatedPrimary, animatedSecondary, animatedTertiary, animate = false),
                )
            }
        }
        }
    }
}

}

private fun readAudioInfo(context: Context, uri: Uri): String {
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NowPlayingSeekBar(
    positionMs: () -> Long,
    durationMs: Long,
    trackId: Long,
    onSeek: (Long) -> Unit,
) {
    var isDragging by remember(trackId) { mutableStateOf(false) }
    var dragProgress by remember(trackId) { mutableFloatStateOf(0f) }
    var pendingSeekTarget by remember(trackId) { mutableStateOf<Float?>(null) }
    val playerPosition = positionMs()
    val playerProgress = if (durationMs > 0L) {
        (playerPosition.toFloat() / durationMs).coerceIn(0f, 1f)
    } else 0f
    val displayProgress = when {
        isDragging -> dragProgress
        pendingSeekTarget != null -> pendingSeekTarget!!
        else -> playerProgress
    }
    val seekInteraction = remember(trackId) { MutableInteractionSource() }
    val pressed by seekInteraction.collectIsPressedAsState()
    val dragged by seekInteraction.collectIsDraggedAsState()
    val showThumb = pressed || dragged
    val thumbAlpha by animateFloatAsState(
        targetValue = if (showThumb) 1f else 0f,
        animationSpec = tween(if (showThumb) 90 else 110),
        label = "seek-thumb-alpha",
    )
    val thumbWidth by animateDpAsState(
        targetValue = if (showThumb) 3.dp else 0.dp,
        animationSpec = tween(if (showThumb) 90 else 110),
        label = "seek-thumb-width",
    )
    val haptic = LocalHapticFeedback.current
    var seekHapticStarted by remember(trackId) { mutableStateOf(false) }
    val latestPlayerProgress by rememberUpdatedState(playerProgress)

    // Keep the optimistic target until the playback clock catches up, or for at most 500 ms.
    LaunchedEffect(pendingSeekTarget) {
        val target = pendingSeekTarget ?: return@LaunchedEffect
        if (kotlin.math.abs(latestPlayerProgress - target) < 0.01f) {
            pendingSeekTarget = null
            return@LaunchedEffect
        }
        kotlinx.coroutines.delay(500L)
        if (kotlin.math.abs(latestPlayerProgress - target) >= 0.01f) {
            pendingSeekTarget = null
        } else {
            pendingSeekTarget = null
        }
    }

    Slider(
        value = displayProgress,
        interactionSource = seekInteraction,
        onValueChange = { value ->
            if (!isDragging) {
                pendingSeekTarget = null
                isDragging = true
            }
            if (!seekHapticStarted) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                seekHapticStarted = true
            }
            dragProgress = value
        },
        onValueChangeFinished = {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            seekHapticStarted = false
            val target = dragProgress.coerceIn(0f, 1f)
            pendingSeekTarget = target
            onSeek((target * durationMs).toLong().coerceIn(0L, durationMs.coerceAtLeast(0L)))
            isDragging = false
        },
        colors = SliderDefaults.colors(
            activeTrackColor = TextMain,
            inactiveTrackColor = TextMain.copy(alpha = 0.16f),
        ),
        thumb = {
            Box(
                Modifier.width(thumbWidth)
                    .height(18.dp)
                    .graphicsLayer { alpha = thumbAlpha }
                    .background(TextMain, RoundedCornerShape(50)),
            )
        },
        track = { sliderState ->
            SliderDefaults.Track(
                sliderState = sliderState,
                modifier = Modifier.height(3.5.dp),
                drawStopIndicator = null,
                thumbTrackGapSize = 0.dp,
            )
        },
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        val shownPosition = if (isDragging) (dragProgress * durationMs).toLong() else (displayProgress * durationMs).toLong()
        Text(time(shownPosition), color = Muted, fontSize = 11.sp)
        Text(time(durationMs), color = Muted, fontSize = 11.sp)
    }
}

@Composable
private fun SpringPressActionButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.90f else 1f,
        animationSpec = spring(dampingRatio = 0.52f, stiffness = Spring.StiffnessMedium),
        label = "spring-press-action",
    )
    Box(
        modifier.graphicsLayer { scaleX = scale; scaleY = scale }
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

@Composable
private fun ArtworkFlowBackground(
    primaryState: State<Color>,
    secondaryState: State<Color>,
    tertiaryState: State<Color>,
    animate: Boolean,
) {
    Box(Modifier.fillMaxSize().ambientBackground(primaryState, secondaryState, tertiaryState, animate = animate, strength = 1.3f))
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
private fun SurfacePanel(
    modifier: Modifier = Modifier,
    shape: androidx.compose.ui.graphics.Shape = PanelShape,
    contentPadding: androidx.compose.ui.unit.Dp = 0.dp,
    elevation: androidx.compose.ui.unit.Dp = 0.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .glass(shape, elevation = elevation)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(contentPadding),
        content = content,
    )
}

@Composable
private fun ThemeModeSelector(selected: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    val options = listOf(
        Triple(ThemeMode.SYSTEM, "跟随系统", Icons.Rounded.Smartphone),
        Triple(ThemeMode.LIGHT, "浅色", Icons.Rounded.LightMode),
        Triple(ThemeMode.DARK, "深色", Icons.Rounded.DarkMode),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (mode, label, icon) ->
            val isSelected = mode == selected
            val chipShape = RoundedCornerShape(16.dp)
            Column(
                Modifier.weight(1f)
                    .clip(chipShape)
                    .background(if (isSelected) DeckA.copy(alpha = .14f) else ChipFill)
                    .border(1.dp, if (isSelected) DeckA.copy(alpha = .55f) else Hairline, chipShape)
                    .clickable { onSelect(mode) }
                    .padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(icon, null, tint = if (isSelected) DeckA else Muted, modifier = Modifier.size(20.dp))
                Spacer(Modifier.height(6.dp))
                Text(
                    label,
                    color = if (isSelected) DeckA else TextMain,
                    fontSize = 12.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                )
            }
        }
    }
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
private fun Cover(
    track: Track,
    size: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
    corner: androidx.compose.ui.unit.Dp = 15.dp,
) {
    Box(
        modifier.size(size).clip(RoundedCornerShape(corner)).background(SurfaceHigh),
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
private fun DeckLine(color: Color, track: Track?, active: Boolean, bpmById: Map<Long, Int>, positionMs: () -> Long) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(SurfaceHigh)
                .then(if (active) Modifier.border(1.5.dp, color.copy(alpha = .9f), RoundedCornerShape(12.dp)) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            if (track?.albumArtUri != null) {
                AsyncImage(
                    model = track.albumArtUri,
                    contentDescription = "${track.title} 专辑封面",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(Icons.Rounded.MusicNote, null, tint = Muted, modifier = Modifier.size(24.dp))
            }
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(track?.title ?: "空闲", color = TextMain, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(track?.artist ?: "等待下一首", color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(time(positionMs()), color = color.copy(alpha = .8f), fontSize = 10.sp)
        }
        track?.let { bpmById[it.id]?.let { bpm -> Text("$bpm BPM", color = Muted, fontSize = 10.sp) } }
    }
}

@Composable
private fun OutputDeviceMenuRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) DeckB.copy(alpha = 0.13f) else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(36.dp).clip(RoundedCornerShape(11.dp))
                .background(if (selected) DeckB.copy(alpha = 0.18f) else SurfaceHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = if (selected) DeckB else TextMain.copy(alpha = 0.82f), modifier = Modifier.size(19.dp))
        }
        Column(Modifier.weight(1f).padding(start = 10.dp, end = 6.dp)) {
            Text(title, color = if (selected) DeckB else TextMain, fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = Muted, fontSize = 9.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (selected) {
            Icon(Icons.Rounded.CheckCircle, null, tint = DeckB, modifier = Modifier.size(18.dp))
        }
    }
}

private fun outputDeviceIcon(device: AudioDeviceInfo): androidx.compose.ui.graphics.vector.ImageVector {
    return when (device.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> Icons.Rounded.Speaker
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> Icons.Rounded.Smartphone
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> Icons.Rounded.Headphones
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> Icons.Rounded.Bluetooth
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> Icons.Rounded.Usb
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_HDMI_EARC -> Icons.Rounded.Tv
        else -> Icons.Rounded.Devices
    }
}

private fun outputDeviceDescription(device: AudioDeviceInfo): String {
    return when (device.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "内置扬声器"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "手机听筒"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳麦"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙连接"
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB 音频设备"
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI 音频输出"
        else -> "外部音频设备"
    }
}

private fun outputDeviceLabel(device: AudioDeviceInfo): String {
    return when (device.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "手机扬声器"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "听筒"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳麦"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙音频 · ${device.productName}"
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB 音频 · ${device.productName}"
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI · ${device.productName}"
        else -> device.productName?.toString()?.takeIf { it.isNotBlank() } ?: "音频设备"
    }
}

@Composable
private fun AudioOutputUnavailableBanner(onRetry: () -> Unit) {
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

@Composable
internal fun Modifier.liquidGlass(
    hazeState: HazeState,
    hazeStyle: HazeStyle,
    shape: androidx.compose.ui.graphics.Shape,
): Modifier {
    val rim = Brush.linearGradient(
        listOf(
            Color.White.copy(alpha = 0.62f),
            Color.White.copy(alpha = 0.10f),
            Color.White.copy(alpha = 0.22f),
        )
    )
    return this
        .shadow(12.dp, shape, clip = false)
        .clip(shape)
        .hazeEffect(state = hazeState, style = hazeStyle) { blurEnabled = true }
        .background(Color.Transparent, shape)
        .border(1.2.dp, rim, shape)
}

@Composable
internal fun LiquidGlassIconButton(
    hazeState: HazeState,
    hazeStyle: HazeStyle,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    size: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
    tint: Color = Color.Unspecified,
    enabled: Boolean = true,
    iconSize: androidx.compose.ui.unit.Dp = 21.dp,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMedium),
        label = "liquid-glass-button-press",
    )
    val iconTint = if (tint == Color.Unspecified) TextMain else tint
    Box(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .size(size)
            .liquidGlassFrame(CircleShape)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        LiquidGlassBackdrop(hazeState, hazeStyle)
        Icon(
            icon,
            contentDescription = contentDescription,
            tint = if (enabled) iconTint else iconTint.copy(alpha = .38f),
            modifier = Modifier.size(iconSize),
        )
    }
}

