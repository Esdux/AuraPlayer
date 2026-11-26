// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import android.util.Log
import btm.m.auraplayer.data.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/**
 * 主歌词没有译文时，从另一平台借一份带译文的歌词，只把译文按时间轴搬过来。
 *
 * 起因（实测）：酷狗的 KRC 通常只带原文（lang=0），contenttype=1 的候选是另一份日文原文而不是
 * 中文；而网易云按 title+artist+duration 找到的同曲目会带 tlyric（`[00:21.85]手指的形状`）。
 * 所以缺译文时去问其他源，正文与时间轴仍旧用主歌词的。
 *
 * 只借译文，不换正文：逐字时间、断行、行尾都保留主歌词的，译文只挂到时间最近的一行上。
 * 失败一律静默：拿不到、对不上、覆盖率不够，都返回原列表，播放页看到的就是原来的歌词。
 */
object CrossTranslation {

    /** 日志 tag：主源 / 译文源 / 命中行数 / 覆盖率都在同一行里。 */
    private const val TAG = "CrossTrans"

    /**
     * 对齐容差（毫秒）。译文行与主歌词行的起始时间差落在这个窗口内才算同一行。
     * 取 ±250ms：同一行在 yrc 与 tlyric 里常差 100~300ms（两边独立测时），
     * 而相邻两行很少有近于 500ms 的间距，再放宽就会把译文挂到隔壁行。
     */
    const val ALIGN_TOLERANCE_MS = 250

    /**
     * 最小覆盖率（百分比）。命中行数不足主歌词行数的 30% 时整份放弃：
     * 对不上的译文多半来自另一版编曲或干脆是另一首歌，补上去比没有更糟。
     */
    const val MIN_COVERAGE_PERCENT = 30

    /**
     * 缺译文的判定线：有文字的歌词行里超过 60% 没有译文，即视为「主歌词缺译文」。
     * 只看有文字的行，间奏空行不参与，否则一首短歌会被几行间奏判成缺译文。
     */
    const val MISSING_TRANSLATION_PERCENT = 60

    /** 译文源的总预算：超时当作没有，已上屏的原文不受影响。 */
    private const val SOURCE_BUDGET_MS = 6_000L

    /** 每个源最多看几个搜索候选：网易云命中率高，候选太多只会拖慢。 */
    private const val CANDIDATES_PER_SOURCE = 2

    /** 找最近译文行时向两侧最多探几个，用来避开已经被占用的相邻条目。 */
    private const val ALIGN_SCAN_RANGE = 4

    /**
     * 主歌词是否缺译文。
     * @param lines 主歌词；空列表或没有可唱的行时算「不缺」（没有可补的对象）
     * @returns true = 有文字的行里超过 [MISSING_TRANSLATION_PERCENT]% 没有译文
     */
    fun needsTranslation(lines: List<LyricLine>): Boolean {
        val sung = lines.filter { singable(it) }
        if (sung.isEmpty()) return false
        val missing = sung.count { it.translation.isNullOrBlank() }
        return missing * 100 > sung.size * MISSING_TRANSLATION_PERCENT
    }

    /**
     * 给主歌词补译文。
     *
     * 只在「主歌词缺译文」时去取其他源；已有译文的行一律不覆盖，命中行数不足
     * [MIN_COVERAGE_PERCENT]% 时整份放弃并返回原列表。异常与超时都静默。
     *
     * @param song 当前曲目（title/artist/album/duration 是搜索依据）
     * @param primary 主歌词（决定正文与时间轴）
     * @param repo 用来读设置、读主源名与主源分数，以及记录日志上下文
     * @returns 补好译文的新列表；没有改动时返回同一个实例
     */
    suspend fun merge(song: Song, primary: List<LyricLine>, repo: LyricsRepository): List<LyricLine> {
        if (primary.size < 2) return primary
        if (!repo.autoMergeTranslationEnabled()) return primary
        // 主歌词已有译文：不打招呼，也不覆盖任何一行。
        if (!needsTranslation(primary)) return primary
        val main = repo.primaryLyricSource()
        return try {
            val borrowed = withTimeoutOrNull(SOURCE_BUDGET_MS) { borrow(song, primary, repo) }
            if (borrowed == null) {
                Log.i(TAG, "primary=" + main + " translation=none hits=0/" + primary.size + " coverage=0%")
                primary
            } else if (borrowed.hits * 100 < primary.size * MIN_COVERAGE_PERCENT) {
                Log.i(
                    TAG,
                    "primary=" + main + " translation=" + borrowed.source + " hits=" + borrowed.hits +
                        "/" + primary.size + " coverage=" + borrowed.coverage + "% dropped (<" +
                        MIN_COVERAGE_PERCENT + "%)",
                )
                primary
            } else {
                Log.i(
                    TAG,
                    "primary=" + main + " translation=" + borrowed.source + " hits=" + borrowed.hits +
                        "/" + primary.size + " coverage=" + borrowed.coverage + "% score=" + borrowed.score +
                        " tolerance=±" + ALIGN_TOLERANCE_MS + "ms",
                )
                borrowed.lines
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "primary=" + main + " failed: " + t)
            primary
        }
    }

