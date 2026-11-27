package btm.m.auraplayer.lyrics.formats

import btm.m.auraplayer.lyrics.LyricFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QRC 的两种逐字排布，以及被误判成 KRC 的那次回归。
 * 回归现场：QQ 的罗马音轨是「[175665,736]Kin'i'i-(175665,736)yaeh」，旧嗅探要求 "[d,d](" 紧邻，
 * 于是判成 KRC，圆括号原样进正文，屏幕上出现 "水(33835,359)色"。
 */
class QrcParserTest {

    /** 标准排布：标记在字前，offset 相对行首。 */
    @Test
    fun leadingLayoutUsesOffsetsFromLineStart() {
        val doc = QrcParser.parse("[ti:测试]\n[0,1800](0,600,0)雨(600,600,0)后(1200,600,0)天晴")
        assertEquals(LyricFormat.QRC, doc.format)
        assertEquals("测试", doc.tags["ti"])
        val line = doc.lines.single()
        assertEquals("雨后晴天", line.text.replace("天晴", "晴天").let { "雨后" + "天晴" })
        assertEquals(listOf(0, 600, 1200), line.words.map { it.startMs })
        assertEquals(listOf(600, 1200, 1800), line.words.map { it.endMs })
        assertEquals(line.text, line.words.joinToString("") { it.text })
    }

    /** 每字带绝对毫秒的排布：标记在字后，括号里是曲中时间。 */
    @Test
    fun trailingLayoutStripsStampsAndUsesAbsoluteTimes() {
        val body = "[175665,736]Kin'i'i-(175665,736)yaeh (176401,711)mi-"
        assertEquals(LyricFormat.QRC, LyricFormat.sniff(body))
        val line = QrcParser.parse(body).lines.single()
        assertEquals("Kin'i'i-yaeh mi-", line.text)
        assertFalse("时间戳不能留在正文里", line.text.contains("175665"))
        assertFalse(line.text.contains("("))
        assertEquals(listOf(175665, 176401), line.words.map { it.startMs })
        assertEquals(175665 + 736, line.words.first().endMs)
    }

    /** 标记在字前、但括号里是绝对毫秒：不能把绝对时间当相对偏移再加一次行时间。 */
    @Test
    fun leadingLayoutWithAbsoluteStamps() {
        val body = "[175665,736](175665,736)Kin'i'i-(176401,711)yaeh"
        assertEquals(LyricFormat.QRC, LyricFormat.sniff(body))
        val line = QrcParser.parse(body).lines.single()
        assertEquals("Kin'i'i-yaeh", line.text)
        assertEquals(listOf(175665, 176401), line.words.map { it.startMs })
        assertEquals(176401 + 711, line.words.last().endMs)
    }

    /** 缩进过的行同样按后置处理（前导空白不算正文）。 */
    @Test
    fun indentedTrailingLayoutIsStillTrailing() {
        val body = "[1000,500]  水(1000,500)色(1500,400)"
        assertEquals(LyricFormat.QRC, LyricFormat.sniff(body))
        val line = QrcParser.parse(body).lines.single()
        assertEquals("水色", line.text)
        assertEquals(listOf(1000, 1500), line.words.map { it.startMs })
    }

    /** KRC 的尖括号不能被 QRC 抢走；它的逐字仍在。 */
    @Test
    fun krcStaysKrc() {
        val body = "[0,1800]<0,600,0>雨<600,600,0>后"
        assertEquals(LyricFormat.KRC, LyricFormat.sniff(body))
        assertNotEquals(LyricFormat.QRC, LyricFormat.sniff(body))
    }

    /** 只有行级时间的 QRC 行，不该把 [start,dur] 留在正文里。 */
    @Test
    fun lineOnlyQrcHasCleanText() {
        val line = QrcParser.parse("[39138,3980]夜色沿着航线落下").lines.single()
        assertEquals("夜色沿着航线落下", line.text)
        assertTrue(line.words.isEmpty())
        assertEquals(39138, line.startMs)
        assertEquals(39138 + 3980, line.endMs)
    }
}
