package com.sonicmix.ui

import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import android.graphics.BitmapFactory
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.net.Uri
import android.os.Build
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaExtractor
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import com.sonicmix.PlaybackMode
import com.sonicmix.library.Track
import com.sonicmix.library.LyricLine
import com.sonicmix.library.LyricsRepository
import com.sonicmix.library.LyricsResult
import com.sonicmix.library.LyricsSourceMode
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val LYRIC_LOOKAHEAD_MS = 120L

/** 播放页迷你歌词：字号 14sp、粗体，和歌词页同一套逐字渲染。 */
private val MiniLyricTextStyle = androidx.compose.ui.text.TextStyle(
    fontSize = 14.sp,
    fontWeight = FontWeight.SemiBold,
)

/** 空歌词的单例：保持引用稳定，避免依赖 lyricsResult 的 remember 反复重建。 */
private val NoLyrics = LyricsResult(emptyList(), false, "尚未加载")

/** Android 11+ 需要「所有文件访问权限」才能读取歌曲旁边的 .lrc / .ttml；更低版本靠存储权限即可。 */
private fun hasAllFilesAccess(): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.R || android.os.Environment.isExternalStorageManager()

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
    lyricPlaybackState: State<Boolean>,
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
    bpmAnalysisDone: Int,
    bpmAnalysisTotal: Int,
    bpmAnalysisFound: Int,
    bpmAnalysisRunning: Boolean,
    playbackMode: PlaybackMode,
    autoMixEnabled: Boolean,
    activeDeck: Int,
    displayOrder: List<Int>,
    onPlaybackModeChange: (PlaybackMode) -> Unit,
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
    onAnalyzeBpm: () -> Unit,
) {
    // 页面 / 覆盖层状态集中在 OverlayState；下面用属性委托保留原来的局部变量名，读写点无需改动。
    val ui = rememberOverlayState()
    var query by ui::query
    var showSearch by ui::showSearch
    var showNowPlaying by ui::showNowPlaying
    var showSettings by ui::showSettings
    var showDeveloper by ui::showDeveloper
    var showPlaylists by ui::showPlaylists
    var selectedPlaylistId by ui::selectedPlaylistId
    var showCreatePlaylist by ui::showCreatePlaylist
    var showAddTracks by ui::showAddTracks
    var renamingPlaylistId by ui::renamingPlaylistId
    var playlistName by ui::playlistName
    val context = LocalContext.current
    val hapticFeedback = LocalHapticFeedback.current
    var trackChangeDirection by remember { mutableIntStateOf(1) }
    // HazeState 在页面生命周期内保持稳定，搜索展开/收起只改变覆盖层，不重建背景渲染树。
    val hazeState = remember { HazeState() }
    val settingsHazeState = remember { HazeState() }
    val libraryListState = rememberLazyListState() // 提到 key 外面，重建列表时滚动位置不丢
    var selectedTrackIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var playlists by remember(context) { mutableStateOf(PlaylistStore.load(context)) }
    var showLyrics by ui::showLyrics
    var showOutputDeviceMenu by remember { mutableStateOf(false) }
    var selectedOutputDeviceId by rememberSaveable { mutableIntStateOf(context.getSharedPreferences("sonicmix_audio_preferences", Context.MODE_PRIVATE).getInt("out_device_id", -1)) }
    var switchingOutputDevice by remember { mutableStateOf(false) }
    LaunchedEffect(showOutputDeviceMenu) {
        if (showOutputDeviceMenu) {
            selectedOutputDeviceId = context.getSharedPreferences(
                "sonicmix_audio_preferences", Context.MODE_PRIVATE
            ).getInt("out_device_id", -1)
        }
    }
    val uiScope = rememberCoroutineScope()
    val libraryScanPreferences = remember(context) {
        context.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE)
    }
    var scanFolders by remember(context) {
        mutableStateOf(libraryScanPreferences.getStringSet("scan_folders", emptySet()).orEmpty().toSet())
    }
    var includeShortAudio by remember(context) {
        mutableStateOf(libraryScanPreferences.getBoolean("include_short_audio", false))
    }
    val lastScanAt = remember(status) { libraryScanPreferences.getLong("last_scan_at", 0L) }
    val lastScanDuration = remember(status) { libraryScanPreferences.getLong("last_scan_duration_ms", 0L) }
    val lastScanCount = remember(status) { libraryScanPreferences.getInt("last_scan_count", tracks.size) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
                val documentId = DocumentsContract.getTreeDocumentId(treeUri)
                val separator = documentId.indexOf(':')
                val volume = if (separator >= 0) documentId.substring(0, separator) else "primary"
                val relative = if (separator >= 0) documentId.substring(separator + 1) else documentId
                val root = if (volume.equals("primary", true)) {
                    "/storage/emulated/0"
                } else {
                    "/storage/$volume"
                }
                val path = (root + "/" + relative).replace('\\', '/').trimEnd('/') + "/"
                scanFolders = scanFolders + path
                libraryScanPreferences.edit().putStringSet("scan_folders", scanFolders).apply()
                onRefresh()
            }.onFailure {
                android.util.Log.e("SonicMixLibrary", "Unable to add scan folder", it)
            }
        }
    }
    var lyricsReload by remember { mutableIntStateOf(0) }
    // 点「刷新歌词」时置 true：跳过预载与本地缓存，重新走一遍所有来源
    var lyricsForceRefresh by remember { mutableStateOf(false) }
    var lyricsRequestGeneration by remember { mutableIntStateOf(0) }
    // 原始歌词状态 + “这份歌词属于哪一首歌”。真正给界面用的 lyricsResult / lyricsLoading 在下面派生，
    // 保证切歌的第一帧（加载协程还没来得及清空）也绝不会把上一首的歌词显示到新歌上。
    // 注意：这三个状态不能按曲目 key 重建。下面的 derivedStateOf 只在首次组合时捕获状态对象，
    // 一旦换歌后重建，它读的就是旧对象，表现为「歌词一直转圈」。换歌时由加载协程负责重置。
    var lyricsRaw by remember {
        mutableStateOf(currentSong?.let { LyricsRepository.peekPreloaded(it) } ?: NoLyrics)
    }
    var lyricsRawLoading by remember {
        mutableStateOf(currentSong != null && LyricsRepository.peekPreloaded(currentSong) == null)
    }
    var lyricsOwnerId by remember {
        mutableLongStateOf(currentSong?.id ?: Long.MIN_VALUE)
    }
    var artworkColors by remember { mutableStateOf(DefaultArtworkColors) }
    val artworkColorCache = remember(context) { mutableMapOf<String, ArtworkColors>() }
    val animatedPrimary = androidx.compose.animation.animateColorAsState(artworkColors.primary, tween(1100), label = "artwork-primary")
    val animatedSecondary = androidx.compose.animation.animateColorAsState(artworkColors.secondary, tween(1300), label = "artwork-secondary")
    val animatedTertiary = androidx.compose.animation.animateColorAsState(artworkColors.tertiary, tween(1500), label = "artwork-tertiary")
    val animatedExtra1 = androidx.compose.animation.animateColorAsState(artworkColors.extras.getOrElse(0) { artworkColors.primary }, tween(1200), label = "artwork-extra1")
    val animatedExtra2 = androidx.compose.animation.animateColorAsState(artworkColors.extras.getOrElse(1) { artworkColors.secondary }, tween(1400), label = "artwork-extra2")
    val animatedExtra3 = androidx.compose.animation.animateColorAsState(artworkColors.extras.getOrElse(2) { artworkColors.tertiary }, tween(1600), label = "artwork-extra3")
    val animatedExtras = remember { derivedStateOf { listOf(animatedExtra1.value, animatedExtra2.value, animatedExtra3.value) } }
    LaunchedEffect(currentSong?.id, currentSong?.albumArtUri) {
        val key = currentSong?.albumArtUri?.toString().orEmpty()
        artworkColors = artworkColorCache[key] ?: withContext(Dispatchers.IO) {
            extractArtworkColors(context, currentSong?.albumArtUri)
        }.also { artworkColorCache[key] = it }
    }
    // 封面流光底图：随歌曲切换，新旧封面交叉过渡；没有封面时清空，背景回退到调色板流光。
    val flowArtCache = remember(context) { mutableMapOf<String, android.graphics.Bitmap?>() }
    LaunchedEffect(currentSong?.id, currentSong?.albumArtUri) {
        val uri = currentSong?.albumArtUri
        val key = uri?.toString().orEmpty()
        val bmp = if (uri == null) null else if (flowArtCache.containsKey(key)) flowArtCache[key]
        else withContext(Dispatchers.IO) { loadFlowArtwork(context, uri) }.also { flowArtCache[key] = it }
        FlowArt.transitionTo(bmp)
    }
    val preferences = remember(context) {
        context.getSharedPreferences("sonicmix_visual_preferences", Context.MODE_PRIVATE)
    }
    var coverMotion by remember { mutableStateOf(preferences.getBoolean("cover_motion", true)) }
    var dynamicCoverEnabled by remember { mutableStateOf(preferences.getBoolean("dynamic_cover_enabled", false)) }
    var showTranslation by remember { mutableStateOf(preferences.getBoolean("lyrics_translation", true)) }
    var onlineLyricsEnabled by remember { mutableStateOf(preferences.getBoolean("lyrics_online_enabled", true)) }
    var lyricsSourceMode by remember {
        mutableStateOf(LyricsSourceMode.fromKey(preferences.getString("lyrics_source_mode", null)))
    }
    // 「所有文件访问权限」：Android 11+ 不授予就读不到同目录的 .lrc / .ttml 文件
    var allFilesAccess by remember { mutableStateOf(hasAllFilesAccess()) }
    DisposableEffect(context) {
        val owner = generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
            .filterIsInstance<androidx.lifecycle.LifecycleOwner>().firstOrNull()
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) allFilesAccess = hasAllFilesAccess()
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }
    var immersiveStatusBar by remember { mutableStateOf(preferences.getBoolean("immersive_status_bar", false)) }
    // 沉浸式：隐藏状态栏，从屏幕顶端下滑可临时唤出。回到前台时重新应用，避免被系统恢复。
    DisposableEffect(context, immersiveStatusBar) {
        val hostWindow = generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
            .filterIsInstance<android.app.Activity>().firstOrNull()?.window
        fun applyStatusBar() {
            val w = hostWindow ?: return
            val controller = androidx.core.view.WindowCompat.getInsetsController(w, w.decorView)
            controller.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (immersiveStatusBar) controller.hide(androidx.core.view.WindowInsetsCompat.Type.statusBars())
            else controller.show(androidx.core.view.WindowInsetsCompat.Type.statusBars())
        }
        applyStatusBar()
        val owner = generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
            .filterIsInstance<androidx.lifecycle.LifecycleOwner>().firstOrNull()
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) applyStatusBar()
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }
    var miniSubtitleMode by remember {
        mutableStateOf(preferences.getString("mini_subtitle_mode", "artist") ?: "artist")
    }
    var showSubtitleOptions by rememberSaveable { mutableStateOf(false) }
    var settingsPage by rememberSaveable { mutableStateOf<String?>(null) }
    var flowMode by remember { mutableStateOf(FlowMode.load(preferences)) }
    // 曲库 / 设置 / 歌单等普通页面只在「总是」时流动；播放页与歌词页在「仅播放页」与「总是」时流动
    val flowMotion = flowMode.animatesOnHome
    val playerFlowMotion = flowMode.animatesOnPlayer
    var themeMode by remember { mutableStateOf(ThemeMode.fromName(preferences.getString("theme_mode", null))) }
    val audioPreferences = remember(context) {
        context.getSharedPreferences("sonicmix_audio_preferences", Context.MODE_PRIVATE)
    }
    var decoderMode by remember(context) { mutableStateOf(DecoderCatalog.readMode(context)) }
    val availableAudioDecoders = remember { DecoderCatalog.listAudioDecoders() }
    var showDecoderList by rememberSaveable { mutableStateOf(false) }
    var transitionSecondsUi by remember(transitionSeconds) { mutableFloatStateOf(transitionSeconds.toFloat()) }
    val current = currentSong
    LaunchedEffect(current?.id) { com.sonicmix.AppLog.i("界面", "收到的当前曲目 = ${current?.title}") }
    var audioInfo by remember(current?.id) { mutableStateOf("正在读取音频信息…") }
    LaunchedEffect(current?.id, current?.uri) {
        audioInfo = if (current == null) "暂无音频信息" else withContext(Dispatchers.IO) {
            readAudioInfo(context, current.uri)
        }
    }
    val queuePosition = displayOrder.indexOf(currentIndex)
    val nextIndex = if (queuePosition >= 0 && queuePosition + 1 < displayOrder.size) displayOrder[queuePosition + 1] else -1
    val next = tracks.getOrNull(nextIndex)
    val upcomingQueue = if (queuePosition >= 0) displayOrder.drop(queuePosition + 1) else displayOrder
    // 当前曲目播放时预载下一首歌词；结果按曲目身份绑定，队列变化不会串歌。
    LaunchedEffect(next?.id, next?.filePath, onlineLyricsEnabled, lyricsSourceMode, allFilesAccess) {
        val upcoming = next
        if (upcoming != null) {
            withContext(Dispatchers.IO) {
                LyricsRepository.preload(context, upcoming, allowOnline = onlineLyricsEnabled, mode = lyricsSourceMode)
            }
        }
    }
    // 播放页位于 BoxWithConstraints（子组合）里，闭包捕获的普通参数可能停留在旧值：
    // 日志显示外层已收到新曲目，播放页内部却仍是上一首。改为在子组合里通过 State 读取，保证随时最新。
    val currentState = rememberUpdatedState(currentSong)
    val nextState = rememberUpdatedState(next)
    val tracksState = rememberUpdatedState(tracks)
    val isPlayingState = rememberUpdatedState(isPlaying)
    val isMixingState = rememberUpdatedState(isMixing)
    val statusState = rememberUpdatedState(status)
    val activeDeckState = rememberUpdatedState(activeDeck)
    val hasDeckBState = rememberUpdatedState(hasDeckB)
    val crossfadeState = rememberUpdatedState(crossfadeValue)
    val autoMixState = rememberUpdatedState(autoMixEnabled)
    val durationState = rememberUpdatedState(currentDurationMs)
    val bpmState = rememberUpdatedState(bpmById)
    val indexById = remember(tracks) {
        HashMap<Long, Int>(tracks.size * 2).also { map -> tracks.forEachIndexed { index, track -> map[track.id] = index } }
    }
    val filtered = remember(tracks, query) {
        if (query.isBlank()) tracks else tracks.filter {
            it.title.contains(query, true) || it.artist.contains(query, true)
        }
    }
    // 派生：歌词只在“属于当前曲目”时才可见；否则一律视为空 + 加载中
    // 必须是“读 State 的派生值”而不是在这里算好的普通值：歌词页在子组合里，
    // 捕获普通值会停在旧值（表现为一直转圈 / 歌词出不来）；委托属性捕获的是 State，读取始终是最新的。
    val lyricsResultState = remember {
        derivedStateOf {
            val id = currentState.value?.id
            if (id != null && lyricsOwnerId == id) lyricsRaw else NoLyrics
        }
    }
    val lyricsLoadingState = remember {
        derivedStateOf {
            val id = currentState.value?.id
            id != null && (lyricsOwnerId != id || lyricsRawLoading)
        }
    }
    val lyricsResult by lyricsResultState
    val lyricsLoading by lyricsLoadingState
    LaunchedEffect(current?.id, lyricsReload, onlineLyricsEnabled, lyricsSourceMode, allFilesAccess) {
        // 请求代次用于隔离被取消但仍在执行阻塞网络读取的旧请求，防止旧请求提前关闭新请求的 loading / 覆盖新结果。
        val requestGeneration = ++lyricsRequestGeneration
        val track = current
        // 有预载结果时直接沿用，切歌首帧即可显示新歌歌词，不闪空白也不串歌。
        val forceRefresh = lyricsForceRefresh
        lyricsForceRefresh = false
        val prefetched = if (forceRefresh) null else track?.let {
            LyricsRepository.peekPreloaded(it, allowOnline = onlineLyricsEnabled, mode = lyricsSourceMode)
        }
        lyricsOwnerId = track?.id ?: Long.MIN_VALUE
        lyricsRaw = prefetched ?: NoLyrics
        lyricsRawLoading = track != null && prefetched == null
        try {
            if (track != null) {
                val loaded = withContext(Dispatchers.IO) {
                    LyricsRepository.load(
                        context, track,
                        allowOnline = onlineLyricsEnabled,
                        mode = lyricsSourceMode,
                        forceRefresh = forceRefresh
                    )
                }
                com.sonicmix.AppLog.i("歌词", "界面收到结果：${loaded.source}，${loaded.lines.size} 行，同步=${loaded.synced}，有效请求=${requestGeneration == lyricsRequestGeneration}")
                if (requestGeneration == lyricsRequestGeneration) lyricsRaw = loaded
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (requestGeneration == lyricsRequestGeneration) {
                lyricsRaw = LyricsResult(emptyList(), false, "获取歌词失败")
            }
        } finally {
            if (requestGeneration == lyricsRequestGeneration) lyricsRawLoading = false
        }
    }
    val positionProvider by rememberUpdatedState(positionMs)
    // 歌词页 / 播放页预览共用一个平滑时钟：当前行的切换和逐字扫光读同一个时间，
    // 否则行切换（原始进度 200ms 一跳）会比扫光晚，新一行的第一个字会在“还没点亮”的状态下被唱掉
    val lyricClockEnabled = lyricsResult.synced && lyricsResult.lines.isNotEmpty() && (showLyrics || showNowPlaying)
    val lyricSmoothPos = rememberSmoothPositionMs(
        positionMs = { positionProvider() },
        isPlaying = lyricPlaybackState.value,
        enabled = lyricClockEnabled,
    )
    // derivedStateOf：时钟每帧变化，但只有“当前行”真的换了，读取它的地方才会更新
    val lyricIndexState = remember(lyricsResult, lyricClockEnabled) {
        derivedStateOf {
            if (lyricsResult.synced) {
                val pos = if (lyricClockEnabled) lyricSmoothPos() + LYRIC_WORD_LEAD_MS
                else positionProvider() + LYRIC_LOOKAHEAD_MS
                lyricsResult.lines.activeIndexAt(pos).coerceAtLeast(0)
            } else -1
        }
    }
    val currentLyricLine = lyricsResult.lines.getOrNull(lyricIndexState.value)
    // 播放页预览的逐字高亮：只有预览可见、且这一行带逐字时间时才逐帧外推进度
    val previewWordSynced = lyricsResult.synced && currentLyricLine?.wordTimings?.any { it.text.isNotBlank() } == true
    val previewSmoothPos = lyricSmoothPos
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
    BackHandler(enabled = ui.hasOverlay) { ui.back() }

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

    // 没有音乐状态（还没有选中任何歌曲）时整套界面呈现「高级白」；用户在设置里显式选了深色则尊重选择。
    val idleWhite = current == null && themeMode != ThemeMode.DARK
    SonicTheme(themeMode, forceLight = idleWhite, backdrop = null, flatBackground = flowMode == FlowMode.OFF) {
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
            // Haze 源与底部栏的玻璃效果节点必须同批重建（搜索开合 / 首次播放时），
            // 否则新建的效果节点取不到源图层，表现为模糊整体失效、背后的文字清晰可见。
            key(showSearch, current != null) {
            Box(
                Modifier.fillMaxSize()
                    .hazeSource(state = hazeState)
                    .ambientBackground(
                        // 与播放页/歌词页统一：流光随专辑封面取色；没有正在播放的歌时回退系统主题色
                        tintA = if (current != null) animatedPrimary else null,
                        tintB = if (current != null) animatedSecondary else null,
                        tintC = if (current != null) animatedTertiary else null,
                        extras = if (current != null) animatedExtras else null,
                        animate = flowMotion,
                        strength = 1.3f,
                        idle = current == null,
                    )
            )
            }
            val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val statusTop = TopSystemInsets.asPaddingValues().calculateTopPadding()
            // 不再给外层 Box 加 statusBarsPadding：那会让列表在状态栏下沿被硬裁断（产生一条“隔断线”）。
            // 改为让列表一直铺到屏幕顶端，顶部留出状态栏高度作为内边距，滚动内容在状态栏区域内渐隐。
            Box(Modifier.fillMaxSize()) {
                key(showSearch, current != null) {
                LazyColumn(
                    state = libraryListState,
                    modifier = Modifier.fillMaxSize().statusBarFade().hazeSource(state = hazeState),
                    // 顶部让出状态栏；底部留出胶囊播放器的高度，列表可以滚到胶囊下面被它“透出”
                    contentPadding = PaddingValues(
                        start = 12.dp, end = 12.dp,
                        top = statusTop,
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
                            Text(bpmById[track.id]?.let { "$it BPM" } ?: time(track.durationMs), color = if (bpmById[track.id] != null) DeckB else Muted, fontSize = 10.sp)
                        }
                    }
                }
                }
                // 三段式对称悬浮栏：左右圆形控制键 + 中央弹性胶囊。
            BottomDock(
                modifier = Modifier.align(Alignment.BottomCenter),
                hazeState = hazeState,
                capsuleHazeStyle = capsuleHazeStyle,
                navBottom = navBottom,
                showSearch = showSearch,
                query = query,
                current = current,
                showNowPlaying = showNowPlaying,
                isPlaying = isPlaying,
                miniSubtitleText = miniSubtitleText,
                miniSubtitleMode = miniSubtitleMode,
                trackChangeDirection = trackChangeDirection,
                tracks = tracks,
                hapticFeedback = hapticFeedback,
                uiScope = uiScope,
                onOpenSettings = { showSettings = true },
                onOpenSearch = { showSearch = true },
                onCloseSearch = { ui.closeSearch() },
                onQueryChange = { query = it },
                onOpenNowPlaying = { showNowPlaying = true },
                onTogglePlayback = onTogglePlayback,
                onSkipNext = { skipNextWithFeedback() },
                onSkipPrevious = { skipPreviousWithFeedback() },
            )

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
                    val current = currentState.value
                    val next = nextState.value
                    val tracks = tracksState.value
                    val isPlaying = isPlayingState.value
                    val isMixing = isMixingState.value
                    val status = statusState.value
                    val activeDeck = activeDeckState.value
                    val hasDeckB = hasDeckBState.value
                    val crossfadeValue = crossfadeState.value
                    val autoMixEnabled = autoMixState.value
                    val currentDurationMs = durationState.value
                    val bpmById = bpmState.value
                    Box(
                        Modifier.fillMaxSize().ambientBackground(
                            tintA = animatedPrimary,
                            tintB = animatedSecondary,
                            tintC = animatedTertiary,
                            extras = animatedExtras,
                            animate = playerFlowMotion,
                            strength = 1.3f,
                            idle = current == null,
                        )
                    )
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Ink.copy(alpha = .00f), Ink.copy(alpha = .08f), Ink.copy(alpha = .34f)))))
                    val coverSize = minOf(maxWidth * .82f, maxHeight * .39f)
                    LaunchedEffect(current?.id) { com.sonicmix.AppLog.i("播放页", "标题/封面应显示 = ${current?.title}") }
                    val coverScale by animateFloatAsState(
                        targetValue = if (isPlaying && coverMotion) 1f else .97f,
                        animationSpec = tween(900, easing = FastOutSlowInEasing),
                        label = "cover-breathe"
                    )
                    Column(
                        Modifier.fillMaxSize().statusBarFade()
                            .verticalScroll(rememberScrollState())
                            .topBarsPadding().navigationBarsPadding()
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
                                                Text(if (switchingOutputDevice) "正在切换输出设备…" else "选择声音播放到的设备", color = Muted, fontSize = 10.sp)
                                            }
                                            Text(if (switchingOutputDevice) "…" else "${outputDevices.size + 1}", color = Muted, fontSize = 10.sp)
                                        }
                                        Spacer(Modifier.height(10.dp))
                                        HorizontalDivider(color = Hairline)
                                        Spacer(Modifier.height(7.dp))
                                        Text("推荐输出", color = Muted, fontSize = 10.sp, modifier = Modifier.padding(start = 5.dp, bottom = 4.dp))
                                        OutputDeviceMenuRow(
                                            icon = Icons.Rounded.VolumeUp,
                                            title = "系统默认",
                                            subtitle = "由 Android 自动选择当前输出",
                                            selected = selectedOutputDeviceId == -1,
                                            enabled = !switchingOutputDevice,
                                            onClick = {
                                                if (!switchingOutputDevice) {
                                                    switchingOutputDevice = true
                                                    uiScope.launch {
                                                        val changed = try {
                                                            withContext(Dispatchers.IO) { com.sonicmix.PlaybackController.peek()?.setOutputDeviceId(-1) == true }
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
                                        if (outputDevices.isEmpty()) {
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
                                                                    withContext(Dispatchers.IO) { com.sonicmix.PlaybackController.peek()?.setOutputDeviceId(device.id) == true }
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
                                            (androidx.compose.animation.slideInHorizontally(
                                                animationSpec = spring(dampingRatio = 0.90f, stiffness = Spring.StiffnessMediumLow)
                                            ) { it } + androidx.compose.animation.fadeIn(tween(260))) togetherWith
                                                (androidx.compose.animation.slideOutHorizontally(
                                                    animationSpec = spring(dampingRatio = 0.92f, stiffness = Spring.StiffnessMediumLow)
                                                ) { -it } + androidx.compose.animation.fadeOut(tween(180)))
                                        } else {
                                            (androidx.compose.animation.slideInHorizontally(
                                                animationSpec = spring(dampingRatio = 0.90f, stiffness = Spring.StiffnessMediumLow)
                                            ) { -it } + androidx.compose.animation.fadeIn(tween(260))) togetherWith
                                                (androidx.compose.animation.slideOutHorizontally(
                                                    animationSpec = spring(dampingRatio = 0.92f, stiffness = Spring.StiffnessMediumLow)
                                                ) { it } + androidx.compose.animation.fadeOut(tween(180)))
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
                                        dynamicEnabled = dynamicCoverEnabled,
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
                                        (androidx.compose.animation.slideInVertically(
                                            animationSpec = spring(dampingRatio = 0.92f, stiffness = Spring.StiffnessMediumLow)
                                        ) { it / 2 } + androidx.compose.animation.fadeIn(tween(240))) togetherWith
                                            (androidx.compose.animation.slideOutVertically(
                                                animationSpec = spring(dampingRatio = 0.94f, stiffness = Spring.StiffnessMediumLow)
                                            ) { -it / 2 } + androidx.compose.animation.fadeOut(tween(170)))
                                    } else {
                                        (androidx.compose.animation.slideInVertically(
                                            animationSpec = spring(dampingRatio = 0.92f, stiffness = Spring.StiffnessMediumLow)
                                        ) { -it / 2 } + androidx.compose.animation.fadeIn(tween(240))) togetherWith
                                            (androidx.compose.animation.slideOutVertically(
                                                animationSpec = spring(dampingRatio = 0.94f, stiffness = Spring.StiffnessMediumLow)
                                            ) { it / 2 } + androidx.compose.animation.fadeOut(tween(170)))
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
                        val previewIndex = lyricIndexState.value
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
                            // 换句：旧句向上淡出、新句从下方淡入（和歌词页的节奏一致，不改变占位高度）
                            AnimatedContent(
                                targetState = previewIndex,
                                transitionSpec = {
                                    (androidx.compose.animation.fadeIn(tween(260, delayMillis = 60)) +
                                        androidx.compose.animation.slideInVertically(
                                            animationSpec = tween(320, easing = FastOutSlowInEasing)
                                        ) { it / 2 }) togetherWith
                                        (androidx.compose.animation.fadeOut(tween(150)) +
                                            androidx.compose.animation.slideOutVertically(
                                                animationSpec = tween(260, easing = FastOutSlowInEasing)
                                            ) { -it / 2 }) using
                                        androidx.compose.animation.SizeTransform(clip = false) { _, _ ->
                                            androidx.compose.animation.core.snap()
                                        }
                                },
                                label = "mini-lyric-line",
                            ) { index ->
                                val line = lyricsResult.lines.getOrNull(index)
                                Column(Modifier.fillMaxWidth()) {
                                    val wordSynced = lyricsResult.synced && line?.wordTimings?.any { it.text.isNotBlank() } == true
                                    if (line != null && wordSynced) {
                                        WordSyncedPreview(
                                            line = line,
                                            nextLineStartMs = lyricsResult.lines.getOrNull(index + 1)?.timeMs?.takeIf { it >= 0L },
                                            style = MiniLyricTextStyle,
                                            bright = TextMain,
                                            smoothPos = previewSmoothPos,
                                        )
                                    } else {
                                        Text(
                                            line?.originalText ?: if (lyricsLoading) "正在获取歌词…" else "暂无实时歌词",
                                            color = TextMain.copy(alpha = if (line == null) .58f else 1f),
                                            fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                    if (showTranslation && !line?.translatedText.isNullOrBlank()) {
                                        Text(line!!.translatedText, color = TextMain.copy(alpha = .72f),
                                            fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.fillMaxWidth())
                                    }
                                }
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
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("下一首该播放什么？", color = TextMain, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        when {
                                            next != null && playbackMode == PlaybackMode.SMART_DJ -> "智能 DJ 已安排下一首 · 本轮不重复"
                                            next != null -> "本轮还剩 ${upcomingQueue.size} 首 · 不重复播放"
                                            current != null -> "本轮队列已播放完毕"
                                            else -> "选择歌曲后开始播放"
                                        },
                                        color = Muted,
                                        fontSize = 11.sp
                                    )
                                }
                                TextButton(
                                    onClick = { showPlaylists = true; selectedPlaylistId = null },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Icon(Icons.Rounded.PlaylistPlay, null, modifier = Modifier.size(17.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("播放列表", fontSize = 12.sp)
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    when (playbackMode) {
                                        PlaybackMode.SEQUENTIAL -> "顺序播放"
                                        PlaybackMode.REPEAT_ONE -> "单曲循环"
                                        PlaybackMode.SHUFFLE -> "随机播放"
                                        PlaybackMode.SMART_DJ -> "智能 DJ"
                                    },
                                    color = Muted,
                                    fontSize = 11.sp
                                )
                                Spacer(Modifier.width(8.dp))
                                IconButton(
                                    onClick = {
                                        val nextMode = when (playbackMode) {
                                            PlaybackMode.SEQUENTIAL -> PlaybackMode.REPEAT_ONE
                                            PlaybackMode.REPEAT_ONE -> PlaybackMode.SHUFFLE
                                            PlaybackMode.SHUFFLE -> PlaybackMode.SMART_DJ
                                            PlaybackMode.SMART_DJ -> PlaybackMode.SEQUENTIAL
                                        }
                                        hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onPlaybackModeChange(nextMode)
                                    },
                                    modifier = Modifier.size(42.dp)
                                ) {
                                    AnimatedContent(
                                        targetState = playbackMode,
                                        transitionSpec = {
                                            (androidx.compose.animation.fadeIn(tween(190)) +
                                                androidx.compose.animation.scaleIn(initialScale = 0.72f, animationSpec = tween(220))) togetherWith
                                                (androidx.compose.animation.fadeOut(tween(120)) +
                                                    androidx.compose.animation.scaleOut(targetScale = 0.72f, animationSpec = tween(150)))
                                        },
                                        label = "playback-mode-icon"
                                    ) { mode ->
                                        Icon(
                                            imageVector = when (mode) {
                                                PlaybackMode.SEQUENTIAL -> Icons.Rounded.Repeat
                                                PlaybackMode.REPEAT_ONE -> Icons.Rounded.RepeatOne
                                                PlaybackMode.SHUFFLE -> Icons.Rounded.Shuffle
                                                PlaybackMode.SMART_DJ -> Icons.Rounded.GraphicEq
                                            },
                                            contentDescription = when (mode) {
                                                PlaybackMode.SEQUENTIAL -> "顺序播放，点击切换"
                                                PlaybackMode.REPEAT_ONE -> "单曲循环，点击切换"
                                                PlaybackMode.SHUFFLE -> "随机播放，点击切换"
                                                PlaybackMode.SMART_DJ -> "智能 DJ，点击切换"
                                            },
                                            tint = TextMain,
                                            modifier = Modifier.size(23.dp)
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                            if (next != null) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    AsyncImage(
                                        model = next.albumArtUri,
                                        contentDescription = null,
                                        modifier = Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)),
                                        contentScale = ContentScale.Crop
                                    )
                                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                        Text(
                                            next.title,
                                            color = TextMain,
                                            fontWeight = FontWeight.Medium,
                                            fontSize = 14.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            next.artist.ifBlank { "未知艺术家" },
                                            color = Muted,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    bpmById[next.id]?.let { bpm ->
                                        Column(horizontalAlignment = Alignment.End) {
                                            Text("$bpm", color = DeckB, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                                            Text("BPM", color = Muted, fontSize = 9.sp)
                                        }
                                    }
                                }
                            } else {
                                Text("本轮队列没有待播放歌曲。切换模式或从曲库选择歌曲即可开始新一轮。", color = Muted, fontSize = 12.sp)
                            }
                            if (upcomingQueue.isNotEmpty()) {
                                Spacer(Modifier.height(12.dp))
                                HorizontalDivider(color = Hairline)
                                Spacer(Modifier.height(8.dp))
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text("接下来播放", color = TextMain, fontWeight = FontWeight.Medium, fontSize = 12.sp)
                                    Spacer(Modifier.weight(1f))
                                    Text("${upcomingQueue.size} 首待播", color = Muted, fontSize = 10.sp)
                                }
                                upcomingQueue.take(3).forEachIndexed { index, trackIndex ->
                                    val queuedTrack = tracks.getOrNull(trackIndex)
                                    if (queuedTrack != null) {
                                        Row(
                                            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                                .padding(vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text("${index + 1}", color = Muted, fontSize = 10.sp, modifier = Modifier.width(20.dp))
                                            Cover(queuedTrack, 34.dp, corner = 8.dp)
                                            Column(Modifier.weight(1f).padding(start = 9.dp)) {
                                                Text(queuedTrack.title, color = TextMain, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text(queuedTrack.artist.ifBlank { "未知艺术家" }, color = Muted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                    }
                                }
                                if (upcomingQueue.size > 3) Text("还有 ${upcomingQueue.size - 3} 首歌曲…", color = Muted, fontSize = 10.sp)
                            }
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
                enter = androidx.compose.animation.fadeIn(tween(300)) +
                    androidx.compose.animation.slideInVertically(
                        animationSpec = spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessMediumLow)
                    ) { it / 10 },
                exit = androidx.compose.animation.fadeOut(tween(200)) +
                    androidx.compose.animation.slideOutVertically(tween(220)) { it / 12 },
            ) {
                // 通过 State 读取最新曲目（此处位于子组合，直接捕获 current 可能停留在上一首）
                val lyricsTrack = currentState.value
                LyricsScreen(
                    title = lyricsTrack?.title.orEmpty(),
                    artist = lyricsTrack?.artist.orEmpty(),
                    result = lyricsResult,
                    loading = lyricsLoading,
                    activeIndex = lyricIndexState,
                    positionMs = positionMs,
                    // 时长 / 状态同样走 State：这里是子组合，直接用外层参数会停在上一首的值，
                    // 进度 = 位置 / 旧时长，进度条就会和歌曲对不上
                    durationMs = durationState.value,
                    trackId = lyricsTrack?.id ?: -1L,
                    isPlaying = lyricPlaybackState,
                    sharedSmoothPos = lyricSmoothPos,
                    status = statusState.value,
                    primary = artworkColors.primary,
                    secondary = artworkColors.secondary,
                    tertiary = artworkColors.tertiary,
                    extras = animatedExtras,
                    showTranslation = miniSubtitleMode == "translation" || miniSubtitleMode == "bilingual",
                    flowMotion = playerFlowMotion,
                    onToggleTranslation = {
                        val nextMode = if (miniSubtitleMode == "translation" || miniSubtitleMode == "bilingual") "lyrics" else "bilingual"
                        miniSubtitleMode = nextMode
                        preferences.edit().putString("mini_subtitle_mode", nextMode).apply()
                    },
                    onBack = { showLyrics = false },
                    onReload = { lyricsForceRefresh = true; lyricsReload++ },
                    onSeek = onSeek,
                    onTogglePlayback = onTogglePlayback,
                )
            }

            AnimatedVisibility(
                visible = showPlaylists,
                enter = androidx.compose.animation.fadeIn(tween(220)),
                exit = androidx.compose.animation.fadeOut(tween(160)),
            ) {
                val selectedPlaylist = playlists.firstOrNull { it.id == selectedPlaylistId }
                fun persistPlaylists(updated: List<UserPlaylist>) {
                    playlists = updated
                    PlaylistStore.save(context, updated)
                }
                Box(Modifier.fillMaxSize().ambientBackground(animatedPrimary, animatedSecondary, animatedTertiary, animate = flowMotion, extras = animatedExtras, idle = current == null).topBarsPadding().navigationBarsPadding()) {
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
                                        Row(
                                            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                                                .clickable {
                                                    if (trackIndex >= 0) {
                                                        val orderedIndices = playlistTracks.mapNotNull { item ->
                                                            tracks.indexOfFirst { it.id == item.id }.takeIf { it >= 0 }
                                                        }
                                                        val startAt = orderedIndices.indexOf(trackIndex).coerceAtLeast(0)
                                                        onPlayPlaylist(orderedIndices.drop(startAt) + orderedIndices.take(startAt))
                                                        showPlaylists = false
                                                        selectedPlaylistId = null
                                                    }
                                                }
                                                .padding(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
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
                enter = androidx.compose.animation.fadeIn(tween(240)),
                exit = androidx.compose.animation.fadeOut(tween(180)),
            ) {
                val glassPalette = LocalSonicPalette.current
                val flatBackground = flowMode == FlowMode.OFF
                // 设置页的面板与按钮复用主界面的液态玻璃；面板额外叠一层很淡的雾面，保证文字清晰。
                val settingsGlass = remember(glassPalette.dark, flatBackground) {
                    LiquidGlassSpec(
                        settingsHazeState,
                        HazeStyle(
                            backgroundColor = Color.Transparent,
                            tints = listOf(HazeTint(
                                when {
                                    flatBackground && glassPalette.dark -> Color.White.copy(alpha = .07f)
                                    flatBackground -> Color(0xFF808090).copy(alpha = .09f)
                                    glassPalette.dark -> Color.White.copy(alpha = .06f)
                                    else -> Color.White.copy(alpha = .30f)
                                }
                            )),
                            blurRadius = 14.dp,
                            noiseFactor = 0f,
                            fallbackTint = HazeTint(Color.Transparent),
                        )
                    )
                }
                Box(Modifier.fillMaxSize()) {
                  // 背景必须与内容同级：Haze 的源和效果不能是父子关系
                  Box(Modifier.fillMaxSize().hazeSource(settingsHazeState).ambientBackground(animatedPrimary, animatedSecondary, animatedTertiary, animate = flowMotion, extras = animatedExtras, idle = current == null))
                  CompositionLocalProvider(LocalLiquidGlass provides settingsGlass) {
                    Column(
                        Modifier.fillMaxSize().statusBarFade()
                            .verticalScroll(rememberScrollState())
                            .topBarsPadding().navigationBarsPadding()
                            .padding(horizontal = 20.dp)
                    ) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            LiquidGlassIconButton(
                                hazeState = settingsHazeState,
                                hazeStyle = settingsGlass.style,
                                icon = if (settingsPage == null) Icons.Rounded.Close else Icons.Rounded.ArrowBack,
                                contentDescription = if (settingsPage == null) "关闭设置" else "返回设置",
                                onClick = { if (settingsPage == null) showSettings = false else settingsPage = null },
                                size = 42.dp,
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    when (settingsPage) {
                                        "library" -> "曲库管理"
                                        "appearance" -> "外观与个性化"
                                        "lyrics" -> "歌词与字幕"
                                        "audio" -> "播放与音频"
                                        "decoder" -> "解码与性能"
                                        "diagnostics" -> "开发者与诊断"
                                        else -> "设置"
                                    },
                                    color = TextMain, fontSize = 22.sp, fontWeight = FontWeight.Bold
                                )
                                Text(if (settingsPage == null) "SONICMIX PREFERENCES" else "PREFERENCES",
                                    color = Muted, fontSize = 9.sp, letterSpacing = 1.5.sp)
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        if (settingsPage == null) {
                            val categories = listOf(
                                "library" to Triple("曲库管理", "扫描音乐、文件访问权限", Icons.Rounded.LibraryMusic),
                                "appearance" to Triple("外观与个性化", "主题、流光背景、沉浸式状态栏", Icons.Rounded.Palette),
                                "lyrics" to Triple("歌词与字幕", "歌词显示、在线歌词来源", Icons.Rounded.Subtitles),
                                "audio" to Triple("播放与音频", "自动音量、输出设备与格式", Icons.Rounded.GraphicEq),
                                "decoder" to Triple("解码与性能", "解码器模式与设备能力", Icons.Rounded.Memory),
                                "diagnostics" to Triple("开发者与诊断", "调试工具、运行日志", Icons.Rounded.Terminal)
                            )
                            // 一体化分组：整块液态玻璃，行与行之间只用很淡的横线隔开（iOS 分组列表）
                            SurfacePanel(Modifier.fillMaxWidth()) {
                                categories.forEachIndexed { index, (key, details) ->
                                    val (title, description, icon) = details
                                    val accent = if (index % 2 == 0) DeckA else DeckB
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .clickable { settingsPage = key }
                                            .padding(horizontal = 16.dp, vertical = 14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        SettingsIconBadge(icon, accent, 36.dp)
                                        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                                            Text(title, color = TextMain, fontWeight = FontWeight.Medium, fontSize = 15.sp)
                                            Text(description, color = Muted, fontSize = 11.sp)
                                        }
                                        Icon(Icons.Rounded.ChevronRight, null, tint = Muted.copy(alpha = .7f))
                                    }
                                    if (index < categories.lastIndex) {
                                        HorizontalDivider(color = Hairline.copy(alpha = .5f), thickness = .5.dp, modifier = Modifier.padding(start = 66.dp))
                                    }
                                }
                            }
                        }
if (settingsPage == "library") {
                        SettingsSectionLabel("曲库扫描", DeckA, "管理扫描范围、扫描条件与最近一次结果")
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.LibraryMusic, null, tint = DeckA)
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Text("曲库扫描结果", color = TextMain, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                    Text("当前曲库 ${tracks.size} 首 · 上次扫描 ${lastScanCount} 首", color = Muted, fontSize = 11.sp)
                                    Text(
                                        if (lastScanAt > 0L) "时间：${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(lastScanAt))} · 耗时：${lastScanDuration / 1000.0}s"
                                        else "尚无扫描记录",
                                        color = Muted,
                                        fontSize = 10.sp
                                    )
                                }
                                TextButton(onClick = onRefresh) { Text("立即扫描") }
                            }
                            HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 12.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("扫描文件夹", color = TextMain, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                    Text(
                                        if (scanFolders.isEmpty()) "未限制目录 · 扫描所有音乐文件夹"
                                        else "仅扫描以下文件夹及其子目录",
                                        color = Muted,
                                        fontSize = 11.sp
                                    )
                                }
                                TextButton(onClick = { folderPicker.launch(null) }) {
                                    Icon(Icons.Rounded.CreateNewFolder, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("添加")
                                }
                            }
                            if (scanFolders.isNotEmpty()) {
                                scanFolders.sorted().forEach { folder ->
                                    Row(
                                        Modifier.fillMaxWidth().padding(top = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(Icons.Rounded.Folder, null, tint = DeckB, modifier = Modifier.size(18.dp))
                                        Text(
                                            folder,
                                            color = TextMain,
                                            fontSize = 11.sp,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                                        )
                                        IconButton(
                                            onClick = {
                                                scanFolders = scanFolders - folder
                                                libraryScanPreferences.edit().putStringSet("scan_folders", scanFolders).apply()
                                            },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(Icons.Rounded.Close, "移除文件夹", tint = Muted, modifier = Modifier.size(16.dp))
                                        }
                                    }
                                }
                                TextButton(
                                    onClick = {
                                        scanFolders = emptySet()
                                        libraryScanPreferences.edit().putStringSet("scan_folders", emptySet()).apply()
                                    }
                                ) { Text("清除目录限制（扫描全部）") }
                            }
                            HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 12.dp))
                            SettingsSwitchRow(
                                icon = Icons.Rounded.Timer,
                                title = "包含短音频",
                                description = "关闭时过滤少于 45 秒的音频；开启后也会扫描短曲和片段",
                                checked = includeShortAudio,
                                onCheckedChange = {
                                    includeShortAudio = it
                                    libraryScanPreferences.edit().putBoolean("include_short_audio", it).apply()
                                }
                            )
                            Text(
                                "扫描范围或条件变更后，点击“立即扫描”使新设置生效。启动时仍优先读取上次扫描缓存。",
                                color = Muted,
                                fontSize = 10.sp,
                                lineHeight = 14.sp
                            )
                        }
                        Spacer(Modifier.height(14.dp))
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("BPM / 节拍分析", color = TextMain, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                    Text(
                                        if (bpmAnalysisRunning) "正在后台分析曲库音乐"
                                        else if (bpmAnalysisTotal > 0 && bpmAnalysisDone >= bpmAnalysisTotal) "本轮分析已完成"
                                        else "手动启动全曲库 BPM 与节拍分析",
                                        color = Muted,
                                        fontSize = 11.sp
                                    )
                                }
                                TextButton(onClick = onAnalyzeBpm, enabled = !bpmAnalysisRunning && tracks.isNotEmpty()) {
                                    Text(if (bpmAnalysisRunning) "分析中…" else "重新分析")
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            val bpmProgress = if (bpmAnalysisTotal > 0) {
                                (bpmAnalysisDone.toFloat() / bpmAnalysisTotal.toFloat()).coerceIn(0f, 1f)
                            } else 0f
                            Box(
                                Modifier.fillMaxWidth().height(5.dp)
                                    .clip(CircleShape).background(Hairline)
                            ) {
                                Box(
                                    Modifier.fillMaxWidth(bpmProgress).fillMaxHeight()
                                        .background(DeckA)
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(
                                if (bpmAnalysisTotal > 0) {
                                    "已完成 ${bpmAnalysisDone} / ${bpmAnalysisTotal} 首 · 已识别 BPM ${bpmAnalysisFound} 首"
                                } else {
                                    "尚无 BPM 分析记录"
                                },
                                color = TextMain,
                                fontSize = 11.sp
                            )
                            Text(
                                if (bpmAnalysisRunning) "后台最多同时分析 2 首，不影响正常播放。"
                                else if (bpmAnalysisTotal > 0) "未识别出有效 BPM：${(bpmAnalysisDone - bpmAnalysisFound).coerceAtLeast(0)} 首"
                                else "点击“重新分析”可强制重新计算全部歌曲，不依赖旧 BPM 缓存。",
                                color = Muted,
                                fontSize = 10.sp,
                                lineHeight = 14.sp
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        }
                        if (settingsPage == "appearance") {
                        SettingsSectionLabel("主题", DeckA, "选择界面的明暗风格")
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 14.dp) {
                            ThemeModeSelector(themeMode) {
                                themeMode = it
                                preferences.edit().putString("theme_mode", it.name).apply()
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                        
                        }
                        if (settingsPage == "lyrics") {
                        SettingsSectionLabel("歌词与副标题", DeckA)
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            val subtitleOptions = listOf(
                                "artist" to "显示歌手",
                                "lyrics" to "显示原文",
                                "translation" to "显示翻译",
                                "bilingual" to "显示双语",
                            )
                            SettingsDropdownRow(
                                title = "歌词显示方式",
                                selectedLabel = subtitleOptions.firstOrNull { it.first == miniSubtitleMode }?.second ?: "显示歌手",
                                options = subtitleOptions,
                                onSelected = { mode ->
                                    miniSubtitleMode = mode
                                    preferences.edit().putString("mini_subtitle_mode", mode).apply()
                                }
                            )
                            HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 12.dp))
                            SettingsSwitchRow(
                                icon = Icons.Rounded.CloudDownload,
                                title = "网络歌词源",
                                description = "开启后在内嵌歌词、本地 LRC 和缓存均未命中时，从 AMLL TTML DB / 网易云 / LRCLIB 获取；关闭后不发起网络请求",
                                checked = onlineLyricsEnabled,
                                onCheckedChange = {
                                    onlineLyricsEnabled = it
                                    preferences.edit().putBoolean("lyrics_online_enabled", it).apply()
                                }
                            )
                            if (onlineLyricsEnabled) {
                                SettingsDropdownRow(
                                    title = "歌词来源",
                                    selectedLabel = lyricsSourceMode.label,
                                    options = LyricsSourceMode.values().map { it to it.label },
                                    onSelected = { option ->
                                        if (lyricsSourceMode != option) {
                                            lyricsSourceMode = option
                                            preferences.edit().putString("lyrics_source_mode", option.key).apply()
                                            LyricsRepository.clearPreloaded()
                                        }
                                    }
                                )
                                Text(lyricsSourceMode.hint, color = Muted, fontSize = 10.sp, lineHeight = 14.sp)
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 12.dp))
                                Row(
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                        .clickable(enabled = !allFilesAccess) {
                                            val intent = android.content.Intent(
                                                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                                Uri.parse("package:${context.packageName}")
                                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                            runCatching { context.startActivity(intent) }.onFailure {
                                                runCatching {
                                                    context.startActivity(
                                                        android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                                    )
                                                }
                                            }
                                        },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(Icons.Rounded.FolderOpen, null, tint = DeckB, modifier = Modifier.size(22.dp))
                                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                        Text("读取同目录 .lrc / .ttml 歌词文件", color = TextMain, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                                        Text(
                                            if (allFilesAccess) "已授权：会读取与歌曲同名的 LRC / TTML 文件"
                                            else "未授权：Android 11+ 默认读不到歌曲旁边的歌词文件。点这里开启「所有文件访问权限」",
                                            color = Muted, fontSize = 10.sp, lineHeight = 14.sp
                                        )
                                    }
                                    if (!allFilesAccess) Icon(Icons.Rounded.ChevronRight, null, tint = Muted)
                                }
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                        
                        }
                        if (settingsPage == "appearance") {
                        SettingsSectionLabel("流光背景", DeckA, "背景光晕随封面取色缓慢流动")
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 14.dp) {
                            Box(
                                Modifier.fillMaxWidth().height(88.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .ambientBackground(
                                        animatedPrimary, animatedSecondary, animatedTertiary,
                                        animate = flowMode.animatesOnPlayer, strength = 1.3f,
                                        extras = animatedExtras, idle = current == null,
                                    ),
                                contentAlignment = Alignment.BottomStart,
                            ) {
                                Text(
                                    "预览 · " + flowMode.caption,
                                    color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(10.dp).clip(CircleShape)
                                        .background(Color.Black.copy(alpha = .34f))
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                            Spacer(Modifier.height(12.dp))
                            SettingsChoiceCards(
                                options = listOf(
                                    ChoiceOption(FlowMode.PLAYER_ONLY, FlowMode.PLAYER_ONLY.label, "播放页与歌词页", Icons.Rounded.PlayCircle),
                                    ChoiceOption(FlowMode.ALWAYS, FlowMode.ALWAYS.label, "所有页面", Icons.Rounded.AutoAwesome),
                                    ChoiceOption(FlowMode.OFF, FlowMode.OFF.label, "纯白 / 深色底", Icons.Rounded.Block),
                                ),
                                selected = flowMode,
                                onSelect = {
                                    flowMode = it
                                    preferences.edit().putString("flow_mode", it.key).apply()
                                },
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        SettingsSectionLabel("播放页", DeckB)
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
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            SettingsSwitchRow(
                                icon = Icons.Rounded.MotionPhotosOn,
                                title = "Apple Music 动态封面",
                                description = "匹配到官方动态视频时静音播放；未匹配则显示本地封面",
                                checked = dynamicCoverEnabled,
                                onCheckedChange = {
                                    dynamicCoverEnabled = it
                                    preferences.edit().putBoolean("dynamic_cover_enabled", it).apply()
                                }
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        SettingsSectionLabel("沉浸", DeckA)
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            SettingsSwitchRow(
                                icon = Icons.Rounded.Fullscreen,
                                title = "沉浸式状态栏",
                                description = "隐藏顶部状态栏；从屏幕顶端下滑可临时唤出",
                                checked = immersiveStatusBar,
                                onCheckedChange = { immersiveStatusBar = it; savePreference("immersive_status_bar", it) }
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        
                        }
                        if (settingsPage == "audio") {
                        SettingsSectionLabel("音频输出", DeckB)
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
                        val newEngineSelected = true
                        var outputBackend by remember {
                            mutableStateOf(audioPreferences.getString("new_output_backend", "oboe") ?: "oboe")
                        }
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Text("播放引擎", color = TextMain, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text("新引擎为唯一播放引擎；输出异常时会在后台自动恢复，并按需回退到 Oboe 后端。", color = Muted, fontSize = 11.sp, lineHeight = 16.sp)
                            HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 8.dp))
                            SettingsDropdownRow(
                                title = "输出后端",
                                selectedLabel = when (outputBackend) {
                                    "aaudio" -> "AAudio（原生低延迟回调）"
                                    "audiotrack" -> "AudioTrack（独立高优先级线程）"
                                    else -> "Oboe（低延迟回调）"
                                },
                                options = listOf(
                                    "oboe" to "Oboe（低延迟回调）",
                                    "aaudio" to "AAudio（原生低延迟回调）",
                                    "audiotrack" to "AudioTrack（独立高优先级线程）"
                                ),
                                onSelected = { value ->
                                    outputBackend = value
                                    audioPreferences.edit().putString("new_output_backend", value).apply()
                                }
                            )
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
                            SettingsDropdownRow(
                                title = "采样率",
                                selectedLabel = when (outRate) {
                                    44100 -> "44.1 kHz"
                                    48000 -> "48 kHz"
                                    96000 -> "96 kHz"
                                    192000 -> "192 kHz"
                                    else -> "自动（48 kHz）"
                                },
                                options = listOf(0 to "自动（48 kHz）", 44100 to "44.1 kHz", 48000 to "48 kHz", 96000 to "96 kHz", 192000 to "192 kHz"),
                                onSelected = { value -> if (outRate != value) { outRate = value; applyOutput() } }
                            )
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
                        
                        }
                        if (settingsPage == "diagnostics") {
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
                        
                        }
                        if (settingsPage == "decoder") {
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Text("解码器选择", color = TextMain, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text("切换后对之后新启动的解码任务生效；已开始预解码的下一首不会中途切换。", color = Muted, fontSize = 11.sp, lineHeight = 16.sp)
                            Spacer(Modifier.height(10.dp))
                            SettingsDropdownRow(
                                title = "解码器模式",
                                selectedLabel = decoderMode.title,
                                options = DecoderCatalog.Mode.values().map { it to it.title },
                                onSelected = { mode ->
                                    decoderMode = mode
                                    audioPreferences.edit().putString(DecoderCatalog.PREF_KEY, mode.name).apply()
                                }
                            )
                            Text(decoderMode.description, color = Muted, fontSize = 10.sp, lineHeight = 14.sp)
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
                        
                        }
                        if (settingsPage == "audio") {
                            Text("预增益会在现有限幅器之前应用；遇到峰值过高的片段时，限幅器会自动控制峰值。", color = Muted, fontSize = 11.sp, lineHeight = 17.sp, modifier = Modifier.padding(horizontal = 16.dp))
                        }
                        Spacer(Modifier.height(28.dp))
                    }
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
                    modifier = Modifier.ambientBackground(animatedPrimary, animatedSecondary, animatedTertiary, animate = false, extras = animatedExtras, idle = current == null),
                )
            }
        }
        }
    }
}

}

/**
 * 设置项下拉：左标题、右当前值 + 上下箭头（iOS 选择器样式）；
 * 弹出层使用主题的 menuSurface（浅/深色自适应）、大圆角、细描边与柔和阴影，选中项带强调色与对勾。
 */
@Composable
private fun <T> SettingsDropdownRow(
    title: String,
    selectedLabel: String,
    options: List<Pair<T, String>>,
    onSelected: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val palette = LocalSonicPalette.current
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .clickable { expanded = true }
                .padding(horizontal = 4.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, color = TextMain, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            Box {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(selectedLabel, color = Muted, fontSize = 13.sp)
                    Spacer(Modifier.width(4.dp))
                    Icon(Icons.Rounded.UnfoldMore, contentDescription = "展开选项", tint = Muted, modifier = Modifier.size(18.dp))
                }
                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    modifier = Modifier.widthIn(min = 172.dp),
                    offset = androidx.compose.ui.unit.DpOffset(0.dp, 8.dp),
                    shape = RoundedCornerShape(18.dp),
                    containerColor = palette.menuSurface,
                    tonalElevation = 0.dp,
                    shadowElevation = 16.dp,
                    border = androidx.compose.foundation.BorderStroke(0.5.dp, palette.hairline),
                ) {
                    options.forEachIndexed { index, (value, label) ->
                        val selected = label == selectedLabel
                        DropdownMenuItem(
                            text = {
                                Text(
                                    label,
                                    color = if (selected) DeckA else TextMain,
                                    fontSize = 14.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            },
                            onClick = {
                                onSelected(value)
                                expanded = false
                            },
                            trailingIcon = {
                                if (selected) Icon(Icons.Rounded.Check, null, tint = DeckA, modifier = Modifier.size(18.dp))
                            },
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                            modifier = Modifier.background(if (selected) DeckA.copy(alpha = .10f) else Color.Transparent),
                        )
                        if (index < options.lastIndex) {
                            HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = Hairline.copy(alpha = 0.7f))
    }
}
