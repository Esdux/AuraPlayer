// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricWrapTest {

    /** 等宽模型：1 个字符 = 10px */
    private val measure: (String) -> Float = { s -> s.length * 10f }

    @Test
    fun empty_and_blank_return_empty() {
        assertTrue(LyricWrap.wrap("", 100f, measure).isEmpty())
        assertTrue(LyricWrap.wrap("   ", 100f, measure).isEmpty())
    }

    @Test
    fun single_short_line_unchanged() {
        assertEquals(listOf("hello"), LyricWrap.wrap("hello", 100f, measure))
    }

    @Test
    fun latin_words_not_split() {
        // "hello world" = 110px > 100px，但单个词放得下 -> 只能在词间断
        val rows = LyricWrap.wrap("hello world", 100f, measure)
        assertEquals(2, rows.size)
        assertEquals("hello", rows[0])
        assertEquals("world", rows[1])
    }

    @Test
    fun cjk_breaks_per_character_and_balances() {
        // 11 个字 110px、可用 100px：贪心是 10+1，均衡后应接近
        val rows = LyricWrap.wrap("一二三四五六七八九十一", 100f, measure)
        assertEquals(2, rows.size)
        assertEquals("一二三四五六七八九十一", rows.joinToString(""))
        rows.forEach { assertTrue("row exceeds width: " + it, it.length * 10f <= 100f) }
        val lens = rows.map { it.length }
        assertTrue("rows should be balanced but got " + lens, lens.max() - lens.min() <= 1)
    }

    @Test
    fun kinsoku_forbid_line_start() {
        // 句号不能落在行首 -> 悬挂到上一行尾
        val rows = LyricWrap.wrap("abcdef。ghi", 70f, measure)
        assertTrue(rows[0].endsWith("。"))
        assertFalse(rows[1].startsWith("。"))
    }

    @Test
    fun kinsoku_forbid_line_end() {
        // 左括号不能落在行尾 -> 挪到下一行首
        val rows = LyricWrap.wrap("abc（def", 60f, measure)
        assertFalse(rows[0].endsWith("（"))
        assertTrue(rows[1].startsWith("（"))
    }

    @Test
    fun rows_are_balanced() {
        val rows = LyricWrap.wrap("一二三四五六七八九十一二三四五", 80f, measure)
        assertEquals(2, rows.size)
        val lens = rows.map { it.length }
        assertTrue("rows should be balanced but got " + lens, lens.max() - lens.min() <= 1)
        assertTrue("row exceeds width: " + rows, rows.all { it.length * 10f <= 80f })
    }

    @Test
    fun balanced_keeps_row_count() {
        val text = "one two three four five six seven eight"
        val full = LyricWrap.wrap(text, 100f, measure, WrapPolicy.SPLAYER)
        val smart = LyricWrap.wrap(text, 100f, measure)
        assertTrue("smart wrap must not add rows", smart.size <= full.size)
    }

    @Test
    fun long_latin_word_split_by_char() {
        val rows = LyricWrap.wrap("supercalifragilistic", 50f, measure)
        assertTrue(rows.size > 1)
        rows.forEach { assertTrue("row too long: " + it, it.length <= 5) }
    }

    @Test
    fun detailed_preserves_offsets() {
        // "hello world" = 110px 超宽 -> 2 行：hello / world foo
        val detailed = LyricWrap.wrapDetailed("hello world foo", 100f, measure)
        assertEquals(2, detailed.size)
        assertEquals("hello", detailed[0].text)
        assertEquals(0, detailed[0].start)
        assertEquals(5, detailed[0].end)
        assertEquals("world foo", detailed[1].text)
        assertEquals(6, detailed[1].start)
        assertEquals(15, detailed[1].end)
    }

    @Test
    fun join_preserves_all_characters() {
        val text = "我们在过去的美好 That's the reason 这是我讨厌"
        val rows = LyricWrap.wrap(text, 120f, measure)
        assertEquals(text.replace(" ", ""), rows.joinToString("").replace(" ", ""))
    }
}