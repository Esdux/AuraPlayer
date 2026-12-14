package btm.m.auraplayer.tags

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale

/**
 * 内嵌标签里的文本字段，只取曲库展示要用的几项。
 */
data class EmbeddedTextTags(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val albumArtist: String = "",
    val composer: String = "",
    val year: Int = 0,
    val track: Int = 0,
) {
    val isEmpty: Boolean get() = title.isBlank() && artist.isBlank() && album.isBlank()
}

/**
 * MediaStore 解析不出内嵌标签时会把标题回落成文件名、歌手回落成 `<unknown>`、专辑回落成所在文件夹名。
 * AOSP Stagefright 对 ID3v2 标签有 3 MiB 上限（`kMaxID3Size`），内嵌封面较大的文件整段标签会被跳过，
 * 这时 MediaStore 的列里就只剩回落值。这里直接解析标签头：逐帧读帧头，只把文本帧读进内存，
 * 图片帧按长度跳过，不把封面读进内存。
 */
internal object EmbeddedTagReader {
    private const val MAX_TAG_BYTES = 64 * 1024 * 1024
    private const val MAX_TEXT_BYTES = 64 * 1024

    /**
     * MediaStore 给的是否是坏值。
     *
     * 两种形态：
     * 1. 整段标签被跳过 —— 歌手空或 `<unknown>`，标题回落成文件名主干；
     * 2. 标签超限时 MediaProvider 走降级解析 —— 非 ASCII 字符被逐个替换成 `?`，
     *    歌手既不是空也不是 `<unknown>`，标题也不等于文件名，只有问号能认出它是坏值。
     *
     * 命中后读文件内嵌标签补齐；读不到时保留 MediaStore 原值，不会变坏。
     */
    fun looksLikeMediaStoreFallback(title: String, artist: String, displayName: String): Boolean {
        if (title.contains('?') || artist.contains('?')) return true
        if (artist.isNotBlank() && !artist.equals("<unknown>", ignoreCase = true)) return false
        if (title.isBlank()) return true
        val stem = displayName.substringBeforeLast('.', displayName)
        return title.equals(stem, ignoreCase = true) || title.equals(displayName, ignoreCase = true)
    }

