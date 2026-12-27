package com.excent.audioenhancer

import android.content.Context
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.Drawable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import kotlin.math.roundToInt

private val MENU_MIN_WIDTH = 200.dp
private val QUICK_MENU_MIN_WIDTH = 132.dp
private val QUICK_MENU_MAX_WIDTH = 172.dp
private val MENU_MIN_POPUP_HEIGHT = 48.dp
private val MENU_INSIDE_H_PAD = 20.dp
private val QUICK_MENU_START_PAD = 12.dp
private val QUICK_MENU_END_PAD = 22.dp
private val MENU_MIDDLE_V_PAD = 12.dp
private val QUICK_MENU_V_PAD = 10.dp
private val MENU_CHECK_START_PAD = 12.dp
private val MENU_CHECK_SIZE = 18.dp
private val MENU_FRACTION_SPEC = tween<Float>(durationMillis = 200)
private val MENU_ALPHA_ENTER_SPEC = tween<Float>(durationMillis = 150)
private val MENU_ALPHA_EXIT_SPEC = tween<Float>(durationMillis = 150)
private val MENU_DIM_SPEC = tween<Float>(durationMillis = 150)
private val MENU_BODY1_SIZE = 15.sp
private val MENU_BODY2_SIZE = 13.sp

internal const val MENU_ITEM_EXIT_TAKEOVER_ID = "__ampp_audio_exit_takeover_current_play__"

/**
 * Pure visual constants mirroring Kifranei's `GlassAudioQualityCard` and `GlassPlayerDialog`
 * (`32dp` outer radius, `360dp` max dialog width, `48dp` capsule `LiquidButton` height,
 * neutral white/gray surface alphas without accent tint).
 */
internal object KifraneiMenuVisualSpec {
    const val FULL_CORNER_DP = 32f
    const val QUICK_CORNER_DP = 24f
    const val FULL_MAX_WIDTH_DP = 360f
    const val BUTTON_HEIGHT_DP = 48f
    const val SECONDARY_BUTTON_ALPHA = 0.15f
    const val PRIMARY_BUTTON_ALPHA = 0.95f
}

/**
 * Pure highlight policy for the compact long-press quick menu (`LONG_PRESS_QUICK`):
 * - No checkmark icon: active highlight indicates selection/target.
 * - While dragging outside the menu (`inCancelZone == true`), ALL highlights vanish so the user
 *   knows releasing now will make no change.
 * - While hovering a row (`hoveredItemId != null`), ONLY the hovered row is highlighted.
 * - Otherwise (initial press on badge or persistent tap mode), the currently selected row is highlighted.
 */
internal object QuickMenuHighlightPolicy {
    fun isRowHighlighted(
        rowId: String,
        isSelected: Boolean,
        hoveredItemId: String?,
        inCancelZone: Boolean,
    ): Boolean = when {
        inCancelZone -> false
        hoveredItemId != null -> hoveredItemId == rowId
        else -> isSelected
    }
}

internal data class MenuPlacementResult(
    val offsetX: Int,
    val offsetY: Int,
    val showAbove: Boolean,
    val pivotFractionX: Float,
    val pivotFractionY: Float,
)

/**
 * Pure anchored popup placement aligned to the player badge inside safe window bounds.
 * Prefers placing above the badge (since the player seekbar badge sits in the lower half of the screen),
 * falls back to below when upper space is tight, and clamps cleanly inside safe window margins.
 */
internal object MenuAnchorLayout {
    fun calculate(
        anchor: MenuBounds,
        safeWindow: MenuBounds,
        popupWidth: Int,
        popupHeight: Int,
        gapPx: Int,
        marginPx: Int,
    ): MenuPlacementResult {
        val minLeft = (safeWindow.left + marginPx).roundToInt()
        val maxLeft = (safeWindow.right - marginPx - popupWidth).roundToInt().coerceAtLeast(minLeft)
        val desiredLeft = (anchor.centerX - popupWidth * 0.5f).roundToInt()
        val x = desiredLeft.coerceIn(minLeft, maxLeft)

        val spaceAbove = anchor.top - gapPx - (safeWindow.top + marginPx)
        val spaceBelow = (safeWindow.bottom - marginPx) - (anchor.bottom + gapPx)
        val showAbove = when {
            spaceAbove >= popupHeight -> true
            spaceBelow >= popupHeight -> false
            else -> spaceAbove >= spaceBelow
        }

        val minTop = (safeWindow.top + marginPx).roundToInt()
        val maxTop = (safeWindow.bottom - marginPx - popupHeight).roundToInt().coerceAtLeast(minTop)
        val rawY = if (showAbove) {
            (anchor.top - gapPx - popupHeight).roundToInt()
        } else {
            (anchor.bottom + gapPx).roundToInt()
        }
        val y = rawY.coerceIn(minTop, maxTop)

        val pivotX = if (popupWidth > 0) {
            ((anchor.centerX - x) / popupWidth.toFloat()).coerceIn(0.15f, 0.85f)
        } else {
            0.5f
        }
        val pivotY = if (showAbove) 1f else 0f
        return MenuPlacementResult(
            offsetX = x,
            offsetY = y,
            showAbove = showAbove,
            pivotFractionX = pivotX,
            pivotFractionY = pivotY,
        )
    }
}

/** Reserve the flyout before the first frame, so opening it never moves the finger's target. */
internal data class MenuRateLayout(
    val mainWindow: MenuBounds,
    val gap: Int,
    val panelWidth: Int,
) {
    fun panelTop(centerY: Float, height: Int, margin: Int): Int {
        val minTop = (mainWindow.top + margin).roundToInt()
        val maxTop = (mainWindow.bottom - margin).roundToInt() - height
        return (centerY - height * 0.5f).roundToInt().coerceIn(minTop, maxTop.coerceAtLeast(minTop))
    }

    companion object {
        fun reserve(safe: MenuBounds, margin: Int, gap: Int, preferredWidth: Int): MenuRateLayout {
            val usable = (safe.width.roundToInt() - 2 * margin - gap).coerceAtLeast(0)
            val width = minOf(preferredWidth, usable / 3)
            if (width <= 0) return MenuRateLayout(safe, 0, 0)
            return MenuRateLayout(safe.copy(right = safe.right - width - gap), gap, width)
        }
    }
}

internal data class MenuOverlayUiState(
    val visible: Boolean,
    val mode: MenuPresentationMode,
    val config: MenuConfig,
    val snapshot: MenuPlaybackSnapshot,
    val anchorBounds: MenuBounds,
    val safeWindowBounds: MenuBounds,
    val materialDecision: MenuMaterialDecision,
    val backdropSession: AmppBackdropSession?,
    val dragging: Boolean,
    val hoveredItemId: String?,
    val inCancelZone: Boolean,
    val feedbackMessage: String?,
    val expandedId: String? = null,
) {
    val expandedCandidate: MenuTrackCandidate?
        get() = snapshot.orderedCandidates.firstOrNull { it.id == expandedId && it.rateOptions.isNotEmpty() }
}

