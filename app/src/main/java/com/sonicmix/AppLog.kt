package com.sonicmix

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * In-app run log: ring buffer in memory (shown in Settings) mirrored to a file so it
 * survives crashes. Never call from the real-time audio callback.
 */
object AppLog {
    private const val MAX_LINES = 1500
    private const val MAX_FILE_BYTES = 256 * 1024L
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    @Volatile private var file: File? = null

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        val f = File(context.applicationContext.filesDir, "sonicmix-run.log")
        runCatching {
            if (f.exists() && f.length() > MAX_FILE_BYTES) f.delete()
            // Reload the tail of the previous session so a crash can still be inspected.
            if (f.exists()) f.readLines().takeLast(300).forEach { lines.addLast(it) }
        }
        file = f
        i("App", "—— 新会话 ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} Android ${android.os.Build.VERSION.RELEASE} ——")
    }

    fun i(tag: String, msg: String) = add('I', tag, msg)
    fun w(tag: String, msg: String) = add('W', tag, msg)
    fun e(tag: String, msg: String) = add('E', tag, msg)

    @Synchronized
    private fun add(level: Char, tag: String, msg: String) {
        val line = "${fmt.format(Date())} $level/$tag $msg"
        when (level) {
            'E' -> Log.e("SonicMixRun", "$tag $msg")
            'W' -> Log.w("SonicMixRun", "$tag $msg")
            else -> Log.i("SonicMixRun", "$tag $msg")
        }
        lines.addLast(line)
        while (lines.size > MAX_LINES) lines.removeFirst()
        runCatching { file?.appendText(line + "\n") }
    }

    @Synchronized
    fun dump(): String = lines.joinToString("\n")

    @Synchronized
    fun clear() {
        lines.clear()
        runCatching { file?.writeText("") }
    }
}
