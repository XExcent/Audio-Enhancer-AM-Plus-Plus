package com.excent.audioenhancer

import android.media.AudioManager
import android.os.Process
import com.excent.audioenhancer.atmos.AmdlBridge
import com.excent.audioenhancer.atmos.AppleMusicAtmosClient
import com.excent.audioenhancer.atmos.AtmosChunk
import com.excent.audioenhancer.atmos.AtmosConfig
import com.excent.audioenhancer.atmos.AtmosCursor
import com.excent.audioenhancer.atmos.AtmosDataPending
import com.excent.audioenhancer.atmos.AtmosFollower
import com.excent.audioenhancer.atmos.AtmosHttp
import com.excent.audioenhancer.atmos.AtmosPrefetch
import com.excent.audioenhancer.atmos.AtmosSource
import com.excent.audioenhancer.atmos.AtmosTrackCache
import com.excent.audioenhancer.atmos.AtmosTrackStream
import com.excent.audioenhancer.atmos.HostClock
import com.excent.audioenhancer.atmos.HostState
import com.excent.audioenhancer.atmos.OpenJocDecoder
import com.excent.audioenhancer.atmos.PcmShaper
import com.excent.audioenhancer.atmos.TakeoverAction
import com.excent.audioenhancer.atmos.TakeoverMachine
import com.excent.audioenhancer.atmos.runsDry
import dev.amenhancer.plugin.api.PluginContext
import com.excent.audioenhancer.atmos.PlaybackSafety
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Online takeover: fetches and decrypts the track Apple Music plays, renders it with
 * OpenJOC and swaps it in for the host's own audio.
 *
 * Two engines can play it. The independent one ([BoundEngine]) is the clock: it pauses
 * the original player once it holds decoded audio and the native playback page controls
 * it, as for a local file. It needs the controller of the player the module follows and
 * a host that lets its item be paused; where either is refused the track is played by the
 * following engine ([TakeoverEngine]) instead, which mutes the host and follows the
 * host clock and needs neither. A line too slow never changes that choice. Both step
 * aside when the host outgrows what has arrived: the host plays on from the position
 * heard, and the takeover resumes once the stream is ahead again.
 *
 * Three kinds of threads, none of them the UI thread. The controller thread samples the
 * host every [TICK_MS] while a track is being taken over (once a second while idle, and
 * at once whenever the host reports an event), runs [TakeoverMachine] and renews the mute
 * lease. A fetch thread receives each track: locate, licence, then download and decrypt
 * it sample by sample while the engine already plays what has arrived. The track after
 * the one playing is received the same way and handed over as it is once it comes up
 * ([AtmosPrefetch]): no asset is downloaded as a whole first. A render thread owns the
 * decoder and the output.
 *
 * The host is muted, or paused, only after the engine holds decoded audio, and it gets
 * its sound back on every way out: track change, switch off, headphones removed, engine
 * failure, a render thread that dies or stops reporting, an output that will not start,
 * a mute lease that stops being renewed, a native binding the host drops, and close.
 * [close] never waits, so the host gets its sound back first and the calling thread
 * (which may be the UI thread) moves on.
 */