    fun read(context: Context, uri: Uri): EmbeddedTextTags? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { parse(it) }
    }.getOrNull()

    private fun parse(stream: InputStream): EmbeddedTextTags? {
        val magic = ByteArray(4)
        if (!readFully(stream, magic, 4)) return null
        val isId3 = magic[0] == 'I'.code.toByte() && magic[1] == 'D'.code.toByte() && magic[2] == '3'.code.toByte()
        val isFlac = magic[0] == 'f'.code.toByte() && magic[1] == 'L'.code.toByte() &&
            magic[2] == 'a'.code.toByte() && magic[3] == 'C'.code.toByte()
        return when {
            isId3 -> parseId3v2(stream, magic[3].toInt() and 0xFF)
            isFlac -> parseFlac(stream)
            else -> null
        }
    }

    private fun parseId3v2(stream: InputStream, version: Int): EmbeddedTextTags? {
        if (version !in 2..4) return null
        val header = ByteArray(6)
        if (!readFully(stream, header, 6)) return null
        val flags = header[1].toInt() and 0xFF
        val declared = syncsafe(header, 2)
        if (declared <= 0 || declared > MAX_TAG_BYTES) return null
        if (flags and 0x80 != 0) {
            // 整段标签做了反同步，帧边界要还原后才能定位，只能整块读进内存（极少见）
            val body = readExactly(stream, declared) ?: return null
            return parseId3Body(deunsync(body), version, flags and 0x40 != 0)
        }
        var remaining = declared.toLong()
        if (flags and 0x40 != 0) {
            val ext = ByteArray(4)
            if (!readFully(stream, ext, 4)) return null
            remaining -= 4
            val skip = if (version == 4) syncsafe(ext, 0) else beInt(ext, 0)
            if (skip < 0 || skip > remaining) return null
            if (!skipFully(stream, skip.toLong())) return null
            remaining -= skip
        }
        val idLen = if (version == 2) 3 else 4
        val sizeLen = if (version == 2) 3 else 4
        val flagLen = if (version == 2) 0 else 2
        val frameHeader = idLen + sizeLen + flagLen
        val frames = HashMap<String, String>()
        val head = ByteArray(frameHeader)
        while (remaining >= frameHeader) {
            if (!readFully(stream, head, frameHeader)) break
            remaining -= frameHeader
            if (head[0] == 0.toByte()) break
            val id = String(head, 0, idLen, Charsets.ISO_8859_1)
            val size = frameSize(head, version, idLen)
            if (size < 0 || size > remaining) break
            var dataSize = size
            if (flagLen == 2 && version == 4) {
                val frameFlags = ((head[idLen + sizeLen].toInt() and 0xFF) shl 8) or
                    (head[idLen + sizeLen + 1].toInt() and 0xFF)
                if (frameFlags and 0x0001 != 0) {
                    if (dataSize < 4 || !skipFully(stream, 4L)) break
                    remaining -= 4
                    dataSize -= 4
                }
            }
            val isText = id.startsWith("T") && id != "TXXX"
            if (isText && dataSize in 2..MAX_TEXT_BYTES) {
                val raw = readExactly(stream, dataSize) ?: break
                remaining -= dataSize
                decodeText(raw)?.takeIf { it.isNotBlank() }?.let { if (!frames.containsKey(id)) frames[id] = it }
            } else {
                if (!skipFully(stream, dataSize.toLong())) break
                remaining -= dataSize
            }
        }
        return buildId3Tags(frames)
    }

    private fun parseId3Body(body: ByteArray, version: Int, hasExtendedHeader: Boolean): EmbeddedTextTags? {
        var pos = 0
        if (hasExtendedHeader) {
            if (body.size < 4) return null
            val skip = if (version == 4) syncsafe(body, 0) else beInt(body, 0) + 4
            if (skip < 0 || skip > body.size) return null
            pos = skip
        }
        val idLen = if (version == 2) 3 else 4
        val sizeLen = if (version == 2) 3 else 4
        val flagLen = if (version == 2) 0 else 2
        val frameHeader = idLen + sizeLen + flagLen
        val frames = HashMap<String, String>()
        while (pos + frameHeader <= body.size) {
            if (body[pos] == 0.toByte()) break
            val id = String(body, pos, idLen, Charsets.ISO_8859_1)
            val size = when (version) {
                2 -> ((body[pos + 3].toInt() and 0xFF) shl 16) or
                    ((body[pos + 4].toInt() and 0xFF) shl 8) or
                    (body[pos + 5].toInt() and 0xFF)
                4 -> syncsafe(body, pos + 4)
                else -> beInt(body, pos + 4)
            }
            if (size < 0 || pos + frameHeader + size > body.size) break
            var dataStart = pos + frameHeader
            var dataSize = size
            if (flagLen == 2 && version == 4) {
                val frameFlags = ((body[pos + idLen + sizeLen].toInt() and 0xFF) shl 8) or
                    (body[pos + idLen + sizeLen + 1].toInt() and 0xFF)
                if (frameFlags and 0x0001 != 0 && dataSize >= 4) {
                    dataStart += 4
                    dataSize -= 4
                }
            }
            if (id.startsWith("T") && id != "TXXX" && dataSize in 2..MAX_TEXT_BYTES) {
                decodeText(body.copyOfRange(dataStart, dataStart + dataSize))
                    ?.takeIf { it.isNotBlank() }
                    ?.let { if (!frames.containsKey(id)) frames[id] = it }
            }
            pos += frameHeader + size
        }
        return buildId3Tags(frames)
    }

    private fun frameSize(head: ByteArray, version: Int, idLen: Int): Int = when (version) {
        2 -> ((head[idLen].toInt() and 0xFF) shl 16) or
            ((head[idLen + 1].toInt() and 0xFF) shl 8) or
            (head[idLen + 2].toInt() and 0xFF)
        4 -> syncsafe(head, idLen)
        else -> beInt(head, idLen)
    }

    private fun buildId3Tags(frames: Map<String, String>): EmbeddedTextTags? {
        fun first(vararg ids: String): String = ids.firstNotNullOfOrNull { frames[it] }.orEmpty()
        val tags = EmbeddedTextTags(
            title = first("TIT2", "TT2"),
            artist = first("TPE1", "TP1"),
            album = first("TALB", "TAL"),
            albumArtist = first("TPE2", "TP2"),
            composer = first("TCOM", "TCM"),
            year = first("TDRC", "TYER", "TYE").take(4).toIntOrNull() ?: 0,
            track = first("TRCK", "TRK").substringBefore('/').trim().toIntOrNull() ?: 0,
        )
        return tags.takeUnless { it.isEmpty }
    }

    /** raw 含首字节的编码标记。 */
    private fun decodeText(raw: ByteArray): String? {
        if (raw.size <= 1) return null
        val encoding = raw[0].toInt() and 0xFF
        val payload = raw.copyOfRange(1, raw.size)
        val text = when (encoding) {
            0 -> String(payload, Charsets.ISO_8859_1)
            1 -> decodeUtf16WithBom(payload)
            2 -> String(payload, Charsets.UTF_16BE)
            3 -> String(payload, Charsets.UTF_8)
            else -> return null
        }
        return text.split('\u0000').firstOrNull { it.isNotBlank() }?.trim() ?: text.trim()
    }

    private fun decodeUtf16WithBom(raw: ByteArray): String {
        if (raw.size >= 2) {
            val b0 = raw[0].toInt() and 0xFF
            val b1 = raw[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return String(raw, 2, raw.size - 2, Charsets.UTF_16LE)
            if (b0 == 0xFE && b1 == 0xFF) return String(raw, 2, raw.size - 2, Charsets.UTF_16BE)
        }
        return runCatching { String(raw, Charsets.UTF_16) }.getOrElse { String(raw, Charsets.UTF_16LE) }
    }

    private fun parseFlac(stream: InputStream): EmbeddedTextTags? {
        val block = ByteArray(4)
        while (true) {
            if (!readFully(stream, block, 4)) return null
            val last = block[0].toInt() and 0x80 != 0
            val type = block[0].toInt() and 0x7F
            val size = ((block[1].toInt() and 0xFF) shl 16) or
                ((block[2].toInt() and 0xFF) shl 8) or
                (block[3].toInt() and 0xFF)
            if (size < 0 || size > MAX_TAG_BYTES) return null
            if (type == 4) {
                val payload = readExactly(stream, size) ?: return null
                return parseVorbisComment(payload)
            }
            if (last) return null
            if (!skipFully(stream, size.toLong())) return null
        }
    }

    private fun parseVorbisComment(data: ByteArray): EmbeddedTextTags? {
        var pos = 0
        fun nextInt(): Int {
            if (pos + 4 > data.size) return -1
            val value = leInt(data, pos)
            pos += 4
            return value
        }
        val vendorLength = nextInt()
        if (vendorLength < 0 || pos + vendorLength > data.size) return null
        pos += vendorLength
        val count = nextInt()
        if (count < 0) return null
        val entries = HashMap<String, String>()
        for (index in 0 until count) {
            val length = nextInt()
            if (length < 0 || pos + length > data.size) break
            val entry = String(data, pos, length, Charsets.UTF_8)
            pos += length
            val separator = entry.indexOf('=')
            if (separator <= 0) continue
            val name = entry.substring(0, separator).uppercase(Locale.ROOT)
            val value = entry.substring(separator + 1).trim()
            if (value.isNotBlank() && !entries.containsKey(name)) entries[name] = value
        }
        fun first(vararg names: String): String = names.firstNotNullOfOrNull { entries[it] }.orEmpty()
        val tags = EmbeddedTextTags(
            title = first("TITLE"),
            artist = first("ARTIST"),
            album = first("ALBUM"),
            albumArtist = first("ALBUMARTIST", "ALBUM ARTIST"),
            composer = first("COMPOSER"),
            year = first("DATE", "YEAR").take(4).toIntOrNull() ?: 0,
            track = first("TRACKNUMBER").substringBefore('/').trim().toIntOrNull() ?: 0,
        )
        return tags.takeUnless { it.isEmpty }
    }

    private fun readFully(stream: InputStream, buffer: ByteArray, length: Int): Boolean {
        var read = 0
        while (read < length) {
            val n = stream.read(buffer, read, length - read)
            if (n < 0) return false
            read += n
        }
        return true
    }

    private fun readExactly(stream: InputStream, length: Int): ByteArray? {
        if (length <= 0 || length > MAX_TAG_BYTES) return null
        val buffer = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = stream.read(buffer, read, length - read)
            if (n < 0) return null
            read += n
        }
        return buffer
    }

    private fun skipFully(stream: InputStream, length: Long): Boolean {
        var left = length
        val discard = ByteArray(8 * 1024)
        while (left > 0) {
            val want = minOf(left, discard.size.toLong()).toInt()
            val n = stream.read(discard, 0, want)
            if (n < 0) return false
            left -= n
        }
        return true
    }

    private fun syncsafe(data: ByteArray, offset: Int): Int {
        var value = 0
        for (i in 0 until 4) value = (value shl 7) or (data[offset + i].toInt() and 0x7F)
        return value
    }

    private fun beInt(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

    private fun leInt(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)

    private fun deunsync(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size)
        var index = 0
        while (index < data.size) {
            val byte = data[index]
            out.write(byte.toInt())
            val skipNext = (byte.toInt() and 0xFF) == 0xFF && index + 1 < data.size && data[index + 1] == 0.toByte()
            index += if (skipNext) 2 else 1
        }
        return out.toByteArray()
    }
}
