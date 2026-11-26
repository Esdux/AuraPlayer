package btm.m.auraplayer.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 网易云歌词源：/api/song/lyric/v1 带逐字参数。
 *
 * 本仓 NcmLyrics 的取词 URL 固定写 yv=0（不请求逐字），所以只回 LRC —— 这正是用户看到的
 * 「只有逐行」。本源用同一端点但 yv=1（SPlayer 的 lyric_new 同名参数），拿 yrc；
 * yrc 缺失才用 lrc。搜索走老 web 客户端的 /api/search/get，无需加密或签名。
 */
object NeteaseLyricSource {

    private const val SOURCE = "netease"
    private const val TAG = "NeteaseLyric"

    private const val SEARCH = "https://music.163.com/api/search/get?s=%s&type=1&limit=10"
    /** yv=1 才是逐字 yrc；ytv/yrv 留 0，副轨单独取回。 */
    private const val LYRIC =
        "https://music.163.com/api/song/lyric/v1?id=%s&cp=false&lv=0&kv=0&tv=0&rv=0&yv=1&ytv=0&yrv=1"

    private val HEADERS = arrayOf(
        "User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)",
        "Referer", "https://music.163.com/",
        "Accept-Encoding", "identity",
    )

    /**
     * 按曲目信息取网易云歌词。
     * @param title 曲名
     * @param artist 歌手
     * @param album 专辑
     * @param durationMs 时长（毫秒）
     * @param neteaseId 网易云歌曲 id；给了就按 id 直取
     * @returns 统一结果；未命中为 null 并打一行 warn
     */
    suspend fun fetch(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        neteaseId: String? = null,
    ): LyricSourcePayload? = withContext(Dispatchers.IO) {
        runCatching { load(title, artist, album, durationMs, neteaseId) }.getOrElse { error ->
            LyricSourceResult.logMiss(SOURCE, error.toString())
            null
        }
    }

    /** 手动匹配用：网易云按名搜索的候选。 */
    suspend fun list(terms: String): List<LyricSourceHub.HubCandidate> = withContext(Dispatchers.IO) {
        runCatching {
            parseSongs(searchJson(terms)).map { candidate ->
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
        neteaseId: String?,
    ): LyricSourcePayload? {
        if (title.isBlank() && neteaseId.isNullOrBlank()) {
            LyricSourceResult.logMiss(SOURCE, "empty title")
            return null
        }
        val id = neteaseId?.takeIf { it.toLongOrNull() != null } ?: search(
            listOf(title, artist).filter { it.isNotBlank() }.joinToString(" "),
            title,
            artist,
            album,
            durationMs,
        )
        if (id == null) {
            LyricSourceResult.logMiss(SOURCE, "no match")
            return null
        }
        val json = get(String.format(LYRIC, id))
        if (json == null) {
            LyricSourceResult.logMiss(SOURCE, "lyric request failed")
            return null
        }
        val root = runCatching { JSONObject(json) }.getOrNull()
        if (root == null) {
            LyricSourceResult.logMiss(SOURCE, "bad json")
            return null
        }
        val yrc = slot(root, "yrc")
        val lrc = slot(root, "lrc")
        val body = yrc ?: lrc
        if (body == null) {
            LyricSourceResult.logMiss(SOURCE, "empty lyric slot")
            return null
        }
        val payload = LyricSourceResult.of(
            source = SOURCE,
            text = body,
            formatHint = if (yrc != null) "YRC" else "LRC",
            translation = slot(root, "tlyric"),
            roma = slot(root, "romalrc"),
        )
        if (payload == null) {
            LyricSourceResult.logMiss(SOURCE, "no timed lines")
            return null
        }
        LyricSourceResult.logLine(payload.result)
        return payload
    }

    /** 搜索并挑最像的一首；识别不出就 null。 */
    private fun search(
        terms: String,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
    ): String? {
        val candidates = parseSongs(searchJson(terms))
        if (candidates.isEmpty()) return null
        val wanted = LyricMatch.Wanted(NcmLyrics.build(title, artist, album, durationMs))
        val pick = LyricMatch.best(candidates, wanted)
        if (!pick.passes()) return null
        return pick.candidate?.id
    }

    private fun searchJson(terms: String): String? {
        if (terms.isBlank()) return null
        return get(String.format(SEARCH, URLEncoder.encode(terms, "UTF-8")))
    }

    /** /api/search/get 的 result.songs[] → 打分用的候选。 */
    private fun parseSongs(text: String?): List<LyricMatch.Candidate> {
        if (text.isNullOrBlank()) return emptyList()
        val songs = runCatching {
            JSONObject(text).optJSONObject("result")?.optJSONArray("songs")
        }.getOrNull() ?: return emptyList()
        val candidates = ArrayList<LyricMatch.Candidate>(songs.length())
        for (i in 0 until songs.length()) {
            val o = songs.optJSONObject(i) ?: continue
            val id = o.optLong("id", 0L)
            if (id <= 0L) continue
            val artists = o.optJSONArray("artists")
            val names = ArrayList<String>()
            for (k in 0 until (artists?.length() ?: 0)) {
                val a = artists?.optJSONObject(k) ?: continue
                val name = a.optString("name", "")
                if (name.isNotBlank()) names.add(name)
            }
            val albumName = o.optJSONObject("album")?.optString("name", "").orEmpty()
            candidates.add(
                LyricMatch.Candidate(
                    id.toString(),
                    o.optString("name", ""),
                    names.joinToString(" / "),
                    albumName,
                    o.optLong("duration", 0L),
                    null,
                )
            )
        }
        return candidates
    }

    /** 响应里的一个歌词槽，缺失、空串或字符串 "null" 都算没有。 */
    private fun slot(root: JSONObject, key: String): String? {
        val o = root.optJSONObject(key) ?: return null
        val text = o.optString("lyric", "")
        if (text.isBlank() || text.trim() == "null") return null
        return text
    }

    private fun get(url: String): String? = runCatching {
        val raw = Http.request(url, TAG, null, *HEADERS)
        if (!raw.ok()) return@runCatching null
        raw.text()
    }.getOrNull()
}
