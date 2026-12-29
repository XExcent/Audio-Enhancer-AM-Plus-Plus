/*
 * Real-time ExoPlayer AudioProcessor bridge ported from Sing for Android
 * (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Extended for AM++ AudioEnhancer with independent vocal & accompaniment volumes,
 * per-sink ownership and strict stereo-only passthrough (2026-12-09).
 */
package com.excent.audioenhancer

import android.util.Log
import com.excent.audioenhancer.sing.SingPcmBuffers
import com.excent.audioenhancer.sing.SingStreamOwner
import com.excent.audioenhancer.sing.model.SingProcessorFallbackStateMachine
import org.francasio.sing.audio.PcmOutput
import org.francasio.sing.audio.backend.InferenceBackend
import java.nio.ByteBuffer

/**
 * Bridges ExoPlayer's proxy PCM lifecycle (`queueInput`, `queueEndOfStream`,
 * `getOutput`, `isEnded`, `onFlush`/`onReset`) to [SingSeparationEngine].
 */
class SingAudioProcessor(
    private val clockMs: java.util.function.LongSupplier = java.util.function.LongSupplier { System.nanoTime() / 1_000_000L }
) {
    companion object { private const val TAG = "AM++_Sing_Processor" }
    private val mix = java.util.concurrent.atomic.AtomicReference(
        SingStemMixer.DualGains(SingConfig.DEFAULT_VOCAL_VOLUME, SingConfig.DEFAULT_ACCOMPANIMENT_VOLUME)
    )
    var vocalVolume: Float
        get() = mix.get().vocalGain
        set(value) { mix.updateAndGet { it.copy(vocalGain = SingConfig.clampGain(value)) } }
    var accompanimentVolume: Float
        get() = mix.get().accompanimentGain
        set(value) { mix.updateAndGet { it.copy(accompanimentGain = SingConfig.clampGain(value)) } }
    fun setStemGains(vocal: Float, accompaniment: Float) =
        mix.set(SingStemMixer.DualGains(SingConfig.clampGain(vocal), SingConfig.clampGain(accompaniment)))
    @Volatile var micFade = false
    private var pendingIntro = false
    @Volatile private var mdxPasses = 1
    @Volatile private var cleanVocals = false
    fun configureMdx(passes: Int, clean: Boolean) {
        mdxPasses = SingConfig.validPasses(passes); cleanVocals = clean; aiEngine?.let(::applyMdx)
    }
    private fun applyMdx(engine: SingSeparationEngine) { engine.mdxPasses = mdxPasses; engine.cleanVocals = cleanVocals }
    @Volatile var smoothRamp: Boolean = true
    @Volatile var preserveSide: Boolean = false
        set(value) { field = value; aiEngine?.preserveSide = value }
    @Volatile var ecoMode: Boolean = true
        set(value) { field = value; aiEngine?.ecoMode = value }

    @Volatile
    @set:Synchronized
    var isEnabled: Boolean = false
        set(value) {
            val was = field
            field = value
            if (value && !was) {
                pendingIntro = micFade
                fallback.enable()
            }
            if (!value && was) {
                pendingIntro = false
                // Keep ownership until all frames already accepted by ExoPlayer are heard.
                aiEngine?.bypassRemaining()
                resumeAfterDrain = true
            }
        }

    @Volatile var isEngineReady: Boolean = false
        private set
    @Volatile private var aiEngine: SingSeparationEngine? = null
    @Volatile private var released = false

    private val pcm = SingPcmBuffers()
    private val fallback = SingProcessorFallbackStateMachine()
    private var resumeAfterDrain = false
    private val owners = SingStreamOwner()
    private val exitFadeCompleteRef = java.util.concurrent.atomic.AtomicReference<Runnable?>()

    fun setOnExitFadeComplete(callback: Runnable?) { exitFadeCompleteRef.set(callback) }
    val isExitFading: Boolean @Synchronized get() = resumeAfterDrain && aiEngine?.isExitFading == true
    private fun notifyExitFadeFinished() { exitFadeCompleteRef.getAndSet(null)?.run() }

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
        if (engine != null && engine.bypass) {
            isEnabled = false
            resumeAfterDrain = true
            notifyExitFadeFinished()
            return 0L
        }
        val ms = if (engine == null) 0L else engine.cushionFrames * 1000L / engine.modelSampleRate
        engine?.deactivate()
        isEnabled = false
        resetResampling()
        owners.clear()
        notifyExitFadeFinished()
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
    val fallbackGeneration get() = fallback.generation

    @Synchronized
    fun stillBypassing(generation: Long): Boolean =
        fallback.bypassing(generation, isEnabled && !resumeAfterDrain && aiEngine?.bypass == true)

    @Synchronized
    fun isFatalFallback(generation: Long): Boolean = fallback.isFatal(generation)

    private fun reportFallback() {
        if (fallback.report(isEnabled, resumeAfterDrain, aiEngine?.shortTailBypass == true)) onFallback?.invoke()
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
            it.inferenceInFlight || (it.active && (it.cushionFrames > 0 || pcm.sourceFrames > pcm.outputFramesWritten))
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
        owners.clear()
        val old = aiEngine
        aiEngine = null
        resetResampling()
        old?.release()
    }

    @JvmOverloads
    @Synchronized
    fun tryAcquireStreamOwner(owner: Any?, nowMs: Long = System.nanoTime() / 1_000_000L): Boolean {
        val engine = aiEngine
        return owners.acquire(owner, nowMs, engine?.active, ::isEnded,
            { (engine?.cushionFrames ?: 0L) > 0 }, ::reset)
    }

    @Synchronized
    fun isCurrentOwner(owner: Any?) = owners.accepts(owner)

    fun activeOwner(): Any? = owners.current

    @Synchronized
    fun resetForOwner(owner: Any?): Boolean {
        if (!owners.accepts(owner)) return false
        reset()
        return true
    }

    private fun resetResampling() {
        pcm.resetResampling()
        resumeAfterDrain = false
        fallback.resetStream()
    }

    private fun writePcmOutput(allocator: OutputBufferAllocator, frames: Int, encoding: Int) =
        pcm.writePcmOutput(allocator::allocate, frames, encoding)

    private fun writeAvailableOutput(
        allocator: OutputBufferAllocator,
        engine: SingSeparationEngine,
        sampleRate: Int,
        encoding: Int,
        framesModel: Int
    ): Int {
        val targetRate = engine.modelSampleRate
        val exitBefore = engine.remainingExitFadeFrames
        val outputCapacity = ((framesModel * sampleRate.toLong() + targetRate - 1) / targetRate + 2).toInt()
        pcm.ensureCapacity(maxOf(65536, maxOf(framesModel, outputCapacity) * 2))
        val gains = mix.get()
        val produced = if (sampleRate == targetRate) {
            engine.popAndBlend(pcm.outFloats, framesModel, gains.vocalGain, gains.accompanimentGain, smoothRamp, pendingIntro)
        } else {
            pcm.configureResampling(sampleRate, targetRate)
            val popped = engine.popAndBlend(pcm.resampledOutFloats, framesModel, gains.vocalGain, gains.accompanimentGain, smoothRamp, pendingIntro)
            if (popped == 0) 0 else pcm.upResampler!!.resample(pcm.resampledOutFloats, popped, pcm.outFloats)
        }
        val written = writePcmOutput(allocator, produced, encoding)
        if (!engine.bypass && !resumeAfterDrain && written > 0) {
            pendingIntro = false
            separatedFrames += written
        } else if (exitBefore > 0L && written > 0) {
            val exitBlended = if (sampleRate == targetRate) minOf(written.toLong(), exitBefore)
            else minOf(written.toLong(), (exitBefore * sampleRate + targetRate - 1) / targetRate)
            separatedFrames += exitBlended
        }
        if (exitBefore > 0L && !engine.isExitFading) notifyExitFadeFinished()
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
        fallback.pending?.let { throw IllegalStateException("Sing stream failed; host flush required", it) }
        if (!inputBuffer.hasRemaining()) return
        try {
            val singActive = isEnabled
            val engine = aiEngine
            val bytesPerSample = PcmOutput.bytesPerSample(encoding)
            val invalidFormat = channelCount != 2 || sampleRate !in 8000..384000 || bytesPerSample <= 0
            // A retired sink can disappear without another flush. Do not let
            // its bypass flag or buffered PCM leak into a new track.
            if (owner != null && owners.retired) reset()
            if (engine?.active == true && pcm.sourceEnded && !isCurrentOwner(owner) && isEnded()) reset()
            // Decide drain vs. enqueue once. If the worker fails after this read,
            // pushInput appends behind the unread PCM under the engine lock.
            // Reading bypass again for passthrough could send the new buffer first.
            var bypassing = engine?.bypass == true
            if (engine != null && !invalidFormat && isCurrentOwner(owner) && engine.active) {
                if (resumeAfterDrain || bypassing) {
                    if (bypassing) reportFallback()
                    if (!pcm.sourceEnded) onEndOfStream()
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
            pcm.ensureCapacity(maxOf(65536, totalSamples * 8))

            PcmOutput.readToFloat(inputBuffer, pcm.inFloats, totalSamples, encoding)
            pcm.sourceFrames += frameCount
            totalProcessedFrames += frameCount
            activePathLabel = "DirectAudioSink"

            val framesModel = if (sampleRate == targetRate) {
                pcm.clearResamplersKeepCursors(sampleRate, targetRate)
                engine.pushInput(pcm.inFloats, frameCount)
                frameCount
            } else {
                pcm.configureResampling(sampleRate, targetRate)
                val produced = pcm.downResampler!!.resample(pcm.inFloats, frameCount, pcm.resampledInFloats)
                engine.pushInput(pcm.resampledInFloats, produced)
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
        if (fallback.pending != null) return
        aiEngine?.deactivate()
        fallback.latch(t)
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
        fallback.pending?.let { throw IllegalStateException("Sing stream failed; host flush required", it) }
        try {
            pullPendingInternal(owner, inputEnded, sampleRate, channelCount, encoding, allocator)
        } catch (t: Throwable) {
            failPcmStream(t)
        }
    }

    private fun pullPendingInternal(owner: Any, inputEnded: Boolean, sampleRate: Int, channelCount: Int,
                                    encoding: Int, allocator: OutputBufferAllocator) {
        val engine = aiEngine ?: return
        if (owners.current !== owner || !engine.active) return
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
        } else if (engine.isEnded() && sampleRate != engine.modelSampleRate && !pcm.outputResamplerDrained) {
            val tail = pcm.upResampler?.finish(pcm.outFloats) ?: 0
            pcm.outputResamplerDrained = true
            writePcmOutput(allocator, tail, encoding)
        } else 0
        return written > 0
    }

    @Synchronized
    fun reset() {
        fallback.flush()
        owners.clear()
        aiEngine?.reset()
        resetResampling()
        pcm.clear()
        notifyExitFadeFinished()
    }

    @Synchronized
    fun onEndOfStream() {
        fallback.pending?.let { throw IllegalStateException("Sing stream failed; host flush required", it) }
        try { endOfStreamInternal() } catch (t: Throwable) { failPcmStream(t) }
    }

    private fun endOfStreamInternal() {
        if (pcm.sourceEnded) return
        pcm.sourceEnded = true
        val engine = aiEngine
        if (engine?.active == true && pcm.currentSampleRate != engine.modelSampleRate) {
            val tail = pcm.downResampler?.finish(pcm.resampledInFloats) ?: 0
            if (tail > 0) engine.pushInput(pcm.resampledInFloats, tail)
        }
        engine?.onEndOfStream()
    }

    @Synchronized
    fun isEnded(): Boolean {
        val engine = aiEngine ?: return true
        if (!engine.active) return true
        return engine.isEnded() && (pcm.upResampler == null || pcm.outputResamplerDrained)
    }

    @Synchronized
    fun release() {
        if (released) return
        released = true
        owners.clear()
        aiEngine?.release()
        aiEngine = null
        resetResampling()
        notifyExitFadeFinished()
    }
}
