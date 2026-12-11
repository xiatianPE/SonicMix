package com.sonicmix.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.sonicmix.library.LyricLine
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.sin

// ───────────────────────── 逐字歌词 ─────────────────────────

/** 一个字（或音节）：文字、起止时间、后面有没有空格。 */
private class WordSpec(val text: String, val startMs: Long, val endMs: Long, val spaceAfter: Boolean)

private class WordRun(
    val layout: TextLayoutResult,
    val x: Float,
    val y: Float,
    val width: Float,
    val startMs: Long,
    val endMs: Long,
)

private fun isLatinWordChar(c: Char): Boolean =
    c.code < 128 && (c.isLetterOrDigit() || c == '\'' || c == '’')

private fun buildWordSpecs(line: LyricLine, nextLineStartMs: Long?): List<WordSpec> {
    val words = line.wordTimings.filter { it.text.isNotBlank() }
    val fileHasSpaces = words.any { it.spaceAfter }
    return words.mapIndexed { i, w ->
        val next = words.getOrNull(i + 1)
        val rawEnd = when {
            w.durationMs > 0L -> w.timeMs + w.durationMs
            next != null -> next.timeMs
            else -> minOf(nextLineStartMs ?: Long.MAX_VALUE, w.timeMs + 1_000L)
        }
        val space = when {
            next == null -> false
            fileHasSpaces -> w.spaceAfter
            // 文件里完全没有空格信息时的兜底：两侧都是英文字母/数字就补一个空格
            else -> w.text.last().let { a -> next.text.first().let { b -> isLatinWordChar(a) && isLatinWordChar(b) } }
        }
        WordSpec(w.text, w.timeMs, rawEnd.coerceAtLeast(w.timeMs + 80L), space)
    }
}

/** 能不能在第 i 个字之后换行：英文单词内部（没有空格的相邻字母）不能断。 */
private fun canBreakAfter(specs: List<WordSpec>, i: Int): Boolean {
    val a = specs[i]
    val b = specs.getOrNull(i + 1) ?: return true
    return a.spaceAfter || !(isLatinWordChar(a.text.last()) && isLatinWordChar(b.text.first()))
}

/**
 * 逐字行的排版与绘制。
 *
 * 为什么不用 FlowRow + 每字两个 Text：那样每行要几十个 Composable 和离屏图层，切行时很卡；
 * 这里每个字只测量一次，整行画在一个 Canvas 上，每帧只做 drawText。
 * 每个字单独绘制，所以“上浮 / 缩放 / 光晕”都能逐字做，不需要裁剪。
 */
private class WordBlock(private val specs: List<WordSpec>, private val style: TextStyle) {
    private var layouts: List<TextLayoutResult>? = null
    private var lastWidth = -1
    var runs: List<WordRun> = emptyList()
        private set
    var height: Int = 0
        private set

    fun measure(measurer: TextMeasurer, maxWidth: Int): Int {
        if (maxWidth == lastWidth) return height
        lastWidth = maxWidth
        if (specs.isEmpty()) {
            runs = emptyList()
            height = 0
            return 0
        }
        val ls = layouts ?: specs.map {
            measurer.measure(text = it.text, style = style, softWrap = false, maxLines = 1)
        }.also { layouts = it }
        val spaceWidth = measurer.measure(text = " ", style = style, softWrap = false, maxLines = 1).size.width.toFloat()
        val lineHeight = ls.maxOf { it.size.height }.toFloat()

        // 先把“不能断开”的相邻字合成一组，再按组换行
        val groups = ArrayList<IntRange>()
        var start = 0
        for (i in specs.indices) {
            if (i == specs.lastIndex || canBreakAfter(specs, i)) {
                groups += start..i
                start = i + 1
            }
        }
        val out = ArrayList<WordRun>(specs.size)
        var x = 0f
        var row = 0
        val limit = maxWidth.toFloat()
        for (group in groups) {
            val groupWidth = group.sumOf { ls[it].size.width }.toFloat()
            if (x > 0f && x + groupWidth > limit) {
                row++
                x = 0f
            }
            for (i in group) {
                val w = ls[i].size.width.toFloat()
                out += WordRun(ls[i], x, row * lineHeight, w, specs[i].startMs, specs[i].endMs)
                x += w
            }
            if (specs[group.last].spaceAfter) x += spaceWidth
        }
        runs = out
        height = ceil((row + 1) * lineHeight).toInt()
        return height
    }

