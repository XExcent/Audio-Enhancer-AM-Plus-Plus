package com.excent.audioenhancer

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import com.excent.audioenhancer.ui.chrome.PlayerChromeArbitrator
import kotlin.math.sin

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

/** Animate only while separated audio advances. Delegates to pure [PlayerChromeArbitrator.WaveMotionStateMachine]. */
internal class SingBadgeMotion {
    private val machine = PlayerChromeArbitrator.WaveMotionStateMachine()

    fun active(count: Long, now: Long, animations: Boolean): Boolean =
        machine.step(count, now, animations)
}

/** One instance per karaoke_badge, independent of the optional quality menu.
 * Paint in the common parent's overlay. Never change native alpha, mask,
 * content, tags, constraints, click targets or accessibility listeners. */
internal class SingBadgeSlot(
    private val badge: View,
    private val source: TextView,
    private val title: String,
    private val processor: SingAudioProcessor,
    private val timer: () -> LyricsControls?,
) : View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener, Runnable, AutoCloseable {
    private val token = Any()
    private var parent: ViewGroup? = null
    private var observer: ViewTreeObserver? = null
    private var content = SingSlotContent.EMPTY
    private var indicator: Indicator? = null
    private var motion = SingBadgeMotion()
    private var since = 0L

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
                since = SystemClock.uptimeMillis()
                motion = SingBadgeMotion()
                indicator = Indicator(source, title).also { group.overlay.add(it) }
                run()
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
        if (content == SingSlotContent.GLOW) {
            refresh()
            if (content == SingSlotContent.GLOW) {
                timer()?.singGlow(badge, true)
                group.postDelayed(this, 250L)
            }
            return
        }
        val icon = indicator ?: return
        if (!group.isShown || group.windowVisibility != View.VISIBLE || !SingBadgeState.isSingEnabled ||
            badge.visibility == View.VISIBLE) {
            refresh()
            return
        }
        val now = SystemClock.uptimeMillis()
        val animations = ValueAnimator.areAnimatorsEnabled()
        val playing = motion.active(processor.separatedFrames, now, animations)
        val progress = if (animations) ((now - since) / 260f).coerceIn(0f, 1f) else 1f
        icon.frame(now, playing, progress)
        // Output can arrive in batches. Back off while paused and stop on hide/detach.
        group.postDelayed(this, if (playing || progress < 1f) 42L else 250L)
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
            strokeCap = Paint.Cap.ROUND
        }
        private val textWidth = paint.measureText(title)
        private val baseline = -(paint.ascent() + paint.descent()) * .5f
        private var phase = 0f
        private var moving = false

        fun frame(now: Long, playing: Boolean, progress: Float) {
            val opacity = (142 * progress).toInt()
            if (!moving && !playing && paint.alpha == opacity) return
            moving = playing
            phase = (now % 1200L) * .005235988f
            paint.alpha = opacity
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            if (bounds.isEmpty || paint.alpha == 0) return
            val unit = paint.textSize / 16f
            val width = textWidth + 22f * unit
            if (width <= 0f) return
            val scale = minOf(1f, bounds.width() / width, bounds.height() / (19f * unit))
            val save = canvas.save()
            canvas.translate(bounds.exactCenterX(), bounds.exactCenterY())
            canvas.scale(scale, scale)
            canvas.translate(-width / 2f, 0f)
            paint.style = Paint.Style.FILL
            canvas.drawText(title, 22f * unit, baseline, paint)
            canvas.scale(unit, unit)
            // Upright capsule microphone and two independently pulsing sound bars.
            canvas.drawRoundRect(2.5f, -7f, 7.5f, 2f, 2.5f, 2.5f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.55f
            canvas.drawArc(.5f, -5f, 9.5f, 4f, 0f, 180f, false, paint)
            canvas.drawLine(5f, 4f, 5f, 7f, paint)
            canvas.drawLine(3f, 7f, 7f, 7f, paint)
            for (i in 0..1) {
                val x = 12.5f + i * 3.1f
                val h = if (moving) 2.6f + 1.65f * sin(phase * (i + 2) + i * 1.6f) else 2.8f - i
                canvas.drawLine(x, -1.4f - h, x, -1.4f + h, paint)
            }
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
        @Deprecated("Android drawable compatibility")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
