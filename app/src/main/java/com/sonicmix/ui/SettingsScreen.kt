package com.sonicmix.ui

import androidx.compose.ui.graphics.drawscope.scale
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.library.Track
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import com.sonicmix.library.MusicArchiver
import com.sonicmix.library.LyricsRepository
import com.sonicmix.library.LyricsSourceMode
import com.sonicmix.playback.DecoderCatalog
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun SharedTransitionScope.SettingsScreen(
    settingsUiState: SettingsUiState,
    hazeState: HazeState,
    showSettings: Boolean,
    settingsPage: String?,
    onSettingsPageChange: (String?) -> Unit,
    onClose: () -> Unit,
    onOpenDeveloper: () -> Unit,
    tracks: List<Track>,
    currentSong: Track?,
    animatedPrimary: State<Color>,
    animatedSecondary: State<Color>,
    animatedTertiary: State<Color>,
    animatedExtras: State<List<Color>>,
    lastScanAt: Long,
    lastScanDuration: Long,
    lastScanCount: Int,
    scanFolders: Set<String>,
    onScanFoldersChange: (Set<String>) -> Unit,
    includeShortAudio: Boolean,
    onIncludeShortAudioChange: (Boolean) -> Unit,
    onPickFolder: () -> Unit,
    archiveDestinationSelected: Boolean,
    archiveDestinationPath: String,
    status: String,
    onPickArchiveDestination: () -> Unit,
    onStartArchive: () -> Unit,
    bpmAnalysisRunning: Boolean,
    bpmAnalysisDone: Int,
    bpmAnalysisTotal: Int,
    bpmAnalysisFound: Int,
    onRefresh: () -> Unit,
    onAnalyzeBpm: () -> Unit,
    allFilesAccess: Boolean,
    loudnessDone: Int,
    loudnessTotal: Int,
    onSetOutputConfig: (Int, Int, Boolean) -> Unit,
    outputEngineStatus: () -> String,
) {
    val context = LocalContext.current
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var showArchiveConfirm by remember { mutableStateOf(false) }
    var showUndoConfirm by remember { mutableStateOf(false) }
    var archivePreview by remember { mutableStateOf<MusicArchiver.Result?>(null) }
    var archiveBusy by remember { mutableStateOf<String?>(null) }
    var archiveMessage by remember { mutableStateOf<String?>(null) }
    val archiveScope = rememberCoroutineScope()
    var excludeSystemRecordings by remember(context) {
        mutableStateOf(
            context.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE)
                .getBoolean("archive_exclude_system_recordings", true)
        )
    }
    var archiveCategoryMode by remember(context) {
        mutableStateOf(
            context.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE)
                .getString("archive_category_mode", "genre") ?: "genre"
        )
    }
    val current = currentSong
    val flowMode = settingsUiState.flowMode
    val flowMotion = flowMode.animatesOnHome
    val audioPreferences = remember(context) {
        context.getSharedPreferences("sonicmix_audio_preferences", Context.MODE_PRIVATE)
    }
    var decoderMode by remember(context) { mutableStateOf(DecoderCatalog.readMode(context)) }
    val availableAudioDecoders = remember { DecoderCatalog.listAudioDecoders() }
    var showDecoderList by rememberSaveable { mutableStateOf(false) }

            AnimatedVisibility(
                visible = showSettings,
                enter = androidx.compose.animation.fadeIn(tween(240)),
                exit = androidx.compose.animation.fadeOut(tween(180)),
            ) {
                val settingsVisibilityScope = this
                Box(
                    Modifier.fillMaxSize().sharedBounds(
                        sharedContentState = rememberSharedContentState(key = "settings_container"),
                        animatedVisibilityScope = settingsVisibilityScope,
                        boundsTransform = { _, _ -> tween(520, easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f)) },
                        enter = androidx.compose.animation.fadeIn(tween(180)),
                        exit = androidx.compose.animation.fadeOut(tween(180)),
                    )
                ) {
                  // 有歌曲时与主界面同步封面流光；无歌曲时统一回到主题默认白/黑底。
                  val settingsBackground = if (current == null) {
                      Modifier.background(
                          if (LocalSonicPalette.current.dark) Color.Black else Color(0xFFF2F2F7)
                      )
                  } else {
                      Modifier.ambientBackground(
                          tintA = animatedPrimary,
                          tintB = animatedSecondary,
                          tintC = animatedTertiary,
                          extras = animatedExtras,
                          animate = flowMotion,
                          strength = 1.3f,
                          idle = false,
                          plain = !flowMotion,
                      )
                  }
                  Box(
                      Modifier.fillMaxSize()
                          .hazeSource(hazeState)
                          .then(settingsBackground)
                  )
                  CompositionLocalProvider(LocalLiquidGlass provides null, LocalFlatCards provides true) {
                    // 横屏：分类固定在左侧，右侧直接显示详情（默认曲库管理）
                    val shownPage = settingsPage ?: if (isLandscape) "library" else null
                    val detailScroll = if (isLandscape) key(shownPage) { rememberScrollState() } else rememberScrollState()
                    Row(Modifier.fillMaxSize()) {
                    if (isLandscape) {
                        Column(
                            Modifier.width(208.dp).fillMaxHeight()
                                .verticalScroll(rememberScrollState())
                                .topBarsPadding().navigationBarsPadding()
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                FlatCircleButton(Icons.Rounded.Close, "关闭设置", onClick = onClose, size = 36.dp)
                                Text("设置", color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(start = 10.dp))
                            }
                            Spacer(Modifier.height(8.dp))
                            listOf(
                                Triple("library", "曲库管理", Color(0xFFF59E0B)),
                                Triple("appearance", "外观与个性化", Color(0xFFEC4899)),
                                Triple("lyrics", "歌词与字幕", Color(0xFF8B5CF6)),
                                Triple("audio", "播放与音频", Color(0xFF3B82F6)),
                                Triple("decoder", "解码与性能", Color(0xFF10B981)),
                                Triple("diagnostics", "开发者与诊断", Color(0xFFEF4444)),
                                Triple("about", "关于", Color(0xFF06B6D4)),
                            ).forEach { (key, title, accent) ->
                                val selected = shownPage == key || (key == "about" && shownPage == "licenses")
                                Row(
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                        .background(if (selected) TextMain.copy(alpha = .10f) else Color.Transparent)
                                        .clickable { onSettingsPageChange(key) }
                                        .padding(horizontal = 10.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    SettingsCategoryIcon(key, accent, 20.dp)
                                    Text(title, color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                                        modifier = Modifier.padding(start = 10.dp))
                                }
                            }
                        }
                    }
                    Column(
                        (if (isLandscape) {
                            Modifier.weight(1f).fillMaxHeight()
                        } else if (LocalConfiguration.current.screenWidthDp >= 600) {
                            Modifier.weight(1f).fillMaxHeight()
                        } else {
                            Modifier.weight(1f).fillMaxHeight()
                        }).statusBarFade()
                            .verticalScroll(detailScroll)
                            .topBarsPadding().navigationBarsPadding()
                            .padding(horizontal = 20.dp)
                    ) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (!isLandscape || shownPage == "licenses") {
                            FlatCircleButton(
                                icon = if (settingsPage == null) Icons.Rounded.Close else Icons.Rounded.ArrowBack,
                                contentDescription = if (settingsPage == null) "关闭设置" else "返回设置",
                                onClick = {
                                    when (settingsPage) {
                                        null -> onClose()
                                        "licenses" -> onSettingsPageChange("about")
                                        else -> onSettingsPageChange(null)
                                    }
                                },
                                size = 40.dp,
                            )
                            Spacer(Modifier.width(14.dp))
                            }
                            Column(Modifier.weight(1f)) {
                                Text(
                                    when (shownPage) {
                                        "library" -> "曲库管理"
                                        "appearance" -> "外观与个性化"
                                        "lyrics" -> "歌词与字幕"
                                        "audio" -> "播放与音频"
                                        "decoder" -> "解码与性能"
                                        "diagnostics" -> "开发者与诊断"
                                        "about" -> "关于 SonicMix"
                                        "licenses" -> "开源许可"
                                        else -> "设置"
                                    },
                                    color = TextMain, fontSize = 22.sp, fontWeight = FontWeight.Bold
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        if (shownPage == null) {
                            val categories = listOf(
                                "library" to Triple("曲库管理", "扫描音乐、文件访问权限", "library"),
                                "appearance" to Triple("外观与个性化", "主题、流光背景、沉浸式状态栏", "appearance"),
                                "lyrics" to Triple("歌词与字幕", "歌词显示、在线歌词来源", "lyrics"),
                                "audio" to Triple("播放与音频", "自动音量、输出设备与格式", "audio"),
                                "decoder" to Triple("解码与性能", "解码器模式与设备能力", "decoder"),
                                "diagnostics" to Triple("开发者与诊断", "调试工具、运行日志", "diagnostics"),
                                "about" to Triple("关于", "版本信息、项目与开源许可", "about")
                            )
                            // 一体化分组：浅色=整块液态玻璃；深色=纯色炭灰大圆角卡片，行与行之间不画分割线
                            SurfacePanel(Modifier.fillMaxWidth()) {
                                categories.chunked(if (isLandscape) 2 else 1).forEachIndexed { rowIndex, categoryRow ->
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(if (isLandscape) 10.dp else 0.dp),
                                    ) {
                                        categoryRow.forEachIndexed { columnIndex, (key, details) ->
                                            val index = rowIndex * (if (isLandscape) 2 else 1) + columnIndex
                                            val (title, description, iconKey) = details
                                            val accent = when (key) {
                                                "library" -> Color(0xFFF59E0B)
                                                "appearance" -> Color(0xFFEC4899)
                                                "lyrics" -> Color(0xFF8B5CF6)
                                                "audio" -> Color(0xFF3B82F6)
                                                "decoder" -> Color(0xFF10B981)
                                                "diagnostics" -> Color(0xFFEF4444)
                                                else -> Color(0xFF06B6D4)
                                            }
                                            Column(Modifier.weight(1f)) {
                                                Row(
                                                    Modifier.fillMaxWidth()
                                                        .clip(RoundedCornerShape(16.dp))
                                                        .clickable { onSettingsPageChange(key) }
                                                        .padding(horizontal = 14.dp, vertical = if (isLandscape) 12.dp else 14.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    SettingsCategoryIcon(iconKey, accent, 24.dp)
                                                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                                        Text(title, color = TextMain, fontWeight = FontWeight.Medium, fontSize = 15.sp)
                                                        Text(description, color = Muted, fontSize = 11.sp, maxLines = 2)
                                                    }
                                                    Icon(Icons.Rounded.ChevronRight, null, tint = Muted.copy(alpha = .7f))
                                                }
                                                if (!isLandscape && index < categories.lastIndex) {
                                                    HorizontalDivider(
                                                        color = Hairline.copy(alpha = .5f),
                                                        thickness = .5.dp,
                                                        modifier = Modifier.padding(start = 54.dp),
                                                    )
                                                }
                                            }
                                        }
                                        if (isLandscape && categoryRow.size == 1) {
                                            Spacer(Modifier.weight(1f))
                                        }
                                    }
                                }
                            }
                        }
if (shownPage == "about") {
                        SettingsSectionLabel("关于", DeckA, "SonicMix 项目信息与法律声明")
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            SettingsTitle(SettingsIcons.Sliders, "SonicMix")
                            Text("本地音乐播放器 · Kotlin / Jetpack Compose / C++ 音频引擎", color = Muted, fontSize = 12.sp, lineHeight = 17.sp)
                            Text("项目自有代码采用 Apache License 2.0。第三方组件仍分别遵循各自的许可证与版权声明。", color = Muted, fontSize = 12.sp, lineHeight = 17.sp)
                            HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 10.dp))
                            Row(Modifier.fillMaxWidth().clickable { onSettingsPageChange("licenses") }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("开源许可", color = TextMain, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                    Text("查看第三方组件、许可证正文与版权声明", color = Muted, fontSize = 11.sp)
                                }
                                Icon(Icons.Rounded.ChevronRight, null, tint = Muted)
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                    }
                    if (shownPage == "licenses") {
                        val licenseDocs = remember(context) {
                            listOf(
                                "Apache License 2.0" to "third_party_licenses/Apache-2.0.txt",
                                "Mozilla Public License 2.0" to "third_party_licenses/MPL-2.0.txt",
                                "LLVM Exceptions" to "third_party_licenses/LLVM-exception.txt",
                                "SonicMix 第三方组件声明" to "THIRD_PARTY_NOTICES.md",
                            ).map { (title, assetPath) ->
                                title to runCatching {
                                    context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
                                }.getOrElse { "暂时无法读取该声明文件：$assetPath" }
                            }
                        }
                        var expandedLicenses by rememberSaveable { mutableStateOf(emptySet<String>()) }
                        Text("许可证正文默认收起，点击条目查看；各组件版权归其原作者及贡献者所有。", color = Muted, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp))
                        licenseDocs.forEach { (title, body) ->
                            val expanded = title in expandedLicenses
                            Spacer(Modifier.height(8.dp))
                            SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 14.dp) {
                                Row(
                                    Modifier.fillMaxWidth().clickable {
                                        expandedLicenses = if (expanded) expandedLicenses - title else expandedLicenses + title
                                    },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(title, color = TextMain, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                        Text(if (expanded) "点击收起正文" else "点击展开正文", color = Muted, fontSize = 11.sp)
                                    }
                                    Icon(
                                        if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                        contentDescription = if (expanded) "收起" else "展开",
                                        tint = Muted
                                    )
                                }
                                AnimatedVisibility(visible = expanded) {
                                    Column {
                                        Spacer(Modifier.height(10.dp))
                                        HorizontalDivider(color = Hairline)
                                        Spacer(Modifier.height(8.dp))
                                        androidx.compose.foundation.text.selection.SelectionContainer {
                                            Text(body, color = Muted, fontSize = 10.sp, lineHeight = 14.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                    }
                    if (shownPage == "library") {
                        SettingsSectionLabel("曲库扫描", DeckA, "管理扫描范围、扫描条件与最近一次结果")
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                                    SettingsTitle(SettingsIcons.Scan, "曲库扫描结果")
                                    Text("当前曲库 ${tracks.size} 首 · 上次扫描 ${lastScanCount} 首", color = Muted, fontSize = 11.sp)
                                    Text(
                                        "新增 ${context.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE).getInt("last_scan_added", 0)} · 移除 ${context.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE).getInt("last_scan_removed", 0)}",
                                        color = Muted,
                                        fontSize = 11.sp
                                    )
                                    Text(
                                        if (lastScanAt > 0L) "时间：${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(lastScanAt))} · 耗时：${lastScanDuration / 1000.0}s"
                                        else "尚无扫描记录",
                                        color = Muted,
                                        fontSize = 12.sp
                                    )
                                }
                                TextButton(onClick = onRefresh) { Text("立即扫描") }
                            }
                            HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 12.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    SettingsTitle(SettingsIcons.Folder, "扫描文件夹")
                                    Text(
                                        if (scanFolders.isEmpty()) "未限制目录 · 扫描所有音乐文件夹"
                                        else "仅扫描以下文件夹及其子目录",
                                        color = Muted,
                                        fontSize = 11.sp
                                    )
                                }
                                TextButton(onClick = { onPickFolder() }) {
                                    Icon(SettingsIcons.FolderAdd, null, modifier = Modifier.size(16.dp))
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
                                        Icon(SettingsIcons.Folder, null, tint = DeckB, modifier = Modifier.size(18.dp))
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
                                                onScanFoldersChange(scanFolders - folder)
                                            },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(Icons.Rounded.Close, "移除文件夹", tint = Muted, modifier = Modifier.size(16.dp))
                                        }
                                    }
                                }
                                TextButton(
                                    onClick = {
                                        onScanFoldersChange(emptySet())
                                    }
                                ) { Text("清除目录限制（扫描全部）") }
                            }
                            HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 12.dp))
                            SettingsSwitchRow(
                                icon = SettingsIcons.Short,
                                title = "包含短音频",
                                description = "关闭时过滤少于 45 秒的音频；开启后也会扫描短曲和片段",
                                checked = includeShortAudio,
                                onCheckedChange = {
                                    onIncludeShortAudioChange(it)
                                }
                            )
                            Text(
                                "扫描范围或条件变更后，点击“立即扫描”使新设置生效。启动时仍优先读取上次扫描缓存。",
                                color = Muted,
                                fontSize = 12.sp,
                                lineHeight = 14.sp
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            SettingsTitle(SettingsIcons.Archive, "歌曲归档整理")
                            Text(
                                "将分散目录中的歌曲直接移动到统一目录，不额外复制整首音乐文件；识别到的系统录音会自动排除。",
                                color = Muted,
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )
                            Spacer(Modifier.height(10.dp))
                            SettingsSwitchRow(
                                icon = SettingsIcons.Recording,
                                title = "排除系统录音",
                                description = "自动跳过录音机、通话录音等常见录音目录和录音文件，默认开启",
                                checked = excludeSystemRecordings,
                                onCheckedChange = { enabled ->
                                    excludeSystemRecordings = enabled
                                    context.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE)
                                        .edit().putBoolean("archive_exclude_system_recordings", enabled).apply()
                                }
                            )
                            Spacer(Modifier.height(12.dp))
                            val categoryOptions = listOf(
                                "none" to ("不分类" to "不按类别建子文件夹；有歌词的歌曲仍会单独建一个文件夹"),
                                "genre" to ("按流派" to "分为流行、说唱、摇滚、电子、民谣、古典与爵士、ACG与影视；其余放入其他"),
                                "album" to ("按专辑" to "按专辑名称归档；没有专辑信息放入未分类专辑"),
                                "language" to ("按语言" to "优先按歌词判断；没有歌词时参考语言标签和歌名；无法判断放入未知语言")
                            )
                            val selectedCategory = categoryOptions.firstOrNull { it.first == archiveCategoryMode }?.second
                                ?: categoryOptions[1].second
                            SettingsDropdownRow(
                                title = "子目录分类",
                                selectedLabel = selectedCategory.first,
                                options = categoryOptions.map { it.first to it.second.first },
                                onSelected = { value ->
                                    archiveCategoryMode = value
                                    context.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE)
                                        .edit().putString("archive_category_mode", value).apply()
                                }
                            )
                            Text(selectedCategory.second, color = Muted, fontSize = 11.sp, lineHeight = 14.sp)
                            Spacer(Modifier.height(8.dp))
                            Spacer(Modifier.height(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        if (archiveDestinationSelected) archiveDestinationPath
                                        else "尚未选择归档位置",
                                        color = Muted,
                                        fontSize = 11.sp
                                    )
                                }
                                TextButton(onClick = onPickArchiveDestination) {
                                    Text(if (archiveDestinationSelected) "更改位置" else "选择位置")
                                }
                            }
                            if (status.startsWith("正在分类歌曲 · ")) {
                                val progressParts = status.substringAfter("·").trim().split("/")
                                val completed = progressParts.getOrNull(0)?.toIntOrNull() ?: 0
                                val total = progressParts.getOrNull(1)?.toIntOrNull() ?: 0
                                val progress = if (total > 0) (completed.toFloat() / total).coerceIn(0f, 1f) else 0f
                                Spacer(Modifier.height(8.dp))
                                Text("正在分类：$completed / $total 首（${(progress * 100).toInt()}%）",
                                    color = DeckB, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                Box(Modifier.fillMaxWidth().height(5.dp).clip(CircleShape).background(Hairline)) {
                                    Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(DeckA))
                                }
                            }
                            Button(
                                onClick = {
                                    if (allFilesAccess) {
                                        archiveBusy = "正在生成预览…"
                                        archiveMessage = null
                                        archiveScope.launch {
                                            runCatching {
                                                withContext(Dispatchers.IO) {
                                                    val treeUri = context.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE)
                                                        .getString("archive_destination_tree_uri", null)
                                                    MusicArchiver.archive(
                                                        context, tracks.toList(), Uri.parse(treeUri),
                                                        excludeSystemRecordings = excludeSystemRecordings,
                                                        categoryMode = archiveCategoryMode,
                                                        dryRun = true,
                                                        onProgress = { done, total ->
                                                            archiveBusy = "正在生成预览… $done/$total"
                                                        },
                                                    )
                                                }
                                            }.onSuccess {
                                                archivePreview = it
                                                showArchiveConfirm = true
                                            }.onFailure { archiveMessage = "预览失败：${it.message}" }
                                            archiveBusy = null
                                        }
                                    }
                                    else runCatching {
                                        context.startActivity(
                                            android.content.Intent(
                                                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                                Uri.parse("package:${context.packageName}")
                                            )
                                        )
                                    }.onFailure {
                                        runCatching {
                                            context.startActivity(
                                                android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                            )
                                        }
                                    }
                                },
                                enabled = tracks.isNotEmpty() && archiveDestinationSelected && archiveBusy == null &&
                                    !status.startsWith("正在分类歌曲"),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(archiveBusy ?: if (allFilesAccess) "预览归档 · ${tracks.size} 首" else "先授予「所有文件访问权限」")
                            }
                            Text(
                                "系统录音目录及明显带有录音标记的文件会自动排除；有同名歌词文件的歌曲会和歌词一起放进单独的文件夹，重名时自动加序号；仅支持同一存储卷内移动，跨卷或权限不足的文件会跳过，不覆盖文件，也不会删除未成功移动的原文件。",
                                color = Muted,
                                fontSize = 10.sp,
                                lineHeight = 14.sp
                            )
                        }
                        val undoCount = remember(status, archiveMessage, archiveBusy) { MusicArchiver.undoableCount(context) }
                        if (undoCount > 0 && allFilesAccess) {
                            TextButton(
                                onClick = { showUndoConfirm = true },
                                enabled = archiveBusy == null && !status.startsWith("正在分类歌曲"),
                            ) {
                                Icon(Icons.Rounded.Undo, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("撤销上次归档（$undoCount 个文件）")
                            }
                        }
                        archiveMessage?.let { Text(it, color = Muted, fontSize = 12.sp) }
                        val preview = archivePreview
                        if (showArchiveConfirm && preview != null) {
                            AlertDialog(
                                onDismissRequest = { showArchiveConfirm = false },
                                title = { Text("将移动 ${preview.planned.size} 首") },
                                text = {
                                    Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                                        Text(
                                            "跳过 ${preview.skipped} 首 · 原本已归位 ${preview.alreadyInPlace} 首。重名文件会自动加序号。",
                                            fontSize = 13.sp,
                                        )
                                        preview.planned.take(200).forEach { Text(it, fontSize = 12.sp) }
                                        if (preview.planned.size > 200) Text("另有 ${preview.planned.size - 200} 首未列出", fontSize = 12.sp)
                                        preview.errors.forEach { Text("跳过：$it", color = Muted, fontSize = 12.sp) }
                                    }
                                },
                                confirmButton = {
                                    TextButton(
                                        onClick = {
                                            showArchiveConfirm = false
                                            onStartArchive()
                                        },
                                        enabled = preview.planned.isNotEmpty(),
                                    ) { Text("确认移动") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { showArchiveConfirm = false }) { Text("取消") }
                                }
                            )
                        }
                        if (showUndoConfirm) {
                            AlertDialog(
                                onDismissRequest = { showUndoConfirm = false },
                                title = { Text("撤销上次归档？") },
                                text = { Text("将把上次移动的 $undoCount 个文件（含歌词）移回原位置，不覆盖已有文件。") },
                                confirmButton = {
                                    TextButton(onClick = {
                                        showUndoConfirm = false
                                        archiveBusy = "正在撤销…"
                                        archiveScope.launch {
                                            val (restored, failed) = withContext(Dispatchers.IO) { MusicArchiver.undo(context) }
                                            archiveMessage = "已移回 $restored 个文件" +
                                                if (failed > 0) "，$failed 个未能移回" else ""
                                            archiveBusy = null
                                            kotlinx.coroutines.delay(800L)
                                            onRefresh()
                                        }
                                    }) { Text("撤销归档") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { showUndoConfirm = false }) { Text("取消") }
                                }
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    SettingsTitle(SettingsIcons.Beat, "BPM / 节拍分析")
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
                                fontSize = 12.sp,
                                lineHeight = 14.sp
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        }
                        if (shownPage == "appearance") {
                        SettingsSectionLabel("主题", DeckA, "选择界面的明暗风格")
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 14.dp) {
                            ThemeModeSelector(settingsUiState.themeMode) { settingsUiState.updateThemeMode(it) }
                        }
                        Spacer(Modifier.height(24.dp))
                        
                        }
                        if (shownPage == "lyrics") {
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
                                selectedLabel = subtitleOptions.firstOrNull { it.first == settingsUiState.miniSubtitleMode }?.second ?: "显示歌手",
                                options = subtitleOptions,
                                onSelected = { mode ->
                                    settingsUiState.updateMiniSubtitleMode(mode)
                                    
                                }
                            )
                            HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 12.dp))
                            SettingsSwitchRow(
                                icon = SettingsIcons.Sliders,
                                title = "繁体转简体歌词",
                                description = "统一转换歌词原文、译文和逐字歌词；不修改歌词文件与缓存",
                                checked = settingsUiState.traditionalToSimplified,
                                onCheckedChange = settingsUiState::updateTraditionalToSimplified,
                            )
                            HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 12.dp))
                            SettingsSwitchRow(
                                icon = SettingsIcons.Cloud,
                                title = "网络歌词源",
                                description = "开启后在内嵌歌词、本地 LRC 和缓存均未命中时，从 AMLL TTML DB / 网易云 / LRCLIB 获取；关闭后不发起网络请求",
                                checked = settingsUiState.onlineLyricsEnabled,
                                onCheckedChange = {
                                    settingsUiState.updateOnlineLyricsEnabled(it)
                                    
                                }
                            )
                            if (settingsUiState.onlineLyricsEnabled) {
                                SettingsDropdownRow(
                                    title = "歌词来源",
                                    selectedLabel = settingsUiState.lyricsSourceMode.label,
                                    options = LyricsSourceMode.values().map { it to it.label },
                                    onSelected = { option ->
                                        if (settingsUiState.lyricsSourceMode != option) {
                                            settingsUiState.updateLyricsSourceMode(option)
                                            
                                            LyricsRepository.clearPreloaded()
                                        }
                                    }
                                )
                                Text(settingsUiState.lyricsSourceMode.hint, color = Muted, fontSize = 12.sp, lineHeight = 14.sp)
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
                                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                                        Text("读取同目录 .lrc / .ttml 歌词文件", color = TextMain, fontWeight = FontWeight.Medium, fontSize = 15.sp)
                                        Text(
                                            if (allFilesAccess) "已授权：会读取与歌曲同名的 LRC / TTML 文件"
                                            else "未授权：Android 11+ 默认读不到歌曲旁边的歌词文件。点这里开启「所有文件访问权限」",
                                            color = Muted, fontSize = 12.sp, lineHeight = 14.sp
                                        )
                                    }
                                    if (!allFilesAccess) Icon(Icons.Rounded.ChevronRight, null, tint = Muted)
                                }
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                        
                        }
                        if (shownPage == "appearance") {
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
                                    color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(10.dp).clip(CircleShape)
                                        .background(Color.Black.copy(alpha = .34f))
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                            Spacer(Modifier.height(12.dp))
                            SettingsChoiceCards(
                                options = listOf(
                                    ChoiceOption(FlowMode.PLAYER_ONLY, FlowMode.PLAYER_ONLY.label, "播放页与歌词页", SettingsIcons.PlayerOnly),
                                    ChoiceOption(FlowMode.ALWAYS, FlowMode.ALWAYS.label, "所有页面", SettingsIcons.Always),
                                    ChoiceOption(FlowMode.OFF, FlowMode.OFF.label, "灰白 / 黑色底", SettingsIcons.Off),
                                ),
                                selected = flowMode,
                                onSelect = {
                                    settingsUiState.updateFlowMode(it)
                                    
                                },
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        SettingsSectionLabel("开屏动画", DeckA, "下次启动应用时生效")
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 14.dp) {
                            val splashContext = androidx.compose.ui.platform.LocalContext.current
                            var splashStyle by androidx.compose.runtime.remember {
                                androidx.compose.runtime.mutableStateOf(SplashPrefs.style(splashContext))
                            }
                            SettingsChoiceCards(
                                options = listOf(
                                    ChoiceOption(SplashStyle.COVER, SplashStyle.COVER.label, SplashStyle.COVER.caption, SettingsIcons.Cover),
                                    ChoiceOption(SplashStyle.MIX, SplashStyle.MIX.label, SplashStyle.MIX.caption, SettingsIcons.Always),
                                ),
                                selected = splashStyle,
                                onSelect = { splashStyle = it; SplashPrefs.setStyle(splashContext, it) },
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        SettingsSectionLabel("播放页", DeckB)
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            SettingsSwitchRow(
                                icon = SettingsIcons.Cover,
                                title = "封面呼吸动画",
                                description = "播放时封面轻微缩放",
                                checked = settingsUiState.coverMotion,
                                onCheckedChange = { settingsUiState.updateCoverMotion(it) }
                            )
                            HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 12.dp))
                            SettingsSwitchRow(
                                icon = SettingsIcons.Motion,
                                title = "Apple Music 动态封面",
                                description = "匹配到官方动态视频时静音播放；未匹配则显示本地封面",
                                checked = settingsUiState.dynamicCoverEnabled,
                                onCheckedChange = {
                                    settingsUiState.updateDynamicCoverEnabled(it)
                                    
                                }
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        SettingsSectionLabel("沉浸", DeckA)
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            SettingsSwitchRow(
                                icon = SettingsIcons.Fullscreen,
                                title = "沉浸式状态栏",
                                description = "隐藏顶部状态栏；从屏幕顶端下滑可临时唤出",
                                checked = settingsUiState.immersiveStatusBar,
                                onCheckedChange = { settingsUiState.updateImmersiveStatusBar(it) }
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        
                        }
                        if (shownPage == "audio") {
                            SleepTimerPanel()
                            Spacer(Modifier.height(12.dp))
                            var chorusToChorus by remember(context) {
                                mutableStateOf(audioPreferences.getBoolean("chorus_to_chorus_enabled", false))
                            }
                            SettingsSectionLabel("AutoMix 智能过渡", DeckA)
                            SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                                SettingsSwitchRow(
                                    icon = SettingsIcons.Volume,
                                    title = "高潮接高潮",
                                    description = "下一首预加载时分析能量段落与同步歌词重复；旧歌结尾能量接近峰值时，让新歌副歌首拍对齐低频交接点。置信度不足或速度差超过 6% 时沿用原过渡。默认关闭。",
                                    checked = chorusToChorus,
                                    onCheckedChange = { enabled ->
                                        chorusToChorus = enabled
                                        audioPreferences.edit().putBoolean("chorus_to_chorus_enabled", enabled).apply()
                                    }
                                )
                                HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 12.dp))
                                var transitionFilterSweep by remember(context) {
                                    mutableStateOf(audioPreferences.getBoolean("transition_filter_sweep_enabled", false))
                                }
                                SettingsSwitchRow(
                                    icon = SettingsIcons.Sliders,
                                    title = "过渡滤波扫频",
                                    description = "控制过渡期间的额外动态滤波扫频。关闭时所有过渡（包括自建歌单过渡）的 dspProfile 固定为 0；不影响淡入淡出、低频交接和节拍逻辑。默认关闭。",
                                    checked = transitionFilterSweep,
                                    onCheckedChange = { enabled ->
                                        transitionFilterSweep = enabled
                                        audioPreferences.edit().putBoolean("transition_filter_sweep_enabled", enabled).apply()
                                    }
                                )
                            }
                            Spacer(Modifier.height(16.dp))
                        SettingsSectionLabel("音频输出", DeckB)
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    SettingsTitle(SettingsIcons.Volume, "自动音量平衡")
                                    Text("自动匹配各首歌的响度（目标 -14 LUFS），偏小的歌会自动提升，无需手动调节。首次需在后台分析，完成后永久缓存。", color = Muted, fontSize = 12.sp, lineHeight = 16.sp)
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
                            SettingsTitle(SettingsIcons.Engine, "播放引擎")
                            Text("新引擎为唯一播放引擎；输出异常时会在后台自动恢复，并按需回退到 Oboe 后端。", color = Muted, fontSize = 12.sp, lineHeight = 16.sp)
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
                        Spacer(Modifier.height(24.dp))
                        var outRate by remember { mutableIntStateOf(audioPreferences.getInt("out_rate", 0)) }
                        var outFormat by remember { mutableIntStateOf(audioPreferences.getInt("out_format", 0)) }
                        var outExclusive by remember { mutableStateOf(audioPreferences.getBoolean("out_exclusive", false)) }
                        val outStatus by produceState("") {
                            while (true) {
                                value = outputEngineStatus()
                                    ?: "尚未启动播放器"
                                kotlinx.coroutines.delay(1000)
                            }
                        }
                        val applyOutput = {
                            audioPreferences.edit().putInt("out_rate", outRate).putInt("out_format", outFormat)
                                .putBoolean("out_exclusive", outExclusive).apply()
                            onSetOutputConfig(outRate, outFormat, outExclusive)
                            Unit
                        }
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            SettingsTitle(SettingsIcons.Format, "输出格式")
                            Text(
                                if (newEngineSelected) "新引擎固定使用 PCM_FLOAT / 32-bit；采样率可在下方指定。修改后会从当前位置重新开始播放。"
                                else "强制指定采样率和位深，系统不支持时自动回退。修改后会从当前位置重新开始播放。蓝牙的采样率和位深由耳机编码决定，此处只对有线耳机、USB 解码器和扬声器有意义。",
                                color = Muted, fontSize = 12.sp, lineHeight = 16.sp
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
                                        Text(label, color = TextMain, fontSize = 15.sp)
                                    }
                                }
                                HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 8.dp))
                                SettingsSwitchRow(
                                    icon = SettingsIcons.Volume,
                                    title = "独占模式",
                                    description = "绕过系统混音直连设备，适合 USB 解码器；其他 App 可能暂时无声，不支持时自动回退",
                                    checked = outExclusive,
                                    onCheckedChange = { outExclusive = it; applyOutput() }
                                )
    
                            } else {
                                HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 8.dp))
                                Text("新引擎固定输出 PCM_FLOAT / 32-bit，不启用独占模式。", color = Muted, fontSize = 12.sp, lineHeight = 16.sp)
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(outStatus, color = DeckB, fontWeight = FontWeight.Medium, fontSize = 12.sp)
                        }
                        Spacer(Modifier.height(24.dp))
                        
                        }
                        if (shownPage == "diagnostics") {
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp, onClick = { onOpenDeveloper() }) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                                    SettingsTitle(SettingsIcons.Sliders, "开发者模式")
                                    Text("实时调节响度归一化、限幅器和输出增益", color = Muted, fontSize = 11.sp)
                                }
                                Icon(Icons.Rounded.ChevronRight, null, tint = Muted)
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                        var showRunLog by remember { mutableStateOf(false) }
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp, onClick = { showRunLog = true }) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                                    SettingsTitle(SettingsIcons.Log, "运行日志")
                                    Text("终端样式查看，支持单条复制和导出文件", color = Muted, fontSize = 11.sp)
                                }
                                Icon(Icons.Rounded.ChevronRight, null, tint = Muted)
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        var logEnabled by remember { mutableStateOf(com.sonicmix.AppLog.enabled) }
                        val logContext = LocalContext.current
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.EditNote, null, tint = if (logEnabled) DeckA else Muted,
                                    modifier = Modifier.padding(end = 12.dp).size(24.dp))
                                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                                    Text("记录运行日志", color = TextMain, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                    Text("关闭后只记录崩溃信息，已有日志保留", color = Muted, fontSize = 11.sp)
                                }
                                Switch(checked = logEnabled, onCheckedChange = {
                                    logEnabled = it
                                    com.sonicmix.AppLog.setEnabled(logContext, it)
                                })
                            }
                        }
                        if (showRunLog) TerminalLogDialog(onDismiss = { showRunLog = false })
                        Spacer(Modifier.height(24.dp))
                        
                        }
                        if (shownPage == "decoder") {
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            SettingsTitle(SettingsIcons.Chip, "解码器选择")
                            Text("切换后对之后新启动的解码任务生效；已开始预解码的下一首不会中途切换。", color = Muted, fontSize = 12.sp, lineHeight = 16.sp)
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
                            Text(decoderMode.description, color = Muted, fontSize = 12.sp, lineHeight = 14.sp)
                            HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 8.dp))
                            Row(
                                Modifier.fillMaxWidth().clickable { showDecoderList = !showDecoderList },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("本机支持的音频解码器", color = TextMain, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                    Text("检测到 ${availableAudioDecoders.size} 个解码器", color = Muted, fontSize = 12.sp)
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
                                                color = Muted, fontSize = 12.sp, lineHeight = 13.sp
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                        
                        }
                        if (shownPage == "audio") {
                            Text("预增益会在现有限幅器之前应用；遇到峰值过高的片段时，限幅器会自动控制峰值。", color = Muted, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(horizontal = 16.dp))
                        }
                        Spacer(Modifier.height(28.dp))
                    }
                    }
                  }
                }
            }

}

