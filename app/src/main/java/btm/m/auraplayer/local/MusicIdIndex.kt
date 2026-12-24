package btm.m.auraplayer.local

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 本地音频路径与网易云 musicId 的双向索引，持久化为应用私有目录 JSON
 *
 * key 规则与 SPlayer 一致，路径哈希为主键、文件名 + 字节数为备用键：
 * - p: sha1(归一化路径) 前 16 位十六进制，归一化 = 去 query、反斜杠转正斜杠、trim、小写
 * - f: 文件名小写 + ":" + size，MediaStore 重建 _ID 后仍能命中同一文件
 * musicId 取自音频内嵌 163 key（Base64 + AES-128-ECB），解不出时该条目不登记，避免污染按 id 反查
 *
 * 落盘结构：
 * {"version":1,"signature":"条目数:最大DATE_MODIFIED","updatedAt":毫秒,
 *  "entries":{"p:1a2b3c4d5e6f7890":{"path":"content://media/external/audio/media/42",
 *    "musicId":1234567,"size":8123456,"title":"晴天","artist":"周杰伦","durationMs":269000,
 *    "keys":["p:1a2b3c4d5e6f7890","f:晴天.mp3:8123456"],"updatedAt":毫秒}}}
 */
class MusicIdIndex private constructor(context: Context) {


    data class Entry(
        val path: String,
        val musicId: Long,
        val sizeBytes: Long,
        val title: String,
        val artist: String,
        val durationMs: Long,
        val keys: List<String>,
        val updatedAt: Long,
    )

    private val appContext = context.applicationContext
    private val file = File(appContext.filesDir, FILE_DIR).apply { if (!isDirectory) mkdirs() }
        .resolve(FILE_NAME)
    private val entries = LinkedHashMap<String, Entry>()
    private val aliases = HashMap<String, String>()
    private val byId = HashMap<Long, Entry>()
    private val byFingerprint = HashMap<String, Entry>()
    private var pendingWrites = 0
    private var dirty = false
    private val lock = Any()
    private val saveLock = Any()

    @Volatile
    var signature: String = ""
        private set

    init {
        runCatching { load() }
    }

    /** 条目数 */
    fun size(): Int = synchronized(lock) { entries.size }

    /** 路径 → musicId；path 是 content uri 或绝对路径，fileName/size 缺省时只用路径哈希键 */
    fun lookup(path: String): Long? = synchronized(lock) {
        resolve(path)?.musicId
    }

    /** 路径 + 文件名 + 字节数 → musicId，备用键命中 MediaStore 换 id 的同一文件 */
    fun lookup(path: String, fileName: String, sizeBytes: Long): Long? = synchronized(lock) {
        resolve(path)?.musicId ?: fallbackKey(fileName, sizeBytes)?.let { resolve(it)?.musicId }
    }

    /** 登记一条映射；musicId <= 0 时忽略，避免把未解出 163 key 的文件写成 0 */
    fun put(
        path: String,
        musicId: Long,
        sizeBytes: Long = 0L,
        fileName: String = "",
        title: String = "",
        artist: String = "",
        durationMs: Long = 0L,
    ) {
        if (musicId <= 0L || path.isBlank()) return
        val shouldSave = synchronized(lock) {
            val primary = pathKey(path)
            val keys = ArrayList<String>(2).apply {
                add(primary)
                fallbackKey(fileName, sizeBytes)?.let(::add)
            }
            val entry = Entry(normalizePath(path), musicId, sizeBytes, title, artist, durationMs, keys, System.currentTimeMillis())
            entries[primary] = entry
            for (key in keys) if (key != primary) aliases[key] = primary
            byId[musicId] = entry
            Fingerprints.key(title, artist, durationMs)?.let { byFingerprint[it] = entry }
            dirty = true
            ++pendingWrites >= 64
        }
        if (shouldSave) save()
    }

    /** 清空内存与磁盘索引 */
    fun clear() {
        synchronized(lock) {
            entries.clear()
            aliases.clear()
            byId.clear()
            byFingerprint.clear()
            signature = ""
            dirty = false
            pendingWrites = 0
        }
        runCatching { file.delete() }
    }

    /** musicId → 本地播放 uri，未命中为 null */
    fun pathOf(musicId: Long): String? = synchronized(lock) { byId[musicId]?.path }

