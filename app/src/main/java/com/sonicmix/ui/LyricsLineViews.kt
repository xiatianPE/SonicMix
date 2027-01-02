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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.sonicmix.library.LyricLine
import kotlin.math.PI
import kotlin.math.abs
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
            // 文件没给时长：只是估算，取 900ms（低于长音阈值），免得每行末尾都被当成长音
            else -> minOf(nextLineStartMs ?: Long.MAX_VALUE, w.timeMs + 900L)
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
    if (a.spaceAfter) return true
    if (isLatinWordChar(a.text.last()) && isLatinWordChar(b.text.first())) return false
    // 日文 / 中文禁则：标点、长音符、小假名不能出现在行首；开括号、开引号不能出现在行尾
    if (b.text.first() in LINE_START_FORBIDDEN) return false
    if (a.text.last() in LINE_END_FORBIDDEN) return false
    return true
}

/** 不能出现在行首的字符（句读、闭括号、长音符“ー”、小假名、促音等）。 */
private const val LINE_START_FORBIDDEN =
    "、。，．,.！？!?：；:;…‥・）)]］｝}」』】〕〉》〗”’々ーゝゞヽヾ〜～" +
        "ぁぃぅぇぉっゃゅょゎァィゥェォッャュョヮヵヶ"

/** 不能出现在行尾的字符（开括号、开引号）。 */
private const val LINE_END_FORBIDDEN = "（(［[｛{「『【〔〈《〖“‘"

/** 一行自己的演唱区间。取所有字的最早起点和最晚终点：和声（x-bg）并在同一行，字的顺序不一定按时间排。 */
internal fun lyricSingingSpan(line: LyricLine, nextLineStartMs: Long?): LongRange {
    val specs = buildWordSpecs(line, nextLineStartMs)
    if (specs.isEmpty()) return LongRange.EMPTY
    return specs.minOf { it.startMs }..specs.maxOf { it.endMs }
}

/** 0..1：按行自己的时间算“正在唱”的强度。开唱前 80ms 起点亮，唱完后 300ms 内退回。 */
internal fun lyricSingingAmount(nowMs: Long, span: LongRange): Float =
    if (span.isEmpty()) 0f
    else smooth01((nowMs - (span.first - 80L)) / 160f) * (1f - smooth01((nowMs - span.last) / 300f))

private val GLOW_BLEED = 20.dp

private fun easeOutCubic(x: Float): Float {
    val t = 1f - x.coerceIn(0f, 1f)
    return 1f - t * t * t
}

/**
 * 逐字行的排版与绘制。
 *
 * 每个字只测量一次，整行画在一个 Canvas 上，每帧只做 drawText，不产生额外的 Composable / 离屏图层。
 *
 * 动画（对标 Apple Music）：
 *  - 扫光：每个字内部从左到右柔和渐变，边缘宽度跟字号相关而不是跟字宽相关，短字也不会“一闪而过”；
 *  - 上浮：按时间（而不是字长）做 ease-out，字一开唱就缓缓抬起，并保持到整行失焦后一起落回；
 *  - 长音：和普通字同一套扫光，整词叠一层缓起缓落的微光；
 *  - 对唱：第二位歌手整行靠右；
 *  - 单行模式（播放页预览）：不换行，跟着正在唱的字横向滚动。
 */
