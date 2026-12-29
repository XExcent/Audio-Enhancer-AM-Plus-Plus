/*
 * Apple Music audio-pipeline, vocal-control & badge-avoidance hooks ported from
 * Sing for Android (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Rewritten for AM++ PluginHooks / HookGroup with:
 * - Dynamic SingProxyAudioProcessor injection into DefaultAudioSink
 *   so real-time separation works reliably even when AM++ loads plugins asynchronously after
 *   ExoMediaPlayer was created without VocalsAudioProcessor;
 * - Null-safe ExoMediaPlayer / ForwardingMediaPlayer guards;
 * - Structural quality-badge avoidance via HostResolver so Apple Music's "唱歌模式开" pill
 *   never overlaps whether EXTENDED_BADGE is ON or OFF (2026-12-09).
 */
package com.excent.audioenhancer

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginHook
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import org.francasio.sing.audio.PcmOutput
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import com.excent.audioenhancer.host.SingExoHostSupport as Host
import java.nio.ByteBuffer
import java.util.Collections
import java.util.WeakHashMap

/** Manages Apple Music Sing hooks inside a single [HookGroup]. */
internal class SingPipelineHooks(
    private val runtime: PluginContext,
    private val hostResolver: HostResolver,
    private val processor: SingAudioProcessor,
    private val onTransition: (Boolean) -> Unit,
    private val onUserToggleSeparation: (Boolean) -> Boolean,
    private val onNativeSliderLevel: (Float) -> Unit,
    private val onLongPressVocalControl: (View) -> Unit,
    private val isSingReadyForUi: () -> Boolean,
    private val sliderConfig: () -> SingConfig
) : AutoCloseable {

    companion object {
        // Main-thread only. Existing views survive module disable/enable in the same activity.
        private val controls = WeakHashMap<View, ControlState>()
        @JvmStatic fun hasHostVocalsProcessor(host: Any, vocalsClass: Class<*>): Boolean =
            Host.hasHostVocalsProcessor(host, vocalsClass)

        @JvmStatic fun extractFormatSpecFromConfiguration(cfg: Any): IntArray? =
            Host.extractFormatSpecFromConfiguration(cfg, PcmOutput::bytesPerSample, PcmOutput::isSupportedEncoding)

        @JvmStatic
        fun isAutoMixEqualizer(proc: Any?): Boolean =
            proc != null && runCatching { proc.toString() }.getOrDefault("").contains("AutoMix", ignoreCase = true)

        @JvmStatic
        fun withProcessor(type: Class<*>, array: Array<*>, element: Any): Array<Any?> {
            val kept = ArrayList<Any?>(array.size)
            for (p in array) {
                if (SingProxyAudioProcessor.retired(p) || p === element) continue
                kept.add(p)
            }
            val eqIdx = kept.indexOfFirst { isAutoMixEqualizer(it) }
            val insertIdx = if (eqIdx < 0) kept.size else eqIdx
            val result = Host.processorArray(type, kept.size + 1)
            var out = 0
            for (i in 0 until insertIdx) result[out++] = kept[i]
            result[out++] = element
            for (i in insertIdx until kept.size) result[out++] = kept[i]
            return result
        }
    }

    private class TrackedBadgeViews(withText: View?, noText: View?, karaoke: View?) {
        // WeakHashMap values must never hold strong references back to their View keys or sibling hierarchy.
        private val withTextRef = withText?.let(::WeakReference)
        private val noTextRef = noText?.let(::WeakReference)
        private var karaokeRef = karaoke?.let(::WeakReference)
        val withText: View? get() = withTextRef?.get()
        val noText: View? get() = noTextRef?.get()
        val karaoke: View? get() = karaokeRef?.get()
        fun updateKaraoke(view: View?) { if (view != null && karaokeRef?.get() !== view) karaokeRef = WeakReference(view) }
        var savedWithTextVis: Int? = null
        var savedNoTextVis: Int? = null
        var savedKaraokeVis: Int? = null
        var suppressed: Boolean = false
        var fadingOut: Boolean = false
        var lastHandledTransitionSeq: Long = -1L
    }

    private class ControlState {
        var binding: SingPipelineHooks? = null
        var originalLongClickable = false
        var enabledBeforeFade: Boolean? = null
        var alphaBeforeFade = 1f
    }

    private var fade: SingFadeObserver? = null
    private val hooks = HookGroup(runtime)
    private val mainHandler: Handler? by lazy {
        try {
            Looper.getMainLooper()?.let { Handler(it) }
        } catch (_: Throwable) {
            null
        }
    }
    // Hold neither the host sink nor its processor array strongly. The proxy
    // stays in the active chain while the mic is off, copying PCM verbatim.
    private class MountedChain(
        val proxy: SingProxyAudioProcessor,
        val processors: WeakReference<Any>,
        val configuration: WeakReference<Any>
    )
    private val sinkSingState = Collections.synchronizedMap(WeakHashMap<Any, MountedChain>())
    private var audioTrackField: Field? = null
    private var nextTrackSample = 0L
    private var playingField: Field? = null
    private var configurationField: Field? = null
    private var activeProcessorsField: Field? = null
    @Volatile private var inputStatus: String? = null
    @Volatile private var bufferHookInstalled = false

    private fun sampleUnderruns(sink: Any, mounted: MountedChain) {
        val field = audioTrackField ?: return
        val now = System.nanoTime()
        if (now < nextTrackSample) return
        val owner = mounted.proxy.proxyInstance
        if (processor.activeOwner() !== owner) return
        nextTrackSample = now + 250_000_000L
        try {
            val track = field.get(sink) as? android.media.AudioTrack ?: return
            processor.sampleTrack(owner, track, track.underrunCount)
        } catch (_: Exception) {
            // The sink can replace or release the track between samples.
        }
    }

    fun beginInputCheck() {
        inputStatus = null
    }

    fun inputDiagnostic(): String = if (!bufferHookInstalled) "未找到宿主音频输入接口"
        else inputStatus ?: "等待宿主送入音频"
    @Volatile var lyricsTimer: LyricsControls? = null
    private val badgeSlots = WeakHashMap<View, WeakReference<SingBadgeSlot>>()
    private val trackedBadges = Collections.synchronizedMap(WeakHashMap<View, TrackedBadgeViews>())
    private val sinkProxies = Collections.synchronizedMap(WeakHashMap<Any, SingProxyAudioProcessor>())
    private val fadeOwners = Host.SingFadeOwnerTracker()
    private val allProxyHolders = Collections.synchronizedList(ArrayList<WeakReference<SingProxyAudioProcessor>>())

    @Volatile private var installed = false
    @Volatile private var syncingHostState = false
    @Volatile private var suppressHostInitLevelUntilMs: Long = 0L
    private val sliderGlints = com.excent.audioenhancer.ui.chrome.SingSliderGlints({ installed && processor.isEnabled }, { processor.separatedFrames })
    private val lyricsSlider = SingLyricsSlider(sliderConfig, { installed && processor.isEnabled && !syncingHostState }) {
        // A real drag takes precedence over the initial 1.0 sent by the host.
        suppressHostInitLevelUntilMs = 0L
        onNativeSliderLevel(it)
    }
    @Volatile private var controllerRef: WeakReference<Any>? = null
    @Volatile private var vocalsProcessorClass: Class<*>? = null
    @Volatile private var audioProcessorClass: Class<*>? = null
    @Volatile private var audioFormatClass: Class<*>? = null
    @Volatile private var badgeStateSub: AutoCloseable? = null

    private fun createProxyHolder(): SingProxyAudioProcessor? {
        val apCls = audioProcessorClass ?: return null
        val afCls = audioFormatClass ?: return null
        return try {
            SingProxyAudioProcessor(
                processor = processor,
                audioProcessorInterface = apCls,
                audioFormatClass = afCls,
                isNativeVocalsActive = { false }
            ).also { holder ->
                allProxyHolders.add(WeakReference(holder))
            }
        } catch (t: Throwable) {
            runtime.log("Sing 创建代理 AudioProcessor 失败", t)
            null
        }
    }

    private fun proxyHolderForSink(sink: Any): SingProxyAudioProcessor? {
        sinkProxies[sink]?.let { return it }
        return synchronized(this) {
            sinkProxies[sink]?.let { return@synchronized it }
            createProxyHolder()?.also { sinkProxies[sink] = it }
        }
    }

    @Synchronized
    fun install() {
        if (installed) return
        hooks.requireInstallAllowed()
        val cl = runtime.hostClassLoader
        vocalsProcessorClass = Host.findClass(Host.VOCALS_PROCESSOR, cl)
        audioProcessorClass = Host.findClass(Host.AUDIO_PROCESSOR, cl)
        audioFormatClass = Host.findClass(Host.AUDIO_FORMAT, cl)

        try {
            installVocalStateHooks(cl)
            installTrackEligibilityHooks(cl)
            installAudioSinkHooks(cl)
            installBurstDriver(cl)
            installExoPlayerVocalGuards(cl)
            installFadeObserver(cl)
            installPlaybackControllerHooks(cl)
            installVocalControlLongPressHook(cl)
            SingTabletBadgeGuard.install(runtime, hooks)
            installBadgeAvoidanceHooks(cl)
            badgeStateSub = SingBadgeState.addListener(Runnable {
                val active = SingBadgeState.isSingBadgeAvoidanceActive
                val transition = SingBadgeState.lastTransition
                val seq = SingBadgeState.transitionSeq
                mainHandler?.post {
                    if (!installed || seq != SingBadgeState.transitionSeq) return@post
                    if (SingBadgeState.isSingEnabled) controls.forEach { (view, state) ->
                        if (state.binding === this) bindSliderGlyph(view)
                    }
                    sliderGlints.stateChanged()
                    badgeSlots.values.toList().forEach { it.get()?.refresh() }
                    applyBadgeAvoidanceToTrackedViews(active, transition, seq, fromHostBind = false)
                }
            })
            installed = true
            mainHandler?.post { if (installed) controls.keys.toList().forEach(::bindControl) }
        } catch (t: Throwable) {
            badgeStateSub?.let { try { it.close() } catch (_: Throwable) {} }
            badgeStateSub = null
            hooks.close()
            throw t
        }
    }

    override fun close() {
        synchronized(this) {
            installed = false
            cancelCorrection()
            burstDriver?.stop()
            burstDriver = null
            mainHandler?.removeCallbacksAndMessages(null)
            synchronized(allProxyHolders) {
                for (ref in allProxyHolders) {
                    ref.get()?.detach()
                }
                allProxyHolders.clear()
            }
            mainHandler?.post {
                lyricsSlider.releaseTouch()
                sliderGlints.close()
                for ((view, state) in controls.entries.toList()) {
                    if (state.binding !== this) continue
                    updateControl(view, state, false)
                    view.setOnLongClickListener(null)
                    view.isLongClickable = state.originalLongClickable
                    state.binding = null
                }
            }
            controllerRef = null
            sinkSingState.clear()
            sinkProxies.clear()
            fadeOwners.clear()
            badgeStateSub?.let { try { it.close() } catch (_: Throwable) {} }
            badgeStateSub = null
            SingBadgeState.resetImmediate()
            mainHandler?.post {
                applyBadgeAvoidanceToTrackedViews(
                    active = false,
                    transition = SingBadgeTransition.RESTORE_IMMEDIATE,
                    transitionSeq = SingBadgeState.transitionSeq,
                    fromHostBind = false
                )
                trackedBadges.clear()
                badgeSlots.values.toList().forEach { it.get()?.close() }
                badgeSlots.clear()
                lyricsTimer = null
            }
            SingClockSync.reset()
            hooks.close()
        }
    }

    @Volatile private var pendingCorrection: Runnable? = null
    private val internalSeek = ThreadLocal<Boolean>()

    fun cancelCorrection() {
        pendingCorrection?.let { mainHandler?.removeCallbacks(it) }
        pendingCorrection = null
    }

    // SFA VocalControlHooks: compensate only explicit mic-off, never an
    // automatic crossfade, inference failure, unload or a different song.
    fun stopFromMic(stillCurrent: () -> Boolean): Boolean {
        cancelCorrection()
        if (processor.fadeOutForUser()) return true
        val controller = controllerRef?.get() ?: return false
        val handler = mainHandler ?: return false
        val position = Host.findMethod(controller.javaClass, "getCurrentPosition") ?: return false
        val seek = Host.findMethod(controller.javaClass, "seekToPosition", java.lang.Long.TYPE) ?: return false
        fun readPosition(): Long? = runCatching {
            (position.invoke(controller) as? Number)?.toLong()?.takeIf { it >= 0L }
        }.getOrNull()
        val start = readPosition() ?: return false // Without a controller, keep the safe PCM drain.
        val cushion = processor.stopForUser()
        if (cushion <= 240L) return false
        val task = object : Runnable {
            override fun run() {
                if (pendingCorrection !== this) return
                pendingCorrection = null
                try {
                    if (!installed || processor.isEnabled || controllerRef?.get() !== controller ||
                        fade?.active() == true || !stillCurrent()) return
                    val now = readPosition() ?: return
                    val delay = cushion - 240L
                    val target = if (now - start >= delay / 2L) now - delay else start - 300L
                    internalSeek.set(true)
                    seek.invoke(controller, target.coerceAtLeast(0L))
                } catch (e: Exception) {
                    runtime.log("Sing position correction failed", e)
                } finally {
                    internalSeek.remove()
                }
            }
        }
        pendingCorrection = task
        if (!handler.postDelayed(task, 120L)) pendingCorrection = null
        return false
    }

    fun notifyHostSeparationState(active: Boolean) {
        lyricsSlider.cancelTap()
        val controller = controllerRef?.get() ?: return
        if (active) {
            suppressHostInitLevelUntilMs = System.currentTimeMillis() + 800L
        }
        mainHandler?.post {
            if (!installed || active != processor.isEnabled) return@post
            syncingHostState = true
            try {
                val m = Host.findMethod(controller.javaClass, "setVocalAttenuationMode", Int::class.javaPrimitiveType!!)
                m?.invoke(controller, if (active) 1 else 0)
                if (active) {
                    val levelMethod = Host.findMethod(controller.javaClass, "setVocalAttenuationLevel", Float::class.javaPrimitiveType!!)
                    levelMethod?.invoke(controller, lyricsSlider.currentPosition())
                }
            } catch (_: Throwable) {
            } finally {
                syncingHostState = false
            }
        }
    }

    private fun installVocalStateHooks(cl: ClassLoader) {
        for (clsName in listOf(Host.VOCAL_STATE_COMPANION, Host.VOCAL_STATE_PROVIDER)) {
            val cls = Host.findClass(clsName, cl) ?: continue
            Host.findMethod(cls, "isDeviceSupported")?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun before(call: PluginCall) {
                        call.returnResult(true)
                    }
                }))
            }
            Host.findMethod(cls, "isCodecInputSupported", String::class.java)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun before(call: PluginCall) {
                        val mime = (call.arguments.firstOrNull() as? String)?.trim()?.lowercase().orEmpty()
                        val allowed = mime.contains("mp4a") || mime.contains("aac") || mime.contains("alac") ||
                            mime.contains("ac3") || mime.contains("ac-3") || mime.contains("ec-3") || mime.contains("joc")
                        if (allowed) {
                            call.returnResult(true)
                        }
                    }
                }))
            }
        }
    }

    private fun installTrackEligibilityHooks(cl: ClassLoader) {
        val itemClasses = listOf(
            "com.apple.android.music.model.BasePlaybackItem",
            "com.apple.android.music.playback.model.StoreMediaItem",
            "com.apple.android.music.playback.model.LibraryMediaItem",
            "com.apple.android.music.playback.model.RadioMediaItem"
        )
        for (name in itemClasses) {
            val cls = Host.findClass(name, cl) ?: continue
            val m = Host.findMethod(cls, "isVocalAttenuationAllowed") ?: continue
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    if (isSingReadyForUi()) {
                        call.returnResult(true)
                    }
                }
            }))
        }
    }

    // Use only the format already committed by the host. Its next track may have a
    // pending configuration while the old track is still draining.
    private fun attachToActiveChain(sink: Any) {
        if (!installed) return
        val type = audioProcessorClass ?: return
        val configField = configurationField ?: return
        val activeField = activeProcessorsField ?: return
        try {
            val playing = playingField?.getBoolean(sink) == true
            val cfg = configField.get(sink) ?: return
            val mounted = sinkSingState[sink]
            if (mounted != null && mounted.configuration.get() === cfg &&
                mounted.processors.get() === activeField.get(sink)) {
                mounted.proxy.playbackStarted = playing
                if (playing && processor.isEnabled) {
                    if (inputStatus == null) inputStatus = "已接入处理链，等待分离器接收音频"
                    sampleUnderruns(sink, mounted)
                }
                return
            }
            fun diagnostic(message: String) {
                if (playing && processor.isEnabled) inputStatus = message
            }
            if (Host.getField(cfg, "isInputPcm") == false) {
                diagnostic("当前音轨为压缩直通，无法分离人声")
                return
            }
            // Late module load still has to respect the sink's write cursors.
            if (Host.getField(sink, "inputBuffer") != null) return diagnostic("宿主正在处理上一段输入")
            if ((Host.getField(sink, "drainingAudioProcessorIndex") as? Int ?: -1) >= 0)
                return diagnostic("宿主正在排空旧的音频处理链")
            diagnostic("等待宿主完成音频处理链配置")
            val buffersField = Host.findField(sink.javaClass, "outputBuffers") ?: return
            val active = activeField.get(sink) as? Array<*> ?: return
            val buffers = buffersField.get(sink) as? Array<*> ?: return
            if (buffers.size != active.size) return
            // handleBuffer can consume every new input while the last processor's
            // output is still being written. Waiting for *all* buffers to be empty
            // can therefore prevent late activation for the rest of the song.
            val pendingWrite = Host.getField(sink, "outputBuffer")
            if (pendingWrite != null && (pendingWrite !is ByteBuffer || !pendingWrite.hasRemaining() ||
                    buffers.lastOrNull() !== pendingWrite || Host.getField(cfg, "processingEnabled") != true ||
                    Host.getField(sink, "pendingConfiguration") != null))
                return diagnostic("宿主仍有未完成的音频写入")
            for (index in buffers.indices) {
                val buffer = buffers[index] as? ByteBuffer ?: return
                if (buffer.hasRemaining() && (index != buffers.lastIndex || buffer !== pendingWrite))
                    return diagnostic("音频处理器仍有待输出的数据")
            }
            diagnostic("无法识别宿主的 PCM 输出格式")
            // A late attachment cannot infer output encoding from a compressed input format.
            if (Host.getField(cfg, "outputEncoding") == null) return
            val spec = extractFormatSpecFromConfiguration(cfg) ?: return
            if (spec[1] != 2) {
                diagnostic("当前输出为 ${spec[1]} 声道，分离需要双声道")
                return
            }
            val replacement = if (Host.getField(cfg, "processingEnabled") == false)
                Host.floatConfiguration(cfg, type, spec, PcmOutput.ENCODING_PCM_FLOAT) ?: return else null
            val holder = proxyHolderForSink(sink) ?: return
            holder.playbackStarted = playing
            if (!holder.configureRaw(spec[0], spec[1], spec[2])) return
            if (replacement != null || active.none { it === holder.proxyInstance }) {
                val next = withProcessor(type, if (replacement == null) active else emptyArray<Any>(), holder.proxyInstance)
                // processBuffers drains the final slot first. Preserve the exact object
                // and cursor expected by writeBuffer, never reprocess the old PCM.
                val nextBuffers = Array(next.size) { i ->
                    val old = active.indexOfFirst { it === next[i] }
                    when {
                        pendingWrite is ByteBuffer && i == next.lastIndex -> pendingWrite
                        old < 0 || buffers[old] === pendingWrite -> holder.emptyOutput()
                        else -> buffers[old] as ByteBuffer
                    }
                }
                buffersField.set(sink, nextBuffers)
                try {
                    activeField.set(sink, next)
                    if (replacement != null) configField.set(sink, replacement)
                } catch (t: Throwable) {
                    buffersField.set(sink, buffers)
                    activeField.set(sink, active)
                    throw t
                }
            }
            sinkSingState[sink] = MountedChain(holder, WeakReference(activeField.get(sink)),
                WeakReference(replacement ?: cfg))
            diagnostic("已接入处理链，等待分离器接收音频")
            runtime.log("Sing PCM ${spec[0]} Hz, encoding=${spec[2]}", null)
        } catch (t: Throwable) {
            inputStatus = "接入音频处理链失败"
            runtime.log("Sing PCM attach failed", t)
        }
    }

    // Based on Sing for Android's renderer burst. Only request extra decoding
    // after the foreground sink has delivered real PCM, never on the UI thread.
    private var burstDriver: BurstDriver? = null

    private fun installBurstDriver(cl: ClassLoader) {
        val renderer = Host.findClass("com.apple.android.music.playback.renderer.SVAudioRendererV2", cl) ?: return
        val sink = Host.findClass(Host.DEFAULT_AUDIO_SINK, cl) ?: return
        val render = Host.findMethod(renderer, "render", java.lang.Long.TYPE, java.lang.Long.TYPE) ?: return
        try {
            val driver = BurstDriver(renderer, sink)
            hooks.add(runtime.hooks.observe(render, driver))
            burstDriver = driver
        } catch (e: Exception) {
            runtime.log("Sing burst decoding unavailable", e)
        } catch (e: LinkageError) {
            runtime.log("Sing burst decoding unavailable", e)
        }
    }

    private inner class BurstDriver(rendererClass: Class<*>, sinkClass: Class<*>) : PluginObserver {
        private val fields = Host.BurstFields(rendererClass, sinkClass)
        @Volatile private var pending: Pump? = null
        @Volatile private var disabled = false

        init {
            require(fields.output.returnType == java.lang.Boolean.TYPE && fields.input.returnType == java.lang.Void.TYPE)
        }

        fun stop() {
            disabled = true
            pending?.let { it.handler?.removeCallbacks(it) }
            pending = null
        }

        private fun fail(error: Throwable) {
            stop()
            runtime.log("Sing burst decoding stopped, using normal render ticks", error)
        }

        override fun after(call: PluginObservation) {
            if (!installed || disabled || call.throwable != null) return
            val engine = processor.burstEngine ?: return
            val renderer = call.receiver ?: return
            try {
                val sink = fields.sinkField.get(renderer) ?: return
                val mounted = sinkSingState[sink] ?: return
                if (mounted.processors.get() !== activeProcessorsField?.get(sink)) return
                if (mounted.configuration.get() !== configurationField?.get(sink)) return
                val proxy = mounted.proxy.proxyInstance
                if (processor.activeOwner() !== proxy) return
                val generation = engine.burstGeneration
                val handler = fields.handlerField.get(renderer) as? Handler
                pending?.let {
                    if (it.renderer === renderer && it.handler === handler && it.engine === engine &&
                        it.generation == generation && it.proxy === proxy) return
                    it.handler?.removeCallbacks(it)
                }
                val pump = Pump(renderer, handler, sink, mounted, engine, generation)
                pending = pump
                if (!pump.valid()) pending = null
                else if (!engine.needsStartupBurst || handler == null || handler.looper !== Looper.myLooper()) {
                    // SFA uses one bounded pass in render() after priming, or if
                    // the decoder has no usable Handler on the current thread.
                    pump.run()
                } else {
                    pump.async = true
                    if (!handler.post(pump)) pending = null
                }
            } catch (e: Exception) {
                fail(e)
            }
        }

        private inner class Pump(
            val renderer: Any, val handler: Handler?, val sink: Any, val mounted: MountedChain,
            val engine: SingSeparationEngine, val generation: Long
        ) : Runnable {
            val proxy = mounted.proxy.proxyInstance
            var async = false
            private var lastProgress = System.nanoTime()

            fun valid(): Boolean = installed && !disabled && pending === this && (!async || engine.needsStartupBurst) &&
                processor.burstEngine === engine && engine.burstGeneration == generation &&
                processor.activeOwner() === proxy && fields.handlerField.get(renderer) === handler &&
                fields.sinkField.get(renderer) === sink && fields.playing.getBoolean(sink) &&
                mounted.processors.get() === activeProcessorsField?.get(sink) &&
                mounted.configuration.get() === configurationField?.get(sink) &&
                !fields.ended.getBoolean(renderer) && !fields.changing.getBoolean(renderer) &&
                fields.pendingConfig.get(sink) == null && fields.draining.getInt(sink) < 0

            override fun run() {
                var posted = false
                try {
                    // The decoder recycles its buffers on this same looper. Yield
                    // between batches and never spin while waiting for a packet.
                    for (step in 0 until 32) {
                        if (!valid()) return
                        val before = processor.totalProcessedFrames
                        val hadOutput = fields.output.invoke(renderer) == true
                        if (!valid()) return
                        fields.input.invoke(renderer)
                        if (processor.totalProcessedFrames == before) {
                            if (hadOutput || System.nanoTime() - lastProgress >= 50_000_000L) return
                            break
                        }
                        lastProgress = System.nanoTime()
                    }
                    if (async && valid()) posted = handler?.postDelayed(this, 1L) == true
                } catch (e: Exception) {
                    fail(e)
                } finally {
                    if (!posted && pending === this) pending = null
                }
            }
        }
    }

    private fun installAudioSinkHooks(cl: ClassLoader) {
        val fields = Host.sinkFields(cl) ?: return
        audioTrackField = fields.audioTrack
        playingField = fields.playing ?: return
        configurationField = fields.configuration ?: return
        activeProcessorsField = fields.active ?: return
        for (method in fields.resets) {
            hooks.add(runtime.hooks.observe(method, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    val sink = call.receiver ?: return
                    if (call.throwable != null) return
                    sinkSingState.remove(sink)
                    sinkProxies[sink]?.flushStream()
                }
            }))
        }
        fields.setup?.let { method ->
            hooks.add(runtime.hooks.observe(method, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    if (call.throwable != null) return
                    val sink = call.receiver ?: return
                    sinkSingState.remove(sink)
                    sinkProxies[sink]?.flushStream()
                    attachToActiveChain(sink)
                }
            }))
        }
        // Late enable, including players constructed before the plugin loaded.
        for (method in fields.buffers) {
            hooks.add(runtime.hooks.observe(method, object : PluginObserver {
                override fun before(call: PluginObservation) {
                    call.receiver?.let { attachToActiveChain(it) }
                }
            }))
            bufferHookInstalled = true
        }
    }

    private fun activeAudioSink(): Any? {
        val owner = processor.activeOwner() ?: return null
        synchronized(sinkSingState) {
            return sinkSingState.entries.firstOrNull { it.value.proxy.proxyInstance === owner }?.key
        }
    }

    private fun installExoPlayerVocalGuards(cl: ClassLoader) {
        val exoCls = Host.findClass(Host.EXO_MEDIA_PLAYER, cl)
        fadeOwners.setExoPlayerClass(exoCls)
        val vocalsCls = vocalsProcessorClass
        if (exoCls != null) {
            for (ctor in Host.constructors(exoCls)) {
                hooks.add(runtime.hooks.observe(ctor, object : PluginObserver {
                    override fun after(call: PluginObservation) { fadeOwners.observePlayer(call.receiver) }
                }))
            }
            Host.findMethod(exoCls, "setVocalAttenuationMode", Int::class.javaPrimitiveType!!)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun before(call: PluginCall) {
                        val player = call.receiver ?: return
                        fadeOwners.observePlayer(player)
                        val mode = (call.arguments.firstOrNull() as? Number)?.toInt() ?: 0
                        if (mode == 1) {
                            if (!processor.isEnabled || fade?.active() == true) {
                                call.returnResult(null)
                                return
                            }
                            fadeOwners.markSingPlayer(player)
                            call.arguments[0] = 0
                        }
                        if (vocalsCls == null || !hasHostVocalsProcessor(player, vocalsCls)) call.returnResult(null)
                    }
                    override fun after(call: PluginCall) {
                        if (call.throwable is NullPointerException) {
                            runtime.log("Sing 拦截 ExoMediaPlayer.setVocalAttenuationMode 空指针", call.throwable)
                            call.returnResult(null)
                        }
                    }
                }))
            }
            Host.findMethod(exoCls, "setVocalAttenuationLevel", Float::class.javaPrimitiveType!!)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun before(call: PluginCall) {
                        val player = call.receiver ?: return
                        fadeOwners.observePlayer(player)
                        if (processor.isEnabled) { fadeOwners.markSingPlayer(player); call.returnResult(null); return }
                        if (vocalsCls == null || !hasHostVocalsProcessor(player, vocalsCls)) call.returnResult(null)
                    }
                    override fun after(call: PluginCall) {
                        if (call.throwable is NullPointerException) {
                            runtime.log("Sing 拦截 ExoMediaPlayer.setVocalAttenuationLevel 空指针", call.throwable)
                            call.returnResult(null)
                        }
                    }
                }))
            }
        }
        val fwdCls = Host.findClass(Host.FORWARDING_MEDIA_PLAYER, cl) ?: return
        for (pair in listOf("setVocalAttenuationMode" to Int::class.javaPrimitiveType!!,
            "setVocalAttenuationLevel" to Float::class.javaPrimitiveType!!)) {
            Host.findMethod(fwdCls, pair.first, pair.second)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun after(call: PluginCall) {
                        if (call.throwable is NullPointerException) call.returnResult(null)
                    }
                }))
            }
        }
    }

    private fun installFadeObserver(cl: ClassLoader) {
        try {
            val type = cl.loadClass(Host.FADE_CONTROL)
            val holder = cl.loadClass("com.google.android.exoplayer2.MediaPeriodHolder")
            val observer = SingFadeObserver(type) { active ->
                if (installed) {
                    onTransition(active)
                    mainHandler?.post {
                        if (installed) controls.forEach { (view, state) ->
                            if (state.binding === this) updateControl(view, state, fade?.active() == true)
                        }
                    }
                }
            }
            observer.install(runtime.hooks, hooks, holder)
            fade = observer
            try {
                observer.installPriority(runtime.hooks, hooks, holder) { control ->
                    installed && processor.isEnabled && sliderConfig().preferSing &&
                        fadeOwners.isOwnedByActiveSing(control, activeAudioSink(), controllerRef?.get())
                }
            } catch (e: Exception) {
                runtime.log("宿主不支持优先人声分离，沿用原生歌曲过渡", e)
            }
        } catch (e: ReflectiveOperationException) {
            runtime.log("当前宿主缺少过渡状态接口，无法自动暂停人声分离", e)
        }
        val player = Host.findClass(Host.EXO_MEDIA_PLAYER, cl) ?: return
        for (name in listOf("stop", "release", "onPlayerError")) {
            for (m in Host.methods(player, name)) {
                hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        call.receiver?.let(fadeOwners::observePlayer)
                        if (fade?.active() != true) return
                        val control = call.receiver?.let(Host::readFadeControl)
                        if (control == null) fade?.cancel() else fade?.cancelControl(control)
                    }
                }))
            }
        }
    }

    private fun updateControl(view: View, state: ControlState, locked: Boolean) {
        if (locked) {
            if (state.enabledBeforeFade == null) {
                state.enabledBeforeFade = view.isEnabled
                state.alphaBeforeFade = view.alpha
            }
            view.cancelLongPress()
            view.isEnabled = false
            view.alpha = state.alphaBeforeFade * 0.4f
        } else {
            val enabled = state.enabledBeforeFade ?: return
            view.isEnabled = enabled
            view.alpha = state.alphaBeforeFade
            state.enabledBeforeFade = null
        }
    }

    private fun bindSliderGlyph(view: View) = Host.bindVocalGlyph(view, runtime.hostPackageName, sliderGlints::bind)

    private fun bindControl(view: View) {
        if (!installed) return
        bindSliderGlyph(view)
        val state = controls.getOrPut(view) { ControlState() }
        if (state.binding == null) state.originalLongClickable = view.isLongClickable
        state.binding = this
        view.isLongClickable = true
        view.setOnLongClickListener {
            lyricsSlider.cancelTap()
            if (installed && fade?.active() != true) {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onLongPressVocalControl(it)
            }
            true
        }
        updateControl(view, state, fade?.active() == true)
    }

    private fun installPlaybackControllerHooks(cl: ClassLoader) {
        val ctrlCls = Host.findClass(Host.LOCAL_CONTROLLER, cl) ?: return
        for (ctor in Host.constructors(ctrlCls)) {
            hooks.add(runtime.hooks.observe(ctor, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    call.receiver?.let { controllerRef = WeakReference(it) }
                }
            }))
        }

        Host.findMethod(ctrlCls, "setVocalAttenuationLevel", Float::class.javaPrimitiveType!!)?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    call.receiver?.let { controllerRef = WeakReference(it) }
                    if (syncingHostState) return
                    // Only apply native slider level when Sing is actively running.
                    if (!processor.isEnabled) return
                    val raw = (call.arguments.firstOrNull() as? Number)?.toFloat() ?: 0f
                    if (!raw.isFinite()) return
                    if (System.currentTimeMillis() < suppressHostInitLevelUntilMs && raw >= 0.995f) {
                        call.arguments[0] = lyricsSlider.currentPosition()
                        return
                    }
                    val level = lyricsSlider.level(raw)
                    call.arguments[0] = lyricsSlider.hostPosition(level)
                    onNativeSliderLevel(level)
                }
            }))
        }

        Host.findMethod(ctrlCls, "setVocalAttenuationMode", Int::class.javaPrimitiveType!!)?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val controller = call.receiver ?: return
                    controllerRef = WeakReference(controller)
                    if (syncingHostState) return
                    val mode = (call.arguments.firstOrNull() as? Number)?.toInt() ?: return
                    val wantEnable = mode == 1
                    if (wantEnable && fade?.active() == true) {
                        call.returnResult(null)
                        return
                    }
                    if (wantEnable) {
                        suppressHostInitLevelUntilMs = System.currentTimeMillis() + 800L
                    }
                    val changed = processor.isEnabled != wantEnable
                    val accepted = onUserToggleSeparation(wantEnable)
                    if (changed && accepted) lyricsSlider.confirmToggle()
                    if (wantEnable && !accepted) {
                        call.returnResult(null)
                        return
                    }
                }
            }))
        }

        Host.findMethod(ctrlCls, "seekToPosition", Long::class.javaPrimitiveType!!)?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    if (internalSeek.get() == true) return
                    cancelCorrection()
                    fade?.cancel()
                    SingBadgeState.onPlaybackSeekOrSkip()
                }
            }))
        }
        for (name in listOf("skipToNextItem", "skipToPreviousItem")) {
            Host.findMethod(ctrlCls, name)?.let { m ->
                hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        cancelCorrection()
                        fade?.cancel()
                        SingBadgeState.onPlaybackSeekOrSkip()
                    }
                }))
            }
        }
        Host.findMethod(ctrlCls, "skipToQueueItemWithId", Long::class.javaPrimitiveType!!)?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    cancelCorrection()
                    fade?.cancel()
                    SingBadgeState.onPlaybackSeekOrSkip()
                }
            }))
        }
    }

    private fun installVocalControlLongPressHook(cl: ClassLoader) {
        val controlCls = Host.vocalControl(cl) ?: return
        try {
            val gesture = runCatching { hostResolver.resolveLyricsControls()?.touch }.getOrNull()
            if (!lyricsSlider.install(controlCls, runtime.hooks, hooks, gesture)) {
                runtime.log("Sing 未识别歌词滑块手势，保留播放器音量回调", null)
            }
        } catch (t: Throwable) {
            runtime.log("Sing 歌词滑块手势不可用，保留播放器音量回调", t)
        }

        for (ctor in Host.constructors(controlCls)) {
            hooks.add(runtime.hooks.observe(ctor, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    val view = call.receiver as? View ?: return
                    view.post { bindControl(view) }
                }
            }))
        }
    }

    private fun bindSingSlot(root: View?, resolved: View? = null) {
        if (!installed || Looper.myLooper() != Looper.getMainLooper()) return
        val res = (resolved ?: root)?.resources ?: return
        val pkg = runtime.hostPackageName
        val badge = resolved ?: root?.findViewById<View>(res.getIdentifier("karaoke_badge", "id", pkg)) ?: return
        var slot = badgeSlots[badge]?.get()
        if (slot == null) {
            val text = badge.findViewById<android.widget.TextView>(res.getIdentifier("karaoke_badge_text", "id", pkg)) ?: return
            val titleId = res.getIdentifier("karaoke_badge_on", "string", pkg)
            val title = if (res.configuration.locales[0]?.language == "zh") "唱歌" else if (titleId != 0) res.getString(titleId) else "Sing"
            slot = SingBadgeSlot(badge, text, title) { lyricsTimer }
            badgeSlots[badge] = WeakReference(slot)
        }
        slot.refresh()
    }

    private fun trackBadgeViewsByIdentity(
        withText: View?,
        noText: View?,
        karaoke: View?,
        refreshSavedVisibility: Boolean
    ): TrackedBadgeViews? {
        val key = withText ?: noText ?: return null
        return synchronized(trackedBadges) {
            val existing = trackedBadges[key]
                ?: noText?.let { trackedBadges[it] }
                ?: withText?.let { trackedBadges[it] }
            val entry = if (existing != null && existing.withText === withText && existing.noText === noText) {
                existing.updateKaraoke(karaoke); existing
            } else TrackedBadgeViews(withText, noText, karaoke)
            if (withText != null) trackedBadges[withText] = entry
            if (noText != null) trackedBadges[noText] = entry
            if (refreshSavedVisibility) {
                val wtVis = withText?.visibility
                val ntVis = noText?.visibility
                if (!entry.suppressed || wtVis != View.INVISIBLE) entry.savedWithTextVis = wtVis
                if (!entry.suppressed || ntVis != View.INVISIBLE) entry.savedNoTextVis = ntVis
                if (!SingBadgeState.isSingBadgeAvoidanceActive) entry.suppressed = false
            }
            entry
        }
    }

    /** Nonexclusive badge arbitration coexists with the optional quality menu. */
    private fun installBadgeAvoidanceHooks(cl: ClassLoader) {
        // 1. Structural player badge binding (works on 1626, 1629, and repackaged builds)
        val badgeTarget = try {
            hostResolver.resolvePlayerBadge()
        } catch (_: Throwable) {
            null
        }
        if (badgeTarget != null) {
            for (impl in badgeTarget.impls) {
                hooks.add(runtime.hooks.observe(impl.executeBindings, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        if (call.throwable != null) return
                        val binding = call.receiver ?: return
                        try {
                            val rootView = badgeTarget.rootViewField?.get(binding) as? View
                            val karaoke = badgeTarget.karaokeBadgeField?.get(binding) as? View
                            bindSingSlot(rootView, karaoke)
                            // The menu binder owns quality views only. The native
                            // Sing overlay must work with or without that module.
                            if (SingBadgeState.hasActiveBadgeBinder) return
                            val ctx = rootView?.context
                            val pkg = runtime.hostPackageName
                            val withTextId = if (ctx != null) ctx.resources.getIdentifier("audio_badge_with_text", "id", pkg) else 0
                            val noTextId = if (ctx != null) ctx.resources.getIdentifier("audio_badge_no_text", "id", pkg) else 0
                            val withText = (if (withTextId != 0) rootView?.findViewById<View>(withTextId) else null)
                                ?: badgeTarget.fallbackWithTextBadge?.get(binding) as? View
                            val noText = (if (noTextId != 0) rootView?.findViewById<View>(noTextId) else null)
                                ?: badgeTarget.fallbackNoTextBadge?.get(binding) as? View
                            val tracked = trackBadgeViewsByIdentity(
                                withText = withText,
                                noText = noText,
                                karaoke = karaoke,
                                refreshSavedVisibility = true
                            )
                            if (tracked != null && SingBadgeState.isSingBadgeAvoidanceActive) {
                                applyAvoidanceToEntry(
                                    entry = tracked,
                                    active = true,
                                    transition = SingBadgeState.lastTransition,
                                    transitionSeq = SingBadgeState.transitionSeq,
                                    fromHostBind = true
                                )
                            }
                        } catch (_: Throwable) {}
                    }
                }))
            }
        }

        // 2. PlayerLyricsViewFragment.onCreateView & karaoke-badge updater void(VocalAttenuationControl$d)
        val lyricsFragCls = Host.findClass(Host.LYRICS_FRAGMENT, cl)
        if (lyricsFragCls != null) {
            Host.findMethod(
                lyricsFragCls,
                "onCreateView",
                LayoutInflater::class.java,
                ViewGroup::class.java,
                Bundle::class.java
            )?.let { m ->
                hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        val view = call.result as? View ?: return
                        try {
                            val pkg = runtime.hostPackageName
                            bindSingSlot(view)
                            val withTextId = view.resources.getIdentifier("audio_badge_with_text", "id", pkg)
                            val noTextId = view.resources.getIdentifier("audio_badge_no_text", "id", pkg)
                            val withText = if (withTextId != 0) view.findViewById<View>(withTextId) else null
                            val noText = if (noTextId != 0) view.findViewById<View>(noTextId) else null
                            val unmanagedWithText = withText?.takeUnless { SingBadgeState.isManagedView(it) }
                            val unmanagedNoText = noText?.takeUnless { SingBadgeState.isManagedView(it) }
                            val tracked = trackBadgeViewsByIdentity(
                                withText = unmanagedWithText,
                                noText = unmanagedNoText,
                                karaoke = null,
                                refreshSavedVisibility = false
                            )
                            if (tracked != null && SingBadgeState.isSingBadgeAvoidanceActive) {
                                applyAvoidanceToEntry(
                                    entry = tracked,
                                    active = true,
                                    transition = SingBadgeTransition.HOLD_HIDDEN,
                                    transitionSeq = SingBadgeState.transitionSeq,
                                    fromHostBind = true
                                )
                            }
                        } catch (_: Throwable) {}
                    }
                }))
            }

            // Guard host karaoke-badge updater void(VocalAttenuationControl$d) so its fade animations
            // never flash the lossless/quality badge back over the "唱歌模式已开启 / Sing" pill.
            val vacDCls = Host.findClass(Host.VOCAL_CONTROL_STATE_ENUM, cl)
            if (vacDCls != null) {
                val updater = Host.badgeUpdater(lyricsFragCls, vacDCls)
                val getView = Host.findMethod(lyricsFragCls, "getView")
                if (updater != null) {
                    hooks.add(runtime.hooks.observe(updater, object : PluginObserver {
                        override fun after(call: PluginObservation) {
                            if (!installed || call.throwable != null) return
                            // Also covers enabling the plugin on an already bound page.
                            runCatching { bindSingSlot(getView?.invoke(call.receiver) as? View) }
                                .onFailure { runtime.log("唱歌标识绑定失败", it) }
                            if (SingBadgeState.isSingBadgeAvoidanceActive) {
                                applyBadgeAvoidanceToTrackedViews(
                                    active = true,
                                    transition = SingBadgeState.lastTransition,
                                    transitionSeq = SingBadgeState.transitionSeq,
                                    fromHostBind = true
                                )
                            }
                        }
                    }))
                }
            }
        }

        // 3. Guard host badge fade-animation helper q8.X2.I(View, int, boolean) when present
        val x2Cls = Host.findClass(Host.HOST_BADGE_ANIM_HELPER, cl)
        if (x2Cls != null) {
            Host.findMethod(x2Cls, "I", View::class.java, Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)?.let { m ->
                hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        val v = call.arguments.firstOrNull() as? View ?: return
                        if (!SingBadgeState.isSingBadgeAvoidanceActive) return
                        val targetVis = (call.arguments.getOrNull(1) as? Number)?.toInt() ?: View.VISIBLE
                        if (targetVis != View.VISIBLE) return
                        val isTracked = synchronized(trackedBadges) { trackedBadges.containsKey(v) }
                        if (isTracked || SingBadgeState.isManagedView(v)) {
                            v.animate()?.cancel()
                            v.alpha = 0f
                            v.visibility = View.INVISIBLE
                        }
                    }
                }))
            }
        }
    }

    private fun applyBadgeAvoidanceToTrackedViews(
        active: Boolean,
        transition: SingBadgeTransition,
        transitionSeq: Long,
        fromHostBind: Boolean
    ) {
        val uniqueEntries = synchronized(trackedBadges) {
            val seen = java.util.IdentityHashMap<TrackedBadgeViews, Boolean>()
            val list = ArrayList<TrackedBadgeViews>()
            for (e in trackedBadges.values) {
                if ((e.withText != null || e.noText != null) && seen.put(e, true) == null) list.add(e)
            }
            list
        }
        for (entry in uniqueEntries) {
            if (SingBadgeState.isManagedView(entry.withText) ||
                SingBadgeState.isManagedView(entry.noText) ||
                SingBadgeState.isManagedView(entry.karaoke)
            ) {
                continue
            }
            try {
                applyAvoidanceToEntry(entry, active, transition, transitionSeq, fromHostBind)
            } catch (_: Throwable) {}
        }
    }

    private fun fadeOutBadgeView(view: View, entry: TrackedBadgeViews) {
        if (view.visibility == View.VISIBLE && view.alpha > 0.01f) {
            entry.fadingOut = true
            view.animate()?.cancel()
            view.animate()
                ?.alpha(0f)
                ?.setDuration(SingBadgeState.FADE_OUT_DURATION_MS)
                ?.withEndAction {
                    entry.fadingOut = false
                    if (SingBadgeState.isSingBadgeAvoidanceActive) {
                        view.alpha = 0f
                        view.visibility = View.INVISIBLE
                    }
                }
                ?.start()
        } else {
            view.animate()?.cancel()
            view.alpha = 0f
            if (view.visibility == View.VISIBLE) {
                view.visibility = View.INVISIBLE
            }
        }
    }

    private fun restoreBadgeView(view: View, savedVis: Int?, animateFadeIn: Boolean) {
        view.animate()?.cancel()
        if (savedVis != null) {
            view.visibility = savedVis
        }
        if (animateFadeIn && view.visibility == View.VISIBLE) {
            view.alpha = 0f
            view.animate()
                ?.alpha(1f)
                ?.setDuration(SingBadgeState.FADE_IN_DURATION_MS)
                ?.start()
        } else {
            view.alpha = 1f
        }
    }

    private fun applyAvoidanceToEntry(
        entry: TrackedBadgeViews,
        active: Boolean,
        transition: SingBadgeTransition,
        transitionSeq: Long,
        fromHostBind: Boolean
    ) {
        if (active) {
            if (!entry.suppressed) {
                if (entry.savedWithTextVis == null) entry.savedWithTextVis = entry.withText?.visibility
                if (entry.savedNoTextVis == null) entry.savedNoTextVis = entry.noText?.visibility
                entry.suppressed = true
            }
            val shouldAnimateFadeOut = !fromHostBind &&
                transition == SingBadgeTransition.FADE_OUT &&
                transitionSeq != entry.lastHandledTransitionSeq
            entry.lastHandledTransitionSeq = transitionSeq

            if (shouldAnimateFadeOut) {
                entry.withText?.let { fadeOutBadgeView(it, entry) }
                entry.noText?.let { fadeOutBadgeView(it, entry) }
            } else if (!entry.fadingOut) {
                // Keep quality badges quietly hidden during Sing active & 3.5s post-disable hold
                // without interrupting an in-flight 250ms fade-out or shifting layout with GONE.
                entry.withText?.let {
                    it.animate()?.cancel()
                    it.alpha = 0f
                    if (it.visibility == View.VISIBLE) it.visibility = View.INVISIBLE
                }
                entry.noText?.let {
                    it.animate()?.cancel()
                    it.alpha = 0f
                    if (it.visibility == View.VISIBLE) it.visibility = View.INVISIBLE
                }
            }
        } else if (entry.suppressed) {
            entry.suppressed = false
            entry.fadingOut = false
            val animateFadeIn = !fromHostBind &&
                transition == SingBadgeTransition.FADE_IN &&
                transitionSeq != entry.lastHandledTransitionSeq
            entry.lastHandledTransitionSeq = transitionSeq
            entry.withText?.let { restoreBadgeView(it, entry.savedWithTextVis, animateFadeIn) }
            entry.noText?.let { restoreBadgeView(it, entry.savedNoTextVis, animateFadeIn) }
            entry.savedWithTextVis = null
            entry.savedNoTextVis = null
            entry.savedKaraokeVis = null
        }
    }
}
