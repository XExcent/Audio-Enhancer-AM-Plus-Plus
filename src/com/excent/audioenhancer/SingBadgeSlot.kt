package com.excent.audioenhancer

import android.animation.ValueAnimator
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import com.excent.audioenhancer.host.SingBadgeHost
import com.excent.audioenhancer.ui.chrome.PlayerChromeArbitrator
import com.excent.audioenhancer.ui.chrome.SingBadgeTransitionStateMachine
import com.excent.audioenhancer.ui.chrome.SingIosBadgeDrawable

/** The native badge owns the entire interval from VISIBLE through its last fade when fallback is active. */
internal enum class SingSlotContent {
    EMPTY, GLOW, DIM;

    companion object {
        @JvmStatic fun resolve(shown: Boolean, nativeVisible: Boolean, enabled: Boolean): SingSlotContent =
            when (PlayerChromeArbitrator.resolveSingOverlay(shown, nativeVisible, enabled)) {
                PlayerChromeArbitrator.SingOverlayState.EMPTY -> EMPTY
                PlayerChromeArbitrator.SingOverlayState.GLOW -> GLOW
                PlayerChromeArbitrator.SingOverlayState.DIM -> DIM
            }
    }
}

/**
 * One instance per {@code karaoke_badge}, independent of the optional quality menu.
 * Renders the iOS 17.7 {@code SingIndicatorView} lifecycle in the common parent's overlay while
 * sharing a single session state machine across Now Playing and Lyrics layouts.
 */
