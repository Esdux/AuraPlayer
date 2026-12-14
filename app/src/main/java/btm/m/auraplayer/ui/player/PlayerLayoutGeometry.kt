// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import androidx.compose.animation.core.spring
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal const val PLAYER_MORPH_STIFFNESS = 300f
internal val playerMorphSpring = spring<Float>(.88f, PLAYER_MORPH_STIFFNESS, visibilityThreshold = .0005f)
internal val playerMorphReleaseSpring = spring<Float>(.88f, 320f, visibilityThreshold = .0005f)

/** Ease the start of the drag and reach the collapsed state at the end of the gesture. */
internal fun morphBackProgress(gestureProgress: Float, maxProgress: Float): Float {
    val progress = gestureProgress.coerceIn(0f, 1f)
    val initialSlope = maxProgress.coerceIn(.1f, 1f) / 1.35f
    return progress - (1f - initialSlope) * progress * (1f - progress * progress)
}

/** Compute once for both the cover position and the controls' additional inset. */
internal fun playerCoverInset(width: Dp, coverSize: Dp, outerMargin: Dp): Dp =
    ((width - coverSize) / 2 - outerMargin).coerceAtLeast(0.dp)

/**
 * Compute uniform control column X and width for non-landscape viewports so top rows
 * (title & progress slider) never narrow into a pyramid above wider transport/volume/bottom rows.
 */
internal fun portraitControlColumnRange(width: Dp, outerMargin: Dp): Pair<Dp, Dp> {
    val safeMargin = outerMargin.coerceAtLeast(0.dp)
    val columnWidth = (width - safeMargin * 2).coerceAtLeast(24.dp)
    return safeMargin to columnWidth
}

/** Existing mini-player material recipe; shared with the page blur cap, not a new setting. */
internal fun playerMiniBlurRadius(style: String, blurPercent: Int): Dp =
    (when (style) {
        "liquid_glass" -> 3f
        "harmony_os_floating" -> 18f * .29f
        else -> 18f * .24f
    }).dp * blurPercent / 100f

/** Page content stays sharper than the mini-player glass for the entire reversible morph. */
internal fun playerTransitionBlurRadius(miniBlurRadius: Dp, expansion: Float): Dp =
    miniBlurRadius * .8f * expansion.coerceIn(0f, 1f)

internal fun playerMorphCornerRadius(expansion: Float, miniRadius: Dp, screenRadius: Dp): Dp {
    val progress = expansion.coerceIn(0f, 1f)
    return miniRadius * (1f - progress) + screenRadius * progress
}

internal data class FullscreenPlayerCard(val left: Dp, val top: Dp, val width: Dp, val height: Dp)

/** Landscape 4:3, bottom-centered, with a readable cover area above and bounded tablet width. */
internal fun fullscreenPlayerCard(width: Dp, height: Dp, status: Dp, navigation: Dp): FullscreenPlayerCard {
    val availableHeight = (height - status - navigation - 64.dp).coerceAtLeast(1.dp)
    val cardWidth = minOf((width - 28.dp).coerceAtLeast(1.dp), 520.dp, availableHeight * (4f / 3f))
    val cardHeight = cardWidth * .75f
    return FullscreenPlayerCard((width - cardWidth) / 2, height - navigation - 14.dp - cardHeight, cardWidth, cardHeight)
}

internal fun isLandscapePlayerLayout(width: Dp, height: Dp): Boolean =
    width >= 480.dp && width > height * 1.08f

internal fun isCompactPlayerWindow(width: Dp, height: Dp, isMultiWindow: Boolean): Boolean =
    isMultiWindow || (!isLandscapePlayerLayout(width, height) && (height < 640.dp || width < 330.dp))

internal val TabletPlayerControlGap = 6.dp
internal val TabletPlayerSliderHeight = 24.dp
internal val TabletPlayerTransportHeight = 64.dp
internal val TabletPlayerVolumeHeight = 36.dp
internal val TabletPlayerActionsHeight = 46.dp

internal data class TabletLandscapeControls(val top: Dp, val progressFooterHeight: Dp)

