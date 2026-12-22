package btm.m.auraplayer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.lyrics.LyricFormat
import btm.m.auraplayer.playback.NowPlayingConfig
import btm.m.auraplayer.playback.NowPlayingSettings
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 歌词区的源设置：自动升级开关 + 可长按拖动排序的格式优先级。
 * 放在 NowPlayingSettingsPage 的 Group(tr("lyrics", "歌词")) 内，接一行即可：
 *   LyricSourcePreferences(state, store)
 */
@Composable
internal fun LyricAutoUpgradePreference(state: NowPlayingConfig, store: NowPlayingSettings, onChanged: () -> Unit = {}) {
    SwitchPreference(
        title = tr("player_lyric_auto_upgrade", "自动升级歌词源"),
        summary = tr(
            "player_lyric_auto_upgrade_summary",
            "当前歌词与更高格式候选的内容差异小于 10% 时，按下面的格式优先级自动升级",
        ),
        checked = state.lyricAutoUpgrade,
    ) { value ->
        store.update { it.copy(lyricAutoUpgrade = value) }
        onChanged()
    }
}

@Composable
internal fun LyricFormatPriorityPreference(state: NowPlayingConfig, store: NowPlayingSettings, onChanged: () -> Unit = {}) {
    LyricFormatPriorityList(
        priority = LyricFormat.sanitizePriority(state.lyricFormatPriority),
        onOrderChange = { next ->
            store.update { it.copy(lyricFormatPriority = next.map { format -> format.name }) }
            onChanged()
        },
    )
}

/** 兼容旧调用：设置页里应把两段分别放进独立的 SettingsHighlightItem，避免 Box 多子项互相覆盖。 */
@Composable
internal fun LyricSourcePreferences(state: NowPlayingConfig, store: NowPlayingSettings, onChanged: () -> Unit = {}) {
    Column(Modifier.fillMaxWidth()) {
        LyricAutoUpgradePreference(state, store, onChanged)
        LyricFormatPriorityPreference(state, store, onChanged)
    }
}

/**
 * 五行为一屏的固定高度列表，不用 LazyColumn：它嵌在设置页的 Column 里，滚动交给外层。
 * 拖动超过半行高就与邻行交换，行本身跟着手指偏移（translationY），松手写回设置。
 */
@Composable
internal fun LyricFormatPriorityList(priority: List<LyricFormat>, onOrderChange: (List<LyricFormat>) -> Unit) {
    val order = remember(priority) { priority.toMutableStateList() }
    val rowHeight = 62.dp
    val rowPx = with(LocalDensity.current) { rowHeight.toPx() }
    var dragging by remember { mutableIntStateOf(-1) }
    var dragY by remember { mutableFloatStateOf(0f) }

    Column(Modifier.fillMaxWidth()) {
        Text(
            text = tr("player_lyric_format_priority", "格式优先级（长按拖动排序）"),
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 6.dp),
        )
        order.forEachIndexed { index, format ->
            if (index > 0) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp)
                        .height(0.5.dp)
                        .background(MiuixTheme.colorScheme.dividerLine),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(rowHeight)
                    .graphicsLayer { translationY = if (dragging == index) dragY else 0f }
                    .padding(start = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = (index + 1).toString(),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.primary,
                    modifier = Modifier.width(24.dp),
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        text = format.label,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = format.capabilitySummary,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                Box(
                    modifier = Modifier
                        .width(48.dp)
                        .height(rowHeight)
                        .pointerInput(format, order.size) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = {
                                    dragging = order.indexOf(format)
                                    dragY = 0f
                                },
                                onDrag = { change, amount ->
                                    change.consume()
                                    val from = order.indexOf(format)
                                    if (from >= 0) {
                                        dragging = from
                                        dragY += amount.y
                                        if (dragY > rowPx * 0.5f && from < order.size - 1) {
                                            order.removeAt(from)
                                            order.add(from + 1, format)
                                            dragY -= rowPx
                                        } else if (dragY < -rowPx * 0.5f && from > 0) {
                                            order.removeAt(from)
                                            order.add(from - 1, format)
                                            dragY += rowPx
                                        }
                                    }
                                },
                                onDragEnd = {
                                    dragging = -1
                                    dragY = 0f
                                    onOrderChange(order.toList())
                                },
                                onDragCancel = {
                                    dragging = -1
                                    dragY = 0f
                                    onOrderChange(order.toList())
                                },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "≡",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
                .clickable { onOrderChange(LyricFormat.DEFAULT_PRIORITY) },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = tr("player_lyric_format_reset", "恢复默认顺序"),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.primary,
            )
        }
    }
}
