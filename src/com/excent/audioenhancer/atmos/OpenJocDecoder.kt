package com.excent.audioenhancer.atmos

import java.io.Closeable
import java.nio.ByteBuffer

/**
 * JNI bindings to `libopenjoc_jni.so`.
 *
 * Native method names are bound by symbol name (`Java_com_excent_audioenhancer_atmos_OpenJocNative_*`)
 * and must stay verbatim; proguard-rules.pro keeps them out of R8 renaming.
 * The library is loaded by absolute path from AtmosRuntimeManager.
 */
internal object OpenJocNative {
    @JvmStatic external fun nativeAbiVersion(): Int

    @JvmStatic external fun nativeCreate(
        renderMode: Int,
        hrtfPreset: Int,
        lfePolicy: Int,
        dialnormMode: Int,
        downmix: Int,
        validationProfile: Int,
        virtualLayout: String?,
    ): Long

    @JvmStatic external fun nativeDestroy(handle: Long)

    /**
     * `data` must be direct and hold exactly one chunk: the native side reads
     * the whole buffer (`[address, address + capacity)`), ignoring position and limit.
     */
    @JvmStatic external fun nativeSendChunk(handle: Long, data: ByteBuffer, ptsSamples: Long, flags: Int): Int

    /** Copies one interleaved float32 frame into `out`; returns an [OpenJocDecoder] status code. */
    @JvmStatic external fun nativeReceiveFrame(handle: Long, out: ByteBuffer?, info: LongArray?): Int

    @JvmStatic external fun nativeDrain(handle: Long): Int
    @JvmStatic external fun nativeFlush(handle: Long): Int
    @JvmStatic external fun nativeReset(handle: Long): Int
    @JvmStatic external fun nativeLastError(handle: Long): String?
    @JvmStatic external fun nativeOutputInfo(handle: Long, info: LongArray): Int
    @JvmStatic external fun nativeConfigDescriptor(handle: Long): String?
    @JvmStatic external fun nativeInspectionJson(handle: Long): String?
}

/** A failed OpenJOC call; the caller logs it and falls back to native playback. */
internal class OpenJocException(message: String) : RuntimeException(message)

internal data class OpenJocRenderConfig(
    val renderMode: Int = OpenJocDecoder.RENDER_BINAURAL,
    val hrtfPreset: Int = OpenJocDecoder.HRTF_SADIE_D1_KU100,
    val lfeDualMono: Boolean = false,
    val dialnormMode: Int = OpenJocDecoder.DIALNORM_DEFAULT,
    val downmix: Int = OpenJocDecoder.DOWNMIX_AUTO,
    val validationProfile: Int = OpenJocDecoder.VALIDATION_AUTO,
    val virtualLayout: String? = null,
)

internal data class OpenJocOutputInfo(
    val sampleFormat: Int,
    val sampleRate: Int,
    val channelCount: Int,
    val latencySamples: Int,
)

internal class OpenJocFrame(
    val sampleCount: Int,
    val ptsSamples: Long,
    val sampleRate: Int,
    val channelCount: Int,
)

/**
 * Kotlin wrapper around one `openjoc_stream_decoder`.
 *
 * Not thread safe: a decoder is driven by exactly one thread. Every call maps
 * the C status code to either a normal result or [OpenJocException]; nothing
 * here catches the exception, the pipeline decides what a failure means.
 */
