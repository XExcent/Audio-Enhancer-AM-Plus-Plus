package com.excent.audioenhancer

import android.os.Handler
import com.excent.audioenhancer.atmos.IndependentPlayback
import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginHook
import dev.amenhancer.plugin.api.PluginHooks
import dev.amenhancer.plugin.api.PluginRegistration
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** One explicit file selection for one occurrence of a song. Never reused by catalog ID. */
internal class LocalSong(val controller: Any, val player: Any, val queueId: Long, val title: String)

/** The host moved on to a position the stream has not received; the binding left it untouched. */
internal class PositionNotReceived : IllegalStateException("音轨尚未接收到当前位置")

/**
 * Apple Music Android 1629. The app retains its controller, audio focus, queue, artwork and
 * media session. Only the active local item's controls and time are delegated. No asset
 * lookup, account access, reporting hooks or persistent file grants.
 *
 * The online takeover binds the same way, for the song the host itself plays: the original
 * player is paused, the engine is the clock, and every hand-back returns at the heard
 * position. A binding is released exactly once, by whichever side comes first: the worker
 * through [finish], the controller through [finishLater], the host itself through a hook.
 */
internal class NowPlayingBridge(private val hooks: PluginHooks, private val loader: ClassLoader) : AutoCloseable {
    private fun type(suffix: String) = loader.loadClass("com.apple.android.music.playback." + suffix)
    private val controller = type("controller.LocalMediaPlayerController")
    private val forwarding = type("player.ForwardingMediaPlayer")
    private val mediaPlayer = type("player.MediaPlayer")
    private val media2 = type("player.ExoMediaPlayer")
    private val queueItem = type("model.PlayerQueueItem")
    private val song = type("model.PlayerMediaItem")
    private fun Class<*>.field(name: String) = getDeclaredField(name).apply { isAccessible = true }
    private val playerField = controller.field("player")
    private val handlerField = controller.field("controllerHandler")
    private val originalField = forwarding.field("media2Player")
    private val otherPlayer = forwarding.field("media3Active")
    private val exoField = media2.field("player")
    private val item = forwarding.getMethod("getCurrentItem")
    private val id = queueItem.getMethod("getPlaybackQueueId")
    private val model = queueItem.getMethod("getItem")
    private val kind = song.getMethod("getType")
    private val title = song.getMethod("getTitle")
    private val state = mediaPlayer.getMethod("getPlaybackState")
    private val duration = mediaPlayer.getMethod("getDuration")
    private val position = mediaPlayer.getMethod("getCurrentPosition")
    private val volume = mediaPlayer.getMethod("getVolume")
    private val seekable = mediaPlayer.getMethod("canSeek")
    private val pause = mediaPlayer.getMethod("pause")
    private val seek = mediaPlayer.getMethod("seekToPosition", Long::class.javaPrimitiveType!!)
    private val changed = controller.getMethod("onPlaybackStateChanged", mediaPlayer,
        Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
    private val updated = controller.getMethod("onPlaybackStateUpdated", mediaPlayer)
    private val playHost = controller.getMethod("play")
    private val pauseHost = controller.getMethod("pause")
    private val registrations = ArrayList<PluginRegistration>()
    private val active = AtomicReference<Binding?>()
    @Volatile private var latest = WeakReference<Any>(null)
    @Volatile private var closed = false

    private inner class Binding(
        val key: LocalSong,
        val original: Any,
        val handler: Handler,
        val transport: IndependentPlayback,
        val durationMs: Long,
        val nativeDurationMs: Long,
        val stop: Runnable,
        val gain: (Float) -> Unit,
        val lyricHook: PluginRegistration,
        @Volatile var paused: Boolean,
        /** True for the online takeover: the song was playing before the module took it. */
        val takeover: Boolean,
    ) {
        val stateCode get() = if (paused) 2 else 1
        val positionUs get() = transport.positionUs.coerceIn(0L, durationMs * 1000)
        fun control(hold: Boolean) {
            if (paused == hold) return
            val old = stateCode
            paused = hold
            transport.setPaused(hold)
            changed.invoke(key.controller, key.player, old, stateCode)
        }
    }

    /** The handler belongs to the app, not to the UI thread. Never wait for it in a hook. */
    private fun <T> onPlayer(handler: Handler, block: () -> T): T {
        val job = FutureTask { block() }
        check(handler.post(job)) { "原生播放器已退出" }
        try {
            return job.get(2500, TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            job.cancel(false)
        }
    }

    private fun listen(method: Method, action: (PluginCall) -> Unit): PluginRegistration =
        hooks.hook(method, false, object : PluginHook {
            override fun before(call: PluginCall) {
                try {
                    action(call)
                } catch (_: Throwable) {
                    // Fail back to the original method. Never throw across the plugin boundary.
                    active.get()?.let { b ->
                        if (call.receiver === b.key.controller || call.receiver === b.key.player) b.stop.run()
                    }
                }
            }
        })

    fun install() {
        try {
            for (name in listOf("getCurrentPosition", "getPlaybackState", "getPlaybackRate",
                    "getDuration", "getBufferedPosition", "isBuffering", "canSeek", "getCurrentItem")) {
                registrations += listen(controller.getDeclaredMethod(name)) { call ->
                    val owner = call.receiver ?: return@listen
                    if (latest.get() !== owner && !closed) latest = WeakReference(owner)
                    val b = active.get() ?: return@listen
                    if (owner !== b.key.controller) return@listen
                    when (name) {
                        "getCurrentPosition" -> call.returnResult(b.positionUs / 1000)
                        "getPlaybackState" -> call.returnResult(b.stateCode)
                        "getPlaybackRate" -> call.returnResult(if (b.paused) 0f else 1f)
                        "getDuration", "getBufferedPosition" -> call.returnResult(b.durationMs)
                        "isBuffering" -> call.returnResult(false)
                        "canSeek" -> call.returnResult(true)
                    }
                }
            }
            // The original player reports its own pause asynchronously after handoff.
            registrations += listen(changed) { call ->
                val b = active.get() ?: return@listen
                if (call.receiver !== b.key.controller || call.arguments[0] !== b.original) return@listen
                when (call.arguments[2]) {
                    2 -> call.returnResult(null) // acknowledged the underlying pause
                    0, 1 -> abandon(b) // native stop or independent restart owns playback
                }
            }
            val commands = setOf("play", "pause", "seekToPosition", "getPlaybackState", "setVolume",
                "stop", "release", "prepare", "beginHandoff", "changePlaybackIndexBy",
                "setPlaybackIndex", "setPlaybackIndexFromQueueId", "onMedia2CurrentItemChanged")
            val methods = forwarding.declaredMethods.filter { it.name in commands }
            check(methods.map { it.name }.toSet() == commands) { "原生播放控制方法不完整" }
            for (method in methods) registrations += listen(method) { call ->
                val b = active.get() ?: return@listen
                if (call.receiver !== b.key.player) return@listen
                when (method.name) {
                    "getPlaybackState" -> call.returnResult(b.stateCode) // focus loss / regain
                    "play", "pause" -> {
                        b.control(method.name == "pause")
                        call.returnResult(null)
                    }
                    "seekToPosition" -> {
                        b.transport.seek((call.arguments[0] as Long).coerceIn(0, b.durationMs - 1))
                        updated.invoke(b.key.controller, b.key.player)
                        call.returnResult(null)
                    }
                    "setVolume" -> b.gain((call.arguments[0] as Float).coerceIn(0f, 1f))
                    "onMedia2CurrentItemChanged" -> if (call.arguments[0] != b.key.queueId) abandon(b)
                    "changePlaybackIndexBy", "setPlaybackIndex" -> {
                        // Let the original queue perform the skip exactly once.
                        if (abandon(b) && !b.paused) playHost.invoke(b.key.controller)
                    }
                    else -> abandon(b)
                }
            }
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    private fun available(player: Any): Boolean =
        forwarding.isInstance(player) && !(otherPlayer.get(player) as AtomicBoolean).get()

    fun capture(): LocalSong {
        val owner = latest.get() ?: error("请先打开 Apple Music 播放页并播放一首歌曲")
        val player = checkNotNull(playerField.get(owner)) { "播放器尚未就绪" }
        check(!closed && available(player)) { "当前播放类型不支持本地音轨" }
        val current = item.invoke(player) ?: error("当前没有播放中的歌曲")
        val media = model.invoke(current) ?: error("当前没有歌曲信息")
        val queueId = id.invoke(current) as Long
        check(kind.invoke(media) == 1 && queueId >= 0) { "请选择普通歌曲" }
        return LocalSong(owner, player, queueId, title.invoke(media) as? String ?: "当前歌曲")
    }

    /**
     * The song [exo] plays, seen through the controller that owns it. Apple Music 1629:
     * `ForwardingMediaPlayer.addListener` (:592) registers a listener on the media2 player
     * as well, and the controller adds itself that way, so it is among the listeners of
     * `ExoMediaPlayer` (:188, a `Set` of `MediaPlayer.Listener`). It counts only while its
     * own `player` forwards to this very [exo]: playback going on elsewhere never matches.
     * Null when there is none, or when this build does not have that field.
     */
    fun locate(exo: Any): LocalSong? = runCatching {
        if (closed) return null
        val members = media2.getDeclaredField("listeners").apply { isAccessible = true }.get(exo) as? Set<*>
            ?: return null
        for (entry in members) {
            val member = entry ?: continue
            if (!controller.isInstance(member)) continue
            val player = playerField.get(member) ?: continue
            if (!forwarding.isInstance(player) || originalField.get(player) !== exo) continue
            val current = item.invoke(player) ?: continue
            val media = model.invoke(current) ?: continue
            val queueId = id.invoke(current) as? Long ?: continue
            return LocalSong(member, player, queueId, title.invoke(media) as? String ?: "当前歌曲")
        }
        null
    }.getOrNull()

    private fun matches(key: LocalSong): Boolean {
        if (playerField.get(key.controller) !== key.player || !available(key.player)) return false
        val current = item.invoke(key.player) ?: return false
        return id.invoke(current) == key.queueId
    }

    /** Called only on the local file worker, after the file has yielded valid JOC PCM. */
    fun bind(key: LocalSong, durationMs: Long, transport: IndependentPlayback, cancelled: AtomicBoolean,
             stop: Runnable, gain: (Float) -> Unit) {
        attach(key, durationMs, transport, cancelled, stop, gain, null, null)
    }

    /**
     * The online takeover of the song [original] plays. The key comes from [locate] for that
     * very player, so the page last seen is not asked. The length shown is the host's own.
     * [covers] may still refuse once the position the host is at is known: nothing was
     * touched then and [PositionNotReceived] says so. True when the host was playing.
     */
    fun bindTakeover(key: LocalSong, original: Any, covers: (Long) -> Boolean, transport: IndependentPlayback,
                     cancelled: AtomicBoolean, stop: Runnable, gain: (Float) -> Unit): Boolean =
        attach(key, null, transport, cancelled, stop, gain, original, covers)

    /** The host's own length in ms of the item bound for [transport], or -1 while nothing is. */
    fun lengthOf(transport: IndependentPlayback): Long =
        active.get()?.takeIf { it.transport === transport }?.nativeDurationMs ?: -1L

    /** On the player's handler: checks everything, then pauses the original. Returns whether the host was playing. */
    private fun attach(
        key: LocalSong,
        /** Length of the file; null when the audio is the host's own stream. */
        lengthMs: Long?,
        transport: IndependentPlayback,
        cancelled: AtomicBoolean,
        stop: Runnable,
        gain: (Float) -> Unit,
        original: Any?,
        covers: ((Long) -> Boolean)?,
    ): Boolean {
        val handler = handlerField.get(key.controller) as Handler
        return onPlayer(handler) {
            check(!closed && !cancelled.get() && !SingBadgeState.isSingEnabled) { "当前无法切换本地音轨" }
            // The takeover was located from the original player itself; a file selection
            // has to answer for the page the user had open when it started.
            val owner = original?.let { originalField.get(key.player) === it } ?: (latest.get() === key.controller)
            check(matches(key) && owner) { "选择文件期间已切歌，请重新选择" }
            val player = checkNotNull(originalField.get(key.player)) { "原生音轨不可用" }
            val nativeMs = duration.invoke(player) as Long
            val at = position.invoke(player) as Long
            val code = state.invoke(player) as Int
            check(code in 1..2 && seekable.invoke(player) == true && at in 0 until nativeMs) {
                "请先播放可拖动进度的普通歌曲"
            }
            // A file has to be the song's own version; the host's stream has no length of its own.
            val length = lengthMs ?: nativeMs
            check(length > 0 && abs(nativeMs - length) <= 2000L && at < length) {
                "本地文件与当前歌曲时长不符，请选择同一版本"
            }
            if (covers?.invoke(at) == false) throw PositionNotReceived()
            val exo = checkNotNull(exoField.get(player)) { "原生歌词时钟不可用" }
            gain((volume.invoke(player) as Float).coerceIn(0f, 1f))
            val lyric = listen(exo.javaClass.getMethod("getCurrentPositionExact")) { call ->
                val b = active.get()
                if (call.receiver === exo && b?.transport === transport) call.returnResult(b.positionUs)
            }
            val b = Binding(key, player, handler, transport, length, nativeMs, stop, gain, lyric, code == 2, original != null)
            transport.seek(at)
            transport.setPaused(b.paused)
            if (!active.compareAndSet(null, b)) {
                lyric.close()
                error("另一首歌曲正在使用本地音轨")
            }
            try {
                check(!closed && !cancelled.get())
                if (!b.paused) pause.invoke(player)
                updated.invoke(key.controller, key.player)
            } catch (failure: Throwable) {
                if (detach(b) && !b.paused) runCatching { playHost.invoke(key.controller) }
                throw failure
            }
            !b.paused
        }
    }

    private fun detach(b: Binding): Boolean {
        if (!active.compareAndSet(b, null)) return false
        runCatching { b.lyricHook.close() }
        return true
    }

    private fun abandon(b: Binding): Boolean {
        if (!detach(b)) return false
        b.stop.run()
        return true
    }

    /** Returns the host at the heard frame, never the write head. The controller owns focus and the queue. */
    private fun handBack(b: Binding, ended: Boolean, interrupted: Boolean, resume: Boolean) {
        val heard = (b.positionUs / 1000).coerceAtMost(b.nativeDurationMs - 1)
        // The engine's stream may end short of the item (another edition of the song): the
        // host then plays what is left. At the item's own length its end-of-item handling runs.
        val target = if (ended && (!b.takeover || heard >= b.nativeDurationMs - END_TOLERANCE_MS)) b.nativeDurationMs else heard
        try {
            seek.invoke(b.original, target)
        } finally {
            // Let native end-of-window processing handle repeat, shuffle and auto-advance.
            // A takeover may start the host while the module is closing: the song was
            // playing before the module took it.
            if (!b.paused && !interrupted && (resume || !closed)) playHost.invoke(b.key.controller)
            else pauseHost.invoke(b.key.controller)
            updated.invoke(b.key.controller, b.key.player)
        }
    }

    /**
     * Queues the hand-back on the player's handler. The job is never cancelled: a late
     * return is still better than a host that stays paused. Whoever detaches first hands
     * back, so this is safe any number of times and from any thread.
     */
    private fun release(b: Binding, ended: Boolean, interrupted: Boolean, resume: Boolean): FutureTask<Unit>? {
        val job = FutureTask { if (detach(b) && matches(b.key)) handBack(b, ended, interrupted, resume) }
        if (runCatching { b.handler.post(job) }.getOrDefault(false)) return job
        // Nothing runs for this player any more. Only the controller's own messages,
        // which it enqueues itself, are safe from another thread.
        if (detach(b)) runCatching {
            (if (b.paused || interrupted || !resume && closed) pauseHost else playHost).invoke(b.key.controller)
        }
        return null
    }

    /** Waits for the hand-back, so it is never called from the UI thread. */
    fun finish(transport: IndependentPlayback, ended: Boolean, interrupted: Boolean) {
        val job = active.get()?.takeIf { it.transport === transport }
            ?.let { release(it, ended, interrupted, resume = false) } ?: return
        try {
            job.get(2500, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            // The handler is busy; the hand-back runs once it is free.
        } catch (_: InterruptedException) {
            // Stopping the engine does not stop the hand-back.
            Thread.currentThread().interrupt()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    /**
     * The same hand-back without waiting, for a caller that must not block on the player's
     * handler: the takeover controller stepping back, or the UI thread closing the module.
     */
    fun finishLater(transport: IndependentPlayback, ended: Boolean, interrupted: Boolean) {
        active.get()?.takeIf { it.transport === transport }?.let { release(it, ended, interrupted, resume = true) }
    }

    fun hostControl(paused: Boolean) {
        active.get()?.let { (if (paused) pauseHost else playHost).invoke(it.key.controller) }
    }

    fun hostSeek(positionMs: Long) {
        active.get()?.let { controller.getMethod("seekToPosition", Long::class.javaPrimitiveType!!)
            .invoke(it.key.controller, positionMs) }
    }

    override fun close() {
        closed = true
        active.get()?.let { b ->
            if (b.takeover) {
                // Closing the module must not leave a song paused that was playing before.
                release(b, ended = false, interrupted = false, resume = true)
            } else if (abandon(b)) {
                b.handler.post {
                    runCatching {
                        if (matches(b.key)) {
                            seek.invoke(b.original, (b.positionUs / 1000).coerceAtMost(b.nativeDurationMs - 1))
                            pauseHost.invoke(b.key.controller)
                        }
                    }
                }
            }
        }
        registrations.asReversed().forEach { runCatching { it.close() } }
        registrations.clear()
        latest.clear()
    }

    private companion object {
        /** The engine's audio that ends this close to the item's own length counts as the end of the item. */
        private const val END_TOLERANCE_MS = 2000L
    }
}
