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
import androidx.compose.ui.graphics.drawscope.clipRect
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
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sin

// ───────────────────────── 逐字歌词 ─────────────────────────

/** 一个字（或音节）：文字、起止时间、后面有没有空格。 */
private class WordSpec(val text: String, val startMs: Long, val endMs: Long, val spaceAfter: Boolean)

/** 长音字拆成单个字符，各自独立做“波浪式”上浮 + 光晕（Apple Music 的长音强调）。 */
private class CharRun(val layout: TextLayoutResult, val x: Float, val index: Int)

private class WordRun(
    val layout: TextLayoutResult,
    val x: Float,
    val y: Float,
    val width: Float,
    val startMs: Long,
    val endMs: Long,
    val chars: List<CharRun>? = null,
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
    "、。，．,.！？!?：；:;…‥・）)]｝}」』】〕〉》〗”’々ーゝゞヽヾ〜～" +
        "ぁぃぅぇぉっゃゅょゎァィゥェォッャュョヮヵヶ"

/** 不能出现在行尾的字符（开括号、开引号）。 */
private const val LINE_END_FORBIDDEN = "（([｛{「『【〔〈《〖“‘"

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
 *  - 长音：拆成单个字符，光晕和放大像波浪一样依次扫过，唱完后慢慢收回；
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
                val chars = buildChars(measurer, specs[i].text, ls[i])
                out += WordRun(ls[i], x, row * lineHeight, w, specs[i].startMs, specs[i].endMs, chars)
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
                    out[k] = WordRun(o.layout, o.x + shift, o.y, o.width, o.startMs, o.endMs, o.chars)
                }
            }
        }
        runs = out
        height = ceil((row + 1) * lineHeight).toInt()
        return height
    }

    private fun buildChars(measurer: TextMeasurer, text: String, whole: TextLayoutResult): List<CharRun> {
        val result = ArrayList<CharRun>(text.length)
        for (i in text.indices) {
            val c = text[i]
            if (c.isWhitespace()) continue
            // 用整词布局里的位置，保留字距调整；单字再各自测量用来绘制
            val cx = whole.getHorizontalPosition(i, usePrimaryDirection = true)
            val layout = measurer.measure(text = c.toString(), style = style, softWrap = false, maxLines = 1)
            result += CharRun(layout, cx, result.size)
        }
        return result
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
        timeBoost: Boolean = false,
    ) = with(scope) {
        val dim = bright.copy(alpha = bright.alpha * dimAlpha)
        // 远离焦点的行（activeness≈0 且不是当前行）完全不读取播放进度：它们静止不动，不需要每帧重绘
        if (activeness <= 0.002f && !timeBoost && !singleRow) {
            runs.forEach { drawText(it.layout, color = dim, topLeft = Offset(it.x, it.y)) }
            return@with
        }
        val now = positionMs() + LYRIC_WORD_LEAD_MS
        // 焦点动画（弹簧）比歌词时间慢半拍：新一行刚开唱时 activeness 还在 0 附近，第一个字会“唱了却不亮”。
        // 所以再按这一行自己的时间算一个“正在唱”的强度，取两者较大值：开唱前 80ms 起快速点亮，唱完后 300ms 内退回。
        var act = activeness
        if (runs.isNotEmpty() && !singleRow && timeBoost) {
            val lineStart = runs.first().startMs
            val lineEnd = runs.last().endMs
            val boost = smooth01((now - (lineStart - 80L)) / 160f) * (1f - smooth01((now - lineEnd) / 300f))
            if (boost > act) act = boost
        }
        if (singleRow && overflows && act <= 0.002f) scrollX = 0f
        if (act <= 0.002f) {
            runs.forEach { drawText(it.layout, color = dim, topLeft = Offset(it.x, it.y)) }
            return@with
        }
        val activeness = act
        val sung = lerp(dim, bright, activeness)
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
            // 悬浮采用“抬起—短暂停留—柔和落回”的包络，而不是每个字一路升高后突然换下一个字。
            // 这样相邻字的动作有重叠，整行仍保持稳定基线，不会出现阶梯式跳动。
            // 提前轻轻抬起、跨越相邻字的交接区、唱完后再缓慢落下。
            // 用绝对播放时间计算，下一字会在开唱前接上动作，避免每个字之间出现“顿一下”。
            val liftIn = smooth01((now - (run.startMs - 90L)).toFloat() / 220f)
            val liftOut = 1f - smooth01((now - (run.endMs + 120L)).toFloat() / 240f)
            val liftEnvelope = liftIn * liftOut
            val lift = -liftMax * liftEnvelope * activeness
            // 扫光边缘宽度跟字宽成比例，并使用更柔和的过渡区，避免灰白交界像逐字切换一样生硬。
            val edgeMax = maxOf(run.layout.size.height * 0.34f, 7.dp.toPx())
            val edge = (run.width * 0.38f).coerceIn(6.dp.toPx(), edgeMax)

            val chars = run.chars
            if (chars != null &&
                duration >= LYRIC_EMPHASIS_MIN_MS && chars.size in 1..LYRIC_EMPHASIS_MAX_CHARS
            ) {
                // 每个真正的长音都能触发强调，不再只给整行最后一个词特殊动画。
                drawEmphasizedWord(run, chars, now, bright, dim, sung, activeness, p, duration, edge, lift, glowRadius)
            } else if (chars != null) {
                // 连续扫光：每帧直接用原始单词进度定位扫光头，字符颜色按横向距离连续插值。
                // 扫光头从 -soft/2 走到 width+soft/2：p=0 时一个字都不亮，p=1 时整词刚好全亮。
                // （以前扫光头只走 0..width，单字词开唱前就已亮约 10%，唱完只亮到约 90%，
                //   和实际演唱对不上。）
                val soft = (chars.maxOf { it.layout.size.width.toFloat() } * 1.6f).coerceAtLeast(4.dp.toPx())
                val head = -soft * 0.5f + (run.width + soft) * p
                val preSung = dim
                chars.forEach { ch ->
                    val charWidth = ch.layout.size.width.toFloat().coerceAtLeast(1f)
                    val charCenter = ch.x + charWidth * 0.5f
                    val progress = if (p <= 0f) 0f else if (p >= 1f) 1f
                    else ((head - charCenter) / soft + 0.5f).coerceIn(0f, 1f)
                    val eased = smooth01(progress)
                    val baseColor = lerp(preSung, sung, eased)
                    // 扫光头带一层很轻的亮度峰值，让颜色过渡不再像一格一格点亮。
                    val headSheen = (1f - abs(head - charCenter) / (soft * 0.72f)).coerceIn(0f, 1f)
                    val color = lerp(baseColor, bright, headSheen * 0.16f * activeness)
                    drawText(
                        ch.layout,
                        color = color,
                        topLeft = Offset(run.x + ch.x, run.y + lift),
                    )
                }
            } else {
                drawText(run.layout, color = if (p >= 1f) sung else dim, topLeft = Offset(run.x, run.y + lift))
            }
        }
    }

    /**
     * 长音：整词共用一条扫光，但每个字符各自有一个“波峰”——
     * 波峰扫到时该字符上浮、放大、发光，扫过后约 0.8 秒内慢慢收回。
     */
    private fun DrawScope.drawEmphasizedWord(
        run: WordRun,
        chars: List<CharRun>,
        now: Long,
        bright: Color,
        dim: Color,
        sung: Color,
        activeness: Float,
        p: Float,
        duration: Long,
        edge: Float,
        wordLift: Float,
        glowRadius: Float,
    ) {
        val total = run.width + edge
        chars.forEach { ch ->
            // 颜色、悬浮和光晕共用同一个字符局部进度，避免扫光结束后才整词跳白。
            // local 到达 1 后颜色立即保持亮色；悬浮波峰则自然回落，形成连续的逐字接力。
            val cw = ch.layout.size.width.toFloat().coerceAtLeast(1f)
            val pStart = (ch.x + edge * 0.5f) / total
            val pEnd = (ch.x + cw + edge * 0.5f) / total
            val localRaw = (p - pStart) / (pEnd - pStart).coerceAtLeast(0.0001f)
            val local = localRaw.coerceIn(0f, 1f)
            val passed = smooth01(local)
            // 字符动画有严格的时间边界：[当前字开始, 下一个字开始)。
            // 一旦播放时间越过本字区间，立即清零辉光/抬升/放大，不允许呼吸尾波延续到下一个字。
            val inCharacterWindow = localRaw >= 0f && localRaw < 1f
            val sweepPulse = if (inCharacterWindow) {
                sin(PI.toFloat() * local).coerceAtLeast(0f)
            } else 0f
            val elapsed = (now - run.startMs).toFloat()
            // 长音时长只改变当前字符动画的节奏，不额外叠加独立呼吸波，
            // 避免字符时间窗结束后仍有残留动画。
            val styleGain = when {
                duration < 1_800L -> 1f
                duration < 2_800L -> 0.90f + 0.10f * (0.5f + 0.5f * sin(
                    elapsed / duration.toFloat() * PI.toFloat() * 2f
                ))
                else -> 0.82f + 0.18f * (0.5f + 0.5f * sin(
                    elapsed / duration.toFloat() * (PI.toFloat() * 3f) - PI.toFloat() / 2f
                ))
            }
            val glow = sweepPulse * styleGain * activeness
            val extraLift = -LYRIC_EMPHASIS_LIFT_DP.dp.toPx() * glow
            val grow = 1f + (if (duration >= 1_800L) 0.065f else 0.045f) * glow
            val color = lerp(dim, sung, passed)
            // 两层不同半径的辉光：近处形成清晰柔亮的核心，外层只提供轻薄光晕。
            // 每帧只画当前状态，不保留历史帧，避免拖尾和残影。
            val outerShadow = if (glow > 0.015f) Shadow(
                color = bright.copy(alpha = 0.28f * glow),
                offset = Offset.Zero,
                blurRadius = glowRadius * 1.35f * glow,
            ) else null
            val innerShadow = if (glow > 0.015f) Shadow(
                color = bright.copy(alpha = 0.48f * glow),
                offset = Offset.Zero,
                blurRadius = glowRadius * 0.48f * glow,
            ) else null
            val topLeft = Offset(run.x + ch.x, run.y)
            val charWidth = cw
            val pivot = Offset(topLeft.x + charWidth / 2f, topLeft.y + ch.layout.size.height / 2f)
            // 给辉光留出绘制空间，避免旧的紧贴字框裁切产生断边；不保留任何上一帧内容。
            clipRect(
                left = topLeft.x - glowRadius,
                top = topLeft.y - glowRadius,
                right = topLeft.x + charWidth + glowRadius,
                bottom = topLeft.y + ch.layout.size.height + glowRadius,
            ) {
                withTransform({
                    translate(0f, wordLift + extraLift)
                    if (grow != 1f) scale(grow, grow, pivot)
                }) {
                    if (outerShadow != null) drawText(ch.layout, color = color, topLeft = topLeft, shadow = outerShadow)
                    if (innerShadow != null) drawText(ch.layout, color = color, topLeft = topLeft, shadow = innerShadow)
                    drawText(ch.layout, color = color, topLeft = topLeft)
                }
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
    alignEnd: Boolean = false,
    /** 这一行是不是“当前行”：是的话按自己的时间提前点亮（不等焦点弹簧）。 */
    isCurrent: () -> Boolean = { false },
) {
    val measurer = rememberTextMeasurer()
    val specs = remember(line, nextLineStartMs) { buildWordSpecs(line, nextLineStartMs) }
    val block = remember(specs, style, measurer, alignEnd) { WordBlock(specs, style, alignEnd, singleRow = false) }
    Spacer(
        modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val width = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
                val height = block.measure(measurer, width)
                val placeable = measurable.measure(Constraints.fixed(width, height))
                layout(width, height) { placeable.place(0, 0) }
            }
            .drawBehind { block.draw(this, bright, activeness(), dimAlpha(), smoothPos, isCurrent()) }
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
                val placeable = measurable.measure(Constraints.fixed(width, height))
                layout(width, height) { placeable.place(0, 0) }
            }
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                if (block.overflows) {
                    // 两端渐隐：左边只有已经滚动过才淡，右边在还有内容没显示完时淡
                    val fade = 18.dp.toPx().coerceAtMost(size.width / 4f)
                    val left = (block.scrollOffset / fade).coerceIn(0f, 1f)
                    val rightRemain = block.contentWidth - block.scrollOffset - size.width
                    val right = (rightRemain / fade).coerceIn(0f, 1f)
                    val f = fade / size.width
                    drawRect(
                        brush = Brush.horizontalGradient(
                            0f to Color.Black.copy(alpha = 1f - left),
                            f to Color.Black,
                            (1f - f) to Color.Black,
                            1f to Color.Black.copy(alpha = 1f - right),
                        ),
                        blendMode = BlendMode.DstIn,
                    )
                }
            }
            .drawBehind {
                // 每帧重绘：读取平滑进度即可订阅帧更新
                block.draw(this, bright, 1f, dimAlpha, smoothPos)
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
