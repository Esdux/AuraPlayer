package btm.m.auraplayer.data

import android.content.Context
import btm.m.auraplayer.AuraApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 歌单曲目落盘快照：进入歌单先读它秒开，网络刷新在后台进行 */
data class CachedPlaylist(
    val playlistId: Long,
    val title: String,
    val artwork: String,
    val total: Int,
    val hasMore: Boolean,
    val songs: List<Song>,
    val fetchedAt: Long,
    val accountKey: String,
    /** 超过新鲜期、或调用方要求强制刷新时为真：此时应同时发起一次网络刷新 */
    val stale: Boolean,
)

/**
 * 歌单/我喜欢列表的落盘缓存
 *
 * 路径：filesDir/playlists/<账号标识>/<id>.json，QQ 歌单为 qq-<id>.json
 * 账号标识取自 AuraApplication.neteaseAudioCacheScope() / qqAudioCacheScope()，
 * 即 u<userId> / q<userId> / c<cookie哈希前12位> / guest，切换账号后读不到彼此的目录，不会串数据。
 *
 * 结构：
 * {"version":1,"playlistId":10,"title":"…","artwork":"…","total":50,"hasMore":true,
 *  "fetchedAt":毫秒,"accountKey":"u123","stale":false,
 *  "songs":[{"key":"cloud:1","id":1,"title":"…","artist":"…","album":"…","duration":0,
 *            "uri":"…","artwork":"…","cloud":true,"provider":"","artists":"[…]"}]}
 *
 * 所有入口失败静默：读不到视为无缓存，写不进只影响下次首屏。
 */
object PlaylistCache {

    /** 缓存超过这个时长即视为旧数据（仍会立即显示，但要求后台刷新） */
    const val FRESH_MS = 30L * 60 * 1000
    private const val DIR = "playlists"
    private const val VERSION = 1

