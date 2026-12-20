// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import com.kyant.backdrop.Backdrop
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.HEARTBEAT_PLAYBACK_MODE
import btm.m.auraplayer.ROAMING_PLAYBACK_MODE
import btm.m.auraplayer.R
import btm.m.auraplayer.playback.StreamQuality

/**
 * 封面页（Now Playing 主视觉层）。
 *
 * 自上而下：顶部收起 / 当前歌单名 / 全屏切换，封面卡，标题与歌手、音质胶囊、收藏与评论，
 * 进度条与时间，五个圆形控制按钮，底部四格工具条。
 *
 * 全部播放状态与交互均由参数注入，不读取 view model 或其它全局单例；
 * 仅从 [LocalPlayerSurfaceStyle] 取默认前景色，调用方可直接用 [ink] 覆盖。
 */
@Composable
internal fun CoverScreen(
    playlistName: String,
    title: String,
    artist: String,
    artwork: String,
    playing: Boolean,
    liked: Boolean,
    positionMs: Long,
    durationMs: Long,
    onCollapse: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onSeek: (Long) -> Unit,
    onLike: () -> Unit,
    onComment: () -> Unit,
    onCyclePlaybackMode: () -> Unit,
    onPrevious: () -> Unit,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onOpenQueue: () -> Unit,
    onOpenLyricPage: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onDownload: () -> Unit,
    onMore: () -> Unit,
    modifier: Modifier = Modifier,
    /** 上报进度条在窗口中的实际 y（dp），供旧层标题做绝对定位 */
    onSeekTop: (androidx.compose.ui.unit.Dp) -> Unit = {},
    /** 播放器上下文：用于复用 PlayerProgressSection 等原有控件 */
    model: btm.m.auraplayer.AuraViewModel? = null,
    song: btm.m.auraplayer.data.Song? = null,
    appearance: btm.m.auraplayer.playback.NowPlayingConfig? = null,
    coverPalette: com.materialkolor.palettes.CorePalettes? = null,
    expressive: PlayerExpressiveColors? = null,
    oneUi: PlayerOneUiColors? = null,
    backdrop: Backdrop? = null,
    active: Boolean = true,
    quality: StreamQuality? = null,
    isQq: Boolean = false,
    playbackMode: Int = 0,
    lyricsActive: Boolean = false,
    queueOpen: Boolean = false,
    downloadEnabled: Boolean = true,
    ink: Color = Color.Unspecified,
    compact: Boolean = false,
    coverSize: androidx.compose.ui.unit.Dp? = null,
    titleGap: androidx.compose.ui.unit.Dp? = null,
    topInset: androidx.compose.ui.unit.Dp = 0.dp,
    bottomInset: androidx.compose.ui.unit.Dp = 0.dp,
) {
    val surface = LocalPlayerSurfaceStyle.current
    val resolvedInk = if (ink == Color.Unspecified) surface.activeInk else ink
    val isDark = surface.isDark
    val secondaryInk = resolvedInk.copy(alpha = .70f)

    var scrub by remember { mutableStateOf<Float?>(null) }
    val baseFraction = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
    val shownFraction = scrub ?: baseFraction
    val shownPosition = (shownFraction * durationMs).toLong()

    val density = androidx.compose.ui.platform.LocalDensity.current
    BoxWithConstraints(modifier.fillMaxSize()) {
        // 小窗按可用宽高缩放；封面占位直接使用 PlayerHost 计算出的实际 coverSize，
        // 避免占位高度与旧层封面不一致造成的大块空白。
        val compactScale = if (compact) {
            minOf(maxWidth / 400.dp, maxHeight / 620.dp).coerceIn(0.68f, 1f)
        } else 1f
        val coverTarget = coverSize?.takeIf { it > 0.dp }
            ?: minOf(maxWidth * .80f, maxHeight * .56f)
        val titleTopPadding = titleGap ?: if (compact) 8.dp else 72.dp
        // 与歌词页对齐：整体让出状态栏，横条位置一致
        Column(Modifier.fillMaxSize().padding(top = topInset)) {
            // 1. 顶部一行：只有居中的歌单名（收起/全屏按钮已按要求移除，收起由顶部横条承担）
            Row(
                Modifier.fillMaxWidth().height(28.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = playlistName,
                    modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                    style = TextStyle(
                        color = secondaryInk,
                        fontSize = 13.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // 专辑名之下是收起横条（点它收起播放页）
            Box(
                Modifier.fillMaxWidth().height(26.dp),
                contentAlignment = Alignment.Center,
            ) {
                val handleAlpha = if (isDark) .36f else .24f
                Box(
                    Modifier
                        .size(104.dp, 26.dp)
                        .clip(RoundedCornerShape(50))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onCollapse,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .width(80.dp)
                            .height(6.dp)
                            .clip(RoundedCornerShape(50))
                            .background(resolvedInk.copy(alpha = handleAlpha)),
                    )
                }
            }

            // 2. 封面卡：固定高度占位（封面由播放器旧层绘制），不再占用剩余空间
            Box(Modifier.fillMaxWidth().height(coverTarget), contentAlignment = Alignment.Center) {
                BoxWithConstraints(contentAlignment = Alignment.Center) {
                    val side = minOf(coverTarget, minOf(maxWidth * .92f, maxHeight))
                    val radius = minOf(side / 6f, 28.dp)
                    val shape = RoundedCornerShape(radius)
                    // 纯尺寸占位：不画图、不投影，封面由播放器旧层绘制。
                    // 点击占位等同点击歌名：切到歌词页。
                    Box(Modifier.size(side).clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onOpenLyricPage,
                    ))
                }
            }

            // 3. 标题 / 歌手 / 音质胶囊，右侧收藏与评论
            Row(
                // 标题/歌手由旧层绘制并带展开动画；这里透明占位保持后续控件的位置
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = titleTopPadding)
                    .height(62.dp)
                    .graphicsLayer { alpha = 0f },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    BasicText(
                        text = title,
                        style = TextStyle(
                            color = resolvedInk,
                            fontSize = 20.sp,
                            lineHeight = 26.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(Modifier.padding(top = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        BasicText(
                            text = artist,
                            modifier = Modifier.weight(1f, fill = false),
                            style = TextStyle(color = secondaryInk, fontSize = 13.sp, lineHeight = 17.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val qualityText = quality?.let { qualityName(it, isQq) }
                        if (!qualityText.isNullOrBlank()) {
                            Spacer(Modifier.width(8.dp))
                            QualityPill(qualityText, resolvedInk)
                        }
                    }
                }
                Spacer(Modifier.width(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 歌名右侧的收藏已移除（收藏保留在底部工具条）
                    // 评论按钮已按要求移除
                }
            }

            // 余量放在信息与进度之间：信息紧贴封面，进度与控制贴底。
            // 小窗同样贴底，底部工具条与全屏保持同一底边距，不再把控件堆在上方。
            Spacer(Modifier.weight(1f))

            // 4. 进度条：复用播放器原本的 PlayerProgressSection（含发光/拖拽/无障碍）
            if (model != null && song != null && appearance != null && coverPalette != null && backdrop != null) {
                PlayerProgressSection(
                    model = model,
                    song = song,
                    appearance = appearance,
                    coverPalette = coverPalette,
                    expressive = expressive,
                    oneUi = oneUi,
                    backdrop = backdrop,
                    active = active,
                    queueOpen = queueOpen,
                    controlsVisibility = 1f,
                    sliderHeight = 26.dp,
                    footerHeight = 20.dp,
                    horizontalInset = 20.dp,
                    onQualityMenuExpanded = {},
                    // 进度条 + 控制行整块下沉 21px（≈7.3dp），不改布局流；
                    // 顺便把在窗口中的实际 y 上报出去（不同分辨率下位置完全不同，不能用比例）
                    modifier = Modifier.fillMaxWidth().offset(y = 7.3.dp)
                        .onGloballyPositioned { coords ->
                            val y = with(density) { coords.positionInRoot().y.toDp() }
                            onSeekTop(y)
                        },
                )
            } else Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 8.dp)) {
                CoverProgressBar(
                    fraction = shownFraction,
                    enabled = durationMs > 0L,
                    label = "播放进度",
                    accent = resolvedInk,
                    track = resolvedInk.copy(alpha = if (isDark) .24f else .16f),
                    modifier = Modifier.fillMaxWidth().height(26.dp),
                    onChange = { scrub = it },
                    onFinished = {
                        val target = scrub
                        scrub = null
                        if (target != null && durationMs > 0L) onSeek((target * durationMs).toLong())
                    },
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TimeLabel(coverTimeText(shownPosition), resolvedInk.copy(alpha = .62f))
                    TimeLabel(coverTimeText(durationMs), resolvedInk.copy(alpha = .62f))
                }
            }

            // 5. 五个圆形按钮：模式 / 上一首 / 播放暂停 / 下一首 / 队列
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp * compactScale)
                    .height(72.dp * compactScale)
                    .offset(y = 7.3.dp * compactScale),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircleControl(
                    icon = coverModeIcon(playbackMode),
                    label = coverModeLabel(playbackMode),
                    buttonSize = 44.dp * compactScale,
                    ink = resolvedInk,
                    isDark = isDark,
                    onClick = onCyclePlaybackMode,
                )
                CircleControl(
                    icon = R.drawable.ic_player_previous,
                    label = "上一首",
                    buttonSize = 48.dp * compactScale,
                    ink = resolvedInk,
                    isDark = isDark,
                    onClick = onPrevious,
                )
                CircleControl(
                    icon = if (playing) R.drawable.ic_player_pause else R.drawable.ic_player_play,
                    label = if (playing) "暂停" else "播放",
                    buttonSize = 64.dp * compactScale,
                    ink = resolvedInk,
                    isDark = isDark,
                    emphasis = true,
                    onClick = onTogglePlay,
                )
                CircleControl(
                    icon = R.drawable.ic_player_next,
                    label = "下一首",
                    buttonSize = 48.dp * compactScale,
                    ink = resolvedInk,
                    isDark = isDark,
                    onClick = onNext,
                )
                CircleControl(
                    icon = if (queueOpen) R.drawable.ic_player_queue_on else R.drawable.ic_player_queue,
                    label = "播放队列",
                    buttonSize = 44.dp * compactScale,
                    ink = resolvedInk,
                    isDark = isDark,
                    selected = queueOpen,
                    onClick = onOpenQueue,
                )
            }

            // 6. 底部工具条：歌词页 / 加入列表 / 下载 / 更多，等分排布，留安全区 + 4dp
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp, bottom = if (compact) bottomInset + 2.dp else bottomInset + 4.dp)
                    // 小窗里工具行压到 52dp，把图标沉到底边；全屏保持设计稿 76dp
                    .height(if (compact) 52.dp else 76.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    IconCircleButton(
                        icon = if (lyricsActive) R.drawable.ic_player_lyrics_on else R.drawable.ic_player_lyrics,
                        label = "歌词页",
                        // vector 内容约占 viewport 六成，放大后与其他键视觉等高
                        iconSize = 24.dp,
                        buttonSize = 46.dp,
                        tint = resolvedInk,
                        selected = lyricsActive,
                        isDark = isDark,
                        onClick = onOpenLyricPage,
                    )
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    // 收藏移到原本「加入列表」的位置，无圆底背景
                    IconCircleButton(
                        icon = if (liked) R.drawable.ic_player_favorite_on else R.drawable.ic_player_favorite,
                        label = if (liked) "取消收藏" else "收藏",
                        buttonSize = 46.dp,
                        iconSize = 32.dp,
                        tint = resolvedInk,
                        selected = liked,
                        onClick = onLike,
                    )
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    GlyphButton(
                        glyph = CoverGlyph.Download,
                        label = "下载",
                        buttonSize = 46.dp,
                        glyphSize = 20.dp,
                        tint = resolvedInk.copy(alpha = if (downloadEnabled) .92f else .32f),
                        background = Color.Transparent,
                        enabled = downloadEnabled,
                        onClick = onDownload,
                    )
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    GlyphButton(
                        glyph = CoverGlyph.More,
                        label = "更多",
                        buttonSize = 46.dp,
                        glyphSize = 21.dp,
                        tint = resolvedInk,
                        background = Color.Transparent,
                        onClick = onMore,
                    )
                }
            }
        }
    }
}

