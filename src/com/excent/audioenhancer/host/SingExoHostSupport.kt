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
package com.excent.audioenhancer.host

import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.util.Collections
import java.util.WeakHashMap

/** Reflection boundary for Sing. Processing and hook lifetimes remain with the adapter. */
internal object SingExoHostSupport {
    const val VOCAL_STATE_PROVIDER = "com.apple.android.music.playback.player.VocalAttenuationStateProvider"
    const val VOCAL_STATE_COMPANION = "$VOCAL_STATE_PROVIDER\$Companion"
    const val EXO_MEDIA_PLAYER = "com.apple.android.music.playback.player.ExoMediaPlayer"
    const val FORWARDING_MEDIA_PLAYER = "com.apple.android.music.playback.player.ForwardingMediaPlayer"
    const val DEFAULT_AUDIO_SINK = "com.google.android.exoplayer2.audio.DefaultAudioSink"
    const val EXO_FORMAT = "com.google.android.exoplayer2.Format"
    const val AUDIO_PROCESSOR = "com.google.android.exoplayer2.audio.AudioProcessor"
    const val AUDIO_FORMAT = "com.google.android.exoplayer2.audio.AudioProcessor\$AudioFormat"
    const val VOCALS_PROCESSOR = "com.apple.android.music.playback.processors.VocalsAudioProcessor"
    const val LOCAL_CONTROLLER = "com.apple.android.music.playback.controller.LocalMediaPlayerController"
    const val FADE_CONTROL = "com.apple.android.music.playback.player.PlayerAudioFadeControl"
    const val VOCAL_CONTROL_VIEW = "com.apple.android.music.common.views.VocalAttenuationControl"
    const val VOCAL_CONTROL_VIEW_FALLBACK = "com.apple.android.music.lyrics.views.VocalAttenuationControl"
    const val VOCAL_CONTROL_STATE_ENUM = "com.apple.android.music.common.views.VocalAttenuationControl\$d"
    const val LYRICS_FRAGMENT = "com.apple.android.music.player.fragment.PlayerLyricsViewFragment"
    const val HOST_BADGE_ANIM_HELPER = "q8.X2"

    /** Public view IDs used by the lyrics slider; never replace a mask, drawable, or listener. */
    fun bindVocalGlyph(control: android.view.View, pkg: String,
                       bind: (android.view.View, android.view.View?, android.widget.ImageView?) -> Unit) {
        val res = control.resources
        val onId = res.getIdentifier("vocal_on", "id", pkg)
        val on = if (onId != 0) control.findViewById<android.view.View>(onId) else null
        if (on == null || on === control) { bind(control, null, null); return }
        val offId = res.getIdentifier("vocal_off", "id", pkg)
        val off = if (offId != 0) control.findViewById<android.view.View>(offId) else null
        bind(control, on, off as? android.widget.ImageView)
    }

    @JvmStatic
    fun hasHostVocalsProcessor(
        host: Any,
        vocalsClass: Class<*>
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
                            if (f.get(target) != null) hasNonNull = true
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
    fun extractFormatSpecFromConfiguration(
        cfg: Any, bytesPerSample: (Int) -> Int, supported: (Int) -> Boolean
    ): IntArray? {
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
        val outBps = bytesPerSample(outEnc)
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
            if (inSr > 0 && inputCh > 0 && supported(inEnc)) {
                return intArrayOf(inSr, inputCh, inEnc)
            }
        }
        return null
    }

    // Direct float PCM bypasses processBuffers entirely in the host. Give this
    // sink a private, processing-enabled configuration with the same layout.
    // Never run the stale integer processors from the previous song on floats.
    fun floatConfiguration(cfg: Any, type: Class<*>, spec: IntArray, floatEncoding: Int): Any? {
        if (getField(cfg, "isInputPcm") != true || spec[1] != 2 ||
            spec[2] != floatEncoding || getField(cfg, "inputPcmFrameSize") != 8 ||
            getField(cfg, "outputPcmFrameSize") != 8 || getField(cfg, "inputSampleRate") != spec[0] ||
            getField(cfg, "outputChannelConfig") != 12 || getField(cfg, "canApplyPlaybackParameters") != false
        ) return null
        val size = getField(cfg, "bufferSize") as? Int ?: return null
        if (size <= 0) return null
        val empty = java.lang.reflect.Array.newInstance(type, 0)
        val i = Integer.TYPE
        val b = java.lang.Boolean.TYPE
        return cfg.javaClass.getDeclaredConstructor(b, i, i, i, i, i, i, i, b, b, empty.javaClass)
            .apply { isAccessible = true }
            .newInstance(true, 8, spec[0], 8, spec[0], 12, spec[2], size, true, false, empty)
    }

    @Suppress("UNCHECKED_CAST")
    fun processorArray(type: Class<*>, count: Int): Array<Any?> =
        java.lang.reflect.Array.newInstance(type, count) as Array<Any?>

    class BurstFields(rendererClass: Class<*>, sinkClass: Class<*>) {
        val handlerField = requireNotNull(findField(rendererClass, "handler"))
        val sinkField = requireNotNull(findField(rendererClass, "audioSink"))
        val ended = requireNotNull(findField(rendererClass, "inputStreamReceivedEOS"))
        val changing = requireNotNull(findField(rendererClass, "reconfigurationInProgress"))
        val playing = requireNotNull(findField(sinkClass, "playing"))
        val draining = requireNotNull(findField(sinkClass, "drainingAudioProcessorIndex"))
        val pendingConfig = requireNotNull(findField(sinkClass, "pendingConfiguration"))
        val output = requireNotNull(findMethod(rendererClass, "consumeDecoderOutputBuffers"))
        val input = requireNotNull(findMethod(rendererClass, "consumeFromInputStream"))
    }