internal class AtmosTakeover(
    private val runtime: PluginContext,
    private val manager: AtmosRuntimeManager,
    private val cache: AtmosTrackCache,
    private val qualityBlock: java.util.function.Supplier<String?>,
    /** Receives the user-facing status and whether the engine is playing for the host. Any thread. */
    private val report: (String, Boolean) -> Unit,
    /** The native playback page, when the host build has it. Null leaves the following engine. */
    private val link: NowPlayingBridge? = null,
) : AutoCloseable {
    private val sync: ScheduledThreadPoolExecutor = ScheduledThreadPoolExecutor(1, threads("AM++_AtmosSync"))
        .apply { setRemoveOnCancelPolicy(true) }
    private val bridge = AtmosHostBridge(
        runtime,
        later = { delay, action -> sync.schedule(action, delay, TimeUnit.MILLISECONDS) },
        onEvent = ::wake,
        onLeaseLost = ::wake,
    )
    private val machine = TakeoverMachine(::execute)
    private val clock = HostClock()
    private val woken = AtomicBoolean()

    @Volatile
    private var config: AtmosConfig = AtmosConfig()

    @Volatile
    private var closed = false

    private val closing = AtomicBoolean()

    @Volatile
    private var prepared = false

    @Volatile
    private var installed = false

    @Volatile
    private var libraryReady = false

    @Volatile
    private var libraryError: String? = null

    @Volatile
    private var engine: RenderEngine? = null

    /** The track whose player refused the native binding. Only that track is followed by the clock from then on. */
    @Volatile
    private var followOnly: String? = null

    /** The start in progress, for a bound engine that reports the host refused it. Controller thread. */
    private var starting: TakeoverAction.Start? = null

    /** A render thread seen gone in the previous step. Controller thread. */
    private var gone: RenderEngine? = null

    /** The track being received, if any. It outlives an engine that stepped aside for it. */
    @Volatile
    private var stream: AtmosTrackStream? = null

    /** A prefetch held back while the track playing is still being received. */
    @Volatile
    private var deferredPrefetch: String? = null

    /** The track after the one playing, received ahead of time and handed over once it comes up. Controller thread. */
    private val prefetched = AtmosPrefetch()

    @Volatile
    private var lastHost: HostState? = null

    @Volatile
    private var lastPrepareAt = 0L

    /** A local audition owns the output: the takeover steps back until it ends. */
    @Volatile
    private var held = false

    private var lastTrack: String? = null

    fun start(initial: AtmosConfig) {
        config = initial
        runCatching { sync.execute(::poll) }
    }

    /** Applies new settings; the next step acts on them. */
    fun update(next: AtmosConfig) {
        config = next
        wake()
    }

    /**
     * A local audition is starting ([true]) or over. Starting waits until the host has its
     * sound back and the engine is down, so the two never play at once.
     */
    fun hold(audition: Boolean) {
        held = audition
        if (!audition) {
            wake()
            return
        }
        val release = Runnable {
            execute(machine.shutdown())
            // An audition owns the output, so the takeover is out of the way whole: what was
            // received for the track after the one playing goes with it.
            letGo(prefetched.release())
            stop()
            publish()
        }
        // Never execute the state machine a second time on the audition thread.
        sync.submit(release).get(3, TimeUnit.SECONDS)
    }

    override fun close() {
        if (closing.getAndSet(true)) return
        closed = true
        // First, on the calling thread: the host must not stay muted because a worker is busy.
        runCatching { bridge.close() }
        engine?.let { current ->
            runCatching { current.stop() }
            // The calling thread may be the UI thread: queue the hand-back, never wait for it.
            if (current is BoundEngine) runCatching { link?.finishLater(current.transport, current.finished, current.interrupted) }
        }
        // Then the orderly shutdown of the engine, the controller thread and the fetch threads.
        runCatching { sync.execute { execute(machine.shutdown()); letGo(prefetched.release()); stop() } }
        runCatching { sync.shutdown() }
    }

    /**
     * The periodic step: one chain for the life of the takeover. Host events run [tick] out
     * of turn. While nothing is being taken over a step a second is enough, which spares
     * the battery of a host that sits in the background.
     */
    private fun poll() {
        if (closed) return
        tick()
        if (closed) return
        val delay = if (machine.phase == TakeoverMachine.Phase.IDLE) IDLE_TICK_MS else TICK_MS
        runCatching { sync.schedule(::poll, delay, TimeUnit.MILLISECONDS) }
    }

    private fun tick() {
        if (closed) return
        try {
            val now = System.nanoTime()
            // Absent libraries are a missed file check; present ones are hashed once per process.
            if (!installed) installed = runCatching { manager.isInstalled() }.getOrDefault(false)
            if (installed && !prepared && now - lastPrepareAt > PREPARE_RETRY_NANOS) {
                lastPrepareAt = now
                prepared = runCatching { bridge.prepare() }
                    .onFailure { log("Atmos 宿主接管初始化失败", it) }.getOrDefault(false)
            }
            if (prepared && installed && !libraryReady && libraryError == null) {
                try {
                    manager.load()
                    libraryReady = true
                } catch (failure: Throwable) {
                    libraryError = TakeoverMachine.describe(failure)
                    log("Atmos 运行库加载失败", failure)
                }
            }
            var host = bridge.sample(clock, now)
            if (host != null && host.trackId != lastTrack) {
                // A new item starts from an unknown motion state: wait for two reports.
                lastTrack = host.trackId
                clock.reset()
                host = host.copy(advancing = false)
            }
            lastHost = host
            if (machine.phase == TakeoverMachine.Phase.IDLE && (stream?.failure != null || held)) {
                // Nothing waits for a stream whose asset will not arrive.
                dropStream()
            }
            val reason = blockReason()
            if (reason != null) {
                if (machine.phase == TakeoverMachine.Phase.IDLE) dropStream()
                deferredPrefetch = null
                letGo(prefetched.release())
            }
            // The track received for after the one playing is let go of once it is over (arrived
            // whole: the cache has it from then on; failed: its track is asked for again when it
            // plays), once it was closed, and once its track is neither playing nor next: a jump
            // elsewhere leaves it behind.
            prefetched.unwanted(host?.trackId, host?.nextTrackId)?.let { left ->
                left.failure?.let { problem -> log("Atmos 预取下一首失败", problem) }
                letGo(left)
            }
            // A prefetch held back while a stream was being received runs once that stream is
            // complete, and never for the track that is playing by then.
            deferredPrefetch?.takeIf { stream?.complete != false && it != machine.trackId }?.let { next ->
                deferredPrefetch = null
                prefetch(next)
            }
            // A host left to a dead or stuck renderer would be silence: muted with nothing
            // playing, or paused for an engine that is gone. That never lasts a second.
            val current = engine
            if (current != null && current.stale(now)) {
                // A render thread posts its last report before it leaves, and a report queued
                // runs before the next step. A thread seen gone twice in a row never reported.
                val silent = !current.exited || gone === current
                gone = if (current.exited && !silent) current else null
                if (silent) {
                    stop()
                    if (machine.phase == TakeoverMachine.Phase.ACTIVE) machine.engineStopped("音频引擎无响应")
                    else machine.started(false, "音频引擎启动超时")
                }
            } else {
                gone = null
            }
            // A following engine holds the host by its mute, which the host can take back at any
            // time. A bound one holds it by a pause of its own making, and reports itself within
            // half a second of losing it: dropped by the host, or a lost route, which was the
            // listener's doing without headphones and is not the track's.
            if (machine.phase == TakeoverMachine.Phase.ACTIVE && current?.holding != true && current !is BoundEngine) {
                machine.engineStopped("宿主音量已恢复")
            }
            // A following engine reports before the step that started it returns. A bound one
            // reports from its own thread: a start that left no engine behind is all that is
            // caught here, or a thread that is gone or silent by the lines above.
            if (machine.phase == TakeoverMachine.Phase.STARTING && engine == null) machine.started(false, "音频引擎启动异常")
            bridge.renew()
            machine.tick(reason == null, reason, host ?: HostState(null, -1, false, 1f, null))
        } catch (failure: Throwable) {
            log("Atmos 接管检查失败", failure)
            runCatching { execute(machine.shutdown()) }
            runCatching { stop() }
        } finally {
            publish()
        }
    }

    /** Why the takeover has to stay out of the way right now, or null when it may act. */
    private fun blockReason(): String? {
        val settings = config
        libraryError?.let { return it }
        if (SingBadgeState.isSingEnabled) return "唱歌模式使用原生音轨"
        qualityBlock.get()?.let { return it }
        return when {
            held -> "本地试听中"
            !settings.takeover -> "强开杜比已关闭"
            runtime.hostVersionCode != AtmosHostBridge.HOST_VERSION -> "当前 Apple Music 版本未适配（需要 7.1.0-beta 1629）"
            !prepared -> "正在连接 Apple Music 播放器"
            !installed -> "请先安装运行库"
            !libraryReady -> "正在加载运行库"
            settings.headphonesOnly && !headphones() -> "请先连接耳机"
            bridge.credentials() == null -> "请先登录 Apple Music"
            else -> null
        }
    }

    private fun headphones(): Boolean = runCatching {
        runtime.application.getSystemService(AudioManager::class.java)
            ?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.any { AtmosHeadphonePolicy.accepts(it.type) } == true
    }.getOrDefault(false)

    private fun wake() {
        if (closed || !woken.compareAndSet(false, true)) return
        runCatching { sync.execute { woken.set(false); tick() } }.onFailure { woken.set(false) }
    }

    private fun execute(actions: List<TakeoverAction>) {
        for (action in actions) {
            runCatching {
                when (action) {
                    is TakeoverAction.Resolve -> resolve(action)
                    is TakeoverAction.Prefetch -> prefetch(action.trackId)
                    TakeoverAction.CancelResolve -> dropStream()
                    is TakeoverAction.Start -> start(action)
                    TakeoverAction.Mute -> takeOver()
                    TakeoverAction.Pause -> engine?.pause()
                    TakeoverAction.Resume -> resumeEngine()
                    is TakeoverAction.SetVolume -> engine?.volume(action.volume)
                    is TakeoverAction.Stop -> stop(action.keepData)
                }
            }.onFailure { log("Atmos 接管动作失败", it) }
        }
    }

    /** The machine is answered on every way out of here: a track whose request threw must not be waited for for good. */
    private fun resolve(action: TakeoverAction.Resolve) {
        val outcome = runCatching {
            val credentials = bridge.credentials() ?: throw IOException("请先登录 Apple Music")
            // After the engine stepped aside the same track is still in hand, still being received
            // or arrived whole by now: no second request.
            val kept = stream?.takeIf { it.trackId == action.trackId && it.failure == null && !it.cancelled.get() }
            kept ?: run {
                dropStream()
                // Received ahead of time for this very track, still arriving or arrived whole: from
                // here on it is the track's own stream and nothing of it is asked for again. One
                // that failed or was closed while it waited is let go of and asked for like any other.
                val ahead = prefetched.release(action.trackId)
                ahead?.takeIf { it.failure != null || it.cancelled.get() }?.let(::letGo)
                ahead?.takeIf { it.failure == null && !it.cancelled.get() }
                    ?.also { log("Atmos 接上提前收到的音轨：已接收 ${it.durationMs / 1000} 秒", null) }
                    ?: AppleMusicAtmosClient(
                        credentials,
                        http = AtmosHttp(isCancelled = { closed }),
                        assetCache = cache,
                        streamDecryptor = AmdlBridge::openStream,
                    ).open(action.trackId) { stage -> report(stage, false) }
            }
        }
        val opened = outcome.getOrNull()
        when {
            opened == null -> machine.resolved(action.generation, null, outcome.exceptionOrNull())
            closed -> letGo(opened)
            else -> {
                stream = opened
                machine.resolved(action.generation, opened, null)
            }
        }
    }

    /**
     * Receives the next track the way the one playing is received, so that its takeover starts
     * from what has arrived by then instead of waiting for the whole asset.
     */
    private fun prefetch(trackId: String) {
        if (closed || held || SingBadgeState.isSingEnabled || qualityBlock.get() != null) return
        // While the track playing is still being received, the next one must not share the line.
        if (stream?.complete == false) {
            deferredPrefetch = trackId
            return
        }
        // Still arriving, or in the cache already: a takeover of it then only asks for the licence.
        if (prefetched.receiving(trackId) || cache.has(trackId)) return
        val credentials = bridge.credentials() ?: return
        runCatching {
            AppleMusicAtmosClient(credentials, http = AtmosHttp(isCancelled = { closed }), assetCache = cache, streamDecryptor = AmdlBridge::openStream).open(trackId)
        }.onSuccess { letGo(prefetched.keep(trackId, it)) }.onFailure { log("Atmos 预取下一首失败", it) }
    }

    /** Lets a stream go: its download stops at once and its samples are dropped. */
    private fun letGo(stream: AtmosTrackStream?) {
        runCatching { stream?.close() }
    }

    /**
     * The independent engine goes first: it is the clock and the native page controls it,
     * as for a local file. It needs the controller of the player the module follows, which
     * is only known once looked for; without it the engine follows the host clock under a
     * mute, which needs nothing from the playback page.
     */
    private fun start(action: TakeoverAction.Start) {
        val original = bridge.player()
        val song = if (followOnly == machine.trackId) null else link?.let { current -> original?.let(current::locate) }
        if (song == null || original == null) startFollowing(action) else startBound(action, song, original)
    }

    private fun startBound(action: TakeoverAction.Start, song: LocalSong, original: Any) {
        val settings = config
        // The host holds the audio focus and opens the output itself through play. The engine
        // is the clock: its output keeps a second of a stream in hand for when the line stalls.
        val next = BoundEngine(settings, action.track, action.positionMs, { cancel, lost ->
            AtmosOutput(runtime.application, settings.headphonesOnly, cancel, lost, preview = false, hostFocus = true,
                bufferMs = STREAM_BUFFER_MS)
        }, checkNotNull(link), song, original, boundListener)
        starting = action
        engine = next
        next.start()
    }

    private fun startFollowing(action: TakeoverAction.Start) {
        starting = null
        val next = TakeoverEngine(runtime.application, action.track, config, clock, { bridge.muted }, ::engineEnded, ::engineYielded, ::interrupt)
        engine = next
        val failure = runCatching { next.start(action.positionMs) }.exceptionOrNull()
        if (failure != null) {
            next.stop()
            engine = null
        }
        when {
            failure == null -> machine.started(true, null)
            // The stream has not received the host position yet: wait, nothing failed.
            failure is AtmosDataPending -> machine.startDeferred()
            else -> machine.started(false, TakeoverMachine.describe(failure))
        }
    }

    /** The engine holds audio: silence the host, then let the engine be heard. */
    private fun takeOver() {
        val current = engine
        val reason = blockReason()
        if (reason != null || closed) {
            machine.engineStopped(reason ?: "已停止", false)
            return
        }
        if (current is BoundEngine) {
            // Its binding paused the original player and the native page owns the output:
            // nothing is muted here.
            if (!current.holding) machine.engineStopped("无法接管 Apple Music 播放页")
            return
        }
        if (current == null || !bridge.mute()) {
            machine.engineStopped("无法静音 Apple Music 原生音频")
            return
        }
        current.volume(lastHost?.volume?.coerceIn(0f, 1f) ?: 1f)
        bridge.renew()
        if (lastHost?.advancing == true) resumeEngine() else current.pause()
    }

    /** Lets the engine be heard; an output that will not start is an engine failure, not a warning. */
    private fun resumeEngine() {
        val current = engine ?: return
        try {
            current.resume()
        } catch (failure: Throwable) {
            // An inaudible engine under a muted host is the one outcome that must not last.
            machine.engineStopped("音频输出启动失败：" + TakeoverMachine.describe(failure))
        }
    }

    private fun stop(keepData: Boolean = false) {
        engine?.let { current ->
            runCatching { current.stop() }
            // A bound engine leaves the original player paused. Hand the host back without
            // waiting for the player's handler; the engine hands back itself when it can.
            if (current is BoundEngine) {
                runCatching { link?.finishLater(current.transport, current.finished, current.interrupted) }
            }
        }
        engine = null
        runCatching { bridge.unmute() }
        if (!keepData) dropStream()
    }

    private fun dropStream() {
        stream?.let { runCatching { it.close() } }
        stream = null
    }

    /** The render thread gave up on its own. Without headphones that was the listener's doing, not the track's. */
    private fun engineEnded(source: TakeoverEngine, reason: String) {
        val blameTrack = headphones()
        runCatching {
            sync.execute {
                if (!closed && engine === source) {
                    machine.engineStopped(reason, blameTrack)
                    publish()
                }
            }
        }
    }

    /**
     * The render thread stepped aside: the host plays on until the stream is ahead of it
     * again. It waits here for the controller, so it is never taken for a dead renderer.
     */
    private fun engineYielded(source: TakeoverEngine, slow: Boolean) {
        val release = Runnable {
            if (!closed && engine === source) {
                machine.engineYielded(slow)
                publish()
            }
        }
        runCatching { sync.submit(release).get(3, TimeUnit.SECONDS) }
    }

    /** The output lost its route: the engine went quiet at once, the next step steps back. */
    private fun interrupt(source: TakeoverEngine) {
        runCatching {
            sync.execute {
                if (!closed && engine === source) {
                    execute(machine.shutdown())
                    publish()
                }
            }
        }
    }

    /** Reports of a bound engine. They run here in the order sent and never keep the engine waiting. */
    private val boundListener = object : BoundEngine.Listener {
        private fun act(source: BoundEngine, block: () -> Unit) {
            runCatching { sync.execute { if (!closed && engine === source) { block(); publish() } } }
                .onFailure { runCatching { link?.finishLater(source.transport, false, false) } }
        }

        /** The engine is over. A machine that has not heard it come up hears that it did not. */
        private fun gone(source: BoundEngine) {
            starting = null
            engine = null
            if (machine.phase == TakeoverMachine.Phase.STARTING) machine.started(false, "音频引擎启动异常")
        }

        override fun bound(source: BoundEngine) = act(source) {
            starting = null
            machine.started(true, null)
        }

        override fun pending(source: BoundEngine) = act(source) {
            starting = null
            engine = null
            machine.startDeferred()
        }

        override fun refused(source: BoundEngine, reason: String) = act(source) {
            log("Atmos 播放页拒绝了接管，本曲改为静音跟随：$reason", null)
            followOnly = machine.trackId
            engine = null
            // Still starting as far as the machine knows: the following engine takes the same start.
            starting?.takeIf { machine.phase == TakeoverMachine.Phase.STARTING }?.let(::startFollowing)
        }

        override fun failed(source: BoundEngine, reason: String) = act(source) {
            starting = null
            engine = null
            machine.started(false, reason)
        }

        override fun finished(source: BoundEngine, lengthMs: Long) = act(source) {
            gone(source)
            machine.engineFinished(lengthMs)
        }

        override fun yielded(source: BoundEngine, slow: Boolean) = act(source) {
            // A line too slow does not change the engine: the independent one is used throughout,
            // and the next start waits for audio further ahead instead.
            gone(source)
            machine.engineYielded(slow)
        }

        override fun ended(source: BoundEngine, reason: String, interrupted: Boolean) = act(source) {
            // Without headphones that was the listener's doing, not the track's. The route may be
            // lost before the machine heard that the engine came up: it then hears why it did not.
            val blame = !interrupted && headphones()
            starting = null
            engine = null
            if (machine.phase == TakeoverMachine.Phase.ACTIVE) machine.engineStopped(reason, blame)
            else machine.started(false, reason, blame)
        }

        override fun dropped(source: BoundEngine) = act(source) {
            gone(source)
            machine.engineStopped("Apple Music 已恢复原生播放")
        }
    }

    private fun publish() {
        if (!closed) runCatching { report(machine.status, machine.phase == TakeoverMachine.Phase.ACTIVE && engine?.holding == true) }
    }

    private fun log(message: String, failure: Throwable?) {
        runCatching { runtime.log(message, failure) }
    }

    companion object {
        /** Steps per second while a track is being resolved, started or rendered. */
        const val TICK_MS = 200L

        /** Steps per second while the host plays on its own. */
        const val IDLE_TICK_MS = 1000L

        /** A host that does not match (other version, missing hook targets) is looked at again a minute later. */
        private const val PREPARE_RETRY_NANOS = 60_000_000_000L

        /** Audio the independent engine keeps queued: what the listener has when the line stalls. */
        private const val STREAM_BUFFER_MS = 1000

        private fun threads(name: String) = ThreadFactory { task ->
            Thread(task, name).apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY + 1
            }
        }
    }
}

