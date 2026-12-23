package btm.m.auraplayer.playback

import org.junit.Assert.*
import org.junit.Test

class PlayProgressTest {
    @Test
    fun thresholdOnlyRegistersWhileSettleReportsFinalDuration() {
        var now = 0L
        val reached = mutableListOf<String>()
        val settled = mutableListOf<Pair<String, Pair<Long, Boolean>>>()
        val progress = PlayProgress<String>(
            computeThresholdMs = { 128_000L },
            onThreshold = { track, _ -> reached += track },
            onSettle = { track, ms, fired -> settled += track to (ms to fired) },
            nowMs = { now },
        )
        progress.load(256, "A", true)
        now = 128_000L
        progress.tick()
        assertEquals(listOf("A"), reached)
        assertTrue(settled.isEmpty())
        now = 256_000L
        progress.end()
        assertEquals(1, settled.size)
        assertEquals("A", settled[0].first)
        assertEquals(256_000L, settled[0].second.first)
        assertTrue(settled[0].second.second)
        assertEquals(256, NeteaseScrobbleTracker.settledPlayedSec(settled[0].second.first, 256))
    }

    @Test
    fun pausedTimeDoesNotCountTowardThreshold() {
        var now = 0L
        val reached = mutableListOf<String>()
        val settled = mutableListOf<Long>()
        val progress = PlayProgress<String>(
            computeThresholdMs = { 10_000L },
            onThreshold = { track, _ -> reached += track },
            onSettle = { _, ms, _ -> settled += ms },
            nowMs = { now },
        )
        progress.load(100, "A", true)
        now = 4_000L
        progress.setPlaying(false)
        now = 60_000L
        progress.tick()
        assertTrue(reached.isEmpty())
        progress.setPlaying(true)
        now = 66_000L
        progress.end()
        assertEquals(listOf(10_000L), settled)
        assertEquals(listOf("A"), reached)
    }

    @Test
    fun loadingAnotherTrackSettlesPreviousAtThatMoment() {
        var now = 0L
        val settled = mutableListOf<Pair<String, Long>>()
        val progress = PlayProgress<String>(
            computeThresholdMs = { 0L },
            onSettle = { track, ms, _ -> settled += track to ms },
            nowMs = { now },
        )
        progress.load(100, "A", true)
        now = 42_000L
        progress.load(100, "B", true)
        assertEquals(listOf("A" to 42_000L), settled)
        now = 59_500L
        progress.end()
        assertEquals(listOf("A" to 42_000L, "B" to 17_500L), settled)
        assertFalse(progress.hasFired())
    }

    @Test
    fun flushSettlesOnlyOnceAndEndDoesNotDuplicate() {
        var now = 0L
        val settled = mutableListOf<Long>()
        val progress = PlayProgress<String>(
            computeThresholdMs = { 0L },
            onSettle = { _, ms, _ -> settled += ms },
            nowMs = { now },
        )
        progress.load(100, "A", true)
        now = 30_000L
        progress.flush()
        now = 55_000L
        progress.end()
        assertEquals(listOf(30_000L), settled)
    }

    @Test
    fun disabledSwitchDoesNotConsumeRound() {
        var now = 0L
        var enabled = false
        val settled = mutableListOf<Boolean>()
        val progress = PlayProgress<String>(
            computeThresholdMs = { 500L },
            shouldFire = { enabled },
            onSettle = { _, _, fired -> settled += fired },
            nowMs = { now },
        )
        progress.load(100, "A", true)
        progress.tick()
        assertFalse(progress.hasFired())
        enabled = true
        now = 5_000L
        progress.tick()
        assertTrue(progress.hasFired())
        now = 20_000L
        progress.end()
        assertEquals(listOf(true), settled)
    }

    @Test
    fun flushKeepsAccumulatingWithoutASecondSettlement() {
        var now = 0L
        val settled = mutableListOf<Long>()
        val progress = PlayProgress<String>(
            computeThresholdMs = { 0L },
            onSettle = { _, ms, _ -> settled += ms },
            nowMs = { now },
        )
        progress.load(100, "A", true)
        now = 30_000L
        val beforeFlush = progress.elapsedMs()
        progress.flush()
        now = 60_000L
        assertTrue(progress.elapsedMs() > beforeFlush + 20_000L)
        progress.end()
        assertEquals(listOf(30_000L), settled)
    }

    @Test
    fun replaySettlesOldRoundThenStartsFreshRound() {
        var now = 0L
        val settled = mutableListOf<Long>()
        val progress = PlayProgress<String>(
            computeThresholdMs = { 0L },
            onSettle = { _, ms, _ -> settled += ms },
            nowMs = { now },
        )
        progress.load(100, "A", true)
        now = 30_000L
        progress.flush()
        progress.rearm()
        now = 60_000L
        progress.end()
        assertEquals(listOf(30_000L, 30_000L), settled)
    }

    @Test
    fun rearmedRoundBelowThresholdIsNotReportedAsFired() {
        var now = 0L
        val settled = mutableListOf<Boolean>()
        val progress = PlayProgress<String>(
            computeThresholdMs = { 20_000L },
            onSettle = { _, _, fired -> settled += fired },
            nowMs = { now },
        )
        progress.load(100, "A", true)
        now = 5_000L
        progress.flush()
        progress.rearm()
        progress.end()
        assertEquals(listOf(false, false), settled)
    }

    @Test
    fun neteaseThresholdAndSettlementFollowPr288() {
        assertEquals(15_000L, NeteaseScrobbleTracker.neteaseCheckinThresholdMs(30))
        assertEquals(128_000L, NeteaseScrobbleTracker.neteaseCheckinThresholdMs(256))
        assertEquals(240_000L, NeteaseScrobbleTracker.neteaseCheckinThresholdMs(600))
        assertEquals(Long.MAX_VALUE, NeteaseScrobbleTracker.neteaseCheckinThresholdMs(0))
        assertEquals(128, NeteaseScrobbleTracker.settledPlayedSec(128_000L, 256))
        assertEquals(256, NeteaseScrobbleTracker.settledPlayedSec(255_600L, 256))
        assertEquals(256, NeteaseScrobbleTracker.settledPlayedSec(999_000L, 256))
        assertEquals(1, NeteaseScrobbleTracker.settledPlayedSec(100L, 256))
    }
}
