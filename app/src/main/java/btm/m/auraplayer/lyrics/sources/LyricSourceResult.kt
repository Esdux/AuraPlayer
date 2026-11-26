package btm.m.auraplayer.lyrics

import android.util.Log

/**
 * 四个平台歌词源的统一产物。
 *
 * @property source 平台名（qq / netease / kuwo / kugou），日志与打分都用它
 * @property format 文本实际格式（QRC / KRC / YRC / TTML / LRC），由 [of] 用统一解析器判定
 * @property text 原始歌词文本，未经时间轴换算
 * @property hasWordByWord 是否真的解析出逐字区间（不是「格式支持逐字」）
 * @property lineCount 解析出的行数；LRC 走 LyricParse 统计
 */
data class LyricSourceResult(
    val source: String,
    val format: String,
    val text: String,
    val hasWordByWord: Boolean,
    val lineCount: Int,
) {
    val chars: Int get() = text.length

    /** 固定格式的一行摘要，tag 统一是 LyricSource，便于 grep。 */
    val summary: String
        get() = "source=" + source + " format=" + format + " wordByWord=" + hasWordByWord +
            " lines=" + lineCount + " chars=" + text.length

    companion object {
        const val TAG = "LyricSource"

        /** 每个源拿到正文后打一行；失败另打 warn，不抛。 */
        fun logLine(result: LyricSourceResult) {
            Log.i(TAG, result.summary)
        }

        fun logMiss(source: String, reason: String) {
            Log.w(TAG, "source=" + source + " miss: " + reason)
        }

        /**
         * 用统一探针填 format / 逐字 / 行数：先按源声明的格式解析，解析不出行再退回 LRC 路径。
         * @param source 平台名
         * @param text 歌词正文
         * @param formatHint 源声明的格式；缺省时靠嗅探
         * @param translation 副轨译文（正文里不带时由源单独给）
         * @param roma 副轨音译
         * @returns 带正文与副轨的载荷；没有任何带时间的行时为 null
         */
        fun of(
            source: String,
            text: String?,
            formatHint: String? = null,
            translation: String? = null,
            roma: String? = null,
        ): LyricSourcePayload? {
            if (text.isNullOrBlank()) return null
            val declared = LyricFormat.fromName(formatHint)
            val doc = if (declared != null) LyricFormats.parse(text, declared)
            else LyricFormats.parseAuto(text)
            if (doc.lines.isNotEmpty()) {
                return LyricSourcePayload(
                    result = LyricSourceResult(
                        source = source,
                        format = doc.format.label,
                        text = text,
                        hasWordByWord = doc.hasWordByWord,
                        lineCount = doc.lines.size,
                    ),
                    translation = translation?.takeIf { it.isNotBlank() },
                    roma = roma?.takeIf { it.isNotBlank() },
                )
            }
            val parsed = LyricParse.parse(text)
            if (parsed.isEmpty()) return null
            return LyricSourcePayload(
                result = LyricSourceResult(
                    source = source,
                    format = doc.format.label,
                    text = text,
                    hasWordByWord = parsed.any { it.hasWords() },
                    lineCount = parsed.size,
                ),
                translation = translation?.takeIf { it.isNotBlank() },
                roma = roma?.takeIf { it.isNotBlank() },
            )
        }
    }
}

/**
 * 源的一次回答：统一结果 + 正文外的副轨。
 *
 * 译文/音译不进 [LyricSourceResult] 的字段（它只描述正文），但调用方要按
 * LyricParse.parse(body, translation, roma) 保留副轨，所以挂在这里。
 */
data class LyricSourcePayload(
    val result: LyricSourceResult,
    val translation: String? = null,
    val roma: String? = null,
)
