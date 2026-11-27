// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.style.TextOverflow
import btm.m.auraplayer.local.LocalLibrary
import btm.m.auraplayer.local.ScanProgress
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 本地页大标题末尾的索引库状态
 *
 * 扫描中「已扫 1234/3200 · 39%」，scanning=false 且 total>0 时「共 3200 首」，从未扫描/未建索引时不占位。
 * 字号取 body2、不透明度 60%，由调用方放进大标题行的 Row 里做基线对齐。
 */
@Composable
internal fun LocalIndexScanStatus() {
    val progress = LocalLibrary.scanProgress.value
    val label = scanStatusText(progress) ?: return
    Text(
        text = label,
        style = MiuixTheme.textStyles.body2,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.6f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 状态文案；返回 null 表示没有可显示的信息（从未扫描） */
internal fun scanStatusText(progress: ScanProgress): String? = when {
    progress.scanning && progress.total > 0 -> tr("index_scan_progress", "已扫 %d/%d · %d%%")
        .format(progress.scanned, progress.total, scanPercent(progress))
    progress.scanning -> tr("index_scan_running", "正在更新索引…")
    progress.total > 0 -> tr("index_scan_total", "共 %d 首").format(progress.total)
    else -> null
}

/** 进度百分比，裁剪到 0–100，total 为 0 时按 0 处理 */
internal fun scanPercent(progress: ScanProgress): Int =
    if (progress.total <= 0) 0 else (progress.scanned * 100 / progress.total).coerceIn(0, 100)
