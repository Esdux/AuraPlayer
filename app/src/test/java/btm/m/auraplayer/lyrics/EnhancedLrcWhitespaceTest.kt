package btm.m.auraplayer.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** QRC -> enhanced LRC converters emit spaces as their own timed syllables; they must not stall fills. */
class EnhancedLrcWhitespaceTest {
    private val body = """
        [00:04.748] <00:04.748>I<00:04.838> <00:04.838>can't<00:05.258> <00:05.258>rely<00:06.048> <00:06.048>on<00:06.708> <00:06.708>you<00:09.578>
        [00:04.748]我不能依赖你
        [00:10.000] <00:10.000>I<00:10.000> <00:10.048>can't<00:10.428> <00:10.428>rely<00:11.198> <00:11.198>on<00:11.888> <00:11.888>you<00:13.068>
        [00:10.000]我不能依赖你
    """.trimIndent()

    @Test fun whitespaceSyllablesAreMergedIntoThePreviousWord() {
        val lines = LyricParse.parse(body)
        assertEquals(2, lines.size)
        val line = lines[0]
        assertTrue(line.hasWords())
        assertEquals(4748, line.start)
        assertEquals(9578, line.end)
        assertEquals(5, line.getSyllableStarts().size)
        assertEquals("I can't rely on you", line.text)
    }

    @Test fun fillAdvancesInsideTheNextWordInsteadOfWaitingForItToEnd() {
        val lines = LyricParse.parse(body)
        val line = lines[0]
        // 5000ms is inside "can't" (4838..5258). Before the fix the space syllable 4838..5258
        // swallowed this whole span and the visible text stayed at the end of "I ".
        val progress = line.sungChars(5000)
        assertTrue("fill should be inside the second word, was " + progress, progress > 2.5f)
    }

    @Test fun zeroDurationFirstWordIsClosedOnlyToTheNextWord() {
        val lines = LyricParse.parse(body)
        val line = lines[1]
        assertEquals(5, line.getSyllableStarts().size)
        // The zero-length first word closes at the next word's start (10048), not at the line end.
        assertEquals(10048, line.getSyllableEnds()[0])
        // At 11000ms "rely" (10428..11198) is being sung. Before the fix the zero-length space
        // after "can't" was stretched to 11198, so the fill stayed at the end of "can't ".
        val progress = line.sungChars(11000)
        assertTrue("fill should be inside rely, was " + progress, progress > 8.5f)
    }
}