    /** 标题 + 歌手 + 时长指纹 → 本地播放 uri，秒级 ±3 容差 */
    fun findByFingerprint(title: String, artist: String, durationMs: Long): String? {
        synchronized(lock) {
            for (delta in 0L..3L) {
                for (sign in longArrayOf(1L, -1L)) {
                    val key = Fingerprints.key(title, artist, durationMs + sign * delta * 1000L) ?: continue
                    byFingerprint[key]?.let { return it.path }
                }
            }
        }
        return null
    }

    fun setSignature(value: String) {
        synchronized(lock) {
            if (signature == value) return
            signature = value
            dirty = true
        }
    }

    /** 累积写入落盘，扫描结束与进程内批次写入都调用它 */
    fun save() {
        // saveLock 只串行化落盘；JSON 构建与写文件都不持有主查询锁，避免阻塞播放路径
        synchronized(saveLock) {
            val snapshot = synchronized(lock) {
                if (!dirty) return
                dirty = false
                pendingWrites = 0
                signature to entries.entries.map { it.key to it.value }
            }
            val ok = runCatching {
                val root = JSONObject()
                    .put("version", VERSION)
                    .put("signature", snapshot.first)
                    .put("updatedAt", System.currentTimeMillis())
                val rows = JSONObject()
                for ((key, entry) in snapshot.second) {
                    rows.put(key, JSONObject()
                        .put("path", entry.path)
                        .put("musicId", entry.musicId)
                        .put("size", entry.sizeBytes)
                        .put("title", entry.title)
                        .put("artist", entry.artist)
                        .put("durationMs", entry.durationMs)
                        .put("keys", JSONArray(entry.keys))
                        .put("updatedAt", entry.updatedAt))
                }
                root.put("entries", rows)
                val temp = File(file.parentFile, file.name + ".tmp")
                temp.writeText(root.toString())
                if (!temp.renameTo(file)) {
                    file.delete()
                    temp.renameTo(file)
                }
            }.isSuccess
            if (!ok) synchronized(lock) { dirty = true }
        }
    }

    private fun load() {
        if (!file.isFile) return
        val root = JSONObject(file.readText())
        if (root.optInt("version") != VERSION) return
        signature = root.optString("signature")
        val rows = root.optJSONObject("entries") ?: return
        val iterator = rows.keys()
        while (iterator.hasNext()) {
            val key = iterator.next()
            val row = rows.optJSONObject(key) ?: continue
            val keys = row.optJSONArray("keys")?.let { array ->
                ArrayList<String>(array.length()).apply { for (i in 0 until array.length()) add(array.optString(i)) }
            } ?: listOf(key)
            val entry = Entry(
                path = row.optString("path"),
                musicId = row.optLong("musicId"),
                sizeBytes = row.optLong("size"),
                title = row.optString("title"),
                artist = row.optString("artist"),
                durationMs = row.optLong("durationMs"),
                keys = keys,
                updatedAt = row.optLong("updatedAt"),
            )
            if (entry.path.isBlank()) continue
            entries[key] = entry
            for (alias in keys) if (alias != key) aliases[alias] = key
            if (entry.musicId > 0L) byId[entry.musicId] = entry
            Fingerprints.key(entry.title, entry.artist, entry.durationMs)?.let { byFingerprint[it] = entry }
        }
    }

    private fun resolve(path: String): Entry? {
        entries[pathKey(path)]?.let { return it }
        aliases[pathKey(path)]?.let { primary -> entries[primary]?.let { return it } }
        return if (path.startsWith("f:")) aliases[path]?.let { entries[it] } else null
    }

    private fun pathKey(path: String): String = "p:" + sha1(normalizePath(path)).take(16)

    private fun fallbackKey(fileName: String, sizeBytes: Long): String? {
        if (fileName.isBlank() || sizeBytes <= 0L) return null
        return "f:" + fileName.lowercase(Locale.ROOT) + ":" + sizeBytes
    }