/** 圆形控制按钮：圆形底 + drawable 图标，内部委托 [PlayerButton] 处理触摸与 tint。 */
@Composable
private fun CircleControl(
    icon: Int,
    label: String,
    buttonSize: Dp,
    ink: Color,
    isDark: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    emphasis: Boolean = false,
    selected: Boolean = false,
) {
    // 控制行按钮不画圆底：只保留图标与命中区域
    Box(
        modifier
            .size(buttonSize)
            .clip(CircleShape)
            .then(if (selected) Modifier.semantics { this.selected = true } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        PlayerButton(
            icon = icon,
            label = label,
            color = ink,
            iconSize = buttonSize * (if (emphasis) .46f else .42f),
            touchSize = buttonSize,
            onClick = onClick,
        )
    }
}

/** drawable 图标按钮，用于收藏、歌词页与更多。 */
@Composable
private fun IconCircleButton(
    icon: Int,
    label: String,
    buttonSize: Dp,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    isDark: Boolean = false,
    /** 图标可视尺寸：与 GlyphButton 的 glyphSize 保持一致，四个工具键才等高 */
    iconSize: androidx.compose.ui.unit.Dp = 21.dp,
) {
    // 无圆底：只保留图标与命中区域
    Box(
        modifier
            .size(buttonSize)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = label
                if (selected) this.selected = true
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(icon),
            contentDescription = null,
            // 与其他工具按钮等高（drawable 自带内边距，这里放大到与 glyph 同级）
            modifier = Modifier.size(iconSize),
            colorFilter = ColorFilter.tint(if (selected) tint else tint.copy(alpha = .90f)),
        )
    }
}

