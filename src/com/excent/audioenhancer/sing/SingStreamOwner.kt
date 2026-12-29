package com.excent.audioenhancer.sing

import java.lang.ref.WeakReference

/** The audio processor serializes handoff. Only the passthrough probe is lock-free. */
internal class SingStreamOwner {
    @Volatile private var reference: WeakReference<Any>? = null
    private var lastFeedMs = 0L
    val current get() = reference?.get()
    val retired get() = reference != null && current == null

    fun clear() {
        reference = null
        lastFeedMs = 0L
    }

    fun accepts(owner: Any?): Boolean {
        val held = current
        return owner == null || held == null || held === owner
    }

    inline fun acquire(owner: Any?, nowMs: Long, active: Boolean?, ended: () -> Boolean,
                       buffered: () -> Boolean, reset: () -> Unit): Boolean {
        if (owner == null) return true
        val held = current
        if (held === owner) {
            lastFeedMs = nowMs
            return true
        }
        if (held != null && active == true && !ended() && buffered()) return false
        // With no backend there is no end receipt. Keep the current deck
        // through the same idle window used by an active stream.
        val inactiveOrEnded = active != null && (!active || ended())
        if (held != null && !inactiveOrEnded && nowMs - lastFeedMs < 450L) return false
        if (active == true && reference != null) reset()
        reference = WeakReference(owner)
        lastFeedMs = nowMs
        return true
    }
}
