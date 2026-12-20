package btm.m.auraplayer.lyrics

import org.junit.Assert.assertEquals
import org.junit.Test

/** Some tag editors put a romanisation at the main line's timestamp as a plain third row. */
class InlineRomaTest {
    private val body = """
        [00:01.885]<00:01.885>諦<00:02.341>め<00:02.477>切<00:02.549>っ<00:02.621>て<00:02.773>し<00:02.917>ま<00:02.997>っ<00:03.077>た<00:03.301>
        [00:01.885]已经彻底放弃了
        [00:01.885]a ki ra me ki 't te shi ma 't ta
        [00:03.477]<00:03.477>一<00:03.749>つ<00:03.885> <00:03.885>揺<00:04.014>ら<00:04.142>ぐ<00:04.277>心<00:04.653>の<00:04.789>音<00:05.149>
        [00:03.477]只剩唯一的心声还在动摇
        [00:03.477]hi to tsu   yu ra gu ko ko ro no o to
    """.trimIndent()

    @Test fun sameStartLatinLineBecomesTheMainLineRoma() {
        val lines = LyricParse.parse(body)
        assertEquals(2, lines.size)
        assertEquals("諦め切ってしまった", lines[0].text)
        assertEquals("已经彻底放弃了", lines[0].translation)
        assertEquals("a ki ra me ki 't te shi ma 't ta", lines[0].roma)
        assertEquals("一つ 揺らぐ心の音", lines[1].text)
        assertEquals("hi to tsu yu ra gu ko ko ro no o to", lines[1].roma)
    }
}
