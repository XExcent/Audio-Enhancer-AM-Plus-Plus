package com.excent.audioenhancer

import kotlin.math.abs
import kotlin.math.roundToInt

/** One stereo frame advances both stems once, before the output resampler. */
internal class SingGainEnvelope {
    var vocal = 1f
        private set
    var accompaniment = 1f
        private set
    private var targetV = 1f
    private var targetA = 1f
    private var startV = 1f
    private var startA = 1f
    private var length = 0
    private var stepV = 0f
    private var stepA = 0f
    private var left = 0
    private var started = false
    private var entering = false

    fun reset() {
        started = false
        entering = false
        left = 0
    }

    fun prepare(v: Float, a: Float, rate: Int, smooth: Boolean, fadeIn: Boolean) {
        if (!started) {
            started = true
            entering = fadeIn
            vocal = 1f
            accompaniment = 1f
            target(v, a, if (fadeIn) rate * 3 / 5 else 0)
        } else if (v != targetV || a != targetA) {
            entering = false
            val delta = maxOf(abs(vocal - v), abs(accompaniment - a))
            val ms = (350 * delta).coerceIn(120f, 400f)
            target(v, a, if (smooth) (rate * ms / 1000).roundToInt() else 0)
        } else if (!smooth && !entering && left > 0) {
            target(v, a, 0)
        }
    }

    fun exit(frames: Int) {
        entering = false
        target(1f, 1f, frames)
    }

    private fun target(v: Float, a: Float, frames: Int) {
        targetV = v
        targetA = a
        left = frames
        if (frames == 0) {
            vocal = v
            accompaniment = a
        } else {
            startV = vocal
            startA = accompaniment
            length = frames
            stepV = (v - vocal) / frames
            stepA = (a - accompaniment) / frames
        }
    }

    fun advance() {
        if (left == 0) return
        if (--left == 0) {
            vocal = targetV
            accompaniment = targetA
            entering = false
        } else {
            val position = length - left
            vocal = startV + position * stepV
            accompaniment = startA + position * stepA
        }
    }
}
