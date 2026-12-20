package btm.m.auraplayer.ui.player

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.os.Process
import android.provider.MediaStore
import btm.m.auraplayer.data.Song

/**
 * 按 Lyrico 的外部编辑协议发起编辑。
 * 协议：https://replica0110.github.io/Lyrico/guide/external-edit.html
 *
 * 正式包名 com.lonx.lyrico，Debug 版为 com.lonx.lyrico.debug；两个都要写进 Manifest 的 <queries>，
 * 否则 Android 11+ 解析不到它的 Activity。
 */
internal object LyricoExternalEdit {
    private const val ACTION = "com.lonx.lyrico.action.EDIT_TAG"
    private val PACKAGES = listOf("com.lonx.lyrico", "com.lonx.lyrico.debug")

    fun intent(context: Context, song: Song): Intent? {
        val uri = runCatching { Uri.parse(song.uri) }.getOrNull() ?: return null
        val canWrite = canGrantWrite(context, uri)
        for (candidate in PACKAGES) {
            val intent = Intent(ACTION).apply {
                setPackage(candidate)
                setDataAndType(uri, "audio/*")
                // 只给 data 授权在部分 ROM 上会丢，clipData 一起带上。
                clipData = ClipData.newRawUri("audio", uri)
                if (uri.scheme == "content") {
                    // MediaStore 普通音频只转读权限；Lyrico 保存失败时自行申请写权限。
                    // 只有 Aura 确实持有写权限时才附带 WRITE，否则 startActivity 会抛 SecurityException。
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or if (canWrite) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
                }
            }
            if (intent.resolveActivity(context.packageManager) != null) return intent
        }
        return null
    }

    private fun canGrantWrite(context: Context, uri: Uri): Boolean {
        if (uri.scheme != "content") return false
        if (uri.authority?.startsWith(context.packageName) == true) return true
        if (Environment.isExternalStorageManager()) return true
        return context.checkUriPermission(
            uri,
            Process.myPid(),
            Process.myUid(),
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        ) == PackageManager.PERMISSION_GRANTED
    }
}
