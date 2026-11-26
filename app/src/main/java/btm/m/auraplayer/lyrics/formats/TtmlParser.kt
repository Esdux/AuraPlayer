package btm.m.auraplayer.lyrics.formats

import btm.m.auraplayer.lyrics.LyricDocument
import btm.m.auraplayer.lyrics.LyricDocumentLine
import btm.m.auraplayer.lyrics.LyricFormat
import btm.m.auraplayer.lyrics.LyricWordTiming
import kotlin.math.abs

/**
 * Apple Music / AMLL 标准的 TTML：
 *   <p begin="00:00:12.500" end="00:00:15.000"><span begin=... end=...>字</span>...</p>
 * 译文与音译是同级的 <p ttm:role="x-translation"> / <p ttm:role="x-romanization">，
 * 或用 <div ttm:role="x-translation"> 把整块包起来（role 从 div 继承）。
 *
 * 最小样例：
 *
 *     <tt><body>
 *       <div begin="00:00:00.000" end="00:01:00.000">
 *         <p begin="00:00:01.000" end="00:00:02.500">
 *           <span begin="00:00:01.000" end="00:00:01.500">雨</span>
 *           <span begin="00:00:01.500" end="00:00:02.500">后</span>
 *         </p>
 *         <p ttm:role="x-translation" begin="00:00:01.000" end="00:00:02.500">After the rain</p>
 *       </div>
 *     </body></tt>
 *
 * 期望：一行 start=1000 end=2500，两个逐字 1000..1500 / 1500..2500，translation=="After the rain"。
 *
 * 实现说明：不引 XML 库，按文本扫描。嵌套 span（AMLL 的 x-bg 背景和声）在解析前整段剥掉：
 * 它们与主行重叠、渲染层另有 bg 通道，留下会变成一行抢焦点的“和声行”。
 */
object TtmlParser {

    private val OPTS = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    private val P_BLOCK = Regex("""<p\b([^>]*)>([\s\S]*?)</p\s*>""", OPTS)
    private val DIV_BLOCK = Regex("""<div\b([^>]*)>([\s\S]*?)</div\s*>""", OPTS)
    private val ATTR = Regex("""([A-Za-z_:][-A-Za-z0-9_:.]*)\s*=\s*[\"']([^\"']*)[\"']""")
    private val TIME = Regex("""(?:(\d+):)?(\d{1,2}):(\d{1,2})(?:[.,](\d{1,3}))?""")
    private val ANY_TAG = Regex("""<[^>]+>""")
    private val BR = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
    private val DROP_SPAN = Regex(
        """<span\b[^>]*(?:x-bg|x-translation|x-romanization)[^>]*>[\s\S]*?</span\s*>""",
        OPTS,
    )
    private val ENTITY = Regex("""&#(x?)([0-9A-Fa-f]+);""")
    private val SPACES = Regex("""\s+""")
    private val QUOTE: String = 34.toChar().toString()
    private const val MATCH_WINDOW_MS = 200

    fun seemsLike(body: String): Boolean =
        body.contains("<tt", ignoreCase = true) || body.contains("<p ", ignoreCase = true)

    fun parse(body: String): LyricDocument {
        val notes = ArrayList<String>(0)
        if (body.isBlank()) return LyricDocument(LyricFormat.TTML, emptyList(), emptyMap(), notes)
        val divs = DIV_BLOCK.findAll(body).map { Triple(attrsOf(it.groupValues[1]), it.range.first, it.range.last) }.toList()
        val mains = ArrayList<LyricDocumentLine>()
        val translations = HashMap<Int, String>()
        val romas = HashMap<Int, String>()
        for (m in P_BLOCK.findAll(body)) {
            val attrs = attrsOf(m.groupValues[1])
            val begin = millis(attrs["begin"]) ?: continue
            val end = millis(attrs["end"]) ?: begin
            val role = roleOf(attrs) ?: inheritedRole(divs, m.range.first)
            when (role) {
                "x-translation" -> translations[begin] = cleanText(m.groupValues[2])
                "x-romanization" -> romas[begin] = cleanText(m.groupValues[2])
                else -> {
                    val block = DROP_SPAN.replace(m.groupValues[2], " ")
                    val words = ArrayList<LyricWordTiming>(4)
                    for (span in scanSpans(block)) {
                        if (roleOf(span.attrs) != null) continue
                        val b = millis(span.attrs["begin"]) ?: continue
                        val e = millis(span.attrs["end"]) ?: b
                        val text = cleanText(span.text)
                        if (text.isEmpty()) continue
                        words.add(LyricWordTiming(text, b, e))
                    }
                    val text = if (words.isEmpty()) cleanText(block) else words.joinToString("") { it.text }
                    if (text.isEmpty()) continue
                    mains.add(LyricDocumentLine(text, begin, end, words))
                }
            }
        }
        val lines = ArrayList<LyricDocumentLine>(mains.size)
        for (line in mains) {
            val translation = nearest(translations, line.startMs)?.takeIf { it.isNotEmpty() && letters(it) != letters(line.text) }
            val roma = nearest(romas, line.startMs)?.takeIf { it.isNotEmpty() && letters(it) != letters(line.text) }
            lines.add(line.copy(translation = translation, roma = roma))
        }
        lines.sortBy { it.startMs }
        // 没写 end 的 p：行尾取下一行的开始，最后一行留 2 秒，免得零宽的行永远不结束
        for (i in lines.indices) {
            val line = lines[i]
            if (line.endMs > line.startMs) continue
            val next = lines.getOrNull(i + 1)?.startMs
            lines[i] = line.copy(endMs = if (next != null && next > line.startMs) next else line.startMs + 2000)
        }
        if (lines.isEmpty()) notes.add("TTML 里没有解析出带 begin 的 <p>")
        return LyricDocument(LyricFormat.TTML, lines, emptyMap(), notes)
    }

