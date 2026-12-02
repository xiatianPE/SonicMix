package com.sonicmix.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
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
import coil.compose.AsyncImage
import com.sonicmix.library.Track

private val Ink = Color(0xFF100F18)
private val SurfaceCard = Color(0xFF211D2B)
private val SurfaceHigh = Color(0xFF302A3D)
private val DeckA = Color(0xFFFF668C)
private val DeckB = Color(0xFF61E4DE)
private val TextMain = Color(0xFFF7F4FA)
private val Muted = Color(0xFFB5ACBF)
private val GlassShape = RoundedCornerShape(26.dp)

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
    var showSettings by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val preferences = remember(context) {
        context.getSharedPreferences("sonicmix_visual_preferences", Context.MODE_PRIVATE)
    }
    var frostedGlass by remember { mutableStateOf(preferences.getBoolean("frosted_glass", true)) }
    var liquidGlass by remember { mutableStateOf(preferences.getBoolean("liquid_glass", true)) }
    var animatedBackground by remember { mutableStateOf(preferences.getBoolean("animated_background", true)) }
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
    BackHandler(enabled = showNowPlaying || showSettings) {
        if (showSettings) showSettings = false else showNowPlaying = false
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
            LiquidBackdrop(enabled = animatedBackground)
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
                            IconButton(onClick = onRefresh) {
                                Icon(Icons.Rounded.Refresh, contentDescription = "重新扫描曲库", tint = TextMain)
                            }
                            IconButton(onClick = { showSettings = true }) {
                                Icon(Icons.Rounded.Tune, contentDescription = "设置", tint = TextMain)
                            }
                        }
                    }
                    item(key = "smart-dj") {
                        GlassPanel(frostedGlass, liquidGlass, Modifier.fillMaxWidth()) {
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
                    GlassPanel(frostedGlass, liquidGlass, Modifier.fillMaxWidth().clickable { showNowPlaying = true }, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), contentPadding = 12.dp) {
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
                visible = showNowPlaying && current != null,
                enter = androidx.compose.animation.fadeIn(tween(260)) + androidx.compose.animation.slideInVertically(tween(360)) { it / 5 },
                exit = androidx.compose.animation.fadeOut(tween(180)) + androidx.compose.animation.slideOutVertically(tween(240)) { it / 6 },
            ) {
                BoxWithConstraints(Modifier.fillMaxSize().background(Ink.copy(alpha = .97f))) {
                    LiquidBackdrop(enabled = animatedBackground)
                    val coverSize = minOf(maxWidth * .78f, maxHeight * .34f)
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
                            Text(if (isMixing) "LIQUID MIX" else "NOW PLAYING",
                                color = if (activeDeck == 0) DeckA else DeckB, fontSize = 9.sp, letterSpacing = 1.6.sp)
                        }
                        Spacer(Modifier.height(10.dp))
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Box(
                                Modifier.size(coverSize * .92f).blur(32.dp)
                                    .background(Brush.radialGradient(listOf(DeckA.copy(alpha = .34f), DeckB.copy(alpha = .12f), Color.Transparent)), CircleShape)
                            )
                            Box(Modifier.graphicsLayer { scaleX = coverScale; scaleY = coverScale }) {
                                Cover(current!!, coverSize, Modifier.shadow(28.dp, RoundedCornerShape(30.dp)))
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(current!!.title, color = TextMain, fontSize = 24.sp, fontWeight = FontWeight.Bold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(current!!.artist, color = Muted, fontSize = 14.sp)
                            }
                            Box(Modifier.clip(CircleShape).background(DeckA.copy(alpha = .14f)).padding(horizontal = 12.dp, vertical = 7.dp)) {
                                Text(if (isMixing) "混音中" else "Deck ${if (activeDeck == 0) "A" else "B"}", color = DeckA, fontSize = 11.sp)
                            }
                        }
                        bpmById[current!!.id]?.let { Text("$it BPM", color = DeckB, modifier = Modifier.padding(top = 7.dp), fontSize = 12.sp) }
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
                            colors = SliderDefaults.colors(thumbColor = DeckA, activeTrackColor = DeckA, inactiveTrackColor = Color.White.copy(alpha = .15f)),
                            thumb = { Box(Modifier.size(if (seekDragged) 20.dp else 15.dp).clip(CircleShape).background(Brush.linearGradient(listOf(Color.White, DeckA)))) },
                            track = { sliderState -> SliderDefaults.Track(sliderState = sliderState, drawStopIndicator = null, thumbTrackGapSize = 0.dp) },
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(time(positionMs), color = Muted, fontSize = 11.sp)
                            Text(time(currentDurationMs), color = Muted, fontSize = 11.sp)
                        }
                        Spacer(Modifier.height(12.dp))
                        GlassPanel(frostedGlass, liquidGlass, Modifier.fillMaxWidth(), shape = RoundedCornerShape(28.dp), contentPadding = 10.dp) {
                            Row(Modifier.fillMaxWidth().height(68.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = onPrevious, modifier = Modifier.size(52.dp)) { Icon(Icons.Rounded.SkipPrevious, "上一首", tint = TextMain, modifier = Modifier.size(32.dp)) }
                                FilledIconButton(
                                    onClick = onTogglePlayback, modifier = Modifier.size(62.dp),
                                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = DeckA, contentColor = Ink)
                                ) {
                                    AnimatedContent(isPlaying, label = "main-play-pause") { playing ->
                                        Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                            contentDescription = null, modifier = Modifier.size(34.dp))
                                    }
                                }
                                IconButton(onClick = onNext, modifier = Modifier.size(52.dp)) { Icon(Icons.Rounded.SkipNext, "下一首", tint = TextMain, modifier = Modifier.size(32.dp)) }
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                        GlassPanel(frostedGlass, liquidGlass, Modifier.fillMaxWidth(), shape = RoundedCornerShape(26.dp), contentPadding = 16.dp) {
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
                visible = showSettings,
                enter = androidx.compose.animation.fadeIn(tween(220)) + androidx.compose.animation.slideInVertically(tween(300)) { it / 7 },
                exit = androidx.compose.animation.fadeOut(tween(160)) + androidx.compose.animation.slideOutVertically(tween(220)) { it / 7 },
            ) {
                Box(Modifier.fillMaxSize().background(Ink.copy(alpha = .98f))) {
                    LiquidBackdrop(enabled = animatedBackground)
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
                        Text("播放界面", color = DeckA, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        Spacer(Modifier.height(10.dp))
                        GlassPanel(frostedGlass, liquidGlass, Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            SettingsSwitchRow(
                                icon = Icons.Rounded.BlurOn,
                                title = "毛玻璃效果",
                                description = "半透明磨砂面板与柔和背景层次",
                                checked = frostedGlass,
                                onCheckedChange = { frostedGlass = it; savePreference("frosted_glass", it) }
                            )
                            HorizontalDivider(color = Color.White.copy(alpha = .08f), modifier = Modifier.padding(vertical = 8.dp))
                            SettingsSwitchRow(
                                icon = Icons.Rounded.WaterDrop,
                                title = "液态玻璃",
                                description = "GPU 动态光学高光、色散边缘与流动反射",
                                checked = liquidGlass,
                                onCheckedChange = { liquidGlass = it; savePreference("liquid_glass", it) }
                            )
                            HorizontalDivider(color = Color.White.copy(alpha = .08f), modifier = Modifier.padding(vertical = 8.dp))
                            SettingsSwitchRow(
                                icon = Icons.Rounded.AutoAwesome,
                                title = "动态液态背景",
                                description = "播放页柔和流动的彩色光晕",
                                checked = animatedBackground,
                                onCheckedChange = { animatedBackground = it; savePreference("animated_background", it) }
                            )
                            HorizontalDivider(color = Color.White.copy(alpha = .08f), modifier = Modifier.padding(vertical = 8.dp))
                            SettingsSwitchRow(
                                icon = Icons.Rounded.Album,
                                title = "封面呼吸动画",
                                description = "播放时封面轻微缩放呼吸",
                                checked = coverMotion,
                                onCheckedChange = { coverMotion = it; savePreference("cover_motion", it) }
                            )
                        }
                        Spacer(Modifier.height(20.dp))
                        Text("效果预览", color = DeckA, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        Spacer(Modifier.height(10.dp))
                        GlassPanel(frostedGlass, liquidGlass, Modifier.fillMaxWidth(), contentPadding = 16.dp) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(52.dp).clip(RoundedCornerShape(14.dp)).background(Brush.linearGradient(listOf(DeckA, DeckB))), contentAlignment = Alignment.Center) {
                                    Icon(Icons.Rounded.GraphicEq, null, tint = Color.White, modifier = Modifier.size(28.dp))
                                }
                                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                    Text("Liquid Glass", color = TextMain, fontWeight = FontWeight.SemiBold)
                                    Text("SonicMix · Now Playing", color = Muted, fontSize = 11.sp)
                                }
                                Icon(Icons.Rounded.Waves, null, tint = DeckB)
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                        Text("提示：关闭动态背景或封面动画可减少视觉动效；外观设置会自动保存。", color = Muted, fontSize = 11.sp, lineHeight = 17.sp)
                        Spacer(Modifier.height(28.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun LiquidBackdrop(enabled: Boolean) {
    if (!enabled) return
    val transition = rememberInfiniteTransition(label = "liquid-backdrop")
    val drift by transition.animateFloat(
        initialValue = -34f, targetValue = 34f,
        animationSpec = infiniteRepeatable(tween(9000, easing = FastOutSlowInEasing), repeatMode = androidx.compose.animation.core.RepeatMode.Reverse),
        label = "liquid-drift"
    )
    val driftTwo by transition.animateFloat(
        initialValue = 28f, targetValue = -28f,
        animationSpec = infiniteRepeatable(tween(11000, easing = FastOutSlowInEasing), repeatMode = androidx.compose.animation.core.RepeatMode.Reverse),
        label = "liquid-drift-two"
    )
    Canvas(Modifier.fillMaxSize()) {
        drawRect(Brush.linearGradient(listOf(Color(0xFF171421), Color(0xFF100F18), Color(0xFF17131F))))
        drawCircle(
            brush = Brush.radialGradient(listOf(DeckA.copy(alpha = .22f), DeckA.copy(alpha = .04f), Color.Transparent)),
            radius = size.minDimension * .62f,
            center = Offset(size.width * .12f + drift, size.height * .22f)
        )
        drawCircle(
            brush = Brush.radialGradient(listOf(DeckB.copy(alpha = .16f), DeckB.copy(alpha = .035f), Color.Transparent)),
            radius = size.minDimension * .58f,
            center = Offset(size.width * .88f + driftTwo, size.height * .68f)
        )
    }
}

@Composable
private fun GlassPanel(
    frosted: Boolean,
    liquid: Boolean,
    modifier: Modifier = Modifier,
    shape: androidx.compose.ui.graphics.Shape = GlassShape,
    contentPadding: androidx.compose.ui.unit.Dp = 0.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val base = when {
        liquid -> Color(0xFF202A3A).copy(alpha = if (frosted) .30f else .46f)
        frosted -> Color(0xFF292433).copy(alpha = .72f)
        else -> SurfaceCard
    }
    val borderBrush = if (liquid) Brush.linearGradient(
        0f to Color.White.copy(alpha = .72f),
        .22f to Color(0xFFB8E8FF).copy(alpha = .30f),
        .52f to Color.White.copy(alpha = .08f),
        .78f to DeckB.copy(alpha = .28f),
        1f to Color.White.copy(alpha = .48f),
    ) else Brush.linearGradient(listOf(Color.White.copy(alpha = .10f), Color.White.copy(alpha = .04f)))

    Box(modifier.clip(shape).background(base)) {
        if (liquid) {
            LiquidGlassLayer(Modifier.matchParentSize())
        } else if (frosted) {
            Box(
                Modifier.matchParentSize().background(
                    Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = .075f), Color.Transparent, Color.Black.copy(alpha = .10f))
                    )
                )
            )
        }
        Box(Modifier.matchParentSize().border(if (liquid) 1.15.dp else 1.dp, borderBrush, shape))
        Column(Modifier.padding(contentPadding), content = content)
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
