package com.excent.audioenhancer.atmos

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Consumer

/**
 * Raised by a source that is still arriving, from [SeekableAudio.seekToMs] or from
 * `read`: it has no audio for the position asked or for what comes next, so it cannot
 * play on from here. [IndependentPlayback] then stops with its output paused and
 * reports where it handed back. [slow] is true when the line, not a seek, ran short.
 */
internal class SourceShort(val slow: Boolean) : IOException(null, null)

/** Only a source that can recover a timestamp after seeking implements this. */
internal interface SeekableAudio {
    /** Length of the audio in ms; for one that is [arriving], what has arrived so far. */
    val durationMs: Long

    /** True while the audio is still arriving: a seek is never clamped, but may be refused with [SourceShort]. */
    val arriving: Boolean get() = false

    /** Positions at [positionMs] and returns the timestamp the audio now starts at. */
    fun seekToMs(positionMs: Long): Long
}

internal interface PlaybackOutput : AtmosSink {
    fun mediaFrames(): Long
    fun pause()
    fun resume()
    fun flush()
    fun drained(): Boolean
}

internal data class PlaybackProgress(
    val positionUs: Long,
    val durationMs: Long,
    val paused: Boolean,
    val ended: Boolean,
) {
    val positionMs get() = positionUs / 1000
}

/**
 * Playback has one time source: consumed PCM frames relative to the last seek.
 * The decoder, output and source belong to the worker. Controls only publish requests.
 *
 * A source that is still arriving may fall short; see [SourceShort]. The engine then
 * returns from [play] with its output paused and [shortAtMs] set to the position the
 * caller has to continue from.
 */
internal class IndependentPlayback(
    private val cancel: AtomicBoolean,
    private val report: Consumer<PlaybackProgress>,
) {
    private val paused = AtomicBoolean()

    /** The pause the engine has applied. [paused] is only what was asked for. */
    private val held = AtomicBoolean()
    private val requested = AtomicLong(-1L)

    @Volatile private var heardUs = 0L

    /** The output's clock while [play] runs; null once it has returned. */
    @Volatile private var listening: (() -> Long)? = null

    // UI ticks are throttled. The independent lyric clock samples every PCM block.
    val positionUs: Long get() = requested.get().let { if (it >= 0) it * 1000L else heardPositionUs }

    /**
     * What the listener hears; unlike [positionUs] it is not the position of a pending seek.
     * Read from the output as asked. A decoder waiting for a source that is still arriving
     * writes no block for a long time, and the listener moves on meanwhile.
     */
    val heardPositionUs: Long get() = listening?.let { runCatching(it).getOrNull() } ?: heardUs

    /** True while the engine holds the output paused; it follows a request by at most one control step. */
    val isPaused: Boolean get() = held.get()

    /** Where the source fell short, in ms, once [play] returned for that reason; -1 otherwise. */
    var shortAtMs: Long = -1L
        private set

    /** Why the source fell short; see [SourceShort.slow]. */
    var shortSlow: Boolean = false
        private set

    fun setPaused(value: Boolean) = paused.set(value)
    fun seek(positionMs: Long) = requested.set(positionMs.coerceAtLeast(0))

    private class Reposition : RuntimeException(null, null, false, false)

    /**
     * [holdFrames] is the decoded audio the pipeline holds back before it reaches [output].
     * A source that is still arriving needs it small: what is decoded is all the listener
     * will get for now.
     */
    @JvmOverloads
    fun play(config: AtmosConfig, input: InputStream, output: PlaybackOutput,
             holdFrames: Int = AtmosPipeline.HELD_FRAMES): Long {
        val timeline = input as? SeekableAudio
        val duration = timeline?.durationMs ?: 0L
        var anchorUs = 0L
        var stopped = false
        var last: PlaybackProgress? = null
        // One time source for everything that asks, a decoder waiting for a source included.
        val clock = { anchorUs + output.mediaFrames() * 1000000 / OpenJocDecoder.SAMPLE_RATE }
        listening = clock

        fun publish(ended: Boolean = false, force: Boolean = false): Long {
            val frames = output.mediaFrames()
            val progress = PlaybackProgress(anchorUs + frames * 1000000 / OpenJocDecoder.SAMPLE_RATE,
                duration, stopped, ended)
            heardUs = progress.positionUs
            val prior = last
            if (force || prior == null || prior.paused != stopped || ended ||
                progress.positionUs - prior.positionUs >= 100000L) {
                last = progress
                report.accept(progress)
            }
            return progress.positionMs
        }

        // Quiet from here: the caller continues from the position last heard, or from the
        // position that was just asked for and has not arrived.
        fun giveUp(short: SourceShort, atMs: Long) {
            output.pause()
            shortSlow = short.slow
            publish(force = true)
            // A refused seek leaves the position that was asked for, never the old clock.
            heardUs = atMs * 1000
            shortAtMs = atMs
        }

        var changedAt = System.nanoTime()
        fun control() {
            while (!cancel.get()) {
                if (timeline != null && duration > 0 && requested.get() >= 0) throw Reposition()
                val hold = paused.get()
                if (hold != stopped) {
                    if (hold) output.pause() else output.resume()
                    changedAt = System.nanoTime()
                    stopped = hold
                    held.set(hold)
                    publish(force = true)
                }
                if (!hold) break
                Thread.sleep(10)
            }
        }

        try {
            while (!cancel.get()) {
                try {
                    control()
                    AtmosPipeline(config, holdFrames).render(input, cancel) { pcm, count ->
                        control()
                        if (!cancel.get()) {
                            output.write(pcm, count)
                            publish()
                        }
                    }
                    var lastFrame = -1L
                    changedAt = System.nanoTime()
                    while (!cancel.get()) {
                        control()
                        if (cancel.get()) break
                        if (output.drained()) return publish(ended = true)
                        val head = output.mediaFrames()
                        if (head != lastFrame) {
                            changedAt = System.nanoTime()
                            lastFrame = head
                        }
                        check(System.nanoTime() - changedAt < 2_000_000_000L) { "音频尾帧输出超时" }
                        publish()
                        Thread.sleep(5)
                    }
                } catch (_: Reposition) {
                    // The previous decoder and ring are gone. Never replay their tail.
                    output.pause()
                    output.flush()
                    stopped = true
                    held.set(true)
                    val request = requested.get()
                    // A source that is still arriving has no end to clamp to: a position past
                    // what has arrived is refused by the source, not cut back to its edge.
                    val goal = if (timeline != null && duration > 0 && !timeline.arriving) request.coerceIn(0, duration - 1) else request
                    heardUs = goal * 1000
                    anchorUs = goal * 1000
                    if (!requested.compareAndSet(request, -1)) continue
                    try {
                        anchorUs = checkNotNull(timeline).seekToMs(goal) * 1000
                    } catch (short: SourceShort) {
                        giveUp(short, goal)
                        break
                    }
                    publish(force = true)
                } catch (short: SourceShort) {
                    giveUp(short, heardPositionUs / 1000)
                    break
                }
            }
        } finally {
            // Where the listener is as the engine leaves, not where the last block left them.
            if (shortAtMs < 0L) runCatching(clock).getOrNull()?.let { heardUs = it }
            listening = null
        }
        return last?.positionMs ?: 0L
    }
}
