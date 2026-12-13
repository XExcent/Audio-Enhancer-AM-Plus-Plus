package com.excent.audioenhancer.atmos

/** A sampled head and a cumulative write count must refer to the same flush epoch. */
internal object PlaybackSafety {
    @JvmStatic fun queued(written: Long, played: Long) = (written - played).coerceAtLeast(0L)

    enum class Route { PRELOAD, WAIT, ALLOW, REJECT }

    @JvmStatic fun route(headphonesOnly: Boolean, playing: Boolean, accepted: Boolean?, expired: Boolean): Route =
        when {
            !playing -> Route.PRELOAD
            !headphonesOnly || accepted == true -> Route.ALLOW
            accepted == null && !expired -> Route.WAIT
            else -> Route.REJECT
        }
}

/** Renderer volume messages are dispatched synchronously, but the Float may be reboxed. */
internal class VolumeDispatch {
    private val target = ThreadLocal<Any>()

    fun owns(renderer: Any) = target.get() === renderer

    fun send(renderer: Any, action: Runnable) {
        val previous = target.get()
        target.set(renderer)
        try {
            action.run()
        } finally {
            if (previous == null) target.remove() else target.set(previous)
        }
    }
}
