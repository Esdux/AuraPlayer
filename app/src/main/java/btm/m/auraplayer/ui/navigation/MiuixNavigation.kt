// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.navigation

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastCoerceIn
import androidx.compose.ui.util.fastRoundToInt
import androidx.compose.ui.util.lerp
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import btm.m.auraplayer.ui.LocalAdvancedMaterialEnabled
import btm.m.auraplayer.ui.SEARCH_BUTTON_MATERIAL_END
import btm.m.auraplayer.ui.SearchEntrySurface
import btm.m.auraplayer.ui.SeamlessEntry
import btm.m.auraplayer.ui.auraTabImageVector
import btm.m.auraplayer.ui.drawLiquidGlassBackdrop
import btm.m.auraplayer.ui.player.playerMorphCornerRadius
import btm.m.auraplayer.ui.rememberBottomScreenCornerRadius
import btm.m.auraplayer.ui.searchMorphBounds
import btm.m.auraplayer.ui.tr
import com.kyant.backdrop.Backdrop as KyantBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign
import top.yukonga.miuix.kmp.basic.FloatingNavigationBar
import top.yukonga.miuix.kmp.basic.FloatingNavigationBarItem
import top.yukonga.miuix.kmp.basic.FloatingToolbarDefaults
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.NavigationBarDefaults
import top.yukonga.miuix.kmp.basic.NavigationRail
import top.yukonga.miuix.kmp.basic.NavigationRailItem
import top.yukonga.miuix.kmp.basic.NavigationRailState
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurDefaults
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.CloudFill
import top.yukonga.miuix.kmp.icon.symbol.MiHome
import top.yukonga.miuix.kmp.icon.symbol.Music1
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationBarDefaults
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.Sidebar
import top.yukonga.miuix.kmp.icon.symbol.SidebarCollapse
import top.yukonga.miuix.kmp.material.GlassEdgeStrokes
import top.yukonga.miuix.kmp.material.GlassShadows
import top.yukonga.miuix.kmp.material.edgeStroke
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 窄/宽窗口判定（page-shell 模板判据，自建辅助函数，不是库常量）。
 * 只有宽窗口才允许把底栏切成侧栏。
 */
internal fun isWideNavigationWindow(widthDp: Int, heightDp: Int): Boolean {
    val ratio = heightDp.toFloat() / widthDp.coerceAtLeast(1).toFloat()
    return widthDp >= 840 || (widthDp >= 600 && ratio < 1.2f)
}

/** Miuix 符号图标：按底栏 tab 序号取，图标逐个从 icon.symbol 导入。 */
internal fun miuixTabIcon(tabId: Int): ImageVector = when (tabId) {
    0 -> MiuixIcons.Symbol.MiHome.toImageVector(weight = SymbolWeights.Regular)
    1 -> MiuixIcons.Symbol.CloudFill.toImageVector(weight = SymbolWeights.Regular)
    else -> MiuixIcons.Symbol.Music1.toImageVector(weight = SymbolWeights.Regular)
}

/** 悬浮底栏：FloatingNavigationBar + FloatingNavigationBarItem，有 backdrop 时模糊并加边缘高光。 */
@Composable
internal fun MiuixFloatingNavigation(
    tabIds: List<Int>,
    labels: List<String>,
    selectedIndex: Int,
    backdrop: Backdrop?,
    accent: Color,
    modifier: Modifier = Modifier,
    onSelect: (Int) -> Unit,
) {
    val shape = RoundedCornerShape(FloatingToolbarDefaults.CornerRadius)
    val surfaceContainer = MiuixTheme.colorScheme.surfaceContainer
    val isLight = MiuixTheme.colorScheme.surface.luminance() >= 0.5f
    val material = if (backdrop != null) {
        Modifier.textureBlur(
            backdrop = backdrop,
            shape = shape,
            blurRadius = 25f,
            noiseCoefficient = 0f,
            colors = BlurDefaults.blurColors(listOf(BlendColorEntry(surfaceContainer.copy(alpha = .4f)))),
        )
    } else {
        Modifier
    }
    val stroke = if (isLight) GlassEdgeStrokes.MiddleLight else GlassEdgeStrokes.MiddleDark
    FloatingNavigationBar(
        modifier = modifier.then(material).edgeStroke(shape = shape, stroke = stroke),
        color = if (backdrop != null) Color.Transparent else surfaceContainer,
        cornerRadius = FloatingToolbarDefaults.CornerRadius,
        defaultWindowInsetsPadding = false,
    ) {
        tabIds.forEachIndexed { index, id ->
            FloatingNavigationBarItem(
                selected = index == selectedIndex,
                onClick = { onSelect(index) },
                icon = miuixTabIcon(id),
                label = labels.getOrElse(index) { "" },
                colors = NavigationBarDefaults.navigationBarItemColors(
                    unselectedContentColor = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    selectedContentColor = accent,
                ),
            )
        }
    }
}