/** The render thread leaves the track to the host: a stream has not received as far as the host plays. */
private class Yield(val slow: Boolean) : IOException(TakeoverMachine.RECEIVING)

/**
 * One rendered track, following the host clock under a mute. The decoder and the output
 * belong to the render thread; the other methods only flip flags and call into
 * `AudioTrack`, which is thread-safe.
 */
private class TakeoverEngine(
    private val context: android.content.Context,
    private val track: AtmosSource,
    private val config: AtmosConfig,
    private val clock: HostClock,
    /** The host is in this engine's hands exactly while the mute holds. */
    private val muted: () -> Boolean,
    private val onEnded: (TakeoverEngine, String) -> Unit,
    private val onYielded: (TakeoverEngine, Boolean) -> Unit,
    private val onInterrupted: (TakeoverEngine) -> Unit,
) : RenderEngine {
    private val cancel = AtomicBoolean()

    /** Set by [stop] only: the render thread then leaves without reporting an end of its own. */
    private val released = AtomicBoolean()
    private val go = CountDownLatch(1)
    private val primed = CountDownLatch(1)
    private val failure = AtomicReference<Throwable?>()

    /** True while the host is playing and the output should be heard. */
    @Volatile
    private var audible = true

    /** Last sign of life of the render thread. */
    @Volatile
    private var beat = System.nanoTime()

    /** Sample of the first frame queued in the output, or -1 until the next frame is written. */
    @Volatile
    private var origin = -1L

    /** A write was cut short; re-anchor before writing again. */
    @Volatile
    private var dirty = false

    /** The track's audio ran out: stay silent until the host moves on or seeks back. */
    @Volatile
    private var finished = false

    @Volatile
    private var thread: Thread? = null

    private val output: AtmosOutput = AtmosOutput(context, config.headphonesOnly, cancel, {
        // Nothing through the speaker, not even for the moment until the controller steps back.
        runCatching { output.pause() }
        onInterrupted(this)
    }, preview = false) { !audible }
    private val follower = AtmosFollower()
    private val cursor = AtmosCursor(track)
    private val shaper = PcmShaper(PcmShaper.dbToGain(config.outputGainDb))
    private val frame = ByteBuffer.allocateDirect(OpenJocDecoder.SAMPLES_PER_FRAME * 8).order(ByteOrder.nativeOrder())
    private val floats = frame.asFloatBuffer()
    private val pcm = FloatArray(OpenJocDecoder.SAMPLES_PER_FRAME * 2)
    private val compressed = ByteBuffer.allocateDirect(MAX_SAMPLE_BYTES)

    /** Brings the decoder and the output up and queues the first audio; throws when either fails. */
    fun start(positionMs: Long) {
        check(track.frameCount > 0) { "音轨中没有音频" }
        val worker = Thread({ run(positionMs) }, "AM++_AtmosRender")
        thread = worker
        worker.start()
        if (!primed.await(PRIME_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            stop()
            throw IOException("音频引擎启动超时")
        }
        failure.get()?.let { problem ->
            stop()
            throw problem
        }
    }

    override val holding: Boolean get() = muted()

    override fun pause() {
        audible = false
        go.countDown()
        output.pause()
    }

    override fun resume() {
        audible = true
        output.resume()
        go.countDown()
    }

    override fun volume(volume: Float) = output.setVolume(volume)

    /** Silences the output at once; the render thread then cleans up. */
    override fun stop() {
        released.set(true)
        cancel.set(true)
        audible = false
        runCatching { output.pause() }
        thread?.interrupt()
    }

    /** True once the render thread is gone. It posts its last report before it leaves. */
    override val exited: Boolean get() = thread?.isAlive != true

    /** True when the render thread is gone or stopped reporting. The controller must then unmute the host. */
    override fun stale(nowNanos: Long): Boolean = exited || nowNanos - beat > STALE_NANOS

    private fun run(positionMs: Long) {
        try {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            OpenJocDecoder.create(config.toRenderConfig()).use { decoder ->
                anchor(decoder, positionMs * OpenJocDecoder.SAMPLE_RATE / 1000)
                val deadline = System.nanoTime() + PRIME_NANOS
                var waiting = false
                while (!cancel.get() && output.writtenFrames() < PRIME_SAMPLES && System.nanoTime() < deadline) {
                    when (render(decoder)) {
                        AtmosChunk.SAMPLE -> waiting = false
                        AtmosChunk.ENDED -> break
                        AtmosChunk.PENDING -> {
                            waiting = true
                            Thread.sleep(HOLD_MS)
                        }
                    }
                }
                if (output.writtenFrames() == 0L) {
                    // Short of the host position while the stream is alive: the controller
                    // waits for the data instead of blaming the track.
                    if (waiting && !track.complete) throw AtmosDataPending()
                    throw IOException("未能解码出可播放的音频")
                }
                primed.countDown()
                // The controller opens the gate once the host is muted.
                go.await()
                check(!cancel.get()) { "已停止" }
                while (!cancel.get()) {
                    beat = System.nanoTime()
                    val hostMs = clock.positionAt(beat)
                    if (!audible || hostMs < 0) {
                        output.pause()
                        Thread.sleep(IDLE_MS)
                        continue
                    }
                    // What has not been received cannot be rendered. Leave the track to the host
                    // now, while audio is still queued, rather than run dry under a muted host.
                    if (track.runsDry(hostMs)) throw Yield(slow = true)
                    if (dirty) jump(decoder, hostMs * OpenJocDecoder.SAMPLE_RATE / 1000)
                    output.checkRoute()
                    val played = output.playedFrames()
                    val heard = if (origin >= 0) origin + played else cursor.pts
                    val host = hostMs * OpenJocDecoder.SAMPLE_RATE / 1000
                    when (follower.next(heard, PlaybackSafety.queued(output.writtenFrames(), played), host)) {
                        // Past the end only a jump backwards has anything to play.
                        AtmosFollower.Step.RESYNC ->
                            if (!finished || host < heard) jump(decoder, host) else Thread.sleep(HOLD_MS)
                        AtmosFollower.Step.HOLD -> Thread.sleep(HOLD_MS)
                        AtmosFollower.Step.RENDER -> if (finished) Thread.sleep(HOLD_MS)
                            else if (render(decoder) == AtmosChunk.ENDED) finished = true
                    }
                }
            }
        } catch (problem: Throwable) {
            if (primed.count > 0) failure.set(problem)
            primed.countDown()
            // Quiet at once in either case: the host gets its sound back in the step that follows.
            runCatching { output.pause() }
            when {
                cancel.get() -> {}
                problem is Yield -> onYielded(this, problem.slow)
                problem !is InterruptedException -> onEnded(this, TakeoverMachine.describe(problem))
            }
        } finally {
            beat = System.nanoTime()
            runCatching { output.close() }
        }
    }

    /** Seek: drop what the output still holds and restart the decoder on the frame carrying [sample]. */
    private fun jump(decoder: OpenJocDecoder, sample: Long) {
        // Into a stream no further than it has arrived; beyond that the host plays on for now.
        if (!cursor.seek(sample)) throw Yield(slow = false)
        dirty = false
        finished = false
        output.flush()
        origin = -1
        decoder.reset()
    }

    private fun anchor(decoder: OpenJocDecoder, sample: Long) {
        // The machine only starts the engine on a position the stream covers; a host that
        // moved on meanwhile is waited for, not blamed on the track.
        if (!cursor.seek(sample)) throw AtmosDataPending()
        decoder.reset()
    }

    /** Decodes and writes the next output frame, feeding the decoder until one appears. */
    private fun render(decoder: OpenJocDecoder): AtmosChunk {
        while (true) {
            val info = decoder.receiveFrame(frame)
            if (info == null) {
                compressed.clear()
                val chunk = cursor.feed(compressed, WAIT_MS) { data, pts -> decoder.sendChunk(data, pts) }
                if (chunk != AtmosChunk.SAMPLE) return chunk
                continue
            }
            check(info.sampleRate == OpenJocDecoder.SAMPLE_RATE && info.channelCount == 2 && info.sampleCount in 1..pcm.size / 2) {
                "仅支持 48 kHz 双声道渲染输出"
            }
            floats.rewind()
            floats.get(pcm, 0, info.sampleCount * 2)
            shaper.process(pcm, 0, info.sampleCount * 2)
            output.write(pcm, info.sampleCount)
            if (output.hasPending) dirty = true
            if (origin < 0) origin = info.ptsSamples
            return AtmosChunk.SAMPLE
        }
    }

    companion object {
        private const val MAX_SAMPLE_BYTES = 1 shl 20

        /** 100 ms of real audio queued before the host is muted. */
        private const val PRIME_SAMPLES = OpenJocDecoder.SAMPLE_RATE / 10
        private const val PRIME_TIMEOUT_MS = 2500L
        private const val PRIME_NANOS = 2_000_000_000L

        /** How long one frame waits for a sample that a stream has not received yet. */
        private const val WAIT_MS = 40L

        /** Well under the 3 s mute lease: the host is muted meanwhile. */
        private const val STALE_NANOS = 1_500_000_000L
        private const val IDLE_MS = 10L
        private const val HOLD_MS = 5L
    }
}
