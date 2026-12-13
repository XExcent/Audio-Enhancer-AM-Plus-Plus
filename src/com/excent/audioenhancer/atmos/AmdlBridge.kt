package com.excent.audioenhancer.atmos

import java.io.IOException
import java.nio.ByteBuffer

/**
 * JNI bindings to `libamdl_jni.so` (Widevine license exchange and sample
 * decryption derived from Kyant0/AMDL). Native method names are bound by
 * symbol name and must stay verbatim.
 *
 * Nothing here throws: a failed call yields 0 or null and records a reason
 * that [nativeLastError] returns once.
 */
internal object AmdlNative {
    @JvmStatic external fun nativeCreateCdm(): Long
    @JvmStatic external fun nativeReleaseCdm(handle: Long)
    @JvmStatic external fun nativeCreateLicenseRequest(cdm: Long, pssh: ByteArray): Long
    @JvmStatic external fun nativeReleaseLicenseRequest(request: Long)
    @JvmStatic external fun nativeGetChallenge(request: Long): ByteArray?
    @JvmStatic external fun nativeGetContentKey(request: Long, license: ByteArray): ByteArray?
    @JvmStatic external fun nativeDecryptTrack(key: ByteArray, data: ByteArray): Long
    @JvmStatic external fun nativeTakePayload(track: Long): ByteArray?
    @JvmStatic external fun nativeTakeSizes(track: Long): IntArray?
    @JvmStatic external fun nativeReleaseTrack(track: Long)
    @JvmStatic external fun nativeLastError(): String?

    /** Opens a decryptor that is fed while its asset arrives; see [AmdlBridge.openStream]. */
    @JvmStatic external fun nativeOpenTrackStream(key: ByteArray): Long
    @JvmStatic external fun nativeFeedTrackStream(stream: Long, data: ByteArray, offset: Int, length: Int): Int
    @JvmStatic external fun nativeFinishTrackStream(stream: Long): Boolean
    @JvmStatic external fun nativeTakeStreamPayload(stream: Long): ByteArray?
    @JvmStatic external fun nativeTakeStreamSizes(stream: Long): IntArray?
    @JvmStatic external fun nativeReleaseTrackStream(stream: Long)
}

internal class AtmosNativeException(message: String) : IOException(message)

/**
 * Decrypted audio track: the concatenated MP4 samples (normally one E-AC-3 JOC
 * sync frame each) plus the byte size of every sample.
 */
internal class AtmosTrack internal constructor(
    val payload: ByteArray,
    val frameSizes: IntArray,
) : AtmosSource {
    /** Byte offset of every sample inside [payload]. */
    val frameOffsets: LongArray = LongArray(frameSizes.size)

    /** Index of the first 1536-sample E-AC-3 sync frame carried by each sample. */
    private val syncFrameStarts: LongArray = LongArray(frameSizes.size)

    /** Total number of 1536-sample sync frames in the track. */
    val syncFrameCount: Long

    /**
     * Fraction of samples that start with an E-AC-3 syncword and whose size is a
     * whole number of sync frames. Decryption is unauthenticated (AES-CTR), so a
     * wrong key yields garbage instead of an error; this tells garbage from audio.
     */
    val validFrameRatio: Float

    override val frameCount: Int get() = frameSizes.size

    override val complete: Boolean get() = true

    override val failure: Throwable? get() = null

    override val looksLikeEc3: Boolean get() = frameCount > 0 && validFrameRatio >= LOOKS_LIKE_EC3

    override val durationSamples: Long get() = syncFrameCount * OpenJocDecoder.SAMPLES_PER_FRAME

    override val durationMs: Long get() = durationSamples * 1000L / OpenJocDecoder.SAMPLE_RATE

    init {
        var offset = 0L
        var syncFrames = 0L
        var valid = 0
        for (index in frameSizes.indices) {
            val size = frameSizes[index]
            require(size >= 0) { "样本大小为负" }
            frameOffsets[index] = offset
            syncFrameStarts[index] = syncFrames
            syncFrames += Ec3Frames.countIn(payload, offset.toInt(), size)
            if (Ec3Frames.isFrameStart(payload, offset.toInt(), size)) valid++
            offset += size
        }
        require(offset == payload.size.toLong()) { "样本总长与数据长度不一致" }
        syncFrameCount = syncFrames
        validFrameRatio = if (frameSizes.isEmpty()) 0f else valid.toFloat() / frameSizes.size
    }

    /** Index of the sample that carries the 1536-sample grid frame containing [sample], or -1 for an empty track. */
    override fun frameIndexForSample(sample: Long): Int = Ec3Frames.indexAt(syncFrameStarts, frameSizes.size, sample)

    /** PTS (1/48000 samples) of the first sync frame of sample [index]. */
    override fun samplePts(index: Int): Long = syncFrameStarts[index] * OpenJocDecoder.SAMPLES_PER_FRAME

    override fun copyFrame(index: Int, dst: ByteBuffer): Int {
        dst.put(payload, frameOffsets[index].toInt(), frameSizes[index])
        return frameSizes[index]
    }

    override fun awaitFrame(index: Int, timeoutMs: Long): AtmosAwait =
        if (index < frameCount) AtmosAwait.READY else AtmosAwait.ENDED

    override fun toString() =
        "AtmosTrack(samples=$frameCount, syncFrames=$syncFrameCount, bytes=${payload.size})"

    private companion object {
        const val LOOKS_LIKE_EC3 = 0.95f
    }
}

