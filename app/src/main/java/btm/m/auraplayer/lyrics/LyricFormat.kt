package btm.m.auraplayer.lyrics

import btm.m.auraplayer.lyrics.formats.KrcParser
import btm.m.auraplayer.lyrics.formats.QrcParser
import btm.m.auraplayer.lyrics.formats.TtmlParser
import btm.m.auraplayer.lyrics.formats.YrcParser
import kotlin.math.abs

/**
 * 在线歌词的五个格式，统一能力描述 + 统一打分。纯 Kotlin：不碰 Android、不碰网络，
 * 可在 JVM 单测里直接跑。
 *
 * 能力列的含义：
 *  hasLineEnd           格式自己带得出「行尾时间」，不必等下一条行的时间来推断；
 *  wordByWord           格式原生表达逐字（卡拉 OK）时间；
 *  embeddedTranslation  同一份正文里能带译文（KRC 语言轨、TTML 的 x-translation 段）；
 *  embeddedRoma         同一份正文里能带音译。
 */
enum class LyricFormat(
    val label: String,
    val hasLineEnd: Boolean,
    val wordByWord: Boolean,
    val embeddedTranslation: Boolean,
    val embeddedRoma: Boolean,
) {
    //                    label   lineEnd 逐字  译文  音译
    LRC("LRC", false, false, false, false),
    QRC("QRC", true, true, false, false),
    KRC("KRC", true, true, true, true),
    YRC("YRC", true, true, false, false),
    TTML("TTML", true, true, true, true);

    /** 一行能力摘要，设置页直接显示。 */
    val capabilitySummary: String
        get() = buildList {
            if (wordByWord) add("逐字")
            if (embeddedTranslation) add("内嵌翻译")
            if (embeddedRoma) add("内嵌音译")
            if (hasLineEnd) add("行尾时间")
        }.joinToString(" · ").ifEmpty { "仅行级时间" }

    companion object {
        /** 出厂优先级：逐字 + 内嵌译文优先，纯 LRC 垫底；设置页可拖动改写。 */
        val DEFAULT_PRIORITY: List<LyricFormat> = listOf(TTML, KRC, QRC, YRC, LRC)

        fun fromName(name: String?): LyricFormat? =
            entries.firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) }

        /** 设置里存的字符串序列 → 完整、去重、无遗漏的优先级列表（未知项丢弃，缺的按默认顺序补末尾）。 */
        fun sanitizePriority(names: List<String>?): List<LyricFormat> {
            val picked = LinkedHashSet<LyricFormat>()
            names.orEmpty().forEach { n -> fromName(n)?.let(picked::add) }
            picked.addAll(DEFAULT_PRIORITY)
            return picked.toList()
        }

        fun priorityNames(names: List<String>?): List<String> = sanitizePriority(names).map { it.name }

        /** 在用户优先级里排第几位；不在列表里排最后。 */
        fun rankIn(priority: List<LyricFormat>, format: LyricFormat): Int =
            priority.indexOf(format).let { if (it >= 0) it else priority.size }

        /** 只看正文开头几行做一次廉价嗅探；有明确格式标签的源应直接指定格式。 */
        fun sniff(body: String): LyricFormat {
            if (body.contains("<tt", ignoreCase = true) || body.contains("<p ", ignoreCase = true)) return TTML
            for (raw in body.lineSequence().take(40)) {
                val line = raw.trimStart()
                when {
                    QRC_HEADER.containsMatchIn(line) -> return QRC
                    KRC_HEADER.containsMatchIn(line) -> return KRC
                    YRC_HEADER.containsMatchIn(line) -> return YRC
                }
            }
            return LRC
        }

        // QQ 导出的 QRC 有两种排布：逐字标记在字前（[t,d](off,dur,lang)字）或字后（[t,d]字(off,dur)）。
        // 早期规则要求 "[d,d](" 紧邻，字后那种会被判成 KRC，圆括号就留在正文里（"水(33835,359)色"）。
        // 因此只按「行首 [d,d] + 行内含圆括号时间戳」判 QRC；KRC 的逐字标记是尖括号，不会被误判。
        private val QRC_HEADER = Regex("""^\[\d+,\d+\][^\n]*\(\d+,\d+""")
        // 放宽：酷狗有一部分歌词只有行级 [start,dur]（没有 <offset,dur,lang> 逐字标记），
        // 旧规则要求 <...> 会让它落到 LRC，于是 [39138,3980] 被当成歌词文本显示出来。
        private val KRC_HEADER = Regex("""^\[\d+,\d+\]""")
        private val YRC_HEADER = Regex("""^[{]\d+,\d+[}]""")
    }
}