/** 自绘图标按钮，用于 drawable 中缺失的收起 / 全屏 / 评论 / 加入列表 / 下载。 */
@Composable
private fun GlyphButton(
    glyph: CoverGlyph,
    label: String,
    buttonSize: Dp,
    glyphSize: Dp,
    tint: Color,
    background: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Box(
        modifier
            .size(buttonSize)
            .clip(CircleShape)
            .background(background)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        GlyphIcon(glyph = glyph, color = tint, glyphSize = glyphSize)
    }
}

@Composable
private fun GlyphIcon(glyph: CoverGlyph, color: Color, glyphSize: Dp) {
    Canvas(Modifier.size(glyphSize)) {
        val w = size.width
        val h = size.height
        val strokeWidth = (minOf(w, h) * .10f).coerceAtLeast(1.dp.toPx())
        val cap = StrokeCap.Round
        val join = StrokeJoin.Round

        fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
            drawLine(
                color = color,
                start = Offset(w * x1, h * y1),
                end = Offset(w * x2, h * y2),
                strokeWidth = strokeWidth,
                cap = cap,
            )
        }

        when (glyph) {
            CoverGlyph.Collapse -> {
                val chevron = Path().apply {
                    moveTo(w * .28f, h * .40f)
                    lineTo(w * .50f, h * .62f)
                    lineTo(w * .72f, h * .40f)
                }
                drawPath(chevron, color, style = Stroke(strokeWidth, cap = cap, join = join))
            }
            CoverGlyph.Expand -> {
                val inset = .21f
                val len = .19f
                line(.5f - inset, .5f - inset + len, .5f - inset, .5f - inset)
                line(.5f - inset, .5f - inset, .5f - inset + len, .5f - inset)
                line(.5f + inset - len, .5f - inset, .5f + inset, .5f - inset)
                line(.5f + inset, .5f - inset, .5f + inset, .5f - inset + len)
                line(.5f - inset, .5f + inset - len, .5f - inset, .5f + inset)
                line(.5f - inset, .5f + inset, .5f - inset + len, .5f + inset)
                line(.5f + inset - len, .5f + inset, .5f + inset, .5f + inset)
                line(.5f + inset, .5f + inset, .5f + inset, .5f + inset - len)
            }
            CoverGlyph.Comment -> {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * .13f, h * .16f),
                    size = Size(w * .74f, h * .50f),
                    cornerRadius = CornerRadius(w * .20f, h * .20f),
                    style = Stroke(strokeWidth, cap = cap, join = join),
                )
                val tail = Path().apply {
                    moveTo(w * .34f, h * .66f)
                    lineTo(w * .30f, h * .87f)
                    lineTo(w * .53f, h * .66f)
                }
                drawPath(tail, color, style = Stroke(strokeWidth, cap = cap, join = join))
            }
            CoverGlyph.AddToPlaylist -> {
                line(.14f, .30f, .60f, .30f)
                line(.14f, .49f, .60f, .49f)
                line(.14f, .68f, .46f, .68f)
                line(.79f, .34f, .79f, .62f)
                line(.65f, .48f, .93f, .48f)
            }
            CoverGlyph.More -> {
                // 三个圆点，简洁的更多入口（与歌词页一致）
                val dot = w * .085f
                drawCircle(color, dot, Offset(w * .22f, h * .5f))
                drawCircle(color, dot, Offset(w * .5f, h * .5f))
                drawCircle(color, dot, Offset(w * .78f, h * .5f))
            }
            CoverGlyph.Download -> {
                line(.50f, .16f, .50f, .56f)
                val arrow = Path().apply {
                    moveTo(w * .29f, h * .39f)
                    lineTo(w * .50f, h * .60f)
                    lineTo(w * .71f, h * .39f)
                }
                drawPath(arrow, color, style = Stroke(strokeWidth, cap = cap, join = join))
                line(.24f, .83f, .76f, .83f)
            }
        }
    }
}

