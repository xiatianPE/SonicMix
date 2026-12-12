package com.sonicmix.ui

import android.graphics.RenderEffect as PlatformRenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.platform.LocalDensity
import com.sonicmix.library.LyricLine
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.min

/*
 * 歌词页的“手感参数”都集中在这里，想调动画只改这一个文件。
 *
 * 还原的是 Apple Music 歌词的几个关键特征：
 *  1. 当前行固定停在靠上的“锚点”（屏幕 22% 处），而不是居中；
 *  2. 其它行变暗、缩小，并按距离做渐进式高斯模糊（离得越远越糊）；
 *  3. 换行时整个列表滚动到位，但每一行各自带着弹簧从旧位置“弹”回来，
 *     当前行之后的行依次延迟 → 像瀑布一样一行行弹上来；
 *  4. 逐字歌词：每个字从暗到亮柔和扫光，唱到的字按时间缓缓上浮；长音拆成字符，光晕与放大像波浪依次扫过；对唱靠右；
 *  5. 间奏三个呼吸小圆点；
 *  6. 手指拖动时所有行变清晰，停手后再恢复聚焦。
 */

/** 当前行顶部在列表区域内的位置（0 = 顶，1 = 底）。 */
internal const val LYRIC_ANCHOR = 0.22f

/** 抵消显示/输出延迟，让逐字高亮更跟手。 */
internal const val LYRIC_WORD_LEAD_MS = 120L

/** 唱到的字上浮多少 dp（按时间 ease-out 抬起，整行失焦后一起落回）。 */
internal const val LYRIC_WORD_LIFT_DP = 2.2f

/** 长音字符的波浪上浮高度（dp）。 */
internal const val LYRIC_EMPHASIS_LIFT_DP = 3.5f

/** 长音强调：字唱多久算“长音”、最多拆几个字符、唱完后光晕收回要多久（毫秒）。 */
internal const val LYRIC_EMPHASIS_MIN_MS = 1_000L
internal const val LYRIC_EMPHASIS_MAX_CHARS = 12
internal const val LYRIC_EMPHASIS_FADE_MS = 800f

/** 换行时，当前行之后每一行比上一行晚多少毫秒开始弹起。 */
internal const val LYRIC_STAGGER_MS = 38L
internal const val LYRIC_STAGGER_MAX_MS = 300L

/** 非当前行的亮度；浏览（手指拖动）时提亮到第二个值。 */
internal const val LYRIC_DIM_ALPHA = 0.36f
internal const val LYRIC_BROWSE_DIM_ALPHA = 0.62f

/** 非当前行的缩放。 */
internal const val LYRIC_INACTIVE_SCALE = 0.93f

/** 模糊：每远离一行增加多少 dp、最大多少 dp。 */
internal const val LYRIC_BLUR_PER_LINE_DP = 2.2f
internal const val LYRIC_MAX_BLUR_DP = 6f
private const val LYRIC_BLUR_STEP_DP = 0.4f
private const val LYRIC_BLUR_STEPS = 15 // = MAX / STEP

/** 两句之间空档达到多久，显示间奏圆点；圆点在下一句开始前多久收起。 */
internal const val LYRIC_INTERLUDE_MIN_GAP_MS = 5_000L
internal const val LYRIC_INTERLUDE_LEAD_OUT_MS = 500L

/** 行位移弹簧：轻微回弹，稳而不飘。 */
internal val LyricLineSpring = spring<Float>(dampingRatio = 0.84f, stiffness = 170f)

/** 焦点（“当前行”连续下标）弹簧：决定亮度/缩放/模糊的过渡节奏。 */
internal val LyricFocusSpring = spring<Float>(dampingRatio = 0.92f, stiffness = 150f)

internal fun smooth01(x: Float): Float {
    val t = x.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

internal fun mix(a: Float, b: Float, t: Float): Float = a + (b - a) * t

/** 一行歌词唱完的时间点（估算）。有逐字时长时精确，否则按字数估算。 */
internal fun lyricLineEndMs(line: LyricLine): Long {
    val last = line.wordTimings.lastOrNull { it.text.isNotBlank() }
    return if (last != null) {
        last.timeMs + if (last.durationMs > 0L) last.durationMs else 1_200L
    } else {
        line.timeMs + maxOf(2_500L, line.originalText.length * 260L)
    }
}

/**
 * 预先生成的模糊效果（按 0.4dp 一档）。切行动画里每帧只是“换一个已有的 RenderEffect”，
 * 不会反复创建对象；半径按像素密度换算，所以各种屏幕上观感一致。API 31 以下返回 null（只靠亮度/缩放分层）。
 */
@Composable
internal fun rememberLyricBlurEffects(): Array<RenderEffect?>? {
    val density = LocalDensity.current.density
    return remember(density) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) null
        else Array<RenderEffect?>(LYRIC_BLUR_STEPS + 1) { step ->
            if (step == 0) null
            else {
                val radius = step * LYRIC_BLUR_STEP_DP * density
                PlatformRenderEffect.createBlurEffect(radius, radius, Shader.TileMode.DECAL).asComposeRenderEffect()
            }
        }
    }
}

/** 把模糊半径（dp）量化成 [rememberLyricBlurEffects] 里的档位。 */
internal fun blurStepFor(blurDp: Float): Int =
    (blurDp / LYRIC_BLUR_STEP_DP + 0.5f).toInt().coerceIn(0, LYRIC_BLUR_STEPS)

