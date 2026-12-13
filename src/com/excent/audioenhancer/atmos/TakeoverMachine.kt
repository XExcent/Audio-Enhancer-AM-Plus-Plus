package com.excent.audioenhancer.atmos

import java.io.IOException
import kotlin.math.abs

/** What the host player is doing, sampled by the takeover controller. */
internal data class HostState(
    /** Adam id of the current item, or null when the host plays nothing this module can read. */
    val trackId: String?,
    /** Playback position in ms, or -1 while the host has no position. */
    val positionMs: Long,
    /** True when the host position advanced since the previous sample. */
    val advancing: Boolean,
    /** Host player volume, 0..1. */
    val volume: Float,
    /** Adam id of the next queue item, when known. */
    val nextTrackId: String?,
)

/** What the takeover controller has to do; a step yields them in order. */
internal sealed class TakeoverAction {
    /** Load [trackId]; only results tagged [generation] are accepted. */
    data class Resolve(val trackId: String, val generation: Int) : TakeoverAction()

    /** Receive [trackId] ahead of time the way the one playing is received, so that its takeover starts from what has arrived. */
    data class Prefetch(val trackId: String) : TakeoverAction()

    object CancelResolve : TakeoverAction()

    /** Bring the engine up at [positionMs]; the outcome goes back through [TakeoverMachine.started]. */
    data class Start(val track: AtmosSource, val positionMs: Long) : TakeoverAction()

    /** Silence the host. Only ever issued after the engine reported a successful start. */
    object Mute : TakeoverAction()

    object Pause : TakeoverAction()
    object Resume : TakeoverAction()
    data class SetVolume(val volume: Float) : TakeoverAction()

    /**
     * Stop the engine and give the host its sound back; always follows an earlier [Mute].
     * With [keepData] the track is still being received: what has arrived is kept for
     * the takeover that follows once more of it is in.
     */
    data class Stop(val reason: String?, val keepData: Boolean = false) : TakeoverAction()
}

/** The engine could not start at the host position because a stream has not received that far. */
internal class AtmosDataPending : IOException(TakeoverMachine.RECEIVING)

/**
 * Decides when the software renderer takes a track over and when it steps back.
 *
 * The invariants the rest of the module relies on: the host is muted only after the
 * engine is up ([TakeoverAction.Mute] follows a successful start and nothing else), every
 * way out of the starting or active state emits [TakeoverAction.Stop], and a track that
 * failed once is left to the host until the process restarts (unless the failure was the
 * listener's doing, such as pulling the headphones out).
 *
 * A track that is still being received is started only once it covers the host
 * position with [leadMs] to spare, and when the host outgrows what has arrived the
 * engine steps aside (the host plays on) until it is covered again.
 */
internal class TakeoverMachine(private val emit: (List<TakeoverAction>) -> Unit) {
    enum class Phase { IDLE, RESOLVING, STARTING, ACTIVE }

    var phase: Phase = Phase.IDLE
        private set

    /** Short, user-facing description of the current state or of the last fallback. */
    var status: String = "等待播放"
        private set

    /** Track being resolved, waited for or rendered. */
    var trackId: String? = null
        private set

    private var generation = 0
    private var ready: AtmosSource? = null
    private val failures = LinkedHashMap<String, String>()
    private val prefetched = HashSet<String>()

    /** Audio a stream must have in hand beyond the host position before the engine starts on it. */
    var leadMs: Long = START_LEAD_MS
        private set
    private var leadTrack: String? = null

    /** Item an engine played to its end, with the length the host reports for it. It is left alone until it plays again. */
    private var playedOut: String? = null
    private var playedOutMs = -1L

