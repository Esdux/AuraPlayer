// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

/**
 * 歌词断行策略。默认值对齐 SPlayer-Next 的 poster.ts wrapText（按空白分词 + 超宽逐字回退），
 * 再补中文避头尾：行首不落收尾标点，行尾不落开引号/开括号。
 */
data class WrapPolicy(
    val kinsoku: Boolean = true,
    val forbidLineStart: String = DEFAULT_FORBID_START,
    val forbidLineEnd: String = DEFAULT_FORBID_END,
) {
    companion object {
        /** 不能出现在行首的字符 */
        const val DEFAULT_FORBID_START = "，。、！？；：,.!?;:）)］]｝}」』】》〉〕%‰℃…～ー"

        /** 不能出现在行尾的字符 */
        const val DEFAULT_FORBID_END = "（(［[｛{「『【《〈〔“‘"

        /** SPlayer 原始行为：只按空白分词与逐字回退，不做禁则修正 */
        val SPLAYER = WrapPolicy(kinsoku = false)

        /** 默认：SPlayer 断行 + 中文避头尾 */
        val SMART = WrapPolicy()
    }
}

/** 一行断行结果：[start, end) 为它在原文中的字符区间，text 已去掉行尾空白 */
data class WrappedLine(val text: String, val start: Int, val end: Int)

object LyricWrap {
    /**
     * 按宽度把一行歌词折成多行
     * @param text - 原文
     * @param maxWidth - 可用宽度（与 measure 同一坐标系）
     * @param measure - 文本宽度测量，调用方注入（渲染层传 TextPaint::measureText）
     * @param policy - 断行策略
     * @returns 每行可见文本；空文本返回空列表
     */
    fun wrap(
        text: String,
        maxWidth: Float,
        measure: (String) -> Float,
        policy: WrapPolicy = WrapPolicy.SMART,
    ): List<String> = wrapDetailed(text, maxWidth, measure, policy).map { it.text }

    /** 与 [wrap] 相同，但保留每行在原文中的字符区间，供逐字坐标映射使用 */
    fun wrapDetailed(
        text: String,
        maxWidth: Float,
        measure: (String) -> Float,
        policy: WrapPolicy = WrapPolicy.SMART,
    ): List<WrappedLine> {
        if (text.isEmpty() || maxWidth <= 0f) return emptyList()
        val units = atoms(text, maxWidth, measure)
        if (units.isEmpty()) return emptyList()
        val rows = greedy(units, text, maxWidth, measure)
        if (policy.kinsoku) kinsoku(rows, units, policy)
        return rows.mapNotNull { row ->
            var a = row[0]
            var b = row[1]
            while (a < b && units[a].space) a++
            while (b > a && units[b - 1].space) b--
            if (b <= a) null
            else WrappedLine(text.substring(units[a].start, units[b - 1].end), units[a].start, units[b - 1].end)
        }
    }

    private class Atom(val text: String, val start: Int, val end: Int, val space: Boolean)

    private fun isCjk(c: Char): Boolean {
        val code = c.code
        return code in 0x2E80..0x9FFF || code in 0xF900..0xFAFF || code in 0xFE30..0xFE4F ||
            code in 0xFF00..0xFFEF || code in 0x3000..0x303F || code in 0x3040..0x30FF
    }