/**
 * 平滑播放进度（软件时钟）。
 *
 * 原始进度约 200ms 才更新一次，而且间隔有抖动。这里每帧自己往前走，收到新的原始进度后，
 * 只是把误差“按比例慢慢吃掉”（约 150ms 的时间常数），而不是直接跳到新值，
 * 所以逐字扫光始终匀速、不会在每次更新时顿一下或回退。
 * 误差过大（拖动进度、切歌）才直接对齐。暂停时直接跟随真实进度。
 * 只在绘制阶段读取，不会触发歌词列表重组。
 */
@Composable
internal fun rememberSmoothPositionMs(positionMs: () -> Long, isPlaying: Boolean, enabled: Boolean): () -> Long {
    val smooth = remember { mutableLongStateOf(0L) }
    LaunchedEffect(isPlaying, enabled) {
        if (!enabled) return@LaunchedEffect
        if (!isPlaying) {
            snapshotFlow { positionMs() }.collect { smooth.longValue = it }
            return@LaunchedEffect
        }
        var anchorPos = positionMs()
        var anchorNanos = -1L
        var lastNanos = -1L
        var clock = anchorPos.toDouble()
        smooth.longValue = anchorPos
        while (true) {
            withFrameNanos { now ->
                val raw = positionMs()
                if (anchorNanos < 0L || raw != anchorPos) {
                    anchorPos = raw
                    anchorNanos = now
                }
                // 按原始进度外推出“此刻应该在哪”（最多外推 400ms，防止原始进度停更时跑飞）
                val target = anchorPos + ((now - anchorNanos) / 1_000_000.0).coerceIn(0.0, 400.0)
                if (lastNanos < 0L) {
                    clock = target
                } else {
                    val dtMs = ((now - lastNanos) / 1_000_000.0).coerceIn(0.0, 100.0)
                    clock += dtMs                       // 自己匀速前进
                    val err = target - clock
                    clock = if (abs(err) > 350.0) target // 拖动 / 切歌：直接对齐
                    else clock + err * (1.0 - Math.exp(-dtMs / 150.0)) // 否则慢慢收敛
                }
                lastNanos = now
                smooth.longValue = clock.toLong()
            }
        }
    }
    return remember(smooth) { { smooth.longValue } }
}

/**
 * 把第 [index] 行的顶部滚动到锚点位置。
 *
 * 做法（与 Apple Music 一致）：列表本身瞬间滚到位，同时给每一行一个“位移补偿”，
 * 让它在视觉上仍留在旧位置，然后各行用弹簧弹回 0；当前行之后的行按距离错峰延迟启动。
 * 位移补偿是在“当前值”基础上累加的，所以动画被打断后再次切行也不会跳变。
 */
internal suspend fun LazyListState.alignLyricTo(
    index: Int,
    anchorPx: Float,
    shifts: List<Animatable<Float, AnimationVector1D>>,
    instant: Boolean,
) {
    if (shifts.isEmpty()) return
    val targetIndex = index.coerceIn(0, shifts.lastIndex)
    var info = layoutInfo
    var item = info.visibleItemsInfo.firstOrNull { it.index == targetIndex }
    if (item == null) {
        // 目标不在屏幕内（拖动很远 / seek）：直接跳过去
        shifts.forEach { it.snapTo(0f) }
        scrollToItem(targetIndex)
        info = layoutInfo
        item = info.visibleItemsInfo.firstOrNull { it.index == targetIndex } ?: return
        val fix = item.offset - (info.viewportStartOffset + anchorPx)
        if (abs(fix) >= 1f) scrollBy(fix)
        return
    }
    val viewportHeight = (info.viewportEndOffset - info.viewportStartOffset).toFloat()
    val delta = item.offset - (info.viewportStartOffset + anchorPx)
    if (abs(delta) < 1f) return
    if (instant) {
        shifts.forEach { it.snapTo(0f) }
        scrollBy(delta)
        return
    }
    if (abs(delta) > viewportHeight * 0.85f) {
        // 距离太远（比如从“浏览”回到当前）：整体顺滑地滑过去，不做逐行错峰
        shifts.forEach { it.snapTo(0f) }
        animateScrollBy(delta, tween(480, easing = FastOutSlowInEasing))
        return
    }
    val first = info.visibleItemsInfo.first().index
    val last = min(info.visibleItemsInfo.last().index + 4, shifts.lastIndex)
    // 多补几行屏幕下方的，滚动后它们才会“滑进来”而不是突然出现
    for (i in first..last) shifts[i].let { it.snapTo(it.value + delta) }
    scrollBy(delta)
    coroutineScope {
        for (i in first..last) {
            val anim = shifts[i]
            launch {
                if (i > index) delay(min((i - index) * LYRIC_STAGGER_MS, LYRIC_STAGGER_MAX_MS))
                anim.animateTo(0f, LyricLineSpring)
            }
        }
    }
}

/** 把所有还没回到 0 的行位移补偿弹回去（比如动画中途用户开始拖动）。 */
internal suspend fun settleLyricShifts(shifts: List<Animatable<Float, AnimationVector1D>>) {
    coroutineScope {
        shifts.forEach { anim ->
            if (anim.value != 0f) launch { anim.animateTo(0f, LyricLineSpring) }
        }
    }
}