    /**
     * Re-evaluates the takeover. [enabled] is false whenever the module has to stay out of the
     * way (switch off, no headphones, runtime missing); [disabledReason] then names the cause.
     */
    fun tick(enabled: Boolean, disabledReason: String?, host: HostState) {
        val actions = ArrayList<TakeoverAction>()
        val id = host.trackId
        val foreignTrack = trackId != null && id != null && id != trackId
        if (phase != Phase.IDLE && (!enabled || id == null || foreignTrack)) {
            stop(if (!enabled) disabledReason else null, actions)
        }
        if (phase == Phase.IDLE) playedOut?.let { done ->
            // The host's own end-of-item handling runs from here (repeat, queue, a drag back).
            // The item plays again once its position moves on from before its end: the hand-back
            // lands on the end, where the player stops and may report the item at zero.
            if (id != done || host.advancing && host.positionMs >= 0 && host.positionMs < playedOutMs - RESTART_MS) playedOut = null
        }
        if (phase == Phase.IDLE) {
            when {
                !enabled -> status = disabledReason ?: "强开杜比已关闭"
                id == null -> status = "等待播放"
                failures[id] != null -> status = failures[id]!!
                id == playedOut -> status = "本曲已播放完毕"
                else -> {
                    trackId = id
                    generation++
                    ready = null
                    phase = Phase.RESOLVING
                    status = "正在获取杜比全景声音轨…"
                    if (leadTrack != id) {
                        leadTrack = id
                        leadMs = START_LEAD_MS
                    }
                    actions += TakeoverAction.Resolve(id, generation)
                }
            }
        }
        // A stream that is still being received starts once it covers the host position with
        // audio to spare: the engine is never asked for what has not arrived.
        val track = ready
        if (phase == Phase.RESOLVING && track != null) {
            val problem = track.failure
            when {
                problem != null -> giveUp(describe(problem))
                host.positionMs >= 0 && covers(track, host.positionMs) -> {
                    phase = Phase.STARTING
                    actions += TakeoverAction.Start(track, host.positionMs)
                }
                host.positionMs >= 0 -> status = "$RECEIVING（已接收 ${track.durationMs / 1000} 秒）"
            }
        }
        if (phase == Phase.ACTIVE) {
            actions += if (host.advancing) TakeoverAction.Resume else TakeoverAction.Pause
            actions += TakeoverAction.SetVolume(host.volume.coerceIn(0f, 1f))
            host.nextTrackId?.let { next ->
                // Once per track and process: a prefetch that failed is not retried every tick.
                if (next != trackId && next !in failures && prefetched.add(next) && prefetched.size <= REMEMBERED_LIMIT) {
                    actions += TakeoverAction.Prefetch(next)
                }
            }
        }
        if (actions.isNotEmpty()) emit(actions)
    }

    /**
     * There is a source for the request tagged [forGeneration]: a complete track or one
     * still being received, or else a [failure].
     */
    fun resolved(forGeneration: Int, track: AtmosSource?, failure: Throwable?) {
        if (phase != Phase.RESOLVING || forGeneration != generation) return
        if (track != null) ready = track else giveUp(describe(failure))
    }

    /**
     * The engine could not start at the host position because a stream has not received
     * that far. Nothing failed: wait for the data and start again.
     */
    fun startDeferred() {
        if (phase != Phase.STARTING) return
        phase = Phase.RESOLVING
        status = RECEIVING
    }

    /** The engine is up, or could not start for [reason]; that failure is the track's unless [remember] is false. */
    @JvmOverloads
    fun started(ok: Boolean, reason: String?, remember: Boolean = true) {
        if (phase != Phase.STARTING) return
        if (ok) {
            phase = Phase.ACTIVE
            status = "OpenJOC 软解中"
            emit(listOf(TakeoverAction.Mute))
        } else {
            giveUp(reason ?: "音频引擎启动失败", remember)
        }
    }

    /**
     * The engine gave up while the host was muted. The track counts as failed unless
     * [remember] is false, for a failure that says nothing about the track.
     */
    fun engineStopped(reason: String, remember: Boolean = true) {
        if (phase != Phase.ACTIVE) return
        val failed = trackId
        val actions = ArrayList<TakeoverAction>()
        stop(reason, actions)
        if (remember) remember(failed, reason)
        if (actions.isNotEmpty()) emit(actions)
    }

    /**
     * The engine stepped aside because the stream has not received as far as the host
     * plays. Nothing is wrong with the track and its data is kept. When the download
     * was too slow to keep up ([slow]), the next start waits for audio further ahead.
     */
    fun engineYielded(slow: Boolean) {
        if (phase != Phase.ACTIVE) return
        if (slow) leadMs = (leadMs * 2).coerceAtMost(MAX_LEAD_MS)
        val actions = ArrayList<TakeoverAction>()
        stop(RECEIVING, actions, keepData = true)
        if (actions.isNotEmpty()) emit(actions)
    }

    /**
     * The engine played the item to its end, the host's own [lengthMs] in ms, and handed the
     * host back there, where its end-of-item handling takes over. Nothing failed, and the
     * item is not taken over again until the host plays it again.
     */
    fun engineFinished(lengthMs: Long) {
        if (phase != Phase.ACTIVE) return
        val done = trackId
        val actions = ArrayList<TakeoverAction>()
        stop(null, actions)
        playedOut = done
        playedOutMs = lengthMs
        if (actions.isNotEmpty()) emit(actions)
    }

    /** Shuts the takeover down; returns the actions that release the host. */
    fun shutdown(): List<TakeoverAction> {
        val actions = ArrayList<TakeoverAction>()
        stop("已退回原生播放", actions)
        return actions
    }

