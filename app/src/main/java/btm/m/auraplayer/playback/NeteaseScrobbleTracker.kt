// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.playback

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import btm.m.auraplayer.AuraApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Tracks actual listening time inside [PlaybackService], persists Aura Player's local
 * listening records, and settles completed NetEase rounds through NCBL or the legacy
 * weblog transport (SPlayer-Next PR #43 / #288).
 */
internal class NeteaseScrobbleTracker(
    private val app: AuraApplication,
) {
    private data class ActiveTrack(
        val songId: Long,
        val sourceId: Long,
        val title: String,
        val artist: String,
        val album: String,
        val albumId: Long,
        val artistId: Long,
        val artwork: String,
        var durationMs: Long,
        val userId: Long,
    )

    companion object {
        private const val TAG = "NeteaseScrobble"

        /** NetEase check-in threshold from SPlayer-Next: min(duration / 2, 240s). */
        internal fun neteaseCheckinThresholdMs(durationSec: Int): Long =
            if (durationSec > 0) minOf(durationSec * 500L, 240_000L) else Long.MAX_VALUE

        internal fun durationSec(durationMs: Long): Int =
            if (durationMs > 0L) (durationMs / 1000.0).roundToInt() else 0

        /** A settled round reports its final listening time, rounded and capped at duration. */
        internal fun settledPlayedSec(playedMs: Long, durationSec: Int): Int {
            val rounded = (playedMs.coerceAtLeast(0L) / 1000.0).roundToInt().coerceAtLeast(1)
            return if (durationSec > 0) rounded.coerceAtMost(durationSec) else rounded
        }
    }

    private val reportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val uploadMutex = Mutex()
    private var active: ActiveTrack? = null
    private var lastPositionMs: Long = 0L

    private val progress = PlayProgress<ActiveTrack>(
        computeThresholdMs = ::neteaseCheckinThresholdMs,
        shouldFire = {
            val settings = app.settings.value
            !settings.cloudDisabled && settings.neteaseScrobbleEnabled
        },
        onSettle = { track, playedMs, fired ->
            if (fired) submitSettledRound(track, playedMs)
        },
        nowMs = { SystemClock.elapsedRealtime() },
    )

    fun syncInitial(player: Player) {
        progress.reset()
        lastPositionMs = 0L
        val next = extractTrack(player.currentMediaItem, player.duration, player.isPlaying)
        active = next
        progress.load(durationSec(next?.durationMs ?: 0L), next, player.isPlaying)
    }

    /** Called for an automatic queue transition, including repeat-one of the same song. */
    fun onAutoTransition(player: Player) {
        replaceTrack(player)
    }

    fun onMediaItemTransition(player: Player) {
        val nextId = parseNeteaseSongId(player.currentMediaItem)
        val current = active
        if (current != null && current.songId == nextId) {
            // The automatic transition was already handled above; do not open a second round.
            updatePlayingState(player)
            return
        }
        replaceTrack(player)
    }

    fun onPlaybackStateChanged(player: Player) {
        if (player.playbackState == Player.STATE_ENDED) {
            progress.end()
            active = null
            lastPositionMs = 0L
        } else {
            updatePlayingState(player)
        }
    }

    fun onTick(player: Player) {
        val itemId = parseNeteaseSongId(player.currentMediaItem)
        val current = active
        if (current == null) {
            if (itemId != null) replaceTrack(player)
            return
        }
        if (current.songId != itemId) {
            replaceTrack(player)
            return
        }
        updatePlayingState(player)
        val position = player.currentPosition.coerceAtLeast(0L)
        if (progress.hasFired()) {
            val limit = progress.thresholdMs()
            val returnedBeforeThreshold = lastPositionMs >= limit && position < limit
            val jumpedBack = position + 1000L < lastPositionMs
            if (position < limit && (returnedBeforeThreshold || jumpedBack)) {
                // Replaying the same song settles the completed round, then starts a new one.
                progress.flush()
                progress.rearm()
            }
        }
        lastPositionMs = position
        progress.tick()
    }

    /** Best-effort exit settlement; the network request is owned by the IO scope. */
    fun flushOnStop() {
        progress.flush()
    }

    private fun replaceTrack(player: Player) {
        val next = extractTrack(player.currentMediaItem, player.duration, player.isPlaying)
        active = next
        lastPositionMs = 0L
        // load() settles the previous round with its final accumulated listening time.
        progress.load(durationSec(next?.durationMs ?: 0L), next, player.isPlaying)
    }

    private fun updatePlayingState(player: Player) {
        val session = active ?: return
        if (player.duration > 0L && session.durationMs <= 0L) {
            session.durationMs = player.duration
            progress.updateDuration(durationSec(session.durationMs))
        }
        progress.setPlaying(player.isPlaying)
    }

    private fun submitSettledRound(session: ActiveTrack, playedMs: Long) {
        val totalSec = durationSec(session.durationMs)
        val playedSec = settledPlayedSec(playedMs, totalSec)
        val effectiveTotalSec = totalSec.coerceAtLeast(playedSec)
        val timestampMs = System.currentTimeMillis()
        // Persistence and network upload stay off the player callback thread.
        reportScope.launch {
            val recordId = runCatching {
                app.neteaseListenStore.record(
                    userId = session.userId,
                    songId = session.songId,
                    title = session.title,
                    artist = session.artist,
                    album = session.album,
                    albumId = session.albumId,
                    artistId = session.artistId,
                    artwork = session.artwork,
                    durationSec = effectiveTotalSec,
                    playedSec = playedSec,
                    timestampMs = timestampMs,
                    synced = false,
                )
            }.onFailure { err ->
                Log.w(TAG, "NetEase listen record failed for song ${session.songId}", err)
            }.getOrNull()

            val settings = app.settings.value
            if (settings.cloudDisabled || !settings.neteaseScrobbleEnabled || app.cookie.isBlank()) {
                return@launch
            }

            val stream = PlaybackStreams.records[session.songId]
            val bitrateKbps = stream?.bitrate?.let { if (it > 1000) it / 1000 else it }?.takeIf { it > 0 } ?: 320
            val level = stream?.level?.takeIf { it.isNotBlank() } ?: "exhigh"
            val effectiveSourceId = when {
                session.sourceId > 0L -> session.sourceId
                session.albumId > 0L -> session.albumId
                else -> session.songId
            }

            val ok = uploadMutex.withLock {
                runCatching {
                    app.api.scrobble(
                        songId = session.songId,
                        sourceId = effectiveSourceId,
                        playedSec = playedSec,
                        totalSec = effectiveTotalSec,
                        title = session.title,
                        artist = session.artist,
                        bitrateKbps = bitrateKbps,
                        level = level,
                        mode = settings.neteaseScrobbleMode,
                    )
                }.onFailure { err ->
                    Log.w(TAG, "NetEase scrobble failed for song ${session.songId}", err)
                }.getOrDefault(false)
            }
            if (ok && recordId != null) {
                app.neteaseListenStore.markSynced(recordId)
            } else {
                Log.w(TAG, "NetEase scrobble rejected for song ${session.songId}")
            }
        }
    }

    private fun extractTrack(item: MediaItem?, playerDurationMs: Long, isPlaying: Boolean): ActiveTrack? {
        val songId = parseNeteaseSongId(item) ?: return null
        val md = item?.mediaMetadata ?: return null
        val extras = md.extras
        val durationMs = (md.durationMs ?: 0L).takeIf { it > 0L } ?: playerDurationMs.coerceAtLeast(0L)
        val userId = app.activeStoredAccount()?.userId ?: 0L
        return ActiveTrack(
            songId = songId,
            sourceId = extras?.getLong("sourceId") ?: 0L,
            title = md.title?.toString().orEmpty(),
            artist = md.artist?.toString().orEmpty(),
            album = md.albumTitle?.toString().orEmpty(),
            albumId = extras?.getLong("albumId") ?: 0L,
            artistId = extras?.getLong("artistId") ?: 0L,
            artwork = md.artworkUri?.toString().orEmpty(),
            durationMs = durationMs,
            userId = userId,
        )
    }

    private fun parseNeteaseSongId(item: MediaItem?): Long? {
        item?.mediaMetadata?.extras?.getLong("neteaseSongId")?.takeIf { it > 0L }?.let { return it }
        val uri = item?.localConfiguration?.uri ?: return null
        if (uri.scheme != "aura" || uri.host != "netease") return null
        return uri.lastPathSegment?.toLongOrNull()?.takeIf { it > 0L }
    }
}