    /**
     * @param activeness 0..1：这一行当前有多“活跃”（由全局焦点动画给出）。非活跃行整行变暗，不读取播放进度。
     * @param dimAlpha 未唱到的字的亮度。
     */
    fun draw(
        scope: DrawScope,
        bright: Color,
        activeness: Float,
        dimAlpha: Float,
        positionMs: () -> Long,
    ) = with(scope) {
        val dim = bright.copy(alpha = bright.alpha * dimAlpha)
        if (activeness <= 0.002f) {
            runs.forEach { drawText(it.layout, color = dim, topLeft = Offset(it.x, it.y)) }
            return@with
        }
        val sung = lerp(dim, bright, activeness)
        val now = positionMs() + LYRIC_WORD_LEAD_MS
        val liftMax = 2.6.dp.toPx()
        val glowRadius = 15.dp.toPx()
        runs.forEach { run ->
            val duration = (run.endMs - run.startMs).coerceAtLeast(1L)
            val p = ((now - run.startMs).toFloat() / duration).coerceIn(0f, 1f)
            // 唱到的字轻轻上浮；整行失去焦点时一起落回
            val lift = -liftMax * smooth01(p) * activeness
            // 长音（≥1 秒）：唱的时候光晕渐强，唱完约 0.7 秒内淡出，同时微微放大
            var glow = 0f
            if (duration >= 1_000L && now >= run.startMs) {
                glow = if (now < run.endMs) smooth01(p) else (1f - (now - run.endMs) / 700f).coerceIn(0f, 1f)
                glow *= activeness
            }
            val grow = 1f + 0.05f * glow
            val shadow = if (glow > 0.02f) {
                Shadow(color = bright.copy(alpha = 0.55f * glow), offset = Offset.Zero, blurRadius = glowRadius * glow)
            } else null
            val topLeft = Offset(run.x, run.y)
            val pivot = Offset(run.x + run.width / 2f, run.y + run.layout.size.height / 2f)
            val transformed = lift != 0f || grow != 1f
            val drawWord: DrawScope.() -> Unit = {
                when {
                    p <= 0f -> drawText(run.layout, color = dim, topLeft = topLeft, shadow = shadow)
                    p >= 1f -> drawText(run.layout, color = sung, topLeft = topLeft, shadow = shadow)
                    else -> {
                        // 柔和的扫光边缘：左边已唱（亮），右边未唱（暗），中间渐变
                        val edge = (run.width * 0.55f).coerceAtLeast(10.dp.toPx())
                        val head = (run.width + edge) * p
                        val brush = Brush.horizontalGradient(
                            0f to sung, 1f to dim,
                            startX = head - edge, endX = head,
                        )
                        drawText(run.layout, brush = brush, topLeft = topLeft, shadow = shadow)
                    }
                }
            }
            if (transformed) {
                withTransform({
                    translate(0f, lift)
                    if (grow != 1f) scale(grow, grow, pivot)
                }) { drawWord() }
            } else {
                drawWord()
            }
        }
    }
}

/**
 * 逐字歌词行（Apple Music 的“逐字高亮”）。
 * [activeness]/[dimAlpha]/[smoothPos] 都是函数：只在绘制阶段读取，歌词列表不会因为播放进度重组。
 */
@Composable
internal fun WordSyncedText(
    line: LyricLine,
    nextLineStartMs: Long?,
    style: TextStyle,
    bright: Color,
    activeness: () -> Float,
    dimAlpha: () -> Float,
    smoothPos: () -> Long,
    modifier: Modifier = Modifier,
) {
    val measurer = rememberTextMeasurer()
    val specs = remember(line, nextLineStartMs) { buildWordSpecs(line, nextLineStartMs) }
    val block = remember(specs, style, measurer) { WordBlock(specs, style) }
    Spacer(
        modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val width = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
                val height = block.measure(measurer, width)
                val placeable = measurable.measure(Constraints.fixed(width, height))
                layout(width, height) { placeable.place(0, 0) }
            }
            .drawBehind { block.draw(this, bright, activeness(), dimAlpha(), smoothPos) }
    )
}

// ───────────────────────── 间奏圆点 ─────────────────────────

/**
 * 间奏呼吸小圆点：空档内依次点亮三个圆点并轻微“呼吸”；
 * 出现时占位高度用弹簧撑开，收起时提前一点点收回，保证下一句开始时布局已经稳定。
 */
@Composable
internal fun InterludeDots(
    index: Int,
    startMs: Long,
    endMs: Long,
    activeIndex: State<Int>,
    smoothPos: () -> Long,
    color: Color,
) {
    val show by remember(index, startMs, endMs) {
        derivedStateOf {
            val now = smoothPos()
            activeIndex.value == index && now >= startMs && now < endMs
        }
    }
    val full = 40.dp
    val height by animateDpAsState(
        targetValue = if (show) full else 0.dp,
        animationSpec = spring(dampingRatio = .85f, stiffness = Spring.StiffnessMediumLow),
        label = "interludeHeight",
    )
    if (height < .5.dp) return
    Canvas(Modifier.fillMaxWidth().height(height).clipToBounds()) {
        val now = smoothPos()
        val span = (endMs - startMs).coerceAtLeast(1L)
        val p = ((now - startMs).toFloat() / span).coerceIn(0f, 1f)
        val appear = (height.toPx() / full.toPx()).coerceIn(0f, 1f)
        // 结尾 0.6 秒整体略微缩小，给下一句让位
        val tail = ((endMs - now) / 600f).coerceIn(0f, 1f)
        val breath = 1f + .10f * sin(now / 1000f * (2f * PI.toFloat() / 3f))
        val scale = appear * (.7f + .3f * tail) * breath
        val r = 6.dp.toPx()
        val gap = 22.dp.toPx()
        val cy = size.height / 2f
        val centerX = 10.dp.toPx() + r + gap
        for (k in 0..2) {
            val lit = (p * 3f - k).coerceIn(0f, 1f)
            drawCircle(
                color = color.copy(alpha = (.30f + .70f * lit) * appear * tail),
                radius = r * scale,
                center = Offset(centerX + (k - 1) * gap * scale, cy),
            )
        }
    }
}
