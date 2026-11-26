package btm.m.auraplayer.lyrics

import android.util.Base64
import android.util.Log
import btm.m.auraplayer.lyrics.formats.KrcDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder

/**
 * 酷狗歌词源：公开的 krcs 搜索 + download 链路。
 *
 * 链路照抄 SPlayer（src/platform/android/apis/kugou-lyric.ts）：无签名、无 salt、无需登录，
 * 只需三个固定请求头。返回的是 base64 内容，krc 用 KrcDecoder 解，lrc 直接 UTF-8。
 *
 * 统一出口是 [LyricSourceResult]（source="kugou"），日志另有 LyricSource 一行摘要。
 */
object KugouLyricSource {

    private const val SOURCE = "kugou"
    private const val TAG = "KugouLyric"
    private val client = OkHttpClient()

    private val headers = mapOf(
        "KG-RC" to "1",
        "KG-THash" to "expand_search_manager.cpp:852736169:451",
        "User-Agent" to "KuGou2012-9020-ExpandSearchManager",
    )

    /**
     * 按曲目信息取酷狗歌词。
     * @param name 曲名
     * @param hash 文件 hash，可空；空时只按名字搜
     * @param durationMs 时长（毫秒）
     * @returns 统一结果；未命中为 null 并打一行 warn
     */
    suspend fun fetch(
        name: String,
        hash: String = "",
        durationMs: Long = 0L,
    ): LyricSourcePayload? = withContext(Dispatchers.IO) {
        val keyword = name.trim()
        if (keyword.isEmpty()) {
            LyricSourceResult.logMiss(SOURCE, "empty name")
            return@withContext null
        }
        val fetched = runCatching { download(keyword, hash, durationMs) }.getOrElse { error ->
            LyricSourceResult.logMiss(SOURCE, error.toString())
            null
        } ?: run {
            LyricSourceResult.logMiss(SOURCE, "no match")
            return@withContext null
        }
        val payload = LyricSourceResult.of(
            source = SOURCE,
            text = fetched.second,
            formatHint = if (fetched.first == "krc") "KRC" else "LRC",
        )
        if (payload == null) {
            LyricSourceResult.logMiss(SOURCE, "no timed lines")
            return@withContext null
        }
        LyricSourceResult.logLine(payload.result)
        payload
    }

    /** 手动匹配用的候选：krcs 搜索的前若干条（id 不是歌曲 id，取词仍按名字）。 */
    suspend fun list(terms: String, durationMs: Long = 0L): List<LyricSourceHub.HubCandidate> =
        withContext(Dispatchers.IO) {
            runCatching {
                val found = get(searchUrl(terms, "", durationMs)) ?: return@runCatching emptyList()
                val candidates = org.json.JSONObject(found).optJSONArray("candidates")
                    ?: return@runCatching emptyList()
                android.util.Log.i(
                    "LyricSource",
                    "kugou list terms=" + terms + " hits=" + candidates.length(),
                )
                val rows = ArrayList<LyricSourceHub.HubCandidate>(candidates.length())
                for (i in 0 until candidates.length()) {
                    val item = candidates.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    if (id.isEmpty()) continue
                    rows.add(
                        LyricSourceHub.HubCandidate(
                            source = SOURCE,
                            id = id,
                            title = item.optString("song"),
                            artist = item.optString("singer"),
                            album = "",
                            durationMs = item.optLong("duration", 0L) * 1000L,
                        )
                    )
                }
                rows
            }.getOrElse {
                LyricSourceResult.logMiss(SOURCE, "search failed: " + it)
                emptyList()
            }
        }

    /** 返回 (格式, 明文歌词)；未命中返回 null。 */
    private fun download(keyword: String, hash: String, durationMs: Long): Pair<String, String>? {
        val found = get(searchUrl(keyword, hash, durationMs)) ?: return null
        val candidates = org.json.JSONObject(found).optJSONArray("candidates") ?: return null
        if (candidates.length() == 0) return null
        val item = candidates.getJSONObject(0)
        val id = item.optString("id")
        val accesskey = item.optString("accesskey")
        if (id.isEmpty() || accesskey.isEmpty()) return null
        val krc = item.optInt("krctype") == 1 && item.optInt("contenttype") != 1
        val fmt = if (krc) "krc" else "lrc"
        val downloadUrl = "https://lyrics.kugou.com/download?ver=1&client=pc&charset=utf8" +
            "&id=" + id + "&accesskey=" + accesskey + "&fmt=" + fmt
        val payload = get(downloadUrl) ?: return null
        val content = org.json.JSONObject(payload).optString("content")
        if (content.isEmpty()) return null
        val bytes = Base64.decode(content, Base64.DEFAULT)
        val text = if (krc) KrcDecoder.decode(bytes) else String(bytes, Charsets.UTF_8)
        if (text.isNullOrBlank()) return null
        Log.i(TAG, "ok fmt=" + fmt + " len=" + text.length)
        return fmt to text
    }

    private fun searchUrl(keyword: String, hash: String, durationMs: Long): String =
        "https://krcs.kugou.com/search?ver=1&man=yes&client=pc&lrctxt=1" +
            "&keyword=" + URLEncoder.encode(keyword, "UTF-8") +
            "&hash=" + hash +
            "&timelength=" + (durationMs / 1000L)

    private fun get(url: String): String? = runCatching {
        val request = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> addHeader(k, v) }
        }.build()
        client.newCall(request).execute().use { response ->
            Log.i(TAG, "GET " + response.code + " " + url)
            if (!response.isSuccessful) return@use null
            val body = response.body?.string() ?: return@use null
            Log.i(TAG, "body " + body.take(200))
            body
        }
    }.getOrNull()
}
