package com.excent.audioenhancer.atmos

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Outcome of waiting for a sample of a track that may still be arriving. */
internal enum class AtmosAwait { READY, ENDED, FAILED, PENDING }

/** What [AtmosCursor.feed] did. */
internal enum class AtmosChunk { SAMPLE, ENDED, PENDING }

/**
 * The decrypted samples of one track, addressed by index: the concatenated MP4
 * samples (normally one E-AC-3 JOC sync frame each) in asset order.
 *
 * Two kinds exist. [AtmosTrack] is complete and never changes. [AtmosTrackStream]
 * grows on its receiver's thread while the render thread reads: `frameCount` only
 * grows and is published after the samples it announces, so a reader that has seen
 * N samples can always read them.
 */
internal interface AtmosSource {
    /** Samples received so far. */
    val frameCount: Int

    /** True once nothing more arrives: the whole track is in hand, or it never will be (see [failure]). */
    val complete: Boolean

    /** Why the rest of the track will not arrive. */
    val failure: Throwable?

    /** Most samples start with an E-AC-3 syncword and are a whole number of sync frames long. */
    val looksLikeEc3: Boolean

    /** Length of the audio received so far, in 1/48000 samples and in ms. */
    val durationSamples: Long
    val durationMs: Long

    /** Index of the sample that carries the 1536-sample grid frame of [sample]; -1 while empty. */
    fun frameIndexForSample(sample: Long): Int

    /** PTS (1/48000 samples) of the first sync frame of sample [index]. */
    fun samplePts(index: Int): Long

    /** Copies sample [index] into [dst] and returns its byte size. */
    fun copyFrame(index: Int, dst: ByteBuffer): Int

    /** Waits up to [timeoutMs] for sample [index]; READY once it can be copied. */
    fun awaitFrame(index: Int, timeoutMs: Long): AtmosAwait
}

/**
 * The E-AC-3 sync frame header (ETSI TS 102 366 §4.3.1.1), verified against
 * the public OpenJOC fixtures (`0b 77 07 ff ..` = 2048 words = 4096 bytes,
 * `0b 77 04 ff ..` = 1280 words): syncword(16), strm_tsid(2), fscod(2),
 * sample_rate_code(2) only when fscod is 0b11, framesize(12) = words - 1.
 * In byte 2 that is strm_tsid at bits 7-6, fscod at bits 5-4 and the high
 * four bits of framesize at bits 3-0 (the same split as OpenJOC's own reader).
 */
internal object Ec3Frames {
    /** Length in bytes of the sync frame that starts at [start], or -1 when there is no syncword. */
    fun bytes(payload: ByteArray, start: Int): Long {
        if (payload[start] != 0x0B.toByte() || payload[start + 1] != 0x77.toByte()) return -1L
        val b2 = payload[start + 2].toInt() and 0xFF
        val b3 = payload[start + 3].toInt() and 0xFF
        val b4 = payload[start + 4].toInt() and 0xFF
        val words = if (((b2 shr 4) and 0x03) == 0x03) {
            ((b2 and 0x03) shl 10) or (b3 shl 2) or (b4 shr 6)
        } else {
            ((b2 and 0x0F) shl 8) or b3
        }
        return (words + 1) * 2L
    }

    fun isFrameStart(payload: ByteArray, offset: Int, size: Int): Boolean {
        if (size < 6 || offset + 6 > payload.size) return false
        val frame = bytes(payload, offset)
        return frame > 0 && frame <= size && size % frame == 0L
    }

    /** Sync frames carried by one sample; 1 when the sample is not a whole number of frames. */
    fun countIn(payload: ByteArray, offset: Int, size: Int): Long {
        if (size < 6 || offset + 6 > payload.size) return 1L
        val frame = bytes(payload, offset)
        return if (frame <= 0L || frame > size || size % frame != 0L) 1L else size / frame
    }

    /** Index of the sample whose sync-frame grid carries [sample]; the last one past the end. */
    fun indexAt(starts: LongArray, count: Int, sample: Long): Int {
        if (count == 0) return -1
        val gridFrame = (sample / OpenJocDecoder.SAMPLES_PER_FRAME).coerceAtLeast(0L)
        var low = 0
        var high = count - 1
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (starts[mid] <= gridFrame) low = mid else high = mid - 1
        }
        return low
    }
}

/** A stream still being received runs dry when the host is this close to its last arrived sample. */
internal const val STREAM_EDGE_MS = 250L

/** True when the audio that could still be rendered from [this] would not outlast the host at [hostMs]. */
internal fun AtmosSource.runsDry(hostMs: Long): Boolean = !complete && hostMs > durationMs - STREAM_EDGE_MS

