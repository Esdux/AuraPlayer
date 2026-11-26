package btm.m.auraplayer.download

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets.UTF_8

/**
 * 手写 ID3v2.4 / Flac VorbisComment 标签写入器。
 *
 * 与 [AudioFileTools.writeTags] 并存：后者只写 title/artist/album/track/year/cover，
 * 本类补齐 SPlayer 对齐字段（albumArtist、genre、discNumber、lyrics）并额外写音质标记。
 * 不引入 jaudiotagger，沿用现有「读源 → 写出新文件」的流式做法，音轨数据不重新编码。
 *
 * 写失败返回 false，由调用方决定回退或继续落盘（对齐 SPlayer 的 tagWarning 语义：
 * 标签问题不改下载任务的成功状态）。
 */
object EmbeddedTagWriter {

    /** 可写标签的编解码器，其余格式只落盘 */
    private val WRITABLE = setOf("mp3", "flac")

    /** 音质标记的自定义键名，避免占用标准字段 */
    const val QUALITY_KEY = "AURAPLAYER_QUALITY"
    const val QUALITY_LABEL_KEY = "AURAPLAYER_QUALITY_LABEL"

    /** 编解码器是否可写标签 */
    fun isWritable(codec: String): Boolean = codec.lowercase() in WRITABLE

    /**
     * 写入标签到目标文件
     *
     * @param input - 解码后的音频源文件
     * @param output - 目标文件，会被完整覆盖
     * @param codec - mp3 / flac
     * @param spec - 待写入字段
     * @returns 是否写入成功
     */
    fun write(input: File, output: File, codec: String, spec: SongTagSpec): Boolean = runCatching {
        if (!isWritable(codec) || spec.isEmpty()) return@runCatching false
        if (!input.isFile || input.length() <= 0L) return@runCatching false
        when (codec.lowercase()) {
            "flac" -> writeFlac(input, output, spec)
            else -> writeMp3(input, output, spec)
        }
        true
    }.getOrDefault(false)

    // --- ID3v2.4（mp3） ---

    private fun writeMp3(input: File, output: File, spec: SongTagSpec) {
        val frames = ByteArrayOutputStream()
        if (spec.title.isNotBlank()) frames.write(textFrame("TIT2", spec.title))
        if (spec.artist.isNotBlank()) frames.write(textFrame("TPE1", spec.artist))
        if (spec.albumArtist.isNotBlank()) frames.write(textFrame("TPE2", spec.albumArtist))
        if (spec.album.isNotBlank()) frames.write(textFrame("TALB", spec.album))
        if (spec.genre.isNotBlank()) frames.write(textFrame("TCON", spec.genre))
        if (spec.year > 0) frames.write(textFrame("TDRC", spec.year.toString()))
        if (spec.trackNumber > 0) frames.write(textFrame("TRCK", spec.trackNumber.toString()))
        if (spec.discNumber > 0) frames.write(textFrame("TPOS", spec.discNumber.toString()))
        if (spec.quality.isNotBlank()) frames.write(userTextFrame(QUALITY_KEY, spec.quality))
        if (spec.qualityLabel.isNotBlank()) frames.write(userTextFrame(QUALITY_LABEL_KEY, spec.qualityLabel))
        if (spec.lyrics.isNotBlank()) frames.write(lyricsFrame(spec.lyrics))
        if (spec.ncm163Key.isNotBlank()) frames.write(commentFrame(Ncm163Key.COMMENT, spec.ncm163Key))
        if (spec.cover.isNotEmpty()) frames.write(pictureFrame(spec.cover))

        RandomAccessFile(input, "r").use { source ->
            val header = ByteArray(10)
            if (source.length() >= 10) source.readFully(header)
            if (header[0] == 'I'.code.toByte() && header[1] == 'D'.code.toByte() && header[2] == '3'.code.toByte()) {
                val size = (6..9).fold(0) { acc, index -> (acc shl 7) or (header[index].toInt() and 127) }
                val footer = if (header[3].toInt() == 4 && (header[5].toInt() and 16) != 0) 10 else 0
                if (size + 10L + footer > source.length()) error("ID3_SIZE_INVALID")
                source.seek(size + 10L + footer)
            } else {
                source.seek(0)
            }
            output.outputStream().buffered().use { sink ->
                sink.write(ID3_HEADER)
                sink.write(syncSafe(frames.size()))
                frames.writeTo(sink)
                copy(source, sink)
            }
        }
    }

