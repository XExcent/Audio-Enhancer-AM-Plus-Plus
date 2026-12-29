package com.excent.audioenhancer

import android.view.MotionEvent
import android.view.View
import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginHook
import dev.amenhancer.plugin.api.PluginHooks
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier

/** Keep the player's bottom sheet out of a gesture that started on the active Sing control. */
internal class SliderTouchGuard<T : Any>(
    private val active: () -> Boolean,
    private val disallowIntercept: (T, Boolean) -> Unit,
) {
    private var owner: WeakReference<T>? = null

    fun afterTouch(view: T, action: Int, consumed: Boolean) {
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                release()
                if (consumed && active()) {
                    owner = WeakReference(view)
                    disallowIntercept(view, true)
                }
            }
            // The host can turn Sing off, or return false, while handling the final event.
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (owner?.get() === view) release()
        }
    }

    fun release() {
        val view = owner?.get()
        owner = null
        if (view != null) disallowIntercept(view, false)
    }
}

/** Translate the lyrics control position without changing the host's global minimum or animations. */
internal class SingLyricsSlider(
    private val config: () -> SingConfig,
    private val active: () -> Boolean,
    private val onDrag: (Float) -> Unit,
) {
    private val dragging = ThreadLocal<Boolean>()
    private val touchGuard = SliderTouchGuard<View>(active) { view, disallow ->
        view.parent?.requestDisallowInterceptTouchEvent(disallow)
    }
    private var pressed: WeakReference<View>? = null
    private var pressedAt = 0L
    private var tapReadyAt = Long.MIN_VALUE
    private var inTapRelease = false
    private var draggingControl = false

    fun cancelTap() {
        pressed = null
        tapReadyAt = Long.MIN_VALUE
        inTapRelease = false
    }

    fun releaseTouch() {
        cancelTap()
        touchGuard.release()
    }

    // Only acknowledge a real, accepted tap released from this exact control (not an
    // abandoned ACTION_DOWN, long-press, drag, or unrelated programmatic mode toggle).
    fun confirmToggle() {
        val view = pressed?.get() ?: return
        val ready = inTapRelease || (tapReadyAt != Long.MIN_VALUE
            && android.os.SystemClock.uptimeMillis() - tapReadyAt in 0L..120L)
        cancelTap()
        if (draggingControl || !ready) return
        view.post {
            if (!view.isShown || !view.isEnabled) return@post
            view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            if (view.animation?.hasEnded() == false || !android.animation.ValueAnimator.areAnimatorsEnabled()) return@post
            val center = android.view.animation.Animation.RELATIVE_TO_SELF
            view.startAnimation(android.view.animation.ScaleAnimation(1f, 0.92f, 1f, 0.92f,
                center, 0.5f, center, 0.5f).apply {
                duration = 80L
                repeatCount = 1
                repeatMode = android.view.animation.Animation.REVERSE
            })
        }
    }

    private var floor = 0f

    fun currentPosition(): Float {
        val cfg = config()
        // Invert both halves of mapNativeSlider. For independent mixes use their gain difference.
        val position = if (cfg.twoWaySlider) {
            (1f + cfg.vocalVolume - cfg.accompanimentVolume) * 0.5f
        } else cfg.vocalVolume
        return hostPosition(position.coerceIn(0f, 1f))
    }

    fun level(raw: Float): Float {
        val cfg = config()
        return when {
            cfg.allowZeroFloor && raw <= maxOf(0.005f, floor + 0.002f) -> 0f
            cfg.twoWaySlider && raw >= 0.995f -> 1f
            else -> raw.coerceIn(0f, 1f)
        }
    }

    // Apple Music treats a fraction of exactly 1 on release as a request to exit Sing.
    // Keep the view one float below that threshold, while the mixer receives exactly 1.
    fun hostPosition(level: Float): Float =
        if (level == 1f && config().twoWaySlider) Math.nextDown(1f) else level

    fun install(control: Class<*>, api: PluginHooks, group: HookGroup, gestureName: String?): Boolean {
        val floatType = Float::class.javaPrimitiveType!!
        floor = control.declaredFields.filter { Modifier.isStatic(it.modifiers) && it.type == floatType }
            .mapNotNull { runCatching { it.isAccessible = true; it.getFloat(null) }.getOrNull() }
            .filter { it in 0.02f..0.25f }.distinct().singleOrNull() ?: 0f

        val setter = control.getDeclaredMethod("setSliderFraction", floatType)
        // The anonymous listener is absent from MemberClasses. Its suffix varies by build.
        val scanned = gestureName?.let { name ->
            runCatching { Class.forName(name, false, control.classLoader) }.getOrNull()
        }
        val candidates = listOfNotNull(scanned).asSequence() + control.declaredClasses.asSequence() +
            sequenceOf("e", "g").mapNotNull { suffix ->
                runCatching { Class.forName("${control.name}\$$suffix", false, control.classLoader) }.getOrNull()
            }
        val scroll = candidates.distinct()
            .filter { View.OnTouchListener::class.java.isAssignableFrom(it) }
            .filter { listener -> listener.declaredFields.any { it.type == control } }
            .mapNotNull {
                runCatching {
                    it.getDeclaredMethod("onScroll", MotionEvent::class.java, MotionEvent::class.java, floatType, floatType)
                }.getOrNull()
            }.firstOrNull() ?: return false

        // Only setters reached from this gesture should affect the mix. The same setter is
        // also used during expand/collapse animations, including when Sing is first enabled.
        group.add(api.intercept(scroll, false) { chain ->
            if (!active() || dragging.get() == true) return@intercept chain.proceed()
            draggingControl = true
            cancelTap()
            dragging.set(true)
            try {
                chain.proceed()
            } finally {
                dragging.remove()
            }
        })
        group.add(api.hook(setter, false, object : PluginHook {
            override fun before(call: PluginCall) {
                if (dragging.get() != true || !active()) return
                val raw = call.arguments.firstOrNull() as? Float ?: return
                if (!raw.isFinite()) return
                val value = level(raw)
                call.arguments[0] = hostPosition(value)
                onDrag(value)
            }
        }))
        // onScroll is too late: the sheet can intercept the very first MOVE before
        // GestureDetector sees it. Observe DOWN without replacing the native listener.
        val touch = scroll.declaringClass.getDeclaredMethod("onTouch", View::class.java, MotionEvent::class.java)
        group.add(api.observe(touch, object : PluginObserver {
            override fun before(call: PluginObservation) {
                val event = call.arguments[1] as? MotionEvent ?: return
                val view = call.arguments[0] as? View
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        pressed = if (view != null) WeakReference(view) else null
                        pressedAt = event.eventTime
                        tapReadyAt = Long.MIN_VALUE
                        inTapRelease = false
                        draggingControl = false
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!draggingControl && view != null && pressed?.get() === view
                            && event.eventTime - pressedAt in 0L..500L) {
                            inTapRelease = true
                            tapReadyAt = event.eventTime
                        } else {
                            cancelTap()
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> cancelTap()
                }
            }

            override fun after(call: PluginObservation) {
                val event = call.arguments[1] as? MotionEvent ?: return
                if (event.actionMasked == MotionEvent.ACTION_UP) inTapRelease = false
                val view = call.arguments[0] as? View ?: return
                touchGuard.afterTouch(view, event.actionMasked, call.result == true)
            }
        }))
        return true
    }
}