/** 进度条：复用 [playerScrubGesture]，拖动过程只在本地更新，抬手才回调 onSeek。 */
@Composable
private fun CoverProgressBar(
    fraction: Float,
    enabled: Boolean,
    label: String,
    accent: Color,
    track: Color,
    modifier: Modifier = Modifier,
    onChange: (Float) -> Unit,
    onFinished: () -> Unit,
) {
    var dragging by remember { mutableStateOf(false) }
    Canvas(
        modifier.playerScrubGesture(
            enabled = enabled,
            displayedValue = fraction,
            label = label,
            onDragStateChange = { dragging = it },
            onChange = onChange,
            onFinished = onFinished,
        ),
    ) {
        val thickness = minOf(6.dp.toPx(), size.height * .36f)
        val top = (size.height - thickness) / 2f
        val corner = CornerRadius(thickness / 2f, thickness / 2f)
        drawRoundRect(track, Offset(0f, top), Size(size.width, thickness), corner)
        val fill = (size.width * fraction.coerceIn(0f, 1f)).coerceAtLeast(0f)
        if (fill > .5f) {
            drawRoundRect(
                brush = Brush.horizontalGradient(
                    listOf(accent.copy(alpha = .55f), accent),
                ),
                topLeft = Offset(0f, top),
                size = Size(fill, thickness),
                cornerRadius = corner,
            )
        }
        if (enabled) {
            val thumbRadius = (if (dragging) 7.dp else 5.dp).toPx()
            val maxX = (size.width - thumbRadius).coerceAtLeast(thumbRadius)
            val cx = fill.coerceIn(thumbRadius, maxX)
            val cy = size.height / 2f
            drawCircle(accent.copy(alpha = .20f), radius = thumbRadius * 2.1f, center = Offset(cx, cy))
            drawCircle(accent, radius = thumbRadius, center = Offset(cx, cy))
        }
    }
}

