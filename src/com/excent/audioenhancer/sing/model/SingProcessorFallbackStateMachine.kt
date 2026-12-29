package com.excent.audioenhancer.sing.model

/** Engine deadlines are guarded by the engine lock. Processor fault receipts
 * are guarded separately by the processor monitor, including across flush. */
class SingProcessorFallbackStateMachine {
    class Deadline {
        private var since = Long.MIN_VALUE
        @Volatile var shortTailBypass = false
            private set

        fun reset() {
            shortTailBypass = false
            progress()
        }

        fun progress(nowMs: Long = Long.MIN_VALUE) { since = nowMs }

        fun runnable(ended: Boolean, buffered: Long, window: Int) = ended || buffered >= window

        fun expired(nowMs: Long, running: Boolean, written: Long, read: Long,
                    input: Long, ended: Boolean, window: Int): Boolean {
            if (!running || written > read || read >= input) {
                progress()
                return false
            }
            if (since == Long.MIN_VALUE) since = nowMs
            // Only EOS proves the partial first window cannot fill. Give
            // zero-padded inference one second before draining in order.
            val short = ended && written == 0L && input < window
            if (nowMs - since < (if (short) 1000L else 4000L)) return false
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
