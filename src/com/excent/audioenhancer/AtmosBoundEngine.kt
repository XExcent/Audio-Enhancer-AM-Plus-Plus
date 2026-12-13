package com.excent.audioenhancer

import android.os.Process
import com.excent.audioenhancer.atmos.AtmosConfig
import com.excent.audioenhancer.atmos.AtmosPipeline
import com.excent.audioenhancer.atmos.AtmosSource
import com.excent.audioenhancer.atmos.IndependentPlayback
import com.excent.audioenhancer.atmos.PlaybackOutput
import com.excent.audioenhancer.atmos.SourceShort
import com.excent.audioenhancer.atmos.StreamAudio
import com.excent.audioenhancer.atmos.TakeoverMachine
import com.excent.audioenhancer.atmos.runsDry
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What the controller needs from the engine it started. A following engine takes the
 * commands of the takeover machine; one bound to the native page leaves play, pause and
 * volume to the host's own controls.
 */
internal interface RenderEngine {
    /** True while the host's own audio is in the engine's hands: muted, or paused for a bound engine. */
    val holding: Boolean

    fun pause()
    fun resume()
    fun volume(volume: Float)

    /** Silences the output at once; the render thread then cleans up. */
    fun stop()

    /** True once the render thread is gone. It posts its last report before it leaves. */
    val exited: Boolean

    /** True when the render thread is gone or stopped reporting. The controller must then step back. */
    fun stale(nowNanos: Long): Boolean
}

/** The output of a bound engine also takes the volume the native page sets. */
internal interface BoundOutput : PlaybackOutput, AutoCloseable {
    fun setVolume(volume: Float)
}

/**
 * One track played by the independent engine in place of the host's own audio.
 *
 * The render thread owns the decoder, the output and the transport, as for a local file.
 * It first decodes real audio from the stream without touching the host, and only then,
 * on the player's handler, pauses the original player: a stream that does not decode
 * never silences the host. From then on the engine is the clock. The native page plays,
 * pauses, seeks and sets the volume through [NowPlayingBridge], which never waits for
 * this thread.
 *
 * Every way out but one hands the host back at the heard position, exactly once: the end of
 * the track (at the host's own length, so its end-of-item handling runs), a stream that fell
 * short, a failure, a lost route (paused), a stop by the controller. A binding the host
 * dropped itself is the exception: the host plays natively already, and nothing is done to it.
 * This thread hands back itself, so that never waits for the controller; it then tells
 * [Listener], which must not block it in return.
 */
