package btm.m.auraplayer.lyrics

import android.util.Base64
import android.util.Log
import btm.m.auraplayer.lyrics.formats.KrcDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * 酷狗歌词源：公开的 krcs 搜索 + download 链路。
 *
 * 链路照抄 SPlayer（src/platform/android/apis/kugou-lyric.ts）：无签名、无 salt、无需登录，
 * 只需三个固定请求头。返回的是 base64 内容，krc 用 KrcDecoder 解，lrc 直接 UTF-8。
 *
 * hash 用酷狗老算法，由本地文件算：MD5(文件前 256KB 的字节 + 文件大小十进制串的 ASCII 字节)。
 * 搜索带上 hash 时酷狗直接给这一版录音对应的词，命中率明显高于纯 keyword；在线曲目拿不到
 * 本地文件，hash 留空，仍按 keyword 搜，日志里写明 "hash unavailable"。
 *
 * 统一出口是 [LyricSourceResult]（source="kugou"），日志另有 LyricSource 一行摘要。
 */
object KugouLyricSource {

    private const val SOURCE = "kugou"
    private const val TAG = "KugouLyric"

    /** 酷狗老 hash 只吃文件头 256KB。 */
    private const val HASH_HEAD_BYTES = 256 * 1024

    private const val HEX = "0123456789abcdef"

    private val client = OkHttpClient()

    private val headers = mapOf(
        "KG-RC" to "1",
        "KG-THash" to "expand_search_manager.cpp:852736169:451",
        "User-Agent" to "KuGou2012-9020-ExpandSearchManager",
    )

    /**
     * 按曲目信息取酷狗歌词。
     * @param name 曲名
     * @param hash 文件 hash，可空；空且给了 filePath 就按 [hashForFile] 现算
     * @param durationMs 时长（毫秒）
     * @param filePath 本地音频文件路径（在线曲目为 null）
     * @param fileSize 文件字节数；0 表示按 filePath 现读
     * @returns 统一结果；未命中为 null 并打一行 warn
     */
    suspend fun fetch(
        name: String,
        hash: String = "",
        durationMs: Long = 0L,
        filePath: String? = null,
        fileSize: Long = 0L,
    ): LyricSourcePayload? = withContext(Dispatchers.IO) {
        val keyword = name.trim()
        if (keyword.isEmpty()) {
            LyricSourceResult.logMiss(SOURCE, "empty name")
            return@withContext null
        }
        val resolved = resolveHash(keyword, hash, filePath, fileSize)
        val fetched = runCatching { download(keyword, resolved, durationMs) }.getOrElse { error ->
            LyricSourceResult.logMiss(SOURCE, error.toString())
            null
        } ?: run {
            LyricSourceResult.logMiss(SOURCE, "no match")
            return@withContext null
        }
        // 译文是独立候选（contenttype=1），KRC 本体不含译文，单独取一次再合并
        val translation = runCatching { downloadTranslation(keyword, resolved, durationMs) }.getOrNull()
        val payload = LyricSourceResult.of(
            source = SOURCE,
            text = fetched.second,
            formatHint = if (fetched.first == "krc") "KRC" else "LRC",
            translation = translation,
        )
        if (payload == null) {
            LyricSourceResult.logMiss(SOURCE, "no timed lines")
            return@withContext null
        }
        LyricSourceResult.logLine(payload.result)
        payload
    }

