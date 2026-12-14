/*
 * Real-time ExoPlayer AudioProcessor bridge ported from Sing for Android
 * (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Extended for AM++ AudioEnhancer with independent vocal & accompaniment volumes,
 * non-intrusive reflection caching, and strict stereo-only safety passthrough (2026-12-09).
 */
package com.excent.audioenhancer

import android.util.Log
import org.francasio.sing.audio.PcmOutput
import org.francasio.sing.audio.StftEngine
import org.francasio.sing.audio.backend.InferenceBackend
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap

/**
 * Bridges ExoPlayer's `VocalsAudioProcessor` PCM lifecycle (`queueInput`, `queueEndOfStream`,
 * `getOutput`, `isEnded`, `onFlush`/`onReset`) to [SingSeparationEngine].
 */
class SingAudioProcessor {
    companion object {
        private const val TAG = "AM++_Sing_Processor"
        private const val OWNER_HANDOFF_IDLE_MS = 450L
        private val methodCache = ConcurrentHashMap<String, Method>()
        private val fieldCache = ConcurrentHashMap<String, Field>()

        private fun findMethod(clazz: Class<*>, name: String, vararg params: Class<*>): Method {
            val key = "${clazz.name}#$name(${params.joinToString(",") { it.name }})"
            return methodCache.computeIfAbsent(key) {
                var c: Class<*>? = clazz
                while (c != null) {
                    try {
                        return@computeIfAbsent c.getDeclaredMethod(name, *params).apply { isAccessible = true }
                    } catch (_: NoSuchMethodException) {
                        c = c.superclass
                    }
                }
                throw NoSuchMethodException("Method $key not found")
            }
        }

        private fun findField(clazz: Class<*>, name: String): Field {
            val key = "${clazz.name}#$name"
            return fieldCache.computeIfAbsent(key) {
                var c: Class<*>? = clazz
                while (c != null) {
                    try {
                        return@computeIfAbsent c.getDeclaredField(name).apply { isAccessible = true }
                    } catch (_: NoSuchFieldException) {
                        c = c.superclass
                    }
                }
                throw NoSuchFieldException("Field $key not found")
            }
        }

        @JvmStatic
        fun passThrough(processorObj: Any, inputBuffer: ByteBuffer) {
            if (!inputBuffer.hasRemaining()) return
            try {
                val outputBytes = inputBuffer.remaining()
                val replaceMethod = findMethod(processorObj.javaClass, "replaceOutputBuffer", Int::class.javaPrimitiveType!!)
                val outputBuf = replaceMethod.invoke(processorObj, outputBytes) as ByteBuffer
                outputBuf.clear()
                PcmOutput.copy(inputBuffer, outputBuf)
                inputBuffer.position(inputBuffer.limit())
                outputBuf.position(outputBytes)
                outputBuf.flip()
            } catch (t: Throwable) {
                Log.e(TAG, "Error in passThrough: ${t.message}", t)
                inputBuffer.position(inputBuffer.limit())
            }
        }
    }

