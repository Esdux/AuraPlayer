package btm.m.auraplayer.local

import android.content.ContentUris
import android.content.Context
import android.util.Log
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.netease
import btm.m.auraplayer.tags.EmbeddedTagReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** 一条本地曲目；musicId 为内嵌 163 key 解出的网易 id，0 表示无 */
data class LocalTrack(
    val uri: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val modified: Long,
    val fileName: String,
    val relativePath: String,
    val musicId: Long = 0L,
)

/**
 * 本地索引库扫描进度
 *
 * [scanned]/[total] 是 MediaStore 行计数：扫描期间 [total] 取 cursor.count，扫描结束统一收敛到
 * 去重后的曲目数；[lastFinishedAt] 是上一次扫描完成的时刻，0 表示还没扫过。
 */
data class ScanProgress(
    val scanning: Boolean = false,
    val scanned: Int = 0,
    val total: Int = 0,
    val lastFinishedAt: Long = 0L,
)

/**
 * MediaStore 全量扫描 + 签名比对 + JSON 缓存的本地曲库
 *
 * 扫描条件与 SPlayer 一致：IS_MUSIC != 0 AND SIZE > 0，排除已删文件的 0 字节残留条目
 * 去重键与 SPlayer 一致：title|artist|duration(秒)，保留 DATE_MODIFIED 最新的一份
 * 签名 = 过滤后条目数 + 最大 DATE_MODIFIED，签名不变则直接复用缓存
 * 所有入口失败静默，返回上一次的缓存
 */
object LocalLibrary {

    private const val CACHE_DIR = "local"
    private const val CACHE_NAME = "local-library.json"
    // 2：缓存里的标题/歌手可能来自 MediaStore 回落值，引入内嵌标签回落后必须整体失效重扫
    private const val VERSION = 2
    private val SELECTION =
        MediaStore.Audio.Media.IS_MUSIC + " != 0 AND " + MediaStore.Audio.Media.SIZE + " > 0"

    @Volatile private var tracks: List<LocalTrack> = emptyList()
    @Volatile private var loadedSignature: String = ""
    @Volatile private var indexRef: MusicIdIndex? = null
    private val warming = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 进度刷新间隔：每秒最多 5 次，逐行写 State 会拖慢扫描并造成过频重组 */
    private const val PROGRESS_INTERVAL_MS = 200L

    private val progressState = mutableStateOf(ScanProgress())

    /** 本地页标题行订阅的扫描进度 */
    val scanProgress: State<ScanProgress> get() = progressState

    @Volatile private var progressPublishAt = 0L

    /** 当前缓存快照，未加载时为空 */
    fun current(): List<LocalTrack> = tracks

    /** 首次播放触发后台扫描；已加载或已在扫时直接返回，不阻塞调用线程 */
    fun warmUp(context: Context) {
        if (tracks.isNotEmpty() || !warming.compareAndSet(false, true)) return
        val app = context.applicationContext
        scope.launch {
            runCatching { ensure(app) }
            warming.set(false)
        }
    }

    /** 同步确保已加载：缓存签名匹配则读盘，否则重扫；仅在 IO 线程调用 */
    fun ensure(context: Context): List<LocalTrack> {
        val app = context.applicationContext
        val index = MusicIdIndex.of(app)
        indexRef = index
        val sig = signature(app)
        if (tracks.isNotEmpty() && sig == loadedSignature) return tracks
        val cached = readCache(app)
        if (cached != null && cached.second == sig) {
            tracks = cached.first
            loadedSignature = sig
            // 索引文件可能从来没写成功（旧版本、扫描时无权限）：曲库有内容而索引为空时重建一次，
            // 否则 163key 反查（收藏状态、云端同曲）永远命中不了，表现为"收藏全丢"。
            if (index.size() == 0 && cached.first.isNotEmpty()) {
                warming.set(false)
                return rescan(app, force = true)
            }
            if (index.signature != sig) { index.setSignature(sig); index.save() }
            syncIndexedCount(tracks.size)
            return tracks
        }
        return rescan(app)
    }

    /**
     * 强制重扫并写缓存，失败时返回旧缓存
     *
     * 本函数本来就不比对签名（[ensure] 才比对），所以 [force] 就是「立即全量重扫」：
     * 重扫 MediaStore、重建 musicId 索引、写盘并把签名写回；即使写缓存失败也接受本次扫描结果。
     * 扫到空（通常是没权限）时仍保留旧快照，避免误清索引。
     */
    fun rescan(context: Context, force: Boolean = false): List<LocalTrack> {
        val app = context.applicationContext
        val index = MusicIdIndex.of(app)
        indexRef = index
        markScanStarted()
        val scanned = runCatching { query(app, index) }.getOrDefault(emptyList())
        // force 也保留这层兜底：读不到 MediaStore（没权限）时不能把已有索引清空
        if (scanned.isEmpty() && tracks.isNotEmpty()) {
            abortScan()
            return tracks
        }
        val sig = signature(app)
        val written = runCatching { writeCache(app, scanned, sig) }.isSuccess
        if (written || force) {
            tracks = scanned
            loadedSignature = sig
            index.setSignature(sig)
            index.save()
        }
        finishScan(tracks.size)
        return tracks
    }

