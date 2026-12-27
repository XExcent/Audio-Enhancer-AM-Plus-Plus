/*
 * ONNX Runtime / QNN HTP / MNN / Native Vi-NNet backend orchestration ported from
 * Sing for Android (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Adapted for AM++ AudioEnhancer v1.2 runtime ABI with explicit NPU->GPU/NNAPI->CPU fallback (2026-12-09).
 */
package com.excent.audioenhancer

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import ai.onnxruntime.providers.NNAPIFlags
import android.annotation.SuppressLint
import android.util.Half
import android.util.Log
import org.francasio.sing.audio.StftEngine
import org.francasio.sing.audio.backend.InferenceBackend
import org.francasio.sing.audio.backend.MnnInferenceBackend
import org.francasio.sing.audio.backend.NativeInferenceBackend
import org.francasio.sing.audio.backend.SingModelSpec
import java.io.File
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.EnumSet

/**
 * Pure-JVM deterministic planner for backend execution provider fallback order.
 */
object SingBackendPlanner {
    enum class ProviderAttempt(val label: String) {
        NATIVE_VINET("Native Vi-NNet (NEON)"),
        MNN_AUTO("MNN Auto (GPU/CPU)"),
        MNN_NPU("MNN NPU"),
        MNN_GPU("MNN GPU (OpenCL/Vulkan)"),
        MNN_NNAPI("MNN NNAPI"),
        MNN_CPU("MNN CPU"),
        QNN_HTP_STRICT("QNN HTP (NPU Strict)"),
        QNN_HTP_PARTITIONED("QNN HTP (NPU Partitioned)"),
        ORT_NNAPI("ONNX NNAPI"),
        ORT_XNNPACK("ONNX CPU (XNNPACK)"),
        ORT_CPU("ONNX CPU (Default)")
    }

    @JvmStatic
    fun planFallbackChain(
        target: SingConfig.HardwareTarget,
        version: SingModelVersion,
        profile: SingDeviceProfile
    ): List<ProviderAttempt> {
        if (version.isVinet) {
            return listOf(ProviderAttempt.NATIVE_VINET)
        }
        if (version.isMnn) {
            return when (target) {
                SingConfig.HardwareTarget.NPU -> listOf(
                    ProviderAttempt.MNN_NPU,
                    ProviderAttempt.MNN_GPU,
                    ProviderAttempt.MNN_CPU
                )
                SingConfig.HardwareTarget.GPU -> listOf(
                    ProviderAttempt.MNN_GPU,
                    ProviderAttempt.MNN_CPU
                )
                SingConfig.HardwareTarget.NNAPI -> listOf(
                    ProviderAttempt.MNN_NNAPI,
                    ProviderAttempt.MNN_CPU
                )
                SingConfig.HardwareTarget.CPU -> listOf(ProviderAttempt.MNN_CPU)
                SingConfig.HardwareTarget.AUTO -> listOf(
                    ProviderAttempt.MNN_AUTO,
                    ProviderAttempt.MNN_GPU,
                    ProviderAttempt.MNN_CPU
                )
            }
        }

        // ONNX model: build safe hardware-to-CPU fallback chain.
        val isFp32 = version.precision.equals("fp32", ignoreCase = true)
        val allowQnn = profile.supportsQnnHtp && (
            target == SingConfig.HardwareTarget.AUTO || target == SingConfig.HardwareTarget.NPU
        )
        val chain = ArrayList<ProviderAttempt>()
        if (allowQnn) {
            chain.add(ProviderAttempt.QNN_HTP_STRICT)
            chain.add(ProviderAttempt.QNN_HTP_PARTITIONED)
        }
        if (target == SingConfig.HardwareTarget.NNAPI ||
            target == SingConfig.HardwareTarget.AUTO ||
            target == SingConfig.HardwareTarget.NPU ||
            target == SingConfig.HardwareTarget.GPU
        ) {
            chain.add(ProviderAttempt.ORT_NNAPI)
        }
        if (isFp32) {
            chain.add(ProviderAttempt.ORT_XNNPACK)
        }
        chain.add(ProviderAttempt.ORT_CPU)
        return chain.distinct()
    }
}

