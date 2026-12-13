package com.excent.audioenhancer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.excent.audioenhancer.atmos.PlaybackSafety
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

internal object AtmosHeadphonePolicy {
    fun accepts(type: Int): Boolean = when (type) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID -> true
        else -> false
    }
}

/**
 * Owned by the audio worker. Focus and route callbacks only signal cancellation.
 *
 * A local [preview] requests the audio focus and starts the output itself. A takeover
 * follows the host player, which already holds the focus: it starts on [resume] only,
 * after the host has been muted.
 */
internal class AtmosOutput(
    private val context: Context,
    private val headphonesOnly: Boolean,
    private val cancel: AtomicBoolean,
    private val interruptPlayback: () -> Unit,
    private val preview: Boolean = true,
    /** A bound local file starts itself, but Apple Music already owns the focus. */
    private val hostFocus: Boolean = false,
    /**
     * Audio the output keeps queued beyond what is heard, in ms. The engine that is the clock
     * of a stream needs about a second of it: that is what the listener has when the line stalls.
     */
    private val bufferMs: Int = 200,
    /** A takeover stops writing while the host is paused: a paused track does not drain its queue. */
    private val holding: () -> Boolean = { false },
) : BoundOutput, AutoCloseable {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .apply {
            if (Build.VERSION.SDK_INT >= 32) setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
        }.build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes)
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener({ change -> if (change < 0) interruptPlayback() }, main)
        .build()
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) interruptPlayback()
        }
    }
    private val bytes = ByteBuffer.allocateDirect(1536 * 8).order(ByteOrder.nativeOrder())
    private val floats = bytes.asFloatBuffer()
    /** Created by the audio thread, paused and resumed by the takeover controller. */
    @Volatile
    private var track: AudioTrack? = null
    private var registered = false
    private var focused = false
    private var submitted = 0L
    private var silenceFrames = 0L
    private var volume = 1f
    private var routeConfirmed = false
    private var routeDeadline = 0L

    /** True while the output is meant to be audible. */
    @Volatile
    private var playing = false

    private fun start(): AudioTrack {
        val devices = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        check(!headphonesOnly || devices.any { AtmosHeadphonePolicy.accepts(it.type) }) { "请先连接耳机" }
        val mask = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_FLOAT
        val minimum = AudioTrack.getMinBufferSize(48000, mask, encoding)
        check(minimum > 0) { "设备不支持 48 kHz 浮点 PCM" }
        val output = AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder().setEncoding(encoding).setSampleRate(48000).setChannelMask(mask).build())
            .setBufferSizeInBytes(maxOf(minimum.toLong(), 48_000L * 8 * bufferMs / 1000L).toInt())
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        track = output
        check(output.state == AudioTrack.STATE_INITIALIZED) { "音频输出初始化失败" }
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(noisy, filter, Context.RECEIVER_NOT_EXPORTED)
        else context.registerReceiver(noisy, filter)
        registered = true
        if (preview && !hostFocus) {
            focused = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            check(focused) { "无法取得音频焦点" }
        }
        check(!cancel.get())
        if (!preview) return output
        // Some outputs do not report an active route until the first write.
        if (headphonesOnly) {
            val silence = ByteBuffer.allocateDirect(output.bufferSizeInFrames * 8)
            val primed = output.write(silence, silence.remaining(), AudioTrack.WRITE_NON_BLOCKING)
            check(primed > 0) { "无法初始化耳机输出" }
            submitted = primed / 8L
            silenceFrames = submitted
        }
        resume()
        while (!cancel.get() && !checkRoute()) Thread.sleep(5)
        return output
    }

    /** Never consult getRoutedDevice on a paused track. Remain muted until a live route is known. */
    @Synchronized
    fun checkRoute(): Boolean {
        val output = track ?: return false
        if (!playing || !headphonesOnly) return true
        val accepted = output.routedDevice?.let { AtmosHeadphonePolicy.accepts(it.type) }
        when (PlaybackSafety.route(true, playing, accepted, routeConfirmed || SystemClock.elapsedRealtime() >= routeDeadline)) {
            PlaybackSafety.Route.ALLOW -> if (!routeConfirmed && !cancel.get()) {
                check(output.setVolume(volume) == AudioTrack.SUCCESS) { "无法设置耳机音量" }
                routeConfirmed = true
            }
            PlaybackSafety.Route.WAIT -> return false
            PlaybackSafety.Route.REJECT -> {
                pause()
                interruptPlayback()
                error("当前输出未路由到耳机")
            }
            PlaybackSafety.Route.PRELOAD -> Unit
        }
        return true
    }

    override fun write(samples: FloatArray, frames: Int) {
        if (cancel.get()) return
        val output = track ?: start()
        bytes.clear()
        floats.rewind()
        floats.put(samples, 0, frames * 2)
        bytes.limit(frames * 8)
        val deadline = SystemClock.elapsedRealtime() + 2000
        while (!cancel.get() && bytes.hasRemaining()) {
            if (holding()) return
            checkRoute()
            val count = output.write(bytes, bytes.remaining(), AudioTrack.WRITE_NON_BLOCKING)
            check(count >= 0) { "音频写入失败（$count）" }
            submitted += count / 8L
            if (count == 0) {
                check(SystemClock.elapsedRealtime() < deadline) { "音频输出超时" }
                Thread.sleep(4)
            }
        }
    }

    override fun drained(): Boolean {
        checkRoute()
        return playedFrames() >= submitted
    }

    /** Keeps the queued frames; they play on from where they stopped once [resume] is called. */
    @Synchronized
    override fun pause() {
        playing = false
        runCatching { track?.takeIf { it.playState == AudioTrack.PLAYSTATE_PLAYING }?.pause() }
    }

    /** Starts or continues the output. */
    @Synchronized
    override fun resume() {
        val output = track ?: return
        if (playing || cancel.get()) return
        routeConfirmed = !headphonesOnly
        routeDeadline = SystemClock.elapsedRealtime() + 500
        check(output.setVolume(if (routeConfirmed) volume else 0f) == AudioTrack.SUCCESS) { "无法设置输出音量" }
        output.play()
        playing = true
        check(output.playState == AudioTrack.PLAYSTATE_PLAYING) { "音频输出未能启动" }
    }

    @Synchronized
    override fun setVolume(volume: Float) {
        this.volume = volume
        if (playing && routeConfirmed) track?.setVolume(volume)
    }

    override fun mediaFrames(): Long = (playedFrames().coerceAtMost(submitted) - silenceFrames).coerceAtLeast(0L)

    /** True when the last write stopped short, so the output holds a partial frame. */
    val hasPending: Boolean get() = bytes.hasRemaining()

    /** Frames handed to the output so far. */
    fun writtenFrames(): Long = submitted

    /** Frames the device has played so far. */
    fun playedFrames(): Long = track?.let { it.playbackHeadPosition.toLong() and 0xffffffffL } ?: 0L

    /** Discards everything still queued after a jump; both frame counters restart from zero. */
    @Synchronized
    override fun flush() {
        val output = track ?: return
        val audible = playing
        pause()
        output.flush()
        submitted = 0
        silenceFrames = 0
        if (audible && !cancel.get()) resume()
    }

    @Synchronized
    override fun close() {
        playing = false
        val output = track
        track = null
        runCatching { output?.pause() }
        runCatching { output?.flush() }
        runCatching { output?.release() }
        if (registered) runCatching { context.unregisterReceiver(noisy) }
        if (focused) runCatching { audio.abandonAudioFocusRequest(focus) }
    }
}