/** 逐字区间：text 覆盖 [startMs, endMs)。 */
data class LyricWordTiming(val text: String, val startMs: Int, val endMs: Int)

/**
 * 统一行结构：四种逐字格式与 TTML 都收敛到这里。
 * words 为空 = 该行只有行级时间（渲染层按整行推进）。
 */
data class LyricDocumentLine(
    val text: String,
    val startMs: Int,
    val endMs: Int,
    val words: List<LyricWordTiming> = emptyList(),
    val translation: String? = null,
    val roma: String? = null,
) {
    val hasWords: Boolean get() = words.isNotEmpty()
}

/**
 * 一份解析结果。tags 是 [ti:] / [ar:] / <tt> 之类元数据，供调试与匹配，不参与渲染。
 */
data class LyricDocument(
    val format: LyricFormat,
    val lines: List<LyricDocumentLine>,
    val tags: Map<String, String> = emptyMap(),
    /** 解析过程中丢弃/降级的东西，交给调用方记日志；正常解析为空。 */
    val notes: List<String> = emptyList(),
) {
    val hasWordByWord: Boolean get() = lines.any { it.hasWords }
    val hasTranslation: Boolean get() = lines.any { !it.translation.isNullOrBlank() }
    val hasRoma: Boolean get() = lines.any { !it.roma.isNullOrBlank() }
    val durationMs: Int get() = lines.maxOfOrNull { it.endMs } ?: 0

    /**
     * 桥接到渲染层：拼出 LyricLine 的三组平行数组（sylStart / sylEnd / charEnd）。
     * 逐字文本拼起来必须与行文本严格一致，否则退回行级时间 —— 渲染层按 charEnd 索引行文本，
     * 差一个字符就会把填充截在半路。
     */
    fun toLyricLines(offsetMs: Int = 0): List<LyricLine> {
        val out = ArrayList<LyricLine>(lines.size)
        for (line in lines) {
            val start = (line.startMs + offsetMs).coerceAtLeast(0)
            val end = (line.endMs + offsetMs).coerceAtLeast(start)
            val words = line.words
            val timed = words.isNotEmpty() &&
                words.joinToString("") { it.text } == line.text &&
                line.text.isNotEmpty()
            if (!timed) {
                out.add(LyricLine(line.text, line.translation, line.roma, start, end, false, null, null, null))
                continue
            }
            val sylStart = IntArray(words.size)
            val sylEnd = IntArray(words.size)
            val charEnd = IntArray(words.size)
            var chars = 0
            for (k in words.indices) {
                val w = words[k]
                sylStart[k] = (w.startMs + offsetMs).coerceAtLeast(0)
                sylEnd[k] = (w.endMs + offsetMs).coerceAtLeast(sylStart[k])
                chars += w.text.length
                charEnd[k] = chars
            }
            out.add(LyricLine(line.text, line.translation, line.roma, start, end, false, sylStart, sylEnd, charEnd))
        }
        return out
    }

    fun toCandidate(sourcePriority: Int, trackDurationMs: Int, origin: String = ""): LyricCandidate =
        LyricCandidate(
            format = format,
            hasWordByWord = hasWordByWord,
            hasTranslation = hasTranslation,
            hasRoma = hasRoma,
            durationMatch = DurationMatch.of(durationMs, trackDurationMs),
            sourcePriority = sourcePriority,
            origin = origin,
        )
}

/** 歌词时长与曲目时长的吻合度。 */
enum class DurationMatch(val points: Int, val label: String) {
    EXACT(22, "时长吻合"),
    CLOSE(14, "时长接近"),
    LOOSE(6, "时长偏差较大"),
    NONE(0, "时长不符");

    companion object {
        fun of(lyricDurationMs: Int, trackDurationMs: Int): DurationMatch {
            if (lyricDurationMs <= 0 || trackDurationMs <= 0) return NONE
            val delta = abs(lyricDurationMs - trackDurationMs)
            return when {
                delta <= 1000 -> EXACT
                delta <= 2500 -> CLOSE
                delta <= 5000 -> LOOSE
                else -> NONE
            }
        }
    }
}

/** 可解释的分数：总分 + 每一项的加减明细。 */
class LyricScore(val total: Int, val reasons: List<String>) {
    fun explain(): String = if (reasons.isEmpty()) "0" else total.toString() + " = " + reasons.joinToString(" + ")
    override fun toString(): String = explain()
}

