package com.excent.audioenhancer

import kotlin.math.hypot

/**
 * Window-space axis-aligned rectangle used by gesture hit-testing and shared-element bounds.
 * Kept Android-free so deterministic JVM tests verify every interaction boundary directly.
 */
data class MenuBounds(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f

    fun isValid(): Boolean =
        left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
            width > 0f && height > 0f

    fun contains(x: Float, y: Float, margin: Float = 0f): Boolean =
        isValid() && x >= left - margin && x <= right + margin && y >= top - margin && y <= bottom + margin
}

/**
 * Interactive target registered by the anchored menu for continuous long-press slide hit-testing.
 */
data class MenuHitTarget(
    val id: String,
    val bounds: MenuBounds,
    val enabled: Boolean,
)

/** A delayed open, not an action target. Leaving the arrow only cancels the pending open;
 * an already opened panel must survive the trip through the gap to its rows. */
internal class MenuRateDwell(
    private val schedule: (Runnable) -> Unit,
    private val unschedule: (Runnable) -> Unit,
    private val open: (String) -> Unit,
) {
    private var pending: Runnable? = null
    private var currentArrow: String? = null

    fun hover(id: String?) {
        if (id == currentArrow) return
        cancel()
        if (id == null || !isArrow(id)) return
        currentArrow = id
        val task = object : Runnable {
            override fun run() {
                if (pending !== this) return
                pending = null
                open(id.removePrefix(PREFIX))
            }
        }
        pending = task
        schedule(task)
    }

    fun cancel() {
        pending?.let(unschedule)
        pending = null
        currentArrow = null
    }

    companion object {
        private const val PREFIX = "__ampp_rate_arrow__:"
        fun arrowId(tierId: String) = PREFIX + tierId
        fun isArrow(id: String) = id.startsWith(PREFIX)
    }
}

enum class PlayerBadgeHaptic {
    NONE,
    LONG_PRESS_OPEN,
    SELECTION_TICK,
    CONFIRM,
    CANCEL,
}

enum class PlayerBadgeGesturePhase {
    IDLE,
    PRESSING,
    LONG_PRESS_ACTIVE,
    OPEN_PERSISTENT,
}

sealed class PlayerBadgeGestureEffect {
    data object None : PlayerBadgeGestureEffect()
    data object ForwardNativeClick : PlayerBadgeGestureEffect()
    data object OpenShortPressMenu : PlayerBadgeGestureEffect()
    data class OpenLongPressMenu(val haptic: PlayerBadgeHaptic = PlayerBadgeHaptic.LONG_PRESS_OPEN) : PlayerBadgeGestureEffect()
    data class HoverChanged(
        val hoveredId: String?,
        val inCancelZone: Boolean,
        val haptic: PlayerBadgeHaptic,
    ) : PlayerBadgeGestureEffect()
    data class CommitItem(
        val itemId: String,
        val haptic: PlayerBadgeHaptic = PlayerBadgeHaptic.CONFIRM,
    ) : PlayerBadgeGestureEffect()
    data object KeepMenuOpenForTap : PlayerBadgeGestureEffect()
    data class CancelMenu(val haptic: PlayerBadgeHaptic = PlayerBadgeHaptic.CANCEL) : PlayerBadgeGestureEffect()
}

/**
 * Deterministic state machine implementing iOS Home Screen Quick Actions interaction on the player badge:
 * - Short tap (before long-press timeout): invokes native click when shortPressMenuEnabled == false,
 *   or opens the short-press full menu when shortPressMenuEnabled == true.
 * - Long press (when longPressMenuEnabled == true): opens the anchored quick menu with haptic feedback.
 *   * Slide into an enabled row + release -> immediately commits that row ("滑入松手即选").
 *   * Release in place on the badge (without sliding into an item) -> menu stays open for tapping ("松在原位可继续点选").
 *   * Slide outside both badge & menu + release -> cancels without selection ("滑出取消").
 */