    @Volatile var vocalVolume: Float = SingConfig.DEFAULT_VOCAL_VOLUME
    @Volatile var accompanimentVolume: Float = SingConfig.DEFAULT_ACCOMPANIMENT_VOLUME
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
            if (!value && was) {
                activeOwnerRef = null
                activeOwnerLastFeedMs = 0L
                aiEngine?.deactivate()
                downResampler?.reset()
                upResampler?.reset()
            }
        }

    @Volatile
    var isEngineReady: Boolean = false
        private set

    @Volatile
    private var aiEngine: SingSeparationEngine? = null

    @Volatile
    private var released = false

    private var smoothedVocal: Float = SingConfig.DEFAULT_VOCAL_VOLUME
    private var smoothedAccompaniment: Float = SingConfig.DEFAULT_ACCOMPANIMENT_VOLUME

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
    private var sourceEnded = false
    private var outputResamplerDrained = false
    private var activeOwnerRef: WeakReference<Any>? = null
    private var activeOwnerLastFeedMs: Long = 0L

    @Volatile var totalProcessedFrames: Long = 0L
        private set
    @Volatile var activePathLabel: String = "未接管"
        private set

    fun interface OutputBufferAllocator {
        fun allocate(byteCount: Int): ByteBuffer
    }

    val bufferedCushionMs: Long
        get() = aiEngine?.let { engine ->
            val cushion = engine.cushionFrames
            val rate = engine.modelSampleRate.toLong()
            if (cushion > 0L && rate > 0L) (cushion * 1000L) / rate else 0L
        } ?: 0L

    val activeProviderName: String
        get() = aiEngine?.providerName ?: "未加载"

    val activeProviderShort: String
        get() = aiEngine?.shortProviderName ?: "未加载"

    val needsBurst: Boolean
        get() = isEnabled && (aiEngine?.needsBurst == true)

    @Synchronized
    fun attachBackend(backend: InferenceBackend) {
        if (released) return
        val existing = aiEngine
        if (existing != null && existing.usesBackend(backend)) {
            existing.preserveSide = preserveSide
            existing.ecoMode = ecoMode
            isEngineReady = true
            return
        }
        isEngineReady = false
        if (existing == null) {
            val created = SingSeparationEngine(backend)
            created.preserveSide = preserveSide
            created.ecoMode = ecoMode
            aiEngine = created
        } else {
            existing.updateBackend(backend)
            existing.preserveSide = preserveSide
            existing.ecoMode = ecoMode
        }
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
        val inactiveOrEnded = engine != null && (!engine.active || engine.isEndOfStream)
        val canHandoff = current == null || inactiveOrEnded || (nowMs - activeOwnerLastFeedMs) >= OWNER_HANDOFF_IDLE_MS
        if (!canHandoff) return false
        if (current != null && engine?.active == true) {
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

    @Synchronized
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
        val produced = if (sampleRate == targetRate) {
            engine.popAndBlend(outFloats, framesModel, smoothedVocal, smoothedAccompaniment)
        } else {
            configureResampling(sampleRate, targetRate)
            val popped = engine.popAndBlend(resampledOutFloats, framesModel, smoothedVocal, smoothedAccompaniment)
            upResampler!!.resample(resampledOutFloats, popped, outFloats)
        }
        return writePcmOutput(allocator, produced, encoding)
    }

    private fun allocatorForHostProcessor(processorObj: Any): OutputBufferAllocator {
        val replaceMethod = findMethod(processorObj.javaClass, "replaceOutputBuffer", Int::class.javaPrimitiveType!!)
        return OutputBufferAllocator { bytes ->
            replaceMethod.invoke(processorObj, bytes) as ByteBuffer
        }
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
        if (!inputBuffer.hasRemaining()) return
        try {
            val singActive = isEnabled
            val engine = aiEngine
            val bytesPerSample = PcmOutput.bytesPerSample(encoding)
            val invalidFormat = channelCount != 2 || sampleRate !in 8000..384000 || bytesPerSample <= 0
            if (!singActive || engine == null || !isEngineReady || invalidFormat || !tryAcquireStreamOwner(owner)) {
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
            val frameCount = inputBuffer.remaining() / (channelCount * bytesPerSample)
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
                engine.awaitProgress(20)
                val out = allocator.allocate(0)
                out.position(0)
                out.flip()
                return
            }

            val totalSamples = frameCount * channelCount
            ensureCapacity(maxOf(65536, totalSamples * 8))

            val targetVocal = SingConfig.clampGain(vocalVolume)
            val targetInst = SingConfig.clampGain(accompanimentVolume)
            if (smoothRamp) {
                smoothedVocal += 0.12f * (targetVocal - smoothedVocal)
                smoothedAccompaniment += 0.12f * (targetInst - smoothedAccompaniment)
            } else {
                smoothedVocal = targetVocal
                smoothedAccompaniment = targetInst
            }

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
            writeAvailableOutput(allocator, engine, sampleRate, encoding, framesModel)
        } catch (t: Throwable) {
            Log.e(TAG, "Error in processDirect, falling back to passthrough: ${t.message}", t)
            val outBytes = inputBuffer.remaining()
            val out = allocator.allocate(outBytes)
            out.clear()
            PcmOutput.copy(inputBuffer, out)
            inputBuffer.position(inputBuffer.limit())
            out.position(outBytes)
            out.flip()
        }
    }

    @Synchronized
    fun drainPendingDirect(
        sampleRate: Int,
        channelCount: Int,
        encoding: Int,
        allocator: OutputBufferAllocator
    ): Boolean {
        val engine = aiEngine ?: return false
        if (!isEnabled || !engine.active || !engine.isEndOfStream) return false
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
    fun processQueueInput(processorObj: Any, inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        try {
            val singActive = isEnabled
            val engine = aiEngine
            if (!singActive || engine == null || !isEngineReady) {
                if (engine?.active == true) {
                    engine.deactivate()
                    downResampler?.reset()
                    upResampler?.reset()
                }
                passThrough(processorObj, inputBuffer)
                try {
                    findField(processorObj.javaClass, "mode").setInt(processorObj, 0)
                } catch (_: Throwable) {}
                return
            }

            val inputFormat = findField(processorObj.javaClass, "inputAudioFormat").get(processorObj)
                ?: run {
                    passThrough(processorObj, inputBuffer)
                    return
                }
            val encoding = findField(inputFormat.javaClass, "encoding").getInt(inputFormat)
            val channelCount = findField(inputFormat.javaClass, "channelCount").getInt(inputFormat)
            val sampleRate = findField(inputFormat.javaClass, "sampleRate").getInt(inputFormat)
            val bytesPerSample = PcmOutput.bytesPerSample(encoding)

            // Strictly stereo-only safety guard: never run stereo separation on Atmos/multichannel PCM!
            if (channelCount != 2 || sampleRate !in 8000..384000 || bytesPerSample <= 0) {
                if (isCurrentOwner(processorObj)) {
                    engine.deactivate()
                    resetResampling()
                }
                passThrough(processorObj, inputBuffer)
                return
            }
            if (!tryAcquireStreamOwner(processorObj)) {
                passThrough(processorObj, inputBuffer)
                return
            }
            if (!engine.active) {
                engine.activate()
                resetResampling()
            }

            val frameCount = inputBuffer.remaining() / (channelCount * bytesPerSample)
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

            val allocator = allocatorForHostProcessor(processorObj)
            if (!engine.canAcceptInput(framesToAdd)) {
                if (writeAvailableOutput(allocator, engine, sampleRate, encoding, framesToAdd) > 0) return
                engine.awaitProgress(20)
                val outputBuf = allocator.allocate(0)
                outputBuf.position(0)
                outputBuf.flip()
                return
            }

            val totalSamples = frameCount * channelCount
            ensureCapacity(maxOf(65536, totalSamples * 8))

            val targetVocal = SingConfig.clampGain(vocalVolume)
            val targetInst = SingConfig.clampGain(accompanimentVolume)
            if (smoothRamp) {
                smoothedVocal += 0.12f * (targetVocal - smoothedVocal)
                smoothedAccompaniment += 0.12f * (targetInst - smoothedAccompaniment)
            } else {
                smoothedVocal = targetVocal
                smoothedAccompaniment = targetInst
            }

            PcmOutput.readToFloat(inputBuffer, inFloats, totalSamples, encoding)
            sourceFrames += frameCount
            totalProcessedFrames += frameCount
            activePathLabel = "VocalsAudioProcessor"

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
            writeAvailableOutput(allocator, engine, sampleRate, encoding, framesModel)
            setProcessorVisualFields(processorObj, smoothedVocal, 1)
        } catch (t: Throwable) {
            Log.e(TAG, "Error in processQueueInput, falling back to passthrough: ${t.message}", t)
            passThrough(processorObj, inputBuffer)
        }
    }

    private fun setProcessorVisualFields(processorObj: Any, level: Float, mode: Int) {
        try {
            findField(processorObj.javaClass, "level").setFloat(processorObj, level)
            findField(processorObj.javaClass, "mode").setInt(processorObj, mode)
        } catch (_: Throwable) {}
    }

    @Synchronized
    fun reset() {
        activeOwnerRef = null
        activeOwnerLastFeedMs = 0L
        aiEngine?.reset()
        resetResampling()
        Arrays.fill(inFloats, 0.0f)
        Arrays.fill(outFloats, 0.0f)
        Arrays.fill(resampledInFloats, 0.0f)
        Arrays.fill(resampledOutFloats, 0.0f)
        smoothedVocal = SingConfig.clampGain(vocalVolume)
        smoothedAccompaniment = SingConfig.clampGain(accompanimentVolume)
    }

    @Synchronized
    fun onEndOfStream() {
        if (sourceEnded) return
        sourceEnded = true
        val engine = aiEngine
        if (isEnabled && engine?.active == true && currentSampleRate != engine.modelSampleRate) {
            val tail = downResampler?.finish(resampledInFloats) ?: 0
            if (tail > 0) engine.pushInput(resampledInFloats, tail)
        }
        engine?.onEndOfStream()
    }

    @Synchronized
    fun isEnded(): Boolean {
        val engine = aiEngine ?: return true
        if (!isEnabled || !engine.active) return true
        return engine.isEnded() && (upResampler == null || outputResamplerDrained)
    }

    fun maybeBurstDecode(rendererObj: Any) {
        val engine = aiEngine ?: return
        if (!isEnabled || !engine.needsBurst) return
        try {
            val consumeOut = findMethod(rendererObj.javaClass, "consumeDecoderOutputBuffers")
            val consumeIn = findMethod(rendererObj.javaClass, "consumeFromInputStream")
            var burst = 0
            while (burst < 32 && engine.needsBurst) {
                val hasOut = consumeOut.invoke(rendererObj) as? Boolean ?: false
                consumeIn.invoke(rendererObj)
                if (!hasOut) break
                burst++
            }
        } catch (_: Throwable) {}
    }

    @Synchronized
    fun drainPendingOutput(processorObj: Any): ByteBuffer? {
        val engine = aiEngine ?: return null
        if (!isEnabled || !engine.active || !engine.isEndOfStream) return null
        val inputFormat = try {
            findField(processorObj.javaClass, "inputAudioFormat").get(processorObj) ?: return null
        } catch (_: Throwable) {
            return null
        }
        val channelCount = findField(inputFormat.javaClass, "channelCount").getInt(inputFormat)
        val sampleRate = findField(inputFormat.javaClass, "sampleRate").getInt(inputFormat)
        val encoding = findField(inputFormat.javaClass, "encoding").getInt(inputFormat)
        if (channelCount != 2) return null

        val allocator = allocatorForHostProcessor(processorObj)
        val availableModel = engine.availableVocalFrames
        val written = if (availableModel > 0L) {
            writeAvailableOutput(allocator, engine, sampleRate, encoding, minOf(2048L, availableModel).toInt())
        } else if (engine.isEnded() && sampleRate != engine.modelSampleRate && !outputResamplerDrained) {
            val tail = upResampler?.finish(outFloats) ?: 0
            outputResamplerDrained = true
            writePcmOutput(allocator, tail, encoding)
        } else 0
        return if (written > 0) {
            try {
                findField(processorObj.javaClass, "outputBuffer").get(processorObj) as? ByteBuffer
            } catch (_: Throwable) {
                null
            }
        } else null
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
