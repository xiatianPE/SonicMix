package com.sonicmix.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.sonicmix.PlaybackController
import com.sonicmix.library.PlaylistTransitions
import com.sonicmix.library.Track
import com.sonicmix.library.TransitionRule
import com.sonicmix.library.TransitionStyle
import com.sonicmix.library.WaveformExtractor

private const val WINDOW_MS = 24_000f

private fun clock(ms: Long) = "%d:%04.1f".format(java.util.Locale.US, ms / 60_000, (ms % 60_000) / 1000.0)

/** 歌单里两首歌之间的过渡入口。 */
@Composable
internal fun TransitionEntry(playlist: String, from: Track, to: Track, onPreview: () -> Unit) {
    val context = LocalContext.current
    val fromKey = Favorites.keyOf(from)
    val toKey = Favorites.keyOf(to)
    var saved by remember(playlist, fromKey, toKey) {
        mutableStateOf(PlaylistTransitions.get(context, playlist, fromKey, toKey))
    }
    var editing by remember { mutableStateOf(false) }

    TextButton(onClick = { editing = true }, modifier = Modifier.padding(start = 44.dp)) {
        val summary = saved?.let { (if (it.bars == 0) "硬切" else "${it.bars} 小节 · ${it.style.label}") } ?: "自动"
        Text("手动过渡 · $summary", color = if (saved == null) Muted else DeckA, fontSize = 12.sp)
    }
    if (editing) TransitionDialog(
        from, to, saved,
        onSave = {
            PlaylistTransitions.put(context, playlist, fromKey, toKey, it)
            saved = it
        },
        onPreview = onPreview,
        onClose = { editing = false },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TransitionDialog(
    from: Track,
    to: Track,
    saved: TransitionRule?,
    onSave: (TransitionRule?) -> Unit,
    onPreview: () -> Unit,
    onClose: () -> Unit,
) {
    val controller = PlaybackController.peek()
    val initial = saved ?: TransitionRule()
    val fromBar = controller?.barMsOf(from.id, late = true)
    val toBar = controller?.barMsOf(to.id, late = false)
    var bars by remember { mutableIntStateOf(initial.bars) }
    var style by remember { mutableStateOf(initial.style) }
    // 中间的竖线是接缝：上面是上一首结束的位置，下面是下一首此刻响起的位置。
    var leave by remember { mutableLongStateOf(initial.leaveMs ?: from.durationMs) }
    var enter by remember {
        mutableLongStateOf(initial.enterMs ?: ((fromBar ?: 2000.0) * initial.bars).toLong().coerceAtMost(to.durationMs))
    }
    var leaveSet by remember { mutableStateOf(initial.leaveMs != null) }
    var enterSet by remember { mutableStateOf(initial.enterMs != null) }
    val barsOverlapMs = ((fromBar ?: 2000.0) * bars).toLong()
    // 没手动拖过进入点时，下一首从头响起，显示位置跟着小节数走。
    val shownEnter = if (enterSet) enter else barsOverlapMs.coerceAtMost(to.durationMs)
    // 进入点太靠前时引擎会缩短重叠，阴影如实显示。
    val overlapMs = if (enterSet && bars > 0) barsOverlapMs.coerceAtMost(enter) else barsOverlapMs

    fun rule() = TransitionRule(leave.takeIf { leaveSet }, enter.takeIf { enterSet }, bars, style)

    // 编辑页固定深色，避免浅色主题下文字看不清。
    val accent = DeckA
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        MaterialTheme(colorScheme = darkColorScheme(primary = accent)) { Surface(Modifier.fillMaxSize(), color = Color(0xFF0E0E10)) {
            Column(Modifier.systemBarsPadding().padding(16.dp).verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("编辑过渡", color = Color.White, fontSize = 20.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = onClose) { Text("取消") }
                    TextButton(onClick = { onSave(rule()); onClose() }) { Text("保存") }
                }
                WaveformLane(from, leave, overlapMs, fromBar, DeckA,
                    onMove = { leave = it; leaveSet = true },
                    onRelease = { controller?.let { c -> leave = c.snapToBar(from.id, leave, late = true) } })
                Spacer(Modifier.height(20.dp))
                WaveformLane(to, shownEnter, overlapMs, toBar, Color(0xFF5AC8FA),
                    onMove = { enter = it; enterSet = true },
                    onRelease = { if (enterSet) controller?.let { c -> enter = c.snapToBar(to.id, enter, late = false) } })
                Text("左右拖动波形，把想要的位置对准中间白线。阴影是两首重叠的部分。", color = Color.White.copy(alpha = .6f), fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 10.dp))
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    listOf(0, 2, 4, 8).forEach {
                        FilterChip(bars == it, { bars = it }, { Text(if (it == 0) "硬切" else "$it 小节") })
                        Spacer(Modifier.width(8.dp))
                    }
                }
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TransitionStyle.values().forEach {
                        FilterChip(style == it, { style = it }, { Text(it.label) }, enabled = bars > 0)
                        Spacer(Modifier.width(8.dp))
                    }
                }
                Button(onClick = { onSave(rule()); onPreview() }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    Text("试听过渡")
                }
                TextButton(onClick = { onSave(null); onClose() }) { Text("恢复自动") }
            }
        } }
    }
}

