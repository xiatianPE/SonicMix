package com.sonicmix.library

/**
 * 去掉歌词开头/结尾的「作词 / 作曲 / 编曲 / 制作人…」等制作信息行，让歌词直接从第一句真正的歌词开始。
 *
 * 判定分两层：
 *  1. 关键词行：以“作词 / 制作人 / 混音师 / Lyrics by …”开头并带冒号的行；
 *  2. 结构行：开头 / 结尾连续两行以上都是“短标题 + 冒号 + 内容”（比如不认识的“音乐监制：xxx”），
 *     男 / 女 / 合 这类对唱标记除外。
 * 只处理开头和结尾连续的一段，歌词中间不动；过滤后一行不剩就原样返回。
 */
internal object LyricsCreditFilter {
    // 单字关键词：必须紧跟冒号（避免“曲终人散：”这类误伤）
    private const val SINGLE_KEYS = "词|詞|曲|鼓|贝斯|吉他"

    // 多字关键词：后面允许跟几个字再接冒号（录音师、混音/母带、吉他手、制作人/Producer …）
    private const val MULTI_KEYS =
        "作词|作詞|作曲|词曲|詞曲|编曲|編曲|编写|填词|填詞|谱曲|譜曲|改编|" +
            "制作人|製作人|制作|製作|监制|監製|总监制|出品|发行|發行|企划|企劃|策划|策劃|统筹|統籌|执行|執行|" +
            "混音|混缩|混縮|母带|母帶|录音|錄音|缩混|后期|後期|音响|音效|" +
            "和声|和聲|合声|和音|人声|人聲|配唱|演唱|原唱|翻唱|主唱|" +
            "吉他|贝斯|贝司|鼓|架子鼓|弦乐|弦樂|钢琴|鋼琴|键盘|鍵盤|萨克斯|小提琴|大提琴|笛|口琴|打击乐|programming|" +
            "歌手|艺人|藝人|艺术家|歌名|歌曲名|曲名|歌曲|专辑|專輯|年份|封面|文案|设计|設計|海报|营销|宣传|推广|经纪|商务|" +
            "OP|SP|ISRC|版权|版權|发行公司|出品公司|音乐总监|音樂總監|音乐制作|音樂製作|" +
            "歌词|歌詞|翻译|翻譯|译者|譯者|校对|校對|" +
            "Lyrics?|Lyricist|Words|Composer|Composed|Compose|Music|Arrang\\w*|Produc\\w*|Written|Writer|Songwriter|" +
            "Mix(?:ed|ing)?|Master(?:ed|ing)?|Record(?:ed|ing)?|Engineer\\w*|Vocals?|Guitars?|Bass|Drums?|Piano|Keyboards?|" +
            "Strings|Backing|Publisher|Publishing|Label|Release|Copyright|Executive|Co-?Producer|" +
            "Title|Artist|Album|Singer|Translat\\w*|Director|Studio|Cover|Design|Credits?"

    private val SINGLE = Regex("^[\\[(（【]?\\s*(?:$SINGLE_KEYS)\\s*[\\])）】]?\\s*:", RegexOption.IGNORE_CASE)
    private val MULTI = Regex("^[\\[(（【]?\\s*(?:$MULTI_KEYS)[^:]{0,10}:", RegexOption.IGNORE_CASE)
    // “Lyrics by xxx”、“Produced by xxx” 这类没有冒号的英文写法
    private val BY_FORM = Regex(
        "^(?:Lyrics?|Music|Composed|Written|Arranged|Produced|Mixed|Mastered|Recorded|Words|Engineered|Translated|Published)\\s+(?:by|and|&)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val LEGAL = Regex(
        "(?:未经|未經).*(?:许可|許可|授权|授權)|(?:享有|拥有|擁有).*(?:著作权|版权|著作權|版權)|版权所有|版權所有|" +
            "^(?:copyright|©|℗)|all rights reserved|unauthorized",
        RegexOption.IGNORE_CASE,
    )
    // 标题行：“歌名 - 歌手”
    private val TITLE_LIKE = Regex("^.{1,50}\\s[-–—]\\s.{1,50}$")
    // 结构行：短标题 + 冒号 + 内容
    private val STRUCTURAL = Regex("^([\\p{L}\\p{N}/·&.\\- ]{1,16}):\\s*\\S.*$")
    private val SPEAKER_LABELS = setOf(
        "男", "女", "合", "男声", "女声", "合唱", "男1", "女1", "男2", "女2", "all", "both", "male", "female",
        "chorus", "rap", "verse", "hook", "intro", "outro", "bridge", "pre-chorus", "a", "b", "间奏", "前奏", "尾奏",
    )

