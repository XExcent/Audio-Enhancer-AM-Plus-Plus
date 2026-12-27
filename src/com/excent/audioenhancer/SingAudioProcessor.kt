/*
 * Real-time ExoPlayer AudioProcessor bridge ported from Sing for Android
 * (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Extended for AM++ AudioEnhancer with independent vocal & accompaniment volumes,
 * per-sink ownership and strict stereo-only passthrough (2026-12-09).
 */
package com.excent.audioenhancer

import android.util.Log
import org.francasio.sing.audio.PcmOutput
import org.francasio.sing.audio.StftEngine
import org.francasio.sing.audio.backend.InferenceBackend
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays

/**
 * Bridges ExoPlayer's proxy PCM lifecycle (`queueInput`, `queueEndOfStream`,
 * `getOutput`, `isEnded`, `onFlush`/`onReset`) to [SingSeparationEngine].
 */
class SingAudioProcessor(
    private val clockMs: java.util.function.LongSupplier = java.util.function.LongSupplier { System.nanoTime() / 1_000_000L }
) {
    companion object {
        private const val TAG = "AM++_Sing_Processor"
        private const val OWNER_HANDOFF_IDLE_MS = 450L
    }

    private val mix = java.util.concurrent.atomic.AtomicReference(
        SingStemMixer.DualGains(SingConfig.DEFAULT_VOCAL_VOLUME, SingConfig.DEFAULT_ACCOMPANIMENT_VOLUME)
    )
    var vocalVolume: Float
        get() = mix.get().vocalGain
        set(value) { mix.updateAndGet { it.copy(vocalGain = SingConfig.clampGain(value)) } }
    var accompanimentVolume: Float
        get() = mix.get().accompanimentGain
        set(value) { mix.updateAndGet { it.copy(accompanimentGain = SingConfig.clampGain(value)) } }

    fun setStemGains(vocal: Float, accompaniment: Float) {
        mix.set(SingStemMixer.DualGains(SingConfig.clampGain(vocal), SingConfig.clampGain(accompaniment)))
    }

    @Volatile var micFade = false
    private var pendingIntro = false
    @Volatile private var mdxPasses = 1
    @Volatile private var cleanVocals = false

    fun configureMdx(passes: Int, clean: Boolean) {
        mdxPasses = SingConfig.validPasses(passes)
        cleanVocals = clean
        aiEngine?.let(::applyMdx)
    }

    private fun applyMdx(engine: SingSeparationEngine) {
        engine.mdxPasses = mdxPasses
        engine.cleanVocals = cleanVocals
    }

    @Volatile var smoothRamp: Boolean = true
    @Volatile var preserveSide: Boolean = false
        set(value) {
            field = value
            aiEngine?.preserveSide = value
        }
    @Volatile var ecoMode: Boolean = true
        set(value) {
            field = value
            aiEngine?.ecoMode = value
        }

    @Volatile
    @set:Synchronized
    var isEnabled: Boolean = false
        set(value) {
            val was = field
            field = value
            if (value && !was) {
                pendingIntro = micFade
                fatalFallback = false
                reportedFallback = false
            }
            if (!value && was) {
                pendingIntro = false
                // Keep ownership until all frames already accepted by ExoPlayer are heard.
                aiEngine?.bypassRemaining()
                resumeAfterDrain = true
            }
        }

    @Volatile
    var isEngineReady: Boolean = false
        private set

    @Volatile
    private var aiEngine: SingSeparationEngine? = null

    @Volatile
    private var released = false

    private var inFloats = FloatArray(65536)
    private var outFloats = FloatArray(65536)
    private var resampledInFloats = FloatArray(65536)
    private var resampledOutFloats = FloatArray(65536)

    private var downResampler: StftEngine.NativeSpeexResampler? = null
    private var upResampler: StftEngine.NativeSpeexResampler? = null
    private var currentSampleRate = -1
    private var currentTargetSampleRate = -1
    private var sourceFrames = 0L
    private var outputFramesWritten = 0L
    private var resumeAfterDrain = false
    private var sourceEnded = false
    private var outputResamplerDrained = false
    // Read on every pre-mounted passthrough buffer. Do not wait for backend
    // setup on an idle or preloading deck just to check who owns the stream.
    @Volatile private var activeOwnerRef: WeakReference<Any>? = null
    private var activeOwnerLastFeedMs: Long = 0L

    val burstEngine: SingSeparationEngine?
        get() = if (isEnabled && isEngineReady) aiEngine?.takeIf { it.needsBurst } else null

    // An optional exit uses only finished stems. Never seek back over audio we are draining.
    @Synchronized
    fun fadeOutForUser(): Boolean {
        if (!isEnabled || !micFade || aiEngine?.beginExit() != true) return false
        isEnabled = false
        return true
    }

    // Manual mic-off follows SFA. A controller seek compensates the discarded
    // lookahead, so do not also drain those same frames as dry PCM.
    @Synchronized
    fun stopForUser(): Long {
        if (!isEnabled) return 0L
        val engine = aiEngine
        val ms = if (engine == null || engine.bypass) 0L
            else engine.cushionFrames * 1000L / engine.modelSampleRate
        engine?.deactivate()
        isEnabled = false
        resetResampling()
        activeOwnerRef = null
        activeOwnerLastFeedMs = 0L
        return ms
    }

    @Volatile var totalProcessedFrames: Long = 0L
        private set
    @Volatile var separatedFrames: Long = 0L
        private set
    @Volatile var activePathLabel: String = "未接管"
        private set

    fun interface OutputBufferAllocator {
        fun allocate(byteCount: Int): ByteBuffer
    }

    @Volatile var onFallback: (() -> Unit)? = null
    private var reportedFallback = false
    private var fatalFallback = false
    private var fatalStreamPending: Throwable? = null
    @Volatile var fallbackGeneration = 0L
        private set

    @Synchronized
    fun stillBypassing(generation: Long): Boolean =
        reportedFallback && fallbackGeneration == generation &&
            (fatalFallback || (isEnabled && !resumeAfterDrain && aiEngine?.bypass == true))

    @Synchronized
    fun isFatalFallback(generation: Long): Boolean = fatalFallback && fallbackGeneration == generation

    private fun reportFallback() {
        if (!reportedFallback && !resumeAfterDrain && isEnabled && aiEngine?.shortTailBypass != true) {
            reportedFallback = true
            fallbackGeneration++
            onFallback?.invoke()
        }
    }

    internal fun sampleTrack(owner: Any, track: Any, count: Int) {
        if (isEnabled && activeOwner() === owner) aiEngine?.sampleTrack(track, count)
    }

    internal fun performanceSnapshot() = aiEngine?.performanceSnapshot()

    val activeProviderName: String
        get() = aiEngine?.providerName ?: "未加载"

    val activeProviderShort: String
        get() = aiEngine?.shortProviderName ?: "未加载"

    val backendBusy: Boolean
        @Synchronized get() = aiEngine?.let {
            it.inferenceInFlight || (it.active && (it.cushionFrames > 0 || sourceFrames > outputFramesWritten))
        } == true

    @Synchronized
    fun attachBackend(backend: InferenceBackend) {
        if (released) return
        val existing = aiEngine
        if (existing != null && existing.isRunning && existing.usesBackend(backend)) {
            existing.preserveSide = preserveSide
            existing.ecoMode = ecoMode
            isEngineReady = true
            return
        }
        check(existing == null || (!isEnabled && !backendBusy)) { "Defer backend replacement until separation has stopped" }
        isEngineReady = false
        if (existing == null || !existing.isRunning) {
            val created = SingSeparationEngine(backend, clockMs)
            created.onFatal = { error -> reportWorkerFatal(created, error) }
            created.preserveSide = preserveSide
            created.ecoMode = ecoMode
            aiEngine = created
        } else {
            existing.updateBackend(backend)
            existing.preserveSide = preserveSide
            existing.ecoMode = ecoMode
        }
        aiEngine?.let(::applyMdx)
        resetResampling()
        isEngineReady = true
    }

    @Synchronized
    fun detachBackend() {
        isEngineReady = false
        isEnabled = false
        activeOwnerRef = null
        activeOwnerLastFeedMs = 0L
        val old = aiEngine
        aiEngine = null
        resetResampling()
        old?.release()
    }

    @JvmOverloads
    @Synchronized
    fun tryAcquireStreamOwner(owner: Any?, nowMs: Long = System.nanoTime() / 1_000_000L): Boolean {
        if (owner == null) return true
        val current = activeOwnerRef?.get()
        if (current === owner) {
            activeOwnerLastFeedMs = nowMs
            return true
        }
        val engine = aiEngine
        if (current != null && engine?.active == true && !isEnded() && engine.cushionFrames > 0) return false
        val inactiveOrEnded = engine != null && (!engine.active || isEnded())
        val canHandoff = current == null || inactiveOrEnded || (nowMs - activeOwnerLastFeedMs) >= OWNER_HANDOFF_IDLE_MS
        if (!canHandoff) return false
        if (engine?.active == true && (current != null || activeOwnerRef != null)) {
            reset()
        }
        activeOwnerRef = WeakReference(owner)
        activeOwnerLastFeedMs = nowMs
        return true
    }

    @Synchronized
    fun isCurrentOwner(owner: Any?): Boolean {
        if (owner == null) return true
        val current = activeOwnerRef?.get()
        return current == null || current === owner
    }

    fun activeOwner(): Any? = activeOwnerRef?.get()

    @Synchronized
    fun resetForOwner(owner: Any?): Boolean {
        val current = activeOwnerRef?.get()
        if (owner != null && current != null && current !== owner) {
            return false
        }
        reset()
        return true
    }

    private fun ensureCapacity(requiredSamples: Int) {
        if (inFloats.size < requiredSamples) {
            val newSize = maxOf(inFloats.size * 2, requiredSamples + 8192)
            inFloats = FloatArray(newSize)
            outFloats = FloatArray(newSize)
            resampledInFloats = FloatArray(newSize)
            resampledOutFloats = FloatArray(newSize)
        }
    }

    private fun configureResampling(sampleRate: Int, targetSampleRate: Int) {
        if (sampleRate == currentSampleRate &&
            targetSampleRate == currentTargetSampleRate &&
            downResampler != null &&
            upResampler != null
        ) return
        downResampler?.close()
        upResampler?.close()
        downResampler = StftEngine.NativeSpeexResampler(sampleRate, targetSampleRate)
        upResampler = StftEngine.NativeSpeexResampler(targetSampleRate, sampleRate)
        currentSampleRate = sampleRate
        currentTargetSampleRate = targetSampleRate
        outputResamplerDrained = false
    }

    private fun clearResamplersKeepCursors(sampleRate: Int, targetSampleRate: Int) {
        if (downResampler != null || upResampler != null) {
            downResampler?.close()
            upResampler?.close()
            downResampler = null
            upResampler = null
        }
        currentSampleRate = sampleRate
        currentTargetSampleRate = targetSampleRate
        outputResamplerDrained = false
    }

    private fun resetResampling() {
        downResampler?.close()
        upResampler?.close()
        downResampler = null
        upResampler = null
        currentSampleRate = -1
        currentTargetSampleRate = -1
        sourceFrames = 0L
        outputFramesWritten = 0L
        sourceEnded = false
        resumeAfterDrain = false
        if (!fatalFallback) reportedFallback = false
        outputResamplerDrained = false
    }

    private fun writePcmOutput(allocator: OutputBufferAllocator, frames: Int, encoding: Int): Int {
        val count = minOf(frames.toLong(), maxOf(0L, sourceFrames - outputFramesWritten)).toInt()
        val bytes = count * 2 * PcmOutput.bytesPerSample(encoding)
        val output = allocator.allocate(bytes)
        output.clear()
        output.order(ByteOrder.LITTLE_ENDIAN)
        if (count > 0) PcmOutput.write(output, outFloats, count * 2, encoding)
        output.position(bytes)
        output.flip()
        outputFramesWritten += count
        return count
    }

    private fun writeAvailableOutput(
        allocator: OutputBufferAllocator,
        engine: SingSeparationEngine,
        sampleRate: Int,
        encoding: Int,
        framesModel: Int
    ): Int {
        val targetRate = engine.modelSampleRate
        val outputCapacity = ((framesModel * sampleRate.toLong() + targetRate - 1) / targetRate + 2).toInt()
        ensureCapacity(maxOf(65536, maxOf(framesModel, outputCapacity) * 2))
        val gains = mix.get()
        val produced = if (sampleRate == targetRate) {
            engine.popAndBlend(outFloats, framesModel, gains.vocalGain, gains.accompanimentGain, smoothRamp, pendingIntro)
        } else {
            configureResampling(sampleRate, targetRate)
            val popped = engine.popAndBlend(resampledOutFloats, framesModel, gains.vocalGain, gains.accompanimentGain, smoothRamp, pendingIntro)
            if (popped == 0) 0 else upResampler!!.resample(resampledOutFloats, popped, outFloats)
        }
        val written = writePcmOutput(allocator, produced, encoding)
        if (!engine.bypass && !resumeAfterDrain && written > 0) {
            // A seek resets stream state but must not replay the microphone intro.
            pendingIntro = false
            separatedFrames += written
        }
        return written
    }

    /**
     * Zero-reflection direct PCM entry point used by [SingProxyAudioProcessor] when
     * `DefaultAudioSink` runs our injected ExoPlayer `AudioProcessor` proxy directly.
     */
    @JvmOverloads
    @Synchronized
    fun processDirect(
        inputBuffer: ByteBuffer,
        sampleRate: Int,
        channelCount: Int,
        encoding: Int,
        allocator: OutputBufferAllocator,
        owner: Any? = null
    ) {
        fatalStreamPending?.let { throw IllegalStateException("Sing stream failed; host flush required", it) }
        if (!inputBuffer.hasRemaining()) return
        try {
            val singActive = isEnabled
            val engine = aiEngine
            val bytesPerSample = PcmOutput.bytesPerSample(encoding)
            val invalidFormat = channelCount != 2 || sampleRate !in 8000..384000 || bytesPerSample <= 0
            // A retired sink can disappear without another flush. Do not let
            // its bypass flag or buffered PCM leak into a new track.
            if (owner != null && activeOwnerRef != null && activeOwnerRef?.get() == null) reset()
            if (engine?.active == true && sourceEnded && !isCurrentOwner(owner) && isEnded()) reset()
            // Decide drain vs. enqueue once. If the worker fails after this read,
            // pushInput appends behind the unread PCM under the engine lock.
            // Reading bypass again for passthrough could send the new buffer first.
            var bypassing = engine?.bypass == true
            if (engine != null && !invalidFormat && isCurrentOwner(owner) && engine.active) {
                if (resumeAfterDrain || bypassing) {
                    if (bypassing) reportFallback()
                    if (!sourceEnded) onEndOfStream()
                    if (drainPendingDirect(sampleRate, channelCount, encoding, allocator)) return
                    if (resumeAfterDrain) {
                        engine.deactivate()
                        bypassing = false
                        resetResampling()
                    }
                }
            }
            if (!singActive || engine == null || bypassing || !isEngineReady || invalidFormat || !tryAcquireStreamOwner(owner)) {
                if (engine?.active == true && isCurrentOwner(owner) && (!singActive || !isEngineReady || invalidFormat)) {
                    engine.deactivate()
                    resetResampling()
                }
                val outBytes = inputBuffer.remaining()
                val out = allocator.allocate(outBytes)
                out.clear()
                PcmOutput.copy(inputBuffer, out)
                inputBuffer.position(inputBuffer.limit())
                out.position(outBytes)
                out.flip()
                return
            }
            if (!engine.active) {
                engine.activate()
                resetResampling()
            }
            // Split oversized decoder buffers so one input cannot exceed the priming window.
            val frameCount = minOf(8192, inputBuffer.remaining() / (channelCount * bytesPerSample))
            if (frameCount <= 0) {
                inputBuffer.position(inputBuffer.limit())
                return
            }

            val targetRate = engine.modelSampleRate
            val framesToAdd = if (sampleRate == targetRate) {
                frameCount
            } else {
                ((frameCount * targetRate.toLong() + sampleRate - 1) / sampleRate).toInt() + 1
            }

            if (!engine.canAcceptInput(framesToAdd)) {
                if (writeAvailableOutput(allocator, engine, sampleRate, encoding, framesToAdd) > 0) return
                engine.checkStall()
                val out = allocator.allocate(0)
                out.position(0)
                out.flip()
                return
            }

            val totalSamples = frameCount * channelCount
            ensureCapacity(maxOf(65536, totalSamples * 8))

            PcmOutput.readToFloat(inputBuffer, inFloats, totalSamples, encoding)
            sourceFrames += frameCount
            totalProcessedFrames += frameCount
            activePathLabel = "DirectAudioSink"

            val framesModel = if (sampleRate == targetRate) {
                clearResamplersKeepCursors(sampleRate, targetRate)
                engine.pushInput(inFloats, frameCount)
                frameCount
            } else {
                configureResampling(sampleRate, targetRate)
                val produced = downResampler!!.resample(inFloats, frameCount, resampledInFloats)
                engine.pushInput(resampledInFloats, produced)
                produced
            }
            engine.checkProgress()
            writeAvailableOutput(allocator, engine, sampleRate, encoding, framesModel)
        } catch (t: Throwable) {
            // A DSP/allocator failure can occur after input or output cursors advanced.
            // An arbitrary rewind+passthrough would lose queued PCM or repeat audio.
            // Retire this generation and let the host's normal playback-error/flush path
            // discard it explicitly; synchronize the microphone/selection policy as well.
            failPcmStream(t)
        }
    }

    @Synchronized
    private fun reportWorkerFatal(engine: SingSeparationEngine, error: Throwable) {
        if (released || aiEngine !== engine) return
        isEngineReady = false
        recordFatal(error)
    }

    private fun recordFatal(t: Throwable) {
        if (fatalStreamPending != null) return
        aiEngine?.deactivate()
        fatalStreamPending = t
        fatalFallback = true
        reportedFallback = true
        fallbackGeneration++
        isEnabled = false
        runCatching { resetResampling() }
        runCatching { onFallback?.invoke() }
        runCatching { Log.e(TAG, "Sing PCM processing failed; stopping the stream: ${t.message}", t) }
    }

    private fun failPcmStream(t: Throwable): Nothing {
        recordFatal(t)
        throw IllegalStateException("Sing PCM processing failed", t)
    }

    // A burst may stop just after submitting the first runnable block. In
    // that case getOutput() can be the only callback while the worker runs.
    @Synchronized
    fun pullPending(owner: Any, inputEnded: Boolean, sampleRate: Int, channelCount: Int,
                    encoding: Int, allocator: OutputBufferAllocator) {
        fatalStreamPending?.let { throw IllegalStateException("Sing stream failed; host flush required", it) }
        try {
            pullPendingInternal(owner, inputEnded, sampleRate, channelCount, encoding, allocator)
        } catch (t: Throwable) {
            failPcmStream(t)
        }
    }

    private fun pullPendingInternal(owner: Any, inputEnded: Boolean, sampleRate: Int, channelCount: Int,
                                    encoding: Int, allocator: OutputBufferAllocator) {
        val engine = aiEngine ?: return
        if (activeOwnerRef?.get() !== owner || !engine.active) return
        if (!inputEnded && !engine.isEndOfStream) {
            if (!isEnabled && !engine.bypass) return
            val priming = engine.awaitingFirstOutput
            if (priming) engine.checkProgress()
            if (!engine.bypass) {
                val available = if (priming) engine.availableVocalFrames else engine.pendingPrimedFrames
                val ready = minOf(2048L, available).toInt()
                if (ready > 0) writeAvailableOutput(allocator, engine, sampleRate, encoding, ready)
                return
            }
            // A later inference can fail between two reads of the primed block.
            // Drain only the unheard frames, even when no more input arrives.
            endOfStreamInternal()
        }
        drainPendingDirect(sampleRate, channelCount, encoding, allocator)
    }

    @Synchronized
    fun drainPendingDirect(
        sampleRate: Int,
        channelCount: Int,
        encoding: Int,
        allocator: OutputBufferAllocator
    ): Boolean {
        val engine = aiEngine ?: return false
        if (!engine.active || !engine.isEndOfStream) return false
        engine.checkStall()
        if (engine.bypass) reportFallback()
        if (channelCount != 2 || !PcmOutput.isSupportedEncoding(encoding)) return false
        val availableModel = engine.availableVocalFrames
        val written = if (availableModel > 0L) {
            writeAvailableOutput(allocator, engine, sampleRate, encoding, minOf(2048L, availableModel).toInt())
        } else if (engine.isEnded() && sampleRate != engine.modelSampleRate && !outputResamplerDrained) {
            val tail = upResampler?.finish(outFloats) ?: 0
            outputResamplerDrained = true
            writePcmOutput(allocator, tail, encoding)
        } else 0
        return written > 0
    }

    @Synchronized
    fun reset() {
        fatalStreamPending = null
        activeOwnerRef = null
        activeOwnerLastFeedMs = 0L
        aiEngine?.reset()
        resetResampling()
        Arrays.fill(inFloats, 0.0f)
        Arrays.fill(outFloats, 0.0f)
        Arrays.fill(resampledInFloats, 0.0f)
        Arrays.fill(resampledOutFloats, 0.0f)
    }

    @Synchronized
    fun onEndOfStream() {
        fatalStreamPending?.let { throw IllegalStateException("Sing stream failed; host flush required", it) }
        try { endOfStreamInternal() } catch (t: Throwable) { failPcmStream(t) }
    }

    private fun endOfStreamInternal() {
        if (sourceEnded) return
        sourceEnded = true
        val engine = aiEngine
        if (engine?.active == true && currentSampleRate != engine.modelSampleRate) {
            val tail = downResampler?.finish(resampledInFloats) ?: 0
            if (tail > 0) engine.pushInput(resampledInFloats, tail)
        }
        engine?.onEndOfStream()
    }

    @Synchronized
    fun isEnded(): Boolean {
        val engine = aiEngine ?: return true
        if (!engine.active) return true
        return engine.isEnded() && (upResampler == null || outputResamplerDrained)
    }

    @Synchronized
    fun release() {
        if (released) return
        released = true
        activeOwnerRef = null
        activeOwnerLastFeedMs = 0L
        aiEngine?.release()
        aiEngine = null
        resetResampling()
    }
}
