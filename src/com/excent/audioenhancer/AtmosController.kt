package com.excent.audioenhancer

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Process
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.excent.audioenhancer.atmos.AtmosConfig
import com.excent.audioenhancer.atmos.AtmosTrackCache
import com.excent.audioenhancer.atmos.AtmosConfigStore
import com.excent.audioenhancer.atmos.AtmosPipeline
import com.excent.audioenhancer.atmos.IndependentPlayback
import com.excent.audioenhancer.atmos.PlaybackProgress
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import dev.amenhancer.plugin.api.PluginRegistration
import java.io.InputStream
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class AtmosUiState(
    val config: AtmosConfig = AtmosConfig(),
    val installed: Boolean = false,
    val busy: Boolean = true,
    val cancellable: Boolean = false,
    val message: String = "正在检查运行库…",
    val error: Boolean = false,
    /** What the playback takeover is doing, or why it stepped back to the host. */
    val takeoverStatus: String = "",
    /** True while the software renderer plays in place of the host's own audio. */
    val takeoverActive: Boolean = false,
    /** Bytes held by the cache of encrypted assets. */
    val cacheBytes: Long = 0L,
    val local: PlaybackProgress? = null,
    val canBindLocal: Boolean = false,
    val boundTitle: String? = null,
    val localLinked: Boolean = false,
) {
    val softwareOutput: Boolean get() = takeoverActive || localLinked
}

