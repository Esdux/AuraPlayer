package btm.m.auraplayer.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.zip.InflaterInputStream

/**
 * 酷我歌词源：桌面客户端的 lrcx（逐字）优先，web openapi 的 LRC 兜底。
 *
 * 链路照抄本仓 KuwoLyrics（源自 HyperLyrics Enhanced 的 KuwoSource）：
 * lrcx 的请求串是 "user=12345,web,web,web&requester=localhost&req=1&rid=MUSIC_<rid>&lrcx=1"，
 * 用固定 key "yeelion" 异或后 base64 放在 URL 上；响应是 "tp=content" 头 + deflate + base64，
 * 解出来是 GB18030 的 lrcx 文本。没有签名参数。
 *
 * 解析交给 KuwoLyrics.parse（它负责把 <begin,dur> 标记换成逐字并挑出译文/音译行）。
 */
object KuwoLyricSource {

    private const val SOURCE = "kuwo"
    private const val TAG = "KuwoLyric"
    private const val LRCX_URL = "https://newlyric.kuwo.cn/newlyric.lrc"
    private const val OPEN_LYRIC_URL = "https://www.kuwo.cn/openapi/v1/www/lyric/getlyric"
    private const val SEARCH_URL = "https://www.kuwo.cn/openapi/v1/www/search/searchMusicBykeyWord"
    private val KEY = "yeelion".toByteArray(Charsets.US_ASCII)
    private val HEADERS = arrayOf(
        "User-Agent", "okhttp/3.10.0",
        "Referer", "https://www.kuwo.cn/",
        "Accept-Encoding", "identity",
    )

    /**
     * 按曲目信息取酷我歌词。
     * @param title 曲名
     * @param artist 歌手
     * @param album 专辑
     * @param durationMs 时长（毫秒）
     * @returns 统一结果；未命中为 null 并打一行 warn
     */
    suspend fun fetch(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
    ): LyricSourcePayload? = withContext(Dispatchers.IO) {
        runCatching { resolve(title, artist, album, durationMs, null) }.getOrElse { error ->
            LyricSourceResult.logMiss(SOURCE, error.toString())
            null
        }
    }

    /**
     * 按酷我 rid 直取（手动匹配选中的那条）。
     * @param rid 酷我音乐 id
     * @param title 曲名，仅用于日志与回落搜索
     */
    suspend fun fetchById(
        rid: String,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
    ): LyricSourcePayload? = withContext(Dispatchers.IO) {
        runCatching { resolve(title, artist, album, durationMs, rid) }.getOrElse { error ->
            LyricSourceResult.logMiss(SOURCE, error.toString())
            null
        }
    }

    /** 手动匹配用的候选：酷我 web 搜索的前若干条。 */
    suspend fun list(terms: String): List<LyricSourceHub.HubCandidate> = withContext(Dispatchers.IO) {
        runCatching {
            val answered = booleanArrayOf(false)
            KuwoLyrics.search(terms, answered).orEmpty().map { c ->
                LyricSourceHub.HubCandidate(
                    source = SOURCE,
                    id = c.id,
                    title = c.title,
                    artist = c.artist,
                    album = c.album,
                    durationMs = c.durationMs,
                )
            }
        }.getOrElse {
            LyricSourceResult.logMiss(SOURCE, "search failed: " + it)
            emptyList()
        }
    }

