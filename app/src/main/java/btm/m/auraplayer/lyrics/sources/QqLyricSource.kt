package btm.m.auraplayer.lyrics

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.nio.charset.StandardCharsets

/**
 * QQ 音乐歌词源：fcg 网关 music.musichallSong.PlayLyricInfo / GetPlayLyricInfo。
 *
 * 取词两条路，QRC 优先：
 *
 *  1. 直取（本类新增）：有 songID 就直接 POST musicu.fcg，crypt=1 + qrc=1 让服务端回 hex 密文，
 *     QrcCrypt（Triple DES + zlib）解出明文 QRC，再交给 LyricFormats.parseAuto 判格式与逐字。
 *     没有 songID 时先按名搜索拿一个 id；直取只拿到 LRC 时补一次搜索再试第二个 id。
 *  2. 老路径：直取一点东西都没拿回来时退回 QqLyrics.load（搜索 + 打分 + 缓存，逻辑未改）。
 *
 * 直取这条路治的是老路径的两个空候选成因：QqLyrics 的 by-id 分支在 album 为 null 时
 * b64(null) 抛 NPE 被 catch 吞掉；按名搜索被限流时 DoSearchForQQMusicLite 直接回空。
 * 本类对每个可选字段都判空，搜索只负责补 id，不承担取词。
 */
object QqLyricSource {

    private const val SOURCE = "qq"
    private const val TAG = "LyricSource"
    private const val HTTP_TAG = "MCQq"
    private const val MUSICU = "https://u.y.qq.com/cgi-bin/musicu.fcg"
    private const val MODULE = "music.musichallSong.PlayLyricInfo"
    private const val METHOD = "GetPlayLyricInfo"

    /** 直取阶段的预算；超过就不再补搜第二个 id，把时间留给老路径。 */
    private const val DIRECT_BUDGET_MS = 6_000L

    /** 明文 QRC 的 XML 信封里只有 LyricContent 属性的值是真歌词。 */
    private const val QRC_ATTR = "LyricContent=\""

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
            // 候选必须走签名搜索：未签名的 QqLyrics.search 对日文/冷门曲恒 0 命中，
            // 手动匹配页因此永远看不到 QQ
            val found = signedCandidates(terms)
            Log.i(TAG, "qq list terms=" + terms + " hits=" + found.size)
            found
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
        val started = SystemClock.uptimeMillis()
        val query = if (qqId.isNullOrBlank()) NcmLyrics.build(title, artist, album, durationMs)
        else NcmLyrics.Query(title, artist, album, durationMs, qqId)

        val tried = HashSet<Long>()
        var hits = 0
        var payload: LyricSourcePayload? = null

        // 1) 已知 songID：直取，逐字到手就收工。
        val explicit = qqId?.trim()?.toLongOrNull()
        if (explicit != null && explicit > 0L) {
            tried.add(explicit)
            payload = probe(explicit, title, artist, album, durationMs, hits, "id", started)
            if (payload?.result?.hasWordByWord == true) return payload
        }

        // 2) 没有逐字（或没有 songID）：搜索只用来补一个 id，再直取。
        if (payload?.result?.hasWordByWord != true) {
            val counted = IntArray(1)
            val ids = searchIds(title, artist, query, counted)
            hits = counted[0]
            for (id in ids) {
                if (!tried.add(id)) continue
                val one = probe(id, title, artist, album, durationMs, hits, "search", started)
                if (one?.result?.hasWordByWord == true) return one
                if (payload == null) payload = one
                if (SystemClock.uptimeMillis() - started > DIRECT_BUDGET_MS) break
            }
            // 音乐搜索 0 命中时不能就此放弃：歌词接口本身能按名字回 vecSongID 候选，
            // probe(0, …) 会先换出候选 ID 再取 QRC（实测 songID=0 可拿到候选列表）
            if (payload == null && ids.isEmpty()) {
                payload = probe(0L, title, artist, album, durationMs, hits, "vec", started)
                if (payload?.result?.hasWordByWord == true) return payload
            }
        }
        if (payload != null) return payload