    class SinkFields(val type: Class<*>) {
        val audioTrack = findField(type, "audioTrack")
        val playing = findField(type, "playing")
        val configuration = findField(type, "configuration")
        val active = findField(type, "activeAudioProcessors")
        val resets get() = listOfNotNull(findMethod(type, "flush"), findMethod(type, "reset"))
        val setup get() = findMethod(type, "setupAudioProcessors")
        val buffers get() = type.declaredMethods.filter {
            it.name == "handleBuffer" && it.parameterTypes.firstOrNull() == ByteBuffer::class.java
        }
    }

    fun sinkFields(cl: ClassLoader) = findClass(DEFAULT_AUDIO_SINK, cl)?.let(::SinkFields)

    fun vocalControl(cl: ClassLoader) =
        findClass(VOCAL_CONTROL_VIEW, cl) ?: findClass(VOCAL_CONTROL_VIEW_FALLBACK, cl)

    fun constructors(type: Class<*>) = type.declaredConstructors.asSequence().onEach { it.isAccessible = true }

    fun methods(type: Class<*>, name: String) = type.declaredMethods.filter { it.name == name }

    fun badgeUpdater(lyricsFragCls: Class<*>, vacDCls: Class<*>): Method? {
        val candidates = lyricsFragCls.declaredMethods.filter { m ->
            m.returnType == Void.TYPE &&
                m.parameterTypes.size == 1 &&
                m.parameterTypes[0] == vacDCls
        }
        val updater = candidates.firstOrNull { it.name == "C2" } ?: candidates.singleOrNull()
        return updater?.apply { isAccessible = true }
    }

    fun findClass(name: String, cl: ClassLoader): Class<*>? = try {
        Class.forName(name, false, cl)
    } catch (_: Throwable) {
        null
    }

    fun findMethod(cls: Class<*>, name: String, vararg params: Class<*>): Method? {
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

    fun findField(cls: Class<*>, name: String): Field? {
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

    fun getField(target: Any, name: String): Any? =
        findField(target.javaClass, name)?.get(target)

    fun readFadeControl(player: Any): Any? = runCatching { getField(player, "fadeControl") }.getOrNull()

    fun collectPlayerAudioSinks(player: Any): List<Any> {
        val sinks = ArrayList<Any>(2)
        fun collectFromRenderer(renderer: Any) {
            val sink = runCatching { getField(renderer, "audioSink") }.getOrNull()
            if (sink != null && sinks.none { it === sink }) sinks.add(sink)
        }
        var c: Class<*>? = player.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                val ft = f.type
                if (ft.isArray && ft.componentType?.isPrimitive != true) {
                    val arr = runCatching { f.isAccessible = true; f.get(player) as? Array<*> }.getOrNull() ?: continue
                    for (elem in arr) {
                        if (elem != null && elem.javaClass.name.contains("SVAudioRenderer")) collectFromRenderer(elem)
                    }
                } else if (ft.name.contains("SVAudioRenderer")) {
                    val elem = runCatching { f.isAccessible = true; f.get(player) }.getOrNull()
                    if (elem != null) collectFromRenderer(elem)
                }
            }
            c = c.superclass
        }
        return sinks
    }

    fun findPlayerOnController(controller: Any, exoClass: Class<*>): Any? {
        var c: Class<*>? = controller.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                val value = runCatching { f.isAccessible = true; f.get(controller) }.getOrNull() ?: continue
                if (exoClass.isInstance(value)) return value
            }
            c = c.superclass
        }
        return null
    }

    /**
     * Associates active Sing playback sinks &amp; players with their exact {@code fadeControl}
     * instance so priority suppression never blocks unrelated host players. Fails closed when
     * ownership cannot be proven.
     */
    class SingFadeOwnerTracker {
        private val observedPlayers = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())
        @Volatile private var activeSingPlayer: WeakReference<Any>? = null
        @Volatile private var exoPlayerClass: Class<*>? = null

        fun setExoPlayerClass(cls: Class<*>?) { exoPlayerClass = cls }

        fun observePlayer(player: Any?) {
            if (player != null) observedPlayers[player] = java.lang.Boolean.TRUE
        }

        fun markSingPlayer(player: Any?) {
            if (player == null) return
            observedPlayers[player] = java.lang.Boolean.TRUE
            activeSingPlayer = WeakReference(player)
        }

        fun clear() {
            observedPlayers.clear()
            activeSingPlayer = null
            exoPlayerClass = null
        }

        fun isOwnedByActiveSing(fadeControl: Any, activeSink: Any?, controller: Any?): Boolean =
            currentFadeControl(activeSink, controller) === fadeControl

        fun currentFadeControl(activeSink: Any?, controller: Any?): Any? {
            val players = ArrayList<Any>()
            synchronized(observedPlayers) { players.addAll(observedPlayers.keys) }
            val controllerPlayer = controller?.let { ctrl ->
                exoPlayerClass?.let { findPlayerOnController(ctrl, it) }
            }
            if (controllerPlayer != null && players.none { it === controllerPlayer }) {
                players.add(controllerPlayer)
            }
            if (activeSink != null) {
                var sinkOwner: Any? = null
                for (p in players) {
                    val sinks = collectPlayerAudioSinks(p)
                    if (sinks.any { it === activeSink }) {
                        sinkOwner = p
                        break
                    }
                }
                if (sinkOwner != null) return readFadeControl(sinkOwner)
            }
            val preferred = controllerPlayer ?: activeSingPlayer?.get() ?: return null
            if (activeSink != null) {
                val sinks = collectPlayerAudioSinks(preferred)
                if (sinks.isNotEmpty() && sinks.none { it === activeSink }) return null
            }
            return readFadeControl(preferred)
        }
    }
}
