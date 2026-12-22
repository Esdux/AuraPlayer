// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import btm.m.auraplayer.data.HdrCoverDatabase
import btm.m.auraplayer.data.HdrCoverLabel
import coil3.Image

/**
 * 强引用保存少量已解码的播放器封面。
 *
 * Coil 的共享内存缓存会被整个应用的封面请求共享；浏览云端页面时，已预载的相邻封面可能在
 * 用户点击切歌前被淘汰。播放器用 [get] 的结果作为切换动画的占位图，从而在 Coil 重新取图时
 * 始终有正确封面可立即绘制，不会出现空封面停顿。
 */
internal object PreloadedCoverCache {
    private const val MAX_ENTRIES = 6
    private val lock = Any()
    private val entries = LinkedHashMap<String, Image>(MAX_ENTRIES, 0.75f, true)

    fun key(
        artwork: String,
        database: HdrCoverDatabase? = null,
        generation: Long? = null,
        label: HdrCoverLabel? = null,
    ): String {
        val variant = if (database == null || generation == null) "sdr"
        else "hdr:$generation:${label?.title.orEmpty()}:${label?.artist.orEmpty()}"
        return "$variant\u0000${artwork.trim()}"
    }

    fun put(key: String, image: Image) {
        if (key.isBlank()) return
        synchronized(lock) {
            entries.remove(key)
            entries[key] = image
            while (entries.size > MAX_ENTRIES) {
                val iterator = entries.entries.iterator()
                if (!iterator.hasNext()) break
                iterator.next()
                iterator.remove()
            }
        }
    }

    fun get(key: String): Image? = synchronized(lock) { entries[key] }

    fun getForArtwork(artwork: String, database: HdrCoverDatabase? = null, generation: Long? = null): Image? {
        val prefix = if (database == null || generation == null) "sdr\u0000" else "hdr:$generation:"
        val suffix = "\u0000${artwork.trim()}"
        synchronized(lock) {
            if (prefix == "sdr\u0000") entries[prefix + artwork.trim()]?.let { return it }
            return entries.keys.firstNotNullOfOrNull { key ->
                if (key.startsWith(prefix) && key.endsWith(suffix)) entries[key] else null
            }
        }
    }

    fun clear() {
        synchronized(lock) { entries.clear() }
    }
}
