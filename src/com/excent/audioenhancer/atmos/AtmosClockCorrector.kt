package com.excent.audioenhancer.atmos

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Clock follower that keeps the Atmos output aligned with the host player.
 *
 * Small drifts are removed by slipping at most [maxSlipPerSecond] frames per
 * second (dropping or repeating single frames, inaudible at 48 kHz); a drift
 * beyond [hardResyncMs] asks for a hard re-seek instead of a long slip.
 */
internal class AtmosClockCorrector(
    private val softThresholdMs: Long = SOFT_THRESHOLD_MS,
    private val hardResyncMs: Long = HARD_RESYNC_MS,
    private val maxSlipPerSecond: Float = MAX_SLIP_PER_SECOND,
) {
    /** Fractional frames still to slip: positive drops, negative repeats. */
    private var accumulator = 0f

    /** Last signed drift in ms (ours minus host). */
    var lastDriftMs: Long = 0L
        private set

    /** True when the last [update] asked for a hard re-seek. */
    var needsResync: Boolean = false
        private set

    /**
     * Feeds a new drift measurement and returns the slip to apply while writing
     * the next [framesToWrite] frames, as a signed frame count to accumulate.
     */
    fun update(driftMs: Long, framesToWrite: Int): Float {
        lastDriftMs = driftMs
        needsResync = abs(driftMs) >= hardResyncMs
        val magnitude = abs(driftMs)
        val slipPerSecond = if (magnitude < softThresholdMs) {
            0f
        } else {
            // Proportional inside the soft band: 5 ms of correction per second at the threshold.
            maxSlipPerSecond * ((magnitude - softThresholdMs + 1f) / (hardResyncMs - softThresholdMs)).coerceIn(0f, 1f)
        }
        val slip = slipPerSecond * framesToWrite / OpenJocDecoder.SAMPLE_RATE
        return if (driftMs > 0) slip else -slip
    }

    /**
     * Consumes accumulated slip: returns how many frames to drop (positive) or
     * repeat (negative) while writing the next block.
     */
    fun takeSlip(incoming: Float): Int {
        accumulator += incoming
        val whole = accumulator.roundToInt()
        accumulator -= whole
        return whole
    }

    fun reset() {
        accumulator = 0f
        needsResync = false
        lastDriftMs = 0L
    }

    companion object {
        const val SOFT_THRESHOLD_MS = 20L
        const val HARD_RESYNC_MS = 120L
        const val MAX_SLIP_PER_SECOND = 240f
    }
}
