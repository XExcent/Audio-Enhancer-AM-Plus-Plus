/*
 * Streaming Neural Stem Separation Engine ported from Sing for Android
 * (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Extended for AM++ AudioEnhancer with independent vocal & accompaniment volume mixing
 * and clean pure-JVM testable stem blending math (2026-12-09).
 */
package com.excent.audioenhancer

import android.os.Process
import android.util.Log
import org.francasio.sing.audio.StftEngine
import org.francasio.sing.audio.VrChunking
import org.francasio.sing.audio.VrDspEngine
import org.francasio.sing.audio.backend.InferenceBackend
import java.util.Arrays
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Pure-JVM deterministic stem mixing math supporting independent Vocal Volume (0..1)
 * and Accompaniment Volume (0..1), Preserve-Side lead-only attenuation, and two-way
 * native slider mapping.
 */
object SingStemMixer {
    data class DualGains(val vocalGain: Float, val accompanimentGain: Float)

    @JvmStatic
    fun clampSample(sample: Float, fallback: Float): Float {
        if (!sample.isFinite()) return fallback.takeIf { it.isFinite() }?.coerceIn(-1.0f, 1.0f) ?: 0.0f
        return sample.coerceIn(-1.0f, 1.0f)
    }

    /**
     * Maps Apple Music's single lyrics-page slider value (`0..1`) to independent
     * `(vocalGain, accompanimentGain)`.
     * - Standard mode: slider directly sets vocal volume while preserving user's accompaniment volume.
     * - Two-way mode: `[0..0.5]` scales vocal `0..1` (inst `1.0`); `(0.5..1.0]` keeps vocal `1.0` and fades inst `1..0`.
     */
    @JvmStatic
    fun mapNativeSlider(sliderLevel: Float, twoWay: Boolean, currentAccompanimentGain: Float): DualGains {
        val level = if (sliderLevel.isFinite()) sliderLevel.coerceIn(0.0f, 1.0f) else 1.0f
        if (!twoWay) {
            return DualGains(
                vocalGain = level,
                accompanimentGain = SingConfig.clampGain(currentAccompanimentGain)
            )
        }
        return if (level <= 0.5f) {
            DualGains(vocalGain = (level / 0.5f).coerceIn(0.0f, 1.0f), accompanimentGain = 1.0f)
        } else {
            val beta = ((level - 0.5f) / 0.5f).coerceIn(0.0f, 1.0f)
            DualGains(vocalGain = 1.0f, accompanimentGain = (1.0f - beta).coerceIn(0.0f, 1.0f))
        }
    }

    /**
     * Blends one mono sample given the original mix sample, the model's extracted stem,
     * optional center-cut lead vocal (when Preserve Side is active), and independent
     * `vocalGain` and `accompanimentGain` in `[0, 1]`.
     *
     * Identities guaranteed:
     * - `vocalGain == 1, accompanimentGain == 1` -> exact original `inSample`
     * - `vocalGain == 0, accompanimentGain == 1` -> pure accompaniment (`inst`)
     * - `vocalGain == 1, accompanimentGain == 0` -> pure vocal (`vocal`)
     * - `vocalGain == 0, accompanimentGain == 0` -> silence (`0f`)
     */
    @JvmStatic
    fun blendSample(
        inSample: Float,
        stemSample: Float,
        isInstrumentalModel: Boolean,
        hasCenterVocal: Boolean,
        centerVocalSample: Float,
        vocalGain: Float,
        accompanimentGain: Float
    ): Float {
        val vGain = SingConfig.clampGain(vocalGain)
        val aGain = SingConfig.clampGain(accompanimentGain)
        val vocal: Float
        val inst: Float
        if (hasCenterVocal) {
            vocal = centerVocalSample
            inst = inSample - vocal
        } else if (isInstrumentalModel) {
            inst = stemSample
            vocal = inSample - stemSample
        } else {
            vocal = stemSample
            inst = inSample - stemSample
        }
        val mixed = aGain * inst + vGain * vocal
        return clampSample(mixed, inSample)
    }
}

/**
 * Real-time streaming stem separation engine running STFT (MDX-Net/Kim), VR 3-band,
 * or Time-Domain (Vi-NNet) inference on a dedicated background worker thread.
 */
