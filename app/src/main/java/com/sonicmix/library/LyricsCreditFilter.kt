package com.sonicmix.library

/**
 * 去掉歌词开头/结尾的「作词 / 作曲 / 编曲 / 制作人 / 录音 / 混音 / 版权…」等制作信息，
 * 让歌词直接从第一句真正的歌词开始。
 *
 * 判定思路：
 *  1. 强匹配：冒号前的标签里含制作词（不论中英文、不论前后有没有别的字，如“音乐监制 Music Supervisor：”），
 *     或含 “xx by：”、“@”、“专辑 / 企划 / 版权” 等特征；
 *  2. 连续性：开头 / 结尾一旦碰到强匹配，就把紧跟着的“短标签：内容”、纯符号行一起跳过；
 *     中间夹一行看不出来的（比如换行的续行）只容忍一行，再遇到制作信息继续；
 *  3. 歌词中间的内容一律不动；过滤后一行都不剩就原样返回。
 */
internal object LyricsCreditFilter {
    // 中文制作词（子串匹配：标签里包含即可）
    private const val ZH_KEYS =
        "作词|作詞|作曲|词曲|詞曲|编曲|編曲|编写|編寫|填词|填詞|谱曲|譜曲|改编|改編|词|詞|曲|" +
            "制作|製作|监制|監製|总监|總監|出品|发行|發行|企划|企劃|策划|策劃|统筹|統籌|执行|執行|宣传|宣傳|推广|推廣|营销|營銷|项目|項目|" +
            "混音|混缩|混縮|母带|母帶|录音|錄音|缩混|后期|後期|音频|音頻|音效|音响|编程|編程|其余|" +
            "和声|和聲|合声|和音|人声|人聲|配唱|演唱|原唱|翻唱|主唱|伴唱|" +
            "吉他|贝斯|貝斯|贝司|鼓|架子鼓|弦乐|弦樂|钢琴|鋼琴|键盘|鍵盤|合成器|萨克斯|小提琴|大提琴|笛|口琴|打击乐|" +
            "歌手|艺人|藝人|艺术家|藝術家|歌名|歌曲|曲名|专辑|專輯|年份|封面|文案|设计|設計|海报|經紀|经纪|商务|" +
            "OP|SP|ISRC|版权|版權|著作|音乐总监|音樂總監|音乐制作|音樂製作|" +
            "歌词|歌詞|翻译|翻譯|译者|譯者|译配|校对|校對|审校|審校|" +
            "音源|制谱|製譜|视频|影像|鸣谢|鳴謝|特别鸣谢|感谢|感謝|工作室"

    // 英文制作词（子串匹配，大小写不敏感）
    private const val EN_KEYS =
        "Lyrics?|Lyricist|Words|Compos\\w*|Music|Arrang\\w*|Produc\\w*|Writ\\w*|Songwriter|" +
            "Mix\\w*|Master\\w*|Record\\w*|Engineer\\w*|Vocals?|Guitars?|Bass|Drums?|Piano|Keyboards?|" +
            "Strings|Horns?|Programm\\w*|Synth\\w*|Backing|Background|Chorus|Publish\\w*|Label|Release|Copyright|" +
            "Executive|Co-?Producer|Co-?Writer|Title|Artist|Album|Singer|Translat\\w*|Director|Supervis\\w*|" +
            "Studio|Cover|Design|Credits?|Thanks|Source|Original|Perform\\w*|Featuring|Feat\\.?|Contributor|" +
            "Coordinat\\w*|Distribut\\w*|Presented|A&R|Cooperat\\w*|Mastered|Mixed|Sound|Audio|Mastering"