internal class SingBadgeSlot @JvmOverloads constructor(
    private val badge: View,
    private val source: TextView,
    private val title: String,
    private val timer: () -> LyricsControls?,
    private val transition: SingBadgeTransitionStateMachine = SingBadgeTransitionStateMachine(),
    private val hostPackage: String? = null,
) : View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener, Runnable, AutoCloseable {
    private val token = Any()
    private val fadeTick = Runnable { onFadeTick() }
    private var parent: ViewGroup? = null
    private var observer: ViewTreeObserver? = null
    private var content = SingSlotContent.EMPTY
    private var indicator: SingIosBadgeDrawable? = null
    private var fadeScheduled = false

    init { badge.addOnAttachStateChangeListener(this) }

    val isContainerShown: Boolean
        get() {
            val group = badge.parent as? ViewGroup ?: return false
            return isShownOnScreen(group)
        }

    fun refresh() {
        if (!badge.isAttachedToWindow) return
        val group = badge.parent as? ViewGroup ?: return
        val nativeActive = !SingBadgeState.isIosTakeoverActive && badge.visibility == View.VISIBLE
        if (!SingBadgeState.isSingBadgeAvoidanceActive && !nativeActive
            && indicator == null && !transition.isSessionActive
        ) {
            stop()
            return
        }
        if (parent !== group || observer?.isAlive != true) {
            stop()
            parent = group
            observer = badge.viewTreeObserver.also { it.addOnPreDrawListener(this) }
        }
        sync(group)
    }

    override fun onPreDraw(): Boolean {
        val nativeActive = !SingBadgeState.isIosTakeoverActive && badge.visibility == View.VISIBLE
        if (!SingBadgeState.isSingBadgeAvoidanceActive && !nativeActive
            && indicator == null && !transition.isSessionActive
        ) {
            stop()
        } else {
            parent?.let(::sync)
        }
        return true
    }

    private fun isShownOnScreen(group: ViewGroup): Boolean {
        if (group.windowVisibility != View.VISIBLE || !group.isShown || group.width <= 0) return false
        if (badge.height <= 0 && group.height <= 0) return false
        var v: View? = group
        while (v != null) {
            if (!(v.alpha > 0f)) return false
            v = v.parent as? View
        }
        return true
    }

    private fun sync(group: ViewGroup) {
        val shown = isShownOnScreen(group)
        val iosTakeover = SingBadgeState.isIosTakeoverActive
        if (iosTakeover && badge.visibility == View.VISIBLE) {
            badge.animate()?.cancel()
            badge.alpha = 0f
            badge.visibility = View.INVISIBLE
        }
        val nativeVisible = !iosTakeover && badge.visibility == View.VISIBLE
        val overlayState = PlayerChromeArbitrator.resolveSingOverlay(
            shown, nativeVisible, SingBadgeState.isSingEnabled
        )
        val next = when (overlayState) {
            PlayerChromeArbitrator.SingOverlayState.EMPTY -> SingSlotContent.EMPTY
            PlayerChromeArbitrator.SingOverlayState.GLOW -> SingSlotContent.GLOW
            PlayerChromeArbitrator.SingOverlayState.DIM -> SingSlotContent.DIM
        }
        if (next != content) {
            val previous = content
            content = next
            if (previous == SingSlotContent.GLOW) {
                group.removeCallbacks(this)
                timer()?.singGlow(badge, false)
                SingBadgeState.nativeGlow(token, false)
            }
            if (next == SingSlotContent.GLOW) {
                SingBadgeState.nativeGlow(token, true)
                timer()?.singGlow(badge, true)
                group.postDelayed(this, 250L)
            }
        }

        val singEnabled = SingBadgeState.isSingEnabled
        val avoidanceActive = SingBadgeState.isSingBadgeAvoidanceActive
        val exitSeq = SingBadgeState.transitionSeq
        val qualityYielding = singEnabled && shown && !nativeVisible
            && SingBadgeHost.isSiblingQualityBadgeVisible(badge, hostPackage)
        val frame = transition.sync(
            token,
            exitSeq,
            singEnabled,
            avoidanceActive,
            nativeVisible,
            shown,
            qualityYielding,
            SystemClock.uptimeMillis(),
            ValueAnimator.areAnimatorsEnabled(),
        )
        applyTransitionFrame(group, frame)
        if (frame.exitCompleted) {
            SingBadgeState.completeExit(exitSeq)
        }
    }

    private fun applyTransitionFrame(group: ViewGroup, frame: SingBadgeTransitionStateMachine.Frame) {
        if (frame.visible) {
            val current = indicator ?: SingIosBadgeDrawable(
                source,
                title,
                group.resources.displayMetrics.density,
                SingBadgeHost.resolveBaseColor(badge, hostPackage),
            ).also {
                indicator = it
                group.overlay.add(it)
            }
            val top = if (badge.height > 0) badge.top else 0
            val bottom = if (badge.height > 0) badge.bottom else group.height
            val bounds = current.bounds
            if (bounds.top != top || bounds.bottom != bottom || bounds.right != group.width) {
                current.setBounds(0, top, group.width, bottom)
            }
            current.updateFrame(frame)
        } else {
            indicator?.let { group.overlay.remove(it) }
            indicator = null
        }
        if (frame.animating) {
            if (!fadeScheduled) {
                fadeScheduled = true
                group.postOnAnimation(fadeTick)
            }
        } else {
            cancelFadeTick(group)
        }
    }

    private fun onFadeTick() {
        fadeScheduled = false
        val group = parent ?: return
        if (!badge.isAttachedToWindow) {
            stop()
            return
        }
        sync(group)
        val nativeActive = !SingBadgeState.isIosTakeoverActive && badge.visibility == View.VISIBLE
        if (indicator == null && !fadeScheduled && !SingBadgeState.isSingBadgeAvoidanceActive && !nativeActive) {
            stop()
        }
    }

    private fun cancelFadeTick(group: ViewGroup) {
        if (fadeScheduled) {
            fadeScheduled = false
            group.removeCallbacks(fadeTick)
        }
    }

    override fun run() {
        val group = parent ?: return
        if (content != SingSlotContent.GLOW) return
        refresh()
        if (content == SingSlotContent.GLOW) {
            timer()?.singGlow(badge, true)
            group.postDelayed(this, 250L)
        }
    }

    private fun clearContent() {
        val previous = content
        content = SingSlotContent.EMPTY
        parent?.let {
            it.removeCallbacks(this)
            cancelFadeTick(it)
            indicator?.let { d -> it.overlay.remove(d) }
        }
        indicator = null
        fadeScheduled = false
        transition.detachSlot(token)
        if (previous == SingSlotContent.GLOW) {
            timer()?.singGlow(badge, false)
            SingBadgeState.nativeGlow(token, false)
        }
    }

    private fun stop() {
        observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
        observer = null
        clearContent()
        parent = null
    }

    override fun onViewAttachedToWindow(v: View) = refresh()
    override fun onViewDetachedFromWindow(v: View) = stop()
    override fun close() {
        badge.removeOnAttachStateChangeListener(this)
        stop()
    }
}
