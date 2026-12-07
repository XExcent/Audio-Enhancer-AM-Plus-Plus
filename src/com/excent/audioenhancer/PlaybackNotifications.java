package com.excent.audioenhancer;

import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import dev.amenhancer.plugin.api.*;
import java.lang.reflect.*;
import java.util.*;

final class PlaybackNotifications implements AutoCloseable {
    private final HookGroup registrations = new HookGroup();
    private final PluginContext runtime;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Object, State> states = Collections.synchronizedMap(new WeakHashMap<>());
    private volatile boolean closed;
    private static final class State {
        final LinkedHashMap<Long, Object> formats = new LinkedHashMap<>();
        String shown = "";
    }
    PlaybackNotifications(PluginContext runtime) { this.runtime = runtime; }
    private Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, runtime.getHostClassLoader());
    }
    private static Field field(Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
    private State state(Object player) {
        synchronized (states) { return states.computeIfAbsent(player, key -> new State()); }
    }
    void install() throws Exception {
        Class<?> player = type("com.apple.android.music.playback.player.ExoMediaPlayer");
        Class<?> format = type("com.google.android.exoplayer2.Format");
        Field queue = field(player, "playbackQueueId");
        Field ready = field(player, "playWhenReady"), playbackState = field(player, "playbackState");
        Field rate = format.getField("sampleRate"), depth = format.getField("bitDepth"), bitrate = format.getField("bitrate");
        Field mime = format.getField("sampleMimeType"), codec = format.getField("codecs");
        Class<?> codecType = type("com.apple.android.music.playback.player.AudioCodec");
        String alac = (String)codecType.getField("AUDIO_CODEC_ALAC").get(null);
        class Announce {
            void show(Object owner) throws Exception {
                if (!ready.getBoolean(owner) || playbackState.getInt(owner) != 3) return;
                State state = state(owner);
                synchronized (state) {
                    long id = queue.getLong(owner);
                    Object f = state.formats.get(id);
                    if (f == null) return;
                    int hz = rate.getInt(f), bits = depth.getInt(f), bps = bitrate.getInt(f);
                    String label;
                    if ("audio/eac3-joc".equals(mime.get(f))) label = "空间音频 · Dolby Atmos";
                    else if ("audio/alac".equals(mime.get(f)) || alac.equals(codec.get(f))) label = hz > 48000 ? "高解析度无损" : "无损";
                    else if ("audio/mp4a-latm".equals(mime.get(f))) label = bps <= 0 ? "AAC" : bps >= 256000 ? "高质量 AAC" : "高效 AAC";
                    else label = String.valueOf(mime.get(f));
                    String detail = label + (hz > 0 ? " · " + hz + " Hz" : "")
                            + (bits > 0 ? " · " + bits + " bit" : "") + (bps > 0 ? " · " + bps / 1000 + " kb/s" : "");
                    String key = id + "/" + detail;
                    if (key.equals(state.shown)) return;
                    state.shown = key;
                    toast("正在播放：" + detail);
                }
            }
        }
        Announce announce = new Announce();
        registrations.add(runtime.getHooks().observe(player.getDeclaredMethod("onAudioInputFormatChanged", Object.class, format), new PluginObserver() {
            @Override public void after(PluginObservation call) {
                try {
                    Object owner = call.getReceiver();
                    Object[] args = call.getArguments();
                    if (owner == null || args.length < 2 || args[1] == null) return;
                    long queueId = args[0] instanceof Long ? (Long) args[0] : 0L;
                    if (queueId <= 0L) {
                        long live = queue.getLong(owner);
                        if (live > 0L) queueId = live;
                    }
                    if (queueId < 0L) return;
                    State state = state(owner);
                    synchronized (state) {
                        state.formats.put(queueId, args[1]);
                        while (state.formats.size() > 16) state.formats.remove(state.formats.keySet().iterator().next());
                    }
                    announce.show(owner);
                } catch (Throwable error) {
                    runtime.log("音轨提示监听解码格式失败", error);
                }
            }
        }));
        for (Method event : new Method[]{
                player.getDeclaredMethod("onPlayerStateChanged", boolean.class, int.class),
                player.getDeclaredMethod("onIsPlayingChanged", boolean.class),
                player.getDeclaredMethod("onRenderedAudioFirstFrame"),
                player.getDeclaredMethod("onPositionDiscontinuity", int.class)}) {
            registrations.add(runtime.getHooks().observe(event, new PluginObserver() {
                @Override public void after(PluginObservation call) {
                    try {
                        Object owner = call.getReceiver();
                        if (owner == null) return;
                        Object[] args = call.getArguments();
                        if (event.getName().equals("onPositionDiscontinuity")
                                && args.length > 0 && args[0] instanceof Integer && (Integer) args[0] == 0) {
                            State state = state(owner);
                            synchronized (state) { state.shown = ""; }
                        }
                        announce.show(owner);
                    } catch (Throwable error) {
                        runtime.log("音轨提示监听播放状态失败", error);
                    }
                }
            }));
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
        registrations.close();
        main.removeCallbacksAndMessages(null);
        states.clear();
    }
    private void toast(String text) {
        main.post(() -> {
            if (!closed) Toast.makeText(runtime.getApplication(), text, Toast.LENGTH_LONG).show();
        });
    }
}