    /** 一次成功的借入：来源、补好的列表、命中数、覆盖率（整数百分比）、候选得分。 */
    private data class Borrow(
        val source: String,
        val lines: List<LyricLine>,
        val hits: Int,
        val coverage: Int,
        val score: Int,
    )

    /**
     * 按来源优先级（网易云 → QQ → 酷我 → 酷狗）逐个候选取回，第一份「有足够译文且对得上」的胜出。
     * 主源自己不参与：同一份没有译文的歌词再取一次也不会有。
     */
    private suspend fun borrow(song: Song, primary: List<LyricLine>, repo: LyricsRepository): Borrow? =
        withContext(Dispatchers.IO) {
            val filePath = song.uri.takeIf { !song.cloud && it.isNotBlank() }
            val main = repo.primaryLyricSource()
            val primaryScore = repo.primaryLyricScore()
            val lacking = needsTranslation(primary)
            val candidates = LyricSourceHub.candidates(
                title = song.title,
                artist = song.artist,
                album = song.album,
                durationMs = song.duration,
                limitPerSource = CANDIDATES_PER_SOURCE,
                filePath = filePath,
            )
                .filter { it.source != main }
                .distinctBy { it.source + ":" + it.id }
                .sortedBy { LyricSourceHub.sourcePriority(it.source) }
            for (candidate in candidates) {
                // 源层的 runCatching 会吞掉取消信号，超时后自己再看一次，别把整轮搜索跑完。
                if (!isActive) return@withContext null
                val payload = LyricSourceHub.fetchCandidate(
                    source = candidate.source,
                    id = candidate.id,
                    title = candidate.title,
                    artist = candidate.artist,
                    album = candidate.album,
                    durationMs = candidate.durationMs,
                    filePath = filePath,
                ) ?: continue
                val other = LyricParse.parse(payload.result.text, payload.translation, payload.roma)
                // KRC contenttype=1 常是另一份原文：按文种判掉，只留真正的译文。
                val entries = other.filter { !it.translation.isNullOrBlank() && translates(it) }
                if (entries.isEmpty()) continue
                // 这一份自己也得有足够多的译文行，否则正文对上了也没东西可借。
                if (entries.size * 100 < other.size * MIN_COVERAGE_PERCENT) continue
                val score = scoreOf(candidate.source, payload, other, song.duration)
                // 「其他源得分高于主源」：主源整份没译文时（lacking）不论分数都借；
                // 主源只缺一部分时，分数不如主源的另一份不动，避免用低分源盖掉手头的副轨。
                if (!lacking && primaryScore >= 0 && score <= primaryScore) continue
                val (merged, hits) = align(primary, entries)
                if (hits == 0) continue
                return@withContext Borrow(
                    source = candidate.source,
                    lines = merged,
                    hits = hits,
                    coverage = hits * 100 / primary.size,
                    score = score,
                )
            }
            null
        }

