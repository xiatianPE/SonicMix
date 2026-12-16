package com.sonicmix.ui

import android.content.Context
import android.os.Build
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.library.Track
import com.sonicmix.library.LyricsRepository
import com.sonicmix.library.LyricsSourceMode
import com.sonicmix.playback.DecoderCatalog
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun SettingsScreen(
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
    val current = currentSong
    val flowMode = settingsUiState.flowMode
    val flowMotion = flowMode.animatesOnHome
    // 深色：纯黑画布 + 扁平炭灰大圆角卡片（不再叠流光/玻璃）；浅色保持原来的液态玻璃设置页。
    val darkFlat = LocalSonicPalette.current.dark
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
                // 设置页直接复用主界面唯一的液态玻璃材质，不再额外叠加独立 Tint / 模糊参数。
                val settingsGlass = remember(hazeState) {
                    LiquidGlassSpec(hazeState, SonicLiquidGlassHazeStyle)
                }
                Box(Modifier.fillMaxSize()) {
                  // 背景必须与内容同级：Haze 的源和效果不能是父子关系
                  if (darkFlat) {
                      Box(Modifier.fillMaxSize().hazeSource(hazeState).background(Color.Black))
                  } else {
                      Box(Modifier.fillMaxSize().hazeSource(hazeState).ambientBackground(animatedPrimary, animatedSecondary, animatedTertiary, animate = flowMotion, extras = animatedExtras, idle = current == null))
                  }
                  CompositionLocalProvider(LocalLiquidGlass provides settingsGlass, LocalFlatCards provides darkFlat) {
                    Column(
                        Modifier.fillMaxSize().statusBarFade()
                            .verticalScroll(rememberScrollState())
                            .topBarsPadding().navigationBarsPadding()
                            .padding(horizontal = 20.dp)
                    ) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (darkFlat) {
                                FlatCircleButton(
                                    icon = if (settingsPage == null) Icons.Rounded.Close else Icons.Rounded.ArrowBack,
                                    contentDescription = if (settingsPage == null) "关闭设置" else "返回设置",
                                    onClick = { if (settingsPage == null) onClose() else onSettingsPageChange(null) },
                                )
                            } else {
                                LiquidGlassIconButton(
                                    hazeState = hazeState,
                                    hazeStyle = settingsGlass.style,
                                    icon = if (settingsPage == null) Icons.Rounded.Close else Icons.Rounded.ArrowBack,
                                    contentDescription = if (settingsPage == null) "关闭设置" else "返回设置",
                                    onClick = { if (settingsPage == null) onClose() else onSettingsPageChange(null) },
                                    size = 42.dp,
                                )
                            }
                            Spacer(Modifier.width(if (darkFlat) 18.dp else 12.dp))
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
                                    color = TextMain, fontSize = if (darkFlat) 26.sp else 22.sp, fontWeight = FontWeight.Bold
                                )
                                if (!darkFlat) {
                                    Text(if (settingsPage == null) "SONICMIX PREFERENCES" else "PREFERENCES",
                                        color = Muted, fontSize = 9.sp, letterSpacing = 1.5.sp)
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        if (settingsPage == null) {
                            val categories = listOf(
                                "library" to Triple("曲库管理", "扫描音乐、文件访问权限", "library"),
                                "appearance" to Triple("外观与个性化", "主题、流光背景、沉浸式状态栏", "appearance"),
                                "lyrics" to Triple("歌词与字幕", "歌词显示、在线歌词来源", "lyrics"),
                                "audio" to Triple("播放与音频", "自动音量、输出设备与格式", "audio"),
                                "decoder" to Triple("解码与性能", "解码器模式与设备能力", "decoder"),
                                "diagnostics" to Triple("开发者与诊断", "调试工具、运行日志", "diagnostics")
                            )
                            // 参考图里的图标各自带色；浅色模式仍沿用两种强调色交替
                            val flatIconColors = listOf(
                                Color(0xFF3B82F6), Color(0xFFF2552C), Color(0xFF34C759),
                                Color(0xFF0A84FF), Color(0xFFFF9F0A), Color(0xFFFF453A),
                            )
                            // 一体化分组：浅色=整块液态玻璃；深色=纯色炭灰大圆角卡片，行与行之间不画分割线
                            SurfacePanel(Modifier.fillMaxWidth()) {
                                categories.forEachIndexed { index, (key, details) ->
                                    val (title, description, iconKey) = details
                                    val accent = if (darkFlat) flatIconColors[index % flatIconColors.size] else if (index % 2 == 0) DeckA else DeckB
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .clickable { onSettingsPageChange(key) }
                                            .padding(horizontal = if (darkFlat) 22.dp else 16.dp, vertical = if (darkFlat) 20.dp else 14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        SettingsCategoryIcon(iconKey, accent, if (darkFlat) 30.dp else 36.dp)
                                        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                                            Text(title, color = TextMain, fontWeight = FontWeight.Medium, fontSize = if (darkFlat) 18.sp else 15.sp)
                                            Text(description, color = Muted, fontSize = if (darkFlat) 12.sp else 11.sp)
                                        }
                                        Icon(Icons.Rounded.ChevronRight, null, tint = Muted.copy(alpha = .7f))
                                    }
                                    if (!darkFlat && index < categories.lastIndex) {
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
                                TextButton(onClick = { onPickFolder() }) {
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
                                icon = Icons.Rounded.Timer,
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
                            ThemeModeSelector(settingsUiState.themeMode) { settingsUiState.updateThemeMode(it) }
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
                                selectedLabel = subtitleOptions.firstOrNull { it.first == settingsUiState.miniSubtitleMode }?.second ?: "显示歌手",
                                options = subtitleOptions,
                                onSelected = { mode ->
                                    settingsUiState.updateMiniSubtitleMode(mode)
                                    
                                }
                            )
                            HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 12.dp))
                            SettingsSwitchRow(
                                icon = Icons.Rounded.CloudDownload,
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
                                Text(settingsUiState.lyricsSourceMode.hint, color = Muted, fontSize = 10.sp, lineHeight = 14.sp)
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
                                    settingsUiState.updateFlowMode(it)
                                    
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
                                checked = settingsUiState.coverMotion,
                                onCheckedChange = { settingsUiState.updateCoverMotion(it) }
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            SettingsSwitchRow(
                                icon = Icons.Rounded.MotionPhotosOn,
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
                                icon = Icons.Rounded.Fullscreen,
                                title = "沉浸式状态栏",
                                description = "隐藏顶部状态栏；从屏幕顶端下滑可临时唤出",
                                checked = settingsUiState.immersiveStatusBar,
                                onCheckedChange = { settingsUiState.updateImmersiveStatusBar(it) }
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
                        SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp, onClick = { onOpenDeveloper() }) {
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

}

/**
 * SonicMix 设置分类专用图标：自绘几何线稿，避免使用成套的圆角 Material 图标。
 * 仅替换设置首页六个分类图标，不改变图标容器、颜色体系或页面布局。
 */
@Composable
private fun SettingsCategoryIcon(
    kind: String,
    color: Color,
    size: androidx.compose.ui.unit.Dp,
) {
    Canvas(Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = w * 0.075f
        val cap = androidx.compose.ui.graphics.StrokeCap.Round
        fun p(x: Float, y: Float) = androidx.compose.ui.geometry.Offset(w * x, h * y)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
            drawLine(color, p(x1, y1), p(x2, y2), strokeWidth = sw, cap = cap)
        }
        fun circle(x: Float, y: Float, r: Float) {
            drawCircle(color, radius = w * r, center = p(x, y), style = androidx.compose.ui.graphics.drawscope.Stroke(sw))
        }
        fun path(vararg points: Pair<Float, Float>) {
            val shape = androidx.compose.ui.graphics.Path().apply {
                points.forEachIndexed { index, point ->
                    if (index == 0) moveTo(w * point.first, h * point.second)
                    else lineTo(w * point.first, h * point.second)
                }
            }
            drawPath(shape, color, style = androidx.compose.ui.graphics.drawscope.Stroke(sw, cap = cap, join = androidx.compose.ui.graphics.StrokeJoin.Round))
        }
        when (kind) {
            "library" -> {
                line(.18f, .25f, .82f, .25f)
                line(.18f, .50f, .68f, .50f)
                line(.18f, .75f, .82f, .75f)
                circle(.73f, .50f, .12f)
                drawCircle(color, w * .035f, p(.73f, .50f))
            }
            "appearance" -> {
                circle(.50f, .50f, .20f)
                line(.50f, .08f, .50f, .19f)
                line(.50f, .81f, .50f, .92f)
                line(.08f, .50f, .19f, .50f)
                line(.81f, .50f, .92f, .50f)
                path(.76f to .16f, .80f to .28f, .92f to .32f, .80f to .36f, .76f to .48f, .72f to .36f, .60f to .32f, .72f to .28f, .76f to .16f)
            }
            "lyrics" -> {
                path(.20f to .22f, .34f to .22f, .34f to .38f, .20f to .38f)
                line(.43f, .29f, .82f, .29f)
                line(.20f, .55f, .80f, .55f)
                line(.20f, .75f, .64f, .75f)
                circle(.78f, .75f, .055f)
            }
            "audio" -> {
                line(.12f, .50f, .25f, .50f)
                line(.25f, .36f, .25f, .64f)
                line(.40f, .20f, .40f, .80f)
                line(.56f, .34f, .56f, .66f)
                line(.72f, .12f, .72f, .88f)
                line(.72f, .50f, .89f, .50f)
            }
            "decoder" -> {
                drawRoundRect(
                    color,
                    topLeft = p(.28f, .28f),
                    size = androidx.compose.ui.geometry.Size(w * .44f, h * .44f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * .07f),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(sw),
                )
                for (v in listOf(.38f, .50f, .62f)) {
                    line(v, .12f, v, .25f); line(v, .75f, v, .88f)
                    line(.12f, v, .25f, v); line(.75f, v, .88f, v)
                }
                circle(.50f, .50f, .085f)
            }
            "diagnostics" -> {
                path(.18f to .30f, .38f to .50f, .18f to .70f)
                line(.46f, .70f, .82f, .70f)
                line(.49f, .58f, .58f, .42f)
                line(.58f, .42f, .66f, .58f)
                line(.66f, .58f, .74f, .36f)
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
