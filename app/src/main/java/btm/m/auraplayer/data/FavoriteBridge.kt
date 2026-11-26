package btm.m.auraplayer.data

import android.content.Context
import btm.m.auraplayer.local.Fingerprints
import btm.m.auraplayer.local.MusicIdIndex

/**
 * 本地收藏与在线收藏的统一判定层。
 *
 * 两个来源在 AuraPlayer 里各自独立存储：
 * - 本地：`LibraryHistory`（SharedPreferences `aura.library` 的 `favorites`），键为 `Song.key`，
 *   本地曲形如 `local:<uri>`，云端曲形如 `cloud:<id>` / `cloud:qq:<id>`。
 * - 在线：网易云 liked song id 集合（`AuraViewModel.cloudLikedIds`），纯内存、账号级。
 *
 * 本类只做「读判定」合并，不改写任何一侧的存储。匹配顺序：
 * 1. `Song.key` 直接命中；
 * 2. 已解析的 163 `musicId`（`MusicIdIndex`）双向反查；
 * 3. 标题 + 歌手 + 时长 ±3 秒指纹（`MusicIdIndex.findByFingerprint`，规则与 SPlayer 的 163 指纹一致）。
 *
 * 冲突处理：同一首在两个来源状态不一致时，**读判定取并集**（任一来源为已收藏即显示已收藏），
 * 因为本地键是设备私有标记、在线键是账号级标记，两者都不具备否决另一方的权威性；
 * 写操作仍按来源分流，取消收藏时由调用方（`AuraViewModel.toggleFavorite`）用
 * [relatedLocalKeys] 清理另一来源的等价条目，避免出现「取消了但还亮着」。
 *
 * 在线集合尚未加载（`likesReady == false`）时，不因空集把云端曲判为未收藏，
 * 只保留本地映射与指纹这两条证据链。
 */
object FavoriteBridge {

    /**
     * 一次判定用的只读快照，避免逐曲读取 SharedPreferences 或重复归一化路径。
     * 由 [snapshot] 构建，调用方缓存，收藏来源变化时重建。
     */
    class Snapshot internal constructor(
        /** 归一化后的本地音频路径集合（不含 `local:` 前缀） */
        internal val localPaths: Set<String>,
        /** 原始本地收藏键集合，用于 `Song.key` 直接命中 */
        val localKeys: Set<String>,
        /** 在线收藏 id 集合 */
        val likedMusicIds: Set<Long>,
        /** 在线收藏对应到的本地音频路径集合（归一化） */
        internal val likedPaths: Set<String>,
        /** 在线收藏是否已加载完成 */
        val likesReady: Boolean,
    )

    /**
     * 构建判定快照
     * @param context - 应用上下文，用于取 [MusicIdIndex] 单例
     * @param localKeys - `LibraryHistory.favorites()` 的原始键集合
     * @param likedMusicIds - 在线收藏 id 集合
     * @param likesReady - 在线收藏是否已加载
     * @returns 可缓存的快照
     */
    fun snapshot(
        context: Context,
        localKeys: Set<String>,
        likedMusicIds: Set<Long>,
        likesReady: Boolean,
    ): Snapshot {
        val index = MusicIdIndex.of(context)
        val localPaths = HashSet<String>(localKeys.size)
        for (key in localKeys) {
            if (!key.startsWith(LOCAL_PREFIX)) continue
            localPaths += MusicIdIndex.normalizePath(key.removePrefix(LOCAL_PREFIX))
        }
        val likedPaths = HashSet<String>(likedMusicIds.size)
        for (id in likedMusicIds) index.pathOf(id)?.let { likedPaths += MusicIdIndex.normalizePath(it) }
        return Snapshot(localPaths, localKeys, likedMusicIds, likedPaths, likesReady)
    }

