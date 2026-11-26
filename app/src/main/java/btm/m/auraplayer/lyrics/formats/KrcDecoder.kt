package btm.m.auraplayer.lyrics.formats

import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * 酷狗 KRC 的解密与解压：把磁盘/接口给的那串密文变成 KrcParser 认识的明文。
 *
 * 形态：4 字节 "krc1" 头（不参与加密），其后是 zlib 流，流里每个字节先与固定密钥表异或：
 *
 *     plain = inflate( enc[i + 4] xor key[i % 256] )
 *
 * 密钥表来源：酷狗客户端里的固定表，所有客户端同一份，不由请求协商。它以 16 字节为一个
 * 单元、按 256 字节总线铺开使用；仓库抓取层 WebLyrics.KRC_KEY 用的就是这 16 字节单元，
 * 且 2026-09-22 实测「七里香」解出 6169 字符、38 行逐字时间，说明单元值本身正确。
 * 单元重复 16 次即 256 字节总线，key[i % 256] 与 key[i % 16] 逐字节相同。
 *
 * 明文由 KrcParser 消费；本文件不做 IO、不联网，只处理内存里的字节。
 */
object KrcDecoder {

    /** "krc1" —— 密钥流不覆盖的 4 字节头。 */
    private const val HEADER = 4

    private val MAGIC = byteArrayOf(107, 114, 99, 49)

    /** 密钥单元：其中两字节不是可打印字符，按数值写，免得源代码编码影响密钥。 */
    private val KEY_UNIT = byteArrayOf(64, 71, 97, 119, 94, 50, 116, 71, 81, 54, 49, 45, -50, -46, 110, 105)

    /** 酷狗客户端使用的 256 字节密钥总线：KEY_UNIT 重复 16 次。 */
    private val KEY = ByteArray(256) { i -> KEY_UNIT[i % KEY_UNIT.size] }

    /** 文件头是不是 "krc1"；明文 KRC 以 '[' 开头，不会被误判。 */
    fun looksEncrypted(bytes: ByteArray): Boolean {
        if (bytes.size <= HEADER) return false
        for (i in 0 until HEADER) if (bytes[i] != MAGIC[i]) return false
        return true
    }

    /**
     * 去头 → XOR → zlib inflate → UTF-8。任一步不成立都返回 null，不抛：
     * 不是 krc1、只有头没有正文、zlib 校验失败或被截断、解出来不像文本。
     */
    fun decode(bytes: ByteArray): String? {
        if (!looksEncrypted(bytes)) return null
        return try {
            val body = ByteArray(bytes.size - HEADER)
            for (i in body.indices) {
                body[i] = (bytes[i + HEADER].toInt() xor KEY[i % KEY.size].toInt()).toByte()
            }
            val plain = inflate(body) ?: return null
            if (!looksLikeText(plain)) return null
            plain
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 自检：用构造明文反着走一遍编码（deflate → XOR → 加头），再让 [decode] 还原，
     * 同时核对几个失败分支。不依赖真实样本、不联网，供单测直接断言。
     */
    fun selftest(): Boolean {
        if (KEY.size != 256 || KEY_UNIT.size != 16) return false
        val plain = "[id:\$00000000]\n[ti:测试]\n" +
            "[0,1500]<0,500,0>雨后<500,500,0>天晴\n[1500,500]<0,500,0>晴"
        val deflated = deflate(plain.toByteArray(Charsets.UTF_8)) ?: return false
        val file = ByteArray(HEADER + deflated.size)
        MAGIC.copyInto(file)
        for (i in deflated.indices) {
            file[HEADER + i] = (deflated[i].toInt() xor KEY[i % KEY.size].toInt()).toByte()
        }
        // 头部损坏的密文必须解不出，否则「像文本」的兜底形同虚设。
        val broken = file.copyOf()
        broken[HEADER] = (broken[HEADER].toInt() xor 0x01).toByte()
        return decode(file) == plain &&
            looksEncrypted(file) &&
            !looksEncrypted(plain.toByteArray(Charsets.UTF_8)) &&
            decode(file.copyOf(HEADER)) == null &&
            decode(broken) == null &&
            decode(ByteArray(32) { 0x41 }) == null
    }

    /** UTF-8 解出来不该有替换符，且 KRC 明文一定带 [tag] 或 [start,dur] 行标签。 */
    private fun looksLikeText(text: String): Boolean =
        text.isNotEmpty() && !text.contains('\uFFFD') && text.contains('[') && text.contains(']')

    private fun inflate(data: ByteArray): String? {
        val inflater = Inflater()
        try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream(data.size * 3 + 64)
            val buffer = ByteArray(8192)
            while (!inflater.finished()) {
                val n = try {
                    inflater.inflate(buffer)
                } catch (_: DataFormatException) {
                    return null
                }
                if (n <= 0) return null
                out.write(buffer, 0, n)
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        } finally {
            inflater.end()
        }
    }

    private fun deflate(data: ByteArray): ByteArray? {
        val deflater = Deflater()
        try {
            deflater.setInput(data)
            deflater.finish()
            val out = ByteArrayOutputStream(data.size + 64)
            val buffer = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(buffer)
                if (n <= 0) return null
                out.write(buffer, 0, n)
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }
}