    /** 解析过程中的中间形态：一段 span 的属性与它内部的原文。 */
    private class RawSpan(val attrs: Map<String, String>, val text: String)

    /**
     * 手写深度扫描：内部可能嵌着 <span ttm:role="x-bg">，非贪婪正则会把它切在半路，
     * 所以按需计数配对。残留的外层直接跳过。
     */
    private fun scanSpans(block: String): List<RawSpan> {
        val out = ArrayList<RawSpan>(4)
        var from = 0
        while (true) {
            val open = block.indexOf("<span", from, ignoreCase = true)
            if (open < 0) break
            val openEnd = block.indexOf('>', open)
            if (openEnd < 0) break
            var depth = 1
            var cursor = openEnd + 1
            var closeAt = -1
            while (depth > 0 && cursor < block.length) {
                val nextOpen = block.indexOf("<span", cursor, ignoreCase = true)
                val nextClose = block.indexOf("</span", cursor, ignoreCase = true)
                if (nextClose < 0) break
                if (nextOpen in 0 until nextClose) {
                    depth++
                    val gt = block.indexOf('>', nextOpen)
                    if (gt < 0) break
                    cursor = gt + 1
                } else {
                    depth--
                    if (depth == 0) closeAt = nextClose
                    val gt = block.indexOf('>', nextClose)
                    if (gt < 0) break
                    cursor = gt + 1
                }
            }
            if (closeAt < 0) break
            out.add(RawSpan(attrsOf(block.substring(open + 5, openEnd)), block.substring(openEnd + 1, closeAt)))
            from = closeAt + 6
        }
        return out
    }

    private fun attrsOf(raw: String): Map<String, String> {
        val map = LinkedHashMap<String, String>(4)
        for (m in ATTR.findAll(raw)) map[m.groupValues[1].lowercase()] = m.groupValues[2]
        return map
    }

    private fun roleOf(attrs: Map<String, String>): String? =
        (attrs["ttm:role"] ?: attrs["role"])?.trim()?.lowercase()?.ifEmpty { null }

    private fun inheritedRole(divs: List<Triple<Map<String, String>, Int, Int>>, at: Int): String? {
        for (div in divs) {
            if (at < div.second || at > div.third) continue
            return roleOf(div.first)
        }
        return null
    }

    /** 毫秒：00:00:12.500 / 00:12.500 / 00:12,5 三种写法都收。 */
    private fun millis(value: String?): Int? {
        val raw = value?.trim() ?: return null
        val m = TIME.find(raw) ?: return null
        val hours = m.groupValues[1].toIntOrNull() ?: 0
        val minutes = m.groupValues[2].toIntOrNull() ?: return null
        val seconds = m.groupValues[3].toIntOrNull() ?: return null
        val frac = m.groupValues[4]
        val ms = when (frac.length) {
            0 -> 0
            1 -> (frac.toIntOrNull() ?: 0) * 100
            2 -> (frac.toIntOrNull() ?: 0) * 10
            else -> frac.take(3).toIntOrNull() ?: 0
        }
        return ((hours * 60 + minutes) * 60 + seconds) * 1000 + ms
    }

    /** 去掉标签、解实体、压缩空白；译文与逐字都走它，保证行文本等于逐字拼接。 */
    private fun cleanText(raw: String): String =
        unescape(ANY_TAG.replace(BR.replace(raw, " "), " ")).let { SPACES.replace(it, " ").trim() }

    private fun nearest(entries: Map<Int, String>, at: Int): String? {
        if (entries.isEmpty()) return null
        entries[at]?.let { return it }
        val key = entries.keys.minByOrNull { abs(it - at) } ?: return null
        return if (abs(key - at) <= MATCH_WINDOW_MS) entries[key] else null
    }

    private fun letters(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

    private fun unescape(raw: String): String {
        var out = raw
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", QUOTE)
            .replace("&apos;", QUOTE)
            .replace("&amp;", "&")
        out = ENTITY.replace(out) { m ->
            val radix = if (m.groupValues[1].isNotEmpty()) 16 else 10
            val code = m.groupValues[2].toIntOrNull(radix)
            if (code == null || code <= 0 || code > 0x10FFFF) m.value
            else runCatching { String(Character.toChars(code)) }.getOrDefault(m.value)
        }
        return out
    }
}
