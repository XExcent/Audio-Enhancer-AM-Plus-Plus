package com.excent.audioenhancer

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.excent.audioenhancer.atmos.SeekableAudio
import java.io.InputStream
import java.nio.ByteBuffer

/** Exposes only clear E-AC-3 access units from a local, user-selected MP4. */
internal class LocalJocSource(context: Context, uri: Uri) : InputStream(), SeekableAudio {
    override val durationMs: Long
    private val startUs: Long
    private val extractor = MediaExtractor()
    private val packet = ByteBuffer.allocateDirect(65536).apply { limit(0) }
    private var ended = false

    init {
        try {
            extractor.setDataSource(context, uri, null)
            val tracks = (0 until extractor.trackCount).associateWith {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)
            }
            val track = tracks.entries.firstOrNull { it.value == "audio/eac3-joc" }
                ?: tracks.entries.firstOrNull { it.value == "audio/eac3" }
                ?: error("容器中没有可识别的 E-AC-3 JOC 音轨")
            val format = extractor.getTrackFormat(track.key)
            durationMs = if (format.containsKey(MediaFormat.KEY_DURATION))
                (format.getLong(MediaFormat.KEY_DURATION) / 1000).coerceAtLeast(0L) else 0L
            extractor.selectTrack(track.key)
            startUs = extractor.sampleTime.coerceAtLeast(0L)
        } catch (failure: Throwable) {
            extractor.release()
            throw failure
        }
    }

    override fun seekToMs(positionMs: Long): Long {
        extractor.seekTo(startUs + positionMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        packet.limit(0)
        ended = false
        val actualUs = extractor.sampleTime
        check(actualUs >= 0) { "无法定位到目标音频帧" }
        return (actualUs - startUs).coerceAtLeast(0L) / 1000
    }

    override fun read(): Int {
        val single = ByteArray(1)
        return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 255
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!packet.hasRemaining()) {
            if (ended || extractor.sampleTrackIndex < 0) return -1
            check((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED) == 0) {
                "仅支持未加密的本地音轨"
            }
            packet.clear()
            val size = extractor.readSampleData(packet, 0)
            check(size in 1..packet.capacity()) { "音频样本为空或过大" }
            packet.position(0)
            packet.limit(size)
            ended = !extractor.advance()
        }
        val count = minOf(length, packet.remaining())
        packet.get(bytes, offset, count)
        return count
    }

    override fun close() = extractor.release()
}