    /**
     * 把译文条目按时间贴到主歌词的行上。
     *
     * 每个译文条目只给一行（最近的一行），每行只收一个条目，已有译文的行跳过。
     * 译文条目与主歌词行各按 start 排序后二分定位，只在 [ALIGN_TOLERANCE_MS] 内成立。
     *
     * @returns 补好的列表（未命中任何行时返回原列表 instance）与命中行数
     */
    private fun align(primary: List<LyricLine>, entries: List<LyricLine>): Pair<List<LyricLine>, Int> {
        val sorted = entries.sortedBy { it.start }
        val starts = IntArray(sorted.size) { sorted[it].start }
        val taken = BooleanArray(sorted.size)
        val out = ArrayList<LyricLine>(primary.size)
        var hits = 0
        for (line in primary) {
            if (!line.translation.isNullOrBlank() || !singable(line)) {
                out.add(line)
                continue
            }
            val k = nearestFree(starts, taken, line.start)
            val text = if (k < 0) null else sorted[k].translation
            if (k < 0 || text.isNullOrBlank()) {
                out.add(line)
                continue
            }
            taken[k] = true
            // 复制整行：逐字数组、行尾、对唱歌手一侧、背景和声都保留主歌词的。
            val copy = LyricLine(
                line.text, text, line.roma, line.start, line.end, line.opposite,
                line.sylStart, line.sylEnd, line.charEnd,
            )
            copy.bg = line.bg
            out.add(copy)
            hits++
        }
        return if (hits == 0) primary to 0 else out to hits
    }

    /** 在已排序的译文起点里找离 at 最近、未被占用、且落在容差内的一条；没有则 -1。 */
    private fun nearestFree(starts: IntArray, taken: BooleanArray, at: Int): Int {
        if (starts.isEmpty()) return -1
        var lo = 0
        var hi = starts.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (starts[mid] < at) lo = mid + 1 else hi = mid
        }
        var best = -1
        var bestGap = Int.MAX_VALUE
        for (d in 0..ALIGN_SCAN_RANGE) {
            for (k in intArrayOf(lo - 1 - d, lo + d)) {
                if (k < 0 || k >= starts.size || taken[k]) continue
                val gap = abs(starts[k] - at)
                if (gap <= ALIGN_TOLERANCE_MS && gap < bestGap) {
                    best = k
                    bestGap = gap
                }
            }
        }
        return best
    }

    /** 候选自己的分数（与 Hub 同一口径），只用于和主源比高低。 */
    private fun scoreOf(source: String, payload: LyricSourcePayload, lines: List<LyricLine>, durationMs: Long): Int {
        val format = LyricFormat.fromName(payload.result.format) ?: LyricFormat.sniff(payload.result.text)
        val candidate = LyricCandidate(
            format = format,
            hasWordByWord = payload.result.hasWordByWord,
            hasTranslation = lines.any { !it.translation.isNullOrBlank() },
            hasRoma = payload.roma != null || lines.any { !it.roma.isNullOrBlank() },
            durationMatch = DurationMatch.of(lines.lastOrNull()?.end ?: 0, durationMs.toInt()),
            sourcePriority = LyricSourceHub.sourcePriority(source),
            origin = source,
        )
        return candidate.score.total
    }

    /** 这份「译文」确实是译文：与原文不同文种，且不是原文的重复。 */
    private fun translates(line: LyricLine): Boolean {
        val text = line.translation ?: return false
        val a = script(line.text)
        val b = script(text)
        return a != Script.NONE && b != Script.NONE && a != b
    }

    private enum class Script { HAN, KANA, HANGUL, LATIN, NONE }

    /** 按字符数取主文种；判不出来（纯符号/数字）为 NONE。 */
    private fun script(text: String): Script {
        var han = 0
        var kana = 0
        var hangul = 0
        var latin = 0
        for (ch in text) {
            when (ch.code) {
                in 0x4E00..0x9FFF -> han++
                in 0x3040..0x30FF -> kana++
                in 0xAC00..0xD7AF -> hangul++
                in 0x0041..0x005A, in 0x0061..0x007A -> latin++
            }
        }
        val best = maxOf(han, kana, hangul, latin)
        return when {
            best == 0 -> Script.NONE
            best == han -> Script.HAN
            best == kana -> Script.KANA
            best == hangul -> Script.HANGUL
            else -> Script.LATIN
        }
    }

    /** 有字可唱：至少一个字母或数字，间奏空行不算。 */
    private fun singable(line: LyricLine): Boolean = line.text.any { it.isLetterOrDigit() }
}
