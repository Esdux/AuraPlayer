// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 一首歌手动指定的歌词条目：哪个来源、哪一条，以及当时用来复核的元数据。
 *
 * 只存元数据而不存歌词正文——正文由 [ManualLyricMatch] 按来源重新取，
 * 这样来源那边更新了歌词，手动指定也跟着更新。
 */
data class ManualLyricOverride(
    val source: String,
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val savedAt: Long = System.currentTimeMillis(),
)

/**
 * 手动匹配结果的本地覆盖表：songKey → 指定来源/ID。
 *
 * 落在应用私有目录的单个 JSON（filesDir/lyrics/manual-overrides.json）：
 * `{"version":1,"entries":{"<songKey>":{"source":"qq","id":"…","title":"…","artist":"…",
 * "album":"…","durationMs":0,"savedAt":0}}}`。进程内共享同一实例，
 * 仓库侧与弹层侧读到的是同一份内存表；每次写入整体落盘（临时文件 + 原子替换），
 * 中途被杀不会留下半个文件。
 */
class ManualLyricOverrideStore(context: Context) {

    private val directory = File(context.filesDir, "lyrics").apply { mkdirs() }
    private val file = File(directory, "manual-overrides.json")
    private val lock = Any()
    private val entries = LinkedHashMap<String, ManualLyricOverride>()
    private var loaded = false

    fun get(songKey: String): ManualLyricOverride? = synchronized(lock) {
        ensureLoaded()
        entries[songKey]
    }

    fun all(): Map<String, ManualLyricOverride> = synchronized(lock) {
        ensureLoaded()
        LinkedHashMap(entries)
    }

    fun put(songKey: String, override: ManualLyricOverride) = synchronized(lock) {
        ensureLoaded()
        entries[songKey] = override
        persist()
    }

    fun remove(songKey: String): Boolean = synchronized(lock) {
        ensureLoaded()
        val removed = entries.remove(songKey) != null
        if (removed) persist()
        removed
    }

    fun clear() = synchronized(lock) {
        ensureLoaded()
        entries.clear()
        persist()
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val text = runCatching { file.takeIf(File::isFile)?.readText() }.getOrNull() ?: return
        val table = runCatching { JSONObject(text).optJSONObject("entries") }.getOrNull() ?: return
        table.keys().forEach { key ->
            val row = table.optJSONObject(key) ?: return@forEach
            val source = row.optString("source")
            if (source.isEmpty()) return@forEach
            entries[key] = ManualLyricOverride(
                source = source,
                id = row.optString("id"),
                title = row.optString("title"),
                artist = row.optString("artist"),
                album = row.optString("album"),
                durationMs = row.optLong("durationMs"),
                savedAt = row.optLong("savedAt"),
            )
        }
    }

    private fun persist() {
        runCatching {
            directory.mkdirs()
            val table = JSONObject()
            entries.forEach { (key, value) ->
                table.put(key, JSONObject().apply {
                    put("source", value.source)
                    put("id", value.id)
                    put("title", value.title)
                    put("artist", value.artist)
                    put("album", value.album)
                    put("durationMs", value.durationMs)
                    put("savedAt", value.savedAt)
                })
            }
            val payload = JSONObject().put("version", 1).put("entries", table).toString()
            val tmp = File(directory, file.name + ".tmp")
            tmp.writeText(payload)
            runCatching {
                Files.move(
                    tmp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
                )
            }.onFailure {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    companion object {
        private val sharedLock = Any()

        @Volatile
        private var shared: ManualLyricOverrideStore? = null

        /** 进程级共享：仓库侧与弹层侧读写同一份缓存，不会互相覆盖。 */
        fun of(context: Context): ManualLyricOverrideStore = shared ?: synchronized(sharedLock) {
            shared ?: ManualLyricOverrideStore(context.applicationContext).also { shared = it }
        }
    }
}