/**
 * 设置分类图标：统一 24×24 网格、1.75 线宽、圆头圆角。
 */
@Composable
private fun SettingsCategoryIcon(
    kind: String,
    color: Color,
    size: androidx.compose.ui.unit.Dp,
) {
    val path = remember(kind) {
        val data = when (kind) {
            "library" -> "M9 18V6l10-2v12 M9 18a2.5 2.5 0 1 1-5 0a2.5 2.5 0 1 1 5 0 M19 16a2.5 2.5 0 1 1-5 0a2.5 2.5 0 1 1 5 0"
            "appearance" -> "M12 3.5a8.5 8.5 0 1 1 0 17a8.5 8.5 0 1 1 0-17"
            "lyrics" -> "M5 4.5h14a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2h-8l-4.5 3v-3H5a2 2 0 0 1-2-2v-9a2 2 0 0 1 2-2z M7.5 9.5h9 M7.5 13h6"
            "audio" -> "M4 15v-3a8 8 0 0 1 16 0v3 M4 14h3v6H6a2 2 0 0 1-2-2z M20 14h-3v6h1a2 2 0 0 0 2-2z"
            "decoder" -> "M8 6h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2z M10 10h4v4h-4z M9 3v3 M15 3v3 M9 18v3 M15 18v3 M3 9h3 M3 15h3 M18 9h3 M18 15h3"
            else -> "M5 4.5h14a2 2 0 0 1 2 2v11a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-11a2 2 0 0 1 2-2z M7 9l3 3-3 3 M12.5 15H17"
        }
        androidx.compose.ui.graphics.vector.PathParser().parsePathString(data).toPath()
    }
    // 外观图标右半边填充，表示明暗主题
    val half = remember {
        androidx.compose.ui.graphics.vector.PathParser().parsePathString("M12 7a5 5 0 0 1 0 10z").toPath()
    }
    Canvas(Modifier.size(size)) {
        scale(this.size.width / 24f, pivot = androidx.compose.ui.geometry.Offset.Zero) {
            drawPath(
                path, color,
                style = androidx.compose.ui.graphics.drawscope.Stroke(
                    width = 1.75f,
                    cap = androidx.compose.ui.graphics.StrokeCap.Round,
                    join = androidx.compose.ui.graphics.StrokeJoin.Round,
                ),
            )
            if (kind == "appearance") drawPath(half, color)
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
                .padding(vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, color = TextMain, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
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
                    shape = RoundedCornerShape(12.dp),
                    containerColor = palette.menuSurface,
                    tonalElevation = 0.dp,
                    shadowElevation = 2.dp,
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
                        )
                        if (index < options.lastIndex) {
                            HorizontalDivider(color = palette.hairline, modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }
        }
    }
}
