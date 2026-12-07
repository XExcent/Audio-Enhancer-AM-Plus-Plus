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
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlendModeColorFilter
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.DropdownDefaults
import top.yukonga.miuix.kmp.basic.ListPopupDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.Check
import top.yukonga.miuix.kmp.squircle.addSquircleRect
import top.yukonga.miuix.kmp.squircle.isSquircleEnabled
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme
import kotlin.math.roundToInt

internal const val MENU_ITEM_EXIT_TAKEOVER_ID = "__ampp_audio_exit_takeover_current_play__"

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
)

@Composable
internal fun MenuAnchoredOverlayContent(
    state: MenuOverlayUiState,
    hostContext: Context,
    resources: PlayerBadgeResources,
    onMenuBoundsChanged: (MenuBounds) -> Unit,
    onItemBoundsChanged: (String, MenuBounds, Boolean) -> Unit,
    onSelectCandidate: (MenuTrackCandidate) -> Unit,
    onExitTakeover: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismissRequest: () -> Unit,
    onDismissAnimationFinished: () -> Unit,
    onAmppBackdropRuntimeFailed: (Throwable) -> Unit,
) {
    val isDark = isSystemInDarkTheme()
    val density = LocalDensity.current
    val fractionProgress = remember { Animatable(0f) }
    val alphaProgress = remember { Animatable(0f) }
    val dimProgress = remember { Animatable(0f) }
    var measuredSize by remember { mutableStateOf(IntSize.Zero) }
    var measuredMenuBounds by remember { mutableStateOf<MenuBounds?>(null) }
    var sharedElementFailed by remember { mutableStateOf(false) }

    val currentDismissFinished by rememberUpdatedState(onDismissAnimationFinished)
    val disclosure = remember(hostContext, state.mode) {
        if (state.mode == MenuPresentationMode.SHORT_PRESS_FULL) NativeDisclosure.from(hostContext, resources) else null
    }
    val nativeTime = remember { Animatable(0f) }

    LaunchedEffect(state.visible) {
        if (disclosure != null) launch {
            nativeTime.snapTo(0f)
            nativeTime.animateTo(1f, tween(disclosure.duration(state.visible), easing = LinearEasing))
        }
        if (state.visible) {
            launch { fractionProgress.animateTo(1f, ListPopupDefaults.FractionAnimationSpec) }
            launch { alphaProgress.animateTo(1f, ListPopupDefaults.AlphaEnterAnimationSpec) }
            launch { dimProgress.animateTo(1f, ListPopupDefaults.DimEnterAnimationSpec) }
        } else {
            launch { fractionProgress.animateTo(0f, ListPopupDefaults.FractionAnimationSpec) }
            launch { dimProgress.animateTo(0f, ListPopupDefaults.DimExitAnimationSpec) }
            if (disclosure != null && !state.config.shortPressSharedElementEnabled) {
                kotlinx.coroutines.delay(disclosure.duration(false).toLong())
            } else alphaProgress.animateTo(0f, ListPopupDefaults.AlphaExitAnimationSpec)
            currentDismissFinished()
        }
    }

    val gapPx = with(density) { 10.dp.roundToPx() }
    val marginPx = with(density) { 12.dp.roundToPx() }

    MiuixTheme(colors = if (isDark) darkColorScheme() else lightColorScheme()) {
        val activeBackdrop = state.backdropSession
        val isGlass = state.materialDecision.tier == MenuMaterialTier.AMPP_BOTTOM_BAR_GLASS &&
            activeBackdrop != null
        val isAppleNative = state.materialDecision.tier == MenuMaterialTier.APPLE_MUSIC_BOTTOM_BAR
        val cornerDp = remember(isGlass, isAppleNative, hostContext) {
            when {
                isGlass -> 22f
                isAppleNative -> resources.nativeCornerRadiusDp(hostContext)
                else -> 16f
            }
        }

        val placement = remember(state.anchorBounds, state.safeWindowBounds, measuredSize, gapPx, marginPx) {
            MenuAnchorLayout.calculate(
                anchor = state.anchorBounds,
                safeWindow = state.safeWindowBounds,
                popupWidth = measuredSize.width.coerceAtLeast(1),
                popupHeight = measuredSize.height.coerceAtLeast(1),
                gapPx = gapPx,
                marginPx = marginPx,
            )
        }

        val sharedFrame = remember(
            state.config,
            state.mode,
            state.anchorBounds,
            measuredMenuBounds,
            fractionProgress.value,
            cornerDp,
            sharedElementFailed,
        ) {
            runCatching {
                MenuSharedElementTransition.evaluate(
                    config = state.config,
                    mode = state.mode,
                    anchorBounds = state.anchorBounds,
                    menuBounds = measuredMenuBounds,
                    progress = fractionProgress.value,
                    targetCornerRadiusDp = cornerDp,
                    failedBefore = sharedElementFailed,
                )
            }.getOrElse {
                sharedElementFailed = true
                MenuSharedElementTransition.nativeFallbackFrame(cornerDp)
            }
        }

        val squircleEnabled = isSquircleEnabled()
        val shape = remember(sharedFrame.cornerRadiusDp, isGlass, isAppleNative, squircleEnabled, density) {
            if (isGlass || isAppleNative || !squircleEnabled) {
                // com.kyant.backdrop lens refraction requires Outline.Rounded (RoundedCornerShape).
                RoundedCornerShape(sharedFrame.cornerRadiusDp.dp)
            } else {
                val radiusPx = with(density) { sharedFrame.cornerRadiusDp.dp.toPx() }
                GenericShape { size, _ ->
                    addSquircleRect(
                        width = size.width,
                        height = size.height,
                        cornerRadius = radiusPx,
                        squircleEnabled = true,
                    )
                }
            }
        }

        Box(Modifier.fillMaxSize()) {
            // Dim scrim: tap outside dismisses cleanly.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        alpha = dimProgress.value * when {
                            isGlass -> 0.32f
                            isAppleNative -> 0.40f
                            else -> 1f
                        }
                    }
                    .background(if (isGlass || isAppleNative) Color.Black else MiuixTheme.colorScheme.windowDimming)
                    .pointerInput(state.visible) {
                        detectTapGestures(onTap = { if (state.visible) onDismissRequest() })
                    },
            )

            // Anchored same-window floating container.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .layout { measurable, constraints ->
                        val maxPopupWidth = (state.safeWindowBounds.width - marginPx * 2f)
                            .roundToInt()
                            .coerceIn(
                                with(density) { ListPopupDefaults.MinWidth.roundToPx() }.coerceAtMost(constraints.maxWidth),
                                with(density) {
                                    (if (state.mode == MenuPresentationMode.SHORT_PRESS_FULL) 320.dp else 288.dp).roundToPx()
                                }.coerceAtMost(constraints.maxWidth),
                            )
                        val maxPopupHeight = (state.safeWindowBounds.height - marginPx * 2f)
                            .roundToInt()
                            .coerceIn(
                                with(density) { ListPopupDefaults.MinPopupHeight.roundToPx() }.coerceAtMost(constraints.maxHeight),
                                constraints.maxHeight,
                            )
                        val placeable = measurable.measure(
                            constraints.copy(
                                minWidth = with(density) { ListPopupDefaults.MinWidth.roundToPx() }.coerceAtMost(maxPopupWidth),
                                maxWidth = maxPopupWidth,
                                minHeight = 0,
                                maxHeight = maxPopupHeight,
                            ),
                        )
                        val newSize = IntSize(placeable.width, placeable.height)
                        if (measuredSize != newSize) measuredSize = newSize
                        val pos = MenuAnchorLayout.calculate(
                            anchor = state.anchorBounds,
                            safeWindow = state.safeWindowBounds,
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
                            // Native Miuix 0.9.4-rc01 ListPopupContent animation curve.
                            val f = fractionProgress.value
                            val s = 0.15f + 0.85f * f
                            scaleX = s
                            scaleY = s
                            alpha = alphaProgress.value
                            transformOrigin = TransformOrigin(placement.pivotFractionX, placement.pivotFractionY)
                        }
                    }

                val materialModifier = when {
                    isGlass -> {
                        MenuMaterialResolver.applyAmppBottomBarGlassModifier(
                            modifier = baseSurfaceModifier,
                            session = activeBackdrop,
                            shape = shape,
                            density = density,
                            panelBlurDp = state.materialDecision.panelBlurDp,
                            isDark = isDark,
                            onFailure = onAmppBackdropRuntimeFailed,
                        ) ?: miuixSurfaceModifier(baseSurfaceModifier, shape, MiuixTheme.colorScheme.surfaceContainer)
                    }
                    isAppleNative && state.materialDecision.appleMusicSurfaceColor != null -> {
                        MenuMaterialResolver.appleMusicBottomBarModifier(
                            modifier = baseSurfaceModifier,
                            shape = shape,
                            surfaceColorArgb = state.materialDecision.appleMusicSurfaceColor,
                            dividerColorArgb = resources.nativeSurfaceStrokeColor(hostContext),
                        )
                    }
                    else -> miuixSurfaceModifier(baseSurfaceModifier, shape, MiuixTheme.colorScheme.surfaceContainer)
                }

                val contentColor = when {
                    isGlass -> if (isDark) Color.White else Color(0xFF141414)
                    isAppleNative -> Color(resources.nativeLabelColor(hostContext))
                    else -> MiuixTheme.colorScheme.onSurfaceContainer
                }
                val summaryColor = when {
                    isGlass -> if (isDark) Color.White.copy(alpha = 0.72f) else Color(0xFF141414).copy(alpha = 0.68f)
                    isAppleNative -> Color(resources.nativeSecondaryLabelColor(hostContext))
                    else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
                }
                val disabledColor = if (isAppleNative) {
                    summaryColor.copy(alpha = 0.55f)
                } else {
                    MiuixTheme.colorScheme.disabledOnSecondaryVariant
                }
                val accentColor = if (isAppleNative) {
                    Color(resources.nativeAccentColor(hostContext))
                } else {
                    MiuixTheme.colorScheme.primary
                }
                val dividerColor = when {
                    isGlass -> if (isDark) Color.White.copy(alpha = 0.16f) else Color.Black.copy(alpha = 0.10f)
                    isAppleNative -> Color(resources.nativeDividerColor(hostContext))
                    else -> MiuixTheme.colorScheme.dividerLine
                }
                val hoverFill = when {
                    isGlass -> if (isDark) Color.White.copy(alpha = 0.16f) else Color.Black.copy(alpha = 0.08f)
                    isAppleNative -> Color(resources.nativeHighlightColor(hostContext))
                    else -> MiuixTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f)
                }

                Column(
                    modifier = materialModifier
                        .widthIn(
                            min = ListPopupDefaults.MinWidth,
                            max = if (state.mode == MenuPresentationMode.SHORT_PRESS_FULL) 320.dp else 288.dp,
                        )
                        .alpha(if (sharedFrame.active) sharedFrame.contentAlpha else 1f)
                        .pointerInput(Unit) {
                            // Consume taps inside the card so they don't hit the outside scrim.
                            detectTapGestures {}
                        },
                ) {
                    MenuHeaderSection(
                        mode = state.mode,
                        snapshot = state.snapshot,
                        hostContext = hostContext,
                        resources = resources,
                        inCancelZone = state.dragging && state.inCancelZone,
                        isAppleNative = isAppleNative,
                        contentColor = contentColor,
                        summaryColor = summaryColor,
                        accentColor = accentColor,
                        dividerColor = dividerColor,
                    )

                    // Scrollable candidate & quick-action list following Miuix 0.9.4-rc01 DropdownImpl spacing.
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        val candidates = state.snapshot.orderedCandidates
                        val showExitRow = state.snapshot.takeoverState.canExitForCurrentPlay()
                        val totalRows = candidates.size + (if (showExitRow) 1 else 0)

                        if (candidates.isEmpty()) {
                            val emptyMessage = state.snapshot.switchUnavailableReason?.takeIf { it.isNotBlank() }
                                ?: "当前播放暂无可切换音轨候选"
                            Text(
                                text = emptyMessage,
                                fontSize = MiuixTheme.textStyles.body2.fontSize,
                                color = summaryColor,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = DropdownDefaults.InsideHorizontalPadding, vertical = 14.dp),
                            )
                        } else {
                            candidates.forEachIndexed { index, candidate ->
                                if (isAppleNative && index > 0) {
                                    Spacer(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(start = 16.dp)
                                            .height(0.5.dp)
                                            .background(dividerColor),
                                    )
                                }
                                val rowEnabled = candidate.available && state.snapshot.canSwitchTrack
                                val isHovered = state.hoveredItemId == candidate.id
                                MenuCandidateRow(
                                    candidate = candidate,
                                    enabled = rowEnabled,
                                    isHovered = isHovered,
                                    isFirst = index == 0,
                                    isLast = index == totalRows - 1,
                                    contentColor = contentColor,
                                    summaryColor = summaryColor,
                                    disabledColor = disabledColor,
                                    accentColor = accentColor,
                                    hoverFill = hoverFill,
                                    onBoundsChanged = { bounds -> onItemBoundsChanged(candidate.id, bounds, rowEnabled) },
                                    onClick = { onSelectCandidate(candidate) },
                                )
                            }
                            if (!state.snapshot.canSwitchTrack && !state.snapshot.switchUnavailableReason.isNullOrBlank()) {
                                Text(
                                    text = state.snapshot.switchUnavailableReason,
                                    fontSize = 12.sp,
                                    color = summaryColor,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = DropdownDefaults.InsideHorizontalPadding, vertical = 8.dp),
                                )
                            }
                        }

                        if (showExitRow) {
                            Spacer(
                                Modifier
                                    .fillMaxWidth()
                                    .height(0.5.dp)
                                    .background(dividerColor),
                            )
                            val isHovered = state.hoveredItemId == MENU_ITEM_EXIT_TAKEOVER_ID
                            MenuExitTakeoverRow(
                                isHovered = isHovered,
                                isLast = true,
                                contentColor = contentColor,
                                summaryColor = summaryColor,
                                hoverFill = hoverFill,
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
                                .background(dividerColor),
                        )
                        Text(
                            text = state.feedbackMessage,
                            fontSize = 12.sp,
                            color = summaryColor,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = DropdownDefaults.InsideHorizontalPadding, vertical = 8.dp),
                        )
                    }

                    // Short-press full menu reuses Apple Music 1626 native disclosure action buttons (Settings + OK).
                    if (state.mode == MenuPresentationMode.SHORT_PRESS_FULL) {
                        Spacer(
                            Modifier
                                .fillMaxWidth()
                                .height(0.5.dp)
                                .background(dividerColor),
                        )
                        if (disclosure != null) AndroidView(
                            factory = { disclosure.buttons },
                            modifier = Modifier.fillMaxWidth(),
                            update = {
                                disclosure.settings.setOnClickListener { onOpenSettings() }
                                disclosure.ok.setOnClickListener { onDismissRequest() }
                            },
                        ) else MenuNativeFooterButtons(
                            settingsLabel = resources.settingsButtonLabel(hostContext),
                            okLabel = resources.okButtonLabel(hostContext),
                            isGlass = isGlass,
                            isAppleNative = isAppleNative,
                            isDark = isDark,
                            contentColor = contentColor,
                            accentColor = accentColor,
                            onOpenSettings = onOpenSettings,
                            onDismiss = onDismissRequest,
                        )
                    }
                }
            }
        }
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
        takeover.bypassedForCurrentPlay -> "本次播放已退出自动接管"
        takeover.manualOverrideActive -> "本次播放已手动切换"
        takeover.autoTakeoverActive -> "自动接管生效中"
        else -> "自动接管未开启"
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
            Text(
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
                Text(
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
                Text(
                    text = format.sourceNote,
                    fontSize = 14.sp,
                    color = summaryColor,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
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
                horizontal = DropdownDefaults.InsideHorizontalPadding,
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
                    Text(
                        text = title,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (encoding.isNotBlank()) {
                        Text(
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
                Text(
                    text = format.sourceNote,
                    fontSize = 12.sp,
                    color = summaryColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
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
                Column(Modifier.weight(1f)) {
                    Text(
                        text = if (inCancelZone) "松手取消" else title,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (inCancelZone) Color(0xFFFF3B30) else contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (encoding.isNotBlank() && !inCancelZone) "$encoding · $statusText" else statusText,
                        fontSize = 12.sp,
                        color = summaryColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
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
private fun MenuCandidateRow(
    candidate: MenuTrackCandidate,
    enabled: Boolean,
    isHovered: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    contentColor: Color,
    summaryColor: Color,
    disabledColor: Color,
    accentColor: Color,
    hoverFill: Color,
    onBoundsChanged: (MenuBounds) -> Unit,
    onClick: () -> Unit,
) {
    val topPad = if (isFirst) 14.dp else DropdownDefaults.MiddleVerticalPadding
    val bottomPad = if (isLast) 14.dp else DropdownDefaults.MiddleVerticalPadding
    val titleColor = when {
        !enabled -> disabledColor
        candidate.selected -> accentColor
        else -> contentColor
    }
    val subColor = when {
        !enabled -> disabledColor
        candidate.selected -> accentColor.copy(alpha = 0.85f)
        else -> summaryColor
    }
    val rowDesc = buildString {
        append(candidate.title)
        if (!candidate.subtitle.isNullOrBlank()) {
            append("，")
            append(candidate.subtitle)
        }
        if (candidate.selected) append("，当前已选")
        if (!enabled) append("，不可用")
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords ->
                val b = coords.boundsInWindow()
                onBoundsChanged(MenuBounds(b.left, b.top, b.right, b.bottom))
            }
            .background(if (isHovered && enabled) hoverFill else Color.Transparent)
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
                start = DropdownDefaults.InsideHorizontalPadding,
                end = DropdownDefaults.InsideHorizontalPadding,
                top = topPad,
                bottom = bottomPad,
            ),
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = candidate.title,
                    fontSize = MiuixTheme.textStyles.body1.fontSize,
                    fontWeight = if (candidate.selected || isHovered) FontWeight.SemiBold else FontWeight.Medium,
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!candidate.badgeTag.isNullOrBlank()) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = candidate.badgeTag,
                        fontSize = 11.sp,
                        color = if (candidate.selected) accentColor else summaryColor,
                        maxLines = 1,
                    )
                }
            }
            if (!candidate.subtitle.isNullOrBlank()) {
                Text(
                    text = candidate.subtitle,
                    fontSize = MiuixTheme.textStyles.body2.fontSize,
                    color = subColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (candidate.selected) {
            androidx.compose.foundation.Image(
                modifier = Modifier
                    .padding(start = DropdownDefaults.CheckIconStartPadding)
                    .size(DropdownDefaults.CheckIconSize),
                imageVector = MiuixIcons.Basic.Check,
                colorFilter = BlendModeColorFilter(
                    if (enabled) accentColor else disabledColor,
                    BlendMode.SrcIn,
                ),
                contentDescription = null,
            )
        }
    }
}

@Composable
private fun MenuExitTakeoverRow(
    isHovered: Boolean,
    isLast: Boolean,
    contentColor: Color,
    summaryColor: Color,
    hoverFill: Color,
    onBoundsChanged: (MenuBounds) -> Unit,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords ->
                val b = coords.boundsInWindow()
                onBoundsChanged(MenuBounds(b.left, b.top, b.right, b.bottom))
            }
            .background(if (isHovered) hoverFill else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "本次停止接管，仅对当前播放生效" }
            .padding(
                start = DropdownDefaults.InsideHorizontalPadding,
                end = DropdownDefaults.InsideHorizontalPadding,
                top = DropdownDefaults.MiddleVerticalPadding,
                bottom = if (isLast) 14.dp else DropdownDefaults.MiddleVerticalPadding,
            ),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = "本次停止接管",
                fontSize = MiuixTheme.textStyles.body1.fontSize,
                fontWeight = if (isHovered) FontWeight.SemiBold else FontWeight.Medium,
                color = contentColor,
            )
            Text(
                text = "仅本次播放恢复原生选轨",
                fontSize = MiuixTheme.textStyles.body2.fontSize,
                color = summaryColor,
            )
        }
    }
}

@Composable
private fun MenuNativeFooterButtons(
    settingsLabel: String,
    okLabel: String,
    isGlass: Boolean,
    isAppleNative: Boolean,
    isDark: Boolean,
    contentColor: Color,
    accentColor: Color,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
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
                Text(
                    text = settingsLabel,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = accentColor,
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
                Text(
                    text = okLabel,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = accentColor,
                    maxLines = 1,
                )
            }
        }
        return
    }

    val pillShape = RoundedCornerShape(12.dp)
    val secondaryBg = when {
        isGlass -> if (isDark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.08f)
        else -> MiuixTheme.colorScheme.secondaryContainer
    }
    val primaryBg = when {
        isGlass -> if (isDark) Color.White.copy(alpha = 0.90f) else Color(0xFF141414)
        else -> accentColor
    }
    val primaryText = when {
        isGlass -> if (isDark) Color.Black else Color.White
        else -> MiuixTheme.colorScheme.onPrimary
    }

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
                .background(secondaryBg, pillShape)
                .clickable(role = Role.Button, onClick = onOpenSettings)
                .semantics { contentDescription = settingsLabel },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = settingsLabel,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = contentColor,
                maxLines = 1,
            )
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 42.dp)
                .clip(pillShape)
                .background(primaryBg, pillShape)
                .clickable(role = Role.Button, onClick = onDismiss)
                .semantics { contentDescription = okLabel },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = okLabel,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = primaryText,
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
