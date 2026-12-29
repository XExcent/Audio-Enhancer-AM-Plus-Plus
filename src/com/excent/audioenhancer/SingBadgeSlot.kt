package com.excent.audioenhancer

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import com.excent.audioenhancer.ui.chrome.PlayerChromeArbitrator

/** The native badge owns the entire interval from VISIBLE through its last fade. */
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

/** One instance per karaoke_badge, independent of the optional quality menu.
 * Paint in the common parent's overlay. Never change native alpha, mask,
 * content, tags, constraints, click targets or accessibility listeners. */
internal class SingBadgeSlot(
    private val badge: View,
    private val source: TextView,
    private val title: String,
    private val timer: () -> LyricsControls?,
) : View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener, Runnable, AutoCloseable {
    private val token = Any()
    private var parent: ViewGroup? = null
    private var observer: ViewTreeObserver? = null
    private var content = SingSlotContent.EMPTY
    private var indicator: Indicator? = null

    init { badge.addOnAttachStateChangeListener(this) }

    fun refresh() {
        if (!badge.isAttachedToWindow) return
        val group = badge.parent as? ViewGroup ?: return
        if (!SingBadgeState.isSingBadgeAvoidanceActive && badge.visibility != View.VISIBLE) {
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
        if (!SingBadgeState.isSingBadgeAvoidanceActive && badge.visibility != View.VISIBLE) stop()
        else parent?.let(::sync)
        return true
    }

    private fun sync(group: ViewGroup) {
        val next = SingSlotContent.resolve(
            group.windowVisibility == View.VISIBLE && group.isShown && group.width > 0 && badge.height > 0,
            badge.visibility == View.VISIBLE, SingBadgeState.isSingEnabled
        )
        if (next != content) {
            clearContent()
            content = next
            if (next == SingSlotContent.GLOW) {
                SingBadgeState.nativeGlow(token, true)
                timer()?.singGlow(badge, true)
                // Window hiding can suppress pre-draw even though the view
                // remains attached. Release the hold on that path as well.
                group.postDelayed(this, 250L)
            } else if (next == SingSlotContent.DIM) {
                indicator = Indicator(source, title).also { group.overlay.add(it) }
            }
        }
        indicator?.let {
            val bounds = it.bounds
            if (bounds.top != badge.top || bounds.bottom != badge.bottom || bounds.right != group.width)
                it.setBounds(0, badge.top, group.width, badge.bottom)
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
        parent?.removeCallbacks(this)
        indicator?.let { parent?.overlay?.remove(it) }
        indicator = null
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

    private class Indicator(source: TextView, private val title: String) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = source.typeface
            textSize = source.textSize
            color = Color.WHITE
            alpha = 142
            textAlign = Paint.Align.CENTER
        }
        private val textWidth = paint.measureText(title)
        private val lineHeight = paint.descent() - paint.ascent()
        private val baseline = -(paint.ascent() + paint.descent()) * .5f

        override fun draw(canvas: Canvas) {
            if (bounds.isEmpty || textWidth <= 0f || lineHeight <= 0f) return
            val scale = minOf(1f, bounds.width() / textWidth, bounds.height() / lineHeight)
            val save = canvas.save()
            canvas.translate(bounds.exactCenterX(), bounds.exactCenterY())
            canvas.scale(scale, scale)
            canvas.drawText(title, 0f, baseline, paint)
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
        @Deprecated("Android drawable compatibility")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
