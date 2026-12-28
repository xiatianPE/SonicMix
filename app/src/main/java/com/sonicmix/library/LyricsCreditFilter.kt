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
 *  3. 歌词中间只删高置信度的行：标签完全由职务词组成（“混音师：”）、版权声明、平台广告和占位语；
 *     “男：”“女：”“合：”这类演唱分配标记保留。过滤后一行都不剩就原样返回。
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
            "音源|制谱|製譜|视频|影像|鸣谢|鳴謝|特别鸣谢|感谢|感謝|工作室|" +
            "指挥|指揮|乐团|樂團|乐队|樂隊|调音|調音|二胡|琵琶|古筝|古箏|唢呐|嗩吶|尺八|长笛|長笛|手风琴|手風琴|竖琴|豎琴|" +
            "打碟|混响|修音|调教|調教|曲绘|曲繪|插画|插畫|题字|題字|书法|摄影|攝影|剪辑|剪輯|导演|導演|" +
            "歌$|唄|작사|작곡|편곡"

    // 英文制作词（子串匹配，大小写不敏感）
    private const val EN_KEYS =
        "Lyrics?|Lyricist|Words|Compos\\w*|Music|Arrang\\w*|Produc\\w*|Writ\\w*|Songwriter|" +
            "Mix\\w*|Master\\w*|Record\\w*|Engineer\\w*|Vocals?|Guitars?|Bass|Drums?|Piano|Keyboards?|" +
            "Strings|Horns?|Programm\\w*|Synth\\w*|Backing|Background|Chorus|Publish\\w*|Label|Release|Copyright|" +
            "Executive|Co-?Producer|Co-?Writer|Title|Artist|Album|Singer|Translat\\w*|Director|Supervis\\w*|" +
            "Studio|Cover|Design|Credits?|Thanks|Source|Original|Perform\\w*|Featuring|Feat\\.?|Contributor|" +
            "Coordinat\\w*|Distribut\\w*|Presented|A&R|Cooperat\\w*|Mastered|Mixed|Sound|Audio|Mastering|" +
            "Conduct\\w*|Orchestra|Violin|Viola|Cello|Flute|Saxophone|Percussion|Edit\\w*|Tuning|Assistant|Illustrat\\w*|Video|Photograph\\w*|" +
            "Organ|Harp|Trumpet|Trombone|Harmon\\w*|Beats?|Remix\\w*|Instruments?|Instrumentation|Samples?|Technician|" +
            "Management|Atmos|Editor|Engineered|Programmed|Arranged|Composed|Produced|Written|Performed|Published|A ?& ?R"

    private val KEY_ANY = Regex("(?:$ZH_KEYS|$EN_KEYS)", RegexOption.IGNORE_CASE)
    // 冒号前的标签（归一化后冒号统一为 ':'）
    private val LABEL_ONLY = Regex("^[^:]{1,40}:")
    private val BY_ANY = Regex("\\bby\\s*:", RegexOption.IGNORE_CASE)
    private val HINT_ANY = Regex(
        "@|专辑|專輯|企划|企劃|策划|策劃|出品|发行|發行|Presented|版权|版權|著作权|著作權|翻译作品|翻譯作品|" +
            "特别鸣谢|特別鳴謝",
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
    /** 出现在任何位置都不是歌词：占位语、歌词站署名、平台广告、网址、LRC 头标签。 */
    private val STANDALONE = Regex(
        "纯音乐[，,\\s]*请(?:您)?欣赏|此歌曲为没有填词的纯音乐|暂无歌词|歌词正在(?:制作|编辑)|" +
            "(?:歌词|LRC|QRC|KRC|翻译)\\s*(?:制作|编辑|贡献者?|提供|上传)\\s*(?::|by\\b)|歌词(?:来自|由.{0,20}提供)|" +
            "(?:关注|搜索|添加).{0,8}(?:公众号|微信|QQ群)|酷狗音乐|酷我音乐|" +
            "https?://|www\\.[a-z0-9-]+\\.|^\\[(?:by|ti|ar|al|offset|re|ve):",
        RegexOption.IGNORE_CASE,
    )
    /** 标签里除职务词以外允许出现的修饰成分。 */
    private val ROLE_FILLER = Regex(
        "[\\s/\\\\&、,，+·・.|()（）\\[\\]【】-]|师|師|人|员|員|手|者|总|總|原|联合|聯合|首席|助理|指导|指導|团队|團隊|公司|室|" +
            "男|女|中文|英文|日文|\\b(?:and|by|the|at|of|for|all|additional|assistant|asst\\.?|associate|lead|main|" +
            "digital|immersive|analog|live|electric|acoustic|upright|string|drum|vocal|recording|mixing|production|" +
            "administration|direction|representative)\\b",
        RegexOption.IGNORE_CASE,
    )
    /** 没有冒号的英文署名：“Produced by X”“Mixed at Y”“℗ 2020 …”。by 后面接 the / my 等的按歌词处理。 */
    private val EN_CREDIT = Regex(
        "^(?:(?:all|additional|lead|background|backing|executive|co)[- ]*)?" +
            "(?:(?:lyrics?|music|words|written|composed|produced|arranged|mixed|mastered|engineered|recorded|programmed|" +
            "performed|published|remixed|edited|vocals?|vocal production|drums?|bass|guitars?|keyboards?|piano|strings|" +
            "percussion|synths?|instruments?|programming)(?:\\s*(?:,|&|/|\\+|and)\\s*)?)+" +
            "\\s+(?:by|at)\\s+(?!(?:the|a|an|my|your|his|her|our|their|me|you)\\b)(?-i:(?![a-z]))\\S|" +
            "courtesy of\\b|under (?:exclusive )?licen[sc]e|℗|©",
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

    /** “混音师：xxx”这类整个标签都是职务的行；“男：”“合：”不含职务词，不会命中。 */
    private fun isRoleLine(t: String): Boolean {
        // 分隔符除冒号外，还认 “Producer - X”“Mixing | Y”
        val colon = t.indexOf(':').takeIf { it >= 0 }
            ?: listOf(" - ", " – ", " — ", "|").map { t.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: -1
        if (colon !in 1..MAX_LABEL_LENGTH || t.length > MAX_STRONG_LENGTH) return false
        val label = t.substring(0, colon)
        return KEY_ANY.containsMatchIn(label) && ROLE_FILLER.replace(KEY_ANY.replace(label, ""), "").isEmpty()
    }

    private fun isAlwaysCredit(t: String): Boolean =
        isRoleLine(t) || EN_CREDIT.containsMatchIn(t) || STANDALONE.containsMatchIn(t) || LEGAL.containsMatchIn(t)

    /** 开头的“歌名 - 歌手”。必须同时对得上本曲的歌名和歌手，避免误删歌词。 */
    private fun isTitleLine(t: String, title: String, artist: String): Boolean {
        fun squash(v: String) = v.filter { it.isLetterOrDigit() }.lowercase()
        val line = squash(t)
        val name = squash(title.substringBefore('(').substringBefore('（'))
        val singer = squash(artist.split('/', '&', '、', ',', ';').first())
        return TITLE_LIKE.matches(t) && name.isNotEmpty() && singer.isNotEmpty() && name in line && singer in line
    }

    // ── 打分识别：不依赖职务词名单，靠“格式 + 成块 + 时间节奏 + 位置”综合判断 ──
    private val SPEAKERS = setOf("男", "女", "合", "rap", "男声", "女声", "合唱", "齐")
    private val CREDIT_SHAPE = Regex("^[^:]{1,24}:\\s*[^:]{0,40}$|^[A-Za-z ,&/]{3,32} by [A-Z].{0,40}$| [-–—|] ")

    private fun labelOf(t: String): String? = t.indexOf(':').takeIf { it in 1..24 }
        ?.let { t.substring(0, it).filterNot(Char::isWhitespace).lowercase() }

    /** 返回应按制作信息删除的行号。只从开头往后、从结尾往前找连续的高分行。 */
    private fun scoredCredits(lines: List<LyricLine>, norm: List<String>): Set<Int> {
        val n = norm.size
        if (n < 6) return emptySet()
        // 歌曲中段也出现的标签是演唱者标记（如对唱里的人名），不能删
        val speakers = (n / 5 until n * 4 / 5).mapNotNull { labelOf(norm[it]) }.toSet() + SPEAKERS
        fun shaped(k: Int) = k in 0 until n && CREDIT_SHAPE.containsMatchIn(norm[k]) && labelOf(norm[k]) !in speakers
        fun score(k: Int): Int {
            if (!shaped(k)) return 0
            var v = 2
            if (shaped(k - 1) || shaped(k + 1)) v += 1
            val time = lines[k].timeMs
            val next = lines.getOrNull(k + 1)?.timeMs
            if (next != null && next - time in 0L..1_500L) v += 1
            if (time < 30_000L || k >= n - 8) v += 1
            return v
        }
        val out = HashSet<Int>()
        var head = 0
        while (head < minOf(n, HEAD_SCAN) && score(head) >= 4) out.add(head++)
        var tail = n - 1
        while (tail >= maxOf(0, n - TAIL_SCAN) && score(tail) >= 4) out.add(tail--)
        return out
    }

    fun strip(result: LyricsResult, title: String = "", artist: String = ""): LyricsResult {
        val lines = result.lines
        if (lines.size < 2) return result
        val n = lines.size
        val norm = Array(n) { normalize(lines[it].originalText) }
        val strong = BooleanArray(n) {
            isStrong(norm[it]) || isAlwaysCredit(norm[it]) || (it < 3 && isTitleLine(norm[it], title, artist))
        }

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

        // ── 中间：只删高置信度的行；顺带清掉译文里的占位符（如 “//”）和制作信息 ──
        var cleaned = 0
        val scored = scoredCredits(lines, norm.toList())
        val kept = (headEnd until tailStart).mapNotNull { k ->
            val line = lines[k]
            val translated = normalize(line.translatedText)
            when {
                isAlwaysCredit(norm[k]) || k in scored -> null
                translated.isNotEmpty() && (isJunk(translated) || isAlwaysCredit(translated)) -> {
                    cleaned++
                    line.copy(translatedText = "")
                }
                else -> line
            }
        }
        if (kept.isEmpty() || (kept.size == n && cleaned == 0)) return result
        com.sonicmix.AppLog.i("歌词", "已跳过制作信息 ${n - kept.size} 行，清理译文 $cleaned 行")
        return result.copy(lines = kept)
    }
}
