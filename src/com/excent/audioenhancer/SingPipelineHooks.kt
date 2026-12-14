/*
 * Apple Music audio-pipeline, vocal-control & badge-avoidance hooks ported from
 * Sing for Android (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Rewritten for AM++ PluginHooks / HookGroup with:
 * - Dynamic SingProxyAudioProcessor injection into DefaultAudioSink (incl. live Configuration)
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
import dev.amenhancer.plugin.api.PluginHooks
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import org.francasio.sing.audio.PcmOutput
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.util.Collections
import java.util.WeakHashMap

/**
 * Manages all Apple Music Sing hooks inside a single AM++ [HookGroup].
 */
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
        private const val VOCAL_STATE_PROVIDER = "com.apple.android.music.playback.player.VocalAttenuationStateProvider"
        private const val VOCAL_STATE_COMPANION = "$VOCAL_STATE_PROVIDER\$Companion"
        private const val PREM_RESAMPLE = "com.apple.android.music.playback.processors.PremResampleAudioProcessor"
        private const val SV_AUDIO_RENDERER = "com.apple.android.music.playback.renderer.SVAudioRendererV2"
        private const val EXO_MEDIA_PLAYER = "com.apple.android.music.playback.player.ExoMediaPlayer"
        private const val FORWARDING_MEDIA_PLAYER = "com.apple.android.music.playback.player.ForwardingMediaPlayer"
        private const val DEFAULT_AUDIO_SINK = "com.google.android.exoplayer2.audio.DefaultAudioSink"
        private const val EXO_FORMAT = "com.google.android.exoplayer2.Format"
        private const val AUDIO_PROCESSOR = "com.google.android.exoplayer2.audio.AudioProcessor"
        private const val AUDIO_FORMAT = "com.google.android.exoplayer2.audio.AudioProcessor\$AudioFormat"
        private const val VOCALS_PROCESSOR = "com.apple.android.music.playback.processors.VocalsAudioProcessor"
        private const val LOCAL_CONTROLLER = "com.apple.android.music.playback.controller.LocalMediaPlayerController"
        private const val FADE_CONTROL = "com.apple.android.music.playback.player.PlayerAudioFadeControl"
        private const val VOCAL_CONTROL_VIEW = "com.apple.android.music.common.views.VocalAttenuationControl"
        private const val VOCAL_CONTROL_VIEW_FALLBACK = "com.apple.android.music.lyrics.views.VocalAttenuationControl"
        private const val VOCAL_CONTROL_STATE_ENUM = "com.apple.android.music.common.views.VocalAttenuationControl\$d"
        private const val LYRICS_FRAGMENT = "com.apple.android.music.player.fragment.PlayerLyricsViewFragment"
        private const val HOST_BADGE_ANIM_HELPER = "q8.X2"

        @JvmStatic
        fun ensureVocalsProcessorOnHost(
            host: Any,
            vocalsClass: Class<*>,
            supplier: () -> Any?
        ): Boolean {
            var hasNonNull = false
            fun inspectObject(target: Any, depth: Int) {
                var c: Class<*>? = target.javaClass
                while (c != null && c != Any::class.java) {
                    for (f in c.declaredFields) {
                        if (Modifier.isStatic(f.modifiers)) continue
                        val ft = f.type
                        if (vocalsClass.isAssignableFrom(ft)) {
                            try {
                                f.isAccessible = true
                                val current = f.get(target)
                                if (current != null) {
                                    hasNonNull = true
                                } else {
                                    val candidate = supplier()
                                    if (candidate != null && ft.isInstance(candidate)) {
                                        f.set(target, candidate)
                                        hasNonNull = true
                                    }
                                }
                            } catch (_: Throwable) {}
                        } else if (depth == 0 && ft.isArray && ft.componentType?.isPrimitive != true) {
                            try {
                                f.isAccessible = true
                                val arr = f.get(target) as? Array<*> ?: continue
                                for (elem in arr) {
                                    if (elem != null && elem.javaClass.name.contains("SVAudioRenderer")) {
                                        inspectObject(elem, 1)
                                    }
                                }
                            } catch (_: Throwable) {}
                        } else if (depth == 0 && ft.name.contains("SVAudioRenderer")) {
                            try {
                                f.isAccessible = true
                                val elem = f.get(target)
                                if (elem != null) inspectObject(elem, 1)
                            } catch (_: Throwable) {}
                        }
                    }
                    c = c.superclass
                }
            }
            inspectObject(host, 0)
            return hasNonNull
        }

        /**
         * Pure-JVM testable helper: resolves the post-resampler PCM format (outputSampleRate,
         * channelCount, outputEncoding) from an ExoPlayer `DefaultAudioSink$Configuration` object.
         *
         * Crucial for 24-bit/32-bit Lossless tracks: ExoPlayer's `FloatResamplingAudioProcessor`
         * sits upstream in `toFloatPcmAvailableAudioProcessors` and converts 24-bit/32-bit integer
         * input into `ENCODING_PCM_FLOAT` (`outputEncoding = 4`, 4 bytes/sample). Reading
         * `outputEncoding` + `outputPcmFrameSize` FIRST prevents 3-byte vs 4-byte framing corruption
         * and prevents dividing `inputPcmFrameSize` (6 bytes) by `bytesPerSample(outputEncoding)` (4).
         */
        @JvmStatic
        fun extractFormatSpecFromConfiguration(cfg: Any): IntArray? {
            fun readInt(target: Any, name: String, def: Int): Int {
                var c: Class<*>? = target.javaClass
                while (c != null && c != Any::class.java) {
                    try {
                        val f = c.getDeclaredField(name)
                        f.isAccessible = true
                        return f.getInt(target)
                    } catch (_: NoSuchFieldException) {
                        c = c.superclass
                    } catch (_: Throwable) {
                        return def
                    }
                }
                return def
            }

            var fmtObj: Any? = null
            var c: Class<*>? = cfg.javaClass
            while (c != null && c != Any::class.java && fmtObj == null) {
                for (f in c.declaredFields) {
                    if (Modifier.isStatic(f.modifiers)) continue
                    if (f.type.name == EXO_FORMAT || f.name == "inputFormat") {
                        try {
                            f.isAccessible = true
                            fmtObj = f.get(cfg)
                            if (fmtObj != null) break
                        } catch (_: Throwable) {}
                    }
                }
                c = c.superclass
            }

            val inputCh = if (fmtObj != null) readInt(fmtObj, "channelCount", -1) else -1
            val outSr = readInt(cfg, "outputSampleRate", readInt(cfg, "inputSampleRate", -1))
            val outEnc = readInt(cfg, "outputEncoding", -1)
            val outBps = PcmOutput.bytesPerSample(outEnc)
            if (outSr > 0 && outBps > 0) {
                val outFrameSize = readInt(cfg, "outputPcmFrameSize", -1)
                val outCh = when {
                    outFrameSize > 0 && outFrameSize % outBps == 0 -> outFrameSize / outBps
                    inputCh > 0 -> inputCh
                    else -> -1
                }
                if (outCh > 0) {
                    return intArrayOf(outSr, outCh, outEnc)
                }
            }

            if (fmtObj != null) {
                val inSr = readInt(fmtObj, "sampleRate", -1)
                val inEnc = readInt(fmtObj, "pcmEncoding", -1)
                if (inSr > 0 && inputCh > 0 && PcmOutput.isSupportedEncoding(inEnc)) {
                    return intArrayOf(inSr, inputCh, inEnc)
                }
            }
            return null
        }
        @JvmStatic
        fun isAutoMixEqualizer(proc: Any?): Boolean =
            proc != null && runCatching { proc.toString() }.getOrDefault("").contains("AutoMix", ignoreCase = true)

        @JvmStatic
        fun findConfigureMethods(sinkCls: Class<*>, formatCls: Class<*>?): List<Method> =
            sinkCls.declaredMethods.filter { m ->
                m.name == "configure" && m.parameterTypes.isNotEmpty() && (
                    (formatCls != null && m.parameterTypes[0] == formatCls) ||
                        (m.parameterTypes.size >= 3 &&
                            m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                            m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                            m.parameterTypes[2] == Int::class.javaPrimitiveType)
                    )
            }

        @Suppress("UNCHECKED_CAST")
        private fun withProcessor(type: Class<*>, array: Array<*>, element: Any): Array<Any?> {
            val kept = ArrayList<Any?>(array.size)
            for (p in array) {
                if (SingProxyAudioProcessor.retired(p) || p === element) continue
                kept.add(p)
            }
            val eqIdx = kept.indexOfFirst { isAutoMixEqualizer(it) }
            val insertIdx = if (eqIdx < 0) kept.size else eqIdx
            val result = java.lang.reflect.Array.newInstance(type, kept.size + 1) as Array<Any?>
            var out = 0
            for (i in 0 until insertIdx) result[out++] = kept[i]
            result[out++] = element
            for (i in insertIdx until kept.size) result[out++] = kept[i]
            return result
        }

        @JvmStatic
        @Suppress("UNCHECKED_CAST")
        fun ensureBeforeAutoMix(
            type: Class<*>,
            array: Array<*>,
            predicate: (Any) -> Boolean
        ): Array<Any?>? {
            val eqIdx = array.indexOfFirst { isAutoMixEqualizer(it) }
            if (eqIdx < 0) return null
            val needsMove = (eqIdx + 1 until array.size).any { i ->
                val p = array[i]
                p != null && predicate(p)
            }
            if (!needsMove) return null
            val moving = ArrayList<Any?>()
            val rest = ArrayList<Any?>(array.size)
            for (p in array) {
                if (p != null && predicate(p)) {
                    moving.add(p)
                } else {
                    rest.add(p)
                }
            }
            val targetEq = rest.indexOfFirst { isAutoMixEqualizer(it) }.let { if (it < 0) rest.size else it }
            val result = java.lang.reflect.Array.newInstance(type, moving.size + rest.size) as Array<Any?>
            var out = 0
            for (i in 0 until targetEq) result[out++] = rest[i]
            for (m in moving) result[out++] = m
            for (i in targetEq until rest.size) result[out++] = rest[i]
            return result
        }

        @JvmStatic
        fun appendProcessorToConfigObject(
            container: Any,
            audioProcessorClass: Class<*>,
            element: Any
        ): Boolean {
            var injected = false
            var c: Class<*>? = container.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (Modifier.isStatic(f.modifiers)) continue
                    val ft = f.type
                    if (!ft.isArray || ft.componentType != audioProcessorClass) continue
                    try {
                        f.isAccessible = true
                        val arr = f.get(container) as? Array<*> ?: continue
                        if (arr.any { it === element }) {
                            val reordered = ensureBeforeAutoMix(audioProcessorClass, arr) { it === element }
                            if (reordered != null) {
                                f.set(container, reordered)
                            }
                            injected = true
                            continue
                        }
                        f.set(container, withProcessor(audioProcessorClass, arr, element))
                        injected = true
                    } catch (_: Throwable) {}
                }
                c = c.superclass
            }
            return injected
        }
    }

    private data class SinkAudioSpec(val sampleRate: Int, val channelCount: Int, val encoding: Int)

    private class TrackedBadgeViews(
        val withText: View?,
        val noText: View?,
        val karaoke: View?
    ) {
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
    private val hooks = HookGroup()
    private val mainHandler: Handler? by lazy {
        try {
            Looper.getMainLooper()?.let { Handler(it) }
        } catch (_: Throwable) {
            null
        }
    }
    private val sinkSingState = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())
    private val sinkFormats = Collections.synchronizedMap(WeakHashMap<Any, SinkAudioSpec>())
    private val trackedBadges = Collections.synchronizedMap(WeakHashMap<View, TrackedBadgeViews>())
    private val rendererVocals = Collections.synchronizedMap(WeakHashMap<Any, Any>())
    private val vocalsToRenderer = Collections.synchronizedMap(WeakHashMap<Any, Any>())
    private val sinkToRenderer = Collections.synchronizedMap(WeakHashMap<Any, Any>())
    private val rendererToSink = Collections.synchronizedMap(WeakHashMap<Any, Any>())
    private val sinkVocalsProcessors = Collections.synchronizedMap(WeakHashMap<Any, Any>())
    private val sinkHasNativeVocals = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())
    private val sinkProxies = Collections.synchronizedMap(WeakHashMap<Any, SingProxyAudioProcessor>())
    private val allProxyHolders = Collections.synchronizedList(ArrayList<WeakReference<SingProxyAudioProcessor>>())
    private val suppressingSyntheticFlush = ThreadLocal<Boolean>()
    private var loggedSinkMount = false

    @Volatile private var installed = false
    @Volatile private var internalSeekInProgress = false
    @Volatile private var syncingHostState = false
    @Volatile private var suppressHostInitLevelUntilMs: Long = 0L
    private val lyricsSlider = SingLyricsSlider(sliderConfig, { installed && processor.isEnabled && !syncingHostState }) {
        // A real drag takes precedence over the initial 1.0 sent by the host.
        suppressHostInitLevelUntilMs = 0L
        onNativeSliderLevel(it)
    }
    @Volatile private var controllerRef: WeakReference<Any>? = null
    @Volatile private var nativeVocalsInActiveSink: Boolean = false
    @Volatile private var vocalsProcessorClass: Class<*>? = null
    @Volatile private var audioProcessorClass: Class<*>? = null
    @Volatile private var audioFormatClass: Class<*>? = null
    @Volatile private var proxyAudioProcessor: SingProxyAudioProcessor? = null
    @Volatile private var badgeStateSub: AutoCloseable? = null

    private fun createProxyHolder(ownerSink: Any? = null): SingProxyAudioProcessor? {
        val apCls = audioProcessorClass ?: return null
        val afCls = audioFormatClass ?: return null
        return try {
            SingProxyAudioProcessor(
                processor = processor,
                audioProcessorInterface = apCls,
                audioFormatClass = afCls,
                isNativeVocalsActive = {
                    if (ownerSink != null) sinkHasNativeVocals[ownerSink] == true
                    else nativeVocalsInActiveSink
                }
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
            createProxyHolder(sink)?.also { sinkProxies[sink] = it }
        }
    }

    @Synchronized
    fun install() {
        if (installed) return
        val cl = runtime.hostClassLoader
        vocalsProcessorClass = findClass(VOCALS_PROCESSOR, cl)
        audioProcessorClass = findClass(AUDIO_PROCESSOR, cl)
        audioFormatClass = findClass(AUDIO_FORMAT, cl)
        proxyAudioProcessor = createProxyHolder()

        try {
            installVocalStateHooks(cl)
            installTrackEligibilityHooks(cl)
            installResamplerGuard(cl)
            installRendererHooks(cl)
            installAudioSinkHooks(cl)
            installVocalsProcessorHooks(cl)
            installExoPlayerVocalGuards(cl)
            installFadeObserver(cl)
            installPlaybackControllerHooks(cl)
            installVocalControlLongPressHook(cl)
            installBadgeAvoidanceHooks(cl)
            badgeStateSub = SingBadgeState.addListener(Runnable {
                val active = SingBadgeState.isSingBadgeAvoidanceActive
                val transition = SingBadgeState.lastTransition
                val seq = SingBadgeState.transitionSeq
                mainHandler?.post { applyBadgeAvoidanceToTrackedViews(active, transition, seq, fromHostBind = false) }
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
            mainHandler?.removeCallbacksAndMessages(null)
            proxyAudioProcessor?.detach()
            proxyAudioProcessor = null
            synchronized(allProxyHolders) {
                for (ref in allProxyHolders) {
                    ref.get()?.detach()
                }
                allProxyHolders.clear()
            }
            mainHandler?.post {
                for ((view, state) in controls.entries.toList()) {
                    if (state.binding !== this) continue
                    updateControl(view, state, false)
                    view.setOnLongClickListener(null)
                    view.isLongClickable = state.originalLongClickable
                    state.binding = null
                }
            }
            controllerRef = null
            nativeVocalsInActiveSink = false
            sinkSingState.clear()
            sinkFormats.clear()
            rendererVocals.clear()
            vocalsToRenderer.clear()
            sinkToRenderer.clear()
            rendererToSink.clear()
            sinkVocalsProcessors.clear()
            sinkHasNativeVocals.clear()
            sinkProxies.clear()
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
            }
            SingClockSync.reset()
            hooks.close()
        }
    }

    fun notifyHostSeparationState(active: Boolean) {
        val controller = controllerRef?.get() ?: return
        if (active) {
            suppressHostInitLevelUntilMs = System.currentTimeMillis() + 800L
        }
        mainHandler?.post {
            if (!installed || active != processor.isEnabled) return@post
            syncingHostState = true
            try {
                val m = findMethod(controller.javaClass, "setVocalAttenuationMode", Int::class.javaPrimitiveType!!)
                m?.invoke(controller, if (active) 1 else 0)
                if (active) {
                    val levelMethod = findMethod(controller.javaClass, "setVocalAttenuationLevel", Float::class.javaPrimitiveType!!)
                    levelMethod?.invoke(controller, lyricsSlider.currentPosition())
                }
            } catch (_: Throwable) {
            } finally {
                syncingHostState = false
            }
        }
    }

    private fun createFreshVocalsProcessor(): Any? {
        val cls = vocalsProcessorClass ?: return null
        return try {
            clearStaticForceDisable(cls)
            val zeroArg = cls.declaredConstructors.firstOrNull { it.parameterTypes.isEmpty() }
            val instance = if (zeroArg != null) {
                zeroArg.isAccessible = true
                zeroArg.newInstance()
            } else {
                null
            }
            if (instance != null) {
                try { setField(instance, "FORCE_DISABLE", false) } catch (_: Throwable) {}
            }
            instance
        } catch (_: Throwable) {
            null
        }
    }

    private fun clearStaticForceDisable(procCls: Class<*>) {
        try {
            val f = findField(procCls, "FORCE_DISABLE") ?: return
            if (Modifier.isStatic(f.modifiers)) {
                f.setBoolean(null, false)
            }
        } catch (_: Throwable) {}
    }

    private fun installVocalStateHooks(cl: ClassLoader) {
        for (clsName in listOf(VOCAL_STATE_COMPANION, VOCAL_STATE_PROVIDER)) {
            val cls = findClass(clsName, cl) ?: continue
            findMethod(cls, "isDeviceSupported")?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun before(call: PluginCall) {
                        call.returnResult(true)
                    }
                }))
            }
            findMethod(cls, "isCodecInputSupported", String::class.java)?.let { m ->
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
            val cls = findClass(name, cl) ?: continue
            val m = findMethod(cls, "isVocalAttenuationAllowed") ?: continue
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    if (isSingReadyForUi()) {
                        call.returnResult(true)
                    }
                }
            }))
        }
    }

    private fun installResamplerGuard(cl: ClassLoader) {
        val resampleCls = findClass(PREM_RESAMPLE, cl) ?: return
        val formatCls = audioFormatClass ?: return
        val notSet = try {
            formatCls.getField("NOT_SET").get(null)
        } catch (_: Throwable) {
            null
        } ?: return
        val configure = findMethod(resampleCls, "configure", formatCls) ?: return
        hooks.add(runtime.hooks.hook(configure, false, object : PluginHook {
            override fun before(call: PluginCall) {
                call.returnResult(notSet)
            }
        }))
    }

    private fun resolveSinkForRenderer(renderer: Any): Any? {
        rendererToSink[renderer]?.let { return it }
        val sink = runCatching { getField(renderer, "audioSink") }.getOrNull()
            ?: findFieldByTypeName(renderer, DEFAULT_AUDIO_SINK)
            ?: return null
        rendererToSink[renderer] = sink
        sinkToRenderer[sink] = renderer
        return sink
    }

    private fun resolveOwnerForRenderer(renderer: Any): Any? {
        rendererVocals[renderer]?.let { return it }
        val sink = resolveSinkForRenderer(renderer) ?: return null
        sinkVocalsProcessors[sink]?.let { return it }
        sinkProxies[sink]?.let { return it.proxyInstance }
        return null
    }

    private fun isRendererActiveOwner(renderer: Any): Boolean {
        val active = processor.activeOwner() ?: return true
        if (rendererVocals[renderer] === active || vocalsToRenderer[active] === renderer) return true
        val sink = resolveSinkForRenderer(renderer) ?: return false
        return sinkVocalsProcessors[sink] === active || sinkProxies[sink]?.proxyInstance === active
    }

    private fun installRendererHooks(cl: ClassLoader) {
        val rendererCls = findClass(SV_AUDIO_RENDERER, cl) ?: return

        // Non-conflicting observation on SVAudioRendererV2.createAudioProcessors() so
        // AM++ AutoMixPlayback never reports a MODIFY conflict; actual chain placement &
        // ordering before AM++ AutoMix EQ runs on DefaultAudioSink and renderer ctors.
        findMethod(rendererCls, "createAudioProcessors")?.let { m ->
            hooks.add(runtime.hooks.observe(m, PluginHooks.PRIORITY_LOW, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    if (call.throwable != null) return
                    val renderer = call.receiver ?: return
                    val arr = call.result as? Array<*> ?: return
                    val existingVocals = arr.firstOrNull { it != null && it.javaClass.name.contains("VocalsAudioProcessor") }
                    if (existingVocals != null) {
                        rendererVocals[renderer] = existingVocals
                        vocalsToRenderer[existingVocals] = renderer
                    }
                }
            }))
        }

        // PRIORITY_LOW ensures this runs AFTER AutoMixPlayback's renderer ctor hook has
        // appended AM++ AutoMix EQ to toFloatPcmAvailableAudioProcessors.
        for (ctor in rendererCls.declaredConstructors) {
            ctor.isAccessible = true
            hooks.add(runtime.hooks.observe(ctor, PluginHooks.PRIORITY_LOW, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    if (call.throwable != null) return
                    val renderer = call.receiver ?: return
                    val sink = resolveSinkForRenderer(renderer) ?: return
                    ensureSinkHasSingProcessor(sink)
                }
            }))
        }

        findMethod(rendererCls, "onPositionReset", Long::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    if (!processor.isEnabled) return
                    val renderer = call.receiver
                    if (renderer == null) {
                        processor.reset()
                        return
                    }
                    val owner = resolveOwnerForRenderer(renderer)
                    if (owner != null) {
                        processor.resetForOwner(owner)
                    } else if (processor.activeOwner() == null) {
                        processor.reset()
                    }
                }
            }))
        }

        findMethod(rendererCls, "render", Long::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!)?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    val renderer = call.receiver ?: return
                    if (processor.needsBurst && isRendererActiveOwner(renderer)) {
                        processor.maybeBurstDecode(renderer)
                    }
                }
            }))
        }

        findMethod(rendererCls, "getPositionUs")?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun after(call: PluginCall) {
                    if (!processor.isEnabled) return
                    val raw = (call.result as? Number)?.toLong() ?: return
                    val adjusted = SingClockSync.adjustPositionUs(raw)
                    if (adjusted != raw) {
                        call.returnResult(adjusted)
                    }
                }
            }))
        }
    }

    private fun extractFormatSpecFromSink(sink: Any): SinkAudioSpec? {
        // Prefer pendingConfiguration (when DefaultAudioSink.configure() queued a track change)
        // before configuration so format reads stay aligned with incoming tracks.
        try {
            for (fieldName in listOf("pendingConfiguration", "configuration")) {
                val cfg = runCatching { getField(sink, fieldName) }.getOrNull() ?: continue
                if (!cfg.javaClass.name.contains("Configuration")) continue
                val parsed = extractFormatSpecFromConfiguration(cfg)
                if (parsed != null) {
                    return SinkAudioSpec(parsed[0], parsed[1], parsed[2]).also {
                        sinkFormats[sink] = it
                    }
                }
            }
            var c: Class<*>? = sink.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (Modifier.isStatic(f.modifiers)) continue
                    f.isAccessible = true
                    val cfg = f.get(sink) ?: continue
                    if (!cfg.javaClass.name.contains("Configuration")) continue
                    val parsed = extractFormatSpecFromConfiguration(cfg)
                    if (parsed != null) {
                        return SinkAudioSpec(parsed[0], parsed[1], parsed[2]).also {
                            sinkFormats[sink] = it
                        }
                    }
                }
                c = c.superclass
            }
        } catch (_: Throwable) {}
        return sinkFormats[sink]
    }

    private fun extractFormatSpecFromConfigureArgs(args: Array<Any?>?): SinkAudioSpec? {
        if (args == null || args.size < 3) return null
        val enc = (args[0] as? Number)?.toInt() ?: return null
        val ch = (args[1] as? Number)?.toInt() ?: return null
        val sr = (args[2] as? Number)?.toInt() ?: return null
        return if (sr in 8000..384000 && ch > 0 && PcmOutput.isSupportedEncoding(enc)) {
            SinkAudioSpec(sr, ch, enc)
        } else {
            null
        }
    }

    private fun formatMatchesSpec(fmt: Any?, spec: SinkAudioSpec): Boolean {
        if (fmt == null) return false
        return try {
            readIntField(fmt, "sampleRate", -1) == spec.sampleRate &&
                readIntField(fmt, "channelCount", -1) == spec.channelCount &&
                readIntField(fmt, "encoding", -1) == spec.encoding
        } catch (_: Throwable) {
            false
        }
    }

    private fun syncVocalsProcessorFormat(vocalsProc: Any, spec: SinkAudioSpec) {
        val afCls = audioFormatClass ?: return
        try {
            val activeFmt = runCatching { getField(vocalsProc, "inputAudioFormat") }.getOrNull()
            val pendingFmt = runCatching { getField(vocalsProc, "pendingInputAudioFormat") }.getOrNull()
            if (formatMatchesSpec(activeFmt, spec) || formatMatchesSpec(pendingFmt, spec)) return
            val ctor = afCls.getConstructor(
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!
            )
            val newFmt = ctor.newInstance(spec.sampleRate, spec.channelCount, spec.encoding)
            findMethod(vocalsProc.javaClass, "configure", afCls)?.invoke(vocalsProc, newFmt)
            suppressingSyntheticFlush.set(true)
            try {
                findMethod(vocalsProc.javaClass, "flush")?.invoke(vocalsProc)
            } finally {
                suppressingSyntheticFlush.remove()
            }
        } catch (t: Throwable) {
            runtime.log("Sing 同步 VocalsAudioProcessor 格式失败", t)
        }
    }

    private fun hasLiveConfiguration(sink: Any): Boolean {
        var c: Class<*>? = sink.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                try {
                    f.isAccessible = true
                    val obj = f.get(sink) ?: continue
                    if (obj.javaClass.name.contains("Configuration")) return true
                } catch (_: Throwable) {}
            }
            c = c.superclass
        }
        return false
    }

    private fun ensureSinkHasSingProcessor(sink: Any) {
        val apCls = audioProcessorClass ?: return
        try {
            val toInt = getField(sink, "toIntPcmAvailableAudioProcessors") as? Array<*>
            val toFloat = getField(sink, "toFloatPcmAvailableAudioProcessors") as? Array<*>
            val sinkExistingVocals = toInt?.firstOrNull { it != null && it.javaClass.name.contains("VocalsAudioProcessor") }
                ?: toFloat?.firstOrNull { it != null && it.javaClass.name.contains("VocalsAudioProcessor") }
                ?: sinkVocalsProcessors[sink]

            if (sinkExistingVocals != null) {
                sinkVocalsProcessors[sink] = sinkExistingVocals
                sinkToRenderer[sink]?.let { r ->
                    rendererVocals[r] = sinkExistingVocals
                    vocalsToRenderer[sinkExistingVocals] = r
                }
            }

            // If DefaultAudioSink was already configured before AM++ loaded our plugin and has no
            // existing VocalsAudioProcessor on this sink, use a per-sink SingProxyAudioProcessor.
            val alreadyConfigured = hasLiveConfiguration(sink)
            val proxyHolder = if (sinkExistingVocals == null && (alreadyConfigured || vocalsProcessorClass == null)) {
                proxyHolderForSink(sink) ?: proxyAudioProcessor
            } else null

            val targetProcessor: Any? = when {
                sinkExistingVocals != null -> sinkExistingVocals
                alreadyConfigured && proxyHolder != null -> proxyHolder.proxyInstance
                else -> createFreshVocalsProcessor()?.also { created ->
                    sinkVocalsProcessors[sink] = created
                    sinkToRenderer[sink]?.let { r ->
                        rendererVocals[r] = created
                        vocalsToRenderer[created] = r
                    }
                } ?: (proxyHolderForSink(sink) ?: proxyAudioProcessor)?.proxyInstance
            }
            if (targetProcessor == null) return

            val ownedProxy = sinkProxies[sink]?.proxyInstance ?: proxyAudioProcessor?.proxyInstance
            val isProxy = ownedProxy != null && targetProcessor === ownedProxy
            fun sameOrOwned(p: Any?): Boolean =
                p === targetProcessor || (!isProxy && p != null && p.javaClass.name.contains("VocalsAudioProcessor"))

            if (toInt != null) {
                val nextInt = if (!toInt.any(::sameOrOwned)) {
                    withProcessor(apCls, toInt, targetProcessor)
                } else {
                    ensureBeforeAutoMix(apCls, toInt, ::sameOrOwned)
                }
                if (nextInt != null) setField(sink, "toIntPcmAvailableAudioProcessors", nextInt)
            }
            if (toFloat != null) {
                val nextFloat = if (!toFloat.any(::sameOrOwned)) {
                    withProcessor(apCls, toFloat, targetProcessor)
                } else {
                    ensureBeforeAutoMix(apCls, toFloat, ::sameOrOwned)
                }
                if (nextFloat != null) setField(sink, "toFloatPcmAvailableAudioProcessors", nextFloat)
            }

            // CRITICAL: ExoPlayer's setupAudioProcessors() reads configuration.availableAudioProcessors
            // (which is already cached after configure()). Patch configuration & pendingConfiguration too!
            var c: Class<*>? = sink.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (Modifier.isStatic(f.modifiers)) continue
                    f.isAccessible = true
                    val obj = f.get(sink) ?: continue
                    if (obj.javaClass.name.contains("Configuration")) {
                        appendProcessorToConfigObject(obj, apCls, targetProcessor)
                    }
                }
                c = c.superclass
            }

            if (alreadyConfigured && processor.isEnabled) {
                extractFormatSpecFromSink(sink)?.let { spec ->
                    if (isProxy) {
                        (sinkProxies[sink] ?: proxyAudioProcessor)?.configureRaw(spec.sampleRate, spec.channelCount, spec.encoding)
                    } else if (targetProcessor.javaClass.name.contains("VocalsAudioProcessor")) {
                        syncVocalsProcessorFormat(targetProcessor, spec)
                    }
                }
            }
        } catch (t: Throwable) {
            runtime.log("Sing 挂载 DefaultAudioSink 处理器失败", t)
        }
    }

    private fun installAudioSinkHooks(cl: ClassLoader) {
        val sinkCls = findClass(DEFAULT_AUDIO_SINK, cl) ?: return
        val apCls = audioProcessorClass ?: return
        val formatCls = findClass(EXO_FORMAT, cl)

        for (ctor in sinkCls.declaredConstructors) {
            ctor.isAccessible = true
            hooks.add(runtime.hooks.observe(ctor, PluginHooks.PRIORITY_HIGH, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    val sink = call.receiver ?: return
                    ensureSinkHasSingProcessor(sink)
                }
            }))
        }

        // Observe DefaultAudioSink.configure(...): matches BOTH Apple Music's
        // configure(int encoding, int channels, int sampleRate, ...) and any configure(Format, ...) overload.
        val configureMethods = findConfigureMethods(sinkCls, formatCls)
        for (m in configureMethods) {
            m.isAccessible = true
            hooks.add(runtime.hooks.observe(m, PluginHooks.PRIORITY_HIGH, object : PluginObserver {
                override fun before(call: PluginObservation) {
                    val sink = call.receiver ?: return
                    ensureSinkHasSingProcessor(sink)
                }

                override fun after(call: PluginObservation) {
                    if (call.throwable != null) return
                    val sink = call.receiver ?: return
                    val spec = extractFormatSpecFromSink(sink)
                        ?: extractFormatSpecFromConfigureArgs(call.arguments)
                    if (spec != null) {
                        (sinkProxies[sink] ?: proxyAudioProcessor)?.configureRaw(
                            spec.sampleRate, spec.channelCount, spec.encoding
                        )
                    }
                }
            }))
        }

        findMethod(sinkCls, "setupAudioProcessors")?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun before(call: PluginObservation) {
                    val sink = call.receiver ?: return
                    // Reset stale cross-call flag before ExoPlayer queries each processor's isActive().
                    nativeVocalsInActiveSink = false
                    sinkHasNativeVocals[sink] = false
                    if (processor.isEnabled) {
                        ensureSinkHasSingProcessor(sink)
                    }
                }

                override fun after(call: PluginObservation) {
                    val sink = call.receiver ?: return
                    val active = processor.isEnabled
                    sinkSingState[sink] = active
                    try {
                        val current = getField(sink, "activeAudioProcessors") as? Array<*> ?: return
                        val sinkProxyHolder = sinkProxies[sink] ?: proxyAudioProcessor
                        val proxyInst = sinkProxyHolder?.proxyInstance
                        val hasNativeVocals = current.any { it != null && it.javaClass.name.contains("VocalsAudioProcessor") }
                        val hasProxy = proxyInst != null && current.any { it === proxyInst }
                        nativeVocalsInActiveSink = active && hasNativeVocals
                        sinkHasNativeVocals[sink] = active && hasNativeVocals

                        if (!active && (hasNativeVocals || hasProxy)) {
                            val kept = current.filter { p ->
                                p != null && p !== proxyInst && !p.javaClass.name.contains("VocalsAudioProcessor")
                            }
                            current.filter { p ->
                                p != null && (p === proxyInst || p.javaClass.name.contains("VocalsAudioProcessor"))
                            }.forEach { p ->
                                findMethod(p!!.javaClass, "flush")?.invoke(p)
                            }
                            @Suppress("UNCHECKED_CAST")
                            val newActive = java.lang.reflect.Array.newInstance(apCls, kept.size) as Array<Any?>
                            kept.forEachIndexed { i, p -> newActive[i] = p }
                            setField(sink, "activeAudioProcessors", newActive)
                            setField(sink, "outputBuffers", arrayOfNulls<ByteBuffer>(kept.size))
                            suppressingSyntheticFlush.set(true)
                            try {
                                findMethod(sink.javaClass, "flushAudioProcessors")?.invoke(sink)
                            } finally {
                                suppressingSyntheticFlush.remove()
                            }
                            nativeVocalsInActiveSink = false
                            sinkHasNativeVocals[sink] = false
                        } else if (active && hasNativeVocals && hasProxy) {
                            // If both native VocalsAudioProcessor and proxy became active simultaneously, drop proxy to guarantee zero double processing.
                            val kept = current.filter { p -> p != null && p !== proxyInst }
                            findMethod(proxyInst.javaClass, "flush")?.invoke(proxyInst)
                            @Suppress("UNCHECKED_CAST")
                            val newActive = java.lang.reflect.Array.newInstance(apCls, kept.size) as Array<Any?>
                            kept.forEachIndexed { i, p -> newActive[i] = p }
                            setField(sink, "activeAudioProcessors", newActive)
                            setField(sink, "outputBuffers", arrayOfNulls<ByteBuffer>(kept.size))
                            suppressingSyntheticFlush.set(true)
                            try {
                                findMethod(sink.javaClass, "flushAudioProcessors")?.invoke(sink)
                            } finally {
                                suppressingSyntheticFlush.remove()
                            }
                        } else if (active && !hasNativeVocals && !hasProxy) {
                            // Direct fallback: if setupAudioProcessors still didn't pick up our proxy,
                            // configure it with live post-resampler output format and insert before AM++ AutoMix EQ!
                            val holder = sinkProxies[sink] ?: proxyHolderForSink(sink) ?: proxyAudioProcessor
                            if (holder != null) {
                                extractFormatSpecFromSink(sink)?.let { spec ->
                                    holder.configureRaw(spec.sampleRate, spec.channelCount, spec.encoding)
                                }
                                if (holder.isActiveNow()) {
                                    val newActive = withProcessor(apCls, current, holder.proxyInstance)
                                    setField(sink, "activeAudioProcessors", newActive)
                                    setField(sink, "outputBuffers", arrayOfNulls<ByteBuffer>(newActive.size))
                                    findMethod(sink.javaClass, "flushAudioProcessors")?.invoke(sink)
                                    if (!loggedSinkMount) {
                                        loggedSinkMount = true
                                        runtime.log("Sing 已通过 DirectAudioSink 挂载实时分离代理处理器", null)
                                    }
                                }
                            }
                        } else if (active && (hasNativeVocals || hasProxy)) {
                            val reordered = ensureBeforeAutoMix(apCls, current) { p ->
                                p === proxyInst || p.javaClass.name.contains("VocalsAudioProcessor")
                            }
                            if (reordered != null) {
                                suppressingSyntheticFlush.set(true)
                                try {
                                    setField(sink, "activeAudioProcessors", reordered)
                                    setField(sink, "outputBuffers", arrayOfNulls<ByteBuffer>(reordered.size))
                                    findMethod(sink.javaClass, "flushAudioProcessors")?.invoke(sink)
                                } finally {
                                    suppressingSyntheticFlush.remove()
                                }
                            }
                            if (!loggedSinkMount) {
                                loggedSinkMount = true
                                val via = if (hasNativeVocals) "VocalsAudioProcessor" else "DirectAudioSink"
                                runtime.log("Sing 音频处理链已激活 ($via)", null)
                            }
                        }
                    } catch (t: Throwable) {
                        runtime.log("Sing 同步 DefaultAudioSink.activeAudioProcessors 失败", t)
                    }
                }
            }))
        }

        val writeBufferMethod = sinkCls.declaredMethods.firstOrNull { m ->
            m.name == "writeBuffer" &&
                m.parameterTypes.size >= 2 &&
                m.parameterTypes[0] == ByteBuffer::class.java &&
                m.parameterTypes[1] == Long::class.javaPrimitiveType
        }?.apply { isAccessible = true }

        val handleBufferMethods = sinkCls.declaredMethods.filter { m ->
            m.name == "handleBuffer" &&
                m.parameterTypes.size >= 2 &&
                m.parameterTypes[0] == ByteBuffer::class.java &&
                m.parameterTypes[1] == Long::class.javaPrimitiveType
        }
        for (m in handleBufferMethods) {
            m.isAccessible = true
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val sink = call.receiver ?: return
                    val active = processor.isEnabled
                    if (sinkSingState[sink] == active) return
                    try {
                        if (active) {
                            ensureSinkHasSingProcessor(sink)
                        }
                        val inputBuf = getField(sink, "inputBuffer")
                        if (inputBuf == null) {
                            var outputBuf = getField(sink, "outputBuffer") as? ByteBuffer
                            if (outputBuf != null && writeBufferMethod != null) {
                                val ts = (call.arguments[1] as? Number)?.toLong() ?: 0L
                                if (writeBufferMethod.parameterTypes.size == 2) {
                                    writeBufferMethod.invoke(sink, outputBuf, ts)
                                } else {
                                    val wbArgs = arrayOfNulls<Any?>(writeBufferMethod.parameterTypes.size)
                                    wbArgs[0] = outputBuf
                                    wbArgs[1] = ts
                                    for (i in 2 until wbArgs.size) {
                                        wbArgs[i] = if (i < call.arguments.size) call.arguments[i] else 0
                                    }
                                    writeBufferMethod.invoke(sink, *wbArgs)
                                }
                                outputBuf = getField(sink, "outputBuffer") as? ByteBuffer
                            }
                            if (outputBuf != null) {
                                call.returnResult(false)
                                return
                            }
                            findMethod(sink.javaClass, "setupAudioProcessors")?.invoke(sink)
                        }
                    } catch (t: Throwable) {
                        runtime.log("Sing 动态重建音频处理链失败", t)
                    }
                }
            }))
        }
    }

    private fun installVocalsProcessorHooks(cl: ClassLoader) {
        val procCls = vocalsProcessorClass ?: return
        clearStaticForceDisable(procCls)
        val formatCls = audioFormatClass

        if (formatCls != null) {
            findMethod(procCls, "onConfigure", formatCls)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun after(call: PluginCall) {
                        if (call.throwable == null && call.arguments.isNotEmpty() && call.arguments[0] != null) {
                            call.returnResult(call.arguments[0])
                        }
                    }
                }))
            }
        }

        for (ctor in procCls.declaredConstructors) {
            ctor.isAccessible = true
            hooks.add(runtime.hooks.observe(ctor, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    val target = call.receiver ?: return
                    try {
                        setField(target, "FORCE_DISABLE", false)
                    } catch (_: Throwable) {}
                }
            }))
        }

        findMethod(procCls, "queueInput", ByteBuffer::class.java)?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val target = call.receiver ?: return
                    val buf = call.arguments.firstOrNull() as? ByteBuffer ?: return
                    processor.processQueueInput(target, buf)
                    call.returnResult(null)
                }
            }))
        }

        findMethod(procCls, "onFlush")?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    if (suppressingSyntheticFlush.get() == true) return
                    if (processor.isEnabled) {
                        processor.resetForOwner(call.receiver)
                    }
                }
            }))
        }

        findMethod(procCls, "onQueueEndOfStream")?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    if (processor.isEnabled && processor.isCurrentOwner(call.receiver)) {
                        processor.onEndOfStream()
                    }
                }
            }))
        }

        findMethod(procCls, "getOutput")?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val target = call.receiver ?: return
                    if (!processor.isEnabled) return
                    if (!target.javaClass.name.contains("VocalsAudioProcessor")) return
                    if (!processor.isCurrentOwner(target)) return
                    val currentOut = try {
                        getField(target, "outputBuffer") as? ByteBuffer
                    } catch (_: Throwable) {
                        null
                    }
                    if (currentOut == null || !currentOut.hasRemaining()) {
                        processor.drainPendingOutput(target)
                    }
                }
            }))
        }

        findMethod(procCls, "isEnded")?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun after(call: PluginCall) {
                    val target = call.receiver ?: return
                    if (!target.javaClass.name.contains("VocalsAudioProcessor")) return
                    if (processor.isEnabled && processor.isCurrentOwner(target) && call.result == true) {
                        call.returnResult(processor.isEnded())
                    }
                }
            }))
        }

        // Do not treat processor initialization as a slider gesture.
        findMethod(procCls, "setMode", Int::class.javaPrimitiveType!!)?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    if (syncingHostState) return
                    val mode = (call.arguments.firstOrNull() as? Number)?.toInt() ?: return
                    // Lower layers replay modes when the next deck is prepared. Only the
                    // controller/UI may start separation, never a replay from the sink.
                    if (mode == 1 && (!processor.isEnabled || fade?.active() == true)) {
                        call.returnResult(null)
                    }
                }
            }))
        }
    }

    private fun installExoPlayerVocalGuards(cl: ClassLoader) {
        val exoCls = findClass(EXO_MEDIA_PLAYER, cl)
        val vocalsCls = vocalsProcessorClass
        if (exoCls != null) {
            findMethod(exoCls, "setVocalAttenuationMode", Int::class.javaPrimitiveType!!)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun before(call: PluginCall) {
                        val player = call.receiver ?: return
                        val mode = (call.arguments.firstOrNull() as? Number)?.toInt() ?: 0
                        if (mode == 1 && (!processor.isEnabled || fade?.active() == true)) {
                            call.returnResult(null)
                            return
                        }
                        val hasProcessor = vocalsCls != null &&
                            ensureVocalsProcessorOnHost(player, vocalsCls) { createFreshVocalsProcessor() }
                        if (!hasProcessor) {
                            call.returnResult(null)
                        }
                    }

                    override fun after(call: PluginCall) {
                        val err = call.throwable
                        if (err is NullPointerException) {
                            runtime.log("Sing 拦截 ExoMediaPlayer.setVocalAttenuationMode 空指针", err)
                            call.returnResult(null)
                        }
                    }
                }))
            }

            findMethod(exoCls, "setVocalAttenuationLevel", Float::class.javaPrimitiveType!!)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun before(call: PluginCall) {
                        val player = call.receiver ?: return
                        val hasProcessor = vocalsCls != null &&
                            ensureVocalsProcessorOnHost(player, vocalsCls) { createFreshVocalsProcessor() }
                        if (!hasProcessor) {
                            call.returnResult(null)
                        }
                    }

                    override fun after(call: PluginCall) {
                        val err = call.throwable
                        if (err is NullPointerException) {
                            runtime.log("Sing 拦截 ExoMediaPlayer.setVocalAttenuationLevel 空指针", err)
                            call.returnResult(null)
                        }
                    }
                }))
            }
        }

        val fwdCls = findClass(FORWARDING_MEDIA_PLAYER, cl)
        if (fwdCls != null) {
            findMethod(fwdCls, "setVocalAttenuationMode", Int::class.javaPrimitiveType!!)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun after(call: PluginCall) {
                        if (call.throwable is NullPointerException) {
                            call.returnResult(null)
                        }
                    }
                }))
            }
            findMethod(fwdCls, "setVocalAttenuationLevel", Float::class.javaPrimitiveType!!)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun after(call: PluginCall) {
                        if (call.throwable is NullPointerException) {
                            call.returnResult(null)
                        }
                    }
                }))
            }
        }
    }

    private fun installFadeObserver(cl: ClassLoader) {
        try {
            val type = cl.loadClass(FADE_CONTROL)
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
        } catch (e: ReflectiveOperationException) {
            runtime.log("当前宿主缺少过渡状态接口，无法自动暂停人声分离", e)
        }
        val player = findClass(EXO_MEDIA_PLAYER, cl) ?: return
        for (name in listOf("stop", "release", "onPlayerError")) {
            for (m in player.declaredMethods.filter { it.name == name }) {
                hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        if (fade?.active() != true) return
                        val control = call.receiver?.let { getField(it, "fadeControl") }
                        if (control == null || fade?.owns(control) == true) fade?.cancel()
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

    private fun bindControl(view: View) {
        if (!installed) return
        val state = controls.getOrPut(view) { ControlState() }
        if (state.binding == null) state.originalLongClickable = view.isLongClickable
        state.binding = this
        view.isLongClickable = true
        view.setOnLongClickListener {
            if (installed && fade?.active() != true) {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onLongPressVocalControl(it)
            }
            true
        }
        updateControl(view, state, fade?.active() == true)
    }

    private fun installPlaybackControllerHooks(cl: ClassLoader) {
        val ctrlCls = findClass(LOCAL_CONTROLLER, cl) ?: return
        for (ctor in ctrlCls.declaredConstructors) {
            ctor.isAccessible = true
            hooks.add(runtime.hooks.observe(ctor, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    call.receiver?.let { controllerRef = WeakReference(it) }
                }
            }))
        }

        findMethod(ctrlCls, "setVocalAttenuationLevel", Float::class.javaPrimitiveType!!)?.let { m ->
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

        findMethod(ctrlCls, "setVocalAttenuationMode", Int::class.javaPrimitiveType!!)?.let { m ->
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
                    val wasActive = processor.isEnabled
                    val posBefore = if (wasActive && !wantEnable) readControllerPosition(controller) else -1L
                    val cushionMs = if (wasActive && !wantEnable) processor.bufferedCushionMs else 0L

                    if (wantEnable) {
                        suppressHostInitLevelUntilMs = System.currentTimeMillis() + 800L
                    }
                    val accepted = onUserToggleSeparation(wantEnable)
                    if (wantEnable && !accepted) {
                        call.returnResult(null)
                        return
                    }

                    if (wasActive && !wantEnable && posBefore >= 0L && cushionMs > 240L) {
                        val delayMs = cushionMs - 240L
                        val generation = fade?.generation()
                        mainHandler?.postDelayed({
                            if (!installed || processor.isEnabled || fade?.active() == true ||
                                generation != fade?.generation()) return@postDelayed
                            try {
                                val ctrl = controllerRef?.get() ?: controller
                                val nowPos = readControllerPosition(ctrl).takeIf { it >= 0L } ?: posBefore
                                val targetMs = if (nowPos >= posBefore + delayMs / 2) {
                                    (nowPos - delayMs).coerceAtLeast(0L)
                                } else {
                                    (posBefore - 300L).coerceAtLeast(0L)
                                }
                                internalSeekInProgress = true
                                findMethod(ctrl.javaClass, "seekToPosition", Long::class.javaPrimitiveType!!)
                                    ?.invoke(ctrl, targetMs)
                            } catch (_: Throwable) {
                            } finally {
                                internalSeekInProgress = false
                            }
                        }, 120L)
                    }
                }
            }))
        }

        findMethod(ctrlCls, "seekToPosition", Long::class.javaPrimitiveType!!)?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    if (!internalSeekInProgress) {
                        if (processor.isEnabled) processor.reset()
                        fade?.cancel()
                        SingBadgeState.onPlaybackSeekOrSkip()
                    }
                }
            }))
        }
        for (name in listOf("skipToNextItem", "skipToPreviousItem")) {
            findMethod(ctrlCls, name)?.let { m ->
                hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        if (processor.isEnabled) processor.reset()
                        fade?.cancel()
                        SingBadgeState.onPlaybackSeekOrSkip()
                    }
                }))
            }
        }
        findMethod(ctrlCls, "skipToQueueItemWithId", Long::class.javaPrimitiveType!!)?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    if (processor.isEnabled) processor.reset()
                    fade?.cancel()
                    SingBadgeState.onPlaybackSeekOrSkip()
                }
            }))
        }
    }

    private fun installVocalControlLongPressHook(cl: ClassLoader) {
        val controlCls = findClass(VOCAL_CONTROL_VIEW, cl)
            ?: findClass(VOCAL_CONTROL_VIEW_FALLBACK, cl)
            ?: return
        try {
            val gesture = runCatching { hostResolver.resolveLyricsControls()?.touch }.getOrNull()
            if (!lyricsSlider.install(controlCls, runtime.hooks, hooks, gesture)) {
                runtime.log("Sing 未识别歌词滑块手势，保留播放器音量回调", null)
            }
        } catch (t: Throwable) {
            runtime.log("Sing 歌词滑块手势不可用，保留播放器音量回调", t)
        }

        for (ctor in controlCls.declaredConstructors) {
            ctor.isAccessible = true
            hooks.add(runtime.hooks.observe(ctor, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    val view = call.receiver as? View ?: return
                    view.post { bindControl(view) }
                }
            }))
        }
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
                existing
            } else {
                TrackedBadgeViews(withText, noText, karaoke)
            }
            if (withText != null) trackedBadges[withText] = entry
            if (noText != null) trackedBadges[noText] = entry
            if (refreshSavedVisibility) {
                val wtVis = withText?.visibility
                val ntVis = noText?.visibility
                if (!entry.suppressed || wtVis != View.INVISIBLE) {
                    entry.savedWithTextVis = wtVis
                }
                if (!entry.suppressed || ntVis != View.INVISIBLE) {
                    entry.savedNoTextVis = ntVis
                }
                if (!SingBadgeState.isSingBadgeAvoidanceActive) {
                    entry.suppressed = false
                }
            }
            entry
        }
    }

    /**
     * Structural quality-badge avoidance so Apple Music's "唱歌模式已开启 / Sing" pill shows cleanly
     * in the badge slot even when AM++'s MENU / EXTENDED_BADGE module is OFF.
     * Uses non-exclusive observe() so it coexists cleanly with [PlayerBadgeBinder] when MENU is ON.
     */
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
                        // When AM++'s PlayerBadgeBinder is installed (MENU / EXTENDED_BADGE ON),
                        // PlayerBadgeBinder solely owns these executeBindings views via SING_AVOIDANCE.
                        if (SingBadgeState.hasActiveBadgeBinder) return
                        val binding = call.receiver ?: return
                        try {
                            val rootView = badgeTarget.rootViewField?.get(binding) as? View
                            val ctx = rootView?.context
                            val pkg = runtime.hostPackageName
                            val withTextId = if (ctx != null) ctx.resources.getIdentifier("audio_badge_with_text", "id", pkg) else 0
                            val noTextId = if (ctx != null) ctx.resources.getIdentifier("audio_badge_no_text", "id", pkg) else 0
                            val withText = (if (withTextId != 0) rootView?.findViewById<View>(withTextId) else null)
                                ?: badgeTarget.fallbackWithTextBadge?.get(binding) as? View
                            val noText = (if (noTextId != 0) rootView?.findViewById<View>(noTextId) else null)
                                ?: badgeTarget.fallbackNoTextBadge?.get(binding) as? View
                            val karaoke = badgeTarget.karaokeBadgeField?.get(binding) as? View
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
        val lyricsFragCls = findClass(LYRICS_FRAGMENT, cl)
        if (lyricsFragCls != null) {
            findMethod(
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
            val vacDCls = findClass(VOCAL_CONTROL_STATE_ENUM, cl)
            if (vacDCls != null) {
                val updater = lyricsFragCls.declaredMethods.firstOrNull { m ->
                    m.returnType == Void.TYPE &&
                        m.parameterTypes.size == 1 &&
                        m.parameterTypes[0] == vacDCls
                }
                if (updater != null) {
                    updater.isAccessible = true
                    hooks.add(runtime.hooks.observe(updater, object : PluginObserver {
                        override fun after(call: PluginObservation) {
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
        val x2Cls = findClass(HOST_BADGE_ANIM_HELPER, cl)
        if (x2Cls != null) {
            findMethod(x2Cls, "I", View::class.java, Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)?.let { m ->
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
                if (seen.put(e, true) == null) list.add(e)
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

    private fun readControllerPosition(controller: Any): Long {
        return try {
            (findMethod(controller.javaClass, "getCurrentPosition")?.invoke(controller) as? Number)?.toLong() ?: -1L
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun findFieldByTypeName(target: Any, typeName: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                if (f.type.name == typeName) {
                    f.isAccessible = true
                    return f.get(target)
                }
            }
            c = c.superclass
        }
        return null
    }

    private fun readIntField(target: Any, name: String, defaultValue: Int): Int {
        return try {
            findField(target.javaClass, name)?.getInt(target) ?: defaultValue
        } catch (_: Throwable) {
            defaultValue
        }
    }

    private fun findClass(name: String, cl: ClassLoader): Class<*>? = try {
        Class.forName(name, false, cl)
    } catch (_: Throwable) {
        null
    }

    private fun findMethod(cls: Class<*>, name: String, vararg params: Class<*>): Method? {
        var c: Class<*>? = cls
        while (c != null) {
            try {
                return c.getDeclaredMethod(name, *params).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                c = c.superclass
            }
        }
        return null
    }

    private fun findField(cls: Class<*>, name: String): Field? {
        var c: Class<*>? = cls
        while (c != null) {
            try {
                return c.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        return null
    }

    private fun getField(target: Any, name: String): Any? =
        findField(target.javaClass, name)?.get(target)

    private fun setField(target: Any, name: String, value: Any?) {
        findField(target.javaClass, name)?.set(target, value)
    }
}