internal data class LandscapePlayerGeometry(
    val leftPaneX: Dp,
    val leftPaneWidth: Dp,
    val rightPaneX: Dp,
    val rightPaneWidth: Dp,
    val usableTop: Dp,
    val usableBottom: Dp,
    val usableHeight: Dp,
    val heroCoverSize: Dp,
    val heroCoverX: Dp,
    val heroCoverY: Dp,
    val lyricsCompactCoverSize: Dp,
    val lyricsCompactCoverX: Dp,
    val lyricsCompactCoverY: Dp,
    val controlStackHeight: Dp,
    val controlStackTop: Dp,
    val controlsScale: Float,
    val tabletControls: TabletLandscapeControls?,
)

internal fun computeLandscapePlayerGeometry(
    width: Dp,
    height: Dp,
    leftInset: Dp,
    topInset: Dp,
    rightInset: Dp,
    bottomInset: Dp,
    showVolume: Boolean,
    tablet: Boolean = false,
    tabletMetadataHeight: Dp = 48.dp,
    tabletProgressFooterHeight: Dp = 24.dp,
): LandscapePlayerGeometry {
    val edgeMargin = maxOf(18.dp, width * 0.032f)
    // 横屏左右留白按整屏对称：挖孔/手势区落在哪一侧，另一侧也留同样宽度。
    // 只按各自 inset 算时，内容会整体偏向没有 inset 的那一侧，看起来「偏左」或「偏右」。
    val sideInset = maxOf(leftInset, rightInset)
    val safeLeft = sideInset + edgeMargin
    val safeRight = width - sideInset - edgeMargin
    val safeWidth = (safeRight - safeLeft).coerceAtLeast(220.dp)
    val paneGap = maxOf(22.dp, safeWidth * 0.045f)
    val leftPaneWidth = ((safeWidth - paneGap) * 0.43f).coerceAtLeast(120.dp)
    val rightPaneX = safeLeft + leftPaneWidth + paneGap
    val rightPaneWidth = (safeRight - rightPaneX).coerceAtLeast(180.dp)
    // 横屏顶部关闭横条已移入状态栏带，内容从状态栏下沿起算，不再为它预留 24dp
    val usableTop = topInset + 6.dp
    val usableBottom = (height - bottomInset - 8.dp).coerceAtLeast(usableTop + 100.dp)
    val usableHeight = (usableBottom - usableTop).coerceAtLeast(100.dp)

    // 横屏封面：在整屏（去掉底部导航条）里纵向居中，同时顶边不压进状态栏带。
    // 做法是让尺寸不超过「状态栏下沿到底边」的对称空间：居中后顶边自然落在状态栏下沿之下，
    // 既不被遮挡也不会因为状态栏带而整体偏下。不受 340dp 上限压制。
    val coverArea = (height - bottomInset).coerceAtLeast(100.dp)
    val coverTopClearance = topInset + 6.dp
    val heroCoverSize = minOf(
        leftPaneWidth * 0.96f,
        (coverArea - coverTopClearance * 2).coerceAtLeast(84.dp),
    ).coerceAtLeast(84.dp)
    // 封面左缘贴安全区左边：封面比左栏窄时若在栏内居中，多出的空隙全落在左侧，
    // 而右栏已贴安全区右边，两侧留白不等，整块内容看起来偏右。
    val heroCoverX = safeLeft
    // 整屏纵向居中：在「扣掉底部导航条」的区域里居中会让封面明显偏上。
    // 尺寸上限已保证顶边不压状态栏、底边不压导航条。
    val heroCoverY = ((height - heroCoverSize) / 2).coerceAtLeast(coverTopClearance)

    val baseControlHeight = if (showVolume) 276.dp else 234.dp
    val controlsScale = (usableHeight.value / baseControlHeight.value).coerceIn(0.76f, 1.04f)
    val controlStackHeight = minOf(usableHeight, (baseControlHeight * controlsScale).coerceAtLeast(168.dp))
    val controlStackTop = usableTop + (usableHeight - controlStackHeight) / 2

    val volumeWithGap = if (showVolume) TabletPlayerVolumeHeight + TabletPlayerControlGap else 0.dp
    val tabletControlsTop = usableBottom - TabletPlayerActionsHeight - TabletPlayerControlGap * 2 -
        volumeWithGap - TabletPlayerTransportHeight - tabletProgressFooterHeight - TabletPlayerSliderHeight
    val tabletCoverTop = usableTop + 8.dp
    val tabletCoverBand = tabletControlsTop - TabletPlayerControlGap - tabletMetadataHeight - 10.dp - tabletCoverTop
    val tabletCoverSize = minOf(
        tabletCoverBand,
        leftPaneWidth * .62f,
        leftPaneWidth - (CoverThemeHeaderTouchHeight + 16.dp) * 2,
        300.dp,
    )
    val tabletControls = if (tablet && tabletCoverSize >= 96.dp) {
        TabletLandscapeControls(tabletControlsTop, tabletProgressFooterHeight)
    } else {
        null
    }
    val lyricsCompactCoverSize = if (tabletControls != null) tabletCoverSize else
        minOf(usableHeight * 0.36f, leftPaneWidth * 0.40f, 128.dp).coerceAtLeast(64.dp)
    val lyricsCompactCoverX = if (tabletControls != null) safeLeft + (leftPaneWidth - tabletCoverSize) / 2 else safeLeft
    val lyricsCompactCoverY = if (tabletControls != null) tabletCoverTop + (tabletCoverBand - tabletCoverSize) / 2 else usableTop + 6.dp

    return LandscapePlayerGeometry(
        leftPaneX = safeLeft,
        leftPaneWidth = leftPaneWidth,
        rightPaneX = rightPaneX,
        rightPaneWidth = rightPaneWidth,
        usableTop = usableTop,
        usableBottom = usableBottom,
        usableHeight = usableHeight,
        heroCoverSize = heroCoverSize,
        heroCoverX = heroCoverX,
        heroCoverY = heroCoverY,
        lyricsCompactCoverSize = lyricsCompactCoverSize,
        lyricsCompactCoverX = lyricsCompactCoverX,
        lyricsCompactCoverY = lyricsCompactCoverY,
        controlStackHeight = controlStackHeight,
        controlStackTop = controlStackTop,
        controlsScale = controlsScale,
        tabletControls = tabletControls,
    )
}