/**
 * ONNX Runtime inference backend supporting STFT (MDX-Net / Kim Inst), VR 3-band,
 * and Time-Domain models with both FP16 and FP32 tensor IO.
 */
@SuppressLint("HalfFloat")
class SingOnnxBackend(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    override val providerName: String,
    override val shortProviderName: String,
    override val modelSpec: SingModelSpec
) : InferenceBackend {

    companion object {
        private const val TAG = "AM++_Sing_ONNX"
    }

    // The only supported ONNX networks in the v1.2 DSP are MDX and VR.
    // Validate provider-reported dimensions before allocating any tensor buffers.
    private val abiValidated = try {
        require(SingModelCatalog.validGeometry(modelSpec) && !modelSpec.isTimeDomain)
        val channels = if (modelSpec.isVrModel) 2L else 4L
        val bins = modelSpec.numBins.toLong()
        val inputFrames = if (modelSpec.isVrModel) 512L else 256L
        val expectedInput = longArrayOf(1L, channels, bins, inputFrames)
        val expectedOutput = longArrayOf(1L, channels, bins, 256L)
        fun matches(info: TensorInfo?, expected: LongArray): Boolean =
            info != null && info.type in setOf(OnnxJavaType.FLOAT, OnnxJavaType.FLOAT16) &&
                info.shape.size == expected.size && info.shape.indices.all { i ->
                    info.shape[i] == expected[i] || info.shape[i] == -1L
                }
        require(session.inputInfo.size == 1 && session.outputInfo.size == 1 &&
            matches(session.inputInfo.values.first().info as? TensorInfo, expectedInput) &&
            matches(session.outputInfo.values.first().info as? TensorInfo, expectedOutput)) {
            "ONNX provider tensor ABI does not match the admitted model"
        }
        true
    } catch (t: Throwable) {
        runCatching { session.close() }
        throw t
    }

    override val numBins: Int = modelSpec.numBins

    private val isInputFp16: Boolean = run {
        val inInfo = session.inputInfo.values.firstOrNull()?.info as? TensorInfo
        inInfo?.type == OnnxJavaType.FLOAT16
    }
    private val isOutputFp16: Boolean = run {
        val outInfo = session.outputInfo.values.firstOrNull()?.info as? TensorInfo
        outInfo?.type == OnnxJavaType.FLOAT16
    }

    private val isVr = modelSpec.isVrModel
    private val stftChannels = if (isVr) 2 else 4
    private val stftFrames = if (isVr) 512 else StftEngine.N_FRAMES
    private val vrNumBins = if (isVr && numBins <= 0) 769 else numBins
    private val floatCount = stftChannels * vrNumBins * stftFrames
    private val stftShape = longArrayOf(1L, stftChannels.toLong(), vrNumBins.toLong(), stftFrames.toLong())
    private val stftShortBufferIn: ShortBuffer? = if (!modelSpec.isTimeDomain && isInputFp16) {
        ByteBuffer.allocateDirect(floatCount * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
    } else null

    // Optional time-domain ONNX state management
    private val inputNames: List<String>
    private val outputNames: List<String>
    private val isAudioInFp16: Boolean
    private val isAudioOutFp16: Boolean
    private val audioShape = longArrayOf(2L, 1L, 1L, modelSpec.blockSize.coerceAtLeast(1).toLong())
    private val inAudioFloatBuffer: FloatBuffer?
    private val inAudioShortBuffer: ShortBuffer?
    private val numStates: Int
    private val stateBuffersA: Array<Buffer>?
    private val stateBuffersB: Array<Buffer>?
    private val stateTensorsA: Array<OnnxTensor>?
    private val stateTensorsB: Array<OnnxTensor>?
    private var pingPong = 0

    init {
        if (modelSpec.isTimeDomain) {
            val audioInName = session.inputNames.find { it == "audio" || !it.contains("in_state") }
                ?: session.inputNames.first()
            val audioOutName = session.outputNames.find { it == "audio_out" || !it.contains("out_state") }
                ?: session.outputNames.first()
            val stateInNames = session.inputNames.filter { it != audioInName && it.contains("in_state") }.sorted()
            val stateOutNames = stateInNames.map { it.replace("__in_state", "__out_state") }
            val mainInFloats = 2 * modelSpec.blockSize.coerceAtLeast(1)

            inputNames = listOf(audioInName) + stateInNames
            outputNames = listOf(audioOutName) + stateOutNames
            isAudioInFp16 = (session.inputInfo[audioInName]?.info as? TensorInfo)?.type == OnnxJavaType.FLOAT16
            isAudioOutFp16 = (session.outputInfo[audioOutName]?.info as? TensorInfo)?.type == OnnxJavaType.FLOAT16

            if (isAudioInFp16) {
                inAudioShortBuffer = ByteBuffer.allocateDirect(mainInFloats * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
                inAudioFloatBuffer = null
            } else {
                inAudioFloatBuffer = ByteBuffer.allocateDirect(mainInFloats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                inAudioShortBuffer = null
            }

            numStates = stateInNames.size
            if (numStates > 0) {
                val shapes = Array(numStates) { i ->
                    (session.inputInfo[stateInNames[i]]?.info as? TensorInfo)?.shape ?: longArrayOf()
                }
                val types = Array(numStates) { i ->
                    (session.inputInfo[stateInNames[i]]?.info as? TensorInfo)?.type ?: OnnxJavaType.FLOAT16
                }
                fun allocBuffers(): Array<Buffer> = Array(numStates) { i ->
                    val elems = shapes[i].fold(1L) { acc, d -> acc * if (d > 0) d else 1L }.toInt()
                    val bytes = elems * if (types[i] == OnnxJavaType.FLOAT16) 2 else 4
                    val bb = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
                    if (types[i] == OnnxJavaType.FLOAT16) bb.asShortBuffer() else bb.asFloatBuffer()
                }
                fun allocTensors(bufs: Array<Buffer>): Array<OnnxTensor> = Array(numStates) { i ->
                    when (val b = bufs[i]) {
                        is ShortBuffer -> OnnxTensor.createTensor(env, b, shapes[i], OnnxJavaType.FLOAT16)
                        is FloatBuffer -> OnnxTensor.createTensor(env, b, shapes[i])
                        else -> error("Unsupported state buffer type")
                    }
                }
                stateBuffersA = allocBuffers()
                stateBuffersB = allocBuffers()
                stateTensorsA = allocTensors(stateBuffersA)
                stateTensorsB = allocTensors(stateBuffersB)
            } else {
                stateBuffersA = null
                stateBuffersB = null
                stateTensorsA = null
                stateTensorsB = null
            }
        } else {
            inputNames = emptyList()
            outputNames = emptyList()
            isAudioInFp16 = false
            isAudioOutFp16 = false
            inAudioFloatBuffer = null
            inAudioShortBuffer = null
            numStates = 0
            stateBuffersA = null
            stateBuffersB = null
            stateTensorsA = null
            stateTensorsB = null
        }
    }

    override fun run(stftInput: FloatArray, vocalOutput: FloatArray) {
        val inputName = session.inputNames.firstOrNull() ?: "input"
        val inputTensor = if (isInputFp16) {
            val sb = stftShortBufferIn
                ?: ByteBuffer.allocateDirect(floatCount * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
            sb.rewind()
            for (i in 0 until floatCount) {
                sb.put(i, Half.toHalf(stftInput[i]))
            }
            sb.rewind()
            OnnxTensor.createTensor(env, sb, stftShape, OnnxJavaType.FLOAT16)
        } else {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(stftInput, 0, floatCount), stftShape)
        }

        try {
            val result = session.run(mapOf(inputName to inputTensor))
            try {
                val outputTensor = result.get(0) as OnnxTensor
                val outCount = if (isVr) {
                    val roiFrames = (stftFrames - 256).coerceAtLeast(256)
                    2 * vrNumBins * roiFrames
                } else {
                    floatCount
                }
                if (isOutputFp16) {
                    val sb = outputTensor.shortBuffer
                    sb.rewind()
                    check(sb.remaining() == outCount) { "ONNX FP16 output shape changed" }
                    for (i in 0 until outCount) {
                        vocalOutput[i] = Half.toFloat(sb.get(i))
                    }
                } else {
                    val fb = outputTensor.floatBuffer
                    fb.rewind()
                    check(fb.remaining() == outCount) { "ONNX FP32 output shape changed" }
                    fb.get(vocalOutput, 0, outCount)
                }
            } finally {
                result.close()
            }
        } finally {
            inputTensor.close()
        }
    }

    override fun runTimeDomain(inPcm: FloatArray, outPcm: FloatArray, frameCount: Int) {
        val blockSize = modelSpec.blockSize
        val toCopy = minOf(frameCount, blockSize)
        val audioTensor = if (isAudioInFp16) {
            val sb = inAudioShortBuffer ?: error("Missing FP16 audio buffer")
            sb.rewind()
            for (i in 0 until toCopy) {
                sb.put(i, Half.toHalf(inPcm[i * 2]))
                sb.put(blockSize + i, Half.toHalf(inPcm[i * 2 + 1]))
            }
            for (i in toCopy until blockSize) {
                sb.put(i, 0.toShort())
                sb.put(blockSize + i, 0.toShort())
            }
            sb.rewind()
            OnnxTensor.createTensor(env, sb, audioShape, OnnxJavaType.FLOAT16)
        } else {
            val fb = inAudioFloatBuffer ?: error("Missing FP32 audio buffer")
            fb.rewind()
            for (i in 0 until toCopy) {
                fb.put(i, inPcm[i * 2])
                fb.put(blockSize + i, inPcm[i * 2 + 1])
            }
            for (i in toCopy until blockSize) {
                fb.put(i, 0.0f)
                fb.put(blockSize + i, 0.0f)
            }
            fb.rewind()
            OnnxTensor.createTensor(env, fb, audioShape)
        }

        val inTensors = if (pingPong == 0) stateTensorsA else stateTensorsB
        val outBuffers = if (pingPong == 0) stateBuffersB else stateBuffersA
        val inputMap = HashMap<String, OnnxTensor>(1 + numStates)
        inputMap[inputNames[0]] = audioTensor
        if (numStates > 0 && inTensors != null) {
            for (i in 0 until numStates) inputMap[inputNames[i + 1]] = inTensors[i]
        }

        try {
            val result = session.run(inputMap)
            try {
                val outOpt = result.get(outputNames[0])
                val outTensor = (if (outOpt.isPresent) outOpt.get() else result.get(0)) as OnnxTensor
                if (isAudioOutFp16) {
                    val sb = outTensor.shortBuffer
                    sb.rewind()
                    for (i in 0 until toCopy) {
                        outPcm[i * 2] = Half.toFloat(sb.get(i))
                        outPcm[i * 2 + 1] = Half.toFloat(sb.get(blockSize + i))
                    }
                } else {
                    val fb = outTensor.floatBuffer
                    fb.rewind()
                    for (i in 0 until toCopy) {
                        outPcm[i * 2] = fb.get(i)
                        outPcm[i * 2 + 1] = fb.get(blockSize + i)
                    }
                }
                if (numStates > 0 && outBuffers != null) {
                    for (i in 0 until numStates) {
                        val opt = result.get(outputNames[i + 1])
                        val st = (if (opt.isPresent) opt.get() else result.get(i + 1)) as OnnxTensor
                        when (val dst = outBuffers[i]) {
                            is ShortBuffer -> {
                                dst.clear()
                                val src = st.shortBuffer
                                src.rewind()
                                dst.put(src)
                                dst.rewind()
                            }
                            is FloatBuffer -> {
                                dst.clear()
                                val src = st.floatBuffer
                                src.rewind()
                                dst.put(src)
                                dst.rewind()
                            }
                        }
                    }
                    pingPong = 1 - pingPong
                }
            } finally {
                result.close()
            }
        } finally {
            audioTensor.close()
        }
    }

    override fun resetStates() {
        if (numStates > 0 && stateBuffersA != null && stateBuffersB != null) {
            for (bufs in listOf(stateBuffersA, stateBuffersB)) {
                for (b in bufs) {
                    when (b) {
                        is ShortBuffer -> {
                            b.clear()
                            while (b.hasRemaining()) b.put(0.toShort())
                            b.rewind()
                        }
                        is FloatBuffer -> {
                            b.clear()
                            while (b.hasRemaining()) b.put(0.0f)
                            b.rewind()
                        }
                    }
                }
            }
            pingPong = 0
        }
    }

    override fun close() {
        stateTensorsA?.forEach { try { it.close() } catch (_: Throwable) {} }
        stateTensorsB?.forEach { try { it.close() } catch (_: Throwable) {} }
        try {
            session.close()
        } catch (t: Throwable) {
            Log.w(TAG, "Error closing ORT session: ${t.message}")
        }
    }
}

/**
 * Instantiates the best available [InferenceBackend] following [SingBackendPlanner.planFallbackChain].
 */
class SingBackendFactory(
    private val runtimeManager: SingRuntimeManager,
    private val profile: SingDeviceProfile
) {
    companion object {
        private const val TAG = "AM++_Sing_Factory"

        @JvmStatic
        fun qnnCacheIdentity(modelHash: String, runtimeIdentity: String, arch: String,
                             mode: String, precision: String, vr: Boolean, threads: Int, htpFp16: Boolean): String {
            val identity = listOf("qnn-ep-v1", modelHash, runtimeIdentity, arch, mode, precision,
                vr.toString(), threads.toString(), htpFp16.toString()).joinToString("|")
            return java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }

    @Volatile
    private var sharedOrtEnv: OrtEnvironment? = null

    @Synchronized
    fun createBackend(
        modelEntry: SingModelEntry,
        version: SingModelVersion,
        modelFile: File,
        config: SingConfig
    ): InferenceBackend {
        require(SingModelCatalog.validResolvedModel(modelEntry, version)) { "Unsupported model DSP ABI" }
        val spec = modelEntry.toModelSpec(version)
        val plan = SingBackendPlanner.planFallbackChain(config.hardwareTarget, version, profile)
        val threads = SingConfig.clampThreads(config.cpuThreads)

        // Backend warm-up must be offline, including after the system clears the cache.
        check(runtimeManager.loadMnnLibrary() && runtimeManager.loadDspLibraries()) { "缺少 DSP 或 MNN 运行库" }
        if (version.isOnnx) {
            if (SingBackendPlanner.ProviderAttempt.QNN_HTP_STRICT in plan) runtimeManager.loadQnnLibraries()
            runtimeManager.loadOnnxLibraries()
        }

        val errors = ArrayList<String>()
        for (attempt in plan) {
            try {
                return when (attempt) {
                    SingBackendPlanner.ProviderAttempt.NATIVE_VINET ->
                        NativeInferenceBackend(modelFile, threads, spec)

                    SingBackendPlanner.ProviderAttempt.MNN_AUTO ->
                        MnnInferenceBackend(modelFile, threads, "AUTO", spec, MnnInferenceBackend.BACKEND_AUTO, config.mnnLowPrecision)
                    SingBackendPlanner.ProviderAttempt.MNN_NPU ->
                        MnnInferenceBackend(modelFile, threads, "NPU", spec, MnnInferenceBackend.BACKEND_NPU, config.mnnLowPrecision)
                    SingBackendPlanner.ProviderAttempt.MNN_GPU ->
                        MnnInferenceBackend(modelFile, threads, "GPU", spec, MnnInferenceBackend.BACKEND_GPU, config.mnnLowPrecision)
                    SingBackendPlanner.ProviderAttempt.MNN_NNAPI ->
                        MnnInferenceBackend(modelFile, threads, "NNAPI", spec, MnnInferenceBackend.BACKEND_NNAPI, config.mnnLowPrecision)
                    SingBackendPlanner.ProviderAttempt.MNN_CPU ->
                        MnnInferenceBackend(modelFile, threads, "CPU", spec, MnnInferenceBackend.BACKEND_CPU, config.mnnLowPrecision)

                    SingBackendPlanner.ProviderAttempt.QNN_HTP_STRICT ->
                        createOnnxQnnBackend(modelFile, spec, threads, strict = true)
                    SingBackendPlanner.ProviderAttempt.QNN_HTP_PARTITIONED ->
                        createOnnxQnnBackend(modelFile, spec, threads, strict = false)
                    SingBackendPlanner.ProviderAttempt.ORT_NNAPI ->
                        createOnnxNnapiBackend(modelFile, spec, threads)
                    SingBackendPlanner.ProviderAttempt.ORT_XNNPACK ->
                        createOnnxXnnpackBackend(modelFile, spec, threads)
                    SingBackendPlanner.ProviderAttempt.ORT_CPU ->
                        createOnnxCpuBackend(modelFile, spec, threads)
                }
            } catch (t: Throwable) {
                val msg = "${attempt.label}: ${t.javaClass.simpleName}: ${t.message}"
                errors.add(msg)
                Log.w(TAG, "Backend attempt failed -> fallback ($msg)")
            }
        }
        throw IllegalStateException("所有推理后端均初始化失败: ${errors.joinToString(" | ")}")
    }

    private fun env(): OrtEnvironment =
        sharedOrtEnv ?: OrtEnvironment.getEnvironment().also { sharedOrtEnv = it }

    private fun createOnnxQnnBackend(
        modelFile: File,
        spec: SingModelSpec,
        threads: Int,
        strict: Boolean
    ): SingOnnxBackend {
        val qnnHtp = File(runtimeManager.qnnDir, "libQnnHtp.so")
        if (!qnnHtp.isFile) {
            throw IllegalStateException("libQnnHtp.so unavailable in ${runtimeManager.qnnDir.absolutePath}")
        }
        val arch = profile.hexagonArch ?: "htp"
        val cacheDir = runtimeManager.qnnCacheDir.apply { mkdirs() }
        val modeTag = if (strict) "strict" else "part"
        val modelHash = SingModelCatalog.computeSha256(modelFile)
        val cacheKey = qnnCacheIdentity(modelHash, runtimeManager.qnnCacheRuntimeIdentity, arch,
            modeTag, spec.precision, spec.isVrModel, threads, profile.supportsHtpFp16)
        val cacheFile = File(cacheDir, "$cacheKey.ctx.onnx")
        // ORT writes this path; reserve only a unique name, not an existing file.
        val tmpCacheFile = File.createTempFile("qnn-", ".onnx", cacheDir).apply { delete() }
        val timeFrames = if (spec.isVrModel) 512L else StftEngine.N_FRAMES.toLong()

        fun buildOptions(contextOutputPath: String?): OrtSession.SessionOptions {
            val opts = OrtSession.SessionOptions()
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setIntraOpNumThreads(threads)
            if (strict) {
                opts.addConfigEntry("session.disable_cpu_ep_fallback", "1")
            }
            if (contextOutputPath != null) {
                opts.addConfigEntry("ep.context_enable", "1")
                opts.addConfigEntry("ep.context_embed_mode", "1")
                opts.addConfigEntry("ep.context_file_path", contextOutputPath)
            }
            try {
                opts.setSymbolicDimensionValue("batch_size", 1L)
                opts.setSymbolicDimensionValue("batch", 1L)
                opts.setSymbolicDimensionValue("time", timeFrames)
            } catch (t: Throwable) {
                Log.w(TAG, "Could not pin symbolic dimensions for QNN: ${t.message}")
            }
            val qnnOpts = LinkedHashMap<String, String>()
            qnnOpts["backend_path"] = qnnHtp.absolutePath
            qnnOpts["htp_performance_mode"] = "burst"
            qnnOpts["htp_graph_finalization_optimization_mode"] = "3"
            if (profile.supportsHtpFp16 && spec.precision.equals("fp16", ignoreCase = true)) {
                qnnOpts["enable_htp_fp16_precision"] = "1"
            }
            opts.addQnn(qnnOpts)
            return opts
        }

        val archLabel = profile.hexagonArch ?: "HTP"
        val modeLabel = if (strict) "Strict" else "Partitioned"

        // Fast path: load precompiled embedded ONNX EP-context wrapper directly if cached.
        if (cacheFile.isFile && cacheFile.length() > 0L) {
            val cachedOpts = buildOptions(contextOutputPath = null)
            try {
                val session = env().createSession(cacheFile.absolutePath, cachedOpts)
                return SingOnnxBackend(
                    env = env(),
                    session = session,
                    providerName = "${spec.precision.uppercase()} via Qualcomm QNN $archLabel ($modeLabel, Cached)",
                    shortProviderName = "QNN $archLabel ($modeLabel)",
                    modelSpec = spec
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Cached QNN EP context unusable, recompiling: ${t.message}")
                cacheFile.delete()
            } finally {
                cachedOpts.close()
            }
        }

        tmpCacheFile.delete()
        val compileOpts = buildOptions(contextOutputPath = tmpCacheFile.absolutePath)
        try {
            val session = env().createSession(modelFile.absolutePath, compileOpts)
            if (tmpCacheFile.isFile && tmpCacheFile.length() > 0L) {
                // Never expose a partly copied compiled context to another controller.
                tmpCacheFile.renameTo(cacheFile)
            }
            return SingOnnxBackend(
                env = env(),
                session = session,
                providerName = "${spec.precision.uppercase()} via Qualcomm QNN $archLabel ($modeLabel)",
                shortProviderName = "QNN $archLabel ($modeLabel)",
                modelSpec = spec
            )
        } finally {
            tmpCacheFile.delete()
            compileOpts.close()
        }
    }

    private fun createOnnxNnapiBackend(
        modelFile: File,
        spec: SingModelSpec,
        threads: Int
    ): SingOnnxBackend {
        val opts = OrtSession.SessionOptions()
        try {
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setIntraOpNumThreads(threads)
            val flags = EnumSet.of(NNAPIFlags.USE_FP16)
            opts.addNnapi(flags)
            val session = env().createSession(modelFile.absolutePath, opts)
            return SingOnnxBackend(
                env = env(),
                session = session,
                providerName = "${spec.precision.uppercase()} via ONNX NNAPI",
                shortProviderName = "ONNX NNAPI",
                modelSpec = spec
            )
        } finally {
            opts.close()
        }
    }

    private fun createOnnxXnnpackBackend(
        modelFile: File,
        spec: SingModelSpec,
        threads: Int
    ): SingOnnxBackend {
        val opts = OrtSession.SessionOptions()
        try {
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setIntraOpNumThreads(threads)
            opts.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
            val session = env().createSession(modelFile.absolutePath, opts)
            return SingOnnxBackend(
                env = env(),
                session = session,
                providerName = "${spec.precision.uppercase()} via ONNX XNNPACK CPU ($threads 线程)",
                shortProviderName = "XNNPACK CPU ($threads 线程)",
                modelSpec = spec
            )
        } finally {
            opts.close()
        }
    }

    private fun createOnnxCpuBackend(
        modelFile: File,
        spec: SingModelSpec,
        threads: Int
    ): SingOnnxBackend {
        val opts = OrtSession.SessionOptions()
        try {
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setIntraOpNumThreads(threads)
            val session = env().createSession(modelFile.absolutePath, opts)
            return SingOnnxBackend(
                env = env(),
                session = session,
                providerName = "${spec.precision.uppercase()} via ONNX CPU ($threads 线程)",
                shortProviderName = "ONNX CPU ($threads 线程)",
                modelSpec = spec
            )
        } finally {
            opts.close()
        }
    }
}
