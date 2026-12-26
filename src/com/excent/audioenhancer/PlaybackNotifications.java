package com.excent.audioenhancer;

import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import dev.amenhancer.plugin.api.*;
import java.lang.reflect.*;
import java.util.*;

final class PlaybackNotifications implements AutoCloseable {
    private final PluginContext runtime;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Object, String> lastShown = Collections.synchronizedMap(new WeakHashMap<>());
    private PlaybackObserver observer;
    private volatile boolean closed;

    private final SpatialAnnouncements spatial = new SpatialAnnouncements();

    static final class SpatialAnnouncements {
        private String announced;
        private volatile String activeKey;
        private volatile boolean suppress;

        synchronized String update(SpatialBadgeBridge.AeOutboundState ae, SpatialBadgeBridge.ExternalSpatialState se) {
            if (ae.usbExclusive && !(se.ready && se.usbSpatialEnabled)) {
                suppress = false;
                activeKey = null;
                return null;
            }
            String track = ae.trackId.isEmpty() ? se.activeTrackId : ae.trackId;
            boolean active = se.version == 2 && se.activeFor(track);
            boolean resolving = track.equals(se.activeTrackId)
                    && ("RESOLVING".equals(se.phase) || "STARTING".equals(se.phase));
            boolean starting = se.version == 2 && se.ready && (se.canTakeover || resolving) &&
                    (SpatialBadgeBridge.PREFER.equals(ae.policy) || SpatialBadgeBridge.ATMOS.equals(ae.policy))
                    && !se.probed(track, "UNAVAILABLE") && !se.probed(track, "ERROR")
                    && !(track.equals(se.activeTrackId) && "FAILED".equals(se.phase));
            suppress = active || starting;
            activeKey = active && !SpatialBadgeBridge.SING.equals(ae.policy) ? ae.queueId + "/" + track : null;
            if (activeKey == null || activeKey.equals(announced)) return null;
            announced = activeKey;
            return "正在播放：空间音频 · Dolby Atmos · " + se.sampleRateHz + " Hz（SpatialEnhancer）";
        }

        boolean suppressClock() { return suppress; }
    }

    void updateSpatial(SpatialBadgeBridge.AeOutboundState ae, SpatialBadgeBridge.ExternalSpatialState se) {
        String message = spatial.update(ae, se);
        String key = spatial.activeKey;
        if (message != null) main.post(() -> {
            if (!closed && key != null && key.equals(spatial.activeKey))
                Toast.makeText(runtime.getApplication(), message, Toast.LENGTH_LONG).show();
        });
    }

    PlaybackNotifications(PluginContext runtime) { this.runtime = runtime; }

    void install() throws Exception {
        PlaybackObserver obs = new PlaybackObserver(runtime, "音轨提示", (player, queueId, pbState, ready, fmt, reset) -> {
            if (reset) lastShown.remove(player);
            if (!ready || pbState != 3 || fmt == null || spatial.suppressClock()) return;
            String label = AudioFormatUtil.describeToastLabel(null, fmt.mime, fmt.codecs, null, fmt.sampleRate, fmt.bitrate);
            String detail = AudioFormatUtil.formatSpecLine(label, fmt.sampleRate, fmt.bitDepth, fmt.bitrate);
            String key = queueId + "/" + detail;
            synchronized (lastShown) {
                if (key.equals(lastShown.get(player))) return;
                lastShown.put(player, key);
            }
            toast("正在播放：" + detail);
        });
        try {
            obs.install();
            observer = obs;
        } catch (Throwable error) {
            obs.close();
            throw error;
        }
    }

    /** Required playback error feedback belongs to automatic selection, independent of format announcements. */
    static PluginRegistration installStopHandler(PluginContext runtime) throws ReflectiveOperationException {
        ClassLoader loader = runtime.getHostClassLoader();
        Class<?> player = Class.forName("com.apple.android.music.playback.player.ExoMediaPlayer", false, loader);
        Class<?> errorType = Class.forName("com.google.android.exoplayer2.ExoPlaybackException", false, loader);
        Method stop = player.getDeclaredMethod("stop");
        Handler main = new Handler(Looper.getMainLooper());
        return runtime.getHooks().hook(player.getDeclaredMethod("onPlayerError", errorType), false, new PluginHook() {
            @Override public void before(PluginCall call) {
                try {
                    Object[] args = call.getArguments();
                    if (args.length < 1 || !(args[0] instanceof Throwable)) return;
                    Throwable error = (Throwable) args[0];
                    for (int i = 0; error != null && i < 16; i++, error = error.getCause()) {
                        if (error instanceof NoTrackException) {
                            stop.invoke(call.getReceiver());
                            call.returnResult(null);
                            main.post(() -> Toast.makeText(runtime.getApplication(), "无可选择的音轨，已停止播放", Toast.LENGTH_LONG).show());
                            return;
                        }
                    }
                } catch (Throwable failure) {
                    runtime.log("处理无可选音轨停止失败", failure);
                }
            }
        });
    }

    @Override public void close() {
        closed = true;
        if (observer != null) {
            observer.close();
            observer = null;
        }
        main.removeCallbacksAndMessages(null);
        lastShown.clear();
    }

    private void toast(String text) {
        main.post(() -> {
            if (!closed && !spatial.suppressClock()) Toast.makeText(runtime.getApplication(), text, Toast.LENGTH_LONG).show();
        });
    }
}
