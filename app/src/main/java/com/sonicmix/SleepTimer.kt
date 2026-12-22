package com.sonicmix

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 睡眠定时：到点暂停。与 Activity 无关，退到后台照常计时。 */
internal object SleepTimer {
    /** 到点时刻（elapsedRealtime）；0 表示未开启。 */
    var endAt by mutableLongStateOf(0L)
        private set
    var onExpire: (() -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    fun start(minutes: Int) {
        job?.cancel()
        val deadline = SystemClock.elapsedRealtime() + minutes * 60_000L
        endAt = deadline
        AppLog.i("SleepTimer", "定时 $minutes 分钟后暂停")
        job = scope.launch {
            while (SystemClock.elapsedRealtime() < deadline) delay(1_000L)
            endAt = 0L
            onExpire?.invoke()
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        endAt = 0L
    }
}
