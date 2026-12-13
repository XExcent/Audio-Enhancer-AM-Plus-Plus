package com.excent.audioenhancer.atmos

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/** The sink consumes its stereo frames synchronously. The array is reused. */
internal fun interface AtmosSink {
    fun write(samples: FloatArray, frames: Int)
}

/**
 * One streaming decoder per audition. No network, file cache or Android dependency.
 *
 * [holdFrames] is the decoded audio held back before the sink sees any of it, so that the
 * decoder never runs further ahead than that. For a source that is still arriving it has to
 * be small: what is held back is audio the listener does not get while the source is short.
 */
internal class AtmosPipeline @JvmOverloads constructor(private val config: AtmosConfig, private val holdFrames: Int = HELD_FRAMES) {
    fun render(input: InputStream, cancel: AtomicBoolean, sink: AtmosSink): Long {
        val packet = ByteArray(8192)
        val compressed = ByteBuffer.allocateDirect(packet.size)
        val frame = ByteBuffer.allocateDirect(1536 * 8).order(ByteOrder.nativeOrder())
        val floats = frame.asFloatBuffer()
        val output = FloatArray(1536 * 2)
        val queue = AtmosRingBuffer(holdFrames + 1536)
        val shaper = PcmShaper(PcmShaper.dbToGain(config.outputGainDb))
        var written = 0L

        fun emit() {
            val count = queue.read(output, 0, 1536)
            shaper.process(output, 0, count * 2)
            sink.write(output, count)
            written += count
        }

        OpenJocDecoder.create(config.toRenderConfig()).use { decoder ->
            fun pull(): Boolean {
                var advanced = false
                while (!cancel.get()) {
                    val info = decoder.receiveFrame(frame) ?: break
                    check(info.sampleRate == 48000 && info.channelCount == 2 && info.sampleCount in 1..1536) {
                        "仅支持 48 kHz 双声道渲染输出"
                    }
                    floats.rewind()
                    check(queue.write(floats, info.sampleCount) == info.sampleCount)
                    advanced = true
                    if (queue.storedFrames >= holdFrames) emit()
                }
                return advanced
            }

            var anchor = 0L
            while (!cancel.get()) {
                val size = try {
                    input.read(packet)
                } catch (short: SourceShort) {
                    // The source fell short: what is decoded is all there is to hear for now.
                    while (!cancel.get() && queue.storedFrames > 0) emit()
                    throw short
                }
                if (size < 0) break
                check(size > 0) { "无法读取音轨" }
                compressed.clear()
                compressed.put(packet, 0, size)
                compressed.flip()
                decoder.sendChunk(compressed, anchor)
                anchor = OpenJocDecoder.NO_PTS
                pull()
            }
            while (!cancel.get() && decoder.drain()) {
                check(pull() || cancel.get()) { "解码器未能排空尾帧" }
            }
            while (!cancel.get() && queue.storedFrames > 0) emit()
        }
        check(cancel.get() || written > 0) { "未发现可播放的 JOC 音频" }
        return written
    }

    companion object {
        /** Half a second: the decoder stays that far ahead of what is heard, and no further. */
        const val HELD_FRAMES = 24_000

        /** One block, for a source that is still arriving: nothing decoded is kept from the listener. */
        const val STREAM_HELD_FRAMES = OpenJocDecoder.SAMPLES_PER_FRAME
    }
}
