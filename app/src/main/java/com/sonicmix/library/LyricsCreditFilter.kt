package com.sonicmix.library

/**
 * 去掉歌词开头/结尾的「作词 / 作曲 / 编曲 / 制作人…」等制作信息行，让歌词直接从第一句真正的歌词开始。
 *
 * 只处理开头和结尾连续的那一段，歌词中间的内容一律不动；
 * 如果过滤后一行都不剩，就原样返回，避免误删。
 */
internal object LyricsCreditFilter {
    private const val KEYS =
        "作词|作詞|词|詞|作曲|曲|词曲|詞曲|编曲|編曲|编写|制作人|製作人|制作|製作|监制|監製|总监制|" +
            "混音|混缩|混音师|母带|母帶|录音|錄音|录音室|和声|和聲|合声|吉他|吉他手|贝斯|贝司|鼓|架子鼓|弦乐|钢琴|键盘|" +
            "歌手|演唱|原唱|翻唱|配唱|策划|企划|企劃|出品|出品人|发行|發行|OP|SP|ISRC|封面|文案|统筹|統籌|" +
            "人声|人聲|音乐制作|音樂製作|音乐总监|制作公司|版权|版權|" +
            "Lyrics?|Lyricist|Words|Composer|Composed|Music|Arranger|Arrangement|Arranged|" +
            "Producer|Produced|Production|Written|Writer|Songwriter|Mix|Mixed|Mixing|Mastered|Mastering|Master|" +
            "Recorded|Recording|Engineer|Engineered|Vocals?|Guitars?|Bass|Drums|Piano|Keyboards?|Strings|" +
            "Backing Vocals?|Publisher|Label|Release|Copyright|Executive Producer|Co-?Producer"

    // “作词 : xxx”、“作词：xxx”、“[作词] xxx”这类；要求后面有冒号
    private val KEY_COLON = Regex("^[\\[\\(（【]?\\s*(?:$KEYS)\\s*[\\]\\)）】]?\\s*[:：]", RegexOption.IGNORE_CASE)
    // “Lyrics by xxx”、“Produced by xxx” 这类没有冒号的英文写法
    private val BY_FORM = Regex(
        "^(?:Lyrics?|Music|Composed|Written|Arranged|Produced|Mixed|Mastered|Recorded|Words|Engineered)\\s+by\\b",
        RegexOption.IGNORE_CASE,
    )
    private val LEGAL = Regex("^(?:未经|未經).*(?:许可|許可|授权|授權).*(?:不得|禁止)")
    // 标题行：“歌名 - 歌手”
    private val TITLE_LIKE = Regex("^.{1,50}\\s[-–—]\\s.{1,50}$")

    private const val HEAD_SCAN = 25
    private const val TAIL_SCAN = 15
    private const val MAX_META_LENGTH = 90

    private fun isMeta(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > MAX_META_LENGTH) return false
        return KEY_COLON.containsMatchIn(t) || BY_FORM.containsMatchIn(t) || LEGAL.containsMatchIn(t)
    }

    fun strip(result: LyricsResult): LyricsResult {
        val lines = result.lines
        if (lines.size < 3) return result

        // 开头：连续的制作信息；最前面最多 3 行里允许夹着“歌名 - 歌手”标题行
        var headEnd = 0
        var i = 0
        while (i < lines.size && i < HEAD_SCAN) {
            val text = lines[i].originalText
            if (isMeta(text)) headEnd = i + 1
            else if (i < 3 && TITLE_LIKE.matches(text.trim())) Unit
            else break
            i++
        }

        // 结尾：连续的制作信息 / 版权声明
        var tailStart = lines.size
        var j = lines.lastIndex
        while (j >= headEnd && lines.lastIndex - j < TAIL_SCAN && isMeta(lines[j].originalText)) {
            tailStart = j
            j--
        }

        if (headEnd == 0 && tailStart == lines.size) return result
        val kept = lines.subList(headEnd, tailStart)
        if (kept.isEmpty()) return result
        return result.copy(lines = kept.toList())
    }
}
