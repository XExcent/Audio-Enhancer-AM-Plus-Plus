package com.excent.audioenhancer

import org.francasio.sing.audio.PcmOutput
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Dynamic ExoPlayer `com.google.android.exoplayer2.audio.AudioProcessor` proxy backed by
 * [SingAudioProcessor].
 *
 * Why this exists:
 * AM++ loads plugins asynchronously on `ampp-plugin-onload` AFTER Apple Music has often already
 * constructed `ExoMediaPlayer` / `SVAudioRendererV2` / `DefaultAudioSink` with
 * `VocalsAudioProcessor == null`. By injecting this standards-compliant `AudioProcessor` proxy
 * directly into `DefaultAudioSink` (including its live `Configuration.availableAudioProcessors`
 * array), real-time vocal separation works reliably even when Apple Music never created a native
 * `VocalsAudioProcessor`, while yielding automatically if a native `VocalsAudioProcessor` is
 * already active to guarantee zero double processing.
 */
internal class SingProxyAudioProcessor(
    processor: SingAudioProcessor,
    private val audioProcessorInterface: Class<*>,
    private val audioFormatClass: Class<*>,
    @Volatile private var isNativeVocalsActive: () -> Boolean
) : InvocationHandler {

    // A configured sink can outlive the module. Leave it a transparent pass-through
    // until its next setup, without retaining the old controller or inference engine.
    @Volatile private var processor: SingAudioProcessor? = processor
    fun detach() {
        processor = null
        isNativeVocalsActive = { true }
    }

    companion object {
        fun retired(value: Any?): Boolean {
            if (value == null || !Proxy.isProxyClass(value.javaClass)) return false
            val handler = Proxy.getInvocationHandler(value) as? SingProxyAudioProcessor ?: return false
            return handler.processor == null
        }
    }

    private val emptyBuffer: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())
    private val notSetFormat: Any = audioFormatClass.getField("NOT_SET").get(null)!!
    private val formatSampleRateField: Field = audioFormatClass.getField("sampleRate")
    private val formatChannelCountField: Field = audioFormatClass.getField("channelCount")
    private val formatEncodingField: Field = audioFormatClass.getField("encoding")
    private val formatCtor: Constructor<*>? = try {
        audioFormatClass.getConstructor(
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!
        )
    } catch (_: Throwable) {
        null
    }

    @Volatile private var configuredSampleRate: Int = -1
    @Volatile private var configuredChannelCount: Int = -1
    @Volatile private var configuredEncoding: Int = -1
    @Volatile private var inputEnded: Boolean = false

    private var backingBuffer: ByteBuffer = emptyBuffer
    private var outputBuffer: ByteBuffer = emptyBuffer

    private val allocator = SingAudioProcessor.OutputBufferAllocator { count ->
        if (count <= 0) {
            outputBuffer = emptyBuffer
            emptyBuffer
        } else {
            if (backingBuffer.capacity() < count) {
                backingBuffer = ByteBuffer.allocateDirect(count).order(ByteOrder.nativeOrder())
            } else {
                backingBuffer.clear()
            }
            outputBuffer = backingBuffer
            backingBuffer
        }
    }

    val proxyInstance: Any = Proxy.newProxyInstance(
        audioProcessorInterface.classLoader,
        arrayOf(audioProcessorInterface),
        this
    )

    fun configureRaw(sampleRate: Int, channelCount: Int, encoding: Int): Boolean {
        if (channelCount == 2 && sampleRate in 8000..384000 && PcmOutput.isSupportedEncoding(encoding)) {
            configuredSampleRate = sampleRate
            configuredChannelCount = channelCount
            configuredEncoding = encoding
            return true
        }
        configuredSampleRate = -1
        configuredChannelCount = -1
        configuredEncoding = -1
        return false
    }

    fun isConfiguredStereo(): Boolean =
        configuredChannelCount == 2 &&
            configuredSampleRate in 8000..384000 &&
            PcmOutput.isSupportedEncoding(configuredEncoding)

    fun isActiveNow(): Boolean =
        processor?.isEnabled == true && !isNativeVocalsActive() && isConfiguredStereo()

    fun createAudioFormat(sampleRate: Int, channelCount: Int, encoding: Int): Any? {
        return try {
            formatCtor?.newInstance(sampleRate, channelCount, encoding)
        } catch (_: Throwable) {
            null
        }
    }

    override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
        return when (method.name) {
            "configure" -> {
                val fmt = args?.firstOrNull()
                if (fmt == null) {
                    configuredSampleRate = -1
                    configuredChannelCount = -1
                    configuredEncoding = -1
                    notSetFormat
                } else {
                    val sr = formatSampleRateField.getInt(fmt)
                    val ch = formatChannelCountField.getInt(fmt)
                    val enc = formatEncodingField.getInt(fmt)
                    if (configureRaw(sr, ch, enc)) fmt else notSetFormat
                }
            }
            "isActive" -> isActiveNow()
            "queueInput" -> {
                val buf = args?.firstOrNull() as? ByteBuffer ?: return null
                if (!buf.hasRemaining()) return null
                if (!isActiveNow()) {
                    val bytes = buf.remaining()
                    val out = allocator.allocate(bytes)
                    out.clear()
                    PcmOutput.copy(buf, out)
                    buf.position(buf.limit())
                    out.position(bytes)
                    out.flip()
                    return null
                }
                processor?.processDirect(
                    inputBuffer = buf,
                    sampleRate = configuredSampleRate,
                    channelCount = configuredChannelCount,
                    encoding = configuredEncoding,
                    allocator = allocator,
                    owner = proxy
                )
                null
            }
            "queueEndOfStream" -> {
                inputEnded = true
                if (isActiveNow() && processor?.isCurrentOwner(proxy) == true) {
                    processor?.onEndOfStream()
                }
                null
            }
            "getOutput" -> {
                if (isActiveNow() && !outputBuffer.hasRemaining() && processor?.isCurrentOwner(proxy) == true) {
                    processor?.drainPendingDirect(
                        sampleRate = configuredSampleRate,
                        channelCount = configuredChannelCount,
                        encoding = configuredEncoding,
                        allocator = allocator
                    )
                }
                val out = outputBuffer
                outputBuffer = emptyBuffer
                out
            }
            "isEnded" -> {
                if (!inputEnded) {
                    false
                } else if (!isActiveNow() || processor?.isCurrentOwner(proxy) != true) {
                    !outputBuffer.hasRemaining()
                } else {
                    !outputBuffer.hasRemaining() && processor?.isEnded() != false
                }
            }
            "flush" -> {
                outputBuffer = emptyBuffer
                inputEnded = false
                if (isActiveNow()) {
                    processor?.resetForOwner(proxy)
                }
                null
            }
            "reset" -> {
                outputBuffer = emptyBuffer
                backingBuffer = emptyBuffer
                inputEnded = false
                configuredSampleRate = -1
                configuredChannelCount = -1
                configuredEncoding = -1
                if (processor?.isEnabled == true && !isNativeVocalsActive()) {
                    processor?.resetForOwner(proxy)
                }
                null
            }
            "hashCode" -> System.identityHashCode(this)
            "equals" -> proxy === args?.firstOrNull()
            "toString" -> "SingProxyAudioProcessor(active=${isActiveNow()}, sr=$configuredSampleRate, ch=$configuredChannelCount, enc=$configuredEncoding)"
            else -> null
        }
    }
}