    /** 断行单元：空白串、CJK/全角单字、连续拉丁串（英文单词不拆） */
    private fun atoms(text: String, maxWidth: Float, measure: (String) -> Float): List<Atom> {
        val base = ArrayList<Atom>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c.isWhitespace() -> {
                    val s = i
                    while (i < text.length && text[i].isWhitespace()) i++
                    base += Atom(text.substring(s, i), s, i, true)
                }
                isCjk(c) -> {
                    base += Atom(c.toString(), i, i + 1, false)
                    i++
                }
                else -> {
                    val s = i
                    while (i < text.length && !text[i].isWhitespace() && !isCjk(text[i])) i++
                    base += Atom(text.substring(s, i), s, i, false)
                }
            }
        }
        val out = ArrayList<Atom>(base.size)
        for (atom in base) {
            if (atom.space || measure(atom.text) <= maxWidth) {
                out += atom
                continue
            }
            // 单个词本身就超宽：按字符回退，代理对不拆
            var k = atom.start
            while (k < atom.end) {
                val step = if (Character.isHighSurrogate(text[k]) && k + 1 < atom.end) 2 else 1
                out += Atom(text.substring(k, k + step), k, k + step, false)
                k += step
            }
        }
        return out
    }

    /**
     * 贪心填行 + 宽度均衡：先按可用宽度把行填满，再在行数不变的前提下把折行宽度收窄到最小，
     * 让折出的各行长度尽量接近（避免末行只剩一两个字）。行首行尾空白丢弃；单行不拆。
     */
    private fun greedy(atoms: List<Atom>, text: String, maxWidth: Float, measure: (String) -> Float): ArrayList<IntArray> {
        val full = fill(atoms, text, maxWidth, measure)
        if (full.size <= 1) return full
        val widths = FloatArray(atoms.size) { measure(atoms[it].text) }
        val prefix = FloatArray(atoms.size + 1)
        for (k in atoms.indices) prefix[k + 1] = prefix[k] + widths[k]
        var lo = 0f
        var hi = maxWidth
        repeat(10) {
            val mid = (lo + hi) / 2f
            if (countRows(atoms, prefix, mid) <= full.size) hi = mid else lo = mid
        }
        val balanced = fill(atoms, text, hi, measure)
        return if (balanced.size <= full.size) balanced else full
    }

    /** 贪心填行：尽量多放单元，超宽即断；行首行尾空白丢弃 */
    private fun fill(atoms: List<Atom>, text: String, maxWidth: Float, measure: (String) -> Float): ArrayList<IntArray> {
        val rows = ArrayList<IntArray>()
        var i = 0
        while (i < atoms.size) {
            while (i < atoms.size && atoms[i].space) i++
            if (i >= atoms.size) break
            val s = i
            var best = -1
            var j = i
            while (j < atoms.size) {
                val cand = text.substring(atoms[s].start, atoms[j].end).trimEnd()
                if (cand.isNotEmpty() && measure(cand) > maxWidth && j > s) break
                best = j + 1
                j++
            }
            var end = maxOf(best, s + 1)
            while (end > s + 1 && atoms[end - 1].space) end--
            rows += intArrayOf(s, end)
            i = end
        }
        return rows
    }

    /** 用前缀和粗算在给定宽度下要折几行（搜索均衡宽度时用，避免重复 measureText） */
    private fun countRows(atoms: List<Atom>, prefix: FloatArray, limit: Float): Int {
        var rows = 0
        var i = 0
        while (i < atoms.size) {
            while (i < atoms.size && atoms[i].space) i++
            if (i >= atoms.size) break
            val s = i
            var best = s + 1
            var j = s + 1
            while (j < atoms.size) {
                var e = j + 1
                while (e > s + 1 && atoms[e - 1].space) e--
                if (prefix[e] - prefix[s] > limit) break
                best = j + 1
                j++
            }
            rows++
            var end = best
            while (end > s + 1 && atoms[end - 1].space) end--
            i = end
        }
        return rows
    }

    /** 避头尾修正：行首收尾标点挪回上一行尾，行尾开括号挪到下一行首 */
    private fun kinsoku(rows: ArrayList<IntArray>, atoms: List<Atom>, policy: WrapPolicy) {
        var pass = 0
        var changed = true
        while (changed && pass++ <= rows.size * 2) {
            changed = false
            for (r in 1 until rows.size) {
                val head = atoms[rows[r][0]].text.firstOrNull() ?: continue
                if (policy.forbidLineStart.indexOf(head) < 0) continue
                // 悬挂：把标点连同行间空格留在上一行尾，只允许超宽一个字符
                rows[r - 1] = intArrayOf(rows[r - 1][0], rows[r][0] + 1)
                rows[r] = intArrayOf(rows[r][0] + 1, rows[r][1])
                changed = true
            }
            for (r in 0 until rows.size - 1) {
                var re = rows[r][1]
                while (re > rows[r][0] && atoms[re - 1].space) re--
                if (re <= rows[r][0]) continue
                val tail = atoms[re - 1].text.lastOrNull() ?: continue
                if (policy.forbidLineEnd.indexOf(tail) < 0) continue
                rows[r] = intArrayOf(rows[r][0], re - 1)
                rows[r + 1] = intArrayOf(re - 1, rows[r + 1][1])
                changed = true
            }
            rows.removeAll { it[1] <= it[0] }
        }
    }
}