/**
 * The samples of an asset that is still being received. The receiver appends on its
 * own thread; the render thread reads by sample index and waits for the rest.
 */
internal class AtmosTrackStream(val trackId: String) : AtmosSource {
    private val lock = java.lang.Object()

    /** Set by [close]: the receiver stops asking for the rest of the asset. */
    val cancelled = AtomicBoolean()

    // Replaced as the track grows; each new array is published before `frameCount`
    // announces the samples it describes.
    @Volatile
    private var payload: ByteArray = ByteArray(INITIAL_BYTES)

    @Volatile
    private var sizeTable = IntArray(INITIAL_SAMPLES)

    @Volatile
    private var offsetTable = LongArray(INITIAL_SAMPLES)

    @Volatile
    private var startTable = LongArray(INITIAL_SAMPLES)

    @Volatile
    override var frameCount: Int = 0
        private set

    @Volatile
    private var filled = 0

    @Volatile
    private var syncFrames = 0L

    @Volatile
    private var valid = 0

    @Volatile
    override var complete: Boolean = false
        private set

    @Volatile
    override var failure: Throwable? = null

    /** The response being read; [close] closes it, which ends a read in progress. */
    @Volatile
    private var response: Closeable? = null

    override val durationSamples: Long get() = syncFrames * OpenJocDecoder.SAMPLES_PER_FRAME

    override val durationMs: Long get() = durationSamples * 1000L / OpenJocDecoder.SAMPLE_RATE

    override val looksLikeEc3: Boolean get() = frameCount > 0 && valid >= frameCount * LOOKS_LIKE_EC3

    /** Appends the next [count] samples: [sampleSizes] of them, their bytes in [bytes] from [byteOffset]. */
    fun append(bytes: ByteArray, byteOffset: Int, sampleSizes: IntArray, count: Int) {
        synchronized(lock) {
            check(!complete) { "音轨接收已结束" }
            var length = 0
            for (index in 0 until count) {
                require(sampleSizes[index] >= 0) { "样本大小为负" }
                length += sampleSizes[index]
            }
            reserve(filled + length, frameCount + count)
            val audio = payload
            var at = byteOffset
            for (index in 0 until count) {
                val size = sampleSizes[index]
                val offset = filled
                val frame = frameCount + index
                System.arraycopy(bytes, at, audio, offset, size)
                sizeTable[frame] = size
                offsetTable[frame] = offset.toLong()
                startTable[frame] = syncFrames
                syncFrames += Ec3Frames.countIn(audio, offset, size)
                if (Ec3Frames.isFrameStart(audio, offset, size)) valid++
                filled = offset + size
                at += size
            }
            frameCount += count
            lock.notifyAll()
        }
    }

    /** The whole asset is in. */
    fun finish() {
        synchronized(lock) {
            complete = true
            lock.notifyAll()
        }
    }

    /** The rest of the asset will not arrive: [complete] from now on, with [failure] set. */
    fun fail(cause: Throwable) {
        synchronized(lock) {
            if (!complete) failure = cause
            complete = true
            lock.notifyAll()
        }
    }

    /** Blocks until [complete]; the caller then reads [failure]. */
    fun awaitEnd() {
        synchronized(lock) {
            while (!complete) lock.wait(1000L)
        }
    }

    override fun awaitFrame(index: Int, timeoutMs: Long): AtmosAwait {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        synchronized(lock) {
            while (true) {
                if (index < frameCount) return AtmosAwait.READY
                failure?.let { return AtmosAwait.FAILED }
                if (complete) return AtmosAwait.ENDED
                val left = deadline - System.nanoTime()
                if (left <= 0) return AtmosAwait.PENDING
                try {
                    lock.wait(left / 1_000_000L + 1)
                } catch (_: InterruptedException) {
                    // The engine is being stopped; its loop sees the cancel flag.
                    Thread.currentThread().interrupt()
                    return AtmosAwait.PENDING
                }
            }
        }
    }

    /** The response [body] is read until [close] or [detach]. */
    fun attach(body: Closeable) {
        response = body
        if (cancelled.get()) runCatching { body.close() }
    }

    fun detach(body: Closeable) {
        if (response === body) response = null
    }

    /** Stops the receiver and drops the samples; nobody reads a closed stream. */
    fun close() {
        cancelled.set(true)
        response?.let { runCatching { it.close() } }
        synchronized(lock) {
            complete = true
            frameCount = 0
            filled = 0
            payload = ByteArray(0)
            sizeTable = IntArray(0)
            offsetTable = LongArray(0)
            startTable = LongArray(0)
            lock.notifyAll()
        }
    }

    override fun frameIndexForSample(sample: Long): Int = Ec3Frames.indexAt(startTable, frameCount, sample)

