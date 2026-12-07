package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.function.Supplier;

final class DownloadPolicy implements AutoCloseable {
    private final HookGroup registrations = new HookGroup();
    private final PluginContext runtime;
    private final Supplier<Settings.Route> route;
    DownloadPolicy(PluginContext runtime, Supplier<Settings.Route> route) {
        this.runtime = runtime;
        this.route = route;
    }
    private Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, runtime.getHostClassLoader());
    }
    void install() throws Exception {
        Class<?> selector = type("F8.k");
        Class<?> format = type("com.apple.android.music.playback.player.HlsFormat");
        Method codec = format.getDeclaredMethod("getCodecs");
        Method rate = format.getDeclaredMethod("getSampleRate");
        Method bitrate = format.getDeclaredMethod("getBitrate");
        Method group = format.getDeclaredMethod("getAudioGroupId");
        Class<?> codecs = type("com.apple.android.music.playback.player.AudioCodec");
        // Codec names are supplied by the host, including ALAC and E-AC-3 JOC identifiers.
        String alac = (String) codecs.getField("AUDIO_CODEC_ALAC").get(null);
        String aac = (String) codecs.getField("AUDIO_CODEC_AAC_LC").get(null);
        String he = (String) codecs.getField("AUDIO_CODEC_HE_AAC").get(null);
        String joc = (String) codecs.getField("AUDIO_CODEC_EAC3_JOC").get(null);
        Constructor<?> pair = type("kotlin.Pair").getConstructor(Object.class, Object.class);
        Method choose = selector.getDeclaredMethod("g", int.class, Map.class);
        registrations.add(runtime.getHooks().hook(choose, true, new PluginHook() {
            @Override public void before(PluginCall call) throws Exception {
                Map<?,?> offered = (Map<?,?>)call.getArguments()[1];
                Settings.Route snapshot = route.get();
                for (Mode tier : snapshot.active()) {
                    Object uri = null;
                    int bestRate = -1, bestBitrate = -1;
                    for (Map.Entry<?,?> entry : offered.entrySet()) {
                        Object f = entry.getValue();
                        String c = (String)codec.invoke(f);
                        String audioGroup = (String)group.invoke(f);
                        boolean downmix = audioGroup != null && (audioGroup.contains("downmix") || audioGroup.contains("binaural"));
                        int hz = (int)rate.invoke(f), bps = (int)bitrate.invoke(f);
                        if (!tier.matches(!downmix && (aac.equals(c) || he.equals(c)), alac.equals(c), joc.equals(c), hz, bps)) continue;
                        if (uri == null || hz > bestRate || hz == bestRate && bps > bestBitrate) {
                            uri = entry.getKey();
                            bestRate = hz;
                            bestBitrate = bps;
                        }
                    }
                    if (uri != null) {
                        int variant = Settings.TIERS.indexOf(tier);
                        int[] codes = {3, 2, 1, 0, 4};
                        call.returnResult(pair.newInstance(uri, codes[variant]));
                        return;
                    }
                }
                // The verified caller handles null as STORE_ERROR and finishes this download.
                call.returnResult(null);
            }
        }));
        // Make the native downloader request the HLS master playlist even for efficient AAC.
        Class<?> flavor = type("z8.b");
        Field requested = flavor.getDeclaredField("e");
        requested.setAccessible(true);
        Field hls = type("z8.c").getDeclaredField("a");
        hls.setAccessible(true);
        registrations.add(runtime.getHooks().hook(flavor.getDeclaredConstructor(), true, new PluginHook() {
            @Override public void after(PluginCall call) throws Exception {
                if (call.getThrowable() == null) requested.set(call.getReceiver(), ((String[])hls.get(null)).clone());
            }
        }));
        registrations.add(runtime.getHooks().hook(selector.getDeclaredMethod("f"), true, new PluginHook() {
            @Override public void before(PluginCall call) {
                // The exact candidate and its metadata code are selected by g().
                call.returnResult(3);
            }
        }));
    }
    @Override public void close() { registrations.close(); }
}
