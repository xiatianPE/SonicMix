package com.sonicmix.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 临时调试开关（设置页 → 流光背景动效下方）。仅在进程存活期间有效，用来定位“搜索播放后返回，玻璃模糊失效”。
 * 定位完成后整个文件及其引用都可以删除。
 */
internal object GlassDebug {
    /** true：关闭 AGSL 水滴折射，只保留 Haze 模糊。 */
    var noRefraction by mutableStateOf(false)
    /** true（默认）：搜索开合 / 首次播放时同批重建 Haze 源与玻璃节点。 */
    var rebuildGlass by mutableStateOf(true)
    /** true：搜索页打开期间暂停流光背景动画。 */
    var pauseFlowWhileSearching by mutableStateOf(false)
}
