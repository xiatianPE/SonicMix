package com.sonicmix.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.PlaybackController
import com.sonicmix.library.PlaylistTransitions
import com.sonicmix.library.Track
import com.sonicmix.library.TransitionRule
import com.sonicmix.library.TransitionStyle

private fun formatPoint(ms: Long?) =
    if (ms == null) "" else "%d:%04.1f".format(java.util.Locale.US, ms / 60_000, (ms % 60_000) / 1000.0)

/** 接受 "3:25.4" 或 "205.4"；空白或格式不对返回 null。 */
private fun parsePoint(text: String): Long? {
    val parts = text.trim().replace('：', ':').split(':')
    val seconds = parts.last().toDoubleOrNull() ?: return null
    val minutes = if (parts.size == 2) parts[0].toLongOrNull() ?: return null else 0L
    return (minutes * 60_000 + seconds * 1000).toLong().takeIf { it >= 0 && parts.size <= 2 }
}

/** 歌单里两首歌之间的过渡入口和编辑框。 */
@OptIn(ExperimentalMaterial3Api::class)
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
        Text("↓ 过渡：$summary", color = if (saved == null) Muted else DeckA, fontSize = 12.sp)
    }
    if (!editing) return

    val initial = saved ?: TransitionRule()
    var leave by remember { mutableStateOf(formatPoint(initial.leaveMs)) }
    var enter by remember { mutableStateOf(formatPoint(initial.enterMs)) }
    var bars by remember { mutableIntStateOf(initial.bars) }
    var style by remember { mutableStateOf(initial.style) }
    val invalid = listOf(leave, enter).any { it.isNotBlank() && parsePoint(it) == null }

    fun save() {
        val rule = TransitionRule(parsePoint(leave), parsePoint(enter), bars, style)
        PlaylistTransitions.put(context, playlist, fromKey, toKey, rule)
        saved = rule
    }

    @Composable
    fun pointField(value: String, label: String, track: Track, onChange: (String) -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value, onChange, label = { Text(label) }, singleLine = true, modifier = Modifier.weight(1f))
            // 先播放这首歌，听到想要的位置时点这里。
            TextButton(onClick = {
                PlaybackController.peek()?.currentPositionOf(track.id)?.let { onChange(formatPoint(it)) }
            }) { Text("取当前") }
        }
    }

    AlertDialog(
        onDismissRequest = { editing = false },
        title = { Text("${from.title} → ${to.title}", fontSize = 16.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                pointField(leave, "上一首结束点（空=结尾）", from) { leave = it }
                pointField(enter, "下一首进入点（空=开头）", to) { enter = it }
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    listOf(0, 2, 4, 8).forEach {
                        FilterChip(bars == it, { bars = it }, { Text(if (it == 0) "硬切" else "$it 小节") })
                        Spacer(Modifier.width(6.dp))
                    }
                }
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TransitionStyle.values().forEach {
                        FilterChip(style == it, { style = it }, { Text(it.label) }, enabled = bars > 0)
                        Spacer(Modifier.width(6.dp))
                    }
                }
                if (invalid) Text("时间格式：3:25.4", color = DeckA, fontSize = 12.sp)
                TextButton(enabled = !invalid, onClick = { save(); editing = false; onPreview() }) { Text("保存并试听") }
            }
        },
        confirmButton = { TextButton(enabled = !invalid, onClick = { save(); editing = false }) { Text("保存") } },
        dismissButton = {
            TextButton(onClick = {
                PlaylistTransitions.put(context, playlist, fromKey, toKey, null)
                saved = null
                editing = false
            }) { Text("恢复自动") }
        },
    )
}