private data class MenuPalette(
    val scrimColor: Color,
    val scrimAlphaMultiplier: Float,
    val surfaceContainer: Color,
    val secondaryBg: Color,
    val primaryBg: Color,
    val primaryText: Color,
    val contentColor: Color,
    val summaryColor: Color,
    val disabledColor: Color,
    val accentColor: Color,
    val dividerColor: Color,
    val hoverFill: Color,
)

@Composable
internal fun MenuAnchoredOverlayContent(
    state: MenuOverlayUiState,
    hostContext: Context,
    resources: PlayerBadgeResources,
    onMenuBoundsChanged: (MenuBounds) -> Unit,
    onItemBoundsChanged: (String, MenuBounds?, Boolean) -> Unit,
    onRatePanelBoundsChanged: (MenuBounds) -> Unit,
    onToggleRates: (String) -> Unit,
    onSelectCandidate: (MenuTrackCandidate) -> Unit,
    onExitTakeover: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismissRequest: () -> Unit,
    onDismissAnimationFinished: () -> Unit,
    onExitDurationKnown: (Int) -> Unit = {},
    onAmppBackdropRuntimeFailed: (Throwable) -> Unit,
) {
    val isDark = isSystemInDarkTheme()
    val density = LocalDensity.current
    val fractionProgress = remember { Animatable(0f) }
    val alphaProgress = remember { Animatable(0f) }
    val dimProgress = remember { Animatable(0f) }
    var measuredSize by remember { mutableStateOf(IntSize.Zero) }
    var measuredMenuBounds by remember { mutableStateOf<MenuBounds?>(null) }
    val arrowBounds = remember { mutableStateMapOf<String, MenuBounds>() }
    var sharedElementFailed by remember { mutableStateOf(false) }

    val isQuickCompact = state.mode == MenuPresentationMode.LONG_PRESS_QUICK
    val showSpatialHeader = state.snapshot.renderedFormat.showSpatialHeader
    val quickMaxWidth = if (showSpatialHeader) 232.dp else QUICK_MENU_MAX_WIDTH
    val activeBackdrop = state.backdropSession
    val isGlass = state.materialDecision.tier == MenuMaterialTier.AMPP_BOTTOM_BAR_GLASS && activeBackdrop != null
    val isAppleNative = state.materialDecision.tier == MenuMaterialTier.APPLE_MUSIC_BOTTOM_BAR

    val currentDismissFinished by rememberUpdatedState(onDismissAnimationFinished)
    val disclosure = remember(hostContext, state.mode, isAppleNative) {
        if (isAppleNative && state.mode == MenuPresentationMode.SHORT_PRESS_FULL) {
            NativeDisclosure.from(hostContext, resources, resources.resolver)
        } else {
            null
        }
    }
    LaunchedEffect(disclosure) {
        onExitDurationKnown(disclosure?.duration(false) ?: 0)
    }
    val nativeTime = remember { Animatable(0f) }

    LaunchedEffect(state.visible) {
        if (disclosure != null) launch {
            nativeTime.snapTo(0f)
            nativeTime.animateTo(1f, tween(disclosure.duration(state.visible), easing = LinearEasing))
        }
        if (state.visible) {
            launch { fractionProgress.animateTo(1f, MENU_FRACTION_SPEC) }
            launch { alphaProgress.animateTo(1f, MENU_ALPHA_ENTER_SPEC) }
            launch { dimProgress.animateTo(1f, MENU_DIM_SPEC) }
        } else {
            launch { fractionProgress.animateTo(0f, MENU_FRACTION_SPEC) }
            launch { dimProgress.animateTo(0f, MENU_DIM_SPEC) }
            if (disclosure != null) {
                kotlinx.coroutines.delay(disclosure.duration(false).toLong())
            } else alphaProgress.animateTo(0f, MENU_ALPHA_EXIT_SPEC)
            currentDismissFinished()
        }
    }

    val renderBody: @Composable (MenuPalette) -> Unit = { palette ->
        val cornerDp = remember(isGlass, isAppleNative, isQuickCompact, hostContext) {
            when {
                isGlass -> if (isQuickCompact) KifraneiMenuVisualSpec.QUICK_CORNER_DP else KifraneiMenuVisualSpec.FULL_CORNER_DP
                isAppleNative -> resources.nativeCornerRadiusDp(hostContext)
                else -> 16f
            }
        }
        val fullMaxWidthDp = if (isGlass) KifraneiMenuVisualSpec.FULL_MAX_WIDTH_DP.dp else 320.dp
        val gapPx = with(density) { 10.dp.roundToPx() }
        val marginPx = with(density) { 12.dp.roundToPx() }
        val hasRates = state.snapshot.orderedCandidates.any { it.rateOptions.isNotEmpty() }
        val rateLayout = with(density) {
            MenuRateLayout.reserve(state.safeWindowBounds, marginPx, 6.dp.roundToPx(), if (hasRates) 112.dp.roundToPx() else 0)
        }
        val mainWindow = rateLayout.mainWindow
        val placement = remember(state.anchorBounds, mainWindow, measuredSize, gapPx, marginPx) {
            MenuAnchorLayout.calculate(
                anchor = state.anchorBounds,
                safeWindow = mainWindow,
                popupWidth = measuredSize.width.coerceAtLeast(1),
                popupHeight = measuredSize.height.coerceAtLeast(1),
                gapPx = gapPx,
                marginPx = marginPx,
            )
        }
        val shape = remember(cornerDp) { RoundedCornerShape(cornerDp.dp) }
        val settingsLabel = remember(hostContext) { resources.settingsButtonLabel(hostContext) }
        val okLabel = remember(hostContext) { resources.okButtonLabel(hostContext) }

        val strokeColor = if (isAppleNative) {
            remember(hostContext, isDark) { resources.nativeSurfaceStrokeColor(hostContext) }
        } else 0
        fun menuSurface(baseSurfaceModifier: Modifier): Modifier = when {
            isGlass -> {
                MenuMaterialResolver.applyAmppBottomBarGlassModifier(
                    modifier = baseSurfaceModifier,
                    session = activeBackdrop,
                    shape = shape,
                    density = density,
                    panelBlurDp = state.materialDecision.panelBlurDp,
                    isDark = isDark,
                    diffusionPercent = state.materialDecision.diffusionPercent,
                    clearMaterial = state.materialDecision.clearMaterial,
                    kifraneiPopupGlassStyle = state.materialDecision.kifraneiPopupGlassStyle,
                    onFailure = onAmppBackdropRuntimeFailed,
                ) ?: miuixSurfaceModifier(baseSurfaceModifier, shape, palette.surfaceContainer)
            }
            isAppleNative && state.materialDecision.appleMusicSurfaceColor != null -> {
                MenuMaterialResolver.appleMusicBottomBarModifier(
                    modifier = baseSurfaceModifier,
                    shape = shape,
                    surfaceColorArgb = state.materialDecision.appleMusicSurfaceColor,
                    dividerColorArgb = strokeColor,
                )
            }
            else -> miuixSurfaceModifier(baseSurfaceModifier, shape, palette.surfaceContainer)
        }

        fun evaluateSharedFrame(progress: Float): MenuSharedElementFrame =
            if (sharedElementFailed) {
                MenuSharedElementTransition.nativeFallbackFrame(cornerDp)
            } else {
                runCatching {
                    MenuSharedElementTransition.evaluate(
                        config = state.config,
                        mode = state.mode,
                        anchorBounds = state.anchorBounds,
                        menuBounds = measuredMenuBounds,
                        progress = progress,
                        targetCornerRadiusDp = cornerDp,
                        failedBefore = false,
                    )
                }.getOrElse {
                    sharedElementFailed = true
                    MenuSharedElementTransition.nativeFallbackFrame(cornerDp)
                }
            }

        Box(Modifier.fillMaxSize()) {
            // Dim scrim: tap outside dismisses cleanly.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = dimProgress.value * palette.scrimAlphaMultiplier }
                    .background(palette.scrimColor)
                    .pointerInput(state.visible) {
                        detectTapGestures(onTap = { if (state.visible) onDismissRequest() })
                    },
            )

            // Anchored same-window floating container.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .layout { measurable, constraints ->
                        val minPopupW = with(density) {
                            (if (isQuickCompact) QUICK_MENU_MIN_WIDTH else MENU_MIN_WIDTH).roundToPx()
                        }.coerceAtMost(constraints.maxWidth)
                        val maxPopupWLimit = with(density) {
                            (if (isQuickCompact) quickMaxWidth else fullMaxWidthDp).roundToPx()
                        }.coerceAtMost(constraints.maxWidth)
                        val maxPopupWidth = (mainWindow.width - marginPx * 2f)
                            .roundToInt().coerceIn(0, maxPopupWLimit)
                        val maxPopupHeight = (state.safeWindowBounds.height - marginPx * 2f)
                            .roundToInt()
                            .coerceIn(
                                with(density) { MENU_MIN_POPUP_HEIGHT.roundToPx() }.coerceAtMost(constraints.maxHeight),
                                constraints.maxHeight,
                            )
                        val placeable = measurable.measure(
                            constraints.copy(
                                minWidth = minPopupW.coerceAtMost(maxPopupWidth),
                                maxWidth = maxPopupWidth,
                                minHeight = 0,
                                maxHeight = maxPopupHeight,
                            ),
                        )
                        val newSize = IntSize(placeable.width, placeable.height)
                        if (measuredSize != newSize) measuredSize = newSize
                        val pos = MenuAnchorLayout.calculate(
                            anchor = state.anchorBounds,
                            safeWindow = mainWindow,
                            popupWidth = placeable.width,
                            popupHeight = placeable.height,
                            gapPx = gapPx,
                            marginPx = marginPx,
                        )
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            placeable.place(IntOffset(pos.offsetX, pos.offsetY))
                        }
                    },
            ) {
                val baseSurfaceModifier = Modifier
                    .onGloballyPositioned { coords ->
                        val b = coords.boundsInWindow()
                        val bounds = MenuBounds(b.left, b.top, b.right, b.bottom)
                        if (bounds.isValid()) {
                            measuredMenuBounds = bounds
                            onMenuBoundsChanged(bounds)
                        }
                    }
                    .graphicsLayer {
                        val sharedFrame = evaluateSharedFrame(fractionProgress.value)
                        if (sharedFrame.active) {
                            translationX = sharedFrame.translationX
                            translationY = sharedFrame.translationY
                            scaleX = sharedFrame.scaleX
                            scaleY = sharedFrame.scaleY
                            transformOrigin = TransformOrigin.Center
                            alpha = alphaProgress.value
                        } else if (disclosure != null) {
                            disclosure.apply(this, state.visible, nativeTime.value)
                        } else {
                            // Native Miuix ListPopupContent animation curve.
                            val f = fractionProgress.value
                            val s = 0.15f + 0.85f * f
                            scaleX = s
                            scaleY = s
                            alpha = alphaProgress.value
                            transformOrigin = TransformOrigin(placement.pivotFractionX, placement.pivotFractionY)
                        }
                    }

                val materialModifier = menuSurface(baseSurfaceModifier)

                val contentAlphaModifier = if (state.config.sharedElementEnabled(state.mode)) {
                    Modifier.graphicsLayer {
                        val sharedFrame = evaluateSharedFrame(fractionProgress.value)
                        alpha = if (sharedFrame.active) sharedFrame.contentAlpha else 1f
                    }
                } else {
                    Modifier
                }

                Column(
                    modifier = materialModifier
                        .widthIn(
                            min = if (isQuickCompact) QUICK_MENU_MIN_WIDTH else MENU_MIN_WIDTH,
                            max = if (isQuickCompact) quickMaxWidth else fullMaxWidthDp,
                        )
                        .then(contentAlphaModifier)
                        .pointerInput(Unit) {
                            // Consume taps inside the card so they don't hit the outside scrim.
                            detectTapGestures {}
                        },
                ) {
                    if (!isQuickCompact || showSpatialHeader) {
                        MenuHeaderSection(
                            mode = state.mode,
                            snapshot = state.snapshot,
                            hostContext = hostContext,
                            resources = resources,
                            inCancelZone = state.dragging && state.inCancelZone,
                            isAppleNative = isAppleNative,
                            isGlass = isGlass,
                            contentColor = palette.contentColor,
                            summaryColor = palette.summaryColor,
                            accentColor = palette.accentColor,
                            dividerColor = palette.dividerColor,
                        )
                    }

                    // Scrollable candidate & quick-action list following Miuix DropdownImpl spacing.
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = if (isGlass) (if (isQuickCompact) 6.dp else 8.dp) else 0.dp),
                    ) {
                        val candidates = state.snapshot.orderedCandidates
                        val showExitRow = state.snapshot.takeoverState.canExitForCurrentPlay()
                        val totalRows = candidates.size + (if (showExitRow) 1 else 0)

                        if (candidates.isEmpty()) {
                            val emptyMessage = state.snapshot.switchUnavailableReason?.takeIf { it.isNotBlank() }
                                ?: "当前歌曲暂无其他可用音轨"
                            MenuLabel(
                                text = emptyMessage,
                                fontSize = MENU_BODY2_SIZE,
                                color = palette.summaryColor,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        start = if (isQuickCompact) QUICK_MENU_START_PAD else MENU_INSIDE_H_PAD,
                                        end = if (isQuickCompact) QUICK_MENU_END_PAD else MENU_INSIDE_H_PAD,
                                        top = if (isQuickCompact) 11.dp else 14.dp,
                                        bottom = if (isQuickCompact) 11.dp else 14.dp,
                                    ),
                            )
                        } else {
                            candidates.forEachIndexed { index, candidate ->
                                if (isAppleNative && index > 0) {
                                    Spacer(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(start = if (isQuickCompact) QUICK_MENU_START_PAD else 16.dp)
                                            .height(0.5.dp)
                                            .background(palette.dividerColor),
                                    )
                                }
                                val rowEnabled = state.visible && candidate.available && state.snapshot.canSwitchTrack
                                val isHighlighted = if (isQuickCompact) {
                                    QuickMenuHighlightPolicy.isRowHighlighted(
                                        rowId = candidate.id,
                                        isSelected = candidate.selected,
                                        hoveredItemId = state.hoveredItemId,
                                        inCancelZone = state.dragging && state.inCancelZone,
                                    )
                                } else {
                                    state.hoveredItemId == candidate.id
                                }
                                val arrowId = MenuRateDwell.arrowId(candidate.id)
                                val multi = candidate.rateOptions.isNotEmpty()
                                DisposableEffect(candidate.id, multi, rowEnabled) {
                                    onDispose {
                                        onItemBoundsChanged(candidate.id, null, false)
                                        onItemBoundsChanged(arrowId, null, false)
                                        arrowBounds.remove(candidate.id)
                                    }
                                }
                                key(candidate.id, multi, rowEnabled) {
                                    MenuCandidateRow(
                                        candidate = candidate,
                                        compactMode = isQuickCompact,
                                        isGlass = isGlass,
                                        enabled = rowEnabled,
                                        isHovered = isHighlighted,
                                        isFirst = index == 0,
                                        isLast = index == totalRows - 1,
                                        contentColor = palette.contentColor,
                                        summaryColor = palette.summaryColor,
                                        disabledColor = palette.disabledColor,
                                        accentColor = palette.accentColor,
                                        hoverFill = palette.hoverFill,
                                        expanded = state.expandedId == candidate.id,
                                        arrowHovered = state.hoveredItemId == arrowId,
                                        onBoundsChanged = { bounds -> onItemBoundsChanged(candidate.id, bounds, rowEnabled) },
                                        onArrowBoundsChanged = { bounds ->
                                            arrowBounds[candidate.id] = bounds
                                            onItemBoundsChanged(arrowId, bounds, rowEnabled)
                                        },
                                        onToggle = { onToggleRates(candidate.id) },
                                        onClick = { onSelectCandidate(candidate) },
                                    )
                                }
                            }
                            if (!isQuickCompact && !state.snapshot.canSwitchTrack && !state.snapshot.switchUnavailableReason.isNullOrBlank()) {
                                MenuLabel(
                                    text = state.snapshot.switchUnavailableReason,
                                    fontSize = 12.sp,
                                    color = palette.summaryColor,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = MENU_INSIDE_H_PAD, vertical = 8.dp),
                                )
                            }
                        }

                        if (showExitRow) {
                            Spacer(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = if (isGlass) 18.dp else 0.dp, vertical = if (isGlass) 4.dp else 0.dp)
                                    .height(0.5.dp)
                                    .background(palette.dividerColor),
                            )
                            val isHovered = if (isQuickCompact) {
                                QuickMenuHighlightPolicy.isRowHighlighted(
                                    rowId = MENU_ITEM_EXIT_TAKEOVER_ID,
                                    isSelected = false,
                                    hoveredItemId = state.hoveredItemId,
                                    inCancelZone = state.dragging && state.inCancelZone,
                                )
                            } else {
                                state.hoveredItemId == MENU_ITEM_EXIT_TAKEOVER_ID
                            }
                            MenuExitTakeoverRow(
                                compactMode = isQuickCompact,
                                isGlass = isGlass,
                                isHovered = isHovered,
                                isLast = true,
                                contentColor = palette.contentColor,
                                summaryColor = palette.summaryColor,
                                accentColor = palette.accentColor,
                                hoverFill = palette.hoverFill,
                                onBoundsChanged = { bounds ->
                                    onItemBoundsChanged(MENU_ITEM_EXIT_TAKEOVER_ID, bounds, true)
                                },
                                onClick = onExitTakeover,
                            )
                        }
                    }

                    if (!state.feedbackMessage.isNullOrBlank()) {
                        Spacer(
                            Modifier
                                .fillMaxWidth()
                                .height(0.5.dp)
                                .background(palette.dividerColor),
                        )
                        MenuLabel(
                            text = state.feedbackMessage,
                            fontSize = 12.sp,
                            color = palette.summaryColor,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = MENU_INSIDE_H_PAD, vertical = 8.dp),
                        )
                    }

                    // Short-press full menu reuses Apple Music native disclosure action buttons (Settings + OK),
                    // or host LiquidButton pills when liquid glass is active.
                    if (state.mode == MenuPresentationMode.SHORT_PRESS_FULL) {
                        if (!isGlass) {
                            Spacer(
                                Modifier
                                    .fillMaxWidth()
                                    .height(0.5.dp)
                                    .background(palette.dividerColor),
                            )
                        }
                        if (disclosure != null) AndroidView(
                            factory = { disclosure.buttons },
                            modifier = Modifier.fillMaxWidth(),
                            update = {
                                disclosure.settings.setOnClickListener { onOpenSettings() }
                                disclosure.ok.setOnClickListener { onDismissRequest() }
                            },
                        ) else MenuNativeFooterButtons(
                            settingsLabel = settingsLabel,
                            okLabel = okLabel,
                            isAppleNative = isAppleNative,
                            isGlass = isGlass,
                            backdropSession = activeBackdrop,
                            palette = palette,
                            onOpenSettings = onOpenSettings,
                            onDismiss = onDismissRequest,
                        )
                    }
                }
            }

            // A sibling in this same window, not a Popup: the original badge retains the pointer.
            val expanded = state.expandedCandidate
            val mainBounds = measuredMenuBounds
            if (expanded != null && mainBounds != null && rateLayout.panelWidth > 0) {
                val centerY = arrowBounds[expanded.id]?.takeIf { it.isValid() }?.centerY ?: mainBounds.centerY
                Box(
                    Modifier.fillMaxSize().layout { measurable, constraints ->
                        val x = mainBounds.right.roundToInt() + rateLayout.gap
                        val available = (state.safeWindowBounds.right.roundToInt() - marginPx - x).coerceAtLeast(0)
                        val width = minOf(rateLayout.panelWidth, available, constraints.maxWidth)
                        val height = (mainWindow.height.roundToInt() - 2 * marginPx).coerceIn(0, constraints.maxHeight)
                        val panel = measurable.measure(
                            constraints.copy(minWidth = width, maxWidth = width, minHeight = 0, maxHeight = height),
                        )
                        val y = rateLayout.panelTop(centerY, panel.height, marginPx)
                        layout(constraints.maxWidth, constraints.maxHeight) { panel.place(x, y) }
                    },
                ) {
                    MenuRatePanel(
                        modifier = menuSurface(Modifier.onGloballyPositioned { coords ->
                            val b = coords.boundsInWindow()
                            onRatePanelBoundsChanged(MenuBounds(b.left, b.top, b.right, b.bottom))
                        }),
                        candidate = expanded,
                        palette = palette,
                        hoveredId = state.hoveredItemId,
                        enabled = state.snapshot.canSwitchTrack && expanded.available,
                        onBoundsChanged = onItemBoundsChanged,
                        onSelect = onSelectCandidate,
                    )
                }
            }
        }
    }

    if (isGlass || isAppleNative) {
        val palette = remember(isGlass, isAppleNative, isDark, hostContext) {
            if (isGlass) {
                // Apple Music's player/lyrics surface is dark & artwork-tinted; always use neutral crisp white
                // ink and Kifranei's 0.18f dim scrim on liquid glass so lyrics stay bright and text never turns black.
                val content = Color.White
                val summary = Color.White.copy(alpha = 0.78f)
                MenuPalette(
                    scrimColor = Color.Black,
                    scrimAlphaMultiplier = 0.18f,
                    surfaceContainer = Color(0xE01C1C1E),
                    secondaryBg = Color.White.copy(alpha = KifraneiMenuVisualSpec.SECONDARY_BUTTON_ALPHA),
                    primaryBg = Color.White.copy(alpha = KifraneiMenuVisualSpec.PRIMARY_BUTTON_ALPHA),
                    primaryText = Color.Black,
                    contentColor = content,
                    summaryColor = summary,
                    disabledColor = summary.copy(alpha = 0.55f),
                    accentColor = Color.White,
                    dividerColor = Color.White.copy(alpha = 0.16f),
                    hoverFill = Color.White.copy(alpha = 0.20f),
                )
            } else {
                val accent = Color(resources.nativeAccentColor(hostContext))
                val content = Color(resources.nativeLabelColor(hostContext))
                val summary = Color(resources.nativeSecondaryLabelColor(hostContext))
                MenuPalette(
                    scrimColor = Color.Black,
                    scrimAlphaMultiplier = 0.40f,
                    surfaceContainer = Color(resources.nativeBottomBarSurfaceColor(hostContext) ?: 0xFF1C1C1E.toInt()),
                    secondaryBg = if (isDark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.08f),
                    primaryBg = accent,
                    primaryText = Color.White,
                    contentColor = content,
                    summaryColor = summary,
                    disabledColor = summary.copy(alpha = 0.55f),
                    accentColor = accent,
                    dividerColor = Color(resources.nativeDividerColor(hostContext)),
                    hoverFill = Color(resources.nativeHighlightColor(hostContext)),
                )
            }
        }
        renderBody(palette)
    } else {
        val controller = remember { ThemeController(ColorSchemeMode.System) }
        MiuixTheme(controller = controller) {
            val cs = MiuixTheme.colorScheme
            renderBody(
                MenuPalette(
                    scrimColor = cs.windowDimming,
                    scrimAlphaMultiplier = 1f,
                    surfaceContainer = cs.surfaceContainer,
                    secondaryBg = cs.secondaryContainer,
                    primaryBg = cs.primary,
                    primaryText = cs.onPrimary,
                    contentColor = cs.onSurfaceContainer,
                    summaryColor = cs.onSurfaceVariantSummary,
                    disabledColor = cs.disabledOnSecondaryVariant,
                    accentColor = cs.primary,
                    dividerColor = cs.dividerLine,
                    hoverFill = cs.secondaryContainer.copy(alpha = 0.72f),
                ),
            )
        }
    }
}

