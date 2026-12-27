package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginObservation;
import dev.amenhancer.plugin.api.PluginObserver;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Shared read-only ExoMediaPlayer format/state observer used by PlaybackNotifications and
 * MenuIntegration fallback badges, supporting both newer and older Apple Music ExoPlayer signatures.
 */
final class PlaybackObserver implements AutoCloseable {
    interface Listener {
        void onState(Object player, long queueId, int playbackState, boolean playWhenReady,
                     FormatSnapshot format, boolean periodReset) throws Exception;
    }

    static final class FormatSnapshot {
        final String mime;
        final String codecs;
        final int sampleRate;
        final int bitDepth;
        final int bitrate;

        FormatSnapshot(String mime, String codecs, int sampleRate, int bitDepth, int bitrate) {
            this.mime = mime;
            this.codecs = codecs;
            this.sampleRate = sampleRate;
            this.bitDepth = bitDepth;
            this.bitrate = bitrate;
        }
    }

    private static final class PlayerState {
        final LinkedHashMap<Long, Object> formats = new LinkedHashMap<>();
    }

    private final PluginContext runtime;
    private final String logPrefix;
    private final Listener listener;
    private final HookGroup hooks;
    private final Map<Object, PlayerState> states = Collections.synchronizedMap(new WeakHashMap<>());
    final AudioFormatUtil.AudioCodecs codecs;
    private volatile boolean closed;

    PlaybackObserver(PluginContext runtime, String logPrefix, Listener listener) {
        this.runtime = runtime;
        hooks = new HookGroup(runtime);
        this.logPrefix = logPrefix;
        this.listener = listener;
        this.codecs = AudioFormatUtil.AudioCodecs.load(runtime.getHostClassLoader());
    }

    void install() throws Exception {
        hooks.requireInstallAllowed();
        ClassLoader loader = runtime.getHostClassLoader();
        Class<?> player = Class.forName("com.apple.android.music.playback.player.ExoMediaPlayer", false, loader);
        Class<?> format = Class.forName("com.google.android.exoplayer2.Format", false, loader);
        Field queueField = declaredField(player, "playbackQueueId");
        Field readyField = declaredField(player, "playWhenReady");
        Field stateField = declaredField(player, "playbackState");
        Field currentFormatField = optionalDeclaredField(player, "currentTrackFormat");
        Field rateField = format.getField("sampleRate");
        Field depthField = optionalField(format, "bitDepth");
        Field bitrateField = format.getField("bitrate");
        Field mimeField = format.getField("sampleMimeType");
        Field codecField = format.getField("codecs");

        class Dispatcher {
            void dispatch(Object owner, boolean periodReset) throws Exception {
                if (closed || owner == null) return;
                long qid = queueField.getLong(owner);
                int pbState = stateField.getInt(owner);
                boolean ready = readyField.getBoolean(owner);
                Object f;
                PlayerState st = state(owner);
                synchronized (st) {
                    f = st.formats.get(qid);
                    if (f == null && currentFormatField != null) {
                        f = currentFormatField.get(owner);
                    }
                }
                FormatSnapshot snap = null;
                if (f != null) {
                    snap = new FormatSnapshot(
                            (String) mimeField.get(f),
                            (String) codecField.get(f),
                            rateField.getInt(f),
                            depthField != null ? depthField.getInt(f) : 0,
                            bitrateField.getInt(f));
                }
                listener.onState(owner, qid, pbState, ready, snap, periodReset);
            }
        }
        Dispatcher dispatcher = new Dispatcher();
        PluginHooks registry = runtime.getHooks();

        Method formatChanged = optionalDeclaredMethod(player, "onAudioInputFormatChanged", Object.class, format);
        boolean twoArgs = formatChanged != null;
        if (formatChanged == null) {
            formatChanged = player.getDeclaredMethod("onAudioInputFormatChanged", format);
        }
        final boolean hasPeriodArg = twoArgs;
        hooks.add(registry.observe(formatChanged, new PluginObserver() {
            @Override public void after(PluginObservation call) {
                if (closed) return;
                try {
                    Object owner = call.getReceiver();
                    Object[] args = call.getArguments();
                    Object fmt = hasPeriodArg
                            ? (args.length >= 2 ? args[1] : null)
                            : (args.length >= 1 ? args[0] : null);
                    if (owner == null || fmt == null) return;
                    long queueId = hasPeriodArg && args[0] instanceof Long ? (Long) args[0] : 0L;
                    if (queueId <= 0L) {
                        long live = queueField.getLong(owner);
                        if (live > 0L) queueId = live;
                    }
                    if (queueId < 0L) return;
                    PlayerState st = state(owner);
                    synchronized (st) {
                        st.formats.put(queueId, fmt);
                        while (st.formats.size() > 16) st.formats.remove(st.formats.keySet().iterator().next());
                    }
                    dispatcher.dispatch(owner, false);
                } catch (Throwable error) {
                    runtime.log(logPrefix + "监听解码格式失败", error);
                }
            }
        }));

        observeOptional(registry, player, "onPlayerStateChanged", new Class<?>[]{boolean.class, int.class},
                (owner, args) -> dispatcher.dispatch(owner, false));
        observeOptional(registry, player, "onIsPlayingChanged", new Class<?>[]{boolean.class},
                (owner, args) -> dispatcher.dispatch(owner, false));
        observeOptional(registry, player, "onRenderedAudioFirstFrame", new Class<?>[0],
                (owner, args) -> dispatcher.dispatch(owner, false));
        observeOptional(registry, player, "onPositionDiscontinuity", new Class<?>[]{int.class},
                (owner, args) -> dispatcher.dispatch(owner, args.length > 0 && Integer.valueOf(0).equals(args[0])));
    }

    private interface EventCall {
        void handle(Object owner, Object[] args) throws Exception;
    }

    private void observeOptional(PluginHooks registry, Class<?> player, String name, Class<?>[] params, EventCall handler) {
        Method m = optionalDeclaredMethod(player, name, params);
        if (m == null) return;
        hooks.add(registry.observe(m, new PluginObserver() {
            @Override public void after(PluginObservation call) {
                if (closed) return;
                try {
                    Object owner = call.getReceiver();
                    if (owner != null) handler.handle(owner, call.getArguments());
                } catch (Throwable error) {
                    runtime.log(logPrefix + "监听播放状态失败", error);
                }
            }
        }));
    }

    private PlayerState state(Object player) {
        synchronized (states) {
            return states.computeIfAbsent(player, k -> new PlayerState());
        }
    }

    @Override public void close() {
        closed = true;
        hooks.close();
        states.clear();
    }

    private static Field declaredField(Class<?> owner, String name) throws ReflectiveOperationException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Field optionalDeclaredField(Class<?> owner, String name) {
        try {
            return declaredField(owner, name);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static Field optionalField(Class<?> owner, String name) {
        try {
            return owner.getField(name);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static Method optionalDeclaredMethod(Class<?> owner, String name, Class<?>... params) {
        try {
            return owner.getDeclaredMethod(name, params);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }
}
