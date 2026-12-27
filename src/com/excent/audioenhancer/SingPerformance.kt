package com.excent.audioenhancer

/** Per stream, in model frames. Updated under the engine lock. No timers or inference on the UI thread. */
internal class SingPerformance {
    private var start = -1L
    private var collected = -1L
    private var framesAtCollection = 0L
    private var firstResult = -1L
    private var firstOutput = -1L
    private var firstNs = -1L
    private var totalNs = 0L
    private var inferredFrames = 0L
    private var blocks = 0
    private var waiting = false
    private var gaps = 0
    private var track: java.lang.ref.WeakReference<Any>? = null
    private var lastCounter = 0
    private var underruns: Long? = null

    fun sampleTrack(current: Any, count: Int) {
        if (count < 0) return
        if (track?.get() !== current) {
            track = java.lang.ref.WeakReference(current)
            if (underruns == null) underruns = 0L
        } else if (count >= lastCounter) {
            underruns = (underruns ?: 0L) + (count - lastCounter)
        }
        lastCounter = count
    }

    fun input(now: Long, frames: Long, required: Int, ended: Boolean) {
        if (frames <= 0L) return
        if (start < 0) start = now
        if (collected < 0 && (frames >= required || ended)) {
            framesAtCollection = frames
            collected = now - start
        }
    }

    fun result(ns: Long, stepFrames: Int, ready: Boolean, now: Long) {
        if (start < 0) return
        if (firstNs < 0) firstNs = ns
        totalNs += ns
        inferredFrames += stepFrames
        blocks++
        if (ready && firstResult < 0) firstResult = now - start
    }

    fun output(now: Long, frames: Int) {
        if (frames > 0) {
            if (firstOutput < 0 && start >= 0) firstOutput = now - start
            waiting = false
        } else if (firstOutput >= 0 && !waiting) {
            waiting = true
            gaps++
        }
    }

    fun snapshot(rate: Int, buffered: Long, ready: Long): Snapshot? {
        if (start < 0) return null
        return Snapshot(collected, firstNs, firstResult, firstOutput, blocks,
            if (collected > 0) framesAtCollection * 1000.0 / rate / collected else null,
            if (totalNs > 0) inferredFrames * 1e9 / rate / totalNs else null,
            gaps, buffered * 1000 / rate, ready * 1000 / rate, underruns)
    }

    data class Snapshot(
        val inputMs: Long, val firstInferenceNs: Long, val firstReadyMs: Long, val firstOutputMs: Long,
        val blocks: Int, val inputSpeed: Double?, val backendSpeed: Double?, val gaps: Int,
        val bufferedMs: Long, val readyMs: Long, val underruns: Long?
    )
}
