package btm.m.auraplayer.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricAutoUpgradeTest {
    private fun lines(vararg texts: String): List<LyricLine> =
        LyricParse.parse(texts.mapIndexed { index, text -> "[%02d:00.00]%s".format(index, text) }.joinToString("\n"))

    @Test fun sameContentUpgradesToHigherFormat() {
        val current = lines("hello world", "second line")
        val next = lines("hello world", "second line")
        assertTrue(shouldUpgrade(current, next, LyricFormat.LRC, LyricFormat.KRC))
    }

    @Test fun pureInstrumentalIsNotReplacedByHighDifferenceOnlineLyrics() {
        val current = lines("纯音乐，请欣赏")
        val next = lines("这是另一首歌曲的完整歌词", "里面有很多完全不同的内容", "还有很多别的句子")
        assertTrue(lyricContentDifference(current, next) >= 0.10)
        assertFalse(shouldUpgrade(current, next, LyricFormat.LRC, LyricFormat.KRC))
    }

    @Test fun sameFormatDoesNotUpgrade() {
        val current = lines("相同歌词")
        val next = lines("相同歌词")
        assertFalse(shouldUpgrade(current, next, LyricFormat.LRC, LyricFormat.LRC))
    }

    @Test fun lowerPriorityFormatDoesNotUpgradeEvenWithSameContent() {
        val current = lines("相同歌词")
        val next = lines("相同歌词")
        assertFalse(shouldUpgrade(current, next, LyricFormat.KRC, LyricFormat.LRC))
    }

    @Test fun customPriorityControlsWhichFormatIsHigher() {
        val current = lines("相同歌词")
        val next = lines("相同歌词")
        val priority = listOf(LyricFormat.LRC, LyricFormat.KRC)
        assertFalse(shouldUpgrade(current, next, LyricFormat.LRC, LyricFormat.KRC, priority))
        assertTrue(shouldUpgrade(current, next, LyricFormat.KRC, LyricFormat.LRC, priority))
    }

    @Test fun differenceBoundaryIsStrictlyLessThanTenPercent() {
        val current = lines("abcdefghij")
        val nextNine = lines("abcdefghi")
        val nextTen = lines("abcdefghij")
        val nextEleven = lines("abcdefghijk")
        assertEquals(0.1, lyricContentDifference(current, nextNine), 1e-9)
        assertFalse(shouldUpgrade(current, nextNine, LyricFormat.LRC, LyricFormat.KRC))
        assertTrue(shouldUpgrade(current, nextTen, LyricFormat.LRC, LyricFormat.KRC))
        assertTrue(lyricContentDifference(current, nextEleven) < 0.10)
        assertTrue(shouldUpgrade(current, nextEleven, LyricFormat.LRC, LyricFormat.KRC))
    }

    @Test fun tagsBracketsPunctuationAndLineBreaksAreIgnored() {
        val current = lines("Hello, world! (Chorus)")
        val next = lines("<00:01>hello world")
        assertEquals(0.0, lyricContentDifference(current, next), 1e-9)
    }

    @Test fun differentLineBreaksDoNotChangeMultisetDifference() {
        val current = lines("abc", "def")
        val next = lines("abcdef")
        assertEquals(0.0, lyricContentDifference(current, next), 1e-9)
    }
}