/**
 * 统一打分。总分直接可比，同分时交给 [compareCandidates] 再叠一层确定性裁决。
 *
 * 维度表（0..94 分）：
 *   时长吻合   EXACT +22 / CLOSE +14 / LOOSE +6 / NONE +0
 *   逐字       候选项真的有逐字区间  +34
 *   内嵌翻译   候选项真的有译文      +16
 *   内嵌音译   候选项真的有音译      +6
 *   行尾时间   格式自带行尾          +4
 *   来源名次   (4 - sourcePriority) * 3，越靠前越高  0..12
 *
 * 逐字给最高权重：它是肉眼可见的差别（扫字 / 卡拉 OK 填充），译文与音译只是副行。
 * 时长单独占 22 分而不是做硬门槛：同名不同版本（live、remaster）时长差几秒很常见，
 * 差到 5 秒以上才归零，交给分数去和其他维度交换。
 */
object LyricScoring {
    const val MAX_SOURCE_PRIORITY = 4
    const val WORD_BY_WORD_POINTS = 34
    const val TRANSLATION_POINTS = 16
    const val ROMA_POINTS = 6
    const val LINE_END_POINTS = 4
    const val SOURCE_POINTS_PER_RANK = 3

    fun score(
        format: LyricFormat,
        hasWordByWord: Boolean,
        hasTranslation: Boolean,
        hasRoma: Boolean,
        durationMatch: DurationMatch,
        sourcePriority: Int,
    ): LyricScore {
        val reasons = ArrayList<String>(6)
        var total = 0
        total += durationMatch.points
        reasons.add(durationMatch.label + " " + durationMatch.points)
        if (hasWordByWord) {
            total += WORD_BY_WORD_POINTS
            reasons.add("逐字 " + WORD_BY_WORD_POINTS)
        }
        if (hasTranslation) {
            total += TRANSLATION_POINTS
            reasons.add("翻译 " + TRANSLATION_POINTS)
        }
        if (hasRoma) {
            total += ROMA_POINTS
            reasons.add("音译 " + ROMA_POINTS)
        }
        if (format.hasLineEnd) {
            total += LINE_END_POINTS
            reasons.add("行尾 " + LINE_END_POINTS)
        }
        // 名次 0 拿满，越往后越少；超界的名次按最低算，不让它变成负分。
        val rank = sourcePriority.coerceIn(0, MAX_SOURCE_PRIORITY)
        val sourcePoints = (MAX_SOURCE_PRIORITY - rank) * SOURCE_POINTS_PER_RANK
        total += sourcePoints
        reasons.add("来源第" + (rank + 1) + "位 " + sourcePoints)
        return LyricScore(total, reasons)
    }
}

/** 一个待比较的候选。origin 只用于日志/回写，不参与打分。 */
data class LyricCandidate(
    val format: LyricFormat,
    val hasWordByWord: Boolean,
    val hasTranslation: Boolean,
    val hasRoma: Boolean,
    val durationMatch: DurationMatch,
    val sourcePriority: Int,
    val origin: String = "",
) {
    val score: LyricScore
        get() = LyricScoring.score(format, hasWordByWord, hasTranslation, hasRoma, durationMatch, sourcePriority)
}

/**
 * 裁决顺序：总分降序 → 来源名次升序 → 用户格式优先级 → enum 序。
 * 后两档只在总分相同时生效，保证同一批候选每次排出同样的结果。
 */
fun compareCandidates(a: LyricCandidate, b: LyricCandidate, priority: List<LyricFormat>): Int {
    val byScore = b.score.total.compareTo(a.score.total)
    if (byScore != 0) return byScore
    val bySource = a.sourcePriority.compareTo(b.sourcePriority)
    if (bySource != 0) return bySource
    val rankA = LyricFormat.rankIn(priority, a.format)
    val rankB = LyricFormat.rankIn(priority, b.format)
    if (rankA != rankB) return rankA.compareTo(rankB)
    return a.format.ordinal.compareTo(b.format.ordinal)
}

fun bestCandidate(candidates: List<LyricCandidate>, priority: List<LyricFormat>): LyricCandidate? =
    candidates.minWithOrNull { a, b -> compareCandidates(a, b, priority) }

/** 自动升级允许的最大歌词内容差异：必须严格小于该值。 */
const val LYRIC_AUTO_UPGRADE_MAX_DIFFERENCE = 0.10