class PlayerBadgeGestureState(
    private val touchSlopPx: Float,
    private val anchorTolerancePx: Float = 12f,
) {
    var phase: PlayerBadgeGesturePhase = PlayerBadgeGesturePhase.IDLE
        private set
    var hoveredItemId: String? = null
        private set
    var inCancelZone: Boolean = false
        private set

    private var downX: Float = 0f
    private var downY: Float = 0f
    private var everEnteredMenu: Boolean = false

    // Bounds include their edges. On the one shared pixel never turn a disclosure into a tier tap.
    private fun hitAt(targets: List<MenuHitTarget>, x: Float, y: Float): MenuHitTarget? {
        var row: MenuHitTarget? = null
        for (target in targets) {
            if (!target.bounds.contains(x, y)) continue
            if (MenuRateDwell.isArrow(target.id)) return target
            if (row == null) row = target
        }
        return row
    }

    fun onDown(x: Float, y: Float, shortPressMenuEnabled: Boolean, longPressMenuEnabled: Boolean): Boolean {
        if (!shortPressMenuEnabled && !longPressMenuEnabled) {
            reset()
            return false
        }
        phase = PlayerBadgeGesturePhase.PRESSING
        downX = x
        downY = y
        hoveredItemId = null
        inCancelZone = false
        everEnteredMenu = false
        return true
    }

    /**
     * Called when the long-press timeout fires while still in PRESSING.
     */
    fun onLongPressTimeout(longPressMenuEnabled: Boolean): PlayerBadgeGestureEffect {
        if (!longPressMenuEnabled || phase != PlayerBadgeGesturePhase.PRESSING) {
            return PlayerBadgeGestureEffect.None
        }
        phase = PlayerBadgeGesturePhase.LONG_PRESS_ACTIVE
        hoveredItemId = null
        inCancelZone = false
        everEnteredMenu = false
        return PlayerBadgeGestureEffect.OpenLongPressMenu(PlayerBadgeHaptic.LONG_PRESS_OPEN)
    }

    /**
     * Called on pointer move in window coordinates.
     */
    fun onMove(
        x: Float,
        y: Float,
        anchorBounds: MenuBounds,
        menuBounds: MenuBounds?,
        targets: List<MenuHitTarget>,
    ): PlayerBadgeGestureEffect {
        return when (phase) {
            PlayerBadgeGesturePhase.PRESSING -> {
                if (hypot((x - downX).toDouble(), (y - downY).toDouble()) > touchSlopPx) {
                    reset()
                }
                PlayerBadgeGestureEffect.None
            }
            PlayerBadgeGesturePhase.LONG_PRESS_ACTIVE -> {
                val hit = hitAt(targets, x, y)
                val insideMenu = hit != null || (menuBounds?.contains(x, y) == true)
                val insideAnchor = anchorBounds.contains(x, y, margin = anchorTolerancePx)
                if (insideMenu) everEnteredMenu = true
                val nextHovered = hit?.takeIf { it.enabled }?.id
                val nextCancelZone = (!insideMenu && !insideAnchor) || (everEnteredMenu && !insideMenu)
                if (nextHovered != hoveredItemId || nextCancelZone != inCancelZone) {
                    val haptic = if (nextHovered != null && nextHovered != hoveredItemId) {
                        PlayerBadgeHaptic.SELECTION_TICK
                    } else {
                        PlayerBadgeHaptic.NONE
                    }
                    hoveredItemId = nextHovered
                    inCancelZone = nextCancelZone
                    PlayerBadgeGestureEffect.HoverChanged(nextHovered, nextCancelZone, haptic)
                } else {
                    PlayerBadgeGestureEffect.None
                }
            }
            PlayerBadgeGesturePhase.IDLE,
            PlayerBadgeGesturePhase.OPEN_PERSISTENT,
            -> PlayerBadgeGestureEffect.None
        }
    }

    /**
     * Called on pointer up in window coordinates.
     */
    fun onUp(
        x: Float,
        y: Float,
        anchorBounds: MenuBounds,
        menuBounds: MenuBounds?,
        targets: List<MenuHitTarget>,
        shortPressMenuEnabled: Boolean,
    ): PlayerBadgeGestureEffect {
        return when (phase) {
            PlayerBadgeGesturePhase.PRESSING -> {
                val withinTap = anchorBounds.contains(x, y, margin = touchSlopPx)
                reset()
                if (!withinTap) {
                    PlayerBadgeGestureEffect.None
                } else if (shortPressMenuEnabled) {
                    PlayerBadgeGestureEffect.OpenShortPressMenu
                } else {
                    PlayerBadgeGestureEffect.ForwardNativeClick
                }
            }
            PlayerBadgeGesturePhase.LONG_PRESS_ACTIVE -> {
                val hit = hitAt(targets, x, y)
                val enabledHit = hit?.takeIf { it.enabled }
                if (enabledHit != null && !MenuRateDwell.isArrow(enabledHit.id)) {
                    reset()
                    return PlayerBadgeGestureEffect.CommitItem(enabledHit.id, PlayerBadgeHaptic.CONFIRM)
                }
                val insideAnchor = anchorBounds.contains(x, y, margin = anchorTolerancePx)
                val insideMenu = hit != null || (menuBounds?.contains(x, y) == true)
                // Release on anchor before sliding into menu (or released in-place on anchor) -> keep open for tapping.
                if (insideAnchor && !everEnteredMenu) {
                    phase = PlayerBadgeGesturePhase.OPEN_PERSISTENT
                    hoveredItemId = null
                    inCancelZone = false
                    return PlayerBadgeGestureEffect.KeepMenuOpenForTap
                }
                // Releasing on an arrow never commits the tier, even before the dwell expires.
                if (insideMenu && hit != null && (!hit.enabled || MenuRateDwell.isArrow(hit.id))) {
                    phase = PlayerBadgeGesturePhase.OPEN_PERSISTENT
                    hoveredItemId = null
                    inCancelZone = false
                    return PlayerBadgeGestureEffect.KeepMenuOpenForTap
                }
                // Slide out of both badge and menu -> cancel.
                reset()
                PlayerBadgeGestureEffect.CancelMenu(PlayerBadgeHaptic.CANCEL)
            }
            PlayerBadgeGesturePhase.IDLE,
            PlayerBadgeGesturePhase.OPEN_PERSISTENT,
            -> PlayerBadgeGestureEffect.None
        }
    }

    fun onCancel(): PlayerBadgeGestureEffect {
        val wasDragging = phase == PlayerBadgeGesturePhase.LONG_PRESS_ACTIVE
        reset()
        return if (wasDragging) PlayerBadgeGestureEffect.CancelMenu(PlayerBadgeHaptic.NONE)
        else PlayerBadgeGestureEffect.None
    }

    fun onMenuDismissed() {
        reset()
    }

    fun reset() {
        phase = PlayerBadgeGesturePhase.IDLE
        hoveredItemId = null
        inCancelZone = false
        everEnteredMenu = false
    }
}