    private val ID3_HEADER = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0)

    private fun syncSafe(size: Int) = byteArrayOf(
        ((size shr 21) and 127).toByte(),
        ((size shr 14) and 127).toByte(),
        ((size shr 7) and 127).toByte(),
        (size and 127).toByte(),
    )

    /** 通用帧：ID(4) + 同步安全长度(4) + flags(2) + body */
    private fun frame(id: String, body: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(id.toByteArray(UTF_8))
        write(syncSafe(body.size))
        write(byteArrayOf(0, 0))
        write(body)
    }.toByteArray()

    /** 文本帧，ID3v2.4 用 UTF-8（编码字节 3） */
    private fun textFrame(id: String, value: String): ByteArray =
        frame(id, byteArrayOf(3) + value.toByteArray(UTF_8))

    /** 自定义文本帧 TXXX：编码 + 描述 + NUL + 值 */
    private fun userTextFrame(description: String, value: String): ByteArray =
        frame("TXXX", byteArrayOf(3) + description.toByteArray(UTF_8) + byteArrayOf(0) + value.toByteArray(UTF_8))

    /** 非同步歌词 USLT：编码 + 语言(3) + 内容描述 + NUL + 歌词 */
    private fun lyricsFrame(text: String): ByteArray =
        frame("USLT", byteArrayOf(3) + "und".toByteArray(UTF_8) + byteArrayOf(0) + text.toByteArray(UTF_8))

    /** 注释 COMM：编码 + 语言 + 描述 + NUL + 文本（网易云 163 key 用它承载） */
    private fun commentFrame(description: String, text: String): ByteArray =
        frame(
            "COMM",
            byteArrayOf(3) + "und".toByteArray(UTF_8) + byteArrayOf(0) +
                description.toByteArray(UTF_8) + byteArrayOf(0) + text.toByteArray(UTF_8),
        )

    /** 封面 APIC：编码 + MIME + NUL + 图片类型(3=front cover) + 描述 + NUL + 数据 */
    private fun pictureFrame(cover: ByteArray): ByteArray =
        frame("APIC", byteArrayOf(3) + coverMime(cover).toByteArray(UTF_8) + byteArrayOf(0, 3, 0) + cover)

    // --- Flac（VorbisComment + Picture） ---

    private fun writeFlac(input: File, output: File, spec: SongTagSpec) {
        RandomAccessFile(input, "r").use { source ->
            if (source.readInt() != 0x664c6143) error("FLAC_MAGIC_INVALID")
            val blocks = ArrayList<Pair<Int, ByteArray>>(8)
            var last: Boolean
            do {
                val head = source.readUnsignedByte()
                last = (head and 0x80) != 0
                val type = head and 0x7f
                val size = (source.readUnsignedByte() shl 16) or
                    (source.readUnsignedByte() shl 8) or source.readUnsignedByte()
                if (size.toLong() > source.length() - source.filePointer) error("FLAC_BLOCK_INVALID")
                val body = ByteArray(size).also(source::readFully)
                // 丢弃旧的 VORBIS_COMMENT / PICTURE，重建；STREAMINFO 必须留在首位
                if (type != 1 && type != 4 && (type != 6 || spec.cover.isEmpty())) blocks += type to body
            } while (!last)
            if (blocks.firstOrNull()?.first != 0) error("FLAC_STREAMINFO_MISSING")

            blocks += 4 to vorbisComment(spec)
            if (spec.cover.isNotEmpty()) blocks += 6 to pictureBlock(spec.cover)

            output.outputStream().buffered().use { sink ->
                sink.write("fLaC".toByteArray(UTF_8))
                blocks.forEachIndexed { index, (type, body) ->
                    if (body.size > 0xffffff) error("FLAC_BLOCK_TOO_LARGE")
                    sink.write(type or if (index == blocks.lastIndex) 0x80 else 0)
                    sink.write(byteArrayOf((body.size shr 16).toByte(), (body.size shr 8).toByte(), body.size.toByte()))
                    sink.write(body)
                }
                copy(source, sink)
            }
        }
    }

    private fun vorbisComment(spec: SongTagSpec): ByteArray {
        val buffer = ByteArrayOutputStream()
        fun le(value: Int) {
            buffer.write(byteArrayOf(value.toByte(), (value shr 8).toByte(), (value shr 16).toByte(), (value shr 24).toByte()))
        }
        fun text(value: String) {
            val bytes = value.toByteArray(UTF_8)
            le(bytes.size)
            buffer.write(bytes)
        }
        text("Aura Player")
        val entries = ArrayList<String>(12)
        fun field(name: String, value: String) { if (value.isNotBlank()) entries += name + "=" + value }
        field("TITLE", spec.title)
        field("ARTIST", spec.artist)
        field("ALBUM", spec.album)
        field("ALBUMARTIST", spec.albumArtist)
        field("GENRE", spec.genre)
        if (spec.year > 0) field("DATE", spec.year.toString())
        if (spec.trackNumber > 0) field("TRACKNUMBER", spec.trackNumber.toString())
        if (spec.discNumber > 0) field("DISCNUMBER", spec.discNumber.toString())
        field("LYRICS", spec.lyrics)
        // 网易云 163 key 在 flac 里用同名 Vorbis 字段承载
        field(Ncm163Key.COMMENT, spec.ncm163Key)
        field(QUALITY_KEY, spec.quality)
        field(QUALITY_LABEL_KEY, spec.qualityLabel)
        field("LYRICS", spec.lyrics.replace("\n", "\\n").replace("\r", ""))
        le(entries.size)
        entries.forEach(::text)
        return buffer.toByteArray()
    }

    private fun pictureBlock(cover: ByteArray): ByteArray = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use { out ->
            out.writeInt(3) // front cover
            val mime = coverMime(cover).toByteArray(UTF_8)
            out.writeInt(mime.size); out.write(mime)
            out.writeInt(0) // 描述长度
            out.writeInt(0); out.writeInt(0) // 宽、高未知
            out.writeInt(0); out.writeInt(0) // 色深、索引色数未知
            out.writeInt(cover.size); out.write(cover)
        }
    }.toByteArray()

    // --- 公共 ---

    private fun coverMime(bytes: ByteArray): String = when {
        bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> "image/png"
        bytes.size >= 12 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() -> "image/webp"
        else -> "image/jpeg"
    }

    private fun copy(source: RandomAccessFile, sink: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = source.read(buffer)
            if (count < 0) break
            sink.write(buffer, 0, count)
        }
    }
}
