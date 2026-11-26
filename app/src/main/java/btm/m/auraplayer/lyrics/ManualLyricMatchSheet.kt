// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.ui.AuraTextField
import btm.m.auraplayer.ui.GlassDialogButton
import btm.m.auraplayer.ui.WindowDialog
import btm.m.auraplayer.ui.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 播放页“更多 → 手动匹配歌词”的弹层。
 *
 * 流程：进来自动按“歌名 歌手”搜一次 → 候选按匹配分排序，右侧是来源与格式/行数
 * → 点一条即取词、写入覆盖表、通知播放页重载；当前已有手动指定时底部给“清除”。
 * 取不到词的候选不会写进覆盖表，避免留下一条永远空的指定。
 */
@Composable
internal fun ManualLyricMatchSheet(
    song: Song,
    show: Boolean,
    onDismiss: () -> Unit,
    onApplied: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val overrides = remember { ManualLyricOverrideStore.of(context) }
    var query by remember(song.key) { mutableStateOf("") }
    var results by remember(song.key) { mutableStateOf<List<ManualLyricCandidate>>(emptyList()) }
    var searching by remember(song.key) { mutableStateOf(false) }
    var applying by remember(song.key) { mutableStateOf(false) }
    var error by remember(song.key) { mutableStateOf("") }
    var current by remember(song.key) { mutableStateOf<ManualLyricOverride?>(null) }
    var job by remember(song.key) { mutableStateOf<Job?>(null) }

    fun runSearch(terms: String) {
        job?.cancel()
        searching = true
        error = ""
        results = emptyList()
        job = scope.launch {
            try {
                ManualLyricMatch.search(song, terms).collect { rows -> results = rows }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: tr("manual_lyric_match_failed", "搜索失败，稍后再试")
            } finally {
                searching = false
            }
        }
    }

    fun apply(candidate: ManualLyricCandidate) {
        if (applying) return
        applying = true
        error = ""
        scope.launch {
            try {
                if (ManualLyricMatch.linesOf(candidate).isEmpty()) {
                    error = tr("manual_lyric_match_empty", "这条没有可用歌词，换一条试试")
                    return@launch
                }
                withContext(Dispatchers.IO) { overrides.put(song.key, candidate.toOverride()) }
                current = candidate.toOverride()
                onApplied()
                onDismiss()
            } finally {
                applying = false
            }
        }
    }

    fun clearOverride() {
        scope.launch {
            withContext(Dispatchers.IO) { overrides.remove(song.key) }
            current = null
            onApplied()
        }
    }

    LaunchedEffect(show, song.key) {
        if (!show) {
            job?.cancel()
            return@LaunchedEffect
        }
        current = withContext(Dispatchers.IO) { overrides.get(song.key) }
        if (query.isBlank()) {
            query = listOf(song.title, song.artist).filter { it.isNotBlank() }.joinToString(" ")
        }
        runSearch(query)
    }

    WindowDialog(
        show = show,
        title = tr("manual_lyric_match", "手动匹配歌词"),
        summary = listOf(song.title, song.artist).filter { it.isNotBlank() }.joinToString(" · "),
        onDismissRequest = onDismiss,
    ) {
        Column(Modifier.fillMaxWidth()) {
            AuraTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                label = tr("manual_lyric_match_query", "歌名 歌手"),
                singleLine = true,
            )
            Row(
                Modifier.fillMaxWidth().padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                GlassDialogButton(
                    onClick = { runSearch(query) },
                    modifier = Modifier.weight(1f),
                    enabled = !searching,
                ) {
                    Text(if (searching) tr("manual_lyric_match_searching", "搜索中…") else tr("search", "搜索"))
                }
                if (current != null) {
                    GlassDialogButton(
                        onClick = { clearOverride() },
                        modifier = Modifier.weight(1f),
                        enabled = !applying,
                    ) {
                        Text(tr("manual_lyric_match_clear", "清除手动匹配"))
                    }
                }
            }
            current?.let { entry ->
                Text(
                    tr("manual_lyric_match_current", "当前手动指定") + "：" +
                        ManualLyricSource.of(entry.source).label + " · " + entry.title,
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
            if (error.isNotBlank()) {
                Text(
                    error,
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.error,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            Column(
                Modifier.fillMaxWidth().heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()).padding(top = 8.dp),
            ) {
                results.forEach { candidate ->
                    CandidateRow(candidate, enabled = !applying) { apply(candidate) }
                }
                if (results.isEmpty() && !searching && error.isBlank()) {
                    Text(
                        tr("manual_lyric_match_none", "没有搜到候选，改一下关键词再搜"),
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun CandidateRow(candidate: ManualLyricCandidate, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                candidate.title,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                listOf(candidate.artist, candidate.album).filter { it.isNotBlank() }.joinToString(" · "),
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Column(Modifier.padding(start = 10.dp), horizontalAlignment = Alignment.End) {
            Text(candidate.source.label, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            Text(
                buildString {
                    append(candidate.format.ifBlank { tr("manual_lyric_match_loading", "取词中…") })
                    candidate.lines?.let { append(" · ").append(it).append(tr("manual_lyric_match_lines", " 行")) }
                },
                fontSize = 11.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
            )
        }
    }
}