private class WordBlock(
    private val specs: List<WordSpec>,
    private val style: TextStyle,
    private val alignEnd: Boolean,
    private val singleRow: Boolean,
) {
    private var layouts: List<TextLayoutResult>? = null
    private val span: LongRange =
        if (specs.isEmpty()) LongRange.EMPTY else specs.minOf { it.startMs }..specs.maxOf { it.endMs }
    private var lastWidth = -1
    var runs: List<WordRun> = emptyList()
        private set
    var height: Int = 0
        private set
    /** 单行模式下整行内容的总宽度（用于横向滚动）。 */
    var contentWidth: Float = 0f
        private set
    private var viewportWidth: Float = 0f
    private var scrollX: Float = 0f

    /** 单行模式：内容是否比可视宽度长（需要滚动并做边缘渐隐）。 */
    val overflows: Boolean get() = singleRow && contentWidth > viewportWidth + 1f
    val scrollOffset: Float get() = scrollX

    fun measure(measurer: TextMeasurer, maxWidth: Int): Int {
        if (maxWidth == lastWidth) return height
        lastWidth = maxWidth
        viewportWidth = maxWidth.toFloat()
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
        val rowStart = ArrayList<Int>()   // 每一行第一个 run 在 out 里的下标
        val rowWidth = ArrayList<Float>() // 每一行实际内容宽度（不含行尾空格）
        var x = 0f
        var row = 0
        var lastRight = 0f
        val limit = maxWidth.toFloat()
        rowStart += 0
        for (group in groups) {
            val groupWidth = group.sumOf { ls[it].size.width }.toFloat()
            if (!singleRow && x > 0f && x + groupWidth > limit) {
                rowWidth += lastRight
                row++
                rowStart += out.size
                x = 0f
            }
            for (i in group) {
                val w = ls[i].size.width.toFloat()
                out += WordRun(ls[i], x, row * lineHeight, w, specs[i].startMs, specs[i].endMs)
                x += w
                lastRight = x
            }
            if (specs[group.last].spaceAfter) x += spaceWidth
        }
        rowWidth += lastRight
        contentWidth = rowWidth.maxOrNull() ?: 0f

        // 对唱：右对齐。每一行单独算偏移
        if (alignEnd && !singleRow) {
            for (r in rowStart.indices) {
                val from = rowStart[r]
                val to = if (r + 1 < rowStart.size) rowStart[r + 1] else out.size
                val shift = (limit - rowWidth[r]).coerceAtLeast(0f)
                for (k in from until to) {
                    val o = out[k]
                    out[k] = WordRun(o.layout, o.x + shift, o.y, o.width, o.startMs, o.endMs)
                }
            }
        }
        runs = out
        height = ceil((row + 1) * lineHeight).toInt()
        return height
    }

    /**
     * @param activeness 0..1：这一行当前有多“活跃”（由全局焦点动画给出）。非活跃行整行变暗。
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
        val now = positionMs() + LYRIC_WORD_LEAD_MS
        // 扫光只看这一行自己的逐字时间，和它是不是“当前行”无关（前后句重叠时两行一起扫）。
        // 焦点动画（弹簧）比歌词时间慢半拍，所以取两者较大值。
        val singing = if (singleRow) 0f else lyricSingingAmount(now, span)
        val act = maxOf(activeness, singing)
        if (singleRow && overflows && act <= 0.002f) scrollX = 0f
        if (act <= 0.002f) {
            runs.forEach { drawText(it.layout, color = dim, topLeft = Offset(it.x, it.y), shadow = Shadow.None) }
            return@with
        }
        val activeness = act
        val sung = Color.White // 已唱区域固定纯白，和未唱部分拉开对比；activeness 只控制动画强度
        val liftMax = LYRIC_WORD_LIFT_DP.dp.toPx()
        val glowRadius = 16.dp.toPx()

        if (singleRow && overflows) updateScroll(now)
        val scrolled = singleRow && overflows && scrollX != 0f
        if (scrolled) {
            withTransform({ translate(-scrollX, 0f) }) { drawRuns(now, bright, dim, sung, activeness, liftMax, glowRadius) }
        } else {
            drawRuns(now, bright, dim, sung, activeness, liftMax, glowRadius)
        }
    }

    /** 单行模式：让正在唱的字停在可视区域约 55% 处，缓动跟随。 */
    private fun updateScroll(now: Long) {
        var target = 0f
        for (run in runs) {
            if (now < run.startMs) break
            val p = ((now - run.startMs).toFloat() / (run.endMs - run.startMs).coerceAtLeast(1L)).coerceIn(0f, 1f)
            target = run.x + run.width * p
        }
        val maxScroll = (contentWidth - viewportWidth).coerceAtLeast(0f)
        val desired = (target - viewportWidth * 0.55f).coerceIn(0f, maxScroll)
        scrollX += (desired - scrollX) * 0.14f
        if (abs(desired - scrollX) < 0.3f) scrollX = desired
    }

    private fun DrawScope.drawRuns(
        now: Long,
        bright: Color,
        dim: Color,
        sung: Color,
        activeness: Float,
        liftMax: Float,
        glowRadius: Float,
    ) {
        runs.forEach { run ->
            val duration = (run.endMs - run.startMs).coerceAtLeast(1L)
            val p = ((now - run.startMs).toFloat() / duration).coerceIn(0f, 1f)
            // 上浮幅度很小、时间拉长并提前起步，相邻的字高度连续过渡，整行不会一格一格地断开
            val rise = smooth01((now - (run.startMs - 250L)).toFloat() / maxOf(duration, 1_000L))
            val lift = -liftMax * rise * activeness
            // 扫光的羽化宽度只跟字号有关，长短字的边缘观感一致。
            val edge = run.layout.size.height * 0.55f
            // 长音和普通字走同一套扫光，只额外叠一层缓起缓落的微光
            var shadow = Shadow.None
            if (duration >= LYRIC_EMPHASIS_MIN_MS) {
                val fadeIn = smooth01((now - run.startMs).toFloat() / (duration * 0.5f))
                val fadeOut = 1f - smooth01((now - (run.endMs - 200L)).toFloat() / LYRIC_EMPHASIS_FADE_MS)
                val glow = fadeIn * fadeOut * activeness * smooth01(p * 1.5f)
                if (glow > 0.01f) shadow = Shadow(
                    color = Color.White.copy(alpha = 0.3f * glow),
                    offset = Offset.Zero,
                    blurRadius = (glowRadius * glow).coerceAtLeast(1f),
                )
            }
            drawSwept(run.layout, Offset(run.x, run.y + lift), p * (run.width + edge), edge, dim, sung, shadow)
        }
    }

    /** 整词一次绘制，亮暗交界是一条连续的羽化渐变；[head] 是渐变右端相对文字左边缘的位置。 */
    private fun DrawScope.drawSwept(
        layout: TextLayoutResult,
        topLeft: Offset,
        head: Float,
        edge: Float,
        dim: Color,
        sung: Color,
        // 不能传 null：布局的画笔会保留上一次的阴影
        shadow: Shadow,
    ) {
        drawText(
            layout,
            brush = Brush.horizontalGradient(listOf(sung, dim), startX = head - edge, endX = head),
            topLeft = topLeft,
            // 必须显式给 alpha：同一个布局的画笔会保留上次 color = dim 画字时的透明度
            alpha = 1f,
            shadow = shadow,
        )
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
    alignEnd: Boolean = false,
) {
    val measurer = rememberTextMeasurer()
    val specs = remember(line, nextLineStartMs) { buildWordSpecs(line, nextLineStartMs) }
    val block = remember(specs, style, measurer, alignEnd) {
        WordBlock(specs, style.copy(fontWeight = FontWeight.ExtraBold), alignEnd, singleRow = false)
    }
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

/**
 * 播放页（迷你歌词）里的逐字单行：不换行，一句太长时跟着正在唱的字横向滚动，两端渐隐。
 * 始终处于“活跃”状态；换句时由外层的 AnimatedContent 负责淡入淡出。
 */
@Composable
internal fun WordSyncedPreview(
    line: LyricLine,
    nextLineStartMs: Long?,
    style: TextStyle,
    bright: Color,
    smoothPos: () -> Long,
    modifier: Modifier = Modifier,
    dimAlpha: Float = 0.38f,
) {
    val measurer = rememberTextMeasurer()
    val specs = remember(line, nextLineStartMs) { buildWordSpecs(line, nextLineStartMs) }
    val block = remember(specs, style, measurer) { WordBlock(specs, style, alignEnd = false, singleRow = true) }
    Spacer(
        modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val width = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
                val height = block.measure(measurer, width)
                val pad = GLOW_BLEED.roundToPx()
                val placeable = measurable.measure(Constraints.fixed(width + pad * 2, height + pad * 2))
                layout(width, height) { placeable.place(-pad, -pad) }
            }
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                if (block.overflows) {
                    // 两端渐隐：左边只有已经滚动过才淡，右边在还有内容没显示完时淡
                    val pad = GLOW_BLEED.roundToPx().toFloat()
                    val view = size.width - pad * 2
                    val fade = 18.dp.toPx().coerceAtMost(view / 4f)
                    val left = (block.scrollOffset / fade).coerceIn(0f, 1f)
                    val rightRemain = block.contentWidth - block.scrollOffset - view
                    val right = (rightRemain / fade).coerceIn(0f, 1f)
                    val f = fade / view
                    drawRect(
                        brush = Brush.horizontalGradient(
                            0f to Color.Black.copy(alpha = 1f - left),
                            f to Color.Black,
                            (1f - f) to Color.Black,
                            1f to Color.Black.copy(alpha = 1f - right),
                            startX = pad,
                            endX = pad + view,
                        ),
                        blendMode = BlendMode.DstIn,
                    )
                }
            }
            .drawBehind {
                // 每帧重绘：读取平滑进度即可订阅帧更新
                val pad = GLOW_BLEED.roundToPx().toFloat()
                translate(pad, pad) { block.draw(this, bright, 1f, dimAlpha, smoothPos) }
            }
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
    /** 下一句是不是右侧歌手（对唱）：是的话圆点靠右，提示“接下来轮到右边唱”。 */
    alignEnd: Boolean = false,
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
        val gap = 20.dp.toPx()
        val cy = size.height / 2f
        // 圆点组的左边缘和歌词文字的左边缘（对唱右侧则是右边缘）对齐，缩放 / 呼吸都以这条边为基准，
        // 不再向两边“漂”。以前整体多缩进了 10dp，看起来和歌词对不上。
        val groupW = (2f * gap + 2f * r) * scale
        val left = if (alignEnd) size.width - groupW else 0f
        for (k in 0..2) {
            val lit = (p * 3f - k).coerceIn(0f, 1f)
            drawCircle(
                color = color.copy(alpha = (.30f + .70f * lit) * appear * tail),
                radius = r * scale,
                center = Offset(left + (r + k * gap) * scale, cy),
            )
        }
    }
}