private val LYRIC_TAG_OR_BRACKET = Regex("<[^>]*>|\\[[^\\]]*\\]|【[^】]*】|\\([^)]*\\)|（[^）]*）")

/** 去掉标签、括号、空白和标点后的小写字符多重集；分行与重复段落不影响内容差异。 */
fun lyricContentChars(lines: List<LyricLine>): String {
    val builder = StringBuilder()
    for (line in lines) {
        val cleaned = LYRIC_TAG_OR_BRACKET.replace(line.text, "")
        for (ch in cleaned) {
            if (ch.isLetterOrDigit()) builder.append(ch.lowercaseChar())
        }
    }
    return builder.toString()
}

/** 字符多重集差异：0 为内容一致，1 为毫无共同字符；以较长一方为基准，避免新增整段歌词被忽略。 */
fun lyricContentDifference(current: List<LyricLine>, next: List<LyricLine>): Double {
    val currentChars = lyricContentChars(current)
    val nextChars = lyricContentChars(next)
    if (currentChars.isEmpty() && nextChars.isEmpty()) return 0.0
    if (currentChars.isEmpty() || nextChars.isEmpty()) return 1.0
    val remaining = HashMap<Char, Int>(currentChars.length)
    for (ch in currentChars) remaining[ch] = (remaining[ch] ?: 0) + 1
    var overlap = 0
    for (ch in nextChars) {
        val count = remaining[ch] ?: 0
        if (count > 0) {
            overlap++
            remaining[ch] = count - 1
        }
    }
    val maxLength = maxOf(currentChars.length, nextChars.length)
    // 直接计算差异字符占比，避免 1.0 - 0.9 在 10% 边界舍入成 0.09999999999999998。
    return (maxLength - overlap).toDouble() / maxLength.toDouble()
}

/**
 * 自动升级判据：只有内容差异严格小于 10%，并且候选格式在用户格式优先级中高于当前格式时才升级。
 * 纯音乐或无关平台歌词与当前歌词内容差异很大，不会因为候选带逐字轴或分数更高被换掉。
 */
fun shouldUpgrade(
    current: List<LyricLine>,
    next: List<LyricLine>,
    currentFormat: LyricFormat,
    nextFormat: LyricFormat,
    formatPriority: List<LyricFormat> = LyricFormat.DEFAULT_PRIORITY,
    maxContentDifference: Double = LYRIC_AUTO_UPGRADE_MAX_DIFFERENCE,
): Boolean {
    if (current.isEmpty() || next.isEmpty()) return false
    if (LyricFormat.rankIn(formatPriority, nextFormat) >= LyricFormat.rankIn(formatPriority, currentFormat)) return false
    return lyricContentDifference(current, next) < maxContentDifference
}

/**
 * 按格式分发到四个解析器；不传格式就先嗅探。LRC 不在这里 —— 纯 LRC 仍由 LyricParse 的
 * AutoParser 处理（它还要管行内翻译、重唱行、时间倒序那些脏数据）。
 *
 * 接入示例（LyricsRepository 的在线分支）：
 *   val doc = LyricFormats.parseAuto(body)
 *   val candidate = doc.toCandidate(sourcePriority = rank, trackDurationMs = song.duration)
 *   lines = doc.toLyricLines(offsetMs = lyricOffsetMs)
 */
object LyricFormats {
    fun parse(body: String, format: LyricFormat): LyricDocument = when (format) {
        LyricFormat.QRC -> QrcParser.parse(body)
        LyricFormat.KRC -> KrcParser.parse(body)
        LyricFormat.YRC -> YrcParser.parse(body)
        LyricFormat.TTML -> TtmlParser.parse(body)
        LyricFormat.LRC -> LyricDocument(LyricFormat.LRC, emptyList(), emptyMap(), emptyList())
    }

    fun parseAuto(body: String): LyricDocument = parse(body, LyricFormat.sniff(body))

    fun seemsLike(body: String, format: LyricFormat): Boolean = when (format) {
        LyricFormat.QRC -> QrcParser.seemsLike(body)
        LyricFormat.KRC -> KrcParser.seemsLike(body)
        LyricFormat.YRC -> YrcParser.seemsLike(body)
        LyricFormat.TTML -> TtmlParser.seemsLike(body)
        LyricFormat.LRC -> body.contains('[') && !QrcParser.seemsLike(body) && !KrcParser.seemsLike(body)
    }
}
