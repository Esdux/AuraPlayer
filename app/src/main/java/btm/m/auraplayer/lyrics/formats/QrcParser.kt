package btm.m.auraplayer.lyrics.formats

import btm.m.auraplayer.lyrics.LyricDocument
import btm.m.auraplayer.lyrics.LyricDocumentLine
import btm.m.auraplayer.lyrics.LyricFormat
import btm.m.auraplayer.lyrics.LyricWordTiming

/**
 * QQ 音乐 QRC：行首 [start,duration]（毫秒），行内每个字用 (offsetFromLineStart,duration,lang) 标记，
 * 标记之后到下一个标记之前的文字就是那一拍。
 *
 * 最小样例（三行，第三行只有时间没有字，应被丢弃）：
 *
 *     [ti:测试]
 *     [0,1800](0,600,0)雨(600,600,0)后(1200,600,0)天晴
 *     [1800,600](0,600,0)晴
 *     [2400,1000]
 *
 * 期望：第一行 start=0 end=1800，三个逐字 0..600 / 600..1200 / 1200..1800；
 * 第二行一个逐字；第三行丢弃；tags["ti"]=="测试"。
 */
object QrcParser {

    private val LINE = Regex("""^\s*\[(\d+),(\d+)\](.*)""")
    private val TAG = Regex("""^\s*\[([A-Za-z][A-Za-z0-9_]*):([^\]]*)\]\s*""")
    private val WORD = Regex("""\((\d+),(\d+)(?:,-?\d+)?\)""")

    fun seemsLike(body: String): Boolean = body.lineSequence().take(60).any { raw ->
        val m = LINE.find(raw) ?: return@any false
        WORD.containsMatchIn(m.groupValues[3])
    }

    fun parse(body: String): LyricDocument {
        val tags = LinkedHashMap<String, String>()
        val notes = ArrayList<String>(0)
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
                val offset = m.groupValues[1].toIntOrNull() ?: 0
                val dur = m.groupValues[2].toIntOrNull() ?: 0
                words.add(LyricWordTiming(text, start + offset, start + offset + dur))
            }
            val tail = unescape(content.substring(cursor.coerceAtMost(content.length)))
            val timed = trimEdges(words, tail)
            val text = timed.joinToString("") { it.text }
            if (text.isBlank()) continue
            val end = maxOf(start + duration, timed.lastOrNull()?.endMs ?: start)
            rows.add(LyricDocumentLine(text, start, end, timed))
        }
        // 全局 offset 标签（少见，但 QQ 导出的文件里出现过）
        val shift = tags["offset"]?.toIntOrNull() ?: 0
        val lines = if (shift == 0) rows.toList() else shiftAll(rows, shift)
        if (lines.isEmpty()) notes.add("QRC 里没有解析出任何带时间的行")
        return LyricDocument(LyricFormat.QRC, lines.sortedBy { it.startMs }, tags, notes)
    }

    /**
     * 把首尾的空白切掉（首拍的左空格、末拍的右空格），中间的空格保留 —— 英文 QRC 靠它分词，
     * 全切掉会变成 "Helloworld"，而逐字拼接必须与行文本逐字符相等。
     */
    private fun trimEdges(words: MutableList<LyricWordTiming>, tail: String): List<LyricWordTiming> {
        if (tail.isNotBlank()) {
            val at = words.lastOrNull()?.endMs ?: 0
            words.add(LyricWordTiming(tail, at, at))
        }
        if (words.isEmpty()) return emptyList()
        words[0] = words[0].copy(text = words[0].text.trimStart())
        val last = words.lastIndex
        words[last] = words[last].copy(text = words[last].text.trimEnd())
        return words.filter { it.text.isNotEmpty() }
    }

    private fun shiftAll(rows: List<LyricDocumentLine>, delta: Int): List<LyricDocumentLine> =
        rows.map { row ->
            row.copy(
                startMs = (row.startMs + delta).coerceAtLeast(0),
                endMs = (row.endMs + delta).coerceAtLeast(0),
                words = row.words.map { w ->
                    w.copy(startMs = (w.startMs + delta).coerceAtLeast(0), endMs = (w.endMs + delta).coerceAtLeast(0))
                },
            )
        }

    private fun unescape(s: String): String = s
        .replace("&#10;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", QUOTE)

    private val QUOTE: String = 34.toChar().toString()
}