internal data class ImmersiveCoverGeometry(
    val coverX: Dp,
    val coverY: Dp,
    val coverWidth: Dp,
    val coverHeight: Dp,
    val titleY: Dp,
    val seekY: Dp,
)

internal fun computeImmersiveCoverGeometry(
    width: Dp,
    height: Dp,
    statusTop: Dp,
    seekCeiling: Dp,
    titleToSeek: Dp,
    compactWindow: Boolean,
): ImmersiveCoverGeometry {
    val targetSeek = height * (if (compactWindow) 0.575f else 0.625f)
    val minTitleY = statusTop + (if (compactWindow) 44.dp else 64.dp)
    val minSeekY = minTitleY + titleToSeek
    val seekY = if (seekCeiling <= minSeekY) {
        seekCeiling.coerceAtLeast(statusTop + titleToSeek + 12.dp)
    } else {
        targetSeek.coerceIn(minSeekY, seekCeiling)
    }
    val titleY = (seekY - titleToSeek).coerceAtLeast(statusTop + 28.dp)
    val coverHeight = (seekY + 12.dp).coerceIn(height * 0.46f, height * 0.69f)
    return ImmersiveCoverGeometry(
        coverX = 0.dp,
        coverY = 0.dp,
        coverWidth = width.coerceAtLeast(1.dp),
        coverHeight = coverHeight.coerceAtLeast(1.dp),
        titleY = titleY,
        seekY = seekY,
    )
}

internal fun computeLandscapeImmersiveCoverGeometry(
    width: Dp,
    height: Dp,
    rightPaneX: Dp,
    leftPaneWidth: Dp,
): ImmersiveCoverGeometry = ImmersiveCoverGeometry(
    coverX = 0.dp,
    coverY = 0.dp,
    coverWidth = (rightPaneX + 24.dp).coerceIn(
        (leftPaneWidth + 24.dp).coerceAtLeast(1.dp),
        maxOf(width * 0.60f, (leftPaneWidth + 24.dp).coerceAtLeast(1.dp)),
    ),
    coverHeight = height.coerceAtLeast(1.dp),
    titleY = 0.dp,
    seekY = 0.dp,
)
