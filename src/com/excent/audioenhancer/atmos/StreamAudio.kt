package com.excent.audioenhancer.atmos

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The samples of an [AtmosSource] from a position on, as the byte stream the pipeline
 * reads. No network, cache or Android class: the source arrives on its own thread.
 *
 * A source that is still arriving is waited for for as long as the listener has more
 * than [STREAM_EDGE_MS] of it in hand. Once they are that close to the last sample that
 * arrived the stream has nothing more for them and raises [SourceShort]: the owner
 * lets the host play on from the position heard. A position past what has arrived
 * cannot be seeked to and raises it at once, for the position asked.
 *
 * A stream that failed raises its [AtmosSource.failure]. Once [cancel] is set the
 * input ends, as if the track were over. Nothing is read before the first [seekToMs].
 */
internal class StreamAudio(
    private val source: AtmosSource,
    private val cancel: AtomicBoolean,
    /** Where the listener is, in ms, at the moment of the call. */
    private val heard: () -> Long,
    /** Called whenever a wait for more audio comes back empty-handed, so the owner sees the reader alive. */
    private val pulse: () -> Unit = {},
) : InputStream(), SeekableAudio {
    private val bytes = ByteArray(MAX_SAMPLE_BYTES)
    private val sample = ByteBuffer.wrap(bytes)

    /** The next sample to hand out, and how much of the one in hand is left. */
    private var index = 0
    private var offset = 0
    private var size = 0
    private var open = false

    override val durationMs: Long get() = source.durationMs

    /** What has arrived keeps growing, so a seek is never cut back to it. */
    override val arriving: Boolean get() = true

    /** Returns the timestamp of the sample that carries [positionMs], which is at or just before it. */
    override fun seekToMs(positionMs: Long): Long {
        val asked = positionMs.coerceAtLeast(0L)
        // Into a stream no further than it has arrived, with the margin playback needs;
        // beyond that the host plays on for now.
        if (source.frameCount == 0 || !source.complete && asked > source.durationMs - STREAM_EDGE_MS) {
            throw SourceShort(slow = false)
        }
        index = source.frameIndexForSample(asked * OpenJocDecoder.SAMPLE_RATE / 1000).coerceAtLeast(0)
        offset = 0
        size = 0
        open = true
        return source.samplePts(index) * 1000 / OpenJocDecoder.SAMPLE_RATE
    }

    override fun read(): Int {
        val single = ByteArray(1)
        return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 255
    }

    /**
     * A read that fell short after handing out part of what was asked returns that part;
     * what stopped it is raised by the next read.
     */
    private var pending: IOException? = null

    override fun read(bytes: ByteArray, off: Int, length: Int): Int {
        if (length == 0) return 0
        pending?.let { pending = null; throw it }
        var left = length
        try {
            while (left > 0 && (size - offset > 0 || open && next())) {
                val count = minOf(left, size - offset)
                System.arraycopy(this.bytes, offset, bytes, off + length - left, count)
                offset += count
                left -= count
            }
        } catch (fell: IOException) {
            if (left == length) throw fell
            pending = fell
        }
        return if (left == length) -1 else length - left
    }

    /** True with a non-empty next sample in hand; false once the input has to end. */
    private fun next(): Boolean {
        while (true) {
            if (cancel.get()) return false
            // Audio the listener still has beyond the play head, the decoder ring and the output included.
            val ahead = source.durationMs - heard()
            if (!source.complete && ahead <= STREAM_EDGE_MS) throw SourceShort(slow = true)
            // Asked in short stretches, so the owner hears from this reader while it waits.
            when (source.awaitFrame(index, (ahead - STREAM_EDGE_MS).coerceIn(1L, STREAM_WAIT_MS))) {
                AtmosAwait.READY -> Unit
                AtmosAwait.ENDED -> return false
                // Nothing in time: look again, the listener may have reached the edge meanwhile.
                AtmosAwait.PENDING -> {
                    pulse()
                    continue
                }
                AtmosAwait.FAILED -> {
                    val cause = source.failure
                    throw IOException(TakeoverMachine.describe(cause).ifEmpty { "音轨接收中断" }, cause)
                }
            }
            sample.clear()
            size = source.copyFrame(index, sample)
            index++
            offset = 0
            if (size > 0) return true
        }
    }

    private companion object {
        private const val MAX_SAMPLE_BYTES = 1 shl 20

        /** Longest single wait for a sample, in ms: the listener is looked at again after it. */
        private const val STREAM_WAIT_MS = 500L
    }
}