    private fun stop(reason: String?, actions: MutableList<TakeoverAction>, keepData: Boolean = false) {
        when (phase) {
            Phase.IDLE -> return
            // A source that waits for its data is released like an engine; a request still
            // in flight is cancelled where it runs.
            Phase.RESOLVING -> actions += if (ready == null) TakeoverAction.CancelResolve else TakeoverAction.Stop(reason)
            Phase.STARTING, Phase.ACTIVE -> actions += TakeoverAction.Stop(reason, keepData)
        }
        phase = Phase.IDLE
        ready = null
        trackId = null
        status = reason ?: "已退回原生播放"
    }

    /** A stream is ready for the host at [positionMs] once it holds [leadMs] more than that. */
    private fun covers(track: AtmosSource, positionMs: Long): Boolean =
        track.complete || track.durationMs - leadMs >= positionMs

    /** The takeover of the track is given up; the track is left to the host unless the cause was not its own. */
    private fun giveUp(reason: String, remember: Boolean = true) {
        if (remember) remember(trackId, reason)
        phase = Phase.IDLE
        ready = null
        trackId = null
        status = reason
    }

    private fun remember(id: String?, reason: String) {
        if (id == null) return
        failures.remove(id)
        failures[id] = reason
        while (failures.size > REMEMBERED_LIMIT) failures.remove(failures.keys.first())
    }

    companion object {
        const val REMEMBERED_LIMIT = 64
        private const val REASON_LIMIT = 120

        /** Audio a stream must hold beyond the host position before the engine starts on it. */
        const val START_LEAD_MS = 2_000L
        const val MAX_LEAD_MS = 16_000L

        const val RECEIVING = "正在接收杜比全景声音轨…"

        /** An item that ended is playing again once its position is this far behind the furthest one seen. */
        private const val RESTART_MS = 2_000L

        /** User-facing reason of a failed takeover. */
        fun describe(failure: Throwable?): String {
            val message = failure?.message?.trim().orEmpty()
            return (if (message.isEmpty()) failure?.javaClass?.simpleName ?: "未知错误" else message).take(REASON_LIMIT)
        }
    }
}

/**
 * Extrapolates the host position between reports and freezes while the host is paused.
 * The controller thread reports and the render thread reads, so the reads must not be stale.
 */
internal class HostClock {
    @Volatile
    private var baseMs: Long = -1

    @Volatile
    private var baseNanos: Long = 0
    private var previousMs: Long = -1

    /** True when the last two reports showed progress. */
    @Volatile
    var advancing: Boolean = false
        private set

    /** Feeds the position [reportedMs] (negative when the host has none) observed at [nowNanos]. */
    fun sample(reportedMs: Long, nowNanos: Long) {
        if (reportedMs < 0) {
            reset()
            return
        }
        advancing = previousMs >= 0 && reportedMs > previousMs
        baseMs = reportedMs
        baseNanos = nowNanos
        previousMs = reportedMs
    }

    /** Host position at [nowNanos] in ms, or -1 while the host has none. */
    fun positionAt(nowNanos: Long): Long = when {
        baseMs < 0 -> -1L
        advancing -> baseMs + (nowNanos - baseNanos) / 1_000_000L
        else -> baseMs
    }

    fun reset() {
        baseMs = -1
        previousMs = -1
        advancing = false
    }
}

/**
 * Clock follower of the takeover engine. Both outputs run on the same audio hardware
 * clock, so the engine only has to keep its queue short and re-anchor after a jump:
 * a listener position that is [resyncSamples] or more away from the host is a seek.
 */
internal class AtmosFollower(
    private val resyncSamples: Long = RESYNC_SAMPLES,
    private val holdAboveQueued: Long = HOLD_SAMPLES,
) {
    enum class Step { RENDER, HOLD, RESYNC }

    /**
     * Decision for the next block. [audible] is the sample the listener hears, [queued] what
     * the output still holds and [host] where the host player is, all in 48 kHz samples.
     */
    fun next(audible: Long, queued: Long, host: Long): Step = when {
        abs(audible - host) >= resyncSamples -> Step.RESYNC
        queued > holdAboveQueued -> Step.HOLD
        else -> Step.RENDER
    }

    companion object {
        /** 240 ms: further off than this the listener would notice; drop or repeat audio instead. */
        const val RESYNC_SAMPLES = 240L * 48000 / 1000

        /** 160 ms of buffered audio: enough to ride out a scheduler hiccup, short enough to follow. */
        const val HOLD_SAMPLES = 160L * 48000 / 1000
    }
}