    /**
     * 统一判定一首歌是否已收藏
     *
     * 单曲高频调用路径，只做集合查询与两次索引查询，不遍历任何列表。
     * @param context - 应用上下文
     * @param song - 待判定的曲目，本地或云端语义由 [Song.cloud] 决定
     * @param snapshot - [snapshot] 构建的缓存快照
     * @returns 任一来源命中即为 true
     */
    fun isFavoriteUnified(context: Context, song: Song, snapshot: Snapshot): Boolean {
        if (song.key in snapshot.localKeys) return true
        if (song.netease && song.id > 0L && song.id in snapshot.likedMusicIds) return true

        val index = MusicIdIndex.of(context)
        // 只有网易云曲能走 163 musicId 映射；QQ 云端曲的 id 与网易云 id 空间无关，
        // 落在 else 分支后因 uri 为 http 地址而自然不命中，不会误判。
        return if (song.netease) {
            // 云端曲 → 本地同曲：musicId 反查本地路径
            if (song.id > 0L) {
                val path = index.pathOf(song.id)
                if (path != null && MusicIdIndex.normalizePath(path) in snapshot.localPaths) return true
            }
            // 云端曲 → 本地同曲：标题/歌手/时长指纹反查
            val hit = index.findByFingerprint(song.title, song.artist, song.duration)
            hit != null && MusicIdIndex.normalizePath(hit) in snapshot.localPaths
        } else {
            // 本地曲 → 在线收藏：内嵌 musicId 落在 liked 集合，或路径本身已被在线收藏映射到
            val musicId = index.lookup(song.uri)
            if (musicId != null && musicId in snapshot.likedMusicIds) return true
            MusicIdIndex.normalizePath(song.uri) in snapshot.likedPaths
        }
    }

    /**
     * 批量统一判定
     *
     * 在单曲判定之外，额外用调用方给出的曲池做一次双向指纹比对，
     * 覆盖「本地文件没有内嵌 163 key、索引里也没有登记」时仍应互相认出的同曲。
     * @param songs - 待判定的曲目
     * @param pool - 可选曲池（例如 `AuraViewModel.knownSongs`），用于补指纹
     * @returns 判定为已收藏的子集，顺序与入参一致
     */
    fun unifiedFavorites(
        context: Context,
        songs: List<Song>,
        snapshot: Snapshot,
        pool: List<Song> = emptyList(),
    ): List<Song> {
        if (songs.isEmpty()) return emptyList()
        val fingerprints = if (pool.isEmpty()) emptyMap() else fingerprintIndex(pool, snapshot)
        return songs.filter { song ->
            isFavoriteUnified(context, song, snapshot) ||
                fingerprints[Fingerprints.key(song.title, song.artist, song.duration)] == true
        }
    }

    /**
     * 该曲在本地收藏侧的等价键集合
     *
     * 取消在线收藏时用它在本地侧一并清理，保证并集判定不会残留。
     * @param context - 应用上下文
     * @param song - 云端曲目
     * @returns `local:<uri>` 形式的键集合；无映射时为空
     */
    fun relatedLocalKeys(context: Context, song: Song): Set<String> {
        if (!song.netease || song.id <= 0L) return emptySet()
        val index = MusicIdIndex.of(context)
        val out = LinkedHashSet<String>(2)
        index.pathOf(song.id)?.let { out += LOCAL_PREFIX + it }
        index.findByFingerprint(song.title, song.artist, song.duration)?.let { out += LOCAL_PREFIX + it }
        return out
    }

    /**
     * 曲池里「对侧已收藏」的曲目指纹集合
     *
     * @param pool - 候选曲池
     * @param snapshot - 判定快照
     * @returns 指纹 → true 的映射，未命中不出现在结果里
     */
    private fun fingerprintIndex(pool: List<Song>, snapshot: Snapshot): Map<String?, Boolean> {
        val out = HashMap<String?, Boolean>(pool.size)
        for (song in pool) {
            val marked = if (song.netease) {
                (song.id > 0L && song.id in snapshot.likedMusicIds) || song.key in snapshot.localKeys
            } else {
                song.key in snapshot.localKeys ||
                    MusicIdIndex.normalizePath(song.uri) in snapshot.likedPaths
            }
            if (!marked) continue
            Fingerprints.key(song.title, song.artist, song.duration)?.let { out[it] = true }
        }
        return out
    }

    private const val LOCAL_PREFIX = "local:"
}