internal class BoundEngine(
    private val config: AtmosConfig,
    private val track: AtmosSource,
    /** Host position when the takeover machine asked for the start. */
    private val startMs: Long,
    /** Creates the output on the render thread: it gets the cancel flag, and what to call when its route is lost. */
    private val output: (AtomicBoolean, () -> Unit) -> BoundOutput,
    private val link: NowPlayingBridge,
    private val key: LocalSong,
    /** The host player the module has been following. */
    private val original: Any,
    private val listener: Listener,
) : RenderEngine {
    private val cancel = AtomicBoolean()

    /** Set by the bridge when the host dropped the binding: the host plays natively again. */
    private val dropped = AtomicBoolean()

    /** True from the moment the host was paused for this engine. */
    @Volatile
    private var bound = false

    /** The engine is giving the host back; from here the host is no longer in its hands. */
    @Volatile
    private var handedBack = false

    /** The engine's audio ran out at the end of the track. */
    @Volatile
    var finished = false
        private set

    /** The output lost its route: the host is handed back paused, never restarted. */
    @Volatile
    var interrupted = false
        private set

    /** The host's own length of the item, in ms, or -1 until it is known. */
    @Volatile
    var lengthMs = -1L
        private set

    /** Last sign of life of the render thread. */
    @Volatile
    private var beat = System.nanoTime()

    @Volatile
    private var thread: Thread? = null

    @Volatile
    private var sound: BoundOutput? = null

    val transport = IndependentPlayback(cancel) { beat = System.nanoTime() }

    /** True while the host's own audio is in this engine's hands, and until it is given back. */
    override val holding: Boolean get() = bound && !handedBack && !dropped.get() && !cancel.get()

    /** Brings the engine up on its own thread; the outcome goes to [Listener]. */
    fun start() {
        val worker = Thread(::run, "AM++_AtmosRender")
        thread = worker
        worker.start()
    }

    private fun run() {
        var stage = PRIMING
        var problem: Throwable? = null
        try {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            val begun = System.nanoTime()
            val device = output(cancel, ::loseRoute)
            sound = device
            try {
                // Nothing is heard before the host is paused. Until then the stream is judged
                // against where the host is by now, which moves on while this thread decodes.
                val input = StreamAudio(track, cancel, {
                    if (bound) transport.heardPositionUs / 1000 else startMs + (System.nanoTime() - begun) / 1_000_000L
                }) { beat = System.nanoTime() }
                // Real audio first: a stream that does not decode must never silence the host.
                // Nothing decoded is held back, so one frame is enough. The block is not where
                // the host will be by then, so it is dropped again.
                val probe = AtomicBoolean()
                input.seekToMs(startMs)
                AtmosPipeline(config, AtmosPipeline.STREAM_HELD_FRAMES).render(input, probe) { pcm, count ->
                    device.write(pcm, count)
                    probe.set(true)
                }
                check(!cancel.get()) { "已停止" }
                device.flush()
                stage = BINDING
                link.bindTakeover(key, original, covers = { at -> !track.runsDry(at) }, transport, cancel, ::drop, device::setVolume)
                bound = true
                lengthMs = link.lengthOf(transport)
                // Told at once: the controller learns that the host is now in this engine's hands.
                tell { listener.bound(this) }
                stage = PLAYING
                // What is decoded is all the listener has while the line is short: none of it is held back.
                transport.play(config, input, device, AtmosPipeline.STREAM_HELD_FRAMES)
                finished = !cancel.get() && transport.shortAtMs < 0L
            } finally {
                runCatching { device.close() }
            }
        } catch (failure: Throwable) {
            problem = failure
        }
        // A lost route is said as what it is, whatever stopping for it left behind.
        var reason = problem?.let { TakeoverMachine.describe(it) } ?: ROUTE_LOST
        val short = transport.shortAtMs
        if (interrupted) reason = ROUTE_LOST
        tell {
            when {
                dropped.get() -> listener.dropped(this)
                // The route was lost at any stage: that was never the track's doing.
                interrupted -> listener.ended(this, ROUTE_LOST, true)
                cancel.get() -> Unit // Stopped by the controller, which releases the host.
                // The host moved past what the stream has received meanwhile: wait for the data.
                stage == PRIMING && problem is SourceShort -> listener.pending(this)
                problem is PositionNotReceived -> listener.pending(this)
                stage == BINDING -> listener.refused(this, reason)
                stage != PLAYING -> listener.failed(this, reason)
                problem != null -> listener.ended(this, reason, false)
                short >= 0L -> listener.yielded(this, transport.shortSlow)
                finished -> listener.finished(this, lengthMs)
            }
        }
        // A binding the host dropped is gone already; every other way out returns the host.
        if (bound && !dropped.get()) {
            handedBack = true
            runCatching { link.finish(transport, finished, interrupted) }
        }
    }

    /** The host dropped the binding and owns its playback again. */
    private fun drop() {
        dropped.set(true)
        cancel.set(true)
        runCatching { sound?.pause() }
    }

    /**
     * The output lost its route. Quiet at once; the thread leaves and hands the host back paused.
     * The hand-back is queued from here as well, so that a module closing meanwhile, which
     * would start the host, never gets ahead of it.
     */
    private fun loseRoute() {
        interrupted = true
        cancel.set(true)
        runCatching { sound?.pause() }
        if (bound) runCatching { link.finishLater(transport, ended = false, interrupted = true) }
    }

    /** The native page owns these while the host is bound: its own play, pause, seek and volume. */
    override fun pause() = Unit
    override fun resume() = Unit
    override fun volume(volume: Float) = Unit

    override fun stop() {
        cancel.set(true)
        runCatching { sound?.pause() }
        thread?.interrupt()
    }

    /** A paused engine reports nothing; a live thread is then all that is asked of it. */
    override val exited: Boolean get() = thread?.isAlive != true

    override fun stale(nowNanos: Long): Boolean = exited ||
        !transport.isPaused && nowNanos - beat > if (bound) STALE_NANOS else START_NANOS

    /** The listener hops to its own thread; a listener that cannot be reached must not keep the host waiting. */
    private fun tell(report: () -> Unit) = runCatching { report() }

    internal interface Listener {
        /** The host is paused and the engine is its clock. */
        fun bound(source: BoundEngine)

        /** The stream has not received as far as the host moved since. Nothing failed. */
        fun pending(source: BoundEngine)

        /** The host refused the binding and was not touched: the caller may follow its clock instead. */
        fun refused(source: BoundEngine, reason: String)

        /** The track could not be started; the host was not touched. */
        fun failed(source: BoundEngine, reason: String)

        /**
         * The track played to its end and the host took over from there, at its own [lengthMs].
         * The item is not taken over again until the host plays it once more.
         */
        fun finished(source: BoundEngine, lengthMs: Long)

        /** The stream fell short, of the line ([slow]) or of a position that was asked for. The host plays on from there. */
        fun yielded(source: BoundEngine, slow: Boolean)

        /** The engine gave up while the host was paused; the host got its position back. */
        fun ended(source: BoundEngine, reason: String, interrupted: Boolean)

        /** The host dropped the binding itself and plays natively. */
        fun dropped(source: BoundEngine)
    }

    private companion object {
        private const val PRIMING = 1
        private const val BINDING = 2
        private const val PLAYING = 3
        private const val ROUTE_LOST = "音频输出已断开"

        /** Well under the time a listener tolerates silence: the host is paused meanwhile. */
        private const val STALE_NANOS = 1_500_000_000L

        /** Creating the output and decoding the first block is slow only the first time. */
        private const val START_NANOS = 8_000_000_000L
    }
}
