package btm.m.auraplayer.lyrics

import android.util.Base64
import java.security.MessageDigest

/**
 * QQ 音乐 `musics.fcg` 的 zzc 签名。
 *
 * 算法来自 SPlayer 的 electron/main/apis/qqmusic/core/request.ts：
 * sha1(payload) → 按固定索引取位做前后缀 → 20 字节掩码异或后 base64（去 /+=）→ 拼成 zzc 前缀。
 * 纯算法，无密钥，可离线计算。
 */
internal object QqSign {

    private val PREFIX_INDEX = intArrayOf(23, 14, 6, 36, 16, 7, 19)
    private val SUFFIX_INDEX = intArrayOf(16, 1, 32, 12, 19, 27, 8, 5)
    private val MASK = intArrayOf(
        89, 39, 179, 150, 218, 82, 58, 252, 177, 52,
        186, 123, 120, 64, 242, 133, 143, 161, 121, 179,
    )

    /** 对实际发送的 JSON 字符串签名；重新序列化会改变结果 */
    fun zzc(payload: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(payload.toByteArray(Charsets.UTF_8))
        val hash = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            hash.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
        val hex = hash.toString()

        val prefix = buildString { PREFIX_INDEX.forEach { append(hex[it]) } }
        val suffix = buildString { SUFFIX_INDEX.forEach { append(hex[it]) } }

        val masked = ByteArray(MASK.size)
        for (i in MASK.indices) {
            val pair = hex.substring(i * 2, i * 2 + 2).toInt(16)
            masked[i] = (MASK[i] xor pair).toByte()
        }
        val middle = Base64.encodeToString(masked, Base64.NO_WRAP)
            .replace("/", "").replace("+", "").replace("=", "")

        return ("zzc" + prefix + middle + suffix).lowercase()
    }

    private val HEX = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
    )
}
