package com.excent.audioenhancer.atmos

/**
 * Fixed-capacity ring of interleaved frames shared between the decode side and
 * the write side of one pipeline thread. Indices are monotonic frame counters
 * so the stored amount never wraps.
 */
internal class AtmosRingBuffer(val capacityFrames: Int, private val channels: Int = 2) {
    val data: FloatArray = FloatArray(capacityFrames * channels)
    private var writeIndex = 0L

    val storedFrames: Long get() = writeIndex - readIndex
    val freeFrames: Long get() = capacityFrames - storedFrames

    /** Frames consumed so far; moves forward with [read] and [skip]. */
    var readIndex: Long = 0L
        private set

    fun clear() {
        readIndex = 0L
        writeIndex = 0L
    }

    /** Copies [frames] frames from [source] (position advanced); returns frames accepted. */
    fun write(source: java.nio.FloatBuffer, frames: Int): Int {
        val accepted = minOf(frames.toLong(), freeFrames).toInt()
        repeat(accepted) {
            val slot = ((writeIndex + it) % capacityFrames * channels).toInt()
            for (channel in 0 until channels) data[slot + channel] = source.get()
        }
        writeIndex += accepted
        return accepted
    }

    /**
     * Copies at most [maxFrames] frames into [destination] starting at
     * [destinationOffset]; returns the number copied.
     */
    fun read(destination: FloatArray, destinationOffset: Int, maxFrames: Int): Int {
        val count = minOf(maxFrames.toLong(), storedFrames).toInt()
        repeat(count) {
            val slot = ((readIndex + it) % capacityFrames * channels).toInt()
            val target = destinationOffset + it * channels
            for (channel in 0 until channels) destination[target + channel] = data[slot + channel]
        }
        readIndex += count
        return count
    }

    /** Drops [frames] frames without copying. */
    fun skip(frames: Int) {
        readIndex += minOf(frames.toLong(), storedFrames)
    }
}