    private val KEY_ANY = Regex("(?:$ZH_KEYS|$EN_KEYS)", RegexOption.IGNORE_CASE)
    // 冒号前的标签（归一化后冒号统一为 ':'）
    private val LABEL_ONLY = Regex("^[^:]{1,40}:")
    private val BY_ANY = Regex("\\bby\\s*:", RegexOption.IGNORE_CASE)
    private val HINT_ANY = Regex(
        "@|专辑|專輯|企划|企劃|策划|策劃|出品|发行|發行|Presented|版权|版權|著作权|著作權|翻译作品|翻譯作品|" +
            "特别鸣谢|鸣谢|鳴謝|感谢|感謝|鳴謝",
        RegexOption.IGNORE_CASE,
    )
    private val LEGAL = Regex(
        "(?:未经|未經|严禁|嚴禁|禁止).*(?:许可|許可|授权|授權|翻唱|翻录|转载|轉載|使用)|" +
            "(?:享有|拥有|擁有|保留).*(?:著作权|著作權|版权|版權|权利|權利)|" +
            "(?:翻译|翻譯|译文|譯文)作品|版权所有|版權所有|" +
            "^\\s*(?:TME|QQ音乐|网易云|網易雲|Apple Music|Spotify)\\b|" +
            "^(?:copyright|©|℗)|all rights reserved|unauthorized|not for distribution",
        RegexOption.IGNORE_CASE,
    )
    private val TITLE_LIKE = Regex("^.{1,50}\\s[-–—]\\s.{1,50}$")

    private const val HEAD_SCAN = 60
    private const val TAIL_SCAN = 40
    private const val MAX_STRONG_LENGTH = 160
    private const val MAX_LABEL_LENGTH = 40
    private const val MAX_SHORT_LABEL = 16

    /** 全角冒号 / 不间断空格 / 全角空格 / 零宽字符统一处理。 */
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

    /** 强匹配：一定是制作信息 / 版权声明。 */
    private fun isStrong(t: String): Boolean {
        if (t.isEmpty() || t.length > MAX_STRONG_LENGTH) return false
        if (LEGAL.containsMatchIn(t)) return true
        val colon = t.indexOf(':')
        if (colon in 1..MAX_LABEL_LENGTH && KEY_ANY.containsMatchIn(t.substring(0, colon))) return true
        if (BY_ANY.containsMatchIn(t)) return true
        return HINT_ANY.containsMatchIn(t)
    }

    /** 短标签：“xxx：内容”，标签很短，连续在制作信息之后时视为同一段。 */
    private fun isShortLabel(t: String): Boolean {
        val colon = t.indexOf(':')
        return colon in 1..MAX_SHORT_LABEL && t.length <= MAX_STRONG_LENGTH
    }

    private fun isJunk(t: String): Boolean = t.none { it.isLetterOrDigit() }

    fun strip(result: LyricsResult): LyricsResult {
        val lines = result.lines
        if (lines.size < 2) return result
        val n = lines.size
        val norm = Array(n) { normalize(lines[it].originalText) }
        val strong = BooleanArray(n) { isStrong(norm[it]) }

        // 制作信息段已经开始时，这一行是否继续属于它：强匹配、纯符号 / 空行、短标签
        fun continues(i: Int): Boolean =
            strong[i] || isJunk(norm[i]) || isShortLabel(norm[i])

        // ── 开头 ──
        var headEnd = 0
        val headLimit = minOf(n, HEAD_SCAN)
        var i = 0
        while (i < headLimit) {
            val started = headEnd > 0
            when {
                strong[i] -> headEnd = i + 1
                started && continues(i) -> headEnd = i + 1
                // 段落还没开始：允许前几行是“标题 / 纯符号 / 乐手标签”，前提是紧接着的一行是强匹配
                !started && i < 3 && (TITLE_LIKE.matches(norm[i]) || isJunk(norm[i]) || (i + 1 < headLimit && strong[i + 1])) -> Unit
                // 续行容忍：中间夹一行看不出来的，只跳过这一行，下一行若是制作信息就继续
                started && i + 1 < headLimit && strong[i + 1] -> headEnd = i + 1
                else -> break
            }
            i++
        }

        // ── 结尾 ──
        val tailFloor = maxOf(headEnd, n - TAIL_SCAN)
        var tailStart = n
        var j = n - 1
        while (j >= tailFloor) {
            val ok = strong[j] || (tailStart < n && continues(j)) ||
                (tailStart < n && j - 1 >= tailFloor && strong[j - 1])
            if (ok) tailStart = j else break
            j--
        }

        if (headEnd == 0 && tailStart == n) return result
        val kept = lines.subList(headEnd, tailStart)
        if (kept.isEmpty()) return result
        com.sonicmix.AppLog.i("歌词", "已跳过制作信息：开头 $headEnd 行，结尾 ${n - tailStart} 行")
        return result.copy(lines = kept.toList())
    }
}
