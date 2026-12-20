package btm.m.auraplayer.ui.player

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.provider.MediaStore
import btm.m.auraplayer.data.Song
import java.io.File

/** 永久删除本地音频文件：系统媒体库弹窗（MediaStore.createDeleteRequest）或在拥有所有文件访问权限后直接删除。 */
internal object SongDeletion {
    fun isMediaStoreUri(uri: Uri): Boolean =
        uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY

    /**
     * 直接删除音频文件（调用方需已持有 MANAGE_EXTERNAL_STORAGE，或 URI 本就授权给本应用）。
     * MediaStore 条目走 ContentResolver.delete（MediaStore 会连带删除磁盘文件并清理索引）；
     * 失败时再按 DATA 路径删文件；其他内容 URI / file URI 也尽量删除。
     */
    fun deleteDirectly(context: Context, song: Song): Boolean {
        val uri = runCatching { Uri.parse(song.uri) }.getOrNull() ?: return false
        val resolver = context.contentResolver
        if (isMediaStoreUri(uri)) {
            val removed = runCatching { resolver.delete(uri, null, null) }.getOrDefault(0)
            if (removed > 0) return true
            val path = runCatching {
                resolver.query(uri, arrayOf(MediaStore.Audio.Media.DATA), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }.getOrNull()?.takeIf { it.isNotBlank() }
            if (path != null && runCatching { File(path).delete() }.getOrDefault(false)) {
                runCatching { MediaScannerConnection.scanFile(context, arrayOf(path), null, null) }
                return true
            }
            return false
        }
        val removed = runCatching { resolver.delete(uri, null, null) }.getOrDefault(0)
        if (removed > 0) return true
        val path = if (uri.scheme == "file") uri.path else null
        return path != null && runCatching { File(path).delete() }.getOrDefault(false)
    }
}