internal class OpenJocDecoder private constructor(
    val config: OpenJocRenderConfig,
    private val handle: Long,
) : Closeable {
    private val frameInfo = LongArray(8)

    @Volatile
    private var closed = false

    override fun close() {
        if (closed) return
        closed = true
        try {
            OpenJocNative.nativeDestroy(handle)
        } catch (_: Throwable) {
            // The library is gone or was never fully usable; nothing left to release.
        }
    }

    /**
     * Submits an arbitrary chunk of the E-AC-3 JOC elementary stream and returns
     * true when frames are waiting to be received.
     *
     * [ptsSamples] is the 1/48000 sample position of the first complete access
     * unit in the chunk, or [OpenJocDecoder.NO_PTS]. The first chunk after
     * create or [reset] must start on a sync-frame boundary and should carry its
     * PTS; a segment that starts untimed cannot acquire a timestamp later.
     */
    fun sendChunk(data: ByteBuffer, ptsSamples: Long = NO_PTS, flags: Int = 0): Boolean {
        require(data.isDirect) { "OpenJOC input must be a direct ByteBuffer" }
        check(!closed) { "decoder is closed" }
        if (!data.hasRemaining()) return false
        // The native side reads [address, address + capacity), so hand it a view of exactly [position, limit).
        val chunk = if (data.position() == 0 && data.limit() == data.capacity()) data else data.slice()
        return when (val status = OpenJocNative.nativeSendChunk(handle, chunk, ptsSamples, flags)) {
            STATUS_FRAME_AVAILABLE, STATUS_OUTPUT_PENDING -> true
            STATUS_OK, STATUS_NEED_MORE_INPUT -> false
            else -> throw OpenJocException(failure("send_chunk", status))
        }
    }

    /**
     * Returns the next interleaved float32 frame copied into [out], or null when
     * nothing is pending. Failures (including a stream that is not JOC) throw.
     */
    fun receiveFrame(out: ByteBuffer): OpenJocFrame? {
        check(!closed) { "decoder is closed" }
        require(out.isDirect && !out.isReadOnly) { "OpenJOC output must be writable and direct" }
        val target = if (out.remaining() == out.capacity()) out else out.slice()
        val status = OpenJocNative.nativeReceiveFrame(handle, target, frameInfo)
        if (status != STATUS_FRAME_AVAILABLE) {
            if (status == STATUS_NEED_MORE_INPUT || status == STATUS_END_OF_STREAM) return null
            throw OpenJocException(failure("receive_frame", status))
        }
        if (frameInfo[4] != 1L) throw OpenJocException("需要交错浮点 PCM")
        return OpenJocFrame(
            sampleCount = frameInfo[0].toInt(),
            ptsSamples = frameInfo[1],
            sampleRate = frameInfo[2].toInt(),
            channelCount = frameInfo[3].toInt(),
        )
    }

    /**
     * Signals end of input. Returns true while frames are still waiting: call
     * [receiveFrame] until it returns null, then call drain again. False means
     * the stream is fully drained (OpenJOC reports pending frames on this call
     * instead of OK).
     */
    fun drain(): Boolean {
        check(!closed) { "decoder is closed" }
        return when (val status = OpenJocNative.nativeDrain(handle)) {
            STATUS_FRAME_AVAILABLE, STATUS_OUTPUT_PENDING -> true
            STATUS_OK, STATUS_END_OF_STREAM -> false
            else -> throw OpenJocException(failure("drain", status))
        }
    }

    /** Seek or track boundary: clears queues, delay lines and the timestamp anchor. */
    fun reset() {
        check(!closed) { "decoder is closed" }
        val status = OpenJocNative.nativeReset(handle)
        if (status != STATUS_OK) throw OpenJocException(failure("reset", status))
    }

    private fun failure(operation: String, status: Int): String = when (status) {
        STATUS_NOT_JOC -> "输入不是 E-AC-3 JOC 流 (NOT_JOC)"
        STATUS_REQUIRE_RESET -> "解码器需要复位 (REQUIRE_RESET): ${lastError()}"
        else -> "$operation 返回 $status: ${lastError()}"
    }

    fun outputInfo(): OpenJocOutputInfo? {
        check(!closed) { "decoder is closed" }
        val info = LongArray(8)
        if (OpenJocNative.nativeOutputInfo(handle, info) != STATUS_OK) return null
        return OpenJocOutputInfo(
            sampleFormat = info[0].toInt(),
            sampleRate = info[1].toInt(),
            channelCount = info[2].toInt(),
            latencySamples = info[3].toInt(),
        )
    }

    fun lastError(): String? = if (closed) null else OpenJocNative.nativeLastError(handle)

    fun configDescriptor(): String? = if (closed) null else OpenJocNative.nativeConfigDescriptor(handle)

    /** Live inspection JSON (profile, coverage, object binding state). */
    fun inspectionJson(): String? = if (closed) null else OpenJocNative.nativeInspectionJson(handle)

    companion object {
        const val RENDER_SPEAKER = 0
        const val RENDER_STEREO = 1
        const val RENDER_BINAURAL = 2

        const val HRTF_SADIE_D1_KU100 = 0
        const val HRTF_SADIE_D2_KEMAR = 1

        const val LFE_EXCLUDE = 0
        const val LFE_EQUAL_POWER_DUAL_MONO = 1

        const val DIALNORM_DEFAULT = 0
        const val DOWNMIX_AUTO = 0
        const val VALIDATION_AUTO = 0

        const val FLAG_DISCONTINUITY = 1
        const val FLAG_PREROLL = 2

        const val STATUS_OK = 0
        const val STATUS_NEED_MORE_INPUT = 1
        const val STATUS_FRAME_AVAILABLE = 2
        const val STATUS_END_OF_STREAM = 3
        const val STATUS_OUTPUT_PENDING = 4
        const val STATUS_UNSUPPORTED = 5
        const val STATUS_INVALID_ARGUMENT = 6
        const val STATUS_DECODE_ERROR = 7
        const val STATUS_RENDER_ERROR = 8
        const val STATUS_FORMAT_CHANGED = 9
        const val STATUS_REQUIRE_RESET = 10
        const val STATUS_NOT_JOC = 11
        const val STATUS_OUT_OF_MEMORY = 12
        const val STATUS_EXTERNAL_ERROR = 13

        /** OPENJOC_NO_PTS. */
        const val NO_PTS = Long.MIN_VALUE

        /** E-AC-3 sync frame at 48 kHz: 1536 samples, 32 ms. */
        const val SAMPLES_PER_FRAME = 1536
        const val SAMPLE_RATE = 48000

        /** Major in the high 16 bits, minor in the low 16 bits, as packed by the C ABI. */
        @JvmStatic
        fun abiVersion(): Pair<Int, Int> {
            val packed = OpenJocNative.nativeAbiVersion()
            return (packed ushr 16) to (packed and 0xFFFF)
        }

        @JvmStatic
        fun create(config: OpenJocRenderConfig = OpenJocRenderConfig()): OpenJocDecoder {
            val handle = OpenJocNative.nativeCreate(
                renderMode = config.renderMode,
                hrtfPreset = config.hrtfPreset,
                lfePolicy = if (config.lfeDualMono) LFE_EQUAL_POWER_DUAL_MONO else LFE_EXCLUDE,
                dialnormMode = config.dialnormMode,
                downmix = config.downmix,
                validationProfile = config.validationProfile,
                virtualLayout = config.virtualLayout,
            )
            if (handle == 0L) throw OpenJocException("无法创建 OpenJOC 解码器（配置被拒绝）")
            return OpenJocDecoder(config, handle)
        }
    }
}