@Composable
private fun WaveformLane(
    track: Track,
    point: Long,
    overlapMs: Long,
    barMs: Double?,
    color: Color,
    onMove: (Long) -> Unit,
    onRelease: () -> Unit,
) {
    val context = LocalContext.current
    var wave by remember(track.uri) { mutableStateOf(FloatArray(0)) }
    LaunchedEffect(track.uri) { WaveformExtractor.load(context, track.uri, track.durationMs) { wave = it } }
    val current by rememberUpdatedState(point)
    val move by rememberUpdatedState(onMove)
    val release by rememberUpdatedState(onRelease)

    Row {
        Text(track.title, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f))
        Text(if (wave.isEmpty()) "波形读取中…" else clock(point), color = Color.White.copy(alpha = .6f), fontSize = 13.sp)
    }
    Canvas(
        Modifier.fillMaxWidth().height(96.dp).padding(top = 6.dp).background(Color(0xFF1A1A1E))
            .pointerInput(track.uri) {
                var exact = 0f
                detectHorizontalDragGestures(
                    onDragStart = { exact = current.toFloat() },
                    onDragEnd = { release() },
                ) { change, dx ->
                    change.consume()
                    exact = (exact - dx * WINDOW_MS / size.width).coerceIn(0f, track.durationMs.toFloat())
                    move(exact.toLong())
                }
            }
    ) {
        val middle = size.width / 2
        val pxPerMs = size.width / WINDOW_MS
        fun x(ms: Double) = middle + ((ms - point) * pxPerMs).toFloat()
        val overlapPx = (overlapMs * pxPerMs).coerceAtMost(middle)
        drawRect(color.copy(alpha = .18f), Offset(middle - overlapPx, 0f), Size(overlapPx, size.height))
        val step = 3.dp.toPx()
        var px = 0f
        while (px < size.width) {
            val ms = point + ((px - middle) / pxPerMs).toLong()
            val value = if (ms < 0 || ms > track.durationMs) 0f
                else wave.getOrElse((ms / WaveformExtractor.BUCKET_MS).toInt()) { 0f }
            val half = (value * size.height * .45f).coerceAtLeast(1f)
            drawLine(color, Offset(px, size.height / 2 - half), Offset(px, size.height / 2 + half), step * .6f)
            px += step
        }
        // 小节线：以当前点附近的下拍为基准向两边画。
        if (barMs != null && barMs > 500.0) {
            val anchor = PlaybackController.peek()?.snapToBar(track.id, point, late = point > track.durationMs / 2)
            if (anchor != null) for (i in -12..12) {
                val at = x(anchor + i * barMs)
                if (at in 0f..size.width) drawLine(Color.White.copy(alpha = .22f), Offset(at, 0f), Offset(at, size.height), 1f)
            }
        }
        drawLine(Color.White, Offset(middle, 0f), Offset(middle, size.height), 2.dp.toPx())
    }
}
