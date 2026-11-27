// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import btm.m.auraplayer.data.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 手动匹配页里能指定的来源，与包内的 [OnlineLyrics.Src] 一一对应。 */
enum class ManualLyricSource(val key: String, val label: String) {
    QQ("qq", "QQ音乐"),
    NETEASE("netease", "网易云音乐"),
    KUWO("kuwo", "酷我音乐"),
    KUGOU("kugou", "酷狗音乐"),
    LRCLIB("lrclib", "LrcLib"),
    ;

    internal fun src(): OnlineLyrics.Src = when (this) {
        QQ -> OnlineLyrics.Src.QQ
        NETEASE -> OnlineLyrics.Src.NETEASE
        KUWO -> OnlineLyrics.Src.KUWO
        KUGOU -> OnlineLyrics.Src.KUGOU
        LRCLIB -> OnlineLyrics.Src.LRCLIB
    }

    companion object {
        fun of(key: String?): ManualLyricSource = entries.firstOrNull { it.key == key } ?: QQ
    }
}

/** 一条搜索结果。[lines] 为 null 表示还没取到词，列表里显示“取词中”。 */
data class ManualLyricCandidate(
    val source: ManualLyricSource,
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val score: Int,
    val lines: Int? = null,
    val format: String = "",
    val wordTimed: Boolean = false,
) {
    fun toOverride(): ManualLyricOverride =
        ManualLyricOverride(source.key, id, title, artist, album, durationMs)
}

/**
 * 手动匹配：按歌名/歌手搜索各个有候选列表的来源，选中后按来源与 ID 取词。
 *
 * 只有 QQ 音乐与酷我提供了“列出候选”的接口（[QqLyrics.search] / [KuwoLyrics.search]），
 * 所以候选来自这两家；其余来源没有候选列表，但仍可作为手动匹配的落点——
 * 覆盖表里记的是来源与 ID，取词时按来源走 [OnlineLyrics.ask]（网易云、QQ 能按 ID 精确取）。
 */
object ManualLyricMatch {

    private const val MAX_CANDIDATES = 12
    private const val FETCH_PARALLELISM = 3
    private const val BUDGET_MS = 20_000L

    /**
     * 一次搜索：先发候选元数据，再并发补上“格式 · 行数”，每取到一条就再发一次，
     * 弹层因此是逐行变实而不是等全部取完。
     */
    fun search(song: Song, query: String): Flow<List<ManualLyricCandidate>> = channelFlow {
        val terms = searchTerms(song, query)
        val wanted = LyricMatch.Wanted(NcmLyrics.build(song.title, song.artist, song.album, song.duration))
        val candidates = candidates(song, terms, wanted)
        this@channelFlow.send(candidates)
        if (candidates.isEmpty()) return@channelFlow
        val filled = candidates.toMutableList()
        val permits = Semaphore(FETCH_PARALLELISM)
        withTimeoutOrNull(BUDGET_MS) {
            coroutineScope {
                candidates.forEachIndexed { index, candidate ->
                    launch(Dispatchers.IO) {
                        permits.withPermit {
                            val loaded = resolve(candidate) ?: return@withPermit
                            synchronized(filled) {
                                filled[index] = candidate.copy(
                                    lines = loaded.first.size,
                                    format = formatOf(candidate.source, loaded.second),
                                    wordTimed = loaded.second,
                                )
                            }
                            runCatching { this@channelFlow.send(filled.toList()) }
                        }
                    }
                }
            }
        }
    }

    /** 取这一条的歌词；空表示这条取不到，选中时提示换一条。 */
    suspend fun linesOf(candidate: ManualLyricCandidate): List<LyricLine> =
        withContext(Dispatchers.IO) { resolve(candidate)?.first.orEmpty() }

    /** 覆盖表里那条记录对应的歌词；取不到返回空，调用方落回自动匹配。 */
    suspend fun linesOf(override: ManualLyricOverride): List<LyricLine> = withContext(Dispatchers.IO) {
        resolve(
            ManualLyricCandidate(
                source = ManualLyricSource.of(override.source),
                id = override.id,
                title = override.title,
                artist = override.artist,
                album = override.album,
                durationMs = override.durationMs,
                score = Int.MAX_VALUE,
            )
        )?.first.orEmpty()
    }

    /** 来源内部格式与时间粒度，列表里直接给用户看。 */
    fun formatOf(source: ManualLyricSource, wordTimed: Boolean): String = when (source) {
        ManualLyricSource.QQ -> if (wordTimed) "QRC · 逐字" else "LRC · 逐行"
        ManualLyricSource.NETEASE -> if (wordTimed) "YRC · 逐字" else "LRC · 逐行"
        ManualLyricSource.KUWO -> if (wordTimed) "LRCX · 逐字" else "LRC · 逐行"
        ManualLyricSource.KUGOU -> if (wordTimed) "KRC · 逐字" else "LRC · 逐行"
        ManualLyricSource.LRCLIB -> if (wordTimed) "TTML · 逐字" else "LRC · 逐行"
    }

