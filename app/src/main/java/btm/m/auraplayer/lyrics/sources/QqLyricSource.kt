package btm.m.auraplayer.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * QQ 音乐歌词源：fcg 网关 music.musichallSong.PlayLyricInfo / GetPlayLyricInfo。
 *
 * 链路照抄 SPlayer（electron/main/apis/qqmusic/modules/lyric.ts）与本仓 QqLyrics：
 * 参数 crypt=1 + qrc=1 让服务端回 hex 密文，QrcCrypt（Triple DES + zlib）解出 QRC；
 * 歌词请求不需要 zzc 签名，签名只用于 musics.fcg 搜索。
 *
 * 取词交给 QqLyrics.load（含按名搜索、打分、缓存），本类只负责统一出口与日志。
 */
object QqLyricSource {

    private const val SOURCE = "qq"

    /**
     * 按曲目信息取 QQ 音乐歌词。
     * @param title 曲名
     * @param artist 歌手
     * @param album 专辑
     * @param durationMs 时长（毫秒，用于服务端匹配）
     * @param qqId QQ 音乐自己的 songID；给了就按 id 直取，不再搜索
     * @returns 统一结果；未命中为 null 并打一行 warn
     */
    suspend fun fetch(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        qqId: String? = null,
    ): LyricSourcePayload? = withContext(Dispatchers.IO) {
        runCatching { load(title, artist, album, durationMs, qqId) }.getOrElse { error ->
            LyricSourceResult.logMiss(SOURCE, error.toString())
            null
        }
    }

    /** 手动匹配用：QQ 音乐按名搜索的候选。 */
    suspend fun list(terms: String): List<LyricSourceHub.HubCandidate> = withContext(Dispatchers.IO) {
        runCatching {
            val answered = booleanArrayOf(false)
            val found = QqLyrics.search(terms, answered).orEmpty()
            android.util.Log.i(
                "LyricSource",
                "qq search terms=" + terms + " answered=" + answered[0] + " hits=" + found.size,
            )
            found.map { candidate ->
                LyricSourceHub.HubCandidate(
                    source = SOURCE,
                    id = candidate.id,
                    title = candidate.title,
                    artist = candidate.artist,
                    album = candidate.album,
                    durationMs = candidate.durationMs,
                )
            }
        }.getOrElse { error ->
            LyricSourceResult.logMiss(SOURCE, "search failed: " + error)
            emptyList()
        }
    }

    private fun load(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        qqId: String?,
    ): LyricSourcePayload? {
        if (title.isBlank()) {
            LyricSourceResult.logMiss(SOURCE, "empty title")
            return null
        }
        val query = if (qqId.isNullOrBlank()) NcmLyrics.build(title, artist, album, durationMs)
        else NcmLyrics.Query(title, artist, album, durationMs, qqId)
        val found = QqLyrics.load(query)
        if (found == null) {
            LyricSourceResult.logMiss(SOURCE, "no match")
            return null
        }
        val body = found.body
        if (body.isNullOrBlank()) {
            LyricSourceResult.logMiss(SOURCE, "empty body")
            return null
        }
        // QqLyrics 把 QRC 收敛成 yrc 形状（带逐字）；没有逐字时就是 LRC。
        val payload = LyricSourceResult.of(
            source = SOURCE,
            text = body,
            formatHint = if (found.words) "YRC" else "LRC",
            translation = found.translation,
            roma = found.roma,
        )
        if (payload == null) {
            LyricSourceResult.logMiss(SOURCE, "no timed lines")
            return null
        }
        LyricSourceResult.logLine(payload.result)
        return payload
    }
}
