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
    private const val PREFS = "sonicmix_log_preferences"
    private const val KEY_ENABLED = "log_enabled"

    /** 关闭后不再记录普通日志；崩溃记录不受影响。 */
    @Volatile var enabled = true
        private set

    fun setEnabled(context: Context, value: Boolean) {
        if (!value) i("App", "运行日志已关闭")
        enabled = value
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, value).apply()
        if (value) i("App", "运行日志已开启")
    }

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        enabled = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)
        val f = File(context.applicationContext.filesDir, "sonicmix-run.log")
        runCatching {
            if (f.exists() && f.length() > MAX_FILE_BYTES) f.delete()
            // Reload the tail of the previous session so a crash can still be inspected.
            if (f.exists()) f.readLines().takeLast(300).forEach { lines.addLast(it) }
        }
        file = f
        installCrashRecorder()
        i("App", "—— 新会话 ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} Android ${android.os.Build.VERSION.RELEASE} ——")
        logLastExit(context.applicationContext)
    }

    /** Java/Kotlin 崩溃：把完整堆栈写进运行日志，再交回系统默认处理。 */
    private fun installCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { add('E', "崩溃", "线程=${thread.name}\n${Log.getStackTraceString(error).take(8000)}", force = true) }
            previous?.uncaughtException(thread, error)
        }
    }

    /** 原生崩溃 / ANR 进不了上面的处理器，下次启动时向系统查询上次退出原因（Android 11+）。 */
    private fun logLastExit(context: Context) {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        runCatching {
            val manager = context.getSystemService(android.app.ActivityManager::class.java)
            val exit = manager.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()
                ?: return
            val kind = when (exit.reason) {
                android.app.ApplicationExitInfo.REASON_CRASH -> "Java 崩溃"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生崩溃"
                android.app.ApplicationExitInfo.REASON_ANR -> "无响应 (ANR)"
                else -> return
            }
            add('E', "上次退出", "$kind，时间=${Date(exit.timestamp)}，说明=${exit.description}", force = true)
        }
    }

    fun i(tag: String, msg: String) = add('I', tag, msg)
    fun w(tag: String, msg: String) = add('W', tag, msg)
    fun e(tag: String, msg: String) = add('E', tag, msg)

    @Synchronized
    private fun add(level: Char, tag: String, msg: String, force: Boolean = false) {
        if (!enabled && !force) return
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