@Composable
private fun QualityPill(text: String, ink: Color) {
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(ink.copy(alpha = .10f))
            .padding(horizontal = 9.dp, vertical = 2.dp),
    ) {
        BasicText(
            text = text,
            style = TextStyle(
                color = ink.copy(alpha = .78f),
                fontSize = 11.sp,
                lineHeight = 13.sp,
                fontWeight = FontWeight.Medium,
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun TimeLabel(text: String, color: Color) {
    BasicText(
        text = text,
        style = TextStyle(
            color = color,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            fontWeight = FontWeight.Medium,
            fontFeatureSettings = "tnum",
        ),
    )
}

private fun toolBackground(ink: Color, isDark: Boolean): Color =
    if (isDark) Color.White.copy(alpha = .06f) else ink.copy(alpha = .05f)

private fun coverModeIcon(mode: Int): Int = when (mode) {
    1 -> R.drawable.ic_player_shuffle
    2 -> R.drawable.ic_player_repeat_one
    HEARTBEAT_PLAYBACK_MODE -> R.drawable.ic_player_heartbeat
    ROAMING_PLAYBACK_MODE -> R.drawable.ic_player_roaming
    else -> R.drawable.ic_player_repeat
}

private fun coverModeLabel(mode: Int): String = when (mode) {
    1 -> "随机播放"
    2 -> "单曲循环"
    HEARTBEAT_PLAYBACK_MODE -> "心动模式"
    ROAMING_PLAYBACK_MODE -> "漫游模式"
    else -> "列表循环"
}

private fun coverTimeText(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L) / 1000L).toInt()
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return if (seconds < 10) "$minutes:0$seconds" else "$minutes:$seconds"
}

private enum class CoverGlyph { Collapse, Expand, Comment, AddToPlaylist, Download, More }

@Composable
private fun CoverScreenPreview() {
    CoverScreen(
        playlistName = "夜行歌单",
        title = "Lemon",
        artist = "米津玄師",
        artwork = "",
        playing = true,
        liked = true,
        positionMs = 73_000L,
        durationMs = 255_000L,
        onCollapse = {},
        onToggleFullscreen = {},
        onSeek = {},
        onLike = {},
        onComment = {},
        onCyclePlaybackMode = {},
        onPrevious = {},
        onTogglePlay = {},
        onNext = {},
        onOpenQueue = {},
        onOpenLyricPage = {},
        onAddToPlaylist = {},
        onDownload = {},
        onMore = {},
        quality = StreamQuality.LOSSLESS,
        playbackMode = 2,
        lyricsActive = false,
        queueOpen = false,
    )
}
