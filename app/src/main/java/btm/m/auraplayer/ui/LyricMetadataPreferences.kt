package btm.m.auraplayer.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.playback.NowPlayingConfig
import btm.m.auraplayer.playback.NowPlayingSettings
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 歌词元数据行清理：总开关 + 自定义规则（默认规则在 LyricMetadataFilter 内置）。 */
@Composable
internal fun LyricMetadataPreferences(
    state: NowPlayingConfig,
    store: NowPlayingSettings,
) {
    val ink = MiuixTheme.colorScheme.onSurface
    var editing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("清理歌词元数据行", color = ink, fontSize = 15.sp)
                Text(
                    "自动去掉头尾的作词/作曲/编曲/制作人等",
                    color = ink.copy(alpha = .55f),
                    fontSize = 12.sp,
                )
            }
            Switch(
                checked = state.lyricMetadataFilter,
                onCheckedChange = { on -> store.update { it.copy(lyricMetadataFilter = on) } },
            )
        }

        if (state.lyricMetadataFilter) {
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "自定义规则（" + state.lyricMetadataRules.size + " 条，正则）",
                    modifier = Modifier.weight(1f),
                    color = ink.copy(alpha = .7f),
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                GlassDialogButton(onClick = { draft = ""; editing = true }) {
                    Text("添加", fontSize = 13.sp)
                }
            }
            state.lyricMetadataRules.forEachIndexed { index, rule ->
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        rule,
                        modifier = Modifier.weight(1f),
                        color = ink.copy(alpha = .8f),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    GlassDialogButton(onClick = {
                        store.update { cfg ->
                            cfg.copy(lyricMetadataRules = cfg.lyricMetadataRules.filterIndexed { i, _ -> i != index })
                        }
                    }) {
                        Text("删除", fontSize = 12.sp)
                    }
                }
            }
        }
    }

    if (editing) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text("添加清理规则", color = ink, fontSize = 14.sp)
            Spacer(Modifier.height(6.dp))
            Text(
                "按正则解释；非法正则按文本包含匹配",
                color = ink.copy(alpha = .6f),
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(8.dp))
            AuraTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier = Modifier.fillMaxWidth(),
                label = "规则内容",
                useLabelAsPlaceholder = true,
                singleLine = true,
            )
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.weight(1f))
                GlassDialogButton(onClick = { editing = false; draft = "" }) { Text("取消") }
                Spacer(Modifier.width(10.dp))
                GlassDialogButton(onClick = {
                    val rule = draft.trim()
                    if (rule.isNotEmpty()) {
                        store.update { cfg ->
                            cfg.copy(lyricMetadataRules = (cfg.lyricMetadataRules + rule).distinct())
                        }
                    }
                    editing = false
                    draft = ""
                }) { Text("保存") }
            }
        }
    }
}