    override fun samplePts(index: Int): Long = startTable[index] * OpenJocDecoder.SAMPLES_PER_FRAME

    override fun copyFrame(index: Int, dst: ByteBuffer): Int {
        val size = sizeTable[index]
        dst.put(payload, offsetTable[index].toInt(), size)
        return size
    }

    private fun reserve(bytes: Int, samples: Int) {
        if (bytes > payload.size) payload = payload.copyOf(maxOf(bytes, payload.size * 2))
        if (samples > sizeTable.size) {
            val capacity = maxOf(samples, sizeTable.size * 2)
            sizeTable = sizeTable.copyOf(capacity)
            offsetTable = offsetTable.copyOf(capacity)
            startTable = startTable.copyOf(capacity)
        }
    }

    override fun toString() = "AtmosTrackStream($trackId, samples=$frameCount, bytes=$filled, complete=$complete)"

    private companion object {
        const val INITIAL_BYTES = 1 shl 20
        const val INITIAL_SAMPLES = 4096
        const val LOOKS_LIKE_EC3 = 0.95f
    }
}

/**
 * Where the engine is in a decrypted track. A complete track can be seeked anywhere;
 * into a stream only as far as it has arrived, and its tail is waited for.
 */
internal class AtmosCursor(private val source: AtmosSource) {
    var index = 0
        private set

    /** The next sample starts a timed segment: the first chunk after a reset carries its PTS. */
    private var fresh = true

    /** PTS of the next sample; valid once [index] is inside the track. */
    val pts: Long get() = source.samplePts(index)

    /**
     * Positions on the sync frame that carries [sample]. False when a stream has not
     * received that far: the caller must then leave the track to the host for now.
     */
    fun seek(sample: Long): Boolean {
        index = source.frameIndexForSample(sample).coerceAtLeast(0)
        fresh = true
        return source.complete || sample < source.durationSamples
    }

    /**
     * Copies the next sample into [dst] and hands it to [send], with its PTS when it
     * starts a timed segment. [PENDING] when a stream has not received it within [timeoutMs].
     */
    fun feed(dst: ByteBuffer, timeoutMs: Long, send: (ByteBuffer, Long) -> Unit): AtmosChunk {
        when (source.awaitFrame(index, timeoutMs)) {
            AtmosAwait.READY -> {}
            AtmosAwait.ENDED -> return AtmosChunk.ENDED
            AtmosAwait.PENDING -> return AtmosChunk.PENDING
            AtmosAwait.FAILED -> {
                val cause = source.failure
                throw IOException(TakeoverMachine.describe(cause).ifEmpty { "音轨接收中断" }, cause)
            }
        }
        source.copyFrame(index, dst)
        send(dst, if (fresh) pts else OpenJocDecoder.NO_PTS)
        fresh = false
        index++
        return AtmosChunk.SAMPLE
    }
}

/** Samples decrypted since the last [AtmosStreamDecryptor.take]. */
internal class DecryptedSamples(val payload: ByteArray, val sizes: IntArray) {
    val count: Int get() = sizes.size

    companion object {
        val EMPTY = DecryptedSamples(ByteArray(0), IntArray(0))
    }
}

/** Decrypts one asset while it arrives, on the thread of its receiver. */
internal interface AtmosStreamDecryptor : Closeable {
    /** Appends encrypted bytes in asset order. */
    fun feed(data: ByteArray, offset: Int, length: Int)

    /** The input ended; fails when the asset is cut short. */
    fun finish()

    /** The samples decrypted since the last call; empty when there are none. */
    fun take(): DecryptedSamples

    override fun close()
}

/**
 * Collects the whole asset and decrypts it in one go, with the decryptor of a whole
 * track. It gives up streaming, but the flow around it is the same as with a native one.
 */
internal class BufferingStreamDecryptor(
    contentKey: ByteArray,
    private val decrypt: (contentKey: ByteArray, encrypted: ByteArray) -> AtmosTrack,
) : AtmosStreamDecryptor {
    private val key = contentKey.copyOf()
    private val received = ByteArrayOutputStream()
    private var decrypted: AtmosTrack? = null

    override fun feed(data: ByteArray, offset: Int, length: Int) {
        received.write(data, offset, length)
    }

    override fun finish() {
        // The whole-track decryptor wipes the key it is given.
        decrypted = decrypt(key.copyOf(), received.toByteArray())
    }

    override fun take(): DecryptedSamples {
        val track = decrypted ?: return DecryptedSamples.EMPTY
        decrypted = null
        return DecryptedSamples(track.payload, track.frameSizes)
    }

    override fun close() {
        key.fill(0)
        decrypted = null
    }
}
