package btm.m.auraplayer.download

import org.json.JSONObject

/**
 * 下载完成后要写入音频文件的内嵌标签字段集合。
 *
 * 字段与 SPlayer 的 `Downloads.applyTags`（embedMeta / embedCover / embedLyric）对齐：
 * title、artist（多歌手 `/` 连接）、album、albumArtist、year、trackNumber、discNumber、lyrics、cover。
 * 另加两个 AuraPlayer 扩展字段 quality / qualityLabel —— 内嵌音质标记在 SPlayer 侧不存在
 * （它把 qualityLevel 只放在任务记录与文件名里），这里作为可追溯标识写入
 * ID3 `TXXX:AURAPLAYER_QUALITY` 与 Flac `AURAPLAYER_QUALITY` 注释项，不污染标准字段。
 *
 * 缺字段（`Song` 模型没有、本类留空并如实跳过）：genre、discNumber。
 */
class SongTagSpec(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val albumArtist: String = "",
    val genre: String = "",
    val year: Int = 0,
    val trackNumber: Int = 0,
    val discNumber: Int = 0,
    /** 内嵌音质等级，取值同 [btm.m.auraplayer.playback.StreamQuality.level]，如 lossless */
    val quality: String = "",
    /** 音质人读名，如 "FLAC / Lossless"，用于播放器与文件管理器展示 */
    val qualityLabel: String = "",
    /** 内嵌歌词，空串表示不写 */
    val lyrics: String = "",
    /** 网易云 163 key 注释值（Base64 密文），空则不写 */
    val ncm163Key: String = "",
    /** 封面原始字节，空数组表示不写 */
    val cover: ByteArray = byteArrayOf(),
) {

    /** 是否有任何可写字段，全空时跳过整个写标签步骤 */
    fun isEmpty(): Boolean = listOf(title, artist, album, albumArtist, genre, quality, qualityLabel, lyrics)
        .all(String::isBlank) && year <= 0 && trackNumber <= 0 && discNumber <= 0 && cover.isEmpty()

    companion object {

        /**
         * 从下载记录与解码结果构建标签字段
         *
         * @param info - `MusicDownloads.downloadRecord` 落盘的下载记录
         * @param decoded - [AudioFileTools.decode] 的结果，优先采信容器内已带的标题/歌手/专辑
         * @param cover - 已取到的封面字节，NCM 内嵌封面优先，其次远程 artwork
         * @param qualityLabel - 音质人读名，来自 [qualityLabelOf]
         * @param lyrics - 可选内嵌歌词
         * @returns 待写入的字段集合
         */
        fun from(
            info: JSONObject,
            decoded: DecodedAudio,
            cover: ByteArray,
            qualityLabel: String = "",
            lyrics: String = "",
        ): SongTagSpec {
            val tags = decoded.tags
            val artists = decodeArtistNames(info.optString("artists"))
            return SongTagSpec(
                title = tags.title.ifBlank { info.optString("title") },
                artist = artists.ifBlank { tags.artist.ifBlank { info.optString("artist") } },
                album = tags.album.ifBlank { info.optString("album") },
                albumArtist = info.optString("albumArtist"),
                genre = info.optString("genre"),
                year = tags.year.takeIf { it > 0 } ?: info.optInt("year", 0),
                trackNumber = tags.track.takeIf { it > 0 } ?: info.optInt("track", 0),
                discNumber = info.optInt("disc", 0),
                quality = info.optString("quality"),
                qualityLabel = qualityLabel,
                lyrics = lyrics,
                // 163 key 注释：网易云 id + 标题/歌手/专辑，AES 后写进 COMM / Vorbis
                ncm163Key = Ncm163Key.encode(
                    info.optLong("id"),
                    tags.title.ifBlank { info.optString("title") },
                    artists.ifBlank { info.optString("artist") },
                    tags.album.ifBlank { info.optString("album") },
                ),
                cover = cover,
            )
        }

        /**
         * 音质等级 → 人读名
         * @param level - `StreamQuality.level`
         * @param codec - 实际编解码器，mp3 / flac
         * @returns 形如 "FLAC / Lossless"
         */
        fun qualityLabelOf(level: String, codec: String): String {
            val name = when (level.lowercase()) {
                "standard" -> "Standard"
                "higher" -> "Higher"
                "exhigh" -> "Exhigh"
                "lossless" -> "Lossless"
                "hires" -> "Hi-Res"
                "jyeffect" -> "Spatial"
                "sky" -> "Surround"
                "dolby" -> "Dolby Atmos"
                "vivid" -> "Vivid"
                "jymaster" -> "Master"
                else -> level
            }
            val format = if (codec.equals("flac", ignoreCase = true)) "FLAC" else "MP3"
            return if (name.isBlank()) format else format + " / " + name
        }

        /**
         * 从 `encodeSongArtists` 的编码串取歌手名列表，按 SPlayer 的 `/` 规则连接
         * @param encoded - 下载记录里的 artists 字段
         * @returns 连接后的歌手串，解析失败时为空串
         */
        private fun decodeArtistNames(encoded: String): String {
            if (encoded.isBlank()) return ""
            val names = btm.m.auraplayer.data.decodeSongArtists(encoded).map { it.name.trim() }
                .filter(String::isNotEmpty)
            return names.joinToString("/")
        }
    }
}
