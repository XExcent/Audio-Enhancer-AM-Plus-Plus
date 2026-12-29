package com.excent.audioenhancer;

import com.excent.audioenhancer.host.PlaybackAndLyricsHostTargets;
import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginObservation;
import dev.amenhancer.plugin.api.PluginObserver;
import dev.amenhancer.plugin.api.PluginRegistration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Shared read-only ExoMediaPlayer format/state observer used by PlaybackNotifications and
 * MenuIntegration fallback badges, supporting both newer and older Apple Music ExoPlayer signatures.
 */
final class PlaybackObserver implements AutoCloseable {
    private static final String EXO_MEDIA_PLAYER = "com.apple.android.music.playback.player.ExoMediaPlayer";
    private static final String EXO_FORMAT = "com.google.android.exoplayer2.Format";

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
        PlaybackAndLyricsHostTargets.ExoPlaybackTarget target = PlaybackAndLyricsHostTargets.exoPlayback(
                runtime.getHostClassLoader(), EXO_MEDIA_PLAYER, EXO_FORMAT);

        class Dispatcher {
            void dispatch(Object owner, boolean periodReset) throws Exception {
                if (closed || owner == null) return;
                long qid = target.readQueueId(owner);
                int pbState = target.readPlaybackState(owner);
                boolean ready = target.readPlayWhenReady(owner);
                Object f;
                PlayerState st = state(owner);
                synchronized (st) {
                    f = st.formats.get(qid);
                    if (f == null) {
                        f = target.readCurrentTrackFormat(owner);
                    }
                }
                FormatSnapshot snap = null;
                if (f != null) {
                    snap = new FormatSnapshot(
                            target.readFormatMime(f),
                            target.readFormatCodecs(f),
                            target.readFormatSampleRate(f),
                            target.readFormatBitDepth(f),
                            target.readFormatBitrate(f));
                }
                listener.onState(owner, qid, pbState, ready, snap, periodReset);
            }
        }
        Dispatcher dispatcher = new Dispatcher();
        PluginHooks registry = runtime.getHooks();
        final boolean hasPeriodArg = target.hasPeriodArg();

        hooks.add(target.observeFormatChanged(registry, new PluginObserver() {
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
                        long live = target.readQueueId(owner);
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

        observeOptional(registry, target, "onPlayerStateChanged", new Class<?>[]{boolean.class, int.class},
                (owner, args) -> dispatcher.dispatch(owner, false));
        observeOptional(registry, target, "onIsPlayingChanged", new Class<?>[]{boolean.class},
                (owner, args) -> dispatcher.dispatch(owner, false));
        observeOptional(registry, target, "onRenderedAudioFirstFrame", new Class<?>[0],
                (owner, args) -> dispatcher.dispatch(owner, false));
        observeOptional(registry, target, "onPositionDiscontinuity", new Class<?>[]{int.class},
                (owner, args) -> dispatcher.dispatch(owner, args.length > 0 && Integer.valueOf(0).equals(args[0])));
    }

    private interface EventCall {
        void handle(Object owner, Object[] args) throws Exception;
    }

    private void observeOptional(
            PluginHooks registry,
            PlaybackAndLyricsHostTargets.ExoPlaybackTarget target,
            String name,
            Class<?>[] params,
            EventCall handler) {
        PluginRegistration reg = target.observeOptionalMethod(registry, name, params, new PluginObserver() {
            @Override public void after(PluginObservation call) {
                if (closed) return;
                try {
                    Object owner = call.getReceiver();
                    if (owner != null) handler.handle(owner, call.getArguments());
                } catch (Throwable error) {
                    runtime.log(logPrefix + "监听播放状态失败", error);
                }
            }
        });
        if (reg != null) hooks.add(reg);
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
}
