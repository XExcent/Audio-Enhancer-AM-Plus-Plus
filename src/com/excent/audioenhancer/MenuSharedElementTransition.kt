package com.excent.audioenhancer

/**
 * Pure geometry & fail-open coordinator for the two independent optional shared-element transitions:
 * 1. Short-press full menu shared-element transition (`config.shortPressSharedElementEnabled`)
 * 2. Long-press quick menu shared-element transition (`config.longPressSharedElementEnabled`)
 *
 * If disabled, or if anchor/menu bounds are invalid or runtime interpolation throws,
 * callers immediately fall back to native Miuix `ListPopupDefaults` animation.
 */
internal data class MenuSharedElementFrame(
    val active: Boolean,
    val translationX: Float,
    val translationY: Float,
    val scaleX: Float,
    val scaleY: Float,
    val cornerRadiusDp: Float,
    val contentAlpha: Float,
    val anchorOverlayAlpha: Float,
    val fallbackToNativeAnimation: Boolean,
)

internal object MenuSharedElementTransition {
    private const val MIN_SCALE = 0.12f
    private const val MAX_RATIO = 20f

    fun isEligible(
        config: MenuConfig,
        mode: MenuPresentationMode,
        anchorBounds: MenuBounds?,
        menuBounds: MenuBounds?,
        failedBefore: Boolean,
    ): Boolean {
        if (failedBefore || !config.sharedElementEnabled(mode)) return false
        if (anchorBounds == null || menuBounds == null) return false
        if (!anchorBounds.isValid() || !menuBounds.isValid()) return false
        val ratioX = menuBounds.width / anchorBounds.width
        val ratioY = menuBounds.height / anchorBounds.height
        if (!ratioX.isFinite() || !ratioY.isFinite() || ratioX > MAX_RATIO || ratioY > MAX_RATIO) {
            return false
        }
        return true
    }

    /**
     * Computes a single shared-element frame for [progress] in `0f..1f`.
     * Never throws; returns a native-animation fallback frame on any invalid input.
     */
    fun evaluate(
        config: MenuConfig,
        mode: MenuPresentationMode,
        anchorBounds: MenuBounds?,
        menuBounds: MenuBounds?,
        progress: Float,
        targetCornerRadiusDp: Float,
        failedBefore: Boolean,
    ): MenuSharedElementFrame {
        if (!progress.isFinite() || !isEligible(config, mode, anchorBounds, menuBounds, failedBefore)) {
            return nativeFallbackFrame(targetCornerRadiusDp)
        }
        val anchor = anchorBounds!!
        val menu = menuBounds!!
        val t = progress.coerceIn(0f, 1f)
        val startScaleX = (anchor.width / menu.width).coerceIn(MIN_SCALE, 1f)
        val startScaleY = (anchor.height / menu.height).coerceIn(MIN_SCALE, 1f)
        val startTx = anchor.centerX - menu.centerX
        val startTy = anchor.centerY - menu.centerY
        val startCornerDp = if (mode == MenuPresentationMode.LONG_PRESS_QUICK) 10f else 8f

        val scaleX = lerp(startScaleX, 1f, t)
        val scaleY = lerp(startScaleY, 1f, t)
        val tx = lerp(startTx, 0f, t)
        val ty = lerp(startTy, 0f, t)
        val cornerDp = lerp(startCornerDp, targetCornerRadiusDp, t)
        val contentAlpha = ((t - 0.18f) / 0.82f).coerceIn(0f, 1f)
        val anchorOverlayAlpha = (1f - t * 2.2f).coerceIn(0f, 1f)

        if (!scaleX.isFinite() || !scaleY.isFinite() || !tx.isFinite() || !ty.isFinite()) {
            return nativeFallbackFrame(targetCornerRadiusDp)
        }
        return MenuSharedElementFrame(
            active = true,
            translationX = tx,
            translationY = ty,
            scaleX = scaleX,
            scaleY = scaleY,
            cornerRadiusDp = cornerDp,
            contentAlpha = contentAlpha,
            anchorOverlayAlpha = anchorOverlayAlpha,
            fallbackToNativeAnimation = false,
        )
    }

    fun nativeFallbackFrame(targetCornerRadiusDp: Float): MenuSharedElementFrame = MenuSharedElementFrame(
        active = false,
        translationX = 0f,
        translationY = 0f,
        scaleX = 1f,
        scaleY = 1f,
        cornerRadiusDp = targetCornerRadiusDp,
        contentAlpha = 1f,
        anchorOverlayAlpha = 0f,
        fallbackToNativeAnimation = true,
    )

    private fun lerp(start: Float, end: Float, fraction: Float): Float =
        start + (end - start) * fraction
}