private val miuixEmptyIcon = ImageVector.Builder("MiuixEmpty", 24.dp, 24.dp, 24f, 24f).build()

/**
 * Miuix 官方样式悬浮底栏：GlassNavigationBar（图标+文字、选中指示胶囊），末尾内置搜索项。
 * 宽度由外层约束决定；竖屏铺满底栏区域，不再额外挂独立搜索圆钮。
 */
@Composable
internal fun MiuixOfficialFloatingNavigation(
    tabIds: List<Int>,
    labels: List<String>,
    selectedIndex: Int,
    labelMode: LabelMode,
    backdrop: Backdrop?,
    accent: Color,
    modifier: Modifier = Modifier,
    height: Dp = 56.dp,
    onSelect: (Int) -> Unit,
    onSearch: () -> Unit,
) {
    val searchLabel = tr("category_search_title", "搜索")
    val items = remember(tabIds, labels, labelMode, searchLabel) {
        tabIds.mapIndexed { index, id ->
            val label = labels.getOrElse(index) { "" }
            GlassNavigationItem(
                icon = if (labelMode == LabelMode.TEXT_ONLY) miuixEmptyIcon else auraTabImageVector(id),
                label = label.takeUnless { labelMode == LabelMode.ICON_ONLY },
                contentDescription = label,
            )
        } + GlassNavigationItem(
            icon = if (labelMode == LabelMode.TEXT_ONLY) miuixEmptyIcon else appleMusicTabIcon(4),
            label = searchLabel.takeUnless { labelMode == LabelMode.ICON_ONLY },
            contentDescription = searchLabel,
        )
    }
    val tabCount = tabIds.size
    GlassNavigationBar(
        items = items,
        selectedIndex = selectedIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0)),
        onSelect = { index -> if (index >= tabCount) onSearch() else onSelect(index) },
        backdrop = backdrop,
        modifier = modifier,
        defaultWindowInsetsPadding = false,
        height = height,
        selectedColor = accent,
        shadow = GlassShadows.Float.takeIf { backdrop != null },
    )
}

/**
 * Miuix 官方样式宽窗口顶栏：居中玻璃胶囊（侧栏开关 + 文字标签），右侧独立搜索圆钮。
 * 搜索圆钮复用 SearchEntrySurface，保持与搜索页的 morph 过渡。
 */
