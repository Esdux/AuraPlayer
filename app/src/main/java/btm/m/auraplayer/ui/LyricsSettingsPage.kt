package btm.m.auraplayer.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.data.HyperIslandLyricsProvider
import btm.m.auraplayer.data.WorkshopCategory
import btm.m.auraplayer.data.stripParentheticalSuffix
import btm.m.auraplayer.lyrics.LyricReaderBackgroundColorMode
import btm.m.auraplayer.lyrics.LyricReaderBackgroundStyle
import btm.m.auraplayer.lyrics.LyricReaderPreferences
import btm.m.auraplayer.playback.*
import kotlin.math.roundToInt

@Composable
fun LyricsSettingsPage(
    padding: PaddingValues,
    open: (String) -> Unit = {},
    readerPreferences: LyricReaderPreferences,
    onLyricSourceChanged: () -> Unit = {},
) {
    val context = LocalContext.current
    val app = context.applicationContext as AuraApplication
    val store = app.nowPlaying
    val floatingStore = app.floatingLyrics
    val floatingController = app.floatingLyricsController
    val islandStore = app.hyperIslandLyrics
    val llmState by app.llmTranslation.state.collectAsState()
    val libraryEntries by app.lyricLibrary.entriesState.collectAsState()
    val fontConfig by app.lyricFonts.configState.collectAsState()
    val fontEntries by app.lyricFonts.entriesState.collectAsState()
    val state by store.state.collectAsState()
    val workshopStore = app.workshop
    val workshopState by workshopStore.state.collectAsState()
    val floatingConfig by floatingStore.state.collectAsState()
    val islandConfig by islandStore.state.collectAsState()
    val playbackPreferences = remember(app) { PlaybackPreferences(app) }
    var bluetoothLyricsEnabled by remember(playbackPreferences) {
        mutableStateOf(playbackPreferences.bluetoothLyricsEnabled)
    }
    var bluetoothLyricsOnlyWhenConnected by remember(playbackPreferences) {
        mutableStateOf(playbackPreferences.bluetoothLyricsOnlyWhenConnected)
    }
    var readerBackground by remember(readerPreferences) { mutableStateOf(readerPreferences.backgroundStyle) }
    var readerBackgroundColorMode by remember(readerPreferences) { mutableStateOf(readerPreferences.backgroundColorMode) }
    var readerBackgroundColor by remember(readerPreferences) { mutableIntStateOf(readerPreferences.backgroundColor) }
    var readerUsesOklab by remember(readerPreferences) { mutableStateOf(readerPreferences.useOklabCoverColor) }
    var canDrawFloatingLyrics by remember { mutableStateOf(FloatingLyricsBrandAdapter.canDrawOverlays(context)) }
    var pendingFloatingLyricsEnable by remember { mutableStateOf(false) }
    var showFloatingLyricsPermDialog by remember { mutableStateOf(false) }
    var pendingLyricTheme by remember { mutableStateOf<LyricTheme?>(null) }
    val lyricThemeItems = lyricThemeLabels()
    val enabledLyricThemePlugins = remember(workshopState.installed) {
        workshopState.installed.filter {
            it.enabled && it.manifest.category == WorkshopCategory.LYRICS && it.manifest.lyricsPayload?.lyricTheme != null
        }
    }
    val combinedLyricThemeItems = lyricThemeItems + enabledLyricThemePlugins.map {
        stripParentheticalSuffix(it.manifest.localizedName(I18n.language))
    }
    val selectedLyricThemeIndex = workshopState.selectedLyricsPluginId?.let { selectedId ->
        val idx = enabledLyricThemePlugins.indexOfFirst { it.manifest.id == selectedId }
        if (idx >= 0) lyricThemeItems.size + idx else null
    } ?: state.lyricTheme.ordinal
    val immersion = updateTransition(state.immersiveLyrics, label = "lyrics-immersive-setting")
    val immersionBlur by immersion.animateFloat(transitionSpec = { tween(220) }, label = "blur") { if (it) 0f else 8f }

    LifecycleResumeEffect(Unit) {
        val granted = FloatingLyricsBrandAdapter.canDrawOverlays(context)
        canDrawFloatingLyrics = granted
        if (pendingFloatingLyricsEnable && granted) {
            pendingFloatingLyricsEnable = false
            floatingStore.update { it.copy(enabled = true, locked = false) }
        } else if (!granted && floatingConfig.enabled) {
            floatingStore.update { it.copy(enabled = false, locked = false) }
        }
        floatingController.onOverlayPermissionMayHaveChanged()
        onPauseOrDispose {}
    }

    val listState = rememberLazyListState()
    HandleSettingsHighlightScroll(listState) { targetId ->
        when (targetId) {
            "lyrics_display", "player_lyric_theme", "lyric_theme_tokyo_time", "lyric_theme_tokyo_landmark",
            "player_lyrics_awake", "player_lyrics_immersive", "player_immersive_delay",
            "player_lyric_smart_wrap", "player_main_lyric_scale", "player_bg_lyric_scale",
            "player_lyric_auto_upgrade", "player_lyric_format_priority", "player_lyric_metadata_filter" -> 0
            "prefer_lyric_library", "lyric_library", "lyric_font_library", "prefer_embedded_lyrics", "lyric_reader_background_style" -> 1
            "llm_translation", "lyric_copy_mode" -> 2
            "floating_lyrics", "bluetooth_lyrics", "bluetooth_lyrics_only_when_connected", "island_lyrics" -> 3
            else -> null
        }
    }

    LazyColumn(
        pageContentModifier(),
        state = listState,
        contentPadding = padding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "lyrics_player_display") {
            Group(tr("lyrics", "歌词")) {
                SettingsHighlightItem("player_lyric_theme") {
                    GlassDropdownPreference(
                        tr("player_lyric_theme", "歌词主题"),
                        combinedLyricThemeItems,
                        selectedLyricThemeIndex,
                        backdrop = LocalToolbarBackdrop.current,
                    ) { index ->
                        if (index < lyricThemeItems.size) {
                            workshopStore.selectLyricsPlugin(null, restoreSnapshot = false)
                            val picked = LyricTheme.entries[index]
                            if (shouldPromptLyricThemePowerNotice(picked, state.lyricThemePowerNoticeDismissed)) {
                                pendingLyricTheme = picked
                            } else {
                                store.update { it.copy(lyricTheme = picked) }
                            }
                        } else {
                            val plugin = enabledLyricThemePlugins.getOrNull(index - lyricThemeItems.size)
                                ?: return@GlassDropdownPreference
                            workshopStore.selectLyricsPlugin(plugin.manifest.id)
                        }
                    }
                }
                BlurAnimatedVisibility(
                    visible = state.lyricTheme == LyricTheme.TOKYO_CITYSCAPE,
                    label = "player-tokyo-scene-time-setting",
                ) {
                    SettingsHighlightItem("lyric_theme_tokyo_time") {
                        GlassDropdownPreference(
                            tr("lyric_theme_tokyo_time", "东京景色时段"),
                            tokyoSceneTimeLabels(),
                            state.tokyoSceneTime.ordinal,
                            backdrop = LocalToolbarBackdrop.current,
                        ) { index ->
                            store.update { it.copy(tokyoSceneTime = TokyoSceneTime.entries[index]) }
                        }
                    }
                }
                BlurAnimatedVisibility(
                    visible = state.lyricTheme == LyricTheme.TOKYO_CITYSCAPE,
                    label = "player-tokyo-scene-landmark-setting",
                ) {
                    SettingsHighlightItem("lyric_theme_tokyo_landmark") {
                        GlassDropdownPreference(
                            tr("lyric_theme_tokyo_landmark", "东京景色"),
                            tokyoSceneLandmarkLabels(),
                            state.tokyoSceneLandmark.ordinal,
                            backdrop = LocalToolbarBackdrop.current,
                        ) { index ->
                            store.update { it.copy(tokyoSceneLandmark = TokyoSceneLandmark.entries[index]) }
                        }
                    }
                }
                SettingsHighlightItem("player_lyrics_awake") {
                    SwitchPreference(tr("player_lyrics_awake", "显示歌词时屏幕常亮"), checked = state.keepLyricsAwake) { value -> store.update { it.copy(keepLyricsAwake = value) } }
                }
                SettingsHighlightItem("player_lyrics_immersive") {
                    SwitchPreference(tr("player_lyrics_immersive", "歌词自动沉浸"), checked = state.immersiveLyrics) { value -> store.update { it.copy(immersiveLyrics = value) } }
                }
                SettingsHighlightItem("player_lyric_smart_wrap") {
                    SwitchPreference(tr("player_lyric_smart_wrap", "歌词智能换行"), checked = state.lyricSmartWrap) { value -> store.update { it.copy(lyricSmartWrap = value) } }
                }
                immersion.AnimatedVisibility(visible = { it }, enter = fadeIn(tween(220)) + expandVertically(tween(220)),
                    exit = fadeOut(tween(220)) + shrinkVertically(tween(220))) {
                    SettingsHighlightItem("player_immersive_delay") {
                        Box(Modifier.blur(immersionBlur.dp)) {
                            SliderPreference(tr("player_immersive_delay", "沉浸等待时间"), state.immersiveSeconds.toFloat(), 0f..30f,
                                "${state.immersiveSeconds} s", steps = 29, defaultValue = 5f) { value -> store.update { it.copy(immersiveSeconds = value.roundToInt()) } }
                        }
                    }
                }
                SettingsHighlightItem("player_main_lyric_scale") {
                    SliderPreference(
                        title = tr("player_main_lyric_scale", "主歌词缩放"),
                        value = state.mainLyricScalePercent,
                        range = LYRIC_SCALE_MIN_PERCENT..LYRIC_SCALE_MAX_PERCENT,
                        valueText = formatLyricScalePercent(state.mainLyricScalePercent),
                        defaultValue = LYRIC_SCALE_DEFAULT_PERCENT,
                        centerValue = LYRIC_SCALE_DEFAULT_PERCENT,
                    ) { value ->
                        store.update { it.copy(mainLyricScalePercent = clampLyricScalePercent(value)) }
                    }
                }
                SettingsHighlightItem("player_bg_lyric_scale") {
                    SliderPreference(
                        title = tr("player_bg_lyric_scale", "翻译与发音缩放"),
                        value = state.bgLyricScalePercent,
                        range = LYRIC_SCALE_MIN_PERCENT..LYRIC_SCALE_MAX_PERCENT,
                        valueText = formatLyricScalePercent(state.bgLyricScalePercent),
                        defaultValue = LYRIC_SCALE_DEFAULT_PERCENT,
                        centerValue = LYRIC_SCALE_DEFAULT_PERCENT,
                    ) { value ->
                        store.update { it.copy(bgLyricScalePercent = clampLyricScalePercent(value)) }
                    }
                }
                // 歌词格式优先级（可拖动排序）与自动升级
                SettingsHighlightItem("player_lyric_auto_upgrade") {
                    LyricAutoUpgradePreference(state, store, onChanged = onLyricSourceChanged)
                }
                SettingsHighlightItem("player_lyric_format_priority") {
                    LyricFormatPriorityPreference(state, store, onChanged = onLyricSourceChanged)
                }
                // 头尾元数据行清理与自定义规则
                SettingsHighlightItem("player_lyric_metadata_filter") {
                    LyricMetadataPreferences(state, store)
                }
            }
        }
        item(key = "lyrics_source_library") {
            Group(tr("lyrics_group_source_library", "来源与歌词库")) {
                SettingsHighlightItem("prefer_lyric_library") {
                    SwitchPreference(
                        title = tr("prefer_lyric_library", "优先使用歌词库内歌词"),
                        summary = tr(
                            "prefer_lyric_library_summary",
                            "开启后，歌词库匹配到歌曲时优先使用歌词库内的歌词，覆盖内置与网络歌词",
                        ),
                        checked = state.preferLyricLibrary,
                    ) { enabled ->
                        store.update { it.copy(preferLyricLibrary = enabled) }
                        app.lyricsRepository.clear()
                    }
                }
                SettingsHighlightItem("lyric_library") {
                    Preference(
                        title = tr("lyric_library", "歌词库"),
                        summary = if (libraryEntries.isNotEmpty()) {
                            tr("lyric_library_count_summary", "已管理 %d 首本地歌词").format(libraryEntries.size)
                        } else {
                            tr("lyric_library_empty_summary", "导入与管理本地 LRC / TTML 歌词文件，支持批量导出")
                        },
                    ) { open("lyric_library") }
                }
                SettingsHighlightItem("lyric_font_library") {
                    Preference(
                        title = tr("lyric_font_library", "歌词字体库"),
                        summary = activeLyricFontSummary(fontConfig, fontEntries),
                    ) { open("lyric_font_library") }
                }
                SettingsHighlightItem("prefer_embedded_lyrics") {
                    SwitchPreference(
                        title = tr("player_prefer_embedded_lyrics", "优先显示音频内置歌词"),
                        summary = tr(
                            "player_prefer_embedded_lyrics_summary",
                            "本地歌曲包含内置歌词时优先显示，关闭后将优先匹配网络歌词",
                        ),
                        checked = state.preferEmbeddedLyrics,
                    ) { enabled ->
                        store.update { it.copy(preferEmbeddedLyrics = enabled) }
                        app.lyricsRepository.clear()
                    }
                }
                SettingsHighlightItem("lyric_reader_background_style") {
                    GlassDropdownPreference(
                        title = tr("lyric_reader_background_style", "查看歌词界面背景样式"),
                        items = LyricReaderBackgroundStyle.entries.map { style ->
                            when (style) {
                                LyricReaderBackgroundStyle.DEFAULT -> tr("default", "默认")
                                LyricReaderBackgroundStyle.AURORA -> tr("player_theme_aurora", "流光")
                                LyricReaderBackgroundStyle.BLUR -> tr("player_theme_blur", "模糊")
                                LyricReaderBackgroundStyle.AURORA_BLUR -> tr("player_theme_aurora_blur", "流光模糊")
                                LyricReaderBackgroundStyle.COLOR -> tr("player_theme_color", "颜色")
                            }
                        },
                        selectedIndex = readerBackground.ordinal,
                        backdrop = LocalToolbarBackdrop.current,
                    ) { index ->
                        readerBackground = LyricReaderBackgroundStyle.entries[index]
                        readerPreferences.backgroundStyle = readerBackground
                    }
                }
                if (readerBackground == LyricReaderBackgroundStyle.COLOR) {
                    GlassDropdownPreference(
                        title = tr("lyric_reader_background_color", "查看歌词界面背景颜色"),
                        items = listOf(tr("default", "默认"), tr("follow_cover", "跟随封面"), tr("custom", "自定义")),
                        selectedIndex = readerBackgroundColorMode.ordinal,
                        backdrop = LocalToolbarBackdrop.current,
                    ) { index ->
                        readerBackgroundColorMode = LyricReaderBackgroundColorMode.entries[index]
                        readerPreferences.backgroundColorMode = readerBackgroundColorMode
                    }
                    if (readerBackgroundColorMode == LyricReaderBackgroundColorMode.FOLLOW_COVER) {
                        val useOklab = readerUsesOklab ?: app.settings.value.isOklabColor
                        GlassDropdownPreference(
                            title = tr("color_extraction_mode", "取色模式"),
                            items = listOf(
                                tr("color_extraction_oklab", "Oklab 颜色"),
                                tr("color_extraction_monet", "Monet 颜色"),
                            ),
                            selectedIndex = if (useOklab) 0 else 1,
                            backdrop = LocalToolbarBackdrop.current,
                        ) { index ->
                            val selectedOklab = index == 0
                            readerPreferences.useOklabCoverColor = selectedOklab
                            readerUsesOklab = selectedOklab
                        }
                    }
                    if (readerBackgroundColorMode == LyricReaderBackgroundColorMode.CUSTOM) {
                        ThemeSeedColorPreference(
                            title = tr("choose_color", "选择颜色"),
                            color = readerBackgroundColor,
                            onPreviewColor = {},
                            onDismissPreview = {},
                        ) { color ->
                            readerPreferences.backgroundColor = color
                            readerBackgroundColor = color
                        }
                    }
                }
            }
        }
        item(key = "lyrics_translation_interaction") {
            Group(tr("lyrics_group_translation_interaction", "翻译与交互")) {
                SettingsHighlightItem("llm_translation") {
                    Preference(
                        title = tr("llm_translation", "大模型翻译"),
                        summary = if (llmState.enabled) {
                            llmState.activeModel().ifBlank {
                                tr("llm_translation_enabled_summary", "使用兼容大模型智能翻译歌词")
                            }
                        } else {
                            null
                        },
                    ) { open("llm_translation") }
                }
                SettingsHighlightItem("lyric_copy_mode") {
                    GlassDropdownPreference(
                        title = tr("player_lyric_copy_mode", "歌词复制方式"),
                        items = lyricCopyModeLabels(),
                        selectedIndex = state.lyricCopyMode.ordinal,
                        backdrop = LocalToolbarBackdrop.current,
                    ) { index ->
                        store.update { it.copy(lyricCopyMode = LyricCopyMode.entries[index]) }
                    }
                }
            }
        }
        item(key = "lyrics_external_display") {
            Group(tr("lyrics_group_external_lyrics", "桌面与系统歌词")) {
                SettingsHighlightItem("floating_lyrics") {
                    SwitchPreference(
                        title = tr("floating_lyrics_title", "悬浮歌词"),
                        summary = when {
                            !canDrawFloatingLyrics -> tr(
                                "floating_lyrics_perm_needed_summary",
                                "需要授予悬浮窗权限，开启后可在应用外浮窗同步显示歌词并在系统媒体控件中快捷开关",
                            )
                            floatingConfig.enabled && floatingConfig.locked -> tr(
                                "floating_lyrics_locked_summary",
                                "已开启（当前已锁定防误触，可在通知栏或设置中解锁）",
                            )
                            floatingConfig.enabled -> tr(
                                "floating_lyrics_enabled_summary",
                                "已开启，轻触悬浮歌词可展开控制条并拖动调整位置",
                            )
                            else -> tr(
                                "floating_lyrics_disabled_summary",
                                "在应用外通过悬浮窗同步显示歌词，并联动系统媒体控件「词」按钮",
                            )
                        },
                        checked = floatingConfig.enabled && canDrawFloatingLyrics,
                    ) { checked ->
                        if (!checked) {
                            pendingFloatingLyricsEnable = false
                            floatingStore.update { it.copy(enabled = false, locked = false) }
                        } else if (FloatingLyricsBrandAdapter.canDrawOverlays(context)) {
                            canDrawFloatingLyrics = true
                            floatingStore.update { it.copy(enabled = true) }
                        } else {
                            showFloatingLyricsPermDialog = true
                        }
                    }
                }
                SettingsHighlightItem("bluetooth_lyrics") {
                    SwitchPreference(
                        title = tr("bluetooth_lyrics", "蓝牙歌词"),
                        summary = tr("bluetooth_lyrics_summary", "在支持的蓝牙车机或音响上，通过歌曲标题栏同步显示当前歌词"),
                        checked = bluetoothLyricsEnabled,
                    ) { enabled ->
                        playbackPreferences.bluetoothLyricsEnabled = enabled
                        bluetoothLyricsEnabled = enabled
                        PlaybackService.activeInstance?.refreshBluetoothLyrics()
                    }
                }
                BlurAnimatedVisibility(
                    visible = bluetoothLyricsEnabled,
                    label = "lyrics-bluetooth-only-connected",
                ) {
                    SettingsHighlightItem("bluetooth_lyrics_only_when_connected") {
                        SwitchPreference(
                            title = tr("bluetooth_lyrics_only_when_connected", "仅在蓝牙连接时显示歌词"),
                            summary = tr(
                                "bluetooth_lyrics_only_when_connected_summary",
                                "开启后，仅在蓝牙音频设备连接时通过歌曲标题栏同步显示歌词",
                            ),
                            checked = bluetoothLyricsOnlyWhenConnected,
                        ) { onlyWhenConnected ->
                            playbackPreferences.bluetoothLyricsOnlyWhenConnected = onlyWhenConnected
                            bluetoothLyricsOnlyWhenConnected = onlyWhenConnected
                            PlaybackService.activeInstance?.refreshBluetoothLyrics()
                        }
                    }
                }
                BlurAnimatedVisibility(
                    visible = floatingConfig.enabled && canDrawFloatingLyrics,
                    label = "lyrics-floating-lyrics-customize",
                ) {
                    Preference(
                        title = tr("floating_lyrics_customize", "悬浮歌词外观与适配"),
                        summary = tr(
                            "floating_lyrics_customize_summary",
                            "样式、双行显示、逐字动画、字号颜色、锁定与主流机型权限适配",
                        ),
                    ) { open("floating_lyrics") }
                }
                SettingsHighlightItem("island_lyrics") {
                    Preference(
                        title = islandLyricsTitle(),
                        summary = when (islandConfig.effectiveProvider) {
                            HyperIslandLyricsProvider.LIVE_UPDATE -> liveUpdateLyricsSummary()
                            HyperIslandLyricsProvider.HYPERLYRICS_ENHANCED -> tr(
                                "island_lyrics_provider_hyperlyrics_enhanced",
                                "HyperLyrics Enhanced 兼容实现",
                            )
                            HyperIslandLyricsProvider.AURA_PLAYER -> if (islandConfig.enabled) {
                                tr(
                                    "island_lyrics_entry_enabled_summary",
                                    "已开启，点击配置摘要态图标、展开样式与 Shizuku 限制绕过",
                                )
                            } else {
                                tr(
                                    "island_lyrics_entry_summary",
                                    "在小米超级岛同步显示实时歌词，支持摘要态图标、展开卡片与可选 Shizuku 绕过",
                                )
                            }
                        },
                    ) { open("island_lyrics") }
                }
            }
        }
    }

    FloatingLyricsOverlayPermissionDialog(
        show = showFloatingLyricsPermDialog,
        onDismiss = { showFloatingLyricsPermDialog = false },
        onGrantClick = {
            showFloatingLyricsPermDialog = false
            pendingFloatingLyricsEnable = true
            FloatingLyricsBrandAdapter.openOverlayPermissionSettings(context)
        },
    )
    LyricThemePowerWarningDialog(
        pendingTheme = pendingLyricTheme,
        onDismiss = { pendingLyricTheme = null },
        onConfirm = { chosen, dontShowAgain ->
            store.update {
                it.copy(
                    lyricTheme = chosen,
                    lyricThemePowerNoticeDismissed = it.lyricThemePowerNoticeDismissed || dontShowAgain,
                )
            }
            pendingLyricTheme = null
        },
    )
}