    private fun searchTerms(song: Song, query: String): String {
        val typed = query.trim()
        if (typed.isNotEmpty()) return typed
        return listOf(song.title, song.artist).filter { it.isNotBlank() }.joinToString(" ")
    }

    // 候选检索要走网络：调用方在 Main（面板刚打开就发起），直接调用会抛
    // NetworkOnMainThreadException，被 runCatching 吞掉 → 面板里 QQ/酷我永远没有条目。
    private suspend fun candidates(song: Song, terms: String, wanted: LyricMatch.Wanted): List<ManualLyricCandidate> =
        withContext(Dispatchers.IO) {
        if (terms.isBlank()) return@withContext emptyList()
        val answered = booleanArrayOf(false)
        val rows = buildList {
            runCatching { QqLyrics.search(terms, answered) }.getOrNull()
                ?.forEach { add(ManualLyricSource.QQ to it) }
            runCatching { KuwoLyrics.search(terms, answered) }.getOrNull()
                ?.forEach { add(ManualLyricSource.KUWO to it) }
            // 四平台统一入口：网易云与酷狗本就没有候选列表，这里一并补上；
            // 与上面重复的 (来源, id) 在下面去重。
            runCatching { LyricSourceHub.candidates(song.title, song.artist, song.album, song.duration) }
                .getOrNull().orEmpty()
                .forEach { hub ->
                    val candidate = LyricMatch.Candidate(
                        hub.id, hub.title, hub.artist, hub.album, hub.durationMs, null,
                    )
                    add(ManualLyricSource.of(hub.source) to candidate)
                }
        }
        rows
            .distinctBy { it.first.key + ":" + it.second.id }
            .map { row ->
                val candidate = row.second
                ManualLyricCandidate(
                    source = row.first,
                    id = candidate.id,
                    title = candidate.title,
                    artist = candidate.artist,
                    album = candidate.album,
                    durationMs = candidate.durationMs,
                    score = LyricMatch.score(candidate, wanted),
                )
            }
            .filter { it.id.isNotBlank() && it.title.isNotBlank() }
            .sortedWith(compareByDescending<ManualLyricCandidate> { it.score }.thenBy { it.source.ordinal })
            .take(MAX_CANDIDATES)
    }

    private data class Hit(
        val body: String,
        val translation: String?,
        val roma: String?,
        val words: Boolean,
    )

    private fun queryFor(candidate: ManualLyricCandidate): NcmLyrics.Query =
        NcmLyrics.Query(
            candidate.title,
            candidate.artist,
            candidate.album,
            candidate.durationMs,
            // QQ 音乐认自己的 id，给了 id 就不必再靠名字去猜（同名翻唱最容易猜错）。
            if (candidate.source == ManualLyricSource.QQ) candidate.id else null,
        )

    private suspend fun resolve(candidate: ManualLyricCandidate): Pair<List<LyricLine>, Boolean>? {
        val hit = hit(candidate) ?: return null
        val parsed = LyricParse.splitInlineTranslations(
            LyricParse.parse(hit.body, hit.translation, hit.roma)
        )
        if (parsed.isEmpty()) return null
        return parsed to hit.words
    }

    private suspend fun hit(candidate: ManualLyricCandidate): Hit? = runCatching {
        // 先走四平台统一入口（带 source/format/wordByWord 日志）；它没结果才回落原有链路。
        LyricSourceHub.fetchCandidate(
            source = candidate.source.key,
            id = candidate.id,
            title = candidate.title,
            artist = candidate.artist,
            album = candidate.album,
            durationMs = candidate.durationMs,
        )?.let { payload ->
            return@runCatching Hit(
                payload.result.text,
                payload.translation,
                payload.roma,
                payload.result.hasWordByWord,
            )
        }
        if (candidate.source == ManualLyricSource.NETEASE && candidate.id.toLongOrNull() != null) {
            // 网易云给了 id 就按 id 精确取，不再走名字搜索。
            NcmLyrics.lyricsOf(candidate.id, android.os.SystemClock.uptimeMillis())?.let {
                Hit(it.body, it.translation, it.roma, it.words)
            }
        } else {
            OnlineLyrics.ask(candidate.source.src(), queryFor(candidate))?.let {
                Hit(it.body, it.translation, it.roma, it.words)
            }
        }
    }.getOrNull()
}
