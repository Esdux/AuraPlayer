package btm.m.auraplayer.lyrics

/**
 * 歌词元数据行清理。
 *
 * 只修剪**头尾连续的**元数据行（作词/作曲/编曲/制作人…），中间的行一律保留，
 * 避免误删正文。默认规则之外可以追加自定义规则（按正则解释，非法正则退回前缀匹配）。
 */
object LyricMetadataFilter {

    /** 头部最多修剪的行数，防止整首被吃掉 */
    private const val MAX_HEAD_TRIM = 16
    /** 尾部最多修剪的行数 */
    private const val MAX_TAIL_TRIM = 4

    private val DEFAULT_PATTERNS = listOf(
        "^\\s*(作词|作曲|编曲|填词|谱曲|词曲)\\s*[:：]",
        "^\\s*(制作人|出品人|出品|监制|统筹|企划|策划|宣发|发行)\\s*[:：]",
        "^\\s*(混音|母带|录音|和声|伴唱|配唱|吉他|贝斯|鼓|键盘|弦乐|program)\\s*[:：]",
        "^\\s*(厂牌|版权|OP|SP|录音室|录音棚|录音师|美术|设计|封面)\\s*[:：]",
        "^\\s*(词|曲)\\s*[:：]\\s*\\S",
        "^\\s*(Lyrics?|Music|Composer|Arranger|Producer|Mixed|Mastered|Written)\\b.*[:：by]",
        "^\\s*[\\[(（【]?(作词|作曲|编曲|制作人)[\\])）】]?\\s*$",
    )

    private fun isMetadata(text: String, custom: List<Regex>): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (DEFAULT_PATTERNS.any { Regex(it, RegexOption.IGNORE_CASE).containsMatchIn(t) }) return true
        return custom.any { it.containsMatchIn(t) }
    }

    /** 把用户自定义规则编译成正则；非法正则退回「前缀包含」的等价写法 */
    fun compileCustom(rules: List<String>): List<Regex> = rules.mapNotNull { raw ->
        val r = raw.trim()
        if (r.isEmpty()) return@mapNotNull null
        runCatching { Regex(r, RegexOption.IGNORE_CASE) }
            .getOrElse { Regex(Regex.escape(r), RegexOption.IGNORE_CASE) }
    }

    /**
     * 返回修剪后的歌词。enabled=false 或规则命中数为 0 时原样返回。
     */
    fun filter(lines: List<LyricLine>, enabled: Boolean, customRules: List<String>): List<LyricLine> {
        if (!enabled || lines.isEmpty()) return lines
        val custom = compileCustom(customRules)

        var head = 0
        while (head < lines.size && head < MAX_HEAD_TRIM && isMetadata(lines[head].text, custom)) head++

        var tail = 0
        while (tail < lines.size - head && tail < MAX_TAIL_TRIM &&
            isMetadata(lines[lines.lastIndex - tail].text, custom)
        ) {
            tail++
        }

        if (head == 0 && tail == 0) return lines
        // 修剪后至少保留一行，否则说明整首都像元数据，退回原文
        if (head + tail >= lines.size) return lines
        return lines.subList(head, lines.size - tail).toList()
    }
}
