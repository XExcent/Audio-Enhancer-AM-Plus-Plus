package com.excent.audioenhancer.sing.model

/** Engine deadlines are guarded by the engine lock. Processor fault receipts
 * are guarded separately by the processor monitor, including across flush. */
class SingProcessorFallbackStateMachine {
    class Deadline {
        private var since = Long.MIN_VALUE
        private var lastPassAt = Long.MIN_VALUE
        private var activeGeneration = Long.MIN_VALUE
        private var activePasses = 1
        private var completedPasses = 0
        @Volatile var shortTailBypass = false
            private set

        fun reset() {
            shortTailBypass = false
            activeGeneration = Long.MIN_VALUE
            activePasses = 1
            completedPasses = 0
            progress()
        }

        fun progress(nowMs: Long = Long.MIN_VALUE) {
            since = nowMs
            lastPassAt = nowMs
            completedPasses = 0
        }

        fun beginWork(generation: Long, passes: Int) {
            activeGeneration = generation
            activePasses = passes.coerceIn(1, 4)
            completedPasses = 0
        }

        /**
         * Records a completed intermediate MDX pass for {@code generation}. Extends only the
         * per-pass stall anchor (never the hard total watchdog) and ignores stale generations or
         * duplicate/out-of-range pass reports.
         */
        fun recordPassProgress(nowMs: Long, generation: Long, completed: Int, totalPasses: Int): Boolean {
            val p = totalPasses.coerceIn(1, 4)
            if (p <= 1 || generation != activeGeneration || completed <= completedPasses || completed >= p) {
                return false
            }
            completedPasses = completed
            activePasses = p
            if (since != Long.MIN_VALUE && nowMs >= since) {
                lastPassAt = maxOf(lastPassAt, nowMs)
            }
            return true
        }

        fun runnable(ended: Boolean, buffered: Long, window: Int) = ended || buffered >= window

        @JvmOverloads
        fun expired(nowMs: Long, running: Boolean, written: Long, read: Long,
                    input: Long, ended: Boolean, window: Int,
                    passes: Int = activePasses, generation: Long = activeGeneration): Boolean {
            if (!running || written > read || read >= input) {
                progress()
                return false
            }
            if (since == Long.MIN_VALUE) {
                since = nowMs
                lastPassAt = nowMs
            }
            val p = passes.coerceIn(1, 4)
            // Only EOS proves the partial first window cannot fill. Give 1x zero-padded
            // inference 1s (normal 4s); multi-pass MDX may advance per-pass within a strict
            // hard total watchdog so a stalled pass 1 still fails fast and slow devices fallback.
            val short = ended && written == 0L && input < window
            val passBudget = if (short) 1000L else 4000L
            val totalBudget = if (short) when {
                p >= 4 -> 3500L
                p >= 2 -> 2000L
                else -> 1000L
            } else when {
                p >= 4 -> 8000L
                p >= 2 -> 6000L
                else -> 4000L
            }
            val stallAnchor = if (generation == activeGeneration && lastPassAt != Long.MIN_VALUE) lastPassAt else since
            if (nowMs - since < totalBudget && nowMs - stallAnchor < passBudget) return false
            shortTailBypass = short
            return true
        }
    }

    private var reported = false
    private var fatal = false
    var pending: Throwable? = null
        private set
    @Volatile var generation = 0L
        private set

    fun enable() { fatal = false; reported = false }
    fun resetStream() { if (!fatal) reported = false }
    fun flush() { pending = null }
    fun isFatal(token: Long) = fatal && generation == token
    fun bypassing(token: Long, active: Boolean) = reported && generation == token && (fatal || active)

    fun report(enabled: Boolean, draining: Boolean, shortTail: Boolean): Boolean {
        if (reported || draining || !enabled || shortTail) return false
        reported = true
        generation++
        return true
    }

    fun latch(error: Throwable) {
        if (pending != null) return
        pending = error
        fatal = true
        reported = true
        generation++
    }
}
