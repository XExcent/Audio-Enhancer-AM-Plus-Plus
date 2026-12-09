/*
 * Ported from Sing for Android (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Adapted for AM++ AudioEnhancer with badge-avoidance coordination (2026-12-09).
 */
package com.excent.audioenhancer

import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared thread-safe media clock offset holder used by SVAudioRendererV2.getPositionUs()
 * so lyrics stay synchronized while the Sing AI pipeline buffers or processes chunks.
 */
object SingClockSync {
    @Volatile var isBuffering: Boolean = false
    @Volatile var bufferingOffsetUs: Long = 0L
    @Volatile var latencyOffsetUs: Long = 0L

    @JvmStatic
    fun reset() {
        isBuffering = false
        bufferingOffsetUs = 0L
        latencyOffsetUs = 0L
    }

    @JvmStatic
    fun adjustPositionUs(rawPositionUs: Long): Long {
        if (rawPositionUs <= 0L) return rawPositionUs
        val offset = (if (isBuffering) bufferingOffsetUs else 0L) + latencyOffsetUs
        if (offset <= 0L) return rawPositionUs
        return (rawPositionUs - offset).coerceAtLeast(0L)
    }
}

/**
 * Shared live Sing UI avoidance state so both [PlayerBadgeBinder] (when extended badge / menu is ON)
 * and [SingPipelineHooks] (when extended badge / menu is OFF) yield the quality badge slot to
 * Apple Music's native "唱歌模式已开启 / Sing" pill while Sing separation is actively running.
 */
object SingBadgeState {
    private val listeners = CopyOnWriteArrayList<Runnable>()
    private val activeBadgeBinders = AtomicInteger(0)
    private val managedViews = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())

    @Volatile
    var isSingBadgeAvoidanceActive: Boolean = false
        private set

    @JvmStatic
    val hasActiveBadgeBinder: Boolean
        get() = activeBadgeBinders.get() > 0

    @JvmStatic
    fun registerBadgeBinder(): AutoCloseable {
        activeBadgeBinders.incrementAndGet()
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                activeBadgeBinders.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
            }
        }
    }

    @JvmStatic
    fun markManagedView(view: Any?) {
        if (view != null) managedViews[view] = true
    }

    @JvmStatic
    fun unmarkManagedView(view: Any?) {
        if (view != null) managedViews.remove(view)
    }

    @JvmStatic
    fun isManagedView(view: Any?): Boolean = view != null && managedViews.containsKey(view)

    @JvmStatic
    fun setActive(active: Boolean) {
        if (isSingBadgeAvoidanceActive == active) return
        isSingBadgeAvoidanceActive = active
        for (listener in listeners) {
            try {
                listener.run()
            } catch (_: Throwable) {}
        }
    }

    @JvmStatic
    fun addListener(listener: Runnable): AutoCloseable {
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }
}
