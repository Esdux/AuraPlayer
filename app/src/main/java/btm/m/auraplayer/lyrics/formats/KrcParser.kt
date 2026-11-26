package btm.m.auraplayer.lyrics.formats

import btm.m.auraplayer.lyrics.LyricDocument
import btm.m.auraplayer.lyrics.LyricDocumentLine
import btm.m.auraplayer.lyrics.LyricFormat
import btm.m.auraplayer.lyrics.LyricWordTiming

/**
 * 酷狗 KRC（明文形态）：行首 [start,duration]，行内 <offsetFromLineStart,duration,langId>text。
 * langId 0 是主语言，1 是第二语言（通常是译文），2/3 是音译轨。
 *
 * 说明：.krc 在磁盘上是异或加密的（4 字节长度头 + 密钥流）。解密属于抓取层的事，这里只吃明文；
 * 本文件不引入任何加解密实现，调用方解出明文再交给 parse。
 *
 * 最小样例：
 *
 *     [id:$00000000]
 *     [ti:测试]
 *     [0,1500]<0,500,0>雨<500,500,0>后<1000,500,0>天晴
 *     [1500,500]<0,500,0>晴
 *
 * 期望：两行，第一行 3 个逐字；tags["ti"]=="测试"；语言轨样例
 * [0,1000]<0,500,0>雨<0,500,1>Rain 得到 text="雨"、translation="Rain"。
 */
object KrcParser {

    private val LINE = Regex("""^\s*\[(\d+),(\d+)\](.*)""")
    private val TAG = Regex("""^\s*\[([A-Za-z][A-Za-z0-9_]*):([^\]]*)\]\s*""")
    private val WORD = Regex("""<(\d+),(\d+),(\d+)>""")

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
            val second = StringBuilder()
            val roma = StringBuilder()
            var cursor = 0
            for (m in marks) {
                if (m.range.first < cursor) continue
                val text = unescape(content.substring(cursor, m.range.first))
                cursor = m.range.last + 1
                val offset = m.groupValues[1].toIntOrNull() ?: 0
                val dur = m.groupValues[2].toIntOrNull() ?: 0
                when (val lang = m.groupValues[3].toIntOrNull() ?: 0) {
                    0 -> words.add(LyricWordTiming(text, start + offset, start + offset + dur))
                    1 -> second.append(text)
                    else -> if (lang >= 2) roma.append(text) else second.append(text)
                }
            }
            val tail = unescape(content.substring(cursor.coerceAtMost(content.length)))
            if (tail.isNotBlank()) {
                val at = words.lastOrNull()?.endMs ?: start
                words.add(LyricWordTiming(tail, at, at))
            }
            if (words.isEmpty()) {
                // 整行只有第二语言轨：按译文行处理，挂到时间最近的上一行
                val text = (second.toString() + roma).trim()
                val at = rows.indexOfLast { kotlin.math.abs(it.startMs - start) <= 500 }
                if (text.isNotEmpty() && at >= 0 && rows[at].translation == null) {
                    rows[at] = rows[at].copy(translation = text)
                }
                continue
            }
            words[0] = words[0].copy(text = words[0].text.trimStart())
            val last = words.lastIndex
            words[last] = words[last].copy(text = words[last].text.trimEnd())
            val timed = words.filter { it.text.isNotEmpty() }
            val text = timed.joinToString("") { it.text }
            if (text.isBlank()) continue
            val end = maxOf(start + duration, timed.lastOrNull()?.endMs ?: start)
            rows.add(
                LyricDocumentLine(
                    text = text,
                    startMs = start,
                    endMs = end,
                    words = timed,
                    translation = second.toString().trim().ifEmpty { null },
                    roma = roma.toString().trim().ifEmpty { null },
                ),
            )
        }
        val shift = tags["offset"]?.toIntOrNull() ?: 0
        val lines = if (shift == 0) rows.toList() else rows.map { row ->
            row.copy(
                startMs = (row.startMs + shift).coerceAtLeast(0),
                endMs = (row.endMs + shift).coerceAtLeast(0),
                words = row.words.map { w ->
                    w.copy(startMs = (w.startMs + shift).coerceAtLeast(0), endMs = (w.endMs + shift).coerceAtLeast(0))
                },
            )
        }
        if (lines.isEmpty()) notes.add("KRC 里没有解析出任何带时间的行（传进来的可能是未解密的密文）")
        return LyricDocument(LyricFormat.KRC, lines.sortedBy { it.startMs }, tags, notes)
    }

    private fun unescape(s: String): String = s
        .replace("&#10;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", QUOTE)

    private val QUOTE: String = 34.toChar().toString()
}
