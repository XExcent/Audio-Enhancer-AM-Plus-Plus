package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

final class DownloadPolicy implements AutoCloseable {
    private static final String[] HLS_FLAVOR = {"HLS"};
    private final HookGroup registrations = new HookGroup();
    private final PluginContext runtime;
    private final HostResolver resolver;
    private final Supplier<Settings.Route> route;
    private final BooleanSupplier nativeDolbySupported;

    DownloadPolicy(PluginContext runtime, Supplier<Settings.Route> route) {
        this(runtime, new HostResolver(runtime), route, () -> true);
    }

    DownloadPolicy(PluginContext runtime, HostResolver resolver, Supplier<Settings.Route> route) {
        this(runtime, resolver, route, () -> true);
    }

    DownloadPolicy(
            PluginContext runtime,
            HostResolver resolver,
            Supplier<Settings.Route> route,
            BooleanSupplier nativeDolbySupported) {
        this.runtime = runtime;
        this.resolver = resolver;
        this.route = route;
        this.nativeDolbySupported = nativeDolbySupported != null ? nativeDolbySupported : () -> false;
    }

    private Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, runtime.getHostClassLoader());
    }

    void install() throws Exception {
        HostResolver.DownloadSelectorTarget selector = resolver.resolveDownloadSelector();
        if (selector == null) {
            throw new IllegalStateException("未找到下载音质选择器目标");
        }
        Class<?> format = type("com.apple.android.music.playback.player.HlsFormat");
        Method codec = format.getDeclaredMethod("getCodecs");
        Method rate = format.getDeclaredMethod("getSampleRate");
        Method bitrate = format.getDeclaredMethod("getBitrate");
        Method group = format.getDeclaredMethod("getAudioGroupId");
        AudioFormatUtil.AudioCodecs codecs = AudioFormatUtil.AudioCodecs.load(runtime.getHostClassLoader());
        Constructor<?> pair = type("kotlin.Pair").getConstructor(Object.class, Object.class);

        registrations.add(runtime.getHooks().hook(selector.chooseMethod, true, new PluginHook() {
            @Override public void before(PluginCall call) throws Exception {
                Map<?, ?> offered = (Map<?, ?>) call.getArguments()[1];
                Settings.Route snapshot = route.get();
                boolean allowDolby;
                try {
                    allowDolby = nativeDolbySupported.getAsBoolean();
                } catch (Throwable ignored) {
                    allowDolby = false;
                }
                // Preserve Apple Music native download behavior if the user's saved route only had
                // Mode.ATMOS enabled and native Dolby is unavailable/unknown on this device.
                if (!allowDolby && snapshot.hasOnlyAtmosEnabled()) {
                    return;
                }
                for (Mode tier : snapshot.active(allowDolby)) {
                    Object uri = null;
                    int bestRate = -1, bestBitrate = -1;
                    for (Map.Entry<?, ?> entry : offered.entrySet()) {
                        Object f = entry.getValue();
                        String c = (String) codec.invoke(f);
                        String audioGroup = (String) group.invoke(f);
                        boolean downmix = audioGroup != null
                                && (audioGroup.contains("downmix") || audioGroup.contains("binaural"));
                        int hz = (int) rate.invoke(f), bps = (int) bitrate.invoke(f);
                        boolean isAac = !downmix && (codecs.aacLc.equals(c) || codecs.heAac.equals(c));
                        boolean isAlac = codecs.alac.equals(c) || "alac".equals(c);
                        boolean isJoc = codecs.eac3Joc.equals(c) || "ec-3".equals(c);
                        if (!tier.matches(isAac, isAlac, isJoc, hz, bps)) continue;
                        if (uri == null || hz > bestRate || (hz == bestRate && bps > bestBitrate)) {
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
                call.returnResult(null);
            }
        }));

        if (selector.qualityMethod != null) {
            registrations.add(runtime.getHooks().hook(selector.qualityMethod, true, new PluginHook() {
                @Override public void before(PluginCall call) {
                    call.returnResult(3);
                }
            }));
        }

        // Make the native downloader request the HLS master playlist even for efficient AAC.
        HostResolver.DownloadFlavorTarget flavor = resolver.resolveDownloadFlavor();
        if (flavor != null) {
            registrations.add(runtime.getHooks().hook(flavor.ctor, true, new PluginHook() {
                @Override public void after(PluginCall call) throws Exception {
                    if (call.getThrowable() != null) return;
                    Field target = flavor.resolveAudioField(call.getReceiver());
                    if (target != null) {
                        target.set(call.getReceiver(), HLS_FLAVOR.clone());
                    }
                }
            }));
        } else {
            runtime.log("未匹配到下载口味配置类，高效 AAC 下载可能沿用原生配置", null);
        }
    }

    @Override public void close() { registrations.close(); }
}
