package btm.m.auraplayer.local

import android.content.Context
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import btm.m.auraplayer.ui.tr

/**
 * 本地索引库「立即更新」入口
 *
 * 一次调用完成：无条件全量重扫 MediaStore（LocalLibrary.rescan(force = true)，忽略签名比对）、
 * 重建 musicId ↔ 路径索引并原子写盘，完成后在主线程提示「索引已更新：N 首」。
 * 失败静默：数量取重扫后的当前快照，不抛异常、不删既有文件。
 */
object LocalIndexRefresh {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun refresh(context: Context, onDone: (Int) -> Unit = {}) {
        val app = context.applicationContext
        // 点击即置 scanning=true / scanned=0，避免从点击到扫描线程启动之间的空窗
        LocalLibrary.markScanStarted()
        scope.launch {
            val count = runCatching { LocalLibrary.rescan(app, force = true) }
                .getOrDefault(emptyList<LocalTrack>()).size
            withContext(Dispatchers.Main) {
                Toast.makeText(app, tr("index_refresh_done", "索引已更新：%d 首").format(count), Toast.LENGTH_SHORT).show()
                onDone(count)
            }
        }
    }
}