    private const val HEAD_SCAN = 30
    private const val TAIL_SCAN = 20
    private const val MAX_META_LENGTH = 100

    /** 全角冒号 / 不换行空格 / 全角空格 / 零宽字符 都统一掉，否则正则里的 \s 和 ':' 会漏掉它们。 */
    private fun normalize(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (c in raw) {
            when (c) {
                '：', '∶', '﹕', '︰', 'ː' -> sb.append(':')
                '\u00A0', '\u3000', '\u2002', '\u2003', '\u2009', '\u202F', '\u205F' -> sb.append(' ')
                '\u200B', '\u200C', '\u200D', '\uFEFF', '\u2060' -> Unit
                else -> sb.append(c)
            }
        }
        return sb.toString().trim()
    }

    private fun isStrong(text: String): Boolean {
        val t = normalize(text)
        if (t.isEmpty() || t.length > MAX_META_LENGTH) return false
        return SINGLE.containsMatchIn(t) || MULTI.containsMatchIn(t) || BY_FORM.containsMatchIn(t) || LEGAL.containsMatchIn(t)
    }

    private fun isWeak(text: String): Boolean {
        val t = normalize(text)
        if (t.isEmpty() || t.length > MAX_META_LENGTH) return false
        val key = STRUCTURAL.matchEntire(t)?.groupValues?.get(1)?.trim()?.lowercase() ?: return false
        return key !in SPEAKER_LABELS
    }

    /** 没有任何文字内容的行（只有标点 / 分隔线），夹在制作信息里时一起去掉。 */
    private fun isJunk(text: String): Boolean {
        val t = normalize(text)
        return t.isEmpty() || t.none { it.isLetterOrDigit() }
    }

    private fun isTitleLike(text: String): Boolean = TITLE_LIKE.matches(normalize(text))

    fun strip(result: LyricsResult): LyricsResult {
        val lines = result.lines
        if (lines.size < 3) return result
        val n = lines.size
        val strong = BooleanArray(n) { isStrong(lines[it].originalText) }
        val weak = BooleanArray(n) { !strong[it] && isWeak(lines[it].originalText) }
        // 结构行只有在“紧挨着另一条制作信息”时才算，单独一行 “xxx: yyy” 可能就是歌词
        fun metaAt(i: Int, from: Int, to: Int): Boolean {
            if (i !in from until to) return false
            if (strong[i]) return true
            if (!weak[i]) return false
            return (i + 1 < to && (strong[i + 1] || weak[i + 1])) || (i - 1 >= from && (strong[i - 1] || weak[i - 1]))
        }

        // 开头：连续的制作信息；最前面几行里允许夹着“歌名 - 歌手”标题行和纯符号行
        var headEnd = 0
        var i = 0
        val headLimit = minOf(n, HEAD_SCAN)
        while (i < headLimit) {
            val text = lines[i].originalText
            if (metaAt(i, 0, headLimit)) headEnd = i + 1
            else if (isJunk(text) && headEnd > 0) headEnd = i + 1
            else if (i < 3 && (isTitleLike(text) || isJunk(text))) Unit
            else break
            i++
        }

        // 结尾：连续的制作信息 / 版权声明
        val tailLimitStart = maxOf(headEnd, n - TAIL_SCAN)
        var tailStart = n
        var j = n - 1
        while (j >= tailLimitStart) {
            if (metaAt(j, tailLimitStart, n) || (isJunk(lines[j].originalText) && tailStart < n)) tailStart = j else break
            j--
        }

        if (headEnd == 0 && tailStart == n) return result
        val kept = lines.subList(headEnd, tailStart)
        if (kept.isEmpty()) return result
        com.sonicmix.AppLog.i("歌词", "已跳过制作信息：开头 $headEnd 行，结尾 ${n - tailStart} 行")
        return result.copy(lines = kept.toList())
    }
}
