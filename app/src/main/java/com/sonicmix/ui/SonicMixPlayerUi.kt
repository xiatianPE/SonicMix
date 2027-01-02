package com.sonicmix.ui

import androidx.compose.ui.layout.positionInRoot
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.SortByAlpha
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Person
import android.content.Context
import android.content.res.Configuration
import android.content.Intent
import android.provider.DocumentsContract
import android.graphics.BitmapFactory
import android.icu.text.Transliterator
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.net.Uri
import android.os.Build
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaExtractor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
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
import kotlin.math.roundToInt

private const val LYRIC_LOOKAHEAD_MS = 120L
private val LibraryIndexSections = listOf("0") + ('A'..'Z').map(Char::toString) + "#"
private val LibraryPinyinTransliterator by lazy {
    Transliterator.getInstance("Han-Latin; Latin-ASCII")
}
private val LyricsSimplifiedTransliterator by lazy {
    Transliterator.getInstance("Traditional-Simplified")
}
private fun simplifyLyricsText(value: String): String =
    if (value.isBlank()) value else runCatching {
        LyricsSimplifiedTransliterator.transliterate(value)
    }.getOrDefault(value)
// 拼音转写很贵（ICU Transliterator），而排序比较器每次比较都会调用它。
// 按字符串缓存结果：同一首歌的标题/歌手只转写一次，排序、搜索、索引条拖动全部命中缓存。
private val LibrarySortTextCache = java.util.concurrent.ConcurrentHashMap<String, String>()
internal fun librarySortText(value: String): String {
    LibrarySortTextCache[value]?.let { return it }
    val result = runCatching { LibraryPinyinTransliterator.transliterate(value).uppercase(Locale.ROOT) }
        .getOrDefault(value.uppercase(Locale.ROOT))
    if (LibrarySortTextCache.size > 50_000) LibrarySortTextCache.clear() // 上限保护，避免无限增长
    LibrarySortTextCache[value] = result
    return result
}
private class LibrarySortKey(val section: Int, val title: String, val artist: String)
internal fun libraryIndexKey(value: String): String {
    val first = librarySortText(value).firstOrNull() ?: return "#"
    return when {
        first in '0'..'9' -> "0"
        first in 'A'..'Z' -> first.toString()
        else -> "#"
    }
}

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
    onPlayQueueItem: (Int) -> Unit,
    onMoveQueueItem: (Int, Int) -> Unit,
    onClearQueue: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSeek: (Long) -> Unit,
    onTransitionSecondsChange: (Int) -> Unit,
    onTogglePlayback: () -> Unit,
    onAutoMixChange: (Boolean) -> Unit,
    onRetryAudioOutput: () -> Unit,
    onRefresh: () -> Unit,
    onAnalyzeBpm: () -> Unit,
    onArchiveMusic: (String) -> Unit,
) {
    // 页面 / 覆盖层状态集中在 OverlayState；下面用属性委托保留原来的局部变量名，读写点无需改动。
    val ui = rememberOverlayState()
    var query by ui::query
    var showSearch by ui::showSearch
    var showNowPlaying by ui::showNowPlaying
    var showSettings by ui::showSettings
    var showDeveloper by ui::showDeveloper
    val context = LocalContext.current
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var landscapeControlsCompact by remember { mutableStateOf(false) }
    var landscapeInteractionToken by remember { mutableIntStateOf(0) }
    LaunchedEffect(isLandscape, showNowPlaying, landscapeInteractionToken) {
        if (isLandscape && showNowPlaying) {
            landscapeControlsCompact = false
            kotlinx.coroutines.delay(2_000)
            landscapeControlsCompact = true
        } else {
            landscapeControlsCompact = false
        }
    }
    val hapticFeedback = LocalHapticFeedback.current
    var trackChangeDirection by remember { mutableIntStateOf(1) }
    // HazeState 在页面生命周期内保持稳定，搜索展开/收起只改变覆盖层，不重建背景渲染树。
    val hazeState = remember { HazeState() }
    val settingsHazeState = remember { HazeState() }
    val playerHazeState = remember { HazeState() } // 播放页自己的 Haze 源：右上角面板的液态玻璃从这里取背景
    val libraryListState = rememberLazyListState() // 提到 key 外面，重建列表时滚动位置不丢
    var librarySortAscending by rememberSaveable { mutableStateOf(true) }
    val sortContext = LocalContext.current
    var librarySortMode by remember {
        mutableStateOf(sortContext.getSharedPreferences("sonicmix_library_settings", android.content.Context.MODE_PRIVATE)
            .getString("library_sort_mode", "title") ?: "title")
    }
    var librarySortMenu by remember { mutableStateOf(false) }
    var showLyrics by ui::showLyrics
    // 横屏播放页右栏本身带歌词：停在歌词页时转横屏，自动回到播放页
    LaunchedEffect(isLandscape, showLyrics) {
        if (isLandscape && showLyrics) {
            showNowPlaying = true
            showLyrics = false
        }
    }
    var showOutputDeviceMenu by remember { mutableStateOf(false) }
    var landscapeLayerMenu by remember { mutableStateOf(false) }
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
    var archiveDestinationTreeUri by remember(context) {
        mutableStateOf(libraryScanPreferences.getString("archive_destination_tree_uri", null))
    }
    val archiveDestinationPath = remember(archiveDestinationTreeUri) {
        if (archiveDestinationTreeUri.isNullOrBlank()) {
            "尚未选择归档位置"
        } else {
            runCatching {
                val treeUri = Uri.parse(archiveDestinationTreeUri)
                val documentId = DocumentsContract.getTreeDocumentId(treeUri)
                val separator = documentId.indexOf(':')
                val volume = if (separator >= 0) documentId.substring(0, separator) else "primary"
                val relative = if (separator >= 0) documentId.substring(separator + 1) else documentId
                val root = if (volume.equals("primary", true)) "/storage/emulated/0" else "/storage/$volume"
                listOf(root, relative).filter(String::isNotBlank).joinToString("/")
            }.getOrDefault("已选择归档文件夹")
        }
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
    val archiveDestinationPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                archiveDestinationTreeUri = treeUri.toString()
                libraryScanPreferences.edit().putString("archive_destination_tree_uri", treeUri.toString()).apply()
            }.onFailure {
                android.util.Log.e("SonicMixArchive", "Unable to retain archive destination permission", it)
            }
        }
    }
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
    val settingsUiState = remember(context) { SettingsUiState(preferences) }
    val coverMotion = settingsUiState.coverMotion
    val dynamicCoverEnabled = settingsUiState.dynamicCoverEnabled
    val showTranslation = settingsUiState.showTranslation
    val onlineLyricsEnabled = settingsUiState.onlineLyricsEnabled
    val lyricsSourceMode = settingsUiState.lyricsSourceMode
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
    val immersiveStatusBar = settingsUiState.immersiveStatusBar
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
    val miniSubtitleMode = settingsUiState.miniSubtitleMode
    var showSubtitleOptions by rememberSaveable { mutableStateOf(false) }
    var settingsPage by rememberSaveable { mutableStateOf<String?>(null) }
    val flowMode = settingsUiState.flowMode
    // 曲库 / 设置 / 歌单等普通页面只在「总是」时流动；播放页与歌词页在「仅播放页」与「总是」时流动
    val flowMotion = flowMode.animatesOnHome
    val playerFlowMotion = flowMode.animatesOnPlayer
    val themeMode = settingsUiState.themeMode
    var transitionSecondsUi by remember(transitionSeconds) { mutableFloatStateOf(transitionSeconds.toFloat()) }
    val current = currentSong
    LaunchedEffect(current?.id) { com.sonicmix.AppLog.i("界面", "收到的当前曲目 = ${current?.title}") }
    var audioInfo by remember(current?.id) { mutableStateOf("正在读取音频信息…") }
    LaunchedEffect(current?.id, current?.uri) {
        audioInfo = if (current == null) "暂无音频信息" else withContext(Dispatchers.IO) {
            readAudioInfo(context, current.uri)
        }
    }
    val queuePosition = remember(displayOrder, currentIndex) { displayOrder.indexOf(currentIndex) }
    val nextIndex = if (queuePosition >= 0 && queuePosition + 1 < displayOrder.size) displayOrder[queuePosition + 1] else -1
    val next = tracks.getOrNull(nextIndex)
    val upcomingQueue = remember(displayOrder, queuePosition) {
        if (queuePosition >= 0) displayOrder.drop(queuePosition + 1) else displayOrder
    }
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
    val displayOrderState = rememberUpdatedState(displayOrder)
    val currentIndexState = rememberUpdatedState(currentIndex)
    val playbackModeState = rememberUpdatedState(playbackMode)
    val nextState = rememberUpdatedState(next)
    val tracksState = rememberUpdatedState(tracks)
    val isPlayingState = rememberUpdatedState(isPlaying)
    val isMixingState = rememberUpdatedState(isMixing)
    val statusState = rememberUpdatedState(status)
    val activeDeckState = rememberUpdatedState(activeDeck)
    val hasDeckBState = rememberUpdatedState(hasDeckB)
    val autoMixState = rememberUpdatedState(autoMixEnabled)
    val durationState = rememberUpdatedState(currentDurationMs)
    val bpmState = rememberUpdatedState(bpmById)
    val indexById = remember(tracks) {
        HashMap<Long, Int>(tracks.size * 2).also { map -> tracks.forEachIndexed { index, track -> map[track.id] = index } }
    }
    // 排序键每首歌只算一次（tracks 变化才重算）；之后每次输入搜索词 / 切换升降序只做纯比较，不再转写拼音。
    val keyedTracks = remember(tracks) {
        tracks.map { track ->
            val titleKey = librarySortText(track.title)
            track to LibrarySortKey(
                section = LibraryIndexSections.indexOf(libraryIndexKey(track.title)),
                title = titleKey,
                artist = librarySortText(track.artist),
            )
        }
    }
    val filtered = remember(keyedTracks, query, librarySortAscending, librarySortMode) {
        val source = if (query.isBlank()) keyedTracks else keyedTracks.filter { (track, _) ->
            track.title.contains(query, true) || track.artist.contains(query, true) ||
                track.album.contains(query, true)
        }
        val byTitle = compareBy<Pair<Track, LibrarySortKey>> { it.second.section }
            .thenBy { it.second.title }
            .thenBy { it.second.artist }
        val comparator = when (librarySortMode) {
            "artist" -> compareBy<Pair<Track, LibrarySortKey>> {
                LibraryIndexSections.indexOf(libraryIndexKey(it.first.artist))
            }.thenBy { it.second.artist }.thenBy { it.second.title }
            "recent" -> compareByDescending<Pair<Track, LibrarySortKey>> { it.first.modifiedTimeSec }
                .thenBy { it.second.title }
            "duration" -> compareBy<Pair<Track, LibrarySortKey>> { it.first.durationMs }
                .thenBy { it.second.title }
            else -> byTitle
        }
        source.sortedWith(if (librarySortAscending) comparator else comparator.reversed()).map { it.first }
    }
    // 字母 → 列表中第一首的位置：索引条拖动时 O(1) 查表，不再每个触摸事件线性扫描整张曲库。
    val sectionFirstIndex = remember(filtered) {
        HashMap<String, Int>(64).also { map ->
            // 字母索引只在按标题 / 歌手排序时有意义
            if (librarySortMode == "title" || librarySortMode == "artist") {
                filtered.forEachIndexed { index, track ->
                    val value = if (librarySortMode == "artist") track.artist else track.title
                    map.putIfAbsent(libraryIndexKey(value), index)
                }
            }
        }
    }
    // 索引必须与当前列表的实际排序一致；降序时数字/符号分组也会随列表移动。
    // 只展示存在的分组，避免手指滑过空分组时索引停住、列表不跟手。
    val availableLibrarySections = remember(sectionFirstIndex) {
        sectionFirstIndex.entries.sortedBy { it.value }.map { it.key }
    }
    var activeLibrarySection by remember { mutableStateOf<String?>(null) }
    var activeLibraryIndexY by remember { mutableFloatStateOf(0f) }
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
    // 只转换界面展示副本，原始歌词缓存和文件内容始终保持不变。
    val lyricsDisplayResult = remember(lyricsResult, settingsUiState.traditionalToSimplified) {
        if (!settingsUiState.traditionalToSimplified) lyricsResult else lyricsResult.copy(
            lines = lyricsResult.lines.map { line ->
                line.copy(
                    originalText = simplifyLyricsText(line.originalText),
                    translatedText = simplifyLyricsText(line.translatedText),
                    wordTimings = line.wordTimings.map { word -> word.copy(text = simplifyLyricsText(word.text)) },
                )
            }
        )
    }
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
    val lyricClockEnabled = lyricsDisplayResult.synced && lyricsDisplayResult.lines.isNotEmpty() && (showLyrics || showNowPlaying)
    val lyricSmoothPos = rememberSmoothPositionMs(
        positionMs = { positionProvider() },
        isPlaying = lyricPlaybackState.value,
        enabled = lyricClockEnabled,
    )
    // derivedStateOf：时钟每帧变化，但只有“当前行”真的换了，读取它的地方才会更新
    val lyricIndexState = remember(lyricsDisplayResult, lyricClockEnabled) {
        derivedStateOf {
            if (lyricsDisplayResult.synced) {
                val pos = if (lyricClockEnabled) lyricSmoothPos() + LYRIC_WORD_LEAD_MS
                else positionProvider() + LYRIC_LOOKAHEAD_MS
                lyricsDisplayResult.lines.activeIndexAt(pos).coerceAtLeast(0)
            } else -1
        }
    }
    // 宽屏右栏歌词在子组合里读取，避免停在上一首
    val lyricsDisplayState = rememberUpdatedState(lyricsDisplayResult)
    val lyricIndexHolder = rememberUpdatedState(lyricIndexState)
    val currentLyricLine = lyricsDisplayResult.lines.getOrNull(lyricIndexState.value)
    // 播放页预览的逐字高亮：只有预览可见、且这一行带逐字时间时才逐帧外推进度
    val previewWordSynced = lyricsDisplayResult.synced && currentLyricLine?.wordTimings?.any { it.text.isNotBlank() } == true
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
    var showQueue by rememberSaveable { mutableStateOf(false) }
    var showBrowser by rememberSaveable { mutableStateOf(false) }
    // 资料库的分类 / 详情 / 滚动位置放在外层：界面节点重建时不丢
    val browserState = rememberLibraryBrowserState()
    LaunchedEffect(TrackRequests.view) {
        val (tab, group) = TrackRequests.view ?: return@LaunchedEffect
        ui.closeSearch()
        showNowPlaying = false
        // 记下从哪里进来的，返回时一步回去
        val wasBrowser = showBrowser
        val oldTab = browserState.tab
        val oldGroup = browserState.group
        val oldQuery = browserState.query
        val oldReturn = browserState.returnTo
        browserState.returnTo = {
            browserState.tab = oldTab
            browserState.group = oldGroup
            browserState.query = oldQuery
            browserState.returnTo = oldReturn
            showBrowser = wasBrowser
        }
        browserState.tab = tab
        browserState.group = group
        browserState.query = ""
        showBrowser = true
        TrackRequests.view = null
    }
    // 非空 = 切换胶囊正在显示
    var switchAnchor by remember { mutableStateOf<androidx.compose.ui.geometry.Offset?>(null) }
    LaunchedEffect(libraryListState.isScrollInProgress) {
        if (libraryListState.isScrollInProgress) switchAnchor = null
    }
    val coverFlight = remember { CoverFlightState() }
    // 打开 0.64s / 关闭 0.52s，iOS 式曲线：起步柔和、收尾缓慢。封面飞行和面板淡入共用这一个进度。
    val queueProgress = animateFloatAsState(
        targetValue = if (showQueue) 1f else 0f,
        animationSpec = tween(
            durationMillis = if (showQueue) 640 else 520,
            easing = androidx.compose.animation.core.CubicBezierEasing(0.32f, 0.72f, 0f, 1f),
        ),
        label = "queue-cover-flight",
    )
    val queueVisible by remember { derivedStateOf { showQueue || queueProgress.value > 0f } }
    // 队列完全展开后会盖住播放页：这时播放页底下的流光不再需要画（只在跨过 1f 的瞬间重组，不会逐帧重组）。
    val queueCoversPlayer by remember { derivedStateOf { queueProgress.value >= 1f } }
    fun openQueue() { coverFlight.captureSource(); showQueue = true }
    fun closeQueue() { coverFlight.captureSource(); showQueue = false }
    BackHandler(enabled = ui.hasOverlay) { ui.back() }
    // 后注册的优先：播放队列在最上层，返回键先关它
    BackHandler(enabled = showQueue) { closeQueue() }
    BackHandler(enabled = showOutputDeviceMenu) { showOutputDeviceMenu = false }
    BackHandler(enabled = showSettings) {
        if (settingsPage != null) {
            settingsPage = if (settingsPage == "licenses") "about" else null
        } else {
            showSettings = false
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

    // 播放页 / 歌词页 / 设置页 / 开发者页完全盖住曲库后，曲库底下的流光改画纯色：
    // 只暂停动画不够——别的页面一动，被盖住的着色器仍会被 GPU 逐帧重放。
    // 延迟 650ms 再切换，避开这些页面淡入的过程，不会露出突变；开始关闭时立刻恢复。
    val fullOverlayOpen = (showNowPlaying && current != null) || (showLyrics && current != null) ||
        showSettings || showDeveloper
    var libraryBackdropIdle by remember { mutableStateOf(false) }
    LaunchedEffect(fullOverlayOpen) {
        if (fullOverlayOpen) {
            kotlinx.coroutines.delay(650L)
            libraryBackdropIdle = true
        } else {
            libraryBackdropIdle = false
        }
    }
    // 没有音乐状态（还没有选中任何歌曲）时整套界面呈现「高级白」；用户在设置里显式选了深色则尊重选择。
    val idleWhite = current == null && themeMode != ThemeMode.DARK
    SonicTheme(themeMode, forceLight = idleWhite, backdrop = null, flatBackground = flowMode == FlowMode.OFF) {
        SharedTransitionLayout {
        // 纯净 Haze：不叠加白色/黑色/专辑色 Tint，让胶囊中心只显示实时模糊背景。
        val capsuleHazeStyle = SonicLiquidGlassHazeStyle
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
                        plain = !flowMotion || libraryBackdropIdle,
                        // 曲库滚动时暂停流光：背景不再每帧重绘/重新模糊，GPU 全部让给列表滚动
                        pauseWhen = { libraryListState.isScrollInProgress },
                    )
            )
            }
            val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val statusTop = TopSystemInsets.asPaddingValues().calculateTopPadding()
            // 不再给外层 Box 加 statusBarsPadding：那会让列表在状态栏下沿被硬裁断（产生一条“隔断线”）。
            // 改为让列表一直铺到屏幕顶端，顶部留出状态栏高度作为内边距，滚动内容在状态栏区域内渐隐。
            // 曲库页与资料库交叉过渡：一边淡出左移，另一边淡入
            // 横屏：曲库并入资料库（“歌曲”分类），只有一个界面
            val browserOn = showBrowser || isLandscape
            val libraryShown = animateFloatAsState(
                if (browserOn) 0f else 1f,
                tween(if (browserOn) 140 else 240, delayMillis = if (browserOn) 0 else 80),
                label = "library-switch",
            )
            val libraryComposed by remember { derivedStateOf { libraryShown.value > 0f } }
            Box(Modifier.fillMaxSize().graphicsLayer {
                alpha = libraryShown.value
                translationX = -32.dp.toPx() * (1f - libraryShown.value)
            }) {
                key(showSearch, current != null) {
                LazyColumn(
                    state = libraryListState,
                    modifier = Modifier.fillMaxSize()
                         .then(if (isLandscape) Modifier.widthIn(max = 1000.dp).align(Alignment.TopCenter) else Modifier)
                         .statusBarFade().hazeSource(state = hazeState),
                    // 顶部让出状态栏；底部留出胶囊播放器的高度，列表可以滚到胶囊下面被它“透出”
                    contentPadding = PaddingValues(
                        start = 12.dp, end = 12.dp,
                        top = statusTop + 92.dp,
                        bottom = navBottom + 92.dp +
                            if (showSearch) WindowInsets.ime.asPaddingValues().calculateBottomPadding() else 0.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    item(key = "library-output-unavailable") {
                        if (status == AUDIO_OUTPUT_UNAVAILABLE_STATUS) {
                            AudioOutputUnavailableBanner(onRetryAudioOutput)
                        }
                    }
                    itemsIndexed(filtered, key = { _, track -> track.id }, contentType = { _, _ -> "track" }) { _, track ->
                        val realIndex = indexById[track.id] ?: -1
                        // BPM 分析期间 map 会频繁更新；每行只订阅自己那一项，别的行不会跟着重组。
                        val rowBpm by remember(track.id) { derivedStateOf { bpmState.value[track.id] } }
                        LibraryTrackRow(
                            track = track,
                            isCurrent = track.id == current?.id,
                            bpm = rowBpm,
                            onClick = { if (realIndex >= 0) onSelect(realIndex) },
                        )
                    }
                }
                }
                // 固定在顶部的导航层：列表从其下方滚动，毛玻璃实时模糊背后的曲目内容。
                if (!browserOn || libraryComposed) {
                    key(showSearch, current != null) {
                    Box(
                        Modifier.align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .padding(top = statusTop)
                            .height(92.dp)
                            .hazeEffect(state = hazeState, style = SonicLiquidGlassHazeStyle)
                            .padding(horizontal = 18.dp, vertical = 4.dp)
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            Text("SonicMix", fontSize = 26.sp, fontWeight = FontWeight.Bold,
                                color = TextMain, letterSpacing = (-0.5).sp)
                            Row(Modifier.fillMaxWidth().padding(top = 2.dp, start = 6.dp, end = 6.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) {
                                    LibrarySwitchLabel("曲库 · ${filtered.size} 首", onClick = { switchAnchor = it })
                                }
                                androidx.compose.material3.Icon(Icons.Rounded.Shuffle, "随机播放", tint = TextMain,
                                    modifier = Modifier.clip(CircleShape)
                                        .clickable(enabled = filtered.isNotEmpty()) {
                                            onPlayPlaylist(filtered.mapNotNull { indexById[it.id] }.shuffled())
                                        }.padding(horizontal = 10.dp, vertical = 5.dp).size(20.dp))
                                Box {
                                    val sortOptions = listOf(
                                        "title" to "标题", "artist" to "歌手",
                                        "recent" to "最近更新", "duration" to "时长",
                                    )
                                    val sortLabel = sortOptions.firstOrNull { it.first == librarySortMode }?.second ?: "标题"
                                    Text(sortLabel + if (librarySortAscending) " ↓" else " ↑", color = TextMain,
                                        fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.clip(CircleShape).clickable { librarySortMenu = true }
                                            .padding(horizontal = 10.dp, vertical = 7.dp))
                                    androidx.compose.material3.DropdownMenu(
                                        expanded = librarySortMenu,
                                        onDismissRequest = { librarySortMenu = false },
                                    ) {
                                        sortOptions.forEach { (mode, name) ->
                                            androidx.compose.material3.DropdownMenuItem(
                                                // 再点一次当前项即倒序
                                                text = { Text(if (mode == librarySortMode) "$name ✓" else name) },
                                                leadingIcon = {
                                                    androidx.compose.material3.Icon(
                                                        when (mode) {
                                                            "artist" -> Icons.Rounded.Person
                                                            "recent" -> Icons.Rounded.History
                                                            "duration" -> Icons.Rounded.Schedule
                                                            else -> Icons.Rounded.SortByAlpha
                                                        }, null,
                                                    )
                                                },
                                                onClick = {
                                                    librarySortAscending = if (mode == librarySortMode) !librarySortAscending else true
                                                    librarySortMode = mode
                                                    libraryScanPreferences.edit().putString("library_sort_mode", mode).apply()
                                                    librarySortMenu = false
                                                    uiScope.launch { libraryListState.scrollToItem(0) }
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    }
                }
                if (availableLibrarySections.isNotEmpty() && (!browserOn || libraryComposed)) {
                    // 没在拖动时，高亮跟随列表当前最上面那首所在的分组
                    val scrolledSection by remember(sectionFirstIndex, status == AUDIO_OUTPUT_UNAVAILABLE_STATUS) {
                        derivedStateOf {
                            // 列表第 0 项是输出异常提示位，歌曲从第 1 项开始
                            val first = (libraryListState.firstVisibleItemIndex - 1).coerceAtLeast(0)
                            availableLibrarySections.lastOrNull { (sectionFirstIndex[it] ?: 0) <= first }
                        }
                    }
                    val imeBottom = if (showSearch) WindowInsets.ime.asPaddingValues().calculateBottomPadding() else 0.dp
                    BoxWithConstraints(
                        Modifier.align(Alignment.CenterEnd)
                            .padding(end = 2.dp, top = statusTop + 92.dp, bottom = 112.dp + imeBottom)
                            .width(18.dp)
                            .fillMaxHeight(),
                    ) {
                        // 绘制和触摸换算共用同一套格子高度，手指下的字母就是跳转的字母
                        val count = availableLibrarySections.size
                        val slot = minOf(14.dp, maxHeight / count)
                        val letterSize = with(LocalDensity.current) { minOf(9.sp.toPx(), slot.toPx() * .85f).toSp() }
                        val top = (maxHeight - slot * count) / 2
                        Box(
                            Modifier.fillMaxSize()
                                .pointerInput(sectionFirstIndex, slot, top) {
                                    awaitEachGesture {
                                        var lastSection = -1
                                        fun selectSection(y: Float) {
                                            val sectionIndex = ((y - top.toPx()) / slot.toPx())
                                                .toInt().coerceIn(availableLibrarySections.indices)
                                            if (sectionIndex == lastSection) return
                                            lastSection = sectionIndex
                                            val section = availableLibrarySections[sectionIndex]
                                            activeLibrarySection = section
                                            activeLibraryIndexY = top.toPx() + slot.toPx() * (sectionIndex + .5f)
                                            val target = sectionFirstIndex[section] ?: return
                                            hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            libraryListState.requestScrollToItem(1 + target)
                                        }
                                        // 点按和拖动走同一条路径
                                        val down = awaitFirstDown()
                                        down.consume()
                                        try {
                                            selectSection(down.position.y)
                                            while (true) {
                                                val change = awaitPointerEvent().changes
                                                    .firstOrNull { it.id == down.id } ?: break
                                                if (!change.pressed) break
                                                change.consume()
                                                selectSection(change.position.y)
                                            }
                                        } finally {
                                            activeLibrarySection = null
                                        }
                                    }
                                },
                        ) {
                            Column(
                                Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                val highlighted = activeLibrarySection ?: scrolledSection
                                availableLibrarySections.forEach { section ->
                                    Box(Modifier.height(slot), contentAlignment = Alignment.Center) {
                                        Text(
                                            section,
                                            color = if (highlighted == section) DeckA else Muted,
                                            fontWeight = if (highlighted == section) FontWeight.Bold else FontWeight.Normal,
                                            fontSize = letterSize,
                                            lineHeight = letterSize,
                                        )
                                    }
                                }
                            }
                        }
                        AnimatedVisibility(
                            visible = activeLibrarySection != null,
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .offset(
                                    x = (-56).dp,
                                    y = with(LocalDensity.current) {
                                        (activeLibraryIndexY - 22.dp.toPx()).coerceAtLeast(0f).toDp()
                                    },
                                ),
                            enter = androidx.compose.animation.fadeIn(tween(90)) +
                                androidx.compose.animation.scaleIn(tween(120), initialScale = .78f),
                            exit = androidx.compose.animation.fadeOut(tween(100)) +
                                androidx.compose.animation.scaleOut(tween(100), targetScale = .82f),
                        ) {
                            Box(
                                Modifier.size(44.dp)
                                    .shadow(12.dp, RoundedCornerShape(14.dp))
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (LocalSonicPalette.current.dark) Color(0xEE24242A) else Color(0xEEF8F8FC))
                                    .border(1.dp, TextMain.copy(alpha = .16f), RoundedCornerShape(14.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    activeLibrarySection.orEmpty(),
                                    color = TextMain,
                                    fontSize = 22.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                }
            }
                // 资料库画在悬浮栏之下，底部三个控件保持原样可用
                // 搜索 / 播放页 / 设置打开时资料库保持在原地（覆盖层盖在上面），返回后仍是资料库。
                // 与 Haze 源同批重建；浏览状态在 browserState 里，重建不丢。
                key(showSearch, current != null) {
                    // 全限定名：避免误用外层 Column/Row 作用域的同名扩展
                    androidx.compose.animation.AnimatedVisibility(
                        visible = browserOn,
                        enter = androidx.compose.animation.fadeIn(tween(240, delayMillis = 80)) +
                            androidx.compose.animation.slideInHorizontally(tween(320, easing = FastOutSlowInEasing)) { it / 8 },
                        exit = androidx.compose.animation.fadeOut(tween(140)) +
                            androidx.compose.animation.slideOutHorizontally(tween(200)) { it / 8 },
                    ) {
                    LibraryBrowser(
                        state = browserState,
                        searchQuery = if (showSearch) query else null,
                        backEnabled = !ui.hasOverlay && !showQueue && !showOutputDeviceMenu &&
                            // 横屏根页面没有“返回曲库”，把返回键交给系统
                            (!isLandscape || browserState.group != null || browserState.query.isNotEmpty() || browserState.returnTo != null),
                        tracks = tracks,
                        currentId = current?.id,
                        bpmById = bpmState.value,
                        onPlay = onPlayPlaylist,
                        onClose = { showBrowser = false },
                        onSwitch = { switchAnchor = it },
                        hazeState = hazeState,
                        onScrollStarted = { switchAnchor = null },
                        modifier = Modifier.hazeSource(state = hazeState).ambientBackground(
                            animate = flowMotion && !libraryBackdropIdle,
                            plain = !flowMotion || libraryBackdropIdle,
                        ),
                    )
                    }
                }
                TrackDialogsHost()
                switchAnchor?.let { anchor ->
                    LibrarySwitchCapsule(
                        anchor = anchor,
                        hazeState = hazeState,
                        showBrowser = showBrowser,
                        onSelect = { showBrowser = it; browserState.returnTo = null },
                        onDismiss = { switchAnchor = null },
                    )
                }
                // 三段式对称悬浮栏：左右圆形控制键 + 中央弹性胶囊。
            BottomDock(
                modifier = Modifier.align(Alignment.BottomCenter).padding(start = if (isLandscape) 184.dp else 0.dp),
                hazeState = hazeState,
                capsuleHazeStyle = capsuleHazeStyle,
                navBottom = navBottom,
                showSearch = showSearch,
                showSettings = showSettings,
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
                        boundsTransform = { _, _ -> tween(480, easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f)) },
                        enter = androidx.compose.animation.fadeIn(tween(240)),
                        exit = androidx.compose.animation.fadeOut(tween(240)),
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
                    val autoMixEnabled = autoMixState.value
                    val currentDurationMs = durationState.value
                    val bpmById = bpmState.value
                    // 玻璃控件只取背景层，不能取自己所在的滚动列
                    val glassHaze = remember { HazeState() }
                    Box(
                        Modifier.fillMaxSize().hazeSource(state = playerHazeState).hazeSource(state = glassHaze).ambientBackground(
                            tintA = animatedPrimary,
                            tintB = animatedSecondary,
                            tintC = animatedTertiary,
                            extras = animatedExtras,
                            animate = playerFlowMotion && !isTransitionActive,
                            strength = 1.3f,
                            idle = current == null,
                            plain = queueCoversPlayer,
                        )
                    )
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Ink.copy(alpha = .00f), Ink.copy(alpha = .08f), Ink.copy(alpha = .34f)))))
                    // 横屏缩小封面并限制内容最大宽度，避免把竖屏的大封面布局横向拉伸。
                    // 按实际窗口尺寸判断，兼容分屏和折叠屏；平板另给一档封面尺寸。
                    val isLandscape = maxWidth > maxHeight && maxWidth >= 600.dp
                    val isTabletPortrait = !isLandscape && maxWidth >= 600.dp
                    val coverSize = when {
                        isLandscape && maxHeight >= 600.dp -> minOf(maxHeight - 340.dp, maxWidth * .36f, 440.dp)
                        isLandscape -> minOf(maxHeight * .32f, maxWidth * .25f)
                        // 556 = 内容限宽 600 减去左右各 22 的边距
                        isTabletPortrait -> minOf(maxHeight * .42f, 556.dp)
                        else -> minOf(maxWidth * .82f, maxHeight * .39f)
                    }
                    LaunchedEffect(current?.id) { com.sonicmix.AppLog.i("播放页", "标题/封面应显示 = ${current?.title}") }
                    val coverScale by animateFloatAsState(
                        targetValue = if (isPlaying && coverMotion) 1f else if (isLandscape && coverMotion) .92f else .97f,
                        animationSpec = tween(900, easing = FastOutSlowInEasing),
                        label = "cover-breathe"
                    )
                    // 抽屉：0 = 收起，1 = 拉到底；拖动时跟手
                    val drawerProgress = remember { Animatable(0f) }
                    val drawerScope = rememberCoroutineScope()
                    // 横屏只盖左半边，右侧歌词不动
                    val drawerWidth = if (isLandscape) maxWidth * .46f else minOf(maxWidth * .82f, 360.dp)
                    val drawerWidthPx = with(LocalDensity.current) { drawerWidth.toPx() }
                    val drawerVisible by remember { derivedStateOf { drawerProgress.value > 0f } }
                    val (keepScreenOn, toggleKeepScreenOn) = rememberKeepScreenOn(showNowPlaying)
                    fun settleDrawer(open: Boolean) {
                        drawerScope.launch {
                            drawerProgress.animateTo(if (open) 1f else 0f, tween(280, easing = FastOutSlowInEasing))
                        }
                    }
                    fun dragDrawer(amount: Float) {
                        drawerScope.launch { drawerProgress.snapTo((drawerProgress.value + amount / drawerWidthPx).coerceIn(0f, 1f)) }
                    }
                    // 右拉打开；封面上的左右滑仍是切歌（子级先拿走手势）
                    val openDrawerGesture = Modifier.pointerInput(drawerWidthPx) {
                        var total = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { total = 0f },
                            onDragEnd = { settleDrawer(total > drawerWidthPx * .3f) },
                            onDragCancel = { settleDrawer(false) },
                        ) { change, amount -> change.consume(); total += amount; dragDrawer(amount) }
                    }
                    Column(
                        (if (isLandscape) {
                            Modifier.fillMaxHeight().widthIn(max = 1120.dp).fillMaxWidth().align(Alignment.TopCenter)
                        } else if (isTabletPortrait) {
                            Modifier.fillMaxHeight().widthIn(max = 600.dp).fillMaxWidth().align(Alignment.TopCenter)
                        } else {
                            Modifier.fillMaxSize()
                        }).then(if (isLandscape) Modifier else openDrawerGesture)
                        .pointerInput(isLandscape, showNowPlaying) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                                    landscapeInteractionToken++
                                }
                            }
                        }.statusBarFade().hazeSource(state = playerHazeState)
                            .then(if (isLandscape) Modifier else Modifier.verticalScroll(rememberScrollState()))
                            .topBarsPadding().navigationBarsPadding()
                            .padding(horizontal = if (isLandscape) 20.dp else 22.dp).padding(bottom = if (isLandscape) 8.dp else 18.dp)
                    ) {
                        if (!isLandscape) {
                            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                LiquidGlassIconButton(glassHaze, SonicLiquidGlassHazeStyle, Icons.Rounded.KeyboardArrowDown, "收起", size = 42.dp,
                                    refraction = 14.dp, distortion = 2.3f, reflect = 1.9f, onClick = {
                                    hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    showNowPlaying = false
                                })
                                Spacer(Modifier.weight(1f))
                                // 设备切换 + 分享合二为一：一个按钮，一块面板
                                Box {
                                    LiquidGlassIconButton(glassHaze, SonicLiquidGlassHazeStyle, AirPlayAudioIcon, "播放设备与分享", size = 42.dp,
                                    refraction = 14.dp, distortion = 2.3f, reflect = 1.9f, onClick = {
                                        hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        showOutputDeviceMenu = true
                                    })
                                }
                            }
                        }
                        if (isLandscape) {
                            Row(
                                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 32.dp),
                                horizontalArrangement = Arrangement.spacedBy(24.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                // 左栏：封面 + 标题 + 进度 + 按钮作为一组，同宽、整体居中并略微下移
                                Box(Modifier.weight(1.05f).fillMaxHeight().then(openDrawerGesture)) {
                                    BoxWithConstraints(
                                        Modifier.fillMaxSize().padding(top = 22.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                    val controlsHeight = 136.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
                                    val groupCover = minOf(maxWidth, maxHeight - controlsHeight, 520.dp).coerceAtLeast(96.dp)
                                    Column(
                                        Modifier.width(minOf(maxOf(groupCover, 264.dp), maxWidth)),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                BoxWithConstraints(
                                    Modifier.weight(1f, fill = false).fillMaxWidth(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    val coverSize = minOf(maxHeight, groupCover)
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
                                        Box(
                                            Modifier
                                                // 队列打开期间，真封面隐藏，由 QueueCoverFlight 接管飞行
                                                .graphicsLayer { scaleX = coverScale; scaleY = coverScale; alpha = if (queueProgress.value > 0f) 0f else 1f }
                                                .onGloballyPositioned { coverFlight.coords = it }
                                        ) {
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
                                                val animatedTrack = indexById[animatedTrackId]?.let(tracks::getOrNull)?.takeIf { it.id == animatedTrackId }
                                                    ?: tracks.firstOrNull { it.id == animatedTrackId } ?: current!!
                                                Cover(
                                                    animatedTrack, coverSize,
                                                    Modifier.shadow(26.dp, RoundedCornerShape(28.dp), ambientColor = GlassShadow, spotColor = GlassShadow)
                                                        .sharedElement(
                                                            state = rememberSharedContentState(key = "album_art_${animatedTrackId}"),
                                                            animatedVisibilityScope = fullPlayerVisibilityScope,
                                                            boundsTransform = { _, _ -> tween(480, easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f)) },
                                                        ),
                                                    corner = 28.dp,
                                                    dynamicEnabled = dynamicCoverEnabled,
                                                )
                                            }
                                        }
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
        
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    AnimatedContent(
                                        modifier = Modifier.fillMaxWidth(),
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
                                        Column(Modifier.fillMaxWidth()) {
                                            Text(displayTrack.title, color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.Bold,
                                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(displayTrack.artist, color = Muted, fontSize = 12.sp, maxLines = 1)
                                        }
                                    }
                                }
                                NowPlayingSeekBar(
                                    positionMs = positionMs,
                                    durationMs = currentDurationMs,
                                    trackId = current!!.id,
                                    onSeek = onSeek,
                                    isMixing = isMixing,
                                    glowColor = Color.White,
                                    dense = true,
                                )
                                NetEaseTransportRow(
                                    isPlaying = isPlaying,
                                    playbackMode = playbackMode,
                                    onPrevious = ::skipPreviousWithFeedback,
                                    onNext = ::skipNextWithFeedback,
                                    onTogglePlayback = onTogglePlayback,
                                    onPlaybackModeChange = onPlaybackModeChange,
                                    onOpenQueue = { openQueue() },
                                    compact = landscapeControlsCompact,
                                    dense = true,
                                )
                                if (status == AUDIO_OUTPUT_UNAVAILABLE_STATUS) {
                                    AudioOutputUnavailableBanner(onRetryAudioOutput)
                                }
                                    }
                                    }
                                }
                                // 右栏：整屏高度的滚动歌词，点一句跳转
                                val lyricsTrack = currentState.value
                                LyricsScreen(
                                    title = lyricsTrack?.title.orEmpty(),
                                    artist = lyricsTrack?.artist.orEmpty(),
                                    result = lyricsDisplayState.value,
                                    loading = lyricsLoading,
                                    activeIndex = lyricIndexHolder.value,
                                    positionMs = positionMs,
                                    durationMs = durationState.value,
                                    trackId = lyricsTrack?.id ?: -1L,
                                    isPlaying = lyricPlaybackState,
                                    sharedSmoothPos = lyricSmoothPos,
                                    primary = artworkColors.primary,
                                    secondary = artworkColors.secondary,
                                    tertiary = artworkColors.tertiary,
                                    showTranslation = miniSubtitleMode == "translation" || miniSubtitleMode == "bilingual",
                                    onToggleTranslation = {},
                                    onBack = {},
                                    onReload = { lyricsForceRefresh = true; lyricsReload++ },
                                    onBlocked = { lyricsReload++ },
                                    onSeek = onSeek,
                                    onTogglePlayback = onTogglePlayback,
                                    embedded = true,
                                    embeddedModifier = Modifier.weight(.95f).fillMaxHeight(),
                                )
                            }
                        } else {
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
                                Box(
                                    Modifier
                                        // 队列打开期间，真封面隐藏，由 QueueCoverFlight 接管飞行
                                        .graphicsLayer { scaleX = coverScale; scaleY = coverScale; alpha = if (queueProgress.value > 0f) 0f else 1f }
                                        .onGloballyPositioned { coverFlight.coords = it }
                                ) {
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
                                        val animatedTrack = indexById[animatedTrackId]?.let(tracks::getOrNull)?.takeIf { it.id == animatedTrackId }
                                            ?: tracks.firstOrNull { it.id == animatedTrackId } ?: current!!
                                        Cover(
                                            animatedTrack, coverSize,
                                            Modifier.shadow(26.dp, RoundedCornerShape(28.dp), ambientColor = GlassShadow, spotColor = GlassShadow)
                                                .sharedElement(
                                                    state = rememberSharedContentState(key = "album_art_${animatedTrackId}"),
                                                    animatedVisibilityScope = fullPlayerVisibilityScope,
                                                    boundsTransform = { _, _ -> tween(480, easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f)) },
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
                                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.sharedBounds(
                                                rememberSharedContentState("np_title_$trackId"), fullPlayerVisibilityScope))
                                        Text(displayTrack.artist, color = Muted, fontSize = 14.sp,
                                            modifier = Modifier.sharedBounds(
                                                rememberSharedContentState("np_artist_$trackId"), fullPlayerVisibilityScope))
                                    }
                                }
                            }
                            bpmById[current!!.id]?.let { Text("$it BPM", color = DeckB, modifier = Modifier.padding(top = 7.dp), fontSize = 12.sp) }
                            val previewIndex = lyricIndexState.value
                            Column(
                                Modifier.fillMaxWidth().padding(top = 10.dp)
                                    .height(58.dp)
                                    .clickable(
                                        interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                        indication = null,
                                    ) {
                                        hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        showLyrics = true
                                    }
                                    .padding(vertical = 8.dp, horizontal = 4.dp)
                                    .onGloballyPositioned { LyricsHeroAnchor.origin = it.positionInRoot() }
                                    .graphicsLayer { alpha = if (LyricsHeroAnchor.flying) 0f else 1f },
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
                                    val line = lyricsDisplayResult.lines.getOrNull(index)
                                    Column(Modifier.fillMaxWidth()) {
                                        val wordSynced = lyricsDisplayResult.synced && line?.wordTimings?.any { it.text.isNotBlank() } == true
                                        if (line != null && wordSynced) {
                                            WordSyncedPreview(
                                                line = line,
                                                nextLineStartMs = lyricsDisplayResult.lines.getOrNull(index + 1)?.timeMs?.takeIf { it >= 0L },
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
                            NowPlayingSeekBar(
                                positionMs = positionMs,
                                durationMs = currentDurationMs,
                                trackId = current!!.id,
                                onSeek = onSeek,
                                isMixing = isMixing,
                                glowColor = Color.White,
                                centerContent = {
                                    AudioFormatBadge(
                                        text = audioInfo, isMixing = isMixing, trackKey = current!!.id,
                                        glowColor = Color.White,
                                    )
                                },
                            )
                            Spacer(Modifier.height(4.dp))
                            NetEaseTransportRow(
                                isPlaying = isPlaying,
                                playbackMode = playbackMode,
                                onPrevious = ::skipPreviousWithFeedback,
                                onNext = ::skipNextWithFeedback,
                                onTogglePlayback = onTogglePlayback,
                                onPlaybackModeChange = onPlaybackModeChange,
                                onOpenQueue = { openQueue() },
                            )
                            Spacer(Modifier.height(10.dp))
                            DockGlassPanel(glassHaze) {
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
                            }
                        }
                    }
                    val drawerTrack = currentState.value
                    if (drawerVisible && drawerTrack != null) {
                        // 竖屏在抽屉外压暗一层，点一下或左滑收起
                        if (!isLandscape) Box(
                            Modifier.fillMaxSize()
                                .drawBehind { drawRect(Color.Black, alpha = .4f * drawerProgress.value) }
                                .pointerInput(Unit) { detectTapGestures { settleDrawer(false) } }
                                .pointerInput(drawerWidthPx) {
                                    detectHorizontalDragGestures(
                                        onDragEnd = { settleDrawer(drawerProgress.value > .7f) },
                                        onDragCancel = { settleDrawer(true) },
                                    ) { change, amount -> change.consume(); dragDrawer(amount) }
                                },
                        )
                        PlayerDrawer(
                            track = drawerTrack,
                            tracks = tracks,
                            keepScreenOn = keepScreenOn,
                            onToggleKeepScreenOn = toggleKeepScreenOn,
                            onDevices = { showOutputDeviceMenu = true },
                            onDrag = ::dragDrawer,
                            onDragEnd = { settleDrawer(drawerProgress.value > .7f) },
                            onClose = { settleDrawer(false) },
                            backEnabled = !showOutputDeviceMenu && !showQueue && showNowPlaying,
                            modifier = Modifier.align(Alignment.TopStart).width(drawerWidth).fillMaxHeight()
                                .graphicsLayer { translationX = -size.width * (1f - drawerProgress.value) },
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = showLyrics && current != null,
                // 页面本身只淡入淡出，位移交给歌词行
                enter = androidx.compose.animation.fadeIn(tween(240)),
                exit = androidx.compose.animation.fadeOut(tween(240, delayMillis = 220)),
            ) {
                // 通过 State 读取最新曲目（此处位于子组合，直接捕获 current 可能停留在上一首）
                val lyricsTrack = currentState.value
                val lyricsScope = this
                val flight = transition.animateFloat(
                    transitionSpec = { tween(460, easing = androidx.compose.animation.core.LinearEasing) },
                    label = "lyrics-flight",
                ) { if (it == androidx.compose.animation.EnterExitState.Visible) 1f else 0f }
                val landed by remember(flight) { derivedStateOf { flight.value >= 1f } }
                androidx.compose.runtime.DisposableEffect(flight) {
                    LyricsHeroAnchor.flight = flight
                    onDispose { LyricsHeroAnchor.clear() }
                }
                val move = androidx.compose.animation.BoundsTransform { _, _ ->
                    tween(480, easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f))
                }
                androidx.compose.runtime.CompositionLocalProvider(LocalLyricsFlight provides flight) {
                LyricsScreen(
                    title = lyricsTrack?.title.orEmpty(),
                    artist = lyricsTrack?.artist.orEmpty(),
                    coverTrack = lyricsTrack,
                    coverModifier = Modifier.sharedElement(
                        rememberSharedContentState("album_art_${lyricsTrack?.id}"), lyricsScope, boundsTransform = move),
                    titleModifier = Modifier.sharedBounds(
                        rememberSharedContentState("np_title_${lyricsTrack?.id}"), lyricsScope, boundsTransform = move),
                    artistModifier = Modifier.sharedBounds(
                        rememberSharedContentState("np_artist_${lyricsTrack?.id}"), lyricsScope, boundsTransform = move),
                    result = lyricsDisplayResult,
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
                    flowMotion = playerFlowMotion && landed,
                    onToggleTranslation = {
                        val nextMode = if (miniSubtitleMode == "translation" || miniSubtitleMode == "bilingual") "lyrics" else "bilingual"
                        settingsUiState.updateMiniSubtitleMode(nextMode)
                    },
                    onBack = { showLyrics = false },
                    onReload = { lyricsForceRefresh = true; lyricsReload++ },
                    onBlocked = { lyricsReload++ },
                    onSeek = onSeek,
                    onTogglePlayback = onTogglePlayback,
                )
                }
            }

            LyricsHeroOverlay()

            // 横屏播放页：右上角单色应用图标（唯一的角落按钮），点开是歌词和设备工具
            if (isLandscape && showNowPlaying && !showLyrics && currentState.value != null && !showQueue) {
                Box(Modifier.fillMaxSize().topBarsPadding()) {
                    LandscapePlayerTools(
                        hazeState = playerHazeState,
                        activity = landscapeInteractionToken,
                        translationOn = miniSubtitleMode == "translation" || miniSubtitleMode == "bilingual",
                        onDevices = { showOutputDeviceMenu = true },
                        onToggleTranslation = {
                            val on = miniSubtitleMode == "translation" || miniSubtitleMode == "bilingual"
                            settingsUiState.updateMiniSubtitleMode(if (on) "lyrics" else "bilingual")
                        },
                        onTranslationMenu = { landscapeLayerMenu = true },
                        onReload = { lyricsForceRefresh = true; lyricsReload++ },
                        onBack = { showNowPlaying = false },
                        modifier = Modifier.align(Alignment.TopEnd).padding(20.dp),
                    )
                }
            }

            LyricsRomanPref.load(context)
            LyricsLayerMenu(
                expanded = landscapeLayerMenu && isLandscape && showNowPlaying && !showLyrics,
                hazeState = playerHazeState,
                hasTranslation = lyricsDisplayResult.hasTranslation,
                translationOn = miniSubtitleMode == "translation" || miniSubtitleMode == "bilingual",
                onToggleTranslation = {
                    val on = miniSubtitleMode == "translation" || miniSubtitleMode == "bilingual"
                    settingsUiState.updateMiniSubtitleMode(if (on) "lyrics" else "bilingual")
                },
                hasRoman = lyricsDisplayResult.hasRoman,
                romanOn = LyricsRomanPref.on,
                onToggleRoman = { LyricsRomanPref.set(context, !LyricsRomanPref.on) },
                onDismiss = { landscapeLayerMenu = false },
                modifier = Modifier.fillMaxSize(),
            )

            // 播放设备 + 分享：页面内的液态玻璃面板（和底部“下一首”卡片同一材质），盖在播放页之上
            OutputShareMenu(
                expanded = showOutputDeviceMenu,
                track = currentState.value,
                selectedDeviceId = selectedOutputDeviceId,
                switching = switchingOutputDevice,
                onDismiss = { showOutputDeviceMenu = false },
                onSelectDevice = { deviceId ->
                    if (!switchingOutputDevice) {
                        switchingOutputDevice = true
                        uiScope.launch {
                            val changed = try {
                                withContext(Dispatchers.IO) { com.sonicmix.PlaybackController.peek()?.setOutputDeviceId(deviceId) == true }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                false
                            }
                            switchingOutputDevice = false
                            if (changed) selectedOutputDeviceId = deviceId
                            else android.widget.Toast.makeText(
                                context,
                                if (deviceId == -1) "切换播放设备失败，已尝试恢复原设备" else "该设备不可用，已尝试恢复原设备",
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                            showOutputDeviceMenu = false
                        }
                    }
                },
                onShare = {
                    currentState.value?.let { shareTrackFile(context, it) }
                    showOutputDeviceMenu = false
                },
                modifier = Modifier.fillMaxSize(),
                hazeState = playerHazeState,
            )
            if (queueVisible) {
                Box(
                    Modifier.fillMaxSize()
                        .graphicsLayer { alpha = queueProgress.value.coerceIn(0f, 1f) }
                        .ambientBackground(animatedPrimary, animatedSecondary, animatedTertiary, animate = playerFlowMotion, extras = animatedExtras, idle = current == null)
                        .topBarsPadding().navigationBarsPadding()
                ) {
                    PlayQueueScreen(
                        tracks = tracksState.value,
                        displayOrder = displayOrderState.value,
                        currentIndex = currentIndexState.value,
                        playbackMode = playbackModeState.value,
                        onPlayAt = onPlayQueueItem,
                        onMove = onMoveQueueItem,
                        onClear = onClearQueue,
                        onPlaybackModeChange = onPlaybackModeChange,
                        onClose = { closeQueue() },
                        reveal = { queueProgress.value },
                        // 飞行结束（或根本没有大封面可飞）时，才显示队列里的真封面
                        coverVisible = { queueProgress.value >= 1f || coverFlight.sourceBounds == null },
                        onCoverBounds = { coverFlight.targetBounds = it },
                    )
                }
            }
            // 飞行中的封面叠在最上层
            QueueCoverFlight(
                track = currentState.value,
                progress = { queueProgress.value },
                flight = coverFlight,
            )

            SettingsScreen(
                settingsUiState = settingsUiState,
                hazeState = settingsHazeState,
                showSettings = showSettings,
                settingsPage = settingsPage,
                onSettingsPageChange = { settingsPage = it },
                onClose = { showSettings = false },
                onOpenDeveloper = { showDeveloper = true },
                tracks = tracks,
                currentSong = current,
                animatedPrimary = animatedPrimary,
                animatedSecondary = animatedSecondary,
                animatedTertiary = animatedTertiary,
                animatedExtras = animatedExtras,
                lastScanAt = lastScanAt,
                lastScanDuration = lastScanDuration,
                lastScanCount = lastScanCount,
                scanFolders = scanFolders,
                onScanFoldersChange = { folders ->
                    scanFolders = folders
                    libraryScanPreferences.edit().putStringSet("scan_folders", folders).apply()
                },
                includeShortAudio = includeShortAudio,
                onIncludeShortAudioChange = { enabled ->
                    includeShortAudio = enabled
                    libraryScanPreferences.edit().putBoolean("include_short_audio", enabled).apply()
                },
                onPickFolder = { folderPicker.launch(null) },
                archiveDestinationSelected = !archiveDestinationTreeUri.isNullOrBlank(),
                archiveDestinationPath = archiveDestinationPath,
                status = status,
                onPickArchiveDestination = { archiveDestinationPicker.launch(null) },
                onStartArchive = {
                    archiveDestinationTreeUri?.let { destination ->
                        onArchiveMusic(destination)
                    }
                },
                bpmAnalysisRunning = bpmAnalysisRunning,
                bpmAnalysisDone = bpmAnalysisDone,
                bpmAnalysisTotal = bpmAnalysisTotal,
                bpmAnalysisFound = bpmAnalysisFound,
                onRefresh = onRefresh,
                onAnalyzeBpm = onAnalyzeBpm,
                allFilesAccess = allFilesAccess,
                loudnessDone = loudnessDone,
                loudnessTotal = loudnessTotal,
                onSetOutputConfig = { rate, format, exclusive ->
                    com.sonicmix.PlaybackController.peek()?.setOutputConfig(rate, format, exclusive)
                },
                outputEngineStatus = {
                    com.sonicmix.PlaybackController.peek()?.outputEngineStatus() ?: "尚未启动播放器"
                },
            )

            AnimatedVisibility(
                visible = showDeveloper,
                enter = androidx.compose.animation.fadeIn(tween(220)) + androidx.compose.animation.slideInHorizontally(tween(300)) { it / 6 },
                exit = androidx.compose.animation.fadeOut(tween(160)) + androidx.compose.animation.slideOutHorizontally(tween(220)) { it / 6 },
            ) {
                DeveloperScreen(
                    onBack = { showDeveloper = false },
                    modifier = Modifier.background(if (LocalSonicPalette.current.dark) Color.Black else Color(0xFFF2F2F7)),
                )
            }
        }
        }
    }
}