@Composable
internal fun MiuixTopNavigationBar(
    labels: List<String>,
    selectedIndex: Int,
    backdrop: KyantBackdrop,
    navigationBackdrop: Backdrop?,
    style: String,
    accent: Color,
    searchEntry: SeamlessEntry?,
    searchExitProgress: Float,
    searchChromeVisibility: (() -> Float)?,
    hideSearchDetailsChrome: Boolean,
    onSearchButtonPositioned: ((Rect) -> Unit)?,
    onSelect: (Int) -> Unit,
    onSidebarToggle: () -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(50)
    val surfaceContainer = MiuixTheme.colorScheme.surfaceContainer
    val isLight = MiuixTheme.colorScheme.surface.luminance() >= 0.5f
    val contentColor = MiuixTheme.colorScheme.onSurface
    val barHeight = 46.dp
    fun navProgress(): Float {
        if (hideSearchDetailsChrome) return 1f
        return searchChromeVisibility?.let { 1f - it() } ?: searchExitProgress
    }
    val blur = if (navigationBackdrop != null) {
        Modifier.textureBlur(
            backdrop = navigationBackdrop,
            shape = shape,
            blurRadius = 25f,
            noiseCoefficient = 0f,
            colors = BlurDefaults.blurColors(listOf(BlendColorEntry(surfaceContainer.copy(alpha = .4f)))),
        )
    } else Modifier
    val fill = if (navigationBackdrop != null) Modifier else Modifier.background(surfaceContainer, shape)
    val stroke = if (isLight) GlassEdgeStrokes.MiddleLight else GlassEdgeStrokes.MiddleDark
    Row(
        modifier = modifier.windowInsetsPadding(WindowInsets.statusBars).padding(top = 5.dp).height(barHeight),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .height(barHeight)
                .graphicsLayer {
                    val exit = navProgress()
                    alpha = 1f - exit
                    translationY = -exit * 18.dp.toPx()
                }
                .then(fill)
                .then(blur)
                .edgeStroke(shape = shape, stroke = stroke)
                .clip(shape)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onSidebarToggle, modifier = Modifier.size(40.dp)) {
                Image(
                    imageVector = MiuixIcons.Symbol.Sidebar.toImageVector(weight = SymbolWeights.Regular),
                    contentDescription = tr("nav_rail", "切换到侧栏"),
                    modifier = Modifier.size(22.dp),
                    colorFilter = ColorFilter.tint(contentColor),
                )
            }
            var labelsWindow by remember { mutableStateOf<Rect?>(null) }
            val labelWindowBounds = remember { mutableStateMapOf<Int, Rect>() }
            val indicatorX = remember { Animatable(0f) }
            val indicatorW = remember { Animatable(0f) }
            Box(
                Modifier
                    .height(34.dp)
                    .onGloballyPositioned { labelsWindow = it.boundsInWindow() }
                    .drawBehind {
                        val width = indicatorW.value
                        if (width > 0f) {
                            drawRoundRect(
                                color = accent.copy(alpha = .18f),
                                topLeft = Offset(indicatorX.value, 0f),
                                size = Size(width, size.height),
                                cornerRadius = CornerRadius(size.height / 2f),
                            )
                        }
                    },
            ) {
                val selectedWindow = labelWindowBounds[selectedIndex]
                val origin = labelsWindow
                val target = if (selectedWindow != null && origin != null) {
                    Rect(selectedWindow.left - origin.left, 0f, selectedWindow.right - origin.left, origin.height)
                } else null
                LaunchedEffect(target) {
                    if (target != null) {
                        if (indicatorW.value <= 0f) {
                            indicatorX.snapTo(target.left)
                            indicatorW.snapTo(target.width)
                        } else {
                            coroutineScope {
                                launch { indicatorX.animateTo(target.left, tween(160, easing = FastOutSlowInEasing)) }
                                launch { indicatorW.animateTo(target.width, tween(160, easing = FastOutSlowInEasing)) }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxHeight(), verticalAlignment = Alignment.CenterVertically) {
                    labels.forEachIndexed { index, label ->
                        val selected = index == selectedIndex
                        val textColor by animateColorAsState(
                            targetValue = if (selected) accent else contentColor,
                            animationSpec = tween(140, easing = FastOutSlowInEasing),
                            label = "topTabTextColor",
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .onGloballyPositioned { labelWindowBounds[index] = it.boundsInWindow() }
                                .clip(shape)
                                .clickable(interactionSource = null, indication = null, role = Role.Tab) { onSelect(index) }
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = label,
                                style = TextStyle(
                                    color = textColor,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        var buttonBounds by remember { mutableStateOf<Rect?>(null) }
        Box(
            modifier = Modifier.size(barHeight).onGloballyPositioned {
                val bounds = it.boundsInWindow(clipBounds = false)
                buttonBounds = bounds
                onSearchButtonPositioned?.invoke(bounds)
            },
        ) {
            val expansion = searchEntry?.progress?.value?.coerceIn(0f, 1f) ?: 0f
            if (!hideSearchDetailsChrome && expansion < SEARCH_BUTTON_MATERIAL_END) {
                val screenCorner = rememberBottomScreenCornerRadius(0.dp)
                val radius = playerMorphCornerRadius(expansion, barHeight / 2, screenCorner)
                val morph = if (searchEntry != null) Modifier.layout { measurable, constraints ->
                    val bounds = searchEntry.searchMorphBounds(expansion)
                    val anchor = buttonBounds ?: searchEntry.initialBounds
                    val width = bounds.width.roundToInt().coerceAtLeast(1)
                    val height = bounds.height.roundToInt().coerceAtLeast(1)
                    val surface = measurable.measure(Constraints.fixed(width, height))
                    layout(constraints.maxWidth, constraints.maxHeight) {
                        surface.place((bounds.left - anchor.left).roundToInt(), (bounds.top - anchor.top).roundToInt())
                    }
                } else Modifier
                SearchEntrySurface(
                    backdrop, navigationBackdrop, style, radius, expansion,
                    modifier = Modifier.matchParentSize().graphicsLayer {
                        val exit = if (searchEntry == null) searchExitProgress else 0f
                        alpha = 1f - exit
                        translationY = -exit * 18.dp.toPx()
                        val blur = exit * 10.dp.toPx()
                        renderEffect = if (blur > .01f) BlurEffect(blur, blur, TileMode.Clamp) else null
                    }.then(morph),
                    onClick = onSearch.takeIf { searchEntry == null && searchExitProgress < .01f },
                )
            }
        }
    }
}

/**
 * 宽窗口悬浮侧栏：Miuix 玻璃圆角悬浮面板（不贴边、不占满高度），
 * 顶部是「切回顶栏」的开关，下面是标签与图标项，底部有分隔线和搜索项。
 * 面板由外层 [androidx.compose.ui.Alignment.TopStart] 对齐，自带状态栏与左边距。
 */
@Composable
internal fun MiuixNavigationRail(
    tabIds: List<Int>,
    labels: List<String>,
    selectedIndex: Int,
    backdrop: Backdrop?,
    accent: Color,
    modifier: Modifier = Modifier,
    onSelect: (Int) -> Unit,
    onSwitchToBar: () -> Unit,
    onSearch: () -> Unit,
    onSearchButtonPositioned: ((Rect) -> Unit)? = null,
) {
    val shape = RoundedCornerShape(26.dp)
    val surfaceContainer = MiuixTheme.colorScheme.surfaceContainer
    val isLight = MiuixTheme.colorScheme.surface.luminance() >= .5f
    val contentColor = MiuixTheme.colorScheme.onSurface
    val blur = if (backdrop != null) {
        Modifier.textureBlur(
            backdrop = backdrop,
            shape = shape,
            blurRadius = 25f,
            noiseCoefficient = 0f,
            colors = BlurDefaults.blurColors(listOf(BlendColorEntry(surfaceContainer.copy(alpha = .72f)))),
        )
    } else Modifier
    val fill = if (backdrop != null) Modifier else Modifier.background(surfaceContainer.copy(alpha = .94f), shape)
    val stroke = if (isLight) GlassEdgeStrokes.MiddleLight else GlassEdgeStrokes.MiddleDark
    Column(
        modifier = modifier
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(start = 16.dp, top = 12.dp)
            .width(232.dp)
            .then(fill)
            .then(blur)
            .edgeStroke(shape = shape, stroke = stroke)
            .clip(shape)
            .padding(horizontal = 10.dp, vertical = 12.dp),
    ) {
        Box(Modifier.fillMaxWidth().height(40.dp), contentAlignment = Alignment.CenterStart) {
            IconButton(onClick = onSwitchToBar, modifier = Modifier.size(40.dp)) {
                Image(
                    imageVector = MiuixIcons.Symbol.SidebarCollapse.toImageVector(weight = SymbolWeights.Regular),
                    contentDescription = tr("nav_rail_to_bar", "切换到底栏"),
                    modifier = Modifier.size(22.dp),
                    colorFilter = ColorFilter.tint(contentColor),
                )
            }
        }
        tabIds.forEachIndexed { index, id ->
            val selected = index == selectedIndex
            Row(
                modifier = Modifier
                    .padding(top = 4.dp)
                    .fillMaxWidth()
                    .height(46.dp)
                    .clip(RoundedCornerShape(23.dp))
                    .background(if (selected) accent.copy(alpha = .16f) else Color.Transparent)
                    .clickable(interactionSource = null, indication = null, role = Role.Tab) { onSelect(index) }
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Image(
                    imageVector = miuixTabIcon(id),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    colorFilter = ColorFilter.tint(if (selected) accent else contentColor),
                )
                BasicText(
                    text = labels.getOrElse(index) { "" },
                    style = TextStyle(
                        color = if (selected) accent else contentColor,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(
            Modifier
                .padding(horizontal = 8.dp, vertical = 10.dp)
                .fillMaxWidth()
                .height(1.dp)
                .background(contentColor.copy(alpha = .12f)),
        )
        val searchLabel = tr("category_search_title", "搜索")
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
                .onGloballyPositioned { onSearchButtonPositioned?.invoke(it.boundsInWindow(clipBounds = false)) }
                .clip(RoundedCornerShape(23.dp))
                .clickable(interactionSource = null, indication = null, role = Role.Tab) { onSearch() }
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Image(
                imageVector = MiuixIcons.Symbol.Search.toImageVector(weight = SymbolWeights.Regular),
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                colorFilter = ColorFilter.tint(contentColor),
            )
            BasicText(
                text = searchLabel,
                style = TextStyle(color = contentColor, fontSize = 15.sp, fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private val LocalHalcyonTabScale = staticCompositionLocalOf { { 1f } }
private val LocalHalcyonContentColor = staticCompositionLocalOf { Color.Black }

@Composable
private fun HalcyonTabBody(tabId: Int, label: String) {
    val color = LocalHalcyonContentColor.current
    Column(
        verticalArrangement = Arrangement.spacedBy(0.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            imageVector = miuixTabIcon(tabId),
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            colorFilter = ColorFilter.tint(color),
        )
        BasicText(
            text = label,
            style = TextStyle(color = color, fontSize = 10.sp, fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun RowScope.HalcyonTabItem(tabId: Int, label: String, onClick: () -> Unit) {
    val scale = LocalHalcyonTabScale.current
    Column(
        modifier = Modifier
            .clip(CircleShape)
            .clickable(interactionSource = null, indication = null, role = Role.Tab, onClick = onClick)
            .fillMaxHeight()
            .weight(1f)
            .graphicsLayer {
                scaleX = scale()
                scaleY = scale()
            },
        verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        HalcyonTabBody(tabId, label)
    }
}

/**
 * Halcyon 式悬浮底栏：Miuix 配色 + 液体玻璃表面 + 可拖动的滑动指示器。
 * 交互沿用工程已有的 DampedDragAnimation / InteractiveHighlight。
 */
@Composable
internal fun HalcyonFloatingNavigation(
    tabIds: List<Int>,
    labels: List<String>,
    selectedIndex: Int,
    backdrop: KyantBackdrop,
    accent: Color,
    modifier: Modifier = Modifier,
    height: Dp = 56.dp,
    onSelect: (Int) -> Unit,
) {
    val tabsCount = tabIds.size.coerceAtLeast(1)
    val shape = RoundedCornerShape(height / 2)
    val isLight = MiuixTheme.colorScheme.surface.luminance() >= .5f
    val containerColor = MiuixTheme.colorScheme.surfaceContainer.copy(alpha = .4f)
    val contentColor = MiuixTheme.colorScheme.onSurface
    val advanced = LocalAdvancedMaterialEnabled.current && isRuntimeShaderSupported()
    val tabsBackdrop = rememberLayerBackdrop()
    val materialBackdrop = rememberLayerBackdrop()
    val animationScope = rememberCoroutineScope()
    val density = LocalDensity.current
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val currentOnSelect by rememberUpdatedState(onSelect)
    val currentSelectedIndex by rememberUpdatedState(selectedIndex)
    BoxWithConstraints(modifier.height(height), contentAlignment = Alignment.CenterStart) {
        val innerPadding = 4.dp
        val innerHeight = height - innerPadding * 2
        val tabWidth = with(density) {
            ((constraints.maxWidth.toFloat() - innerPadding.toPx() * 2f).coerceAtLeast(1f)) / tabsCount
        }
        val offsetAnimation = remember { Animatable(0f) }
        val offsetSpring = remember { spring(1f, 300f, .5f) }
        val panelOffset by remember(density, constraints.maxWidth) {
            derivedStateOf {
                val fraction = (offsetAnimation.value / constraints.maxWidth.coerceAtLeast(1)).fastCoerceIn(-1f, 1f)
                with(density) { 4.dp.toPx() * fraction.sign * EaseOut.transform(abs(fraction)) }
            }
        }
        val dragAnimation = remember(animationScope, tabsCount, tabWidth, isLtr) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = selectedIndex.toFloat(),
                valueRange = 0f..(tabsCount - 1).toFloat(),
                visibilityThreshold = .001f,
                initialScale = 1f,
                pressedScale = 78f / 56f,
                onDragStopped = {
                    val target = targetValue.fastRoundToInt().fastCoerceIn(0, tabsCount - 1)
                    if (target != currentSelectedIndex) currentOnSelect(target)
                    animateToValue(target.toFloat())
                    animationScope.launch { offsetAnimation.animateTo(0f, offsetSpring) }
                },
                onDrag = { _, amount ->
                    updateValue((targetValue + amount.x / tabWidth * if (isLtr) 1f else -1f)
                        .fastCoerceIn(0f, (tabsCount - 1).toFloat()))
                    animationScope.launch { offsetAnimation.snapTo(offsetAnimation.value + amount.x) }
                },
                awaitTargetBeforeRelease = false,
                followFingerImmediately = true,
                onTap = { size, position ->
                    val slotWidth = size.width.toFloat() / tabsCount.coerceAtLeast(1)
                    if (slotWidth > 0f) {
                        val target = (position.x / slotWidth).toInt().fastCoerceIn(0, tabsCount - 1)
                        if (target != currentSelectedIndex) {
                            animateToValue(target.toFloat())
                            currentOnSelect(target)
                        }
                    }
                },
                onDragCancelled = { animateToValue(currentSelectedIndex.toFloat()) },
                trackDirectVelocity = true,
            )
        }
        LaunchedEffect(dragAnimation, selectedIndex) {
            if (dragAnimation.targetValue != selectedIndex.toFloat()) {
                dragAnimation.animateToValue(selectedIndex.toFloat())
            }
        }
        val interactiveHighlight = remember(animationScope, isLtr, tabWidth) {
            InteractiveHighlight(animationScope) { size, _ ->
                Offset(
                    if (isLtr) (dragAnimation.value + .5f) * tabWidth + panelOffset
                    else size.width - (dragAnimation.value + .5f) * tabWidth + panelOffset,
                    size.height / 2f,
                )
            }
        }
        CompositionLocalProvider(LocalHalcyonContentColor provides contentColor) {
            Row(
                modifier = Modifier
                    .graphicsLayer { translationX = panelOffset }
                    .then(
                        if (advanced) {
                            Modifier.drawLiquidGlassBackdrop(
                                backdrop = backdrop,
                                followAppGlassMaterial = false,
                                useMochi = false,
                                shape = { shape },
                                exportedBackdrop = materialBackdrop,
                                effects = {
                                    vibrancy()
                                    blur(4.dp.toPx())
                                    lens(24.dp.toPx(), 24.dp.toPx(), chromaticAberration = true)
                                },
                                highlight = { Highlight.Default.copy(alpha = if (isLight) .9f else .7f) },
                                shadow = { Shadow.Default.copy(radius = 10.dp, alpha = if (isLight) .1f else .2f) },
                                layerBlock = {
                                    val progress = dragAnimation.pressProgress
                                    val scale = lerp(1f, 1f + 16.dp.toPx() / size.width.coerceAtLeast(1f), progress)
                                    scaleX = scale
                                    scaleY = scale
                                },
                                onDrawSurface = { drawRect(containerColor) },
                            )
                        } else {
                            Modifier
                                .shadow(6.dp, shape, clip = false)
                                .clip(shape)
                                .background(containerColor, shape)
                        }
                    )
                    .then(interactiveHighlight.modifier)
                    .then(interactiveHighlight.gestureModifier)
                    .then(dragAnimation.modifier)
                    .height(height)
                    .fillMaxWidth()
                    .padding(innerPadding),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabIds.forEachIndexed { index, id ->
                    HalcyonTabItem(tabId = id, label = labels.getOrElse(index) { "" }) {
                        if (index != currentSelectedIndex) currentOnSelect(index)
                    }
                }
            }
        }
        if (advanced) {
            CompositionLocalProvider(
                LocalHalcyonTabScale provides { lerp(1f, 1.2f, dragAnimation.pressProgress) },
                LocalHalcyonContentColor provides contentColor,
            ) {
                Row(
                    Modifier
                        .clearAndSetSemantics { }
                        .alpha(0f)
                        .layerBackdrop(tabsBackdrop)
                        .graphicsLayer { translationX = panelOffset }
                        .height(innerHeight)
                        .fillMaxWidth()
                        .padding(horizontal = innerPadding)
                        .graphicsLayer(colorFilter = ColorFilter.tint(accent)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val scale = LocalHalcyonTabScale.current
                    tabIds.forEachIndexed { index, id ->
                        Column(
                            modifier = Modifier
                                .fillMaxHeight()
                                .weight(1f)
                                .graphicsLayer {
                                    scaleX = scale()
                                    scaleY = scale()
                                },
                            verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            HalcyonTabBody(id, labels.getOrElse(index) { "" })
                        }
                    }
                }
            }
            Box(
                Modifier
                    .padding(horizontal = innerPadding)
                    .graphicsLayer {
                        translationX = if (isLtr) {
                            dragAnimation.value * tabWidth + panelOffset
                        } else {
                            size.width - (dragAnimation.value + 1f) * tabWidth + panelOffset
                        }
                    }
                    .then(interactiveHighlight.gestureModifier)
                    .drawLiquidGlassBackdrop(
                        backdrop = rememberCombinedBackdrop(materialBackdrop, tabsBackdrop),
                        followAppGlassMaterial = false,
                        useMochi = false,
                        shape = { shape },
                        effects = {
                            val progress = dragAnimation.pressProgress
                            lens(10.dp.toPx() * progress, 14.dp.toPx() * progress, chromaticAberration = true)
                        },
                        highlight = { Highlight.Default.copy(alpha = dragAnimation.pressProgress) },
                        shadow = { Shadow(alpha = dragAnimation.pressProgress) },
                        innerShadow = {
                            val progress = dragAnimation.pressProgress
                            InnerShadow(radius = 8.dp * progress, alpha = progress)
                        },
                        layerBlock = {
                            scaleX = dragAnimation.scaleX
                            scaleY = dragAnimation.scaleY
                            val velocity = dragAnimation.velocity / 10f
                            scaleX /= 1f - (velocity * .75f).fastCoerceIn(-.2f, .2f)
                            scaleY *= 1f - (velocity * .25f).fastCoerceIn(-.2f, .2f)
                        },
                        onDrawSurface = {
                            val progress = dragAnimation.pressProgress
                            drawRect(
                                if (isLight) Color.Black.copy(alpha = .1f) else Color.White.copy(alpha = .1f),
                                alpha = 1f - progress,
                            )
                            drawRect(Color.Black.copy(alpha = .03f * progress))
                        },
                    )
                    .height(innerHeight)
                    .fillMaxWidth(1f / tabsCount),
            )
        }
    }
}