    /**
     * 读缓存。[forceRefresh] 为真时即使数据还新鲜也标记 stale，让调用方立刻刷新一次。
     * 账号隔离由目录承担；[provider] 留空时网易云与 QQ 两侧都找，取抓取时间最新的一份。
     */
    suspend fun load(context: Context, playlistId: Long, forceRefresh: Boolean, provider: String = ""): CachedPlaylist? =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            // 当前账号目录 + 磁盘上已存在的所有账号目录：断网后登录态校验失败会让 scope
            // 退化（u123 → guest/c…），只查当前目录就永远读不到之前写的那份。
            val accounts = buildList {
                add(accountKey(app, provider))
                addAll(accountKeys(app))
                File(app.filesDir, DIR).listFiles()
                    ?.filter { it.isDirectory }
                    ?.forEach { add(it.name) }
            }.distinct()
            val providers = if (provider.isBlank()) listOf("", PROVIDER_QQ) else listOf(provider)
            var best: CachedPlaylist? = null
            for (account in accounts) {
                for (item in providers) {
                    val entry = read(file(app, account, item, playlistId)) ?: continue
                    if (entry.playlistId != playlistId) continue
                    if (best == null || entry.fetchedAt > best.fetchedAt) best = entry
                }
            }
            val hit = best ?: return@withContext null
            val age = System.currentTimeMillis() - hit.fetchedAt
            if (forceRefresh || age < 0 || age >= FRESH_MS) hit.copy(stale = true) else hit
        }

    /** 网络刷新成功后覆盖写；空列表不覆盖已有的好缓存 */
    suspend fun save(context: Context, playlist: CloudPlaylist, songs: List<Song>, total: Int, hasMore: Boolean) {
        if (songs.isEmpty()) return
        withContext(Dispatchers.IO) {
            runCatching {
                val app = context.applicationContext
                val account = accountKey(app, playlist.provider)
                val target = file(app, account, playlist.provider, playlist.id)
                target.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
                val rows = JSONArray()
                for (song in songs) rows.put(songJson(song))
                val root = JSONObject()
                    .put("version", VERSION)
                    .put("playlistId", playlist.id)
                    .put("title", playlist.name)
                    .put("artwork", playlist.artwork)
                    .put("total", total)
                    .put("hasMore", hasMore)
                    .put("fetchedAt", System.currentTimeMillis())
                    .put("accountKey", account)
                    .put("stale", false)
                    .put("songs", rows)
                writeAtomic(target, root.toString())
            }
        }
    }

    /** 刷新失败（断网）时把现有缓存标记为 stale，下次进入仍先显示它 */
    suspend fun markStale(context: Context, playlistId: Long, provider: String = "") {
        withContext(Dispatchers.IO) {
            runCatching {
                val app = context.applicationContext
                val accounts = if (provider.isBlank()) accountKeys(app) else listOf(accountKey(app, provider))
                val providers = if (provider.isBlank()) listOf("", PROVIDER_QQ) else listOf(provider)
                for (account in accounts) {
                    for (item in providers) {
                        val target = file(app, account, item, playlistId)
                        if (!target.isFile) continue
                        val root = runCatching { JSONObject(target.readText()) }.getOrNull() ?: continue
                        root.put("stale", true)
                        writeAtomic(target, root.toString())
                    }
                }
            }
        }
    }

    /** 当前账号在指定 provider 下的隔离标识 */
    private fun accountKey(context: Context, provider: String): String {
        val app = context.applicationContext as? AuraApplication ?: return "guest"
        return if (provider == PROVIDER_QQ) app.qqAudioCacheScope() else app.neteaseAudioCacheScope()
    }

    private fun accountKeys(context: Context): List<String> {
        val app = context.applicationContext as? AuraApplication ?: return listOf("guest")
        return listOf(app.neteaseAudioCacheScope(), app.qqAudioCacheScope()).distinct()
    }

    private fun file(context: Context, accountKey: String, provider: String, playlistId: Long): File {
        val dir = File(File(context.applicationContext.filesDir, DIR), sanitize(accountKey))
        return File(dir, (if (provider == PROVIDER_QQ) "qq-" else "") + playlistId + ".json")
    }

    private fun sanitize(value: String): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return "guest"
        return trimmed.replace(Regex("[^A-Za-z0-9._-]"), "_")
    }

    private fun read(target: File): CachedPlaylist? {
        if (!target.isFile) return null
        val root = runCatching { JSONObject(target.readText()) }.getOrNull() ?: return null
        if (root.optInt("version") != VERSION) return null
        val rows = root.optJSONArray("songs") ?: return null
        val songs = ArrayList<Song>(rows.length())
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            if (row.optLong("id") <= 0L) continue
            songs += songFrom(row)
        }
        if (songs.isEmpty()) return null
        return CachedPlaylist(
            playlistId = root.optLong("playlistId"),
            title = root.optString("title"),
            artwork = root.optString("artwork"),
            total = root.optInt("total"),
            hasMore = root.optBoolean("hasMore", true),
            songs = songs,
            fetchedAt = root.optLong("fetchedAt"),
            accountKey = root.optString("accountKey"),
            stale = root.optBoolean("stale", false),
        )
    }

    /** 临时文件 + rename：中途被杀不会留下半个 JSON */
    private fun writeAtomic(target: File, text: String) {
        target.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
        val temp = File(target.parentFile, target.name + ".tmp")
        temp.writeText(text)
        if (!temp.renameTo(target)) {
            target.delete()
            temp.renameTo(target)
        }
    }

    private fun songJson(song: Song): JSONObject = JSONObject()
        .put("key", song.key)
        .put("id", song.id)
        .put("title", song.title)
        .put("artist", song.artist)
        .put("album", song.album)
        .put("albumId", song.albumId)
        .put("artistId", song.artistId)
        .put("duration", song.duration)
        .put("uri", song.uri)
        .put("artwork", song.artwork)
        .put("cloud", song.cloud)
        .put("provider", song.provider)
        .put("fileName", song.fileName)
        .put("vip", song.vip)
        .put("artists", encodeSongArtists(song.artists))

    private fun songFrom(row: JSONObject): Song = Song(
        id = row.optLong("id"),
        title = row.optString("title"),
        artist = row.optString("artist"),
        album = row.optString("album"),
        albumId = row.optLong("albumId"),
        artistId = row.optLong("artistId"),
        duration = row.optLong("duration"),
        uri = row.optString("uri"),
        artwork = row.optString("artwork"),
        cloud = row.optBoolean("cloud", true),
        provider = row.optString("provider"),
        fileName = row.optString("fileName"),
        vip = row.optBoolean("vip"),
        artists = decodeSongArtists(row.optString("artists")),
    )
}