    private fun resolve(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        rid: String?,
    ): LyricSourcePayload? {
        var id = rid?.toLongOrNull()
        if (id == null) {
            if (title.isBlank()) {
                LyricSourceResult.logMiss(SOURCE, "empty title")
                return null
            }
            val terms = listOf(title, artist).filter { it.isNotBlank() }.joinToString(" ")
            val answered = booleanArrayOf(false)
            val found = runCatching { KuwoLyrics.search(terms, answered) }.getOrNull().orEmpty()
            if (found.isEmpty()) {
                LyricSourceResult.logMiss(SOURCE, "no match")
                return null
            }
            val wanted = LyricMatch.Wanted(NcmLyrics.build(title, artist, album, durationMs))
            val pick = LyricMatch.best(found, wanted)
            if (!pick.passes()) {
                LyricSourceResult.logMiss(SOURCE, "best under pass score")
                return null
            }
            id = pick.candidate?.id?.toLongOrNull()
        }
        if (id == null) {
            LyricSourceResult.logMiss(SOURCE, "no rid")
            return null
        }
        val raw = lyrics(id)
        if (raw.isNullOrBlank()) {
            LyricSourceResult.logMiss(SOURCE, "empty lyric")
            return null
        }
        val parsed = KuwoLyrics.parse(id.toString(), raw)
        if (parsed == null || parsed.body.isNullOrBlank()) {
            LyricSourceResult.logMiss(SOURCE, "no timed lines")
            return null
        }
        val payload = LyricSourceResult.of(
            source = SOURCE,
            text = parsed.body,
            formatHint = if (parsed.words) "YRC" else "LRC",
            translation = parsed.translation,
            roma = parsed.roma,
        )
        if (payload == null) {
            LyricSourceResult.logMiss(SOURCE, "no timed lines")
            return null
        }
        LyricSourceResult.logLine(payload.result)
        return payload
    }

    /** lrcx 有逐字就 lrcx，否则 openapi 的 LRC。 */
    private fun lyrics(rid: Long): String? {
        runCatching { lrcx(rid) }.getOrNull()?.let { text ->
            if (TIMESTAMP.containsMatchIn(text)) return text
        }
        return openLyric(rid)
    }

    private fun openLyric(rid: Long): String? = runCatching {
        val url = OPEN_LYRIC_URL + "?musicId=" + rid + "&httpsStatus=1"
        val raw = Http.request(url, TAG, null, *HEADERS)
        if (!raw.ok()) return@runCatching null
        val text = raw.text() ?: return@runCatching null
        val root = org.json.JSONObject(text)
        val data = root.optJSONObject("data") ?: return@runCatching null
        val lrc = data.optString("lyric", "")
        if (lrc.isBlank()) null else lrc
    }.getOrNull()

    private fun lrcx(rid: Long): String? {
        val request = "user=12345,web,web,web&requester=localhost&req=1&rid=MUSIC_" + rid + "&lrcx=1"
        val query = java.util.Base64.getEncoder().encodeToString(xor(request.toByteArray(Charsets.UTF_8)))
        val raw = Http.request(LRCX_URL + "?" + query, TAG, null, *HEADERS)
        if (!raw.ok()) return null
        return decode(raw.body)
    }

    private fun decode(response: ByteArray): String? {
        val prefix = "tp=content".toByteArray(Charsets.US_ASCII)
        if (response.size < prefix.size) return null
        for (i in prefix.indices) if (response[i] != prefix[i]) return null
        val header = "\r\n\r\n".toByteArray(Charsets.US_ASCII)
        val offset = indexOf(response, header)
        if (offset < 0) return null
        val start = offset + header.size
        val inflated = ByteArrayOutputStream()
        InflaterInputStream(ByteArrayInputStream(response, start, response.size - start)).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                inflated.write(buffer, 0, n)
            }
        }
        val encoded = java.util.Base64.getMimeDecoder()
            .decode(String(inflated.toByteArray(), Charsets.US_ASCII).trim())
        val text = String(xor(encoded), Charset.forName("GB18030"))
        return text.trim().ifEmpty { null }
    }

    private fun xor(value: ByteArray): ByteArray {
        val out = ByteArray(value.size)
        for (i in value.indices) out[i] = (value[i].toInt() xor KEY[i % KEY.size].toInt()).toByte()
        return out
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        var start = 0
        while (start <= haystack.size - needle.size) {
            var matched = true
            for (k in needle.indices) {
                if (haystack[start + k] != needle[k]) {
                    matched = false
                    break
                }
            }
            if (matched) return start
            start++
        }
        return -1
    }

    private val TIMESTAMP = Regex("""^\[(\d{1,3}):([0-5]\d)(?:[.:]([0-9]{1,3}))?]""", RegexOption.MULTILINE)
}