    /**
     * 手动匹配用的候选：krcs 搜索的前若干条（id 不是歌曲 id，取词仍按名字）。
     * @param filePath 本地音频文件路径；给了就让搜索带上文件 hash
     */
    suspend fun list(
        terms: String,
        durationMs: Long = 0L,
        filePath: String? = null,
        fileSize: Long = 0L,
    ): List<LyricSourceHub.HubCandidate> =
        withContext(Dispatchers.IO) {
            runCatching {
                val hash = resolveHash(terms, "", filePath, fileSize)
                val found = get(searchUrl(terms, hash, durationMs)) ?: return@runCatching emptyList()
                val candidates = org.json.JSONObject(found).optJSONArray("candidates")
                    ?: return@runCatching emptyList()
                Log.i(
                    TAG,
                    "list terms=" + terms + " hash=" + hash.take(8) + " hits=" + candidates.length(),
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

    /**
     * 酷狗老算法：hash = MD5(前 256KB 字节 + 文件大小十进制串)。
     *
     * 大小串按 ASCII 拼在文件头之后，两段一起喂进同一个 MD5，不是「先求文件头 md5 再拼」。
     * 读不到文件（在线曲目、content:// 未落地、权限不足）时返回 null，调用方留空 hash。
     */
    fun hashForFile(filePath: String?, fileSize: Long = 0L): String? {
        val path = filePath?.trim().orEmpty()
        if (path.isEmpty()) return null
        return try {
            val file = File(path)
            if (!file.isFile || !file.canRead()) return null
            val size = if (fileSize > 0L) fileSize else file.length()
            if (size <= 0L) return null
            val head = ByteArray(HASH_HEAD_BYTES)
            var read = 0
            RandomAccessFile(file, "r").use { raf ->
                while (read < head.size) {
                    val n = raf.read(head, read, head.size - read)
                    if (n <= 0) break
                    read += n
                }
            }
            if (read <= 0) return null
            val digest = MessageDigest.getInstance("MD5")
            digest.update(head, 0, read)
            digest.update(size.toString().toByteArray(Charsets.US_ASCII))
            val bytes = digest.digest()
            val out = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xff
                out.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
            }
            out.toString()
        } catch (error: Throwable) {
            Log.w(TAG, "hash failed file=" + path + " " + error)
            null
        }
    }

    /** 调用方给的 hash 优先；否则用本地文件算；都不行就留空并写明 hash unavailable。 */
    private fun resolveHash(
        name: String,
        hash: String,
        filePath: String?,
        fileSize: Long,
    ): String {
        val given = hash.trim()
        if (given.isNotEmpty()) return given
        val computed = hashForFile(filePath, fileSize)
        if (computed != null) {
            val size = fileSize.takeIf { it > 0L } ?: runCatching { File(filePath.orEmpty()).length() }
                .getOrDefault(0L)
            Log.i(TAG, "hash=" + computed.take(8) + " size=" + size + " file=" + filePath)
            return computed
        }
        // 在线曲没有本地文件算不出 hash，但 krcs 搜索强依赖它（只给 keyword 时候选恒空），
        // 所以先用酷狗 mobilecdn 搜一遍拿 FileHash
        val searched = searchOnlineHash(name)
        if (searched.isNotEmpty()) {
            Log.i(TAG, "hash from search=" + searched.take(8) + " name=" + name.take(40))
            return searched
        }
        Log.i(TAG, "hash unavailable name=" + name.take(40) + " file=" + (filePath ?: "none") + " -> keyword search")
        return ""
    }

    /** 取 contenttype=1 的译文候选并下载成文本；没有则返回 null */
    private fun downloadTranslation(keyword: String, hash: String, durationMs: Long): String? {
        val found = get(searchUrl(keyword, hash, durationMs)) ?: return null
        val candidates = org.json.JSONObject(found).optJSONArray("candidates") ?: return null
        for (i in 0 until candidates.length()) {
            val item = candidates.optJSONObject(i) ?: continue
            if (item.optInt("contenttype") != 1) continue
            val id = item.optString("id")
            val accesskey = item.optString("accesskey")
            if (id.isEmpty() || accesskey.isEmpty()) continue
            val krc = item.optInt("krctype") == 1
            val fmt = if (krc) "krc" else "lrc"
            val url = "https://lyrics.kugou.com/download?ver=1&client=pc&charset=utf8" +
                "&id=" + id + "&accesskey=" + accesskey + "&fmt=" + fmt
            val payload = get(url) ?: continue
            val content = org.json.JSONObject(payload).optString("content")
            if (content.isEmpty()) continue
            val bytes = Base64.decode(content, Base64.DEFAULT)
            val text = if (krc) KrcDecoder.decode(bytes) else String(bytes, Charsets.UTF_8)
            if (!text.isNullOrBlank()) {
                Log.i(TAG, "trans ok fmt=" + fmt + " len=" + text.length)
                return text
            }
        }
        return null
    }

    /**
     * 用酷狗 mobilecdn 搜索取 FileHash。
     * 注意是 http（https 版该接口会空响应），并且必须带 format=json&showtype=1。
     */
    private fun searchOnlineHash(terms: String): String = runCatching {
        val url = "http://mobilecdn.kugou.com/api/v3/search/song?keyword=" +
            java.net.URLEncoder.encode(terms, "UTF-8") +
            "&page=1&pagesize=3&format=json&showtype=1"
        val body = get(url) ?: return@runCatching ""
        org.json.JSONObject(body).optJSONObject("data")
            ?.optJSONArray("info")?.optJSONObject(0)?.optString("hash").orEmpty()
    }.getOrDefault("")

    /** 返回 (格式, 明文歌词)；未命中返回 null。 */
    private fun download(keyword: String, hash: String, durationMs: Long): Pair<String, String>? {
        val found = get(searchUrl(keyword, hash, durationMs)) ?: return null
        val candidates = org.json.JSONObject(found).optJSONArray("candidates") ?: return null
        if (candidates.length() == 0) return null
        // 候选里 contenttype=1 是单独的译文文件，主歌词取第一个非译文候选
        val mainIndex = (0 until candidates.length()).firstOrNull {
            candidates.optJSONObject(it)?.optInt("contenttype") != 1
        } ?: 0
        val item = candidates.getJSONObject(mainIndex)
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
        Log.i(TAG, "ok fmt=" + fmt + " len=" + text.length + " hash=" + hash.take(8))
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
