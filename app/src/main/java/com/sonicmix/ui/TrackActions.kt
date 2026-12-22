package com.sonicmix.ui

import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.PlaybackActions
import com.sonicmix.SleepTimer
import com.sonicmix.library.Track
import kotlinx.coroutines.delay

/** 歌曲行菜单用到的播放命令。 */
internal val LocalPlaybackActions = staticCompositionLocalOf<PlaybackActions?> { null }

/** 菜单发起、需要弹窗完成的操作。弹窗挂在界面根部，不随列表行销毁。 */
internal object TrackRequests {
    var addToPlaylist by mutableStateOf<Track?>(null)
    var delete by mutableStateOf<Track?>(null)
    var menu by mutableStateOf<TrackMenuRequest?>(null)
    /** “查看歌手 / 专辑”：要在资料库里打开的分类和分组。 */
    var view by mutableStateOf<Pair<LibraryTab, String>?>(null)
}

@Composable
internal fun TrackDialogsHost() {
    TrackRequests.addToPlaylist?.let { track ->
        AddToPlaylistDialog(track) { TrackRequests.addToPlaylist = null }
    }
    DeleteTrackFlow()
}

/** 只有一个输入框的命名弹窗。 */
@Composable
internal fun NewPlaylistDialog(onDismiss: () -> Unit, onCreated: (String) -> Unit) {
    val context = LocalContext.current
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建歌单") },
        text = {
            BasicTextField(
                value = name, onValueChange = { name = it }, singleLine = true,
                textStyle = TextStyle(color = TextMain, fontSize = 16.sp),
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                decorationBox = { field ->
                    Box {
                        if (name.isEmpty()) Text("歌单名称", color = Muted, fontSize = 16.sp)
                        field()
                    }
                },
            )
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = {
                if (Playlists.create(context, name)) onCreated(name.trim())
                else Toast.makeText(context, "已有同名歌单", Toast.LENGTH_SHORT).show()
            }) { Text("创建") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun AddToPlaylistDialog(track: Track, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var creating by remember { mutableStateOf(false) }
    fun addTo(name: String) {
        Playlists.add(context, name, track)
        Toast.makeText(context, "已添加到“$name”", Toast.LENGTH_SHORT).show()
        onDismiss()
    }
    if (creating) {
        NewPlaylistDialog(onDismiss = { creating = false }, onCreated = { addTo(it) })
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加到歌单") },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                Playlists.all(context).forEach {
                    Text(it.name, fontSize = 16.sp,
                        modifier = Modifier.fillMaxWidth().clickable { addTo(it.name) }.padding(vertical = 12.dp))
                }
                if (Playlists.all(context).isEmpty()) Text("还没有歌单", color = Muted, fontSize = 13.sp)
            }
        },
        confirmButton = { TextButton(onClick = { creating = true }) { Text("新建歌单") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private fun toast(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

/** Android 11+ 由系统弹确认框；Android 10 先自己确认，再按需向系统申请权限。 */
@Composable
private fun DeleteTrackFlow() {
    val context = LocalContext.current
    val commands = LocalPlaybackActions.current
    val track = TrackRequests.delete

    fun finish(deleted: Boolean, target: Track) {
        TrackRequests.delete = null
        if (deleted) {
            commands?.removeTrack(target.id)
            toast(context, "已删除")
        }
    }

    fun deleteDirectly(target: Track) {
        runCatching { context.contentResolver.delete(target.uri, null, null) }
            .onSuccess { finish(it > 0, target); if (it <= 0) toast(context, "删除失败") }
            .onFailure { finish(false, target); toast(context, "删除失败") }
    }

    val systemDelete = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val target = TrackRequests.delete ?: return@rememberLauncherForActivityResult
        val ok = result.resultCode == Activity.RESULT_OK
        // Android 10 拿到权限后要自己再删一次
        if (ok && Build.VERSION.SDK_INT < 30) deleteDirectly(target) else finish(ok, target)
    }

    if (track == null) return
    if (Build.VERSION.SDK_INT >= 30) {
        LaunchedEffect(track.id) {
            runCatching {
                val request = MediaStore.createDeleteRequest(context.contentResolver, listOf(track.uri))
                systemDelete.launch(IntentSenderRequest.Builder(request.intentSender).build())
            }.onFailure {
                TrackRequests.delete = null
                toast(context, "这个文件无法删除")
            }
        }
    } else {
        AlertDialog(
            onDismissRequest = { TrackRequests.delete = null },
            title = { Text("删除本地文件？") },
            text = { Text("${track.title}\n删除后无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    try {
                        val rows = context.contentResolver.delete(track.uri, null, null)
                        finish(rows > 0, track)
                        if (rows <= 0) toast(context, "删除失败")
                    } catch (error: SecurityException) {
                        val recoverable = if (Build.VERSION.SDK_INT >= 29) error as? RecoverableSecurityException else null
                        if (recoverable != null) {
                            systemDelete.launch(
                                IntentSenderRequest.Builder(recoverable.userAction.actionIntent.intentSender).build()
                            )
                        } else {
                            finish(false, track)
                            toast(context, "没有删除权限")
                        }
                    }
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { TrackRequests.delete = null }) { Text("取消") } },
        )
    }
}

/** 设置页里的睡眠定时卡片。 */
@Composable
internal fun SleepTimerPanel() {
    val endAt = SleepTimer.endAt
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(endAt) {
        while (endAt > 0L) {
            now = SystemClock.elapsedRealtime()
            delay(1_000L)
        }
    }
    SurfacePanel(Modifier.fillMaxWidth(), contentPadding = 16.dp) {
        Column(Modifier.fillMaxWidth()) {
            Text("睡眠定时", color = TextMain, fontSize = 15.sp)
            val left = ((endAt - now) / 1000L).coerceAtLeast(0L)
            Text(
                if (endAt > 0L) "%d:%02d 后暂停播放".format(left / 60, left % 60) else "到点自动暂停播放",
                color = Muted, fontSize = 11.sp,
            )
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                listOf(15, 30, 45, 60, 90).forEach { minutes ->
                    TextButton(onClick = {
                        now = SystemClock.elapsedRealtime()
                        SleepTimer.start(minutes)
                    }) { Text("$minutes 分钟") }
                }
                if (endAt > 0L) TextButton(onClick = { SleepTimer.cancel() }) { Text("关闭") }
            }
        }
    }
}
