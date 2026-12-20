// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import btm.m.auraplayer.R
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import btm.m.auraplayer.lyrics.LyricLine
import btm.m.auraplayer.lyrics.PlayerLyricView
import top.yukonga.miuix.kmp.basic.Text

/**
 * Full-height lyric page: one 44dp top row plus the lyric canvas, nothing else.
 *
 * The page owns its own background so the fade mask has something to cut into; pass
 * [scrim] = Color.Transparent when the caller already paints the backdrop.
 *
 * @param title current track name, shown in the middle of the top row, single line, 13sp at 70% alpha.
 * @param lines lyric rows in renderer order (milliseconds from track start).
 * @param position playback position in milliseconds.
 * @param isPlaying drives the renderer's playhead extrapolation.
 * @param onCollapse invoked by the left top-row button.
 * @param onToggleFullscreen invoked by the right top-row button.
 * @param ink single colour for title, icons and empty hint, so the page inverts as one.
 * @param scrim page fill; the fade mask erases content instead of covering it, so it never tints the lyrics.
 * @param emptyHint shown centred when [lines] is empty.
 */
@Composable
fun LyricScreen(
    title: String,
    lines: List<LyricLine>,
    position: Long,
    isPlaying: Boolean,
    onCollapse: () -> Unit,
    onToggleFullscreen: () -> Unit,
    /** 歌手名，显示在歌名下方 */
    artist: String = "",
    /** 封面地址，显示在顶栏左侧 */
    artwork: String = "",
    /** 右上角更多按钮（简洁圆形图标） */
    onMore: () -> Unit = {},
    /** 点击歌词行跳转播放进度 */
    onSeek: (Long) -> Unit = {},
    /** 双击歌词行切换播放/暂停 */
    onTogglePlayback: () -> Unit = {},
    /** 在歌词区向左滑时切回封面页（歌词 View 会吃掉水平拖动，这里主动触发） */
    onSwipeToCover: () -> Unit = {},
    /** 点击顶栏左侧小封面时切回封面页（与点歌名一致） */
    onOpenCover: () -> Unit = {},
    /** 本页是否处于激活（可见）状态：为 false 时停止推进歌词，省 CPU */
    active: Boolean = true,
    /** 底部让位：歌词止于进度条上方（0 表示铺到屏幕底） */
    bottomInset: androidx.compose.ui.unit.Dp = androidx.compose.ui.unit.Dp(0f),
    modifier: Modifier = Modifier,
    ink: Color = Color.White,
    scrim: Color = Color.Black,
    translation: Boolean = true,
    pronunciation: Boolean = false,
    textScale: Float = 1f,
    /** 翻译/发音行字号倍率（与主歌词独立） */
    bgTextScale: Float = textScale,
    horizontalPaddingDp: Float = 26f,
    emptyHint: String = "暂无歌词",
    /** 当前行在歌词区域中的垂直位置（0 顶部 / 1 底部） */
    anchorFraction: Float = .35f,
    /** 全局歌词偏移（毫秒），正值提前 */
    offsetMs: Long = 0L,
    /** 歌词主题（沿用播放器设置） */
    lyricTheme: btm.m.auraplayer.playback.LyricTheme = btm.m.auraplayer.playback.LyricTheme.BLUR,
    lyricSmartWrap: Boolean = true,
    /** 左右安全区宽度（dp）：在其中下滑等同封面页下滑（收起播放页），不影响歌词滚动 */
    edgeSafeZoneDp: Float = 24f,
) {
    Box(modifier.fillMaxSize().background(scrim)) {
    Column(Modifier.fillMaxSize()) {
        // 横条是收起入口，位于最顶部居中（图二形态）
        Box(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .height(26.dp),
            contentAlignment = Alignment.Center,
        ) {
            val handleAlpha = if (ink.luminance() > .5f) .24f else .36f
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
                        .background(ink.copy(alpha = handleAlpha)),
                )
            }
        }
        LyricTopRow(
            title = title,
            artist = artist,
            artwork = artwork,
            ink = ink,
            onMore = onMore,
            onOpenCover = onOpenCover,
        )
        // Weighted fill reaches the system navigation area: no navigationBars padding is added here.
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(bottom = bottomInset),
        ) {
            if (lines.isEmpty()) {
                Text(
                    emptyHint,
                    modifier = Modifier.align(Alignment.Center),
                    color = ink.copy(alpha = .55f),
                    fontSize = 20.sp,
                )
            } else {
                AndroidView(
                    factory = { PlayerLyricView(it) },
                    update = {
                        it.lyricTheme(lyricTheme)
                        // 让水平拖动交回父级 Pager（歌词 View 只保留纵向滚动与点击）
                        it.allowParentHorizontalSwipe = true
                        it.edgeSafeZonePx = edgeSafeZoneDp * it.resources.displayMetrics.density
                        it.inkColor(ink.toArgb())
                        it.submit(
                            lines = lines,
                            translation = translation,
                            pronunciation = pronunciation,
                            textScale = textScale,
                            bgTextScale = bgTextScale,
                            horizontalPaddingDp = horizontalPaddingDp,
                            lyricSmartWrap = lyricSmartWrap,
                        )
                        it.anchorFraction(anchorFraction)
                        it.lyricOffset(offsetMs)
                        // 未激活（不在歌词页）时不推进时间，避免后台持续重绘
                        if (active) it.position(position, isPlaying)
                        it.onSeek = onSeek
                        it.onDoubleTap = onTogglePlayback
                        // 完整处于封面页时把歌词 View 设为不可见：停止它的自绘与动画循环，
                        // 只停 position() 仍会按 60fps invalidate
                        it.visibility = if (active) android.view.View.VISIBLE else android.view.View.INVISIBLE
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    }
}

@Composable
private fun LyricTopRow(
    title: String,
    artist: String,
    artwork: String,
    ink: Color,
    onMore: () -> Unit,
    onOpenCover: () -> Unit = {},
) {
    // 与图二一致：左侧小封面 + 歌名/歌手，右侧简洁的圆形更多；不再有收起/全屏按钮
    Row(
        Modifier
            .fillMaxWidth()
            .zIndex(2f)
            .height(56.dp)
            .padding(start = 12.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 封面由播放器旧层绘制（会插值到此处）；这里留同尺寸占位并接管点击，
        // 让点小封面和点歌名一样切回封面页（旧层封面在歌词 View 之下收不到触摸）
        Box(
            Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (artwork.isBlank()) ink.copy(alpha = .12f) else Color.Transparent)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onOpenCover,
                )
                .semantics { contentDescription = "Cover" },
        )
        Column(
            // 歌名/歌手由播放器旧层绘制并带插值，这里只占位保持顶栏高度
            Modifier.weight(1f).padding(start = 10.dp, end = 6.dp)
                .graphicsLayer { alpha = 0f },
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                title,
                color = ink,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (artist.isNotBlank()) {
                Text(
                    artist,
                    color = ink.copy(alpha = .6f),
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        // 横条 26dp 与封面起点 status+28dp 相差 4dp，按钮上移抵消后与封面中心齐平
        Box(
            Modifier
                .offset(y = (-4).dp)
                .size(44.dp)
                .clip(CircleShape)
                .clickable(onClick = onMore)
                .semantics { contentDescription = "更多" },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(R.drawable.ic_player_more),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(ink.copy(alpha = .9f)),
            )
        }
    }
}

private enum class BarGlyph { Collapse, Fullscreen, More }

@Composable
private fun LyricBarButton(
    glyph: BarGlyph,
    tint: Color,
    label: String,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(18.dp)) {
            val s = size.minDimension
            val stroke = s * .16f
            when (glyph) {
                BarGlyph.Collapse -> {
                    drawLine(tint, Offset(s * .22f, s * .38f), Offset(s * .5f, s * .64f), stroke, StrokeCap.Round)
                    drawLine(tint, Offset(s * .5f, s * .64f), Offset(s * .78f, s * .38f), stroke, StrokeCap.Round)
                }
                BarGlyph.More -> {
                    // 三个圆点：简洁的更多入口
                    val dot = s * .11f
                    listOf(.5f).forEach { _ ->
                        drawCircle(tint, dot, Offset(s * .24f, s * .5f))
                        drawCircle(tint, dot, Offset(s * .5f, s * .5f))
                        drawCircle(tint, dot, Offset(s * .76f, s * .5f))
                    }
                }
                BarGlyph.Fullscreen -> {
                    val edge = s * .18f
                    val arm = s * .30f
                    val far = s - edge
                    // Top-left corner.
                    drawLine(tint, Offset(edge, edge + arm), Offset(edge, edge), stroke, StrokeCap.Round)
                    drawLine(tint, Offset(edge, edge), Offset(edge + arm, edge), stroke, StrokeCap.Round)
                    // Top-right corner.
                    drawLine(tint, Offset(far - arm, edge), Offset(far, edge), stroke, StrokeCap.Round)
                    drawLine(tint, Offset(far, edge), Offset(far, edge + arm), stroke, StrokeCap.Round)
                    // Bottom-left corner.
                    drawLine(tint, Offset(edge, far - arm), Offset(edge, far), stroke, StrokeCap.Round)
                    drawLine(tint, Offset(edge, far), Offset(edge + arm, far), stroke, StrokeCap.Round)
                    // Bottom-right corner.
                    drawLine(tint, Offset(far - arm, far), Offset(far, far), stroke, StrokeCap.Round)
                    drawLine(tint, Offset(far, far), Offset(far, far - arm), stroke, StrokeCap.Round)
                }
            }
        }
    }
}

private val previewLyrics: List<LyricLine> = listOf(
    LyricLine("夜色沿着航线落下", "Night falls along the route", 0, 3200, false, IntArray(0), IntArray(0), IntArray(0)),
    LyricLine("把城市留在身后", "Leave the city far behind", 3200, 6400, false, IntArray(0), IntArray(0), IntArray(0)),
    LyricLine("我听见引擎在呼吸", "I hear the engine breathing", 6400, 9600, false, IntArray(0), IntArray(0), IntArray(0)),
    LyricLine("下一站是黎明的边缘", "Next stop, the edge of dawn", 9600, 12800, false, IntArray(0), IntArray(0), IntArray(0)),
)

@Composable
private fun LyricScreenPreview() {
    LyricScreen(
        title = "夜航星",
        lines = previewLyrics,
        position = 8_400L,
        isPlaying = true,
        onCollapse = {},
        onToggleFullscreen = {},
    )
}
