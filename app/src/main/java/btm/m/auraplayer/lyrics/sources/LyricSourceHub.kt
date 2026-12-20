package btm.m.auraplayer.lyrics

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 四平台统一调度：QQ / 网易云 / 酷我 / 酷狗各取一次，每源一行日志，再按 LyricScoring 挑最优。
 *
 * 顺序即打分里的「来源名次」（QQ 0、网易云 1、酷我 2、酷狗 3），同一内容时靠前的高分。
 * 请求并发发出、按顺序收，慢源不会拖住快源：先到的先记日志，最后统一裁决。
 */
object LyricSourceHub {

    private const val TAG = LyricSourceResult.TAG
    private const val BUDGET_MS = 9_000L

    /** 来源顺序，也是打分用的 sourcePriority。 */
    val ORDER = listOf("qq", "netease", "kuwo", "kugou")

    /** 手动匹配用的一条候选。 */
    data class HubCandidate(
        val source: String,
        val id: String,
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
    )

    /** 裁决结果：正文载荷 + 命中的格式 + 分数（带明细）。 */
    data class Pick(
        val payload: LyricSourcePayload,
        val format: LyricFormat,
        val score: LyricScore,
    ) {
        val result: LyricSourceResult get() = payload.result
    }

    fun sourcePriority(source: String): Int = ORDER.indexOf(source).let { if (it < 0) ORDER.size else it }

    /**
     * 并发问四源，返回得分最高的一份。
     * @param title 曲名
     * @param artist 歌手
     * @param album 专辑
     * @param durationMs 曲目时长（毫秒），参与时长吻合打分
     * @param neteaseId 已知的网易云 id（云曲目可直取）
     * @param qqId 已知的 QQ 音乐 songID
     * @param budgetMs 总预算；超时未答的源按未命中处理
     * @returns 最优结果；四源都没有时 null
     */
    suspend fun race(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        neteaseId: String? = null,
        qqId: String? = null,
        /** 本地文件路径：酷狗 hash 搜索用，在线曲目可为空 */
        filePath: String? = null,
        budgetMs: Long = BUDGET_MS,
        /** 用户设置的格式优先级：同分候选之间按它再裁决。 */
        formatPriority: List<LyricFormat> = LyricFormat.DEFAULT_PRIORITY,
    ): Pick? = coroutineScope {
        val started = SystemClock.elapsedRealtime()
        val qq = async { QqLyricSource.fetch(title, artist, album, durationMs, qqId) }
        val netease = async { NeteaseLyricSource.fetch(title, artist, album, durationMs, neteaseId) }
        val kuwo = async { KuwoLyricSource.fetch(title, artist, album, durationMs) }
        val kugou = async { KugouLyricSource.fetch(title, "", durationMs, filePath = filePath) }
        val jobs = listOf(
            "qq" to qq,
            "netease" to netease,
            "kuwo" to kuwo,
            "kugou" to kugou,
        )
        val rows = ArrayList<Pair<String, LyricSourcePayload>>(4)
        for ((name, job) in jobs) {
            val left = budgetMs - (SystemClock.elapsedRealtime() - started)
            if (left <= 0L) {
                LyricSourceResult.logMiss(name, "budget exhausted")
                continue
            }
            val payload = withTimeoutOrNull(left) { job.await() }
            if (payload == null) {
                LyricSourceResult.logMiss(name, "no answer")
                continue
            }
            LyricSourceResult.logLine(payload.result)
            rows.add(name to payload)
        }
        pick(rows, durationMs, formatPriority)
    }

    /**
     * 按 source+id 取一条（手动匹配选中后用）。
     * @param source 平台名
     * @param id 该平台的 id；酷狗忽略（其候选不是歌曲 id）
     */
    suspend fun fetchCandidate(
        source: String,
        id: String,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        filePath: String? = null,
    ): LyricSourcePayload? = when (source) {
        "qq" -> QqLyricSource.fetch(title, artist, album, durationMs, id)
        "netease" -> NeteaseLyricSource.fetch(title, artist, album, durationMs, id)
        "kuwo" -> KuwoLyricSource.fetchById(id, title, artist, album, durationMs)
        "kugou" -> KugouLyricSource.fetch(title, "", durationMs, filePath = filePath)
        else -> null
    }

    /** 手动匹配用：四平台各给出自己的候选。任一平台失败只影响它自己。 */
    suspend fun candidates(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        limitPerSource: Int = 6,
        filePath: String? = null,
    ): List<HubCandidate> = withContext(Dispatchers.IO) {
        val terms = listOf(title, artist).filter { it.isNotBlank() }.joinToString(" ")
        if (terms.isBlank()) return@withContext emptyList()
        val rows = ArrayList<HubCandidate>()
        rows.addAll(NeteaseLyricSource.list(terms).take(limitPerSource))
        rows.addAll(KuwoLyricSource.list(terms).take(limitPerSource))
        rows.addAll(KugouLyricSource.list(terms, durationMs, filePath = filePath).take(limitPerSource))
        rows.addAll(QqLyricSource.list(terms).take(limitPerSource))
        rows
    }

    private fun pick(
        rows: List<Pair<String, LyricSourcePayload>>,
        durationMs: Long,
        formatPriority: List<LyricFormat>,
    ): Pick? {
        if (rows.isEmpty()) {
            Log.w(TAG, "picked=none (no source answered)")
            return null
        }
        var best: Pick? = null
        var bestCandidate: LyricCandidate? = null
        for ((name, payload) in rows) {
            val result = payload.result
            val format = LyricFormat.fromName(result.format) ?: LyricFormat.sniff(result.text)
            val doc = LyricFormats.parseAuto(result.text)
            val translation = payload.translation != null || doc.hasTranslation
            val roma = payload.roma != null || doc.hasRoma
            val lyricDuration = if (doc.lines.isNotEmpty()) doc.durationMs
            else LyricParse.parse(result.text).lastOrNull()?.end ?: 0
            val candidate = LyricCandidate(
                format = format,
                hasWordByWord = result.hasWordByWord,
                hasTranslation = translation,
                hasRoma = roma,
                durationMatch = DurationMatch.of(lyricDuration, durationMs.toInt()),
                sourcePriority = sourcePriority(name),
                origin = name,
            )
            Log.i(
                TAG,
                "candidate source=" + name + " format=" + result.format +
                    " wordByWord=" + result.hasWordByWord + " lines=" + result.lineCount +
                    " score=" + candidate.score.explain(),
            )
            val current = bestCandidate
            if (current == null || compareCandidates(candidate, current, formatPriority) < 0) {
                bestCandidate = candidate
                best = Pick(payload, format, candidate.score)
            }
        }
        val winner = best ?: return null
        Log.i(
            TAG,
            "picked=" + winner.payload.result.source + " score=" + winner.score.total +
                " format=" + winner.payload.result.format +
                " wordByWord=" + winner.payload.result.hasWordByWord +
                " (" + winner.score.explain() + ")",
        )
        return winner
    }
}
