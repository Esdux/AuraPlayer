package btm.m.auraplayer.ui.player

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import btm.m.auraplayer.data.Song

/**
 * 按 Lyrico 的外部编辑协议发起编辑。
 * 协议：https://replica0110.github.io/Lyrico/guide/external-edit.html
 *
 * 正式包名 com.lonx.lyrico，Debug 版为 com.lonx.lyrico.debug；两个都要写进 Manifest 的 <queries>，
 * 否则 Android 11+ 解析不到它的 Activity。返回 null 表示没装。
 */
internal object LyricoExternalEdit {
    private const val ACTION = "com.lonx.lyrico.action.EDIT_TAG"
    private val PACKAGES = listOf("com.lonx.lyrico", "com.lonx.lyrico.debug")

    fun intent(context: Context, song: Song): Intent? {
        val uri = runCatching { Uri.parse(song.uri) }.getOrNull() ?: return null
        for (candidate in PACKAGES) {
            val intent = Intent(ACTION).apply {
                setPackage(candidate)
                setDataAndType(uri, "audio/*")
                // 只给 data 授权在部分 ROM 上会丢，clipData 一起带上
                clipData = ClipData.newRawUri("audio", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            if (intent.resolveActivity(context.packageManager) != null) return intent
        }
        return null
    }
}
