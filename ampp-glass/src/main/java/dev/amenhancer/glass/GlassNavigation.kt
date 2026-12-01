package dev.amenhancer.glass

import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import android.os.Build
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.catalog.components.LiquidBottomTab
import com.kyant.backdrop.catalog.components.LiquidBottomTabs
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.lens
import com.kyant.shapes.Capsule
import com.kyant.shapes.RoundedCornerStyle
import dev.amenhancer.backdrop.VibrantBlur
import kotlin.math.roundToInt

data class GlassTab(
    val id: Int,
    val title: String,
    val icon: ImageVector?,
    val enabled: Boolean,
    /**
     * Marks the detachable search destination. Hosts that cannot resolve it leave this
     * false, and the bar keeps every tab inside one capsule.
     */
    val isSearch: Boolean = false,
)

enum class GlassNavigationStyle { Stacked, TabletLabels }

@Composable
fun GlassNavigation(
    tabs: List<GlassTab>,
    selectedId: Int,
    accent: Color,
    foreground: Color,
    backdrop: Backdrop,
    onSelect: (Int) -> Int,
    panelHeight: Dp = GlassPolicy.NAV_HEIGHT_DP.dp,
    panelBlur: Dp = GlassPolicy.PANEL_BLUR_DP.dp,
    style: GlassNavigationStyle = GlassNavigationStyle.Stacked,
    drawerIcon: ImageVector? = null,
    drawerDescription: String = "",
    onDrawer: (() -> Unit)? = null,
    /**
     * AM++ scroll collapse: 0 = one capsule with every tab, 1 = withdrawn capsule + detached
     * search. **Null means this host does not support the collapse at all**, so the search tab is
     * only ever detached for hosts that opt in.
     */
    collapseProgress: (() -> Float)? = null,
    onExpandRequest: (() -> Unit)? = null,
    /**
     * Rebound amplitudes as fractions of each spring's own overshoot, shared by the capsule and the
     * detached search control. [expandReboundScale] is the return direction, towards the mini.
     */
    collapseReboundScale: Float = 1f,
    expandReboundScale: Float = 1f,
) {
    // The reference drag animation normalizes by tabsCount - 1. Keep a one-tab host native.
    if (tabs.size < 2) return
    val motionEnabled = rememberNavigationMotionEnabled()
    val nativeEffects = NavigationGlass.supportsBlur(Build.VERSION.SDK_INT, LocalView.current.isHardwareAccelerated)
    val palette = NavigationGlass.palette(isSystemInDarkTheme())
    val surface = Color(palette.surface).copy(alpha = NavigationGlass.SurfaceAlpha)
    val labelsOnly = NavigationGlass.labelsOnly(LocalDensity.current.fontScale)
    val continuousShape = remember { Capsule(RoundedCornerStyle.Continuous) }
    val index = GlassPolicy.selectedIndex(tabs.map { it.id }, selectedId) ?: return
    val confirmedIndex = rememberUpdatedState(index)
    val confirmedId = rememberUpdatedState(selectedId)
    val select = rememberUpdatedState(onSelect)
    var rejectedSelection by remember { mutableIntStateOf(0) }
    var semanticSelectionRevision by remember { mutableIntStateOf(0) }
    fun request(tab: GlassTab) {
        if (!tab.enabled || select.value(tab.id) != tab.id) rejectedSelection++
    }
    // Only the last tab may detach: the collapsed row keeps the expanded order, so pulling a search
    // tab out of the middle would reorder the visible destinations.
    val searchTab = tabs.lastOrNull()?.takeIf {
        collapseProgress != null && it.isSearch && tabs.size > 2
    }
    // The capsule keeps **every** tab, search included: dropping it would narrow the *expanded* bar,
    // where the tab is the way to reach search. Collapsed, the row has faded out anyway, so the
    // detach is the search square fading in at the row's end.
    val inCapsule = tabs
    val progress: () -> Float = collapseProgress ?: { 0f }
    val liveProgress = rememberUpdatedState(progress)
    val expandedInteractive by remember {
        derivedStateOf { GlassBarCollapsePolicy.expandedInteractive(liveProgress.value()) }
    }
    // The reference has a normal visible row and a bold/accent capture row.
    // The panel records only that content layer; it owns physical pointer input.
    // A menu replacement must discard gestures whose indices refer to the old menu.
    key(tabs.map { it.id }, rejectedSelection) {
        val selection = remember { { confirmedIndex.value } }
        // The bar occupies only the top `panelHeight` of the host island, so the detached control
        // needs this row box to share the capsule's bottom edge instead of the island's.
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().height(panelHeight).align(Alignment.TopStart)) {
                val tabContent: @Composable androidx.compose.foundation.layout.RowScope.(Boolean) -> Unit = { capture ->
                    inCapsule.forEach { tab ->
                        LiquidBottomTab(
                            shape = continuousShape,
                            semanticsOnly = true,
                            onClick = {
                                if (expandedInteractive) {
                                    // A semantic reselect must interrupt a pointer preview too.
                                    // Physical taps commit through the panel and never advance this.
                                    if (tab.enabled) semanticSelectionRevision++
                                    request(tab)
                                }
                            },
                            modifier = Modifier.semantics {
                                selected = tab.id == selectedId
                                contentDescription = tab.title
                                stateDescription = if (tab.id == selectedId) "当前选中" else "未选中"
                            },
                        ) {
                            val ink = if (capture || (!nativeEffects && tab.id == selectedId)) accent else foreground
                            if (!labelsOnly && (style == GlassNavigationStyle.Stacked || tab.icon != null)) tab.icon?.let { Image(it, null, Modifier.size(24.dp), colorFilter = ColorFilter.tint(ink)) }
                            if (style == GlassNavigationStyle.Stacked || tab.icon == null) {
                                // IconText defaults recovered from CoolApk 16.7.0 g19:
                                // 10sp/12sp, no font padding, 24dp icon and zero item spacing.
                                // Content appearance and confirmed selection semantics are separate.
                                val textStyle = TextStyle(color = ink,
                                    fontSize = if (style == GlassNavigationStyle.Stacked) 10.sp else 14.sp,
                                    lineHeight = if (style == GlassNavigationStyle.Stacked) 12.sp else TextUnit.Unspecified,
                                    platformStyle = if (style == GlassNavigationStyle.Stacked)
                                        PlatformTextStyle(includeFontPadding = false) else null,
                                    fontWeight = if ((capture || (!nativeEffects && tab.id == selectedId)) && style == GlassNavigationStyle.Stacked)
                                        FontWeight.Bold else FontWeight.Normal)
                                BasicText(tab.title, style = textStyle,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                LiquidBottomTabs(
                    selectedTabIndex = selection,
                    semanticSelectionRevision = semanticSelectionRevision,
                    // The drag path navigates too, so it takes the same gate as the tap path.
                    onTabSelected = { i ->
                        if (expandedInteractive) inCapsule.getOrNull(i)?.let { if (it.id != confirmedId.value) request(it) }
                    },
                    onSelectedTabClick = { i -> if (expandedInteractive) inCapsule.getOrNull(i)?.let(::request) },
                    isTabEnabled = { i -> inCapsule.getOrNull(i)?.enabled == true },
                    backdrop = backdrop,
                    tabsCount = inCapsule.size,
                    accentOverride = accent,
                    panelHeight = panelHeight,
                    panelBlur = panelBlur,
                    surfaceColor = surface,
                    useNativeEffects = nativeEffects,
                    motionEnabled = motionEnabled,
                    unfilteredForeground = false,
                    leadingWidth = if (onDrawer == null) 0.dp else panelHeight - 8.dp,
                    leadingContent = onDrawer?.let { open -> {
                        Box(Modifier.width(panelHeight - 8.dp).fillMaxHeight()
                            .semantics { contentDescription = drawerDescription }
                            .clickable(onClick = open), contentAlignment = Alignment.Center) {
                            drawerIcon?.let { Image(it, null, Modifier.size(24.dp), colorFilter = ColorFilter.tint(foreground)) }
                        }
                    } },
                    collapseProgress = progress,
                    optimizeCollapseRendering = collapseProgress != null,
                    // Always present: the withdrawn capsule is the only way back, so it needs a
                    // face and a tap target whether or not search could be detached.
                    compactContent = { CompactSelectionGlyph(tabs, selectedId, searchTab, accent, foreground) },
                    onExpandRequest = onExpandRequest,
                    collapseReboundScale = collapseReboundScale,
                    expandReboundScale = expandReboundScale,
                    refractionContent = { tabContent(true) },
                ) {
                    tabContent(false)
                }
                if (searchTab != null) {
                    DetachedSearchControl(
                        tab = searchTab,
                        selectedId = selectedId,
                        foreground = foreground,
                        accent = accent,
                        backdrop = backdrop,
                        panelBlur = panelBlur,
                        // The row's own height is the control's expanded cell and the box it
                        // bottom-anchors inside, so it comes from the same value the capsule uses.
                        rowHeight = panelHeight,
                        // The cell width needs the same three inputs the capsule's geometry does,
                        // so the control's expanded footprint matches the tab it stands for.
                        tabsCount = inCapsule.size,
                        leadingWidth = if (onDrawer == null) 0.dp else panelHeight - 8.dp,
                        collapseProgress = progress,
                        onSelect = { request(searchTab) },
                        collapseReboundScale = collapseReboundScale,
                        expandReboundScale = expandReboundScale,
                    )
                }
            }
        }
    }
}

/**
 * The search destination, drawn as its own capsule at the row's end edge once the main capsule
 * withdraws. It is the control the expanded bar already offers as the last tab, so both states
 * select the same destination, and it uses the same glass recipe as the main panel.
 */
@Composable
private fun BoxScope.DetachedSearchControl(
    tab: GlassTab,
    selectedId: Int,
    foreground: Color,
    accent: Color,
    backdrop: Backdrop,
    panelBlur: Dp,
    rowHeight: Dp,
    tabsCount: Int,
    leadingWidth: Dp,
    collapseProgress: () -> Float,
    onSelect: () -> Unit,
    /** User-set rebound amplitudes, shared with the capsule. See [GlassNavigation]. */
    collapseReboundScale: Float = 1f,
    expandReboundScale: Float = 1f,
) {
    val density = LocalDensity.current
    val liveProgress = rememberUpdatedState(collapseProgress)
    val searchAlpha = remember {
        derivedStateOf { GlassBarCollapsePolicy.searchAlpha(liveProgress.value()) }
    }
    val interactive by remember {
        derivedStateOf { GlassBarCollapsePolicy.searchInteractive(liveProgress.value()) }
    }
    val reserveLayer by remember {
        derivedStateOf {
            val progress = liveProgress.value()
            progress != 0f && progress != 1f
        }
    }
    val radiusPx = with(density) { panelBlur.toPx() }
    val material = remember(radiusPx) { VibrantBlur(radiusPx) }
    val containerColor = if (isSystemInDarkTheme()) Color(0xFF121212).copy(alpha = 0.4f)
        else Color(0xFFFAFAFA).copy(alpha = 0.4f)
    val selected = tab.id == selectedId
    BoxWithConstraints(
        Modifier.align(Alignment.BottomEnd).fillMaxWidth().height(rowHeight),
        contentAlignment = Alignment.CenterEnd,
    ) {
        val rowWidthPx = with(density) { maxWidth.toPx() }
        val rowHeightPx = with(density) { rowHeight.toPx() }
        val leadingPx = with(density) { leadingWidth.toPx() }
        val expandedCell = GlassTabGeometry(rowWidthPx, 4f * density.density, leadingPx, tabsCount).tabWidth
        val minLayerSize = if (reserveLayer) IntSize(
            (maxOf(expandedCell, GlassBarCollapsePolicy.CONTROL_DP * density.density) +
                GlassBarCollapsePolicy.GAP_DP * density.density).roundToInt(),
            rowHeightPx.roundToInt(),
        ) else IntSize.Zero
        val materialModifier = remember(backdrop, material, containerColor, minLayerSize) {
            Modifier.drawBackdrop(
                backdrop = backdrop,
                minLayerSize = material.paddedSize(minLayerSize),
                clipCompositingStrategy = CompositingStrategy.Auto,
                shape = { GlassCollapseShapes.capsule(true) },
                effects = {
                    material.applyTo(this)
                    val edge = minOf(24f.dp.toPx(), size.minDimension * 0.375f)
                    lens(edge, edge)
                },
                onDrawSurface = { drawRect(containerColor) },
            )
        }
        val controls = remember(rowWidthPx, rowHeightPx, density, tabsCount, leadingPx,
            collapseReboundScale, expandReboundScale) {
            derivedStateOf {
                GlassBarCollapseLayout.controls(
                    rowWidthPx = rowWidthPx,
                    rowHeightPx = rowHeightPx,
                    density = density.density,
                    tabsCount = tabsCount,
                    progress = liveProgress.value(),
                    collapseReboundScale = collapseReboundScale,
                    expandReboundScale = expandReboundScale,
                    leadingWidthPx = leadingPx,
                )
            }
        }
        Box(
            Modifier
                .align(Alignment.TopEnd)
                // The native hit test uses this same geometry. Read the spring in measurement,
                // keeping the drawable/icon composition and its material stable between frames.
                .layout { measurable, constraints ->
                    if (searchAlpha.value <= 0.001f) {
                        layout(0, 0) {}
                    } else {
                        val bounds = controls.value
                        val width = constraints.constrainWidth(bounds.searchWidth.roundToInt())
                        val height = constraints.constrainHeight(bounds.height.roundToInt())
                        val child = measurable.measure(Constraints.fixed(width, height))
                        layout(width, height) { child.placeRelative(0, 0) }
                    }
                }
                .graphicsLayer {
                    alpha = searchAlpha.value
                    translationY = if (alpha > 0.001f) controls.value.top else 0f
                }
                .then(materialModifier)
                // Clipped to the capsule the glass draws: the layout node is square, so an
                // unclipped indication would show a square behind a round button.
                .clip(GlassCollapseShapes.capsule(true))
                // Interactive only once it is on screen; below that the expanded tab strip holds
                // the same destination.
                .then(
                    if (interactive) {
                        Modifier
                            .clickable(role = Role.Button, onClick = onSelect)
                            .semantics { contentDescription = tab.title; this.selected = selected }
                    } else Modifier.clearAndSetSemantics {}
                ),
            contentAlignment = Alignment.Center,
        ) {
            tab.icon?.let { Image(it, null, Modifier.size(24.dp),
                colorFilter = ColorFilter.tint(if (selected) accent else foreground)) }
        }
    }
}

/**
 * The withdrawn capsule's face: the selected tab's glyph, so the user can still tell where they
 * are. Only when the selected tab is the detached search does it fall back to the first tab's glyph
 * and drop the accent. The glyph is **copied** before it is tinted, since a `Drawable`'s
 * tint belongs to the drawable and would repaint the expanded tab row.
 */
@Composable
private fun CompactSelectionGlyph(
    tabs: List<GlassTab>,
    selectedId: Int,
    detachedSearchTab: GlassTab?,
    accent: Color,
    foreground: Color,
) {
    val selected = tabs.firstOrNull { it.id == selectedId }
    val searchLeft = detachedSearchTab?.id == selectedId
    val glyph = if (searchLeft) tabs.firstOrNull() else selected
    val tint = if (searchLeft) foreground else accent
    glyph?.icon?.let { Image(it, glyph.title, Modifier.size(24.dp), colorFilter = ColorFilter.tint(tint)) }
}
