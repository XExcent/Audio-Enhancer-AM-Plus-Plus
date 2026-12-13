package com.excent.audioenhancer.atmos

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.tanh

/**
 * Output gain plus a soft-knee limiter for the rendered PCM.
 *
 * OpenJOC performs no peak normalization and binaural summation can exceed full
 * scale, so every sample is shaped by [shape]: identity below the knee, a tanh
 * shoulder above it that approaches ±1.0 and, in float arithmetic, saturates at
 * exactly ±1.0 for very loud input. It never exceeds ±1.0.
 * Pure math, applied in place by the pipeline's writer thread.
 */
internal class PcmShaper(
    @Volatile var gain: Float = 1f,
    private val knee: Float = KNEE,
) {
    /** Highest input magnitude observed since the last reset (before limiting). */
    @Volatile
    var peak: Float = 0f
        private set

    fun resetPeak() {
        peak = 0f
    }

    /** Scales and limits interleaved samples in place. */
    fun process(buffer: FloatArray, offset: Int, count: Int) {
        val currentGain = gain
        var highest = peak
        for (index in offset until offset + count) {
            val scaled = buffer[index] * currentGain
            val magnitude = abs(scaled)
            if (magnitude > highest) highest = magnitude
            buffer[index] = shape(scaled)
        }
        peak = highest
    }

    fun shape(sample: Float): Float {
        if (sample.isNaN()) return 0f
        val magnitude = abs(sample)
        if (magnitude <= knee) return sample
        val shoulder = (magnitude - knee) / (1f - knee)
        val limited = knee + (1f - knee) * tanh(shoulder)
        return if (sample < 0f) -limited else limited
    }

    companion object {
        /** -1 dBFS. */
        const val KNEE = 0.89125094f
        const val MIN_GAIN_DB = -24f
        const val MAX_GAIN_DB = 6f

        fun dbToGain(db: Float): Float = 10f.pow(db / 20f)

        fun clampGainDb(db: Float): Float = when {
            db.isNaN() -> 0f
            db < MIN_GAIN_DB -> MIN_GAIN_DB
            db > MAX_GAIN_DB -> MAX_GAIN_DB
            else -> db
        }
    }
}
