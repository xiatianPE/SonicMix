package com.sonicmix.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.sonicmix.AppLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val TermBg = Color(0xFF0C0C0C)
private val TermBar = Color(0xFF1C1C1C)
private val TermText = Color(0xFFD4D4D4)
private val TermDim = Color(0xFF7A7A7A)
private val TermGreen = Color(0xFF4EC96B)
private val TermCyan = Color(0xFF4FC1E9)
private val TermYellow = Color(0xFFE5C453)
private val TermRed = Color(0xFFFF6B68)

/** 一条日志；崩溃堆栈等后续行并入同一条，复制时一起带走。 */
private data class LogEntry(val time: String, val level: Char, val tag: String, val message: String, val raw: String)

private val LogHead = Regex("""^(\d\d:\d\d:\d\d\.\d{3}) ([IWE])/(\S*) ?(.*)$""")

private fun parseLog(text: String): List<LogEntry> {
    val entries = ArrayList<LogEntry>()
    text.lineSequence().forEach { line ->
        val head = LogHead.find(line)
        if (head != null) {
            val (time, level, tag, message) = head.destructured
            entries.add(LogEntry(time, level[0], tag, message, line))
        } else if (line.isNotBlank()) {
            val last = entries.removeLastEntry()
            entries.add(
                last?.copy(message = last.message + "\n" + line, raw = last.raw + "\n" + line)
                    ?: LogEntry("", 'I', "", line, line)
            )
        }
    }
    return entries
}

// 不用 removeLast()：compileSdk 35 下它会绑定到 JDK 21 的方法，旧系统上直接崩溃
private fun ArrayList<LogEntry>.removeLastEntry(): LogEntry? = if (isEmpty()) null else removeAt(lastIndex)

private fun copyText(context: Context, text: String, toast: String) {
    runCatching {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("SonicMix log", text))
    }.onSuccess { Toast.makeText(context, toast, Toast.LENGTH_SHORT).show() }
        .onFailure { Toast.makeText(context, "内容太大，请改用导出", Toast.LENGTH_SHORT).show() }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TerminalLogDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf(AppLog.dump()) }
    val entries = remember(text) { parseLog(text) }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (entries.size - 1).coerceAtLeast(0))
    var confirmClear by remember { mutableStateOf(false) }

    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)!!.use { it.write(AppLog.dump().toByteArray()) }
                }.isSuccess
            }
            Toast.makeText(context, if (ok) "日志已导出" else "导出失败", Toast.LENGTH_SHORT).show()
        }
    }

    // 像终端一样实时刷新
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000L)
            text = AppLog.dump()
        }
    }
    // 停在底部时跟随新日志；往上翻看时不打扰
    LaunchedEffect(entries.size, entries.lastOrNull()?.raw) {
        val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: return@LaunchedEffect
        if (entries.isNotEmpty() && lastVisible >= listState.layoutInfo.totalItemsCount - 2) {
            listState.scrollToItem(entries.lastIndex)
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(TermBg)) {
            // 导航栏：独立底色 + 标题行 / 操作行 + 底部分隔线，和日志正文区分开
            Column(Modifier.fillMaxWidth().background(TermBar)) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(44.dp).clickable(onClick = onDismiss), contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.ArrowBack, "关闭", tint = TermText, modifier = Modifier.size(22.dp))
                    }
                    Icon(Icons.Rounded.Terminal, null, tint = TermGreen, modifier = Modifier.size(18.dp))
                    Text(
                        "运行日志", color = TermText, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                    )
                    Text("${entries.size} 条", color = TermDim, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TermButton(Icons.Rounded.ContentCopy, "复制全部", TermCyan, Modifier.weight(1f)) {
                        copyText(context, AppLog.dump(), "已复制全部日志")
                    }
                    TermButton(Icons.Rounded.SaveAlt, "导出文件", TermGreen, Modifier.weight(1f)) {
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                        runCatching { exporter.launch("sonicmix-log-$stamp.txt") }
                            .onFailure { Toast.makeText(context, "系统没有可用的文件管理器", Toast.LENGTH_SHORT).show() }
                    }
                    TermButton(Icons.Rounded.DeleteOutline, if (confirmClear) "确认清空" else "清空", TermRed, Modifier.weight(1f)) {
                        if (confirmClear) {
                            AppLog.clear()
                            text = ""
                        }
                        confirmClear = !confirmClear
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(TermGreen.copy(alpha = .5f)))
            }
            Text(
                "长按某一条可单独复制", color = TermDim, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            )
            LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (entries.isEmpty()) item {
                    Text("$ （暂无日志）", color = TermDim, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 12.dp))
                }
                itemsIndexed(entries) { _, entry ->
                    val levelColor = when (entry.level) {
                        'E' -> TermRed
                        'W' -> TermYellow
                        else -> TermGreen
                    }
                    Text(
                        buildAnnotatedString {
                            if (entry.time.isNotEmpty()) {
                                withStyle(SpanStyle(color = TermDim)) { append(entry.time + " ") }
                                withStyle(SpanStyle(color = levelColor, fontWeight = FontWeight.Bold)) { append("${entry.level} ") }
                                withStyle(SpanStyle(color = TermCyan)) { append("[${entry.tag}] ") }
                            }
                            // 普通信息用灰白，警告和错误整条着色
                            withStyle(SpanStyle(color = if (entry.level == 'I') TermText else levelColor)) {
                                append(entry.message)
                            }
                        },
                        fontSize = 11.sp, lineHeight = 15.sp, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.fillMaxWidth()
                            .combinedClickable(
                                onClick = {},
                                onLongClick = { copyText(context, entry.raw, "已复制这一条") },
                            )
                            .padding(horizontal = 12.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun TermButton(icon: ImageVector, label: String, color: Color, modifier: Modifier, onClick: () -> Unit) {
    Row(
        modifier.clip(RoundedCornerShape(8.dp)).background(color.copy(alpha = .14f))
            .clickable(onClick = onClick).padding(vertical = 9.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = color, modifier = Modifier.size(16.dp))
        Text(label, color = color, fontSize = 12.sp, maxLines = 1, modifier = Modifier.padding(start = 5.dp))
    }
}
