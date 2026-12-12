package btm.m.auraplayer.lyrics

import android.content.Context
import io.github.proify.lyricon.lyric.model.RichLyricLine
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.provider.LyriconFactory
import io.github.proify.lyricon.provider.LyriconProvider
import java.util.concurrent.atomic.AtomicLong

/**
 * 词幕（Lyricon）状态栏歌词桥。
 *
 * 放在 lyrics 包内是因为 [LyricLine] 的时间/文本字段是包内可见，外部包拿不到。
 * 所有方法在未安装词幕、未连接或异常时都静默失败，不影响本地播放。
 */
object LyriconBridge {

    private var provider: LyriconProvider? = null
    private var lastSongKey: String? = null
    private var lastLyricsSignature: String = ""
    private var lastPlaying: Boolean? = null
    private val lastPositionAt = AtomicLong(0L)

    /** 播放器启动时调用一次；重复调用无副作用。 */
    fun install(context: Context) {
        if (provider != null) return
        provider = runCatching {
            LyriconFactory.createProvider(
                context = context.applicationContext,
                providerPackageName = context.packageName,
            )
        }.getOrNull()?.also { created ->
            runCatching {
                created.autoSync = true
                created.register()
            }
        }
    }

    /** 清空当前歌曲（停止播放/切换来源时） */
    fun clear() {
        lastSongKey = null
        lastLyricsSignature = ""
        lastPlaying = null
        runCatching { provider?.player?.setSong(null) }
    }

    /** 同步当前歌曲与歌词；同一 key 只推送一次 */
    fun song(key: String, name: String, artist: String, duration: Long, lines: List<LyricLine>) {
        val player = provider?.player ?: return
        // 只按歌曲 key 去重会把"先到行级、后到逐字"挡回去：同一首歌的逐字版本永远推不出去，
        // 词幕就停在逐行。内容指纹（行数 / 逐字行数 / 首末行文本）变化时允许重推。
        val signature = lines.size.toString() + "/" + lines.count { it.hasWords() } + "/" +
            (lines.firstOrNull()?.text ?: "") + "/" + (lines.lastOrNull()?.text ?: "")
        if (key == lastSongKey && signature == lastLyricsSignature) return
        lastSongKey = key
        lastLyricsSignature = signature
        runCatching {
            player.setSong(
                Song(
                    id = key,
                    name = name,
                    artist = artist,
                    duration = duration.coerceAtLeast(0L),
                    lyrics = lines.map { line ->
                        RichLyricLine(
                            begin = line.start.toLong(),
                            end = line.end.toLong(),
                            text = line.text,
                            translation = line.translation,
                            roma = line.roma,
                            // 逐字轴：sylStart/sylEnd 是每个词的毫秒区间，
                            // charEnd 是累计字符位置（渲染层按它切行文本）
                            words = line.words(),
                        )
                    },
                ),
            )
        }
    }

    /** 连续进度同步，>=40ms 才写一次，避免跨进程抖动 */
    fun position(ms: Long) {
        val player = provider?.player ?: return
        val now = System.currentTimeMillis()
        if (now - lastPositionAt.get() < 40L) return
        lastPositionAt.set(now)
        runCatching { player.setPosition(ms.coerceAtLeast(0L)) }
    }

    /** 用户拖动进度后必须用 seekTo，setPosition 只做连续同步 */
    fun seek(ms: Long) = runCatching { provider?.player?.seekTo(ms.coerceAtLeast(0L)) }.isSuccess

    fun playing(isPlaying: Boolean) {
        if (lastPlaying == isPlaying) return
        lastPlaying = isPlaying
        runCatching { provider?.player?.setPlaybackState(isPlaying) }
    }

    /** 把三组平行数组还原成词幕需要的逐字文本轴；任一缺失就退回行级 */
    private fun LyricLine.words(): List<io.github.proify.lyricon.lyric.model.LyricWord>? {
        val starts = sylStart ?: return null
        val ends = sylEnd ?: return null
        val chars = charEnd ?: return null
        if (starts.isEmpty() || starts.size != ends.size || starts.size != chars.size) return null
        val out = ArrayList<io.github.proify.lyricon.lyric.model.LyricWord>(starts.size)
        for (k in starts.indices) {
            val from = if (k == 0) 0 else chars[k - 1]
            val to = chars[k]
            if (to <= from || to > text.length) return null
            out.add(
                io.github.proify.lyricon.lyric.model.LyricWord(
                    begin = starts[k].toLong(),
                    end = ends[k].toLong(),
                    text = text.substring(from, to),
                ),
            )
        }
        // 逐字拼起来必须与行文本一致，否则词幕的高亮会错位
        return out.takeIf { it.joinToString("") { w -> w.text ?: "" } == text }
    }

    fun displays(translation: Boolean, roma: Boolean) {
        runCatching {
            provider?.player?.setDisplayTranslation(translation)
            provider?.player?.setDisplayRoma(roma)
        }
    }
}
