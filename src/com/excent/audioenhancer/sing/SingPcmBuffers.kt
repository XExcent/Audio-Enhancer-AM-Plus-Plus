package com.excent.audioenhancer.sing

import org.francasio.sing.audio.PcmOutput
import org.francasio.sing.audio.StftEngine
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Stereo scratch space, resamplers and source-rate frame accounting. */
internal class SingPcmBuffers {
    private var buffers = Buffers(65536)
    private class Buffers(size: Int) {
        val input = FloatArray(size)
        val output = FloatArray(size)
        val down = FloatArray(size)
        val up = FloatArray(size)
    }
    val inFloats get() = buffers.input
    val outFloats get() = buffers.output
    val resampledInFloats get() = buffers.down
    val resampledOutFloats get() = buffers.up

    var downResampler: StftEngine.NativeSpeexResampler? = null
    var upResampler: StftEngine.NativeSpeexResampler? = null
    var currentSampleRate = -1
    var currentTargetSampleRate = -1
    var outputFramesWritten = 0L
    var sourceFrames = 0L
    var sourceEnded = false
    var outputResamplerDrained = false

    fun ensureCapacity(requiredSamples: Int) {
        if (inFloats.size < requiredSamples) {
            val newSize = maxOf(inFloats.size * 2, requiredSamples + 8192)
            buffers = Buffers(newSize)
        }
    }

    fun configureResampling(sampleRate: Int, targetSampleRate: Int) {
        if (sampleRate == currentSampleRate &&
            targetSampleRate == currentTargetSampleRate &&
            downResampler != null &&
            upResampler != null
        ) return
        downResampler?.close()
        upResampler?.close()
        downResampler = StftEngine.NativeSpeexResampler(sampleRate, targetSampleRate)
        upResampler = StftEngine.NativeSpeexResampler(targetSampleRate, sampleRate)
        currentSampleRate = sampleRate
        currentTargetSampleRate = targetSampleRate
        outputResamplerDrained = false
    }

    fun clearResamplersKeepCursors(sampleRate: Int, targetSampleRate: Int) {
        if (downResampler != null || upResampler != null) {
            downResampler?.close()
            upResampler?.close()
            downResampler = null
            upResampler = null
        }
        currentSampleRate = sampleRate
        currentTargetSampleRate = targetSampleRate
        outputResamplerDrained = false
    }

    fun resetResampling() {
        downResampler?.close()
        upResampler?.close()
        downResampler = null
        upResampler = null
        currentSampleRate = -1
        currentTargetSampleRate = -1
        sourceFrames = 0L
        outputFramesWritten = 0L
        sourceEnded = false
        outputResamplerDrained = false
    }

    inline fun writePcmOutput(allocate: (Int) -> ByteBuffer, frames: Int, encoding: Int): Int {
        val count = minOf(frames.toLong(), maxOf(0L, sourceFrames - outputFramesWritten)).toInt()
        val bytes = count * 2 * PcmOutput.bytesPerSample(encoding)
        val output = allocate(bytes)
        output.clear()
        output.order(ByteOrder.LITTLE_ENDIAN)
        if (count > 0) PcmOutput.write(output, outFloats, count * 2, encoding)
        output.position(bytes)
        output.flip()
        outputFramesWritten += count
        return count
    }

    fun clear() {
        inFloats.fill(0f)
        outFloats.fill(0f)
        resampledInFloats.fill(0f)
        resampledOutFloats.fill(0f)
    }
}