        // 3) 直取一无所获：退回原来的 QqLyrics.load（搜索 + 打分 + 缓存）。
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
        val legacy = LyricSourceResult.of(
            source = SOURCE,
            text = body,
            formatHint = if (found.words) "YRC" else "LRC",
            translation = found.translation,
            roma = found.roma,
        )
        if (legacy == null) {
            LyricSourceResult.logMiss(SOURCE, "no timed lines")
            return null
        }
        LyricSourceResult.logLine(legacy.result)
        return legacy
    }

    /** 签名搜索，返回完整候选（含标题/歌手/专辑/时长），供手动匹配列表使用 */
    private fun signedCandidates(terms: String): List<LyricSourceHub.HubCandidate> {
        val comm = JSONObject()
            .put("ct", 11).put("cv", 1003006).put("v", 1003006)
            .put("tmeAppID", "qqmusiclight").put("os_ver", "15")
            .put("format", "json").put("inCharset", "utf-8").put("outCharset", "utf-8")
        val param = JSONObject()
            .put("search_id", "1").put("remoteplace", "search.android.keyboard")
            .put("query", terms).put("page_num", 1).put("num_per_page", 8)
            .put("search_type", 0).put("highlight", 0).put("nqc_flag", 0)
            .put("page_id", 1).put("grp", 1)
        val payload = JSONObject()
            .put("comm", comm)
            .put("request", JSONObject().put("module", "music.search.SearchCgiService")
                .put("method", "DoSearchForQQMusicLite").put("param", param))
            .toString()
        val sign = runCatching { QqSign.zzc(payload) }.getOrNull() ?: return emptyList()
        val reply = runCatching {
            Http.request(
                "https://u.y.qq.com/cgi-bin/musics.fcg?sign=" + sign,
                HTTP_TAG,
                payload,
                "User-Agent", "QQMusic 14090008(android 15)",
                "Referer", "https://y.qq.com",
                "Content-Type", "application/json",
                "Cookie", "tmeLoginType=-1;",
            )
        }.getOrNull() ?: return emptyList()
        val text = reply.text() ?: return emptyList()
        return runCatching {
            val songs = JSONObject(text).optJSONObject("request")?.optJSONObject("data")
                ?.optJSONObject("body")?.optJSONArray("item_song") ?: return emptyList()
            buildList {
                for (i in 0 until songs.length()) {
                    val item = songs.optJSONObject(i) ?: continue
                    val id = item.optLong("id", 0L)
                    if (id <= 0L) continue
                    val singers = item.optJSONArray("singer")
                    val artist = buildString {
                        if (singers != null) {
                            for (k in 0 until singers.length()) {
                                val name = singers.optJSONObject(k)?.optString("name").orEmpty()
                                if (name.isNotBlank()) {
                                    if (isNotEmpty()) append(" / ")
                                    append(name)
                                }
                            }
                        }
                    }
                    add(
                        LyricSourceHub.HubCandidate(
                            source = SOURCE,
                            id = id.toString(),
                            title = item.optString("name"),
                            artist = artist,
                            album = item.optJSONObject("album")?.optString("name").orEmpty(),
                            durationMs = item.optLong("interval", 0L) * 1000L,
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    /** 带 zzc 签名的官方搜索，返回 songID 列表（按返回顺序） */
    private fun signedSearch(terms: String): List<Long> {
        val comm = JSONObject()
            .put("ct", 11).put("cv", 1003006).put("v", 1003006)
            .put("tmeAppID", "qqmusiclight").put("os_ver", "15")
            .put("format", "json").put("inCharset", "utf-8").put("outCharset", "utf-8")
        val param = JSONObject()
            .put("search_id", "1").put("remoteplace", "search.android.keyboard")
            .put("query", terms).put("page_num", 1).put("num_per_page", 8)
            .put("search_type", 0).put("highlight", 0).put("nqc_flag", 0)
            .put("page_id", 1).put("grp", 1)
        val payload = JSONObject()
            .put("comm", comm)
            .put(
                "request",
                JSONObject().put("module", "music.search.SearchCgiService")
                    .put("method", "DoSearchForQQMusicLite").put("param", param),
            ).toString()
        val sign = runCatching { QqSign.zzc(payload) }.getOrNull() ?: return emptyList()
        val reply = runCatching {
            Http.request(
                "https://u.y.qq.com/cgi-bin/musics.fcg?sign=" + sign,
                HTTP_TAG,
                payload,
                "User-Agent", "QQMusic 14090008(android 15)",
                "Referer", "https://y.qq.com",
                "Content-Type", "application/json",
                "Cookie", "tmeLoginType=-1;",
            )
        }.getOrNull() ?: return emptyList()
        val text = reply.text() ?: return emptyList()
        return runCatching {
            val songs = JSONObject(text).optJSONObject("request")?.optJSONObject("data")
                ?.optJSONObject("body")?.optJSONArray("item_song") ?: return emptyList()
            buildList {
                for (i in 0 until songs.length()) {
                    val id = songs.optJSONObject(i)?.optLong("id", 0L) ?: 0L
                    if (id > 0L) add(id)
                }
            }
        }.getOrDefault(emptyList())
    }

    /** 按名搜索，只取最高分那条的 id（搜索本身失败不影响后续老路径）。 */
    private fun searchIds(
        title: String,
        artist: String,
        query: NcmLyrics.Query,
        hits: IntArray,
    ): List<Long> {
        val terms = listOf(title, artist).filter { it.isNotBlank() }.joinToString(" ")
        if (terms.isBlank()) return emptyList()
        // 官方搜索需要 zzc 签名（musics.fcg），未签名的 musicu.fcg 搜索恒 0 命中
        val ids = signedSearch(terms)
        hits[0] = ids.size
        val id = ids.firstOrNull { it > 0L }
        Log.i(
            TAG,
            "qq-qrc signed search terms=" + terms + " hits=" + ids.size + " pick=" + (id ?: 0L),
        )
        return if (id == null) emptyList() else listOf(id)
    }

    /**
     * 一次 GetPlayLyricInfo：hex 密文 → QrcCrypt → 明文 QRC（或 LRC）；log 一行 qq-qrc。
     * @returns 带时间的载荷；无 data / 无正文 / 无带时间行时为 null
     */
    private fun probe(
        id: Long,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        hits: Int,
        via: String,
        started: Long,
    ): LyricSourcePayload? {
        // songID=0 时服务端不会给歌词，但会返回 vecSongID 候选列表：
        // 先用名字换出第一个候选 ID，再用它取 QRC（这是 QQ 官方的按名取词路径）
        if (id <= 0L) {
            val candidate = firstVecSongId(title, artist, album, durationMs)
            if (candidate > 0L) {
                Log.i(TAG, "qq-qrc via=" + via + " vecFirst=" + candidate + " name=" + title.take(40))
                return probe(candidate, title, artist, album, durationMs, hits, via + "-vec", started)
            }
            Log.w(TAG, "qq-qrc via=" + via + " miss=no-vec " + "name=" + title.take(40))
            return null
        }
        val label = "qq-qrc via=" + via + " songID=" + id + " name=" + title.take(40)
        val hold = runCatching { requestQrc(id, title, artist, album, durationMs) }.getOrElse { error ->
            Log.w(TAG, label + " miss=request " + error)
            return null
        }
        if (hold == null) {
            Log.w(TAG, label + " hits=" + hits + " cipher=0 miss=no-data")
            return null
        }
        val payload = LyricSourceResult.of(
            source = SOURCE,
            text = hold.body,
            // 从 QRC 解出来的就是 QRC：显式声明，避免被嗅探成 LRC 而影响格式优先级排序。
            // 识别不出逐字行时 parse 会退化为行级，但格式仍如实报告为 QRC。
            formatHint = "QRC",
            translation = hold.translation,
            roma = hold.roma,
        )
        val elapsed = SystemClock.uptimeMillis() - started
        if (payload == null) {
            Log.w(
                TAG,
                label + " hits=" + hits + " cipher=" + hold.cipherChars + " plain=" + hold.body.length +
                    " crypt=" + hold.decrypted + " format=none wordByWord=false ms=" + elapsed +
                    " miss=no-timed-lines",
            )
            return null
        }
        val result = payload.result
        Log.i(
            TAG,
            label + " hits=" + hits + " cipher=" + hold.cipherChars + " plain=" + hold.body.length +
                " crypt=" + hold.decrypted + " format=" + result.format +
                " wordByWord=" + result.hasWordByWord + " lines=" + result.lineCount + " ms=" + elapsed,
        )
        return payload
    }

    /** songID=0 探一次，取 vecSongID 的第一个候选（按名字扩展出的 QQ song id） */
    private fun firstVecSongId(title: String, artist: String, album: String, durationMs: Long): Long {
        val param = JSONObject().put("songID", 0)
        param.put("songName", b64(title))
        if (artist.isNotBlank()) param.put("singerName", b64(artist))
        if (album.isNotBlank()) param.put("albumName", b64(album))
        param.put("crypt", 1).put("qrc", 1).put("trans", 1).put("roma", 1)
        param.put("cv", 2111).put("ct", 19).put("type", 0)
        param.put("qrc_t", 0).put("trans_t", 0).put("roma_t", 0).put("lrc_t", 0)
        // interval 必须为 0：实测非 0 时服务端按「名字+时长」严格匹配会返回空歌词
        param.put("interval", 0)
        val comm = JSONObject()
            .put("ct", 11).put("cv", 14090008).put("v", 14090008)
            .put("chid", "10003505").put("os_ver", "15").put("phonetype", "24122RKC7C")
            .put("tmeAppID", "qqmusic").put("nettype", "NETWORK_WIFI")
            .put("udid", "0").put("OpenUDID", "0").put("QIMEI36", "0").put("uin", "0")
        val bodyJson = JSONObject()
            .put("comm", comm)
            .put(
                "request",
                JSONObject().put("module", MODULE).put("method", METHOD).put("param", param),
            )
        val reply = runCatching {
            Http.request(
                MUSICU,
                HTTP_TAG,
                bodyJson.toString(),
                "User-Agent", "QQMusic 14090008(android 15)",
                "Referer", "https://y.qq.com",
                "Content-Type", "application/json",
            )
        }.getOrNull() ?: return 0L
        val text = reply.text() ?: return 0L
        return runCatching {
            val json = JSONObject(text)
            val data = json.optJSONObject("request")?.optJSONObject("data")
                ?: json.optJSONObject("req_0")?.optJSONObject("data")
            // 服务端把名字匹配到的 id 回在 data.songID；vecSongID 是另一种候选列表
            val matched = data?.optLong("songID", 0L) ?: 0L
            if (matched > 0L) matched else (data?.optJSONArray("vecSongID")?.optLong(0, 0L) ?: 0L)
        }.getOrDefault(0L)
    }

    /** 一次 GetPlayLyricInfo 拿到的三份明文；cipherChars 是 lyric 字段的 hex 长度。 */
    private class Hold(
        val cipherChars: Int,
        val body: String,
        val translation: String?,
        val roma: String?,
        val decrypted: Boolean,
    )

    /**
     * POST musicu.fcg。comm 用轻客户端那套（tmeAppID=qqmusiclight），param 按 GetPlayLyricInfo：
     * songID 数字 + songName/singerName/albumName 的 Base64，crypt=1&qrc=1 要密文 QRC。
     * 可选字段为空时一律不放进 param —— 老路径的 NPE 就是从空 album 来的。
     */
    private fun requestQrc(
        id: Long,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
    ): Hold? {
        val param = JSONObject()
            .put("songID", id)
            .put("songName", b64(title))
            .put("crypt", 1)
            .put("qrc", 1)
            .put("trans", 1)
            .put("roma", 1)
            .put("cv", 2111)
            .put("ct", 19)
            .put("type", 0)
            .put("qrc_t", 0)
            .put("trans_t", 0)
            .put("roma_t", 0)
            .put("lrc_t", 0)
            .put("interval", 0)
        if (artist.isNotBlank()) param.put("singerName", b64(artist))
        if (album.isNotBlank()) param.put("albumName", b64(album))

        // comm 与 SPlayer 的 config.ts 完全一致（伪装 Android 客户端）
        val comm = JSONObject()
            .put("ct", 11)
            .put("cv", 14090008)
            .put("v", 14090008)
            .put("chid", "10003505")
            .put("os_ver", "15")
            .put("phonetype", "24122RKC7C")
            .put("tmeAppID", "qqmusic")
            .put("nettype", "NETWORK_WIFI")
            .put("udid", "0")
            .put("OpenUDID", "0")
            .put("QIMEI36", "0")
            .put("uin", "0")

        // 键名是 request（不是旧格式 req_0），这是 QQ 返回空的主因之一
        val body = JSONObject()
            .put("comm", comm)
            .put(
                "request",
                JSONObject()
                    .put("module", MODULE)
                    .put("method", METHOD)
                    .put("param", param),
            )

        val reply = Http.request(
            MUSICU,
            HTTP_TAG,
            body.toString(),
            "User-Agent", "QQMusic 14090008(android 15)",
            "Referer", "https://y.qq.com",
            "Content-Type", "application/json",
        )
        val text = reply.text() ?: return null
        val data = runCatching {
            val root = JSONObject(text)
            root.optJSONObject("request")?.optJSONObject("data")
                ?: root.optJSONObject("req_0")?.optJSONObject("data")
        }.getOrNull() ?: return null

        val cipher: String? = NcmLyrics.str(data, "lyric")
        if (cipher.isNullOrBlank()) return null
        val demasked = QrcCrypt.decrypt(cipher)
        val decrypted = demasked.isNotBlank()
        val plain = if (decrypted) demasked else cipher
        val bodyText = unwrapQrc(plain)
        if (bodyText.isBlank()) return null
        return Hold(
            cipherChars = cipher.length,
            body = bodyText,
            translation = aux(data, "trans"),
            roma = aux(data, "roma"),
            decrypted = decrypted,
        )
    }

    /** 译文/音译字段：同样 hex + Triple DES，QRC 形状的收敛成 LRC。 */
    private fun aux(data: JSONObject, key: String): String? {
        val cipher: String? = NcmLyrics.str(data, key)
        if (cipher.isNullOrBlank()) return null
        val demasked = QrcCrypt.decrypt(cipher)
        val plain = if (demasked.isNotBlank()) demasked else cipher
        return runCatching { QqLyrics.auxText(plain) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /**
     * 剥掉 QRC 的 XML 信封；已经是裸 QRC/LRC 时原样返回。
     *
     * 不按标签形状匹配：有自闭合的 `<Lyric_1 .../>`，也有带子节点的，属性值里又满是
     * &quot; 之类的实体，只有裸引号绝不会出现在值里 —— 取第一个 LyricContent=" 到下一个
     * 裸引号之间最稳。
     */
    private fun unwrapQrc(plain: String): String {
        val at = plain.indexOf(QRC_ATTR)
        if (at < 0) return plain
        val from = at + QRC_ATTR.length
        val to = plain.indexOf('"', from)
        val raw = if (to > from) plain.substring(from, to) else plain.substring(from)
        return unescape(raw).trimEnd()
    }

    private fun unescape(text: String): String = text
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")

    private fun b64(text: String): String = Base64.encodeToString(
        text.toByteArray(StandardCharsets.UTF_8),
        Base64.NO_WRAP,
    )
}
