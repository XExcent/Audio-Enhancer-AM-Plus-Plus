package com.excent.audioenhancer

import org.francasio.sing.audio.backend.InferenceBackend

/** Test-time averaging for stateless MDX. Scratch is allocated only for multiple passes. */
internal class SingMdx {
    private var scratch = FloatArray(0)

    fun infer(backend: InferenceBackend, input: FloatArray, output: FloatArray, count: Int,
              passes: Int, cancelled: () -> Boolean): Boolean =
        infer(backend, input, output, count, passes, null, cancelled)

    fun infer(backend: InferenceBackend, input: FloatArray, output: FloatArray, count: Int,
              passes: Int, onPassDone: ((Int, Int) -> Unit)?, cancelled: () -> Boolean): Boolean {
        require(count > 0 && count % 4 == 0 && input.size >= count && output.size >= count)
        require(passes == 1 || passes == 2 || passes == 4)
        backend.run(input, output)
        if (cancelled()) return false
        if (passes == 1) return true
        onPassDone?.invoke(1, passes)
        if (scratch.size < count) scratch = FloatArray(count)
        // Four planes: L real/imaginary, R real/imaginary. Restore the original
        // tensor even on cancellation. Undo the same transform before averaging.
        for (pass in 1 until passes) {
            val swap = pass >= 2
            val invert = pass % 2 == 1
            transform(input, count, swap, invert)
            try {
                if (cancelled()) return false
                backend.run(input, scratch)
            } finally {
                transform(input, count, swap, invert)
            }
            if (cancelled()) return false
            transform(scratch, count, swap, invert)
            for (i in 0 until count) output[i] += (scratch[i] - output[i]) / (pass + 1)
            if (pass + 1 < passes) onPassDone?.invoke(pass + 1, passes)
        }
        return true
    }

    private fun transform(data: FloatArray, count: Int, swap: Boolean, invert: Boolean) {
        val half = count / 2
        val sign = if (invert) -1f else 1f
        if (swap) {
            for (i in 0 until half) {
                val l = data[i]
                data[i] = data[i + half] * sign
                data[i + half] = l * sign
            }
        } else {
            for (i in 0 until count) data[i] = -data[i]
        }
    }

    /** Shared stereo soft mask. Attenuate bins dominated by the residual, never amplify. */
    fun clean(input: FloatArray, vocal: FloatArray, plane: Int) {
        for (i in 0 until plane) {
            var voice = 0f
            var residual = 0f
            for (channel in 0..3) {
                val j = i + channel * plane
                val v = vocal[j]
                val r = input[j] - v
                voice += v * v
                residual += r * r
            }
            val ratio = voice / (voice + 0.2f * residual + 1e-15f)
            val gain = if (ratio.isFinite()) 0.35f + 0.65f * ratio else 1f
            for (channel in 0..3) vocal[i + channel * plane] *= gain
        }
    }
}