    /** musicId → 本地 uri */
    fun uriForMusicId(musicId: Long): String? =
        if (musicId <= 0L) null else indexRef?.pathOf(musicId)

    /** 标题 + 歌手 + 时长 → 本地 uri */
    fun uriForFingerprint(title: String, artist: String, durationMs: Long): String? =
        indexRef?.findByFingerprint(title, artist, durationMs)

    /** 过滤后的条目数与最大修改时间，签名变化说明曲库有增删改 */
    fun signature(context: Context): String {
        var count = 0
        var maxModified = 0L
        runCatching {
            context.applicationContext.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DATE_MODIFIED),
                SELECTION,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    count++
                    val modified = cursor.getLong(1)
                    if (modified > maxModified) maxModified = modified
                }
            }
        }
        return count.toString() + ":" + maxModified
    }

    private fun query(context: Context, index: MusicIdIndex): List<LocalTrack> {
        val columns = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.RELATIVE_PATH,
            MediaStore.Audio.Media.VOLUME_NAME,
        )
        val dedup = LinkedHashMap<String, LocalTrack>()
        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            columns,
            SELECTION,
            null,
            MediaStore.Audio.Media.TITLE + " ASC",
        )?.use { cursor ->
            beginBatches(cursor.count)
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
            val modifiedCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val relativeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.RELATIVE_PATH)
            val volumeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.VOLUME_NAME)
            var processed = 0
            while (cursor.moveToNext()) {
                processed++
                reportProgress(processed)
                val id = cursor.getLong(idCol)
                val storedTitle = cursor.getString(titleCol).orEmpty()
                val storedArtist = cursor.getString(artistCol).orEmpty()
                val storedAlbum = cursor.getString(albumCol).orEmpty()
                val fileName = cursor.getString(nameCol).orEmpty()
                val duration = cursor.getLong(durationCol)
                val size = cursor.getLong(sizeCol)
                if (size <= 0L) continue
                val modified = cursor.getLong(modifiedCol)
                val volume = cursor.getString(volumeCol) ?: MediaStore.VOLUME_EXTERNAL_PRIMARY
                val uri = ContentUris.withAppendedId(
                    MediaStore.Audio.Media.getContentUri(volume),
                    id,
                ).toString()
                var title = storedTitle.ifBlank { fileName }.ifBlank { "未知曲目" }
                var artist = storedArtist.ifBlank { "未知歌手" }
                var album = storedAlbum
                // 与 MediaLibrary 同一回落：标签超 3 MiB 上限时 MediaStore 只剩文件名/未知
                if (EmbeddedTagReader.looksLikeMediaStoreFallback(storedTitle, storedArtist, fileName)) {
                    val embedded = EmbeddedTagReader.read(context, Uri.parse(uri))
                    if (embedded != null) {
                        title = embedded.title.ifBlank { title }
                        artist = embedded.artist.ifBlank { artist }
                        album = embedded.album.ifBlank { album }
                    }
                }
                val musicId = index.lookup(uri, fileName, size)
                    ?: MusicIdIndex.readEmbeddedMusicId(context, Uri.parse(uri))
                    ?: 0L
                if (musicId > 0L) {
                    index.put(
                        path = uri,
                        musicId = musicId,
                        sizeBytes = size,
                        fileName = fileName,
                        title = title,
                        artist = artist,
                        durationMs = duration,
                    )
                }
                val track = LocalTrack(
                    uri = uri,
                    title = title,
                    artist = artist,
                    album = album,
                    durationMs = duration,
                    sizeBytes = size,
                    modified = modified,
                    fileName = fileName,
                    relativePath = cursor.getString(relativeCol).orEmpty(),
                    musicId = musicId,
                )
                val key = track.title.trim().lowercase(Locale.ROOT) + "|" +
                    track.artist.trim().lowercase(Locale.ROOT) + "|" + (track.durationMs / 1000L)
                val existing = dedup[key]
                if (existing == null || track.modified > existing.modified ||
                    (track.modified == existing.modified && track.sizeBytes > existing.sizeBytes)
                ) dedup[key] = track
            }
        }
        return dedup.values.toList()
    }

    /** 点击「更新本地索引库」时先同步置位，避免从点击到扫描线程启动之间的空窗 */
    fun markScanStarted() {
        progressPublishAt = System.currentTimeMillis()
        progressState.value = progressState.value.copy(scanning = true, scanned = 0)
    }

    /** 拿到 MediaStore 总行数后发布首帧：有 total 才能算百分比 */
    private fun beginBatches(total: Int) {
        progressPublishAt = System.currentTimeMillis()
        progressState.value = progressState.value.copy(scanning = true, scanned = 0, total = total)
    }

    /** 逐行累加；未满 [PROGRESS_INTERVAL_MS] 直接丢弃，保证每秒最多 5 次 */
    private fun reportProgress(scanned: Int) {
        val now = System.currentTimeMillis()
        if (now - progressPublishAt < PROGRESS_INTERVAL_MS) return
        progressPublishAt = now
        progressState.value = progressState.value.copy(scanning = true, scanned = scanned)
    }

    /** 扫描结束：scanned=total、scanning=false，记录完成时刻 */
    private fun finishScan(total: Int) {
        progressPublishAt = 0L
        progressState.value = ScanProgress(
            scanning = false,
            scanned = total,
            total = total,
            lastFinishedAt = System.currentTimeMillis(),
        )
    }

    /** 扫描中止（读不到 MediaStore）：保留上次总数，只做收尾 */
    private fun abortScan() {
        progressPublishAt = 0L
        val last = progressState.value
        progressState.value = last.copy(
            scanning = false,
            scanned = last.total,
            lastFinishedAt = System.currentTimeMillis(),
        )
    }

    /** 命中缓存时只同步已建索引的数量，不算一次扫描 */
    private fun syncIndexedCount(count: Int) {
        if (count <= 0) return
        progressState.value = progressState.value.copy(scanned = count, total = count)
    }

    private fun readCache(context: Context): Pair<List<LocalTrack>, String>? = runCatching {
        val file = cacheFile(context)
        if (!file.isFile) return null
        val root = JSONObject(file.readText())
        if (root.optInt("version") != VERSION) return null
        val rows = root.optJSONArray("tracks") ?: JSONArray()
        val list = ArrayList<LocalTrack>(rows.length())
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optString("uri").isBlank()) continue
            list += LocalTrack(
                uri = row.optString("uri"),
                title = row.optString("title"),
                artist = row.optString("artist"),
                album = row.optString("album"),
                durationMs = row.optLong("durationMs"),
                sizeBytes = row.optLong("size"),
                modified = row.optLong("modified"),
                fileName = row.optString("fileName"),
                relativePath = row.optString("relativePath"),
                musicId = row.optLong("musicId"),
            )
        }
        list to root.optString("signature")
    }.getOrNull()

    private fun writeCache(context: Context, songs: List<LocalTrack>, sig: String) {
        val root = JSONObject()
            .put("version", VERSION)
            .put("signature", sig)
            .put("scannedAt", System.currentTimeMillis())
        val rows = JSONArray()
        for (song in songs) {
            rows.put(JSONObject()
                .put("uri", song.uri)
                .put("title", song.title)
                .put("artist", song.artist)
                .put("album", song.album)
                .put("durationMs", song.durationMs)
                .put("size", song.sizeBytes)
                .put("modified", song.modified)
                .put("fileName", song.fileName)
                .put("relativePath", song.relativePath)
                .put("musicId", song.musicId))
        }
        root.put("tracks", rows)
        val file = cacheFile(context)
        file.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(root.toString())
        if (!temp.renameTo(file)) {
            file.delete()
            temp.renameTo(file)
        }
    }

    private fun cacheFile(context: Context): File =
        File(File(context.applicationContext.filesDir, CACHE_DIR).apply { if (!isDirectory) mkdirs() }, CACHE_NAME)
}

/**
 * 播放优先级判定：云端曲目在本地存在时返回本地 uri，否则 null 让上层继续走云端代理
 * 只读内存索引，绝不在播放线程做 IO；首次调用会触发一次后台扫描
 */
object LocalPlaybackSource {
    fun localUri(context: Context, song: Song): String? {
        // 云端曲在未解析出播放地址前 uri 就是空串，用它做前置条件会把本地优先整条挡掉
        if (!song.cloud) return null
        LocalLibrary.warmUp(context)
        if (LocalLibrary.current().isEmpty()) {
            // 首次点击时预热可能还没跑完：同步读一次磁盘缓存（毫秒级），
            // 否则断网时索引为空 → 只能走网络 → 播放失败
            val loaded = runCatching { LocalLibrary.ensure(context) }.getOrNull()
        }
        val count = LocalLibrary.current().size
        if (count == 0) {
            return null
        }
        val byId = if (song.netease) LocalLibrary.uriForMusicId(song.id) else null
        if (byId != null) {
            return byId
        }
        val byFp = LocalLibrary.uriForFingerprint(song.title, song.artist, song.duration)
        if (byFp != null) {
        } else {
        }
        return byFp
    }
}