internal class AtmosController(
    private val runtime: PluginContext,
    private val qualityBlock: java.util.function.Supplier<String?>,
    private val onOutputChanged: java.util.function.Consumer<Boolean>,
) : AutoCloseable {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val cache = AtmosTrackCache(java.io.File(runtime.cacheDirectory, "atmos-tracks")) { state.config.cacheLimitBytes }
        .apply { onSizeChanged = { size -> if (!closed) update { it.copy(cacheBytes = size) } } }
    private var generation = 0
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "AM++_Atmos") }
    private val store = AtmosConfigStore(runtime.dataDirectory)
    private val manager = AtmosRuntimeManager(runtime.cacheDirectory)
    @Volatile private var closed = false
    @Volatile private var takeover: AtmosTakeover? = null
    @Volatile private var nowPlaying: NowPlayingBridge? = null
    private var pendingSong: LocalSong? = null
    private var hostPlayback: PluginRegistration? = null
    private var registration: PluginRegistration? = null
    private var observedType: Class<*>? = null
    private var picker: WeakReference<Activity>? = null
    private var request = 0
    private var importing = false
    private var task: Operation? = null

    var state by mutableStateOf(AtmosUiState())
        private set

    private inner class Operation(val playback: Boolean) {
        @Volatile var linked = false
        val interrupted = AtomicBoolean()
        val cancel = AtomicBoolean()
        var transport: IndependentPlayback? = null
        val signal = CancellationSignal()
        val input = AtomicReference<InputStream?>()

        fun stop() {
            if (cancel.getAndSet(true)) return
            // A document provider can block both read and close. Keep IPC off the UI thread.
            Thread({
                runCatching { if (!playback) manager.cancelDownload(cancel) }
                runCatching { signal.cancel() }
                runCatching { input.getAndSet(null)?.close() }
            }, "AM++_AtmosCancel").start()
        }
    }

    fun start() {
        require(Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a") && Process.is64Bit()) {
            "OpenJOC 需要 arm64-v8a 进程"
        }
        runTask("正在检查运行库…", false) {
            observeHostPlayback()
            if (runtime.hostVersionCode == 1629L) {
                runCatching {
                    val next = NowPlayingBridge(runtime.hooks, runtime.hostClassLoader)
                    next.install()
                    synchronized(this) {
                        if (closed) next.close() else nowPlaying = next
                    }
                }.onFailure { runtime.log("Atmos 本地音轨与原生播放页连接失败，保留独立试听", it) }
            }
            val config = runCatching { store.read() }.getOrElse {
                runCatching { runtime.log("Atmos 设置读取失败，使用默认值", it) }
                AtmosConfig()
            }
            val installed = manager.isInstalled()
            applyTakeover(config)
            state.copy(config = config, installed = installed, cacheBytes = cacheBytes(), canBindLocal = nowPlaying != null,
                message = if (installed) "运行库已就绪" else "请下载或导入运行库")
        }
    }

    /**
     * Starts, stops or reconfigures the playback takeover to follow [config]. Worker thread.
     * The takeover is never closed under this monitor: closing may wait for its controller
     * thread, and the UI thread takes the same monitor.
     */
    private fun applyTakeover(config: AtmosConfig) {
        val current: AtmosTakeover?
        val missing: Boolean
        synchronized(this) {
            if (closed) return
            current = takeover
            missing = config.takeover && current == null
            if (!config.takeover) {
                generation++
                takeover = null
            }
        }
        if (!config.takeover) {
            current?.let { retired ->
                runCatching { retired.close() }.onFailure { runtime.log("Atmos 停止接管失败", it) }
            }
            report(generation, "", false)
        } else if (missing) {
            val token = synchronized(this) { ++generation }
            val next = AtmosTakeover(runtime, manager, cache, qualityBlock, { text, active ->
                report(token, text, active)
            }, link = nowPlaying)
            synchronized(this) {
                if (closed) {
                    runCatching { next.close() }
                    return
                }
                takeover = next
            }
            next.start(config)
        } else {
            current?.update(config)
        }
    }

    /** Background threads change the state under this monitor, one read-modify-write at a time. */
    private fun update(change: (AtmosUiState) -> AtmosUiState) = synchronized(this) { state = change(state) }

    @Synchronized
    private fun report(token: Int, text: String, active: Boolean) {
        if (closed || generation != token) return
        val changed = state.takeoverActive != active
        if (!changed && state.takeoverStatus == text) return
        state = state.copy(takeoverStatus = text, takeoverActive = active)
        if (changed) notifyOutput()
    }

    private fun notifyOutput() {
        main.post { if (!closed) onOutputChanged.accept(state.softwareOutput) }
    }

    private fun cacheBytes(): Long = runCatching { cache.sizeBytes() }.getOrDefault(0L)

    /** Deletes the cached assets; the size shown follows on the worker thread. */
    @Synchronized
    fun clearCache() {
        if (closed) return
        worker.execute {
            runCatching { cache.clear() }
            val bytes = cacheBytes()
            if (!closed) update { it.copy(cacheBytes = bytes) }
        }
    }

    private fun observeHostPlayback() {
        // Apple Music 7.1.0-beta (1629), jadx ExoMediaPlayer.java:2477.
        // A new host playback event ends a local audition. The host volume is only
        // touched by the takeover (AtmosHostBridge), never by an audition.
        if (runtime.hostVersionCode != 1629L) return
        try {
            val player = runtime.hostClassLoader.loadClass("com.apple.android.music.playback.player.ExoMediaPlayer")
            val method = player.getDeclaredMethod("onIsPlayingChanged", java.lang.Boolean.TYPE)
            val handle = runtime.hooks.observe(method, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    runCatching {
                        if (call.arguments.firstOrNull() == true) {
                            synchronized(this@AtmosController) { task?.takeIf { it.playback && !it.linked }?.stop() }
                        }
                    }
                }
            })
            synchronized(this) {
                if (closed) handle.close() else hostPlayback = handle
            }
        } catch (failure: Throwable) {
            runCatching { runtime.log("Atmos 使用系统音频焦点管理试听", failure) }
        }
    }

    @Synchronized
    private fun runTask(
        message: String,
        cancellable: Boolean,
        playback: Boolean = false,
        action: (Operation) -> AtmosUiState,
    ) {
        if (closed || task != null || picker != null) return
        val current = Operation(playback)
        task = current
        state = state.copy(message = message, error = false, busy = true, cancellable = cancellable)
        worker.execute {
            // An audition owns the output: the takeover steps back first and returns afterwards.
            val online = if (playback) takeover else null
            val outcome: Result<AtmosUiState> = try {
                online?.hold(true)
                check(!current.cancel.get()) { "已停止" }
                Result.success(action(current))
            } catch (failure: Throwable) {
                if (!current.cancel.get()) runCatching { runtime.log("Atmos 操作失败", failure) }
                val reason = when (failure) {
                    is LinkageError -> "加载运行库失败，请检查系统兼容性并重启 Apple Music"
                    is SecurityException -> "无法读取文件，请重新选择"
                    else -> failure.message?.take(150) ?: "操作失败，请检查文件与运行库"
                }
                Result.failure(IllegalStateException(reason, failure))
            } finally {
                online?.hold(false)
            }
            // Disk work first, outside the monitor: the UI thread takes the same monitor.
            val problem: String? = runCatching { outcome.getOrThrow(); null }.exceptionOrNull()?.message
            val installed = if (problem == null) state.installed else runCatching { manager.isInstalled() }.getOrDefault(state.installed)
            val bytes = cacheBytes()
            synchronized(this) {
                task = null
                if (!closed) {
                    val base = if (problem == null) state else state.copy(installed = installed)
                    val shown = when {
                        current.cancel.get() -> base.copy(message = "已停止", error = false)
                        problem != null -> base.copy(message = problem, error = true)
                        else -> outcome.getOrThrow()
                    }
                    state = shown.copy(local = null, boundTitle = null, localLinked = false, busy = false, cancellable = false, cacheBytes = bytes,
                        takeoverActive = state.takeoverActive, takeoverStatus = state.takeoverStatus)
                }
            }
        }
    }

    fun save(config: AtmosConfig) = runTask("正在保存…", false) {
        store.write(config)
        applyTakeover(config)
        state.copy(config = config, message = "已保存")
    }

    fun download() = runTask("正在连接下载源…", true) { op ->
        manager.download(op.cancel) { percent -> progress(percent) }
        state.copy(installed = true, message = "运行库已安装")
    }

    private fun progress(percent: Int) {
        val text = if (percent == 100) "正在校验运行库…" else "正在读取运行库 $percent%"
        update { it.copy(message = text) }
    }

    @Synchronized
    fun choose(activity: Activity, runtimeZip: Boolean, bindSong: Boolean = false) {
        if (closed || state.busy || activity.isFinishing || activity.isDestroyed) return
        try {
            pendingSong = if (bindSong) {
                check(!SingBadgeState.isSingEnabled) { "请先关闭唱歌模式" }
                checkNotNull(nowPlaying) { "原生播放页尚未就绪" }.capture()
            } else null
            if (observedType != activity.javaClass) {
                // Framework callback used by AM++ EmbeddedSettingsOperations.kt (SAF).
                // Resolve the actual override by signature across the host's class loader.
                val target = generateSequence<Class<*>>(activity.javaClass) { it.superclass }
                    .mapNotNull { type ->
                        runCatching {
                            type.getDeclaredMethod("onActivityResult", Integer.TYPE, Integer.TYPE, Intent::class.java)
                        }.getOrNull()
                    }.first()
                val next = runtime.hooks.observe(target, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        try {
                            acceptResult(call)
                        } catch (failure: Throwable) {
                            runCatching { runtime.log("Atmos 文件选择失败", failure) }
                        }
                    }
                })
                registration?.close()
                registration = next
                observedType = activity.javaClass
            }
            picker = WeakReference(activity)
            importing = runtimeZip
            request = (0x4000..0x7fff).random()
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            }
            state = state.copy(busy = true, cancellable = true,
                message = pendingSong?.let { "为《${it.title}》选择本地音轨…" } ?: "等待选择文件…", error = false)
            activity.startActivityForResult(intent, request)
        } catch (failure: Throwable) {
            picker = null
            pendingSong = null
            val reason = if (failure is IllegalStateException) failure.message else null
            state = state.copy(busy = false, cancellable = false, message = reason ?: "无法打开文件选择器", error = true)
            runCatching { runtime.log("Atmos 文件选择器不可用", failure) }
        }
    }

    @Synchronized
    private fun acceptResult(call: PluginObservation) {
        val owner = picker?.get() ?: return
        if (closed || owner !== call.receiver) return
        val args = call.arguments
        if (args[0] != request) return
        picker = null
        val selected = pendingSong
        pendingSong = null
        val uri = (args[2] as? Intent)?.data
        if (args[1] != Activity.RESULT_OK || uri?.scheme != "content") {
            state = state.copy(busy = false, cancellable = false, message = "已取消选择")
            return
        }
        val install = importing
        state = state.copy(boundTitle = selected?.title)
        runTask(if (install) "正在读取运行库…" else "正在缓冲音轨…", true, playback = !install) { op ->
            open(uri, op).use { input ->
                if (install) {
                    manager.install(input, op.cancel) { progress(it) }
                    state.copy(installed = true, message = "运行库已安装")
                } else {
                    playLocal(uri, input, op, selected)
                }
            }
        }
    }

    private fun open(uri: Uri, op: Operation): InputStream {
        val descriptor = runtime.application.contentResolver.openAssetFileDescriptor(uri, "r", op.signal)
            ?: error("无法打开文件")
        val input = try {
            descriptor.createInputStream()
        } catch (failure: Throwable) {
            descriptor.close()
            throw failure
        }
        op.input.set(input)
        if (op.cancel.get()) {
            input.close()
            error("已停止")
        }
        return input
    }

    private fun playLocal(uri: Uri, input: InputStream, op: Operation, selected: LocalSong?): AtmosUiState {
        val stream = input.buffered()
        stream.mark(8)
        val magic = ByteArray(8)
        java.io.DataInputStream(stream).readFully(magic)
        stream.reset()
        if (String(magic, 4, 4, Charsets.US_ASCII) != "ftyp") {
            check(selected == null) { "原生播放页需要可定位的本地 JOC MP4 文件" }
            return play(stream, op, null)
        }
        // Only use the public platform demuxer for clear MP4 samples.
        return LocalJocSource(runtime.application, uri).use { play(it, op, selected) }
    }

    private fun play(input: InputStream, op: Operation, selected: LocalSong?): AtmosUiState {
        manager.load()
        val config = state.config
        val before = Process.getThreadPriority(Process.myTid())
        try {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            val bridge = selected?.let { checkNotNull(nowPlaying) { "原生播放页已退出" } }
            if (selected != null) {
                // Verify real local JOC before pausing Apple Music. The first seek reopens
                // the decoder on the correct timestamp and discards this probe's PCM.
                check(input is LocalJocSource && input.durationMs > 0) { "本地音轨缺少时长" }
                val probe = AtomicBoolean()
                AtmosPipeline(config).render(input, probe) { _, _ -> probe.set(true) }
                check(probe.get() && !op.cancel.get()) { "本地音轨无法渲染" }
            }
            val transport = IndependentPlayback(op.cancel) { progress ->
                update { it.copy(local = progress, message = "OpenJOC · 48 kHz · " + config.renderMode.label) }
            }
            synchronized(this) { op.transport = transport }
            var ended = false
            var sing: AutoCloseable? = null
            try {
                AtmosOutput(runtime.application, config.headphonesOnly, op.cancel, {
                    op.interrupted.set(true)
                    op.stop()
                }, hostFocus = selected != null).use { output ->
                    if (selected != null && bridge != null) {
                        sing = SingBadgeState.addListener(Runnable { if (SingBadgeState.isSingEnabled) op.stop() })
                        op.linked = true
                        bridge.bind(selected, (input as LocalJocSource).durationMs, transport, op.cancel,
                            Runnable { op.stop(); output.pause() }, output::setVolume)
                        if (!op.cancel.get()) {
                            update { it.copy(localLinked = true) }
                            notifyOutput()
                        }
                    }
                    val position = transport.play(config, input, output)
                    ended = !op.cancel.get()
                    return state.copy(message = "播放完成 · $position 毫秒")
                }
            } finally {
                runCatching { sing?.close() }
                if (bridge != null) {
                    update { it.copy(localLinked = false) }
                    notifyOutput()
                    bridge.finish(transport, ended, op.interrupted.get())
                }
            }
        } finally {
            runCatching { Process.setThreadPriority(before) }
        }
    }

    @Synchronized
    fun pauseLocal(paused: Boolean) {
        if (task?.linked == true) nowPlaying?.hostControl(paused) else task?.transport?.setPaused(paused)
    }

    @Synchronized
    fun seekLocal(positionMs: Long) {
        if (task?.linked == true) nowPlaying?.hostSeek(positionMs) else task?.transport?.seek(positionMs)
    }

    @Synchronized
    fun leaveSettings() {
        if (state.boundTitle == null) stop()
    }

    @Synchronized
    fun stop() {
        if (picker != null) {
            picker = null
            pendingSong = null
            state = state.copy(busy = false, cancellable = false, message = "已取消选择")
        }
        if (state.cancellable) task?.stop()
    }

    @Synchronized
    override fun close() {
        closed = true
        stop()
        // First, so the host gets its sound back even if the rest of the shutdown is slow.
        takeover?.let { current ->
            takeover = null
            runCatching { current.close() }.onFailure { runtime.log("Atmos 停止接管失败", it) }
        }
        runCatching { nowPlaying?.close() }
        nowPlaying = null
        runCatching { hostPlayback?.close() }
        hostPlayback = null
        runCatching { registration?.close() }
        registration = null
        worker.shutdown()
    }
}