@Composable
private fun MenuLabel(
    text: String,
    color: Color,
    fontSize: TextUnit,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight = FontWeight.Normal,
    textAlign: TextAlign = TextAlign.Start,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    BasicText(
        text = text,
        modifier = modifier,
        style = TextStyle(
            color = color,
            fontSize = fontSize,
            fontWeight = fontWeight,
            textAlign = textAlign,
        ),
        maxLines = maxLines,
        overflow = overflow,
    )
}

@Composable
private fun CheckmarkIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.18f, h * 0.52f)
            lineTo(w * 0.41f, h * 0.75f)
            lineTo(w * 0.84f, h * 0.28f)
        }
        drawPath(
            path = path,
            color = tint,
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

private fun miuixSurfaceModifier(
    base: Modifier,
    shape: androidx.compose.ui.graphics.Shape,
    containerColor: Color,
): Modifier = base
    .shadow(elevation = 12.dp, shape = shape, clip = false)
    .clip(shape)
    .background(containerColor, shape)

@Composable
private fun MenuHeaderSection(
    mode: MenuPresentationMode,
    snapshot: MenuPlaybackSnapshot,
    hostContext: Context,
    resources: PlayerBadgeResources,
    inCancelZone: Boolean,
    isAppleNative: Boolean,
    isGlass: Boolean,
    contentColor: Color,
    summaryColor: Color,
    accentColor: Color,
    dividerColor: Color,
) {
    val format = snapshot.renderedFormat
    val title = resources.tierTitle(hostContext, format.tier, format.title)
    val encoding = if (format.active) resources.formatEncodingSummary(hostContext, format) else ""
    val disclosureDrawable = remember(format.tier) { resources.disclosureIcon(hostContext, format.tier) }
    val takeover = snapshot.takeoverState
    val statusText = when {
        inCancelZone -> "松手取消选择"
        !takeover.statusSummary.isNullOrBlank() -> takeover.statusSummary
        takeover.bypassedForCurrentPlay -> "本次使用默认音质"
        takeover.manualOverrideActive -> "本次播放已手动切换"
        takeover.autoTakeoverActive -> "按音质优先顺序播放"
        else -> "使用默认音质"
    }

    if (isGlass && mode == MenuPresentationMode.SHORT_PRESS_FULL) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 22.dp, end = 22.dp, top = 22.dp, bottom = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (disclosureDrawable != null) {
                NativeDrawableIcon(
                    drawable = disclosureDrawable,
                    tint = Color.White,
                    modifier = Modifier.size(width = 88.dp, height = 68.dp),
                )
                Spacer(Modifier.height(12.dp))
            }
            MenuLabel(
                text = title,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (encoding.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                MenuLabel(
                    text = encoding,
                    fontSize = 16.sp,
                    color = Color.White.copy(alpha = 0.80f),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!format.sourceNote.isNullOrBlank()) {
                Spacer(Modifier.height(6.dp))
                MenuLabel(
                    text = format.sourceNote,
                    fontSize = 14.sp,
                    color = Color.White.copy(alpha = 0.75f),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(6.dp))
            MenuLabel(
                text = statusText,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = Color.White.copy(alpha = 0.72f),
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .height(0.5.dp)
                .background(dividerColor),
        )
        return
    }

    if (isAppleNative && mode == MenuPresentationMode.SHORT_PRESS_FULL) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (disclosureDrawable != null) {
                NativeDrawableIcon(
                    drawable = disclosureDrawable,
                    tint = contentColor,
                    modifier = Modifier.size(width = 48.dp, height = 36.dp),
                )
                Spacer(Modifier.height(10.dp))
            }
            MenuLabel(
                text = title,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = contentColor,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (encoding.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                MenuLabel(
                    text = encoding,
                    fontSize = 15.sp,
                    color = summaryColor,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!format.sourceNote.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                MenuLabel(
                    text = format.sourceNote,
                    fontSize = 14.sp,
                    color = summaryColor,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(6.dp))
            MenuLabel(
                text = statusText,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = if (takeover.autoTakeoverActive && !takeover.bypassedForCurrentPlay) accentColor else summaryColor,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(
            Modifier
                .fillMaxWidth()
                .height(0.5.dp)
                .background(dividerColor),
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = MENU_INSIDE_H_PAD,
                vertical = if (mode == MenuPresentationMode.SHORT_PRESS_FULL) 16.dp else 12.dp,
            ),
    ) {
        if (mode == MenuPresentationMode.SHORT_PRESS_FULL) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (disclosureDrawable != null) {
                    NativeDrawableIcon(
                        drawable = disclosureDrawable,
                        tint = contentColor,
                        modifier = Modifier.size(width = 36.dp, height = 24.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                }
                Column(Modifier.weight(1f)) {
                    MenuLabel(
                        text = title,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (encoding.isNotBlank()) {
                        MenuLabel(
                            text = encoding,
                            fontSize = 13.sp,
                            color = summaryColor,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (!format.sourceNote.isNullOrBlank()) {
                Spacer(Modifier.height(6.dp))
                MenuLabel(
                    text = format.sourceNote,
                    fontSize = 12.sp,
                    color = summaryColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(6.dp))
            MenuLabel(
                text = statusText,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = if (takeover.autoTakeoverActive && !takeover.bypassedForCurrentPlay) accentColor else summaryColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                if (disclosureDrawable != null) {
                    NativeDrawableIcon(
                        drawable = disclosureDrawable,
                        tint = contentColor,
                        modifier = Modifier.size(width = 32.dp, height = 22.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Column(Modifier.weight(1f)) {
                    MenuLabel(
                        text = if (inCancelZone) "松手取消" else title,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (inCancelZone) Color(0xFFFF3B30) else contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    MenuLabel(
                        text = encoding,
                        fontSize = 12.sp,
                        color = summaryColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            MenuLabel(
                text = format.sourceNote.orEmpty(),
                fontSize = 12.sp,
                color = summaryColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    Spacer(
        Modifier
            .fillMaxWidth()
            .height(0.5.dp)
            .background(dividerColor),
    )
}

@Composable
private fun MenuRatePanel(
    modifier: Modifier,
    candidate: MenuTrackCandidate,
    palette: MenuPalette,
    hoveredId: String?,
    enabled: Boolean,
    onBoundsChanged: (String, MenuBounds?, Boolean) -> Unit,
    onSelect: (MenuTrackCandidate) -> Unit,
) {
    Column(
        modifier.pointerInput(Unit) { detectTapGestures {} }
            .verticalScroll(rememberScrollState())
            .padding(vertical = 6.dp),
    ) {
        candidate.rateOptions.forEach { rate ->
            val selectable = enabled && rate.available
            key(rate.id, selectable) {
                DisposableEffect(Unit) { onDispose { onBoundsChanged(rate.id, null, false) } }
                val hovered = hoveredId == rate.id
                val color = when {
                    !selectable -> palette.disabledColor
                    rate.selected || hovered -> palette.accentColor
                    else -> palette.contentColor
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .onGloballyPositioned { coords ->
                            val b = coords.boundsInWindow()
                            onBoundsChanged(rate.id, MenuBounds(b.left, b.top, b.right, b.bottom), selectable)
                        }
                        .background(if (hovered) palette.hoverFill else Color.Transparent)
                        .selectable(rate.selected, enabled = selectable, role = Role.RadioButton, onClick = { onSelect(rate) })
                        .semantics { contentDescription = candidate.title + "，" + rate.title }
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (rate.selected) {
                        CheckmarkIcon(tint = color, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(3.dp))
                    }
                    MenuLabel(
                        text = rate.title, color = color, fontSize = 14.sp,
                        fontWeight = if (rate.selected || hovered) FontWeight.SemiBold else FontWeight.Medium,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun MenuCandidateRow(
    candidate: MenuTrackCandidate,
    compactMode: Boolean,
    isGlass: Boolean,
    enabled: Boolean,
    isHovered: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    contentColor: Color,
    summaryColor: Color,
    disabledColor: Color,
    accentColor: Color,
    hoverFill: Color,
    expanded: Boolean,
    arrowHovered: Boolean,
    onBoundsChanged: (MenuBounds) -> Unit,
    onArrowBoundsChanged: (MenuBounds) -> Unit,
    onToggle: () -> Unit,
    onClick: () -> Unit,
) {
    val multi = candidate.rateOptions.isNotEmpty()
    val startPad = when {
        multi -> 10.dp
        isGlass && compactMode -> 10.dp
        isGlass -> 14.dp
        compactMode -> QUICK_MENU_START_PAD
        else -> MENU_INSIDE_H_PAD
    }
    val endPad = when {
        multi -> 0.dp
        isGlass && compactMode -> 16.dp
        isGlass -> 14.dp
        compactMode -> QUICK_MENU_END_PAD
        else -> MENU_INSIDE_H_PAD
    }
    val topPad = when {
        isGlass && compactMode -> 9.dp
        isGlass -> 11.dp
        compactMode -> if (isFirst) 11.dp else QUICK_MENU_V_PAD
        else -> if (isFirst) 14.dp else MENU_MIDDLE_V_PAD
    }
    val bottomPad = when {
        isGlass && compactMode -> 9.dp
        isGlass -> 11.dp
        compactMode -> if (isLast) 11.dp else QUICK_MENU_V_PAD
        else -> if (isLast) 14.dp else MENU_MIDDLE_V_PAD
    }
    val showAccent = if (compactMode) isHovered else candidate.selected
    val titleColor = when {
        !enabled -> disabledColor
        isGlass -> Color.White
        showAccent -> accentColor
        else -> contentColor
    }
    val subColor = when {
        !enabled -> disabledColor
        isGlass -> Color.White.copy(alpha = if (candidate.selected || isHovered) 0.86f else 0.70f)
        candidate.selected -> accentColor.copy(alpha = 0.85f)
        else -> summaryColor
    }
    val rowDesc = buildString {
        append(candidate.title)
        if ((!compactMode || multi) && !candidate.subtitle.isNullOrBlank()) {
            append("，")
            append(candidate.subtitle)
        }
        if (candidate.selected) append("，当前已选")
        if (!enabled) append("，不可用")
    }
    val glassRowShape = if (compactMode) RoundedCornerShape(12.dp) else RoundedCornerShape(14.dp)
    val rowBackground = when {
        isHovered && enabled -> hoverFill
        isGlass && !compactMode && candidate.selected && enabled -> Color.White.copy(alpha = 0.11f)
        else -> Color.Transparent
    }
    val tierBounds = Modifier.onGloballyPositioned { coords ->
        val b = coords.boundsInWindow()
        onBoundsChanged(MenuBounds(b.left, b.top, b.right, b.bottom))
    }
    val baseModifier = Modifier.fillMaxWidth().then(if (multi) Modifier else tierBounds)
    val styledModifier = if (isGlass) {
        baseModifier
            .padding(horizontal = if (compactMode) 6.dp else 10.dp, vertical = 2.dp)
            .clip(glassRowShape)
            .background(rowBackground, glassRowShape)
    } else {
        baseModifier.background(rowBackground)
    }

    Row(modifier = styledModifier, verticalAlignment = Alignment.CenterVertically) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.weight(1f)
                .then(if (multi) tierBounds else Modifier)
                .selectable(
                    selected = candidate.selected,
                    enabled = enabled,
                    role = Role.RadioButton,
                    onClick = onClick,
                )
                .semantics {
                    contentDescription = rowDesc
                    selected = candidate.selected
                    if (!enabled) disabled()
                }
                .padding(
                    start = startPad,
                    end = endPad,
                    top = topPad,
                    bottom = bottomPad,
                ),
        ) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    MenuLabel(
                        text = candidate.title,
                        fontSize = if (compactMode) 14.sp else if (isGlass) 16.sp else MENU_BODY1_SIZE,
                        fontWeight = if (showAccent || isHovered) FontWeight.SemiBold else FontWeight.Medium,
                        color = titleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!candidate.badgeTag.isNullOrBlank() && !(multi && compactMode)) {
                        Spacer(Modifier.width(6.dp))
                        MenuLabel(
                            text = candidate.badgeTag,
                            fontSize = 11.sp,
                            color = if (isGlass) Color.White.copy(alpha = if (showAccent) 0.88f else 0.70f) else if (showAccent) accentColor else summaryColor,
                            maxLines = 1,
                        )
                    }
                }
                if ((!compactMode || multi) && !candidate.subtitle.isNullOrBlank()) {
                    MenuLabel(
                        text = if (compactMode) "多采样率 · " + candidate.rateOptions.size + " 档" else candidate.subtitle,
                        fontSize = if (compactMode) 11.sp else MENU_BODY2_SIZE,
                        color = subColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!compactMode && !multi && candidate.selected) {
                CheckmarkIcon(
                    tint = if (!enabled) disabledColor else if (isGlass) Color.White else accentColor,
                    modifier = Modifier
                        .padding(start = MENU_CHECK_START_PAD)
                        .size(MENU_CHECK_SIZE),
                )
            }
        }
        if (multi) {
            val description = (if (expanded) "收起" else "展开") + candidate.title + "采样率"
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .onGloballyPositioned { coords ->
                        val b = coords.boundsInWindow()
                        onArrowBoundsChanged(MenuBounds(b.left, b.top, b.right, b.bottom))
                    }
                    .clip(CircleShape)
                    .background(if (arrowHovered) hoverFill else Color.Transparent)
                    .clickable(enabled = enabled, role = Role.Button, onClick = onToggle)
                    .semantics { contentDescription = description },
                contentAlignment = Alignment.Center,
            ) {
                MenuRateDisclosureIcon(expanded, if (expanded || arrowHovered) titleColor else subColor)
            }
        }
    }
}

// The tagged host keeps the Miuix variable symbol but strips the older Basic ArrowRight.
// Keep that optional ABI out of the plugin's direct DEX references.
private val menuRateChevron: ImageVector? by lazy {
    runCatching {
        val loader = MenuRateLayout::class.java.classLoader
        val group = Class.forName("top.yukonga.miuix.kmp.icon.MiuixIcons\$Symbol", false, loader)
        val getter = Class.forName("top.yukonga.miuix.kmp.icon.symbol.ExpandMore1Kt", false, loader)
        val symbol = getter.getMethod("getExpandMore1", group).invoke(null, group.getField("INSTANCE").get(null))
            ?: return@runCatching null
        val weight = symbol.javaClass.getMethod("getDefaultWeight").invoke(symbol) as Float
        val converter = Class.forName("top.yukonga.miuix.kmp.symbol.SymbolKt", false, loader)
        val convert = converter.methods.singleOrNull {
            it.name.startsWith("toImageVector-") &&
                it.returnType == ImageVector::class.java &&
                it.parameterTypes.contentEquals(arrayOf(symbol.javaClass, java.lang.Float.TYPE, java.lang.Float.TYPE))
        } ?: return@runCatching null
        convert.invoke(null, symbol, weight, 24f) as? ImageVector
    }.getOrNull()
}

@Composable
private fun MenuRateDisclosureIcon(expanded: Boolean, tint: Color) {
    val vector = menuRateChevron
    if (vector != null) {
        Icon(
            imageVector = vector,
            contentDescription = null,
            modifier = Modifier.size(20.dp).rotate(if (expanded) 180f else 0f),
            tint = tint,
        )
    } else {
        val context = LocalContext.current
        val res = if (expanded) android.R.drawable.arrow_up_float else android.R.drawable.arrow_down_float
        val drawable = remember(context, res) { context.getDrawable(res)?.mutate() }
        if (drawable != null) NativeDrawableIcon(drawable, tint, Modifier.size(20.dp))
    }
}

@Composable
private fun MenuExitTakeoverRow(
    compactMode: Boolean,
    isGlass: Boolean,
    isHovered: Boolean,
    isLast: Boolean,
    contentColor: Color,
    summaryColor: Color,
    accentColor: Color,
    hoverFill: Color,
    onBoundsChanged: (MenuBounds) -> Unit,
    onClick: () -> Unit,
) {
    val startPad = when {
        isGlass && compactMode -> 10.dp
        isGlass -> 14.dp
        compactMode -> QUICK_MENU_START_PAD
        else -> MENU_INSIDE_H_PAD
    }
    val endPad = when {
        isGlass && compactMode -> 16.dp
        isGlass -> 14.dp
        compactMode -> QUICK_MENU_END_PAD
        else -> MENU_INSIDE_H_PAD
    }
    val topPad = when {
        isGlass && compactMode -> 9.dp
        isGlass -> 11.dp
        compactMode -> QUICK_MENU_V_PAD
        else -> MENU_MIDDLE_V_PAD
    }
    val bottomPad = when {
        isGlass && compactMode -> 9.dp
        isGlass -> 11.dp
        compactMode -> if (isLast) 11.dp else QUICK_MENU_V_PAD
        else -> if (isLast) 14.dp else MENU_MIDDLE_V_PAD
    }
    val glassRowShape = if (compactMode) RoundedCornerShape(12.dp) else RoundedCornerShape(14.dp)
    val baseModifier = Modifier
        .fillMaxWidth()
        .onGloballyPositioned { coords ->
            val b = coords.boundsInWindow()
            onBoundsChanged(MenuBounds(b.left, b.top, b.right, b.bottom))
        }
    val styledModifier = if (isGlass) {
        baseModifier
            .padding(horizontal = if (compactMode) 6.dp else 10.dp, vertical = 2.dp)
            .clip(glassRowShape)
            .background(if (isHovered) hoverFill else Color.Transparent, glassRowShape)
    } else {
        baseModifier.background(if (isHovered) hoverFill else Color.Transparent)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = styledModifier
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "仅本次播放使用 Apple Music 默认音质" }
            .padding(
                start = startPad,
                end = endPad,
                top = topPad,
                bottom = bottomPad,
            ),
    ) {
        Column(Modifier.weight(1f)) {
            MenuLabel(
                text = "恢复默认音质",
                fontSize = if (compactMode) 14.sp else if (isGlass) 16.sp else MENU_BODY1_SIZE,
                fontWeight = if (isHovered) FontWeight.SemiBold else FontWeight.Medium,
                color = if (isGlass) Color.White else if (compactMode && isHovered) accentColor else contentColor,
            )
            if (!compactMode) {
                MenuLabel(
                    text = "仅对本次播放生效",
                    fontSize = MENU_BODY2_SIZE,
                    color = if (isGlass) Color.White.copy(alpha = 0.70f) else summaryColor,
                )
            }
        }
    }
}

@Composable
private fun MenuNativeFooterButtons(
    settingsLabel: String,
    okLabel: String,
    isAppleNative: Boolean,
    isGlass: Boolean,
    backdropSession: AmppBackdropSession?,
    palette: MenuPalette,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (isGlass) {
        // Exact match to Kifranei GlassAudioQualityCard / GlassDeleteConfirmation:
        // Host LiquidButton pills (48dp height, 10dp spacing):
        // left secondary = translucent glass (white @ 0.15f, white 17sp SemiBold),
        // right primary = bright white glass pill (white @ 0.95f, black 17sp SemiBold).
        val buttonHeight = KifraneiMenuVisualSpec.BUTTON_HEIGHT_DP.dp
        val secondaryTint = Color.White.copy(alpha = KifraneiMenuVisualSpec.SECONDARY_BUTTON_ALPHA)
        val primaryTint = Color.White.copy(alpha = KifraneiMenuVisualSpec.PRIMARY_BUTTON_ALPHA)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 22.dp, end = 22.dp, top = 12.dp, bottom = 22.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.weight(1f)) {
                HostLiquidButton(
                    onClick = onOpenSettings,
                    session = backdropSession,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(buttonHeight)
                        .semantics { contentDescription = settingsLabel },
                    surfaceColor = secondaryTint,
                    fallback = {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(buttonHeight)
                                .clip(CircleShape)
                                .background(secondaryTint, CircleShape)
                                .border(0.5.dp, Color.White.copy(alpha = 0.28f), CircleShape)
                                .clickable(role = Role.Button, onClick = onOpenSettings)
                                .semantics { contentDescription = settingsLabel },
                            contentAlignment = Alignment.Center,
                        ) {
                            MenuLabel(
                                text = settingsLabel,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                maxLines = 1,
                            )
                        }
                    },
                ) {
                    MenuLabel(
                        text = settingsLabel,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 1,
                    )
                }
            }
            Box(Modifier.weight(1f)) {
                HostLiquidButton(
                    onClick = onDismiss,
                    session = backdropSession,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(buttonHeight)
                        .semantics { contentDescription = okLabel },
                    surfaceColor = primaryTint,
                    fallback = {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(buttonHeight)
                                .clip(CircleShape)
                                .background(primaryTint, CircleShape)
                                .clickable(role = Role.Button, onClick = onDismiss)
                                .semantics { contentDescription = okLabel },
                            contentAlignment = Alignment.Center,
                        ) {
                            MenuLabel(
                                text = okLabel,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.Black,
                                maxLines = 1,
                            )
                        }
                    },
                ) {
                    MenuLabel(
                        text = okLabel,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.Black,
                        maxLines = 1,
                    )
                }
            }
        }
        return
    }
    if (isAppleNative) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button, onClick = onOpenSettings)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .semantics { contentDescription = settingsLabel },
            ) {
                MenuLabel(
                    text = settingsLabel,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.accentColor,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(4.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button, onClick = onDismiss)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .semantics { contentDescription = okLabel },
            ) {
                MenuLabel(
                    text = okLabel,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.accentColor,
                    maxLines = 1,
                )
            }
        }
        return
    }

    val pillShape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 42.dp)
                .clip(pillShape)
                .background(palette.secondaryBg, pillShape)
                .clickable(role = Role.Button, onClick = onOpenSettings)
                .semantics { contentDescription = settingsLabel },
            contentAlignment = Alignment.Center,
        ) {
            MenuLabel(
                text = settingsLabel,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = palette.contentColor,
                maxLines = 1,
            )
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 42.dp)
                .clip(pillShape)
                .background(palette.primaryBg, pillShape)
                .clickable(role = Role.Button, onClick = onDismiss)
                .semantics { contentDescription = okLabel },
            contentAlignment = Alignment.Center,
        ) {
            MenuLabel(
                text = okLabel,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.primaryText,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun NativeDrawableIcon(
    drawable: Drawable,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val filter = remember(tint) { PorterDuffColorFilter(tint.toArgb(), PorterDuff.Mode.SRC_IN) }
    Canvas(modifier) {
        val canvas = drawContext.canvas.nativeCanvas
        val save = canvas.save()
        try {
            drawable.colorFilter = filter
            val iw = drawable.intrinsicWidth.takeIf { it > 0 } ?: size.width.roundToInt().coerceAtLeast(1)
            val ih = drawable.intrinsicHeight.takeIf { it > 0 } ?: size.height.roundToInt().coerceAtLeast(1)
            val aspect = iw.toFloat() / ih.toFloat()
            val drawW = minOf(size.width, size.height * aspect)
            val drawH = drawW / aspect
            canvas.translate((size.width - drawW) * 0.5f, (size.height - drawH) * 0.5f)
            drawable.setBounds(0, 0, drawW.roundToInt().coerceAtLeast(1), drawH.roundToInt().coerceAtLeast(1))
            drawable.draw(canvas)
        } finally {
            drawable.colorFilter = null
            canvas.restoreToCount(save)
        }
    }
}