    companion object {
        private const val VERSION = 1
        private const val FILE_DIR = "local"
        private const val FILE_NAME = "163key-index.json"
        private const val TAG = "163 key(Don't modify):"
        private const val CHUNK_SIZE = 64 * 1024
        private const val CARRY_SIZE = 4 * 1024
        private const val MAX_SCAN_BYTES = 64L * 1024 * 1024
        private val TAG_ASCII = TAG.toByteArray(Charsets.ISO_8859_1)
        private val TAG_UTF16_LE = TAG.toByteArray(Charsets.UTF_16LE)
        private val TAG_UTF16_BE = TAG.toByteArray(Charsets.UTF_16BE)
        private val AES_KEY = "#14ljk_!\\]&0U<'(".toByteArray(Charsets.UTF_8)
        private val INSTANCE_LOCK = Any()
        @Volatile private var instance: MusicIdIndex? = null

        /** 进程内单例，首次访问时读盘 */
        fun of(context: Context): MusicIdIndex {
            instance?.let { return it }
            synchronized(INSTANCE_LOCK) {
                instance?.let { return it }
                return MusicIdIndex(context).also { instance = it }
            }
        }

        /**
         * 从音频内嵌 163 key 解出 musicId
         * @param context - 应用上下文
         * @param uri - 音频地址
         * @returns 网易歌曲 id，未内嵌或解不出为 null
         */
        fun readEmbeddedMusicId(context: Context, uri: Uri): Long? = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                readEmbeddedMusicId(stream)
            }
        }.getOrNull()

        /** 纯流实现，供单测覆盖 ASCII/UTF-16LE/UTF-16BE 及跨分块查找。 */
        internal fun readEmbeddedMusicId(stream: InputStream): Long? {
            val buffer = ByteArray(CHUNK_SIZE)
            var carry = ByteArray(0)
            var total = 0L
            var limit = MAX_SCAN_BYTES
            var headerChecked = false
            while (total < limit) {
                val want = minOf(buffer.size.toLong(), limit - total).toInt()
                val read = stream.read(buffer, 0, want)
                if (read <= 0) break
                total += read
                val chunk = buffer.copyOf(read)
                val data = if (carry.isEmpty()) chunk else ByteArray(carry.size + chunk.size).also {
                    carry.copyInto(it)
                    chunk.copyInto(it, carry.size)
                }
                if (!headerChecked) {
                    headerChecked = true
                    if (data.size >= 10 &&
                        data[0] == 'I'.code.toByte() && data[1] == 'D'.code.toByte() && data[2] == '3'.code.toByte() &&
                        data[3].toInt() in 2..4
                    ) {
                        val declared = ((data[6].toInt() and 0x7F) shl 21) or
                            ((data[7].toInt() and 0x7F) shl 14) or
                            ((data[8].toInt() and 0x7F) shl 7) or
                            (data[9].toInt() and 0x7F)
                        if (declared > 0) limit = minOf(10L + declared + 10L, MAX_SCAN_BYTES)
                    }
                }
                for (hit in findTags(data)) {
                    decodeToken(data, hit)?.let { return it }
                }
                carry = if (data.size > CARRY_SIZE) {
                    data.copyOfRange(data.size - CARRY_SIZE, data.size)
                } else {
                    data
                }
            }
            return null
        }

        private data class TagHit(val offset: Int, val tagLength: Int, val step: Int, val littleEndian: Boolean)

        private fun findTags(data: ByteArray): List<TagHit> {
            val hits = ArrayList<TagHit>()
            addHits(hits, data, TAG_ASCII, 1, false)
            addHits(hits, data, TAG_UTF16_LE, 2, true)
            addHits(hits, data, TAG_UTF16_BE, 2, false)
            hits.sortBy { it.offset }
            return hits
        }

        private fun addHits(hits: MutableList<TagHit>, data: ByteArray, pattern: ByteArray, step: Int, littleEndian: Boolean) {
            var from = 0
            while (true) {
                val at = findBytes(data, pattern, from) ?: break
                hits.add(TagHit(at, pattern.size, step, littleEndian))
                from = at + 1
            }
        }

        private fun findBytes(data: ByteArray, pattern: ByteArray, fromIndex: Int = 0): Int? {
            if (pattern.isEmpty() || data.size < pattern.size) return null
            var i = fromIndex.coerceAtLeast(0)
            while (i <= data.size - pattern.size) {
                if (data[i] == pattern[0]) {
                    var j = 1
                    while (j < pattern.size && data[i + j] == pattern[j]) j++
                    if (j == pattern.size) return i
                }
                i++
            }
            return null
        }

        private fun decodeToken(data: ByteArray, hit: TagHit): Long? {
            var pos = hit.offset + hit.tagLength
            val token = StringBuilder()
            var completed = false
            if (hit.step == 1) {
                while (pos < data.size) {
                    val c = data[pos].toInt() and 0xFF
                    if (c == '='.code) {
                        token.append('=')
                        pos++
                        if (pos < data.size && data[pos].toInt() == '='.code) {
                            token.append('=')
                            pos++
                        }
                        decodeMusicId(token.toString())?.let { return it }
                        completed = true
                        break
                    }
                    if (!isBase64(c)) {
                        completed = true
                        break
                    }
                    token.append(c.toChar())
                    pos++
                    if (token.length >= 64 && token.length % 4 == 0) {
                        decodeMusicId(token.toString())?.let { return it }
                    }
                }
                if (!completed && pos >= data.size) return null
            } else {
                while (pos + 1 < data.size) {
                    val c = readChar(data, pos, hit.littleEndian)
                    if (c == '='.code) {
                        token.append('=')
                        pos += 2
                        if (pos + 1 < data.size) {
                            if (readChar(data, pos, hit.littleEndian) == '='.code) {
                                token.append('=')
                                pos += 2
                            }
                        }
                        decodeMusicId(token.toString())?.let { return it }
                        completed = true
                        break
                    }
                    if (!isBase64(c)) {
                        completed = true
                        break
                    }
                    token.append(c.toChar())
                    pos += 2
                    if (token.length >= 64 && token.length % 4 == 0) {
                        decodeMusicId(token.toString())?.let { return it }
                    }
                }
                if (!completed && pos + 1 >= data.size) return null
            }
            return null
        }

        private fun readChar(data: ByteArray, pos: Int, littleEndian: Boolean): Int {
            val b0 = data[pos].toInt() and 0xFF
            val b1 = data[pos + 1].toInt() and 0xFF
            return if (littleEndian) b0 or (b1 shl 8) else (b0 shl 8) or b1
        }

        private fun isBase64(c: Int): Boolean =
            c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code ||
                c == '+'.code || c == '/'.code || c == '='.code

        private fun decodeMusicId(token: String): Long? = runCatching {
            val raw = Base64.getDecoder().decode(token)
            if (raw.isEmpty() || raw.size % 16 != 0) return@runCatching null
            val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(AES_KEY, "AES"))
            val plain = String(cipher.doFinal(raw), Charsets.UTF_8)
            val json = when {
                plain.startsWith("music:") -> plain.removePrefix("music:")
                plain.startsWith("{") -> plain
                else -> return@runCatching null
            }
            Regex("\"musicId\"\\s*:\\s*(\\d+)").find(json)?.groupValues?.get(1)?.toLongOrNull()
        }.getOrNull()

        internal fun normalizePath(path: String): String =
            path.substringBefore('?').replace('\\', '/').trim().trimEnd('/').lowercase(Locale.ROOT)

        internal fun sha1(value: String): String {
            val digest = MessageDigest.getInstance("SHA-1").digest(value.toByteArray(Charsets.UTF_8))
            val out = StringBuilder(digest.size * 2)
            for (byte in digest) out.append(String.format(Locale.ROOT, "%02x", byte))
            return out.toString()
        }
    }
}

/** 云端曲目对回本地文件的指纹规则，与 SPlayer 的 163 指纹索引一致 */
internal object Fingerprints {
    private val BRACKETS = Regex("[(（\\[【].*?[)）\\]】]")
    private val FEAT = Regex("(?i)\\bfeat\\.?\\b.*$")
    private val FT = Regex("(?i)\\bft\\.?\\b.*$")
    private val NOISE = Regex("[\\s\\p{Punct}]")

    fun key(title: String, artist: String, durationMs: Long): String? {
        if (title.isBlank()) return null
        return "fp:" + normalize(title) + "|" + normalize(artist) + "|" + (durationMs / 1000L)
    }

    private fun normalize(value: String): String = value
        .replace(BRACKETS, "")
        .replace(FEAT, "")
        .replace(FT, "")
        .lowercase(Locale.ROOT)
        .replace(NOISE, "")
}