internal object AmdlBridge {
    @JvmStatic
    @Throws(AtmosNativeException::class)
    fun createCdm(): Long {
        val cdm = AmdlNative.nativeCreateCdm()
        if (cdm == 0L) throw AtmosNativeException("Widevine CDM 创建失败: ${reason()}")
        return cdm
    }

    /** Builds a Widevine license request for [pssh] and returns its (challenge, request) pair. */
    @JvmStatic
    @Throws(AtmosNativeException::class)
    fun licenseChallenge(cdm: Long, pssh: ByteArray): Pair<ByteArray, Long> {
        require(pssh.isNotEmpty()) { "PSSH 为空" }
        val request = AmdlNative.nativeCreateLicenseRequest(cdm, pssh)
        if (request == 0L) throw AtmosNativeException("许可请求创建失败: ${reason()}")
        val challenge = try {
            AmdlNative.nativeGetChallenge(request)
        } catch (failure: Throwable) {
            AmdlNative.nativeReleaseLicenseRequest(request)
            throw failure
        }
        if (challenge == null) {
            AmdlNative.nativeReleaseLicenseRequest(request)
            throw AtmosNativeException("无法取得许可挑战: ${reason()}")
        }
        return challenge to request
    }

    /** [request] stays valid: release it with [releaseLicenseRequest] once done with it. */
    @JvmStatic
    @Throws(AtmosNativeException::class)
    fun contentKey(request: Long, license: ByteArray): ByteArray {
        require(license.isNotEmpty()) { "许可响应为空" }
        return AmdlNative.nativeGetContentKey(request, license)
            ?: throw AtmosNativeException("许可响应中没有内容密钥: ${reason()}")
    }

    @JvmStatic
    fun releaseLicenseRequest(request: Long) {
        if (request != 0L) AmdlNative.nativeReleaseLicenseRequest(request)
    }

    @JvmStatic
    fun releaseCdm(cdm: Long) {
        if (cdm != 0L) AmdlNative.nativeReleaseCdm(cdm)
    }

    /** Decrypts a whole asset; the key and the encrypted bytes are wiped afterwards. */
    @JvmStatic
    @Throws(AtmosNativeException::class)
    fun decryptTrack(contentKey: ByteArray, encrypted: ByteArray): AtmosTrack {
        val track = try {
            AmdlNative.nativeDecryptTrack(contentKey, encrypted)
        } finally {
            contentKey.fill(0)
        }
        if (track == 0L) throw AtmosNativeException("解密失败: ${reason()}")
        try {
            val payload = AmdlNative.nativeTakePayload(track)
                ?: throw AtmosNativeException("解密结果为空: ${reason()}")
            val sizes = AmdlNative.nativeTakeSizes(track)
                ?: throw AtmosNativeException("样本表为空: ${reason()}")
            if (sizes.isEmpty()) throw AtmosNativeException("资产中没有音频样本")
            return AtmosTrack(payload, sizes)
        } finally {
            AmdlNative.nativeReleaseTrack(track)
        }
    }

    /**
     * Decrypts an asset while it is received. [contentKey] is copied and wiped here;
     * the copy stays with the native decryptor until the stream is closed.
     */
    @JvmStatic
    @Throws(AtmosNativeException::class)
    fun openStream(contentKey: ByteArray): AtmosStreamDecryptor {
        val handle = try {
            AmdlNative.nativeOpenTrackStream(contentKey.copyOf())
        } finally {
            contentKey.fill(0)
        }
        if (handle == 0L) throw AtmosNativeException("解密器创建失败: ${reason()}")
        return NativeStreamDecryptor(handle)
    }

    private fun reason(): String = AmdlNative.nativeLastError() ?: "未知原因"
}

/** [AtmosStreamDecryptor] over `libamdl_jni.so`: one native stream per asset. */
internal class NativeStreamDecryptor internal constructor(private var handle: Long) : AtmosStreamDecryptor {
    override fun feed(data: ByteArray, offset: Int, length: Int) {
        val own = live()
        if (length > 0 && AmdlNative.nativeFeedTrackStream(own, data, offset, length) < 0) {
            throw AtmosNativeException("解密失败: ${reason()}")
        }
    }

    override fun finish() {
        if (!AmdlNative.nativeFinishTrackStream(live())) {
            throw AtmosNativeException("音轨数据不完整: ${reason()}")
        }
    }

    override fun take(): DecryptedSamples {
        val own = live()
        val payload = AmdlNative.nativeTakeStreamPayload(own)
            ?: throw AtmosNativeException("解密结果为空: ${reason()}")
        val sizes = AmdlNative.nativeTakeStreamSizes(own)
            ?: throw AtmosNativeException("样本表为空: ${reason()}")
        return if (sizes.isEmpty()) DecryptedSamples.EMPTY else DecryptedSamples(payload, sizes)
    }

    override fun close() {
        val own = handle
        handle = 0L
        if (own != 0L) AmdlNative.nativeReleaseTrackStream(own)
    }

    private fun live(): Long {
        check(handle != 0L) { "解密器已释放" }
        return handle
    }

    private fun reason(): String = AmdlNative.nativeLastError() ?: "未知原因"
}
