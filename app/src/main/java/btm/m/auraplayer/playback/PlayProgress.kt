// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.playback

/**
 * Monotonic playback-round accumulator adapted from SPlayer-Next PR #288.
 *
 * [onThreshold] fires once as soon as a round qualifies, while [onSettle] reports the
 * round's final accumulated listening time when it is settled. A settled round cannot
 * report twice; [flush] settles without stopping an active round, and [rearm] starts a
 * fresh round for a replay of the same track.
 */
internal class PlayProgress<T : Any>(
    private val computeThresholdMs: (durationSec: Int) -> Long,
    private val shouldFire: () -> Boolean = { true },
    private val onThreshold: (payload: T, playedMs: Long) -> Unit = { _, _ -> },
    private val onSettle: (payload: T, playedMs: Long, fired: Boolean) -> Unit = { _, _, _ -> },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var payload: T? = null
    private var durationSec: Int = 0
    private var playedMs: Long = 0L
    private var playSince: Long? = null
    private var fired: Boolean = false
    private var settled: Boolean = false

    val activePayload: T? get() = payload

    fun elapsedMs(): Long =
        playedMs + (playSince?.let { (nowMs() - it).coerceAtLeast(0L) } ?: 0L)

    fun thresholdMs(): Long =
        payload?.let { computeThresholdMs(durationSec).takeIf { it > 0L } ?: Long.MAX_VALUE }
            ?: Long.MAX_VALUE

    private fun maybeFire() {
        val current = payload ?: return
        if (fired) return
        val played = elapsedMs()
        if (played < thresholdMs()) return
        if (!shouldFire()) return
        fired = true
        onThreshold(current, played)
    }

    private fun settle() {
        val since = playSince
        if (since != null) {
            playedMs += (nowMs() - since).coerceAtLeast(0L)
            playSince = null
        }
        maybeFire()
        val current = payload ?: return
        if (settled) return
        settled = true
        onSettle(current, playedMs, fired)
    }

    private fun clear() {
        payload = null
        durationSec = 0
        playedMs = 0L
        playSince = null
        fired = false
        settled = false
    }

    /** Loads a new round, settling the previous one first. A null payload stops timing. */
    fun load(durationSec: Int, nextPayload: T?, playing: Boolean) {
        settle()
        clear()
        payload = nextPayload
        this.durationSec = durationSec.coerceAtLeast(0)
        playSince = if (nextPayload != null && playing) nowMs() else null
    }

    fun updateDuration(durationSec: Int) {
        if (payload == null) return
        this.durationSec = durationSec.coerceAtLeast(0)
        maybeFire()
    }

    fun setPlaying(playing: Boolean) {
        val current = payload ?: return
        if (playing) {
            if (playSince == null) playSince = nowMs()
        } else {
            val since = playSince
            if (since != null) {
                playedMs += (nowMs() - since).coerceAtLeast(0L)
                playSince = null
            }
        }
        if (current === payload) maybeFire()
    }

    fun tick() = maybeFire()

    /** Starts a new round for the same track while preserving whether it is playing. */
    fun rearm() {
        if (payload == null) return
        val wasPlaying = playSince != null
        playedMs = 0L
        fired = false
        settled = false
        playSince = if (wasPlaying) nowMs() else null
    }

    /** Natural end: settle and clear the round. */
    fun end() {
        settle()
        clear()
    }

    /** Settle the current round without clearing it; later playback keeps accumulating. */
    fun flush() {
        val wasPlaying = playSince != null
        settle()
        if (wasPlaying) playSince = nowMs()
    }

    fun reset() = clear()

    fun hasFired(): Boolean = fired
}
