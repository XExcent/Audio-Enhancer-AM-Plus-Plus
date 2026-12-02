package local.ampp.quality;

import android.content.Context;
import android.util.AtomicFile;
import android.util.Pair;
import android.view.View;
import android.widget.*;
import dev.amenhancer.plugin.api.*;
import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class QualityPlugin extends AmppPlugin {
    private PluginContext runtime;
    private AtomicFile settings;
    private UsbOutput usbOutput = UsbOutput.unavailable("正在检测 USB 音频设备");
    private volatile Settings config = Settings.migrated(Mode.ORIGINAL);
    private volatile String last = "等待下一首在线歌曲选轨";
    private final EnumMap<Mode,Object> qualities = new EnumMap<>(Mode.class);
    private static final String PLAY = "com.apple.android.music.playback.";
    private static final String EXO = "com.google.android.exoplayer2.";
    private static final String SELECT = EXO + "trackselection.DefaultTrackSelector";

    private Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, runtime.getHostClassLoader());
    }
    private static Method method(Class<?> owner, String name, Class<?>... args) throws ReflectiveOperationException {
        Method m = owner.getDeclaredMethod(name, args);
        m.setAccessible(true);
        return m;
    }
    private Method wifiConnected;
    private Settings.Route streamingRoute(Object context) throws Exception {
        Settings snapshot = config;
        Settings.Scene scene = (boolean)wifiConnected.invoke(context) ? Settings.Scene.WIFI : Settings.Scene.CELLULAR;
        return snapshot.effective(scene);
    }
    private interface OverrideValue { Object get(PluginCall call, Settings.Route route) throws Exception; }
    private void override(Method target, OverrideValue value) {
        runtime.getHooks().hook(target, true, new PluginHook() {
            @Override public void before(PluginCall call) throws Exception {
                call.returnResult(value.get(call, streamingRoute(call.getReceiver())));
            }
        });
    }

    @Override public void onLoad(PluginContext context) throws Exception {
        runtime = context;
        if (!"com.apple.android.music".equals(context.getHostPackageName())
                || !"7.0.3".equals(context.getHostVersionName()) || context.getHostVersionCode() != 1626) {
            throw new PluginUnsupportedException("需要 Apple Music 7.0.3（1626）");
        }
        settings = new AtomicFile(new File(context.getDataDirectory(), "routes-v1"));
        try {
            config = Settings.decode(settings.readFully());
        } catch (FileNotFoundException firstRun) {
            AtomicFile legacy = new AtomicFile(new File(context.getDataDirectory(), "stream-mode"));
            try {
                config = Settings.migrated(Mode.valueOf(new String(legacy.readFully(), StandardCharsets.US_ASCII)));
            } catch (FileNotFoundException noLegacy) {
                config = Settings.migrated(Mode.ORIGINAL);
            }
        }
        installPolicy();
        installSelector();
        new DownloadPolicy(context, () -> config.effective(Settings.Scene.DOWNLOAD)).install();
        new PlaybackNotifications(context).install();
        usbOutput = UsbOutput.create(context);
        usbOutput.setEnabled(config.usbEnabled);
    }

    private void installPolicy() throws Exception {
        Class<?> base = type(PLAY + "player.BaseMediaPlayerContext");
        Class<?> quality = type(PLAY + "model.AudioQuality");
        Class<?> dolby = type(PLAY + "model.DolbyAtmosState");
        wifiConnected = method(base, "isConnectedToWifi");
        Object on = dolby.getField("ALWAYS_ON").get(null);
        Object off = dolby.getField("OFF").get(null);
        for (Mode choice : Settings.TIERS) qualities.put(choice, quality.getField(choice.quality).get(null));
        Method enhanced = method(base, "isEnhancedAudioEnabled");
        Method capable = method(type("com.apple.android.music.util.AudioDeviceCapabilities"), "isDolbyAtmosAvailable");
        Method qualityValue = method(quality, "getValue");
        override(method(base, "getAudioQualitySetting"), (call, route) -> qualities.get(route.requestStereo()));
        override(method(base, "getDolbyAtmosState"), (call, route) -> route.active().contains(Mode.ATMOS) ? on : off);
        override(method(base, "isLosslessEnabled"), (call, route) ->
                (route.active().contains(Mode.LOSSLESS) || route.active().contains(Mode.HI_RES))
                && (boolean) enhanced.invoke(call.getReceiver()));
        override(method(base, "shouldStreamHlsAlways"), (call, route) -> true);
        for (String name : new String[]{"getHlsVariant", "getPreferredVariant"}) {
            boolean hls = name.equals("getHlsVariant");
            override(method(base, name, boolean.class), (call, route) -> {
                boolean flag = (boolean) call.getArguments()[0];
                if (route.active().contains(Mode.ATMOS) && (hls ? !flag : flag)
                        && (boolean)enhanced.invoke(call.getReceiver()) && (boolean)capable.invoke(null)) return 4;
                return qualityValue.invoke(qualities.get(route.requestStereo()));
            });
        }
    }

    // selectTracks calls selectAllTracks synchronously. Keep the winning tier local to that invocation.
    private static final class SelectionPass {
        final Settings.Route policy;
        Mode selected;
        SelectionPass(Settings.Route policy) { this.policy = policy; }
    }
    private final ThreadLocal<ArrayDeque<SelectionPass>> passes = new ThreadLocal<>();

    private static final class Candidate {
        int renderer = -1, index, rate, depth, bitrate;
        Object group;
        boolean prefer(int hz, int bits, int bps) {
            if (renderer < 0 || hz != rate) return renderer < 0 || hz > rate;
            return bits != depth ? bits > depth : bps > bitrate;
        }
    }

    private void installSelector() throws Exception {
        Class<?> selector = type(PLAY + "player.PlayerTrackSelector");
        Class<?> parent = type(SELECT), mapped = type(EXO + "trackselection.MappingTrackSelector$MappedTrackInfo");
        Class<?> group = type(EXO + "source.TrackGroup"), groups = type(EXO + "source.TrackGroupArray");
        Class<?> format = type(EXO + "Format"), params = type(SELECT + "$Parameters");
        Class<?> period = type(EXO + "source.MediaSource$MediaPeriodId");
        Class<?> item = type(PLAY + "model.PlayerMediaItem"), score = type(SELECT + "$AudioTrackScore");
        Class<?> selection = type(EXO + "trackselection.TrackSelection");
        Constructor<?> define = type(EXO + "trackselection.TrackSelection$Definition").getConstructor(group, int[].class);
        Constructor<?> assess = score.getConstructor(format, params, int.class);
        Field groupCount = groups.getField("length"), trackCount = group.getField("length");
        Field rate = format.getField("sampleRate"), depth = format.getField("bitDepth"), bitrate = format.getField("bitrate");
        Field within = score.getField("isWithinConstraints"), exceed = params.getField("exceedAudioConstraintsIfNecessary");
        Method getGroup = method(groups, "get", int.class), getFormat = method(group, "getFormat", int.class);
        Method rendererType = method(mapped, "getRendererType", int.class), rendererGroups = method(mapped, "getTrackGroups", int.class);
        Method disabled = method(params, "getRendererDisabled", int.class);
        Method aac = method(selector, "isAac", format), alac = method(selector, "isAlac", format);
        Method atmos = method(selector, "isDolbyAtmosStream", format), atmosAllowed = method(selector, "isDolbyAtmosEnabled");
        Method getItem = method(selector, "getCurrentItem", period);
        Method getType = method(item, "getType"), download = method(item, "getDownloadMediaAssetType");
        Method getId = method(item, "getSubscriptionStoreId"), parse = method(selector, "parseLong", String.class);
        Method makeError = method(type(EXO + "ExoPlaybackException"), "createForSource", IOException.class);
        Method fixedLength = method(selection, "length"), selectedFormat = method(selection, "getFormat", int.class);
        Field player = selector.getDeclaredField("playerContext"), targets = selector.getDeclaredField("targetedTrackFormat");
        player.setAccessible(true);
        targets.setAccessible(true);
        Class<?> playerContext = type(PLAY + "player.MediaPlayerContext");
        Method losslessAllowed = method(playerContext, "isLosslessEnabled"), spatialAllowed = method(playerContext, "isAtmosEnabled");

        class StreamingSong {
            Object get(PluginCall call, Object periodId) throws Exception {
                if (!selector.isInstance(call.getReceiver()) || periodId == null) return null;
                Object song = getItem.invoke(call.getReceiver(), periodId);
                return song != null && (int)getType.invoke(song) == 1 && (int)download.invoke(song) != 2 ? song : null;
            }
            boolean matches(Mode choice, Object owner, Object f) throws Exception {
                return choice.matches((boolean)aac.invoke(null, f), (boolean)alac.invoke(null, f),
                        (boolean)atmos.invoke(owner, f), rate.getInt(f), bitrate.getInt(f));
            }
            void reject(PluginCall call, Settings.Route choice) throws Exception {
                last = "无可选择的音轨，已停止播放";
                call.throwException((Throwable) makeError.invoke(null, new NoTrackException(last)));
            }
        }
        StreamingSong streaming = new StreamingSong();
        // Choose a single supported track across all audio renderers, after the host has populated its queue metadata.
        runtime.getHooks().hook(method(parent, "selectAllTracks", mapped, int[][][].class, int[].class, params, period), true, new PluginHook() {
            @Override public void after(PluginCall call) throws Exception {
                ArrayDeque<SelectionPass> stack = passes.get();
                SelectionPass pass = stack == null ? null : stack.peek();
                Settings.Route choice = pass == null ? streamingRoute(player.get(call.getReceiver())) : pass.policy;
                Object[] args = call.getArguments();
                if (call.getThrowable() != null || streaming.get(call, args[4]) == null) return;
                Object owner = call.getReceiver(), pc = player.get(owner);
                boolean lossless = (boolean)losslessAllowed.invoke(pc);
                boolean spatial = (boolean)spatialAllowed.invoke(pc) && (boolean)atmosAllowed.invoke(owner);
                Object[] definitions = ((Object[])call.getResult()).clone();
                int[][][] support = (int[][][])args[1];
                EnumMap<Mode, Candidate> candidates = new EnumMap<>(Mode.class);
                for (Mode tier : choice.active()) candidates.put(tier, new Candidate());
                for (int r = 0; r < definitions.length; r++) {
                    if ((int)rendererType.invoke(args[0], r) != 1) continue;
                    definitions[r] = null;
                    if ((boolean)disabled.invoke(args[3], r)) continue;
                    Object all = rendererGroups.invoke(args[0], r);
                    for (int g = 0; g < groupCount.getInt(all); g++) {
                        Object tg = getGroup.invoke(all, g);
                        for (int t = 0; t < trackCount.getInt(tg); t++) {
                            if ((support[r][g][t] & 7) != 4) continue;
                            Object f = getFormat.invoke(tg, t);
                            Candidate best = null;
                            for (Mode tier : choice.active()) {
                                if (tier == Mode.ATMOS && !spatial) continue;
                                if ((tier == Mode.LOSSLESS || tier == Mode.HI_RES) && !lossless) continue;
                                if (streaming.matches(tier, owner, f)) { best = candidates.get(tier); break; }
                            }
                            if (best == null) continue;
                            if (!exceed.getBoolean(args[3]) && !within.getBoolean(assess.newInstance(f, args[3], support[r][g][t]))) continue;
                            int hz = rate.getInt(f), bits = depth.getInt(f), bps = bitrate.getInt(f);
                            if (!best.prefer(hz, bits, bps)) continue;
                            best.renderer = r; best.group = tg; best.index = t;
                            best.rate = hz; best.depth = bits; best.bitrate = bps;
                        }
                    }
                }
                Candidate best = new Candidate();
                Mode selectedTier = null;
                for (Mode tier : choice.active()) {
                    if (candidates.get(tier).renderer >= 0) {
                        best = candidates.get(tier);
                        selectedTier = tier;
                        break;
                    }
                }
                if (best.renderer < 0) {
                    streaming.reject(call, choice);
                    return;
                }
                definitions[best.renderer] = define.newInstance(best.group, new int[]{best.index});
                if (pass != null) pass.selected = selectedTier;
                call.returnResult(definitions);
            }
        });
        // The host applies renderer overrides and constructs bandwidth selections after selectAllTracks.
        // Validate the effective result and publish its format only after those steps.
        runtime.getHooks().hook(method(parent, "selectTracks", mapped, int[][][].class, int[].class, period), true, new PluginHook() {
            @Override public void before(PluginCall call) throws Exception {
                if (!selector.isInstance(call.getReceiver())) return;
                ArrayDeque<SelectionPass> stack = passes.get();
                if (stack == null) {
                    stack = new ArrayDeque<>();
                    passes.set(stack);
                }
                stack.push(new SelectionPass(streamingRoute(player.get(call.getReceiver()))));
            }
            @Override @SuppressWarnings("unchecked") public void after(PluginCall call) throws Exception {
                if (!selector.isInstance(call.getReceiver())) return;
                ArrayDeque<SelectionPass> stack = passes.get();
                SelectionPass pass = stack == null ? null : stack.pop();
                if (stack != null && stack.isEmpty()) passes.remove();
                Settings.Route choice = pass == null ? streamingRoute(player.get(call.getReceiver())) : pass.policy;
                Mode expected = pass == null ? null : pass.selected;
                Object[] args = call.getArguments();
                if (call.getThrowable() != null) return;
                Object song = streaming.get(call, args[3]);
                if (song == null) return;
                Object owner = call.getReceiver(), effective = null;
                Object[] selected = (Object[])((Pair<?,?>)call.getResult()).second;
                for (int r = 0; r < selected.length; r++) {
                    Object track = selected[r];
                    if (track == null || (int)rendererType.invoke(args[0], r) != 1) continue;
                    if (effective != null || (int)fixedLength.invoke(track) != 1) { streaming.reject(call, choice); return; }
                    effective = selectedFormat.invoke(track, 0);
                }
                if (effective == null || expected == null || !streaming.matches(expected, owner, effective)) { streaming.reject(call, choice); return; }
                Map<Long,Object> targetFormats = (Map<Long,Object>)targets.get(owner);
                targetFormats.put((Long)parse.invoke(owner, getId.invoke(song)), effective);
                int hz = rate.getInt(effective), bits = depth.getInt(effective), bps = bitrate.getInt(effective);
                last = "最近一次选轨：" + expected.label + (hz > 0 ? " · " + hz + " Hz" : "")
                        + (bits > 0 ? " · " + bits + " bit" : "") + (bps > 0 ? " · " + bps / 1000 + " kb/s" : "");
            }
        });
    }

    boolean saveSettings(Settings next) {
        FileOutputStream stream = null;
        try {
            stream = settings.startWrite();
            stream.write(next.encode());
            settings.finishWrite(stream);
            config = next;
            usbOutput.setEnabled(next.usbEnabled);
            last = "等待下一首在线歌曲选轨";
            return true;
        } catch (IOException e) {
            if (stream != null) settings.failWrite(stream);
            runtime.log("音质设置保存失败", e);
            return false;
        }
    }

    UsbOutput.Status usbStatus() { return usbOutput.status(); }
    Settings currentSettings() { return config; }
    String selectionRecord() { return last; }
    @Override public PluginSettingsSession createSettings(Context context) {
        return new QualitySettings(context, this);
    }
}
