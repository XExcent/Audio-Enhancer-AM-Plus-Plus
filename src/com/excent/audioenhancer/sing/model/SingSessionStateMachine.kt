package com.excent.audioenhancer.sing.model

/** Serialized by SingController. Immutable snapshots also serve lock-free UI reads. */
class SingSessionStateMachine {
    companion object {
        const val MAX_STEREO_RETRIES = 1
    }
    private data class Session(val enabled: Boolean = false, val closed: Boolean = false,
                               val active: Boolean = false, val transitioning: Boolean = false)
    private data class Runtime(val ready: Boolean = false, val checking: Boolean = true)
    private data class Backend(val loading: Boolean = false, val deferred: Boolean = false,
                               val checks: Int = 0, val token: Long = 0)
    private data class Track(val dolby: Boolean = false, val guarded: Boolean = false,
                             val switching: Boolean = false, val stereoSessionId: Long = -1L,
                             val stereoAttempts: Int = 0, val restorePending: Boolean = false,
                             val restoreSeq: Long = 0L)
    @Volatile private var session = Session()
    @Volatile private var runtime = Runtime()
    @Volatile private var backend = Backend()
    @Volatile private var track = Track()
    @Volatile var lastMessage = ""
    @Volatile var lastError = ""

    val moduleEnabled get() = session.enabled
    val closed get() = session.closed
    val runtimeReady get() = runtime.ready
    val runtimeChecking get() = runtime.checking
    val currentTrackIsDolby get() = track.dolby
    val backendDeferred get() = backend.deferred
    var separationActive: Boolean
        get() = session.active
        set(value) {
            session = session.copy(active = value)
            if (value) track = track.copy(restorePending = false, restoreSeq = track.restoreSeq + 1L)
            else track = track.copy(stereoSessionId = -1L, stereoAttempts = 0)
        }
    var transitioning: Boolean
        get() = session.transitioning
        set(value) {
            session = session.copy(transitioning = value)
            if (value) track = track.copy(stereoSessionId = -1L, stereoAttempts = 0,
                restorePending = false, restoreSeq = track.restoreSeq + 1L)
        }
    val atmosRestorePending get() = track.restorePending
    fun deferAtmosRestore(): Long {
        val next = track.restoreSeq + 1L
        track = track.copy(restorePending = true, restoreSeq = next)
        return next
    }
    fun consumeDeferredAtmosRestore(seq: Long): Boolean {
        if (!track.restorePending || track.restoreSeq != seq || closed || separationActive || transitioning) return false
        track = track.copy(restorePending = false, restoreSeq = seq + 1L)
        return true
    }
    fun cancelDeferredAtmosRestore() {
        track = track.copy(restorePending = false, restoreSeq = track.restoreSeq + 1L)
    }
    var switchingForSing: Boolean
        get() = track.switching
        set(value) { track = track.copy(switching = value) }
    var dolbyOverrideActive: Boolean
        get() = track.guarded
        set(value) { track = track.copy(guarded = value) }
    var engineLoading: Boolean
        get() = backend.loading
        set(value) { backend = backend.copy(loading = value) }

    fun enable() { if (!closed) session = session.copy(enabled = true) }
    fun runtimeChecked(ready: Boolean) { runtime = Runtime(ready, false) }
    fun close() {
        session = Session(closed = true, active = separationActive, transitioning = transitioning)
        cancelDeferredAtmosRestore()
        cancelBackend()
    }

    fun mayStart(): Boolean {
        if (!transitioning && runtimeReady) return true
        lastError = if (transitioning) "歌曲过渡中，暂时无法开启人声分离" else "请在「人声分离」中安装运行库"
        return false
    }

    fun backendAvailable(missing: String): Boolean {
        if (!engineLoading && missing.isBlank()) return true
        lastError = if (engineLoading) "正在加载模型" else "请先安装 $missing"
        return false
    }

    @JvmOverloads
    fun acceptStereo(hasSelection: Boolean, accepted: Boolean, applied: Boolean,
                     guarded: Boolean, reason: String?, sessionId: Long = 0L): Boolean {
        if (!hasSelection && currentTrackIsDolby) {
            lastError = "当前正在播放杜比全景声且无法切换至立体声，已中止人声分离"
            return false
        }
        if (hasSelection) {
            dolbyOverrideActive = accepted && guarded
            if (!accepted) {
                lastError = reason ?: "无法从杜比全景声切换至立体声，已中止人声分离"
                return false
            }
            if (applied) {
                track = track.copy(stereoSessionId = sessionId, stereoAttempts = MAX_STEREO_RETRIES)
            }
        }
        lastMessage = if (applied) reason ?: "已从杜比全景声切换至立体声音轨" else "已开启人声分离"
        lastError = ""
        return true
    }

    fun restored(guarded: Boolean, applied: Boolean, message: String?, reason: String) {
        track = track.copy(guarded = guarded, restorePending = false, restoreSeq = track.restoreSeq + 1L)
        lastMessage = if (applied && !message.isNullOrBlank()) message else reason
    }

    fun reportSuccess(message: String) {
        lastMessage = message
        lastError = ""
    }

    enum class Playback { NONE, PUBLISH, STOP, REQUIRE_STEREO }

    /** Planning is speculative. Only an accepted stereo reload spends this track's attempt. */
    fun stereoDispatched(sessionId: Long) {
        if (separationActive && !transitioning && track.dolby && track.stereoSessionId == sessionId)
            track = track.copy(stereoAttempts = MAX_STEREO_RETRIES)
    }

    @JvmOverloads
    fun playback(dolby: Boolean, guarded: Boolean, switching: Boolean, sessionId: Long = 0L): Playback {
        val prior = track
        val resetBudget = !dolby || !separationActive || transitioning
                || (sessionId != 0L && prior.stereoSessionId > 0L && prior.stereoSessionId != sessionId)
        val attempts = if (resetBudget) 0 else prior.stereoAttempts
        val trackedSession = if (!dolby || !separationActive || transitioning) -1L
                else if (sessionId != 0L) sessionId else prior.stereoSessionId
        track = prior.copy(dolby = dolby, guarded = guarded, stereoSessionId = trackedSession, stereoAttempts = attempts)
        if (!transitioning && separationActive && dolby && !switching && !prior.switching) {
            if ((prior.guarded && !guarded) || attempts >= MAX_STEREO_RETRIES) {
                track = track.copy(stereoSessionId = -1L, stereoAttempts = 0)
                return Playback.STOP
            }
            return Playback.REQUIRE_STEREO
        }
        return if (prior.dolby != dolby) Playback.PUBLISH else Playback.NONE
    }

    enum class Load { DEFER, POLL, START }
    fun requestBackend(busy: Boolean): Load {
        if (closed || !runtimeReady) return Load.DEFER
        if (separationActive || busy) {
            val checks = if (!backendDeferred || separationActive) 0 else backend.checks
            backend = backend.copy(deferred = true, checks = if (separationActive) 0 else checks + 1)
            // A paused deck may never drain. Retry on mic-on after 15 seconds.
            return if (!separationActive && checks < 30) Load.POLL else Load.DEFER
        }
        backend = backend.copy(deferred = false, token = generation + 1)
        return Load.START
    }

    val generation get() = backend.token
    fun current(token: Long) = !closed && token == generation
    fun cancelBackend() { backend = Backend(token = generation + 1) }
}
