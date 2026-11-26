package btm.m.auraplayer.download

import android.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 网易云 163 key 注释的生成（写入下载文件的内嵌标签）。
 *
 * 与 local/MusicIdIndex 的解密互为逆：Base64 + AES-128-ECB/PKCS5。
 * 注释描述固定为 `163 key(Don't modify):`，值只放 Base64。
 */
internal object Ncm163Key {

    const val COMMENT = "163 key(Don't modify):"
    private val AES_KEY = "#14ljk_!\\]&0U<('".toByteArray(Charsets.UTF_8)

    /** 生成 Base64 密文；musicId <= 0 时返回空串（不写注释） */
    fun encode(musicId: Long, title: String, artist: String, album: String): String {
        if (musicId <= 0L) return ""
        val json = buildString {
            append("{\"musicId\":").append(musicId)
            append(",\"musicName\":\"").append(escape(title))
            append("\",\"artist\":[[\"").append(escape(artist)).append("\",0]]")
            append(",\"album\":\"").append(escape(album))
            append("\",\"albumPic\":\"\",\"bitrateLevel\":0,\"bitrate\":320000,")
            append("\"duration\":0,\"format\":\"mp3\",\"encodedBy\":\"\"}")
        }
        return runCatching {
            val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(AES_KEY, "AES"))
            Base64.encodeToString(cipher.doFinal(json.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        }.getOrDefault("")
    }

    private fun escape(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")
}