class SingSeparationEngine @JvmOverloads constructor(
    initialBackend: InferenceBackend,
    private val clockMs: java.util.function.LongSupplier = java.util.function.LongSupplier { System.nanoTime() / 1_000_000L }
) {
    companion object {
        private const val TAG = "AM++_Sing_Engine"
        const val CHUNK_SAMPLES = StftEngine.TOTAL_SAMPLES            // 261,120 (~5.92s @ 44.1kHz)
        const val CROSSFADE_SAMPLES = 44100                           // ~1.0s linear crossfade
        const val HOP_SAMPLES = CHUNK_SAMPLES - CROSSFADE_SAMPLES     // 217,020 (~4.92s step)
        const val VR_CROSSFADE_SAMPLES = VrChunking.CROSSFADE_SAMPLES // 4,096 (~93 ms)
        const val PRE_ROLL_FRAMES = CHUNK_SAMPLES + HOP_SAMPLES       // 478,140 (~10.84s)
        const val MAX_CUSHION_FRAMES = CHUNK_SAMPLES + 2 * HOP_SAMPLES
        const val ECO_TARGET_CUSHION_FRAMES = CHUNK_SAMPLES
        private const val RING_SIZE = 1 shl 20                        // 1,048,576 frames (~23.7s)
        private const val RING_MASK = RING_SIZE - 1
        private const val VINET_LOOKAHEAD = 16384
        private const val STALL_MS = 4000L
        private const val SHORT_EOS_MS = 1000L
    }

    private val mdx = SingMdx()
    @Volatile var mdxPasses = 1
    @Volatile var cleanVocals = false

    private val stft = lazy { StftEngine() }
    private val stftEngine by stft
    private val vr = lazy { VrDspEngine() }
    private val vrDspEngine by vr

    private val inRing = FloatArray(RING_SIZE * 2)
    @Volatile private var inWriteFrames = 0L
    @Volatile private var inProcessedFrames = 0L

    private val vocalRing = FloatArray(RING_SIZE * 2)
    private val centerRing = FloatArray(RING_SIZE * 2)
    @Volatile private var centerStartFrame = 0L
    @Volatile private var centerEndFrame = 0L
    @Volatile private var vocalWriteFrames = 0L
    @Volatile private var vocalReadFrames = 0L

    // STFT worker buffers
    private val chunkInPcm = FloatArray(CHUNK_SAMPLES * 2)
    private val chunkStftTensor = FloatArray(StftEngine.MAX_TENSOR_SIZE)
    private val chunkVocalTensor = FloatArray(StftEngine.MAX_TENSOR_SIZE)
    private val chunkVocalPcm = FloatArray(CHUNK_SAMPLES * 2)
    private val chunkCenterPcm = FloatArray(CHUNK_SAMPLES * 2)
    private val chunkRawVocalPcm = FloatArray(CHUNK_SAMPLES * 2)

    // VR 3-band worker buffers
    private val vrChunkInPcm = FloatArray(512 * 512 * 2)
    private val vrInputTensor = FloatArray(2 * VrDspEngine.VR_TOTAL_BINS * 512)
    private val vrOutputTensor = FloatArray(2 * VrDspEngine.VR_TOTAL_BINS * 256)
    private val vrVocalPcm = FloatArray(256 * 512 * 2)
    private val vrCenterPcm = FloatArray(256 * 512 * 2)

    // Time-domain worker buffers (Vi-NNet)
    private val timeDomainInPcm = FloatArray(4096 * 2)
    private val timeDomainOutPcm = FloatArray(4096 * 2)
    private val timeDomainVocalPcm = FloatArray(4096 * 2)
    private val previousVocalPcm = FloatArray(4096 * 2)
    private val pendingVocalPcm = FloatArray(4096 * 2)
    private val centerContextPcm = FloatArray((4096 + 2048) * 2)
    private val centerContextOutPcm = FloatArray((4096 + 2048) * 2)
    private var pendingStartFrame = Long.MIN_VALUE
    private var pendingGeneration = -1L
    private var hasPreviousVocal = false

    private val lock = ReentrantLock()
    private val processingLock = ReentrantLock(true)
    val inferenceInFlight: Boolean get() = processingLock.isLocked || pendingPipelineReset
    private val workCond = lock.newCondition()
    private val pacingCond = lock.newCondition()
    @Volatile private var running = true
    private val seekGeneration = AtomicLong(0L)

    @Volatile var active: Boolean = false
    @Volatile private var pendingPipelineReset = false
    @Volatile private var isBufferingInitialChunk = false
    val awaitingFirstOutput: Boolean get() = active && isBufferingInitialChunk
    // Freeze the first ready range at the first pop. Polls may finish this
    // range, but subsequent worker output stays paced by normal queueInput.
    @Volatile private var primedEnd = 0L
    val pendingPrimedFrames: Long get() =
        if (!active || isBufferingInitialChunk) 0L
        else maxOf(0L, minOf(primedEnd, vocalWriteFrames) - vocalReadFrames)
    private var performance = SingPerformance()
    internal fun sampleTrack(track: Any, count: Int) = lock.withLock {
        if (active && !bypass) performance.sampleTrack(track, count)
    }

    internal fun performanceSnapshot() = lock.withLock {
        performance.snapshot(modelSampleRate, cushionFrames, if (bypass) 0L else availableVocalFrames)
    }

    private val envelope = SingGainEnvelope()
    private var exitEnd = 0L

    private fun resetMix() {
        performance = SingPerformance()
        envelope.reset()
        exitEnd = 0L
        primedEnd = 0L
    }

    fun beginExit(): Boolean = lock.withLock {
        if (bypass || !active || vocalReadFrames == 0L || availableVocalFrames <= 0L) return false
        val frames = minOf(availableVocalFrames, modelSampleRate * 3L / 5).toInt()
        exitEnd = vocalReadFrames + frames
        envelope.exit(frames)
        // Freeze the ready range before waking any worker. Remaining input is dry.
        bypassRemaining()
        true
    }

    private var starveSinceMs = Long.MIN_VALUE
    @Volatile var shortTailBypass = false
        private set
    @Volatile var bypass = false
        private set
    @Volatile private var endOfStreamSignaled = false

    @Volatile var preserveSide: Boolean = false
        set(value) {
            if (field != value) {
                centerStartFrame = 0L
                centerEndFrame = 0L
            }
            field = value
        }

    @Volatile var ecoMode: Boolean = true
        set(value) {
            val changed = field != value
            field = value
            if (changed && !value) {
                lock.withLock { pacingCond.signalAll() }
            }
        }

    @Volatile private var currentBackend: InferenceBackend = initialBackend

    private val workerThread = Thread({
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE)
        } catch (_: Throwable) {}
        try {
            workerLoop()
        } finally {
            // The worker owns the final backend. A slow native inference must finish
            // before either its handle or its DSP scratch buffers can be freed.
            runCatching { if (stft.isInitialized()) stftEngine.close() }
            runCatching { if (vr.isInitialized()) vrDspEngine.close() }
            runCatching { currentBackend.close() }
        }
    }, "AM++_SingWorker").apply { isDaemon = true }

    @Volatile var fatalError: Throwable? = null
        private set
    @Volatile var onFatal: ((Throwable) -> Unit)? = null
    val isRunning: Boolean get() = running

    init {
        require(SingModelCatalog.validGeometry(initialBackend.modelSpec)) { "Unsupported DSP geometry" }
        if (!initialBackend.modelSpec.isTimeDomain) stftEngine.configure(
            initialBackend.modelSpec.fftSize.takeIf { it > 0 } ?: StftEngine.N_FFT,
            initialBackend.modelSpec.compensation,
            initialBackend.modelSpec.isInstrumental
        )
        if (initialBackend.modelSpec.isVrModel) vrDspEngine.reset()
        workerThread.start()
    }

    val isTimeDomain: Boolean get() = currentBackend.modelSpec.isTimeDomain
    val isVr3Band: Boolean get() = currentBackend.modelSpec.isVrModel
    val isInstrumental: Boolean get() = currentBackend.modelSpec.isInstrumental
    val modelSampleRate: Int get() = currentBackend.modelSpec.sampleRate.takeIf { it > 0 } ?: 44100
    val providerName: String get() = currentBackend.providerName
    val shortProviderName: String get() = currentBackend.shortProviderName

    fun usesBackend(backend: InferenceBackend): Boolean = currentBackend === backend

    val isReady: Boolean get() = active && vocalWriteFrames > 0L
    val isEndOfStream: Boolean get() = active && endOfStreamSignaled
    val availableVocalFrames: Long get() = if (active) maxOf(0L, vocalWriteFrames - vocalReadFrames) else 0L
    val cushionFrames: Long get() = if (active) maxOf(0L, inWriteFrames - vocalReadFrames) else 0L

    val targetCushionFrames: Long
        get() = when {
            isTimeDomain -> 88200L
            isVr3Band -> vrDspEngine.chunkSamples.toLong() + 2L * VrChunking.hopSamples(vrDspEngine.windowFrames)
            else -> PRE_ROLL_FRAMES.toLong()
        }

    // Retire the worker generation before exposing the unread original PCM. A late
    // result must never re-enter the stream after fallback, seek or disable.
    fun bypassRemaining() = lock.withLock {
        if (!active || bypass) return@withLock
        seekGeneration.incrementAndGet()
        bypass = true
        pendingPipelineReset = false
        inProcessedFrames = inWriteFrames
        vocalWriteFrames = inWriteFrames
        workCond.signalAll()
        pacingCond.signalAll()
    }

    val burstGeneration: Long get() = seekGeneration.get()
    // Allow a bounded extra quarter-second of input after the first model window.
    // Use the input cursor, not queue depth: playback cannot prolong this startup pass.
    val needsStartupBurst: Boolean
        get() = !isReady || inWriteFrames < firstOutputFrames() + modelSampleRate / 4

    val needsBurst: Boolean
        get() {
            if (!active || bypass || endOfStreamSignaled || inWriteFrames == 0L) return false
            val cushion = cushionFrames
            // Once STFT publishes, its steady-state lead can stay below PRE_ROLL
            // indefinitely. Only refill if it drops below a single model window.
            return cushion < targetCushionFrames &&
                (isTimeDomain || isVr3Band || needsStartupBurst || cushion < ECO_TARGET_CUSHION_FRAMES)
        }

    // Start the deadline once the model has enough context, even if the input
    // ring has not yet hit its limit. A short final block is runnable at EOS.
    fun checkProgress() {
        if (endOfStreamSignaled || cushionFrames >= firstOutputFrames()) checkStall()
    }

    private fun firstOutputFrames(): Int = when {
        isTimeDomain -> VINET_LOOKAHEAD + currentBackend.modelSpec.blockSize * (if (preserveSide) 2 else 1)
        isVr3Band -> vrDspEngine.chunkSamples - VrDspEngine.OFFSET_FRAMES * 512
        else -> CHUNK_SAMPLES
    }

    fun checkStall(nowMs: Long = clockMs.asLong) = lock.withLock {
        if (!active || bypass || vocalWriteFrames > vocalReadFrames || vocalReadFrames >= inWriteFrames) {
            starveSinceMs = Long.MIN_VALUE
            return@withLock
        }
        if (starveSinceMs == Long.MIN_VALUE) starveSinceMs = nowMs
        // Only an actual EOS proves a partial window will never fill. Give its
        // zero-padded inference a chance; do not turn a short tail into a mic error.
        val short = endOfStreamSignaled && vocalWriteFrames == 0L && inWriteFrames < firstOutputFrames()
        val timeout = if (short) SHORT_EOS_MS else STALL_MS
        if (nowMs - starveSinceMs >= timeout) {
            shortTailBypass = short
            bypassRemaining()
            Log.w(TAG, "Sing stalled, draining original PCM")
        }
    }

    private fun failGeneration(gen: Long, error: Throwable) {
        lock.withLock {
            if (gen == seekGeneration.get()) bypassRemaining()
        }
        Log.e(TAG, "Sing inference failed: ${error.message}", error)
    }

    private fun <T> withPipelineState(action: () -> T): T =
        processingLock.withLock { lock.withLock(action) }

    private fun flushWorkerScratchLocked() {
        Arrays.fill(chunkInPcm, 0.0f)
        Arrays.fill(chunkStftTensor, 0.0f)
        Arrays.fill(chunkVocalTensor, 0.0f)
        Arrays.fill(chunkVocalPcm, 0.0f)
        Arrays.fill(chunkCenterPcm, 0.0f)
        Arrays.fill(chunkRawVocalPcm, 0.0f)
        Arrays.fill(vrChunkInPcm, 0.0f)
        Arrays.fill(vrInputTensor, 0.0f)
        Arrays.fill(vrOutputTensor, 0.0f)
        Arrays.fill(vrVocalPcm, 0.0f)
        Arrays.fill(vrCenterPcm, 0.0f)
        Arrays.fill(timeDomainInPcm, 0.0f)
        Arrays.fill(timeDomainOutPcm, 0.0f)
        Arrays.fill(timeDomainVocalPcm, 0.0f)
        Arrays.fill(previousVocalPcm, 0.0f)
        Arrays.fill(pendingVocalPcm, 0.0f)
        Arrays.fill(centerContextPcm, 0.0f)
        Arrays.fill(centerContextOutPcm, 0.0f)
        pendingStartFrame = Long.MIN_VALUE
        pendingGeneration = -1L
        hasPreviousVocal = false
    }

    private fun flushAllBuffersLocked() {
        Arrays.fill(inRing, 0.0f)
        Arrays.fill(vocalRing, 0.0f)
        Arrays.fill(centerRing, 0.0f)
        flushWorkerScratchLocked()
    }

    private fun applyPendingPipelineResetIfNeeded() {
        if (!pendingPipelineReset) return
        processingLock.withLock {
            val shouldReset = lock.withLock {
                if (pendingPipelineReset) {
                    pendingPipelineReset = false
                    true
                } else {
                    false
                }
            }
            if (shouldReset) {
                currentBackend.resetStates()
                if (vr.isInitialized()) vrDspEngine.reset()
                flushWorkerScratchLocked()
            }
        }
    }

    fun updateBackend(newBackend: InferenceBackend) {
        if (currentBackend === newBackend) return
        require(SingModelCatalog.validGeometry(newBackend.modelSpec)) { "Unsupported DSP geometry" }
        withPipelineState {
            check(running) { "Separation worker has stopped" }
            if (currentBackend === newBackend) return@withPipelineState
            check(!active || cushionFrames == 0L) { "Cannot replace a backend with pending PCM" }
            if (!newBackend.modelSpec.isTimeDomain) stftEngine.configure(
                newBackend.modelSpec.fftSize.takeIf { it > 0 } ?: StftEngine.N_FFT,
                newBackend.modelSpec.compensation,
                newBackend.modelSpec.isInstrumental
            )
            seekGeneration.incrementAndGet()
            inWriteFrames = 0L
            inProcessedFrames = 0L
            vocalWriteFrames = 0L
            vocalReadFrames = 0L
            resetMix()
            centerStartFrame = 0L
            centerEndFrame = 0L
            endOfStreamSignaled = false
            pendingPipelineReset = false
            bypass = false
            shortTailBypass = false
            starveSinceMs = Long.MIN_VALUE
            isBufferingInitialChunk = active
            newBackend.resetStates()
            if (newBackend.modelSpec.isVrModel) vrDspEngine.reset()
            flushAllBuffersLocked()
            val previous = currentBackend
            currentBackend = newBackend
            runCatching { previous.close() }
            workCond.signalAll()
            pacingCond.signalAll()
        }
    }

    fun activate() {
        lock.withLock {
            if (running && !active) {
                active = true
                seekGeneration.incrementAndGet()
                isBufferingInitialChunk = true
                endOfStreamSignaled = false
                bypass = false
                shortTailBypass = false
                starveSinceMs = Long.MIN_VALUE
                inWriteFrames = 0L
                inProcessedFrames = 0L
                vocalWriteFrames = 0L
                vocalReadFrames = 0L
                resetMix()
                centerStartFrame = 0L
                centerEndFrame = 0L
                pendingPipelineReset = true
                workCond.signalAll()
                pacingCond.signalAll()
            }
        }
    }

    fun deactivate() {
        lock.withLock {
            if (active) {
                active = false
                seekGeneration.incrementAndGet()
                isBufferingInitialChunk = false
                endOfStreamSignaled = false
                bypass = false
                shortTailBypass = false
                starveSinceMs = Long.MIN_VALUE
                workCond.signalAll()
                pacingCond.signalAll()
            }
        }
        SingClockSync.reset()
    }

    fun pushInput(samples: FloatArray, frameCount: Int) = lock.withLock {
        if (!active || !running) return@withLock
        require(frameCount >= 0 && frameCount <= samples.size / 2)
        check(inWriteFrames + frameCount - minOf(vocalReadFrames, inProcessedFrames) < RING_SIZE) {
            "Input ring capacity exceeded"
        }
        val totalFloats = frameCount * 2
        val wp = inWriteFrames
        for (i in 0 until totalFloats) {
            val idx = ((wp * 2 + i) and (RING_MASK * 2 + 1).toLong()).toInt()
            inRing[idx] = samples[i]
        }
        inWriteFrames = wp + frameCount
        if (!bypass) performance.input(clockMs.asLong, inWriteFrames, firstOutputFrames(), false)
        if (bypass) {
            inProcessedFrames = inWriteFrames
            vocalWriteFrames = inWriteFrames
        }
        workCond.signal()
    }

    fun canAcceptInput(frameCount: Int): Boolean {
        if (!active) return true
        if (vocalWriteFrames == 0L) {
            return (inWriteFrames + frameCount) <= (targetCushionFrames + 8192)
        }
        val cushion = inWriteFrames - minOf(vocalReadFrames, inProcessedFrames)
        return (cushion + frameCount) < MAX_CUSHION_FRAMES
    }

    fun onEndOfStream() {
        lock.withLock {
            if (!active || endOfStreamSignaled) return
            endOfStreamSignaled = true
            if (!bypass) performance.input(clockMs.asLong, inWriteFrames, firstOutputFrames(), true)
            // Start the deadline at EOS even if the sink delays its first pull.
            // An existing inference deadline must not restart on repeated EOS.
            checkStall()
            workCond.signalAll()
            pacingCond.signalAll()
        }
    }

    fun isEnded(): Boolean = lock.withLock {
        if (endOfStreamSignaled) checkStall()
        // STFT/VR advance the worker by a hop. The last overlap can already
        // have been delivered even though the worker cursor trails the input.
        !active || (endOfStreamSignaled &&
            vocalReadFrames >= inWriteFrames &&
            vocalReadFrames >= vocalWriteFrames)
    }

    /**
     * Pops and blends separated stems with independent [vocalGain] (0..1) and
     * [accompanimentGain] (0..1) directly into [outSamples].
     */
    @JvmOverloads
    fun popAndBlend(
        outSamples: FloatArray,
        frameCount: Int,
        vocalGain: Float,
        accompanimentGain: Float,
        smooth: Boolean = false,
        fadeIn: Boolean = false
    ): Int = lock.withLock {
        if (!active || frameCount <= 0) return@withLock 0
        val framesToOutput = minOf(frameCount.toLong(), vocalWriteFrames - vocalReadFrames).toInt()
        if (!bypass && (!endOfStreamSignaled || framesToOutput > 0))
            performance.output(clockMs.asLong, framesToOutput)
        if (framesToOutput <= 0) return@withLock 0

        if (isBufferingInitialChunk) {
            primedEnd = vocalWriteFrames
            isBufferingInitialChunk = false
            SingClockSync.reset()
            Log.i(TAG, "Sing pipeline primed and synchronized")
        }

        // A stalled next block must be timed from the last real output.
        starveSinceMs = Long.MIN_VALUE
        var rp = vocalReadFrames

        val isInst = isInstrumental
        val useCenter = preserveSide
        if (!bypass) envelope.prepare(SingConfig.clampGain(vocalGain), SingConfig.clampGain(accompanimentGain),
            modelSampleRate, smooth, fadeIn)

        for (i in 0 until framesToOutput) {
            val idx = ((rp * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
            val inL = inRing[idx]
            val inR = inRing[idx + 1]
            if (bypass && rp >= exitEnd) {
                outSamples[i * 2] = inL
                outSamples[i * 2 + 1] = inR
                rp++
                continue
            }
            envelope.advance()
            val stemL = vocalRing[idx]
            val stemR = vocalRing[idx + 1]
            val hasCenter = useCenter && rp >= centerStartFrame && rp < centerEndFrame
            val centerL = if (hasCenter) centerRing[idx] else 0.0f
            val centerR = if (hasCenter) centerRing[idx + 1] else 0.0f

            outSamples[i * 2] = SingStemMixer.blendSample(
                inL, stemL, isInst, hasCenter, centerL, envelope.vocal, envelope.accompaniment
            )
            outSamples[i * 2 + 1] = SingStemMixer.blendSample(
                inR, stemR, isInst, hasCenter, centerR, envelope.vocal, envelope.accompaniment
            )
            rp++
        }

        vocalReadFrames = rp
        if (endOfStreamSignaled && rp == vocalWriteFrames && rp < inWriteFrames) starveSinceMs = clockMs.asLong
        pacingCond.signalAll()
        framesToOutput
    }

    fun reset() {
        lock.withLock {
            seekGeneration.incrementAndGet()
            inWriteFrames = 0L
            inProcessedFrames = 0L
            vocalWriteFrames = 0L
            vocalReadFrames = 0L
            resetMix()
            centerStartFrame = 0L
            centerEndFrame = 0L
            endOfStreamSignaled = false
            bypass = false
            shortTailBypass = false
            starveSinceMs = Long.MIN_VALUE
            isBufferingInitialChunk = active
            pendingPipelineReset = true
            workCond.signalAll()
            pacingCond.signalAll()
        }
        SingClockSync.reset()
    }

    private fun workerLoop() {
        while (running) {
            val generation = seekGeneration.get()
            try {
                applyPendingPipelineResetIfNeeded()
                if (!running) break
                when {
                    isTimeDomain -> runTimeDomainIteration()
                    isVr3Band -> runVrIteration()
                    else -> runStftIteration()
                }
            } catch (t: Throwable) {
                // The iteration can fail outside the inference call (packing, reset,
                // cursors, DSP geometry). There is no safe way to guess which PCM
                // was accepted. Retire this generation and notify its owner.
                val failed = lock.withLock {
                    if (!running || generation != seekGeneration.get()) false
                    else {
                        fatalError = t
                        running = false
                        active = false
                        seekGeneration.incrementAndGet()
                        workCond.signalAll()
                        pacingCond.signalAll()
                        true
                    }
                }
                if (failed) runCatching { onFatal?.invoke(t) }
            }
        }
    }

    private fun runTimeDomainIteration() {
        var blockSize = 4096
        var localBackend: InferenceBackend? = null
        var myGen = 0L
        var startFrame = 0L
        var isFlushingDelay = false

        lock.withLock {
            while (running && !pendingPipelineReset && (!active || bypass || (
                if (endOfStreamSignaled) vocalWriteFrames >= inWriteFrames
                else (inWriteFrames - inProcessedFrames) < currentBackend.modelSpec.blockSize.coerceAtLeast(1)
            ))) {
                val genBefore = seekGeneration.get()
                try {
                    workCond.await()
                } catch (_: InterruptedException) {
                    return
                }
                if (seekGeneration.get() != genBefore || pendingPipelineReset || !isTimeDomain) return@withLock
            }
            if (!running || !active || pendingPipelineReset || !isTimeDomain) return@withLock
            localBackend = currentBackend
            blockSize = currentBackend.modelSpec.blockSize.coerceAtLeast(1)
            myGen = seekGeneration.get()
            startFrame = inProcessedFrames
            val available = inWriteFrames - startFrame

            if (available >= blockSize) {
                for (i in 0 until blockSize * 2) {
                    val idx = ((startFrame * 2 + i) and (RING_MASK * 2 + 1).toLong()).toInt()
                    timeDomainInPcm[i] = inRing[idx]
                }
                inProcessedFrames = startFrame + blockSize
            } else if (endOfStreamSignaled && available > 0) {
                val availCount = available.toInt()
                for (i in 0 until availCount * 2) {
                    val idx = ((startFrame * 2 + i) and (RING_MASK * 2 + 1).toLong()).toInt()
                    timeDomainInPcm[i] = inRing[idx]
                }
                Arrays.fill(timeDomainInPcm, availCount * 2, blockSize * 2, 0.0f)
                inProcessedFrames = startFrame + blockSize
            } else if (endOfStreamSignaled && vocalWriteFrames < inWriteFrames) {
                Arrays.fill(timeDomainInPcm, 0, blockSize * 2, 0.0f)
                isFlushingDelay = true
            } else {
                return@withLock
            }
        }

        val backend = localBackend ?: return
        if (!running || !active || myGen != seekGeneration.get()) return

        processingLock.lock()
        try {
            if (!running || !active || myGen != seekGeneration.get()) return
            val inferenceStart = System.nanoTime()
            backend.runTimeDomain(timeDomainInPcm, timeDomainOutPcm, blockSize)
            val inferenceNs = System.nanoTime() - inferenceStart
            val makeCenter = preserveSide
            if (makeCenter) {
                for (i in 0 until blockSize) {
                    val framePos = startFrame - VINET_LOOKAHEAD + i
                    val idx = ((framePos * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                    timeDomainVocalPcm[2 * i] = if (isInstrumental && framePos >= 0) inRing[idx] - timeDomainOutPcm[2 * i] else timeDomainOutPcm[2 * i]
                    timeDomainVocalPcm[2 * i + 1] = if (isInstrumental && framePos >= 0) inRing[idx + 1] - timeDomainOutPcm[2 * i + 1] else timeDomainOutPcm[2 * i + 1]
                }
                if (pendingGeneration != myGen || pendingStartFrame + blockSize != startFrame - VINET_LOOKAHEAD) {
                    pendingStartFrame = Long.MIN_VALUE
                    hasPreviousVocal = false
                }
                if (pendingStartFrame != Long.MIN_VALUE) {
                    for (i in 0 until 1024) {
                        val src = if (hasPreviousVocal) blockSize - 1024 + i else 1024 - i
                        centerContextPcm[2 * i] = if (hasPreviousVocal) previousVocalPcm[2 * src] else pendingVocalPcm[2 * src]
                        centerContextPcm[2 * i + 1] = if (hasPreviousVocal) previousVocalPcm[2 * src + 1] else pendingVocalPcm[2 * src + 1]
                    }
                    System.arraycopy(pendingVocalPcm, 0, centerContextPcm, 2048, blockSize * 2)
                    System.arraycopy(timeDomainVocalPcm, 0, centerContextPcm, (blockSize + 1024) * 2, 2048)
                    stftEngine.centerCutPcm(centerContextPcm, centerContextOutPcm, blockSize + 2048)
                }
            }

            lock.withLock {
                if (!running || !active || myGen != seekGeneration.get()) return@withLock
                val destFrame = startFrame - VINET_LOOKAHEAD
                val targetEnd = destFrame + blockSize
                for (i in 0 until blockSize) {
                    val framePos = destFrame + i
                    if (framePos in 0 until inWriteFrames) {
                        val idx = ((framePos * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                        val sL = timeDomainOutPcm[i * 2]
                        val sR = timeDomainOutPcm[i * 2 + 1]
                        vocalRing[idx] = if (sL.isFinite()) sL else 0.0f
                        vocalRing[idx + 1] = if (sR.isFinite()) sR else 0.0f
                    }
                }
                if (makeCenter && preserveSide && pendingStartFrame != Long.MIN_VALUE && pendingStartFrame + blockSize > 0) {
                    val cStart = maxOf(0L, pendingStartFrame)
                    val cEnd = minOf(inWriteFrames, pendingStartFrame + blockSize)
                    for (frame in cStart until cEnd) {
                        val idx = ((frame * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                        val src = (frame - pendingStartFrame).toInt() + 1024
                        centerRing[idx] = centerContextOutPcm[2 * src]
                        centerRing[idx + 1] = centerContextOutPcm[2 * src + 1]
                    }
                    if (centerEndFrame != cStart) centerStartFrame = cStart
                    centerEndFrame = cEnd
                }
                if (makeCenter && preserveSide) {
                    if (pendingStartFrame != Long.MIN_VALUE) {
                        System.arraycopy(pendingVocalPcm, 0, previousVocalPcm, 0, blockSize * 2)
                        hasPreviousVocal = true
                    }
                    System.arraycopy(timeDomainVocalPcm, 0, pendingVocalPcm, 0, blockSize * 2)
                    pendingStartFrame = destFrame
                    pendingGeneration = myGen
                }
                if (targetEnd > 0) {
                    val readyEnd = if (makeCenter && preserveSide) centerEndFrame else targetEnd
                    vocalWriteFrames = maxOf(vocalWriteFrames, minOf(inWriteFrames, readyEnd))
                }
                if (isFlushingDelay) inProcessedFrames += blockSize
                performance.result(inferenceNs, blockSize, vocalWriteFrames > 0L, clockMs.asLong)
                workCond.signalAll()
            }
        } catch (t: Throwable) {
            failGeneration(myGen, t)
        } finally {
            processingLock.unlock()
        }
        paceWorker(myGen, 88200L)
    }

    private fun runVrIteration() {
        var localBackend: InferenceBackend? = null
        var myGen = 0L
        var destFrame = 0L
        val chunkSamples = vrDspEngine.chunkSamples
        val validSamples = vrDspEngine.validRoiSamples
        val hopSamples = VrChunking.hopSamples(vrDspEngine.windowFrames)
        val offsetSamples = VrDspEngine.OFFSET_FRAMES * 512L
        val minInputNeeded = chunkSamples - offsetSamples

        lock.withLock {
            while (running && !pendingPipelineReset && (!active || bypass || (
                if (endOfStreamSignaled) vocalWriteFrames >= inWriteFrames
                else (inWriteFrames - inProcessedFrames) < minInputNeeded
            ))) {
                val genBefore = seekGeneration.get()
                try {
                    workCond.await()
                } catch (_: InterruptedException) {
                    return
                }
                if (seekGeneration.get() != genBefore || pendingPipelineReset || !isVr3Band) return@withLock
            }
            if (!running || !active || pendingPipelineReset || !isVr3Band) return@withLock
            if (endOfStreamSignaled && inProcessedFrames >= inWriteFrames) return@withLock

            localBackend = currentBackend
            myGen = seekGeneration.get()
            destFrame = inProcessedFrames
            val chunkStartFrame = destFrame - offsetSamples

            for (i in 0 until chunkSamples * 2) {
                val sampleOffset = (i / 2).toLong()
                val ch = i and 1
                val framePos = chunkStartFrame + sampleOffset
                vrChunkInPcm[i] = when {
                    framePos < 0 -> {
                        val mirror = -framePos
                        if (mirror < inWriteFrames) {
                            inRing[((mirror * 2 + ch) and (RING_MASK * 2 + 1).toLong()).toInt()]
                        } else 0.0f
                    }
                    framePos >= inWriteFrames -> 0.0f
                    else -> inRing[((framePos * 2 + ch) and (RING_MASK * 2 + 1).toLong()).toInt()]
                }
            }
            inProcessedFrames = if (endOfStreamSignaled && (inWriteFrames - destFrame) <= validSamples) {
                inWriteFrames
            } else {
                destFrame + hopSamples
            }
        }

        val backend = localBackend ?: return
        if (!running || !active || myGen != seekGeneration.get()) return

        processingLock.lock()
        try {
            if (!running || !active || myGen != seekGeneration.get()) return
            vrDspEngine.forward(vrChunkInPcm, vrInputTensor)
            if (myGen != seekGeneration.get()) return
            val inferenceStart = System.nanoTime()
            backend.run(vrInputTensor, vrOutputTensor)
            val inferenceNs = System.nanoTime() - inferenceStart
            vrDspEngine.inverse(vrOutputTensor, vrVocalPcm, isInstrumental = false)
            val makeCenter = preserveSide
            if (makeCenter) {
                stftEngine.centerCutPcm(vrVocalPcm, vrCenterPcm, validSamples)
            }
            lock.withLock {
                if (!running || !active || myGen != seekGeneration.get()) return@withLock
                writeVrVocalWithOverlapAdd(vrVocalPcm, destFrame, validSamples, VR_CROSSFADE_SAMPLES)
                performance.result(inferenceNs, hopSamples, vocalWriteFrames > 0L, clockMs.asLong)
                if (makeCenter && preserveSide) {
                    writeVrCenterWithOverlapAdd(vrCenterPcm, destFrame, validSamples, VR_CROSSFADE_SAMPLES)
                }
                workCond.signalAll()
            }
        } catch (t: Throwable) {
            failGeneration(myGen, t)
        } finally {
            processingLock.unlock()
        }
        paceWorker(myGen, 262144L)
    }

    private fun runStftIteration() {
        var localBackend: InferenceBackend? = null
        var myGen = 0L
        var startFrame = 0L

        lock.withLock {
            while (running && !pendingPipelineReset && (!active || bypass || (
                if (endOfStreamSignaled) vocalWriteFrames >= inWriteFrames
                else (inWriteFrames - inProcessedFrames) < CHUNK_SAMPLES
            ))) {
                val genBefore = seekGeneration.get()
                try {
                    workCond.await()
                } catch (_: InterruptedException) {
                    return
                }
                if (seekGeneration.get() != genBefore || pendingPipelineReset || isTimeDomain || isVr3Band) return@withLock
            }
            if (!running || !active || pendingPipelineReset || isTimeDomain || isVr3Band) return@withLock

            localBackend = currentBackend
            myGen = seekGeneration.get()
            startFrame = inProcessedFrames
            val available = inWriteFrames - startFrame

            if (available >= CHUNK_SAMPLES) {
                for (i in 0 until CHUNK_SAMPLES * 2) {
                    val idx = ((startFrame * 2 + i) and (RING_MASK * 2 + 1).toLong()).toInt()
                    chunkInPcm[i] = inRing[idx]
                }
                inProcessedFrames = startFrame + HOP_SAMPLES
            } else if (endOfStreamSignaled && available > 0) {
                val availCount = available.toInt()
                for (i in 0 until availCount * 2) {
                    val idx = ((startFrame * 2 + i) and (RING_MASK * 2 + 1).toLong()).toInt()
                    chunkInPcm[i] = inRing[idx]
                }
                Arrays.fill(chunkInPcm, availCount * 2, CHUNK_SAMPLES * 2, 0.0f)
                inProcessedFrames = inWriteFrames
            } else {
                return@withLock
            }
        }

        val backend = localBackend ?: return
        if (!running || !active || myGen != seekGeneration.get()) return

        processingLock.lock()
        try {
            if (!running || !active || myGen != seekGeneration.get()) return
            val bins = backend.numBins.coerceIn(1, StftEngine.MAX_N_BINS)
            stftEngine.forward(chunkInPcm, chunkStftTensor, bins)
            if (myGen != seekGeneration.get()) return
            val inferenceStart = System.nanoTime()
            val plane = bins * StftEngine.N_FRAMES
            if (!mdx.infer(backend, chunkStftTensor, chunkVocalTensor, 4 * plane, mdxPasses) {
                    !running || myGen != seekGeneration.get()
                }) return
            val inferenceNs = System.nanoTime() - inferenceStart
            if (cleanVocals && !isInstrumental) mdx.clean(chunkStftTensor, chunkVocalTensor, plane)
            val makeCenter = preserveSide
            if (makeCenter && !isInstrumental) {
                System.arraycopy(chunkVocalTensor, 0, chunkStftTensor, 0, 4 * bins * StftEngine.N_FRAMES)
                stftEngine.centerCutTensor(chunkStftTensor, bins)
                stftEngine.inverse(chunkStftTensor, chunkCenterPcm, bins)
            }
            stftEngine.inverse(chunkVocalTensor, chunkVocalPcm, bins)
            if (makeCenter && isInstrumental) {
                for (i in 0 until CHUNK_SAMPLES * 2) {
                    chunkRawVocalPcm[i] = chunkInPcm[i] - chunkVocalPcm[i]
                }
                stftEngine.centerCutPcm(chunkRawVocalPcm, chunkCenterPcm, CHUNK_SAMPLES)
            }
            lock.withLock {
                if (!running || !active || myGen != seekGeneration.get()) return@withLock
                writeStftVocalWithOverlapAdd(chunkVocalPcm, startFrame)
                performance.result(inferenceNs, HOP_SAMPLES, vocalWriteFrames > 0L, clockMs.asLong)
                if (makeCenter && preserveSide) {
                    writeStftCenterWithOverlapAdd(chunkCenterPcm, startFrame)
                }
                workCond.signalAll()
            }
        } catch (t: Throwable) {
            failGeneration(myGen, t)
        } finally {
            processingLock.unlock()
        }
        paceWorker(myGen, ECO_TARGET_CUSHION_FRAMES.toLong())
    }

    private fun paceWorker(generation: Long, target: Long) {
        lock.withLock {
            while (running && active && ecoMode && !endOfStreamSignaled &&
                generation == seekGeneration.get() &&
                vocalWriteFrames - vocalReadFrames > target
            ) {
                try {
                    pacingCond.await(200L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    private fun writeVrVocalWithOverlapAdd(
        vocalPcm: FloatArray,
        chunkDestFrame: Long,
        validSamples: Int,
        crossfadeSamples: Int
    ) {
        val targetEnd = chunkDestFrame + validSamples
        val actualEnd = if (endOfStreamSignaled && inProcessedFrames >= inWriteFrames) {
            minOf(inWriteFrames, targetEnd)
        } else targetEnd

        val overlapEnd = if (vocalWriteFrames == 0L) 0 else minOf(crossfadeSamples, validSamples)
        for (i in 0 until validSamples) {
            val idx = (((chunkDestFrame + i) * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
            val sL = vocalPcm[i * 2].let { if (it.isFinite()) it else 0.0f }
            val sR = vocalPcm[i * 2 + 1].let { if (it.isFinite()) it else 0.0f }
            if (i < overlapEnd) {
                val ramp = VrChunking.crossfadeWeight(i, overlapEnd)
                vocalRing[idx] = (1.0f - ramp) * vocalRing[idx] + ramp * sL
                vocalRing[idx + 1] = (1.0f - ramp) * vocalRing[idx + 1] + ramp * sR
            } else {
                vocalRing[idx] = sL
                vocalRing[idx + 1] = sR
            }
        }
        vocalWriteFrames = maxOf(vocalWriteFrames, actualEnd)
    }

    private fun writeVrCenterWithOverlapAdd(
        centerPcm: FloatArray,
        chunkDestFrame: Long,
        validSamples: Int,
        crossfadeSamples: Int
    ) {
        val targetEnd = chunkDestFrame + validSamples
        val actualEnd = if (endOfStreamSignaled && inProcessedFrames >= inWriteFrames) {
            minOf(inWriteFrames, targetEnd)
        } else targetEnd
        val hasOverlap = centerEndFrame > chunkDestFrame
        val overlap = if (hasOverlap) minOf(crossfadeSamples.toLong(), centerEndFrame - chunkDestFrame).toInt() else 0
        for (i in 0 until validSamples) {
            val idx = (((chunkDestFrame + i) * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
            val sL = centerPcm[2 * i].let { if (it.isFinite()) it else 0.0f }
            val sR = centerPcm[2 * i + 1].let { if (it.isFinite()) it else 0.0f }
            if (i < overlap) {
                val ramp = VrChunking.crossfadeWeight(i, overlap)
                centerRing[idx] = (1.0f - ramp) * centerRing[idx] + ramp * sL
                centerRing[idx + 1] = (1.0f - ramp) * centerRing[idx + 1] + ramp * sR
            } else {
                centerRing[idx] = sL
                centerRing[idx + 1] = sR
            }
        }
        if (!hasOverlap) centerStartFrame = chunkDestFrame
        centerEndFrame = maxOf(centerEndFrame, actualEnd)
    }

    private fun writeStftVocalWithOverlapAdd(vocalPcm: FloatArray, chunkStartFrame: Long) {
        val targetEnd = chunkStartFrame + CHUNK_SAMPLES
        val actualEnd = if (endOfStreamSignaled && inProcessedFrames >= inWriteFrames) {
            minOf(inWriteFrames, targetEnd)
        } else targetEnd
        val overlap = if (vocalWriteFrames == 0L) 0 else CROSSFADE_SAMPLES
        val invCrossfade = 1.0f / CROSSFADE_SAMPLES.toFloat()
        for (i in 0 until CHUNK_SAMPLES) {
            val idx = (((chunkStartFrame + i) * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
            val sL = vocalPcm[i * 2].let { if (it.isFinite()) it else 0.0f }
            val sR = vocalPcm[i * 2 + 1].let { if (it.isFinite()) it else 0.0f }
            if (i < overlap) {
                val ramp = i * invCrossfade
                vocalRing[idx] = (1.0f - ramp) * vocalRing[idx] + ramp * sL
                vocalRing[idx + 1] = (1.0f - ramp) * vocalRing[idx + 1] + ramp * sR
            } else {
                vocalRing[idx] = sL
                vocalRing[idx + 1] = sR
            }
        }
        vocalWriteFrames = actualEnd
    }

    private fun writeStftCenterWithOverlapAdd(centerPcm: FloatArray, chunkStartFrame: Long) {
        val targetEnd = chunkStartFrame + CHUNK_SAMPLES
        val actualEnd = if (endOfStreamSignaled && inProcessedFrames >= inWriteFrames) {
            minOf(inWriteFrames, targetEnd)
        } else targetEnd
        val hasOverlap = centerEndFrame > chunkStartFrame
        val overlap = if (hasOverlap) minOf(CROSSFADE_SAMPLES.toLong(), centerEndFrame - chunkStartFrame).toInt() else 0
        for (i in 0 until CHUNK_SAMPLES) {
            val idx = (((chunkStartFrame + i) * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
            val sL = centerPcm[2 * i].let { if (it.isFinite()) it else 0.0f }
            val sR = centerPcm[2 * i + 1].let { if (it.isFinite()) it else 0.0f }
            val ramp = if (i < overlap) i.toFloat() / CROSSFADE_SAMPLES else 1.0f
            centerRing[idx] = (1.0f - ramp) * centerRing[idx] + ramp * sL
            centerRing[idx + 1] = (1.0f - ramp) * centerRing[idx + 1] + ramp * sR
        }
        if (!hasOverlap) centerStartFrame = chunkStartFrame
        centerEndFrame = actualEnd
    }

    fun release() {
        lock.withLock {
            if (!running) return
            running = false
            active = false
            seekGeneration.incrementAndGet()
            workCond.signalAll()
            pacingCond.signalAll()
        }
        // Never join native inference from the playback, UI or plugin lifecycle lock.
    }
}
