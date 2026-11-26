// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 播放队列的竖向band（播放页中部固定范围）。
 *
 * 用户红线：从顶栏（专辑名 + 收起横条）下方开始，到进度条上方结束，不覆盖底部控制条。
 * 只接收 Dp，不引用 [FullPlayerMetrics]（同文件 private 类），调用方负责算参数。
 */
internal data class PlayerQueueBand(
    val top: Dp,
    val bottom: Dp,
) {
    val height: Dp get() = (bottom - top).coerceAtLeast(MinHeight)
}

private val MinHeight = 120.dp
internal val PlayerQueueBandTopRadius = 24.dp
internal val PlayerQueueBandBottomGap = 8.dp
internal val PlayerQueueBandBottomChrome = 196.dp

/** 顶栏下方：专辑名 28dp + 收起横条 26dp，与歌词页小封面位置取更靠下者。 */
internal fun playerQueueBandTop(effectiveStatus: Dp, smallY: Dp, small: Dp): Dp =
    maxOf(effectiveStatus + 28.dp + 26.dp, smallY + small + 8.dp)

/** 进度条上方：m.seekY - 8dp，再用底部控制条高度兜底，保证不遮挡控制。 */
internal fun playerQueueBandBottom(seekY: Dp, screenH: Dp, bottomInset: Dp): Dp =
    minOf(seekY - PlayerQueueBandBottomGap, screenH - bottomInset - PlayerQueueBandBottomChrome)

/**
 * 队列面板外框：圆角 + 轻微背景 + 淡入，内容由 slot 提供（[PlayerQueue] 是同文件 private，
 * 无法在此直接调用）。
 */
@Composable
internal fun PlayerQueueBandFrame(
    top: Dp,
    bottom: Dp,
    sideMargin: Dp,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val surface = LocalPlayerSurfaceStyle.current
    val shape = RoundedCornerShape(PlayerQueueBandTopRadius)
    val panel = if (surface.isDark) Color.White.copy(alpha = .07f) else Color.Black.copy(alpha = .05f)
    val appear = remember { Animatable(0f) }
    LaunchedEffect(Unit) { appear.animateTo(1f, tween(240, easing = FastOutSlowInEasing)) }
    val bandHeight = (bottom - top).coerceAtLeast(MinHeight)
    Box(
        modifier
            .fillMaxSize()
            .padding(start = sideMargin, end = sideMargin),
        contentAlignment = Alignment.TopStart,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .offset(y = top)
                .height(bandHeight)
                .graphicsLayer { alpha = appear.value }
                .clip(shape)
                .background(panel)
                .padding(horizontal = 2.dp, vertical = 6.dp),
        ) { content() }
    }
}
