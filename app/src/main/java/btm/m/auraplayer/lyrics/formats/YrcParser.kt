package btm.m.auraplayer.lyrics.formats

import btm.m.auraplayer.lyrics.LyricDocument
import btm.m.auraplayer.lyrics.LyricDocumentLine
import btm.m.auraplayer.lyrics.LyricFormat
import btm.m.auraplayer.lyrics.LyricWordTiming

/**
 * 网易云 YRC（逐字）：行首 {start,duration}，行内 (start,duration,0) 标记每个字。
 * 部分客户端把行首写成方括号，这里两种都收。
 *
 * 逐字时间在多数 YRC 里是绝对毫秒，也有源写成「距行首的偏移」，用一条规则区分：
 * 值 >= 行首时间就按绝对时间用，否则按行首 + 值。行内第一个字的时间恰好等于行首，
 * 两种写法在这个边界上给出同一个结果。
 *
 * 最小样例：
 *
 *     {0,1200}(0,400,0)雨(400,400,0)后(800,400,0)天晴
 *     {1200,600}(1200,600,0)晴
 *
 * 期望：第一行三拍 0..400 / 400..800 / 800..1200；第二行同样成立（值 1200 == 行首）。
 * 只给行级的 {0,1200}雨后 天晴 → words 为空，按整行推进。
 */
object YrcParser {

    private val LINE = Regex("""^\s*[\[{](\d+),(\d+)[\]}](.*)""")
    private val TAG = Regex("""^\s*\[([A-Za-z][A-Za-z0-9_]*):([^\]]*)\]\s*""")
    private val WORD = Regex("""\((\d+),(\d+)(?:,-?\d+)?\)""")
    private val JSON_HEAD = Regex("""^\[?\{\s*"t"\s*:""")

    fun seemsLike(body: String): Boolean {
        if (JSON_HEAD.containsMatchIn(body.trimStart().take(32))) return false
        return body.lineSequence().take(60).any { raw ->
            val m = LINE.find(raw) ?: return@any false
            WORD.containsMatchIn(m.groupValues[3])
        }
    }

    fun parse(body: String): LyricDocument {
        val tags = LinkedHashMap<String, String>()
        val notes = ArrayList<String>(0)
        val head = body.trimStart().take(32)
        if (JSON_HEAD.containsMatchIn(head)) {
            notes.add("收到 YRC 的 JSON 变体（l[].lineLyric 才是正文），先取正文再解析")
            return LyricDocument(LyricFormat.YRC, emptyList(), tags, notes)
        }
        val rows = ArrayList<LyricDocumentLine>()
        for (raw in body.lineSequence()) {
            if (raw.isBlank()) continue
            val line = LINE.find(raw)
            if (line == null) {
                TAG.find(raw.trim())?.let { tags[it.groupValues[1].lowercase()] = it.groupValues[2].trim() }
                continue
            }
            val start = line.groupValues[1].toIntOrNull() ?: continue
            val duration = line.groupValues[2].toIntOrNull() ?: 0
            val content = line.groupValues[3]
            val marks = WORD.findAll(content).toList()
            if (marks.isEmpty()) {
                val text = unescape(content).trim()
                if (text.isEmpty()) continue
                rows.add(LyricDocumentLine(text, start, start + duration))
                continue
            }
            val words = ArrayList<LyricWordTiming>(marks.size)
            var cursor = 0
            for (m in marks) {
                if (m.range.first < cursor) continue
                val text = unescape(content.substring(cursor, m.range.first))
                cursor = m.range.last + 1
                val raw0 = m.groupValues[1].toIntOrNull() ?: 0
                val at = if (raw0 >= start) raw0 else start + raw0
                val dur = m.groupValues[2].toIntOrNull() ?: 0
                words.add(LyricWordTiming(text, at, at + dur))
            }
            val tail = unescape(content.substring(cursor.coerceAtMost(content.length)))
            if (tail.isNotBlank()) {
                val at = words.lastOrNull()?.endMs ?: start
                words.add(LyricWordTiming(tail, at, at))
            }
            if (words.isEmpty()) continue
            words[0] = words[0].copy(text = words[0].text.trimStart())
            val last = words.lastIndex
            words[last] = words[last].copy(text = words[last].text.trimEnd())
            val timed = words.filter { it.text.isNotEmpty() }
            val text = timed.joinToString("") { it.text }
            if (text.isBlank()) continue
            val end = maxOf(start + duration, timed.lastOrNull()?.endMs ?: start)
            rows.add(LyricDocumentLine(text, start, end, timed))
        }
        if (rows.isEmpty()) notes.add("YRC 里没有解析出任何带时间的行")
        return LyricDocument(LyricFormat.YRC, rows.sortedBy { it.startMs }, tags, notes)
    }

    private fun unescape(s: String): String = s
        .replace("&#10;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", QUOTE)

    private val QUOTE: String = 34.toChar().toString()
}
