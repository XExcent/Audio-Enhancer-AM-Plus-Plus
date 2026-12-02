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
    private volatile Mode mode = Mode.ORIGINAL;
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
    private interface OverrideValue { Object get(PluginCall call, Mode choice) throws Exception; }
    private void override(Method target, OverrideValue value) {
        runtime.getHooks().hook(target, true, new PluginHook() {
            @Override public void before(PluginCall call) throws Exception {
                Mode choice = mode;
                if (choice != Mode.ORIGINAL) call.returnResult(value.get(call, choice));
            }
        });
    }

    @Override public void onLoad(PluginContext context) throws Exception {
        runtime = context;
        if (!"com.apple.android.music".equals(context.getHostPackageName())
                || !"7.0.3".equals(context.getHostVersionName()) || context.getHostVersionCode() != 1626) {
            throw new PluginUnsupportedException("需要 Apple Music 7.0.3（1626）");
        }
        settings = new AtomicFile(new File(context.getDataDirectory(), "stream-mode"));
        try {
            mode = Mode.valueOf(new String(settings.readFully(), StandardCharsets.US_ASCII));
        } catch (FileNotFoundException firstRun) {
            mode = Mode.ORIGINAL;
        } catch (IOException | IllegalArgumentException invalid) {
            context.log("无法读取档位，使用原生设置", invalid);
        }
        installPolicy();
        installSelector();
    }

    private void installPolicy() throws Exception {
        Class<?> base = type(PLAY + "player.BaseMediaPlayerContext");
        Class<?> quality = type(PLAY + "model.AudioQuality");
        Class<?> dolby = type(PLAY + "model.DolbyAtmosState");
        Object on = dolby.getField("ALWAYS_ON").get(null);
        Object off = dolby.getField("OFF").get(null);
        for (Mode choice : Mode.values()) {
            if (choice.quality != null) qualities.put(choice, quality.getField(choice.quality).get(null));
        }
        Method enhanced = method(base, "isEnhancedAudioEnabled");
        Method capable = method(type("com.apple.android.music.util.AudioDeviceCapabilities"), "isDolbyAtmosAvailable");
        Method qualityValue = method(quality, "getValue");
        override(method(base, "getAudioQualitySetting"), (call, choice) -> qualities.get(choice));
        override(method(base, "getDolbyAtmosState"), (call, choice) -> choice.primary() == Mode.ATMOS ? on : off);
        override(method(base, "isLosslessEnabled"), (call, choice) ->
                choice.enhanced() && (boolean) enhanced.invoke(call.getReceiver()));
        // Use the native HLS music path for fixed AAC as well as enhanced audio.
        override(method(base, "shouldStreamHlsAlways"), (call, choice) -> true);
        for (String name : new String[]{"getHlsVariant", "getPreferredVariant"}) {
            boolean hls = name.equals("getHlsVariant");
            override(method(base, name, boolean.class), (call, choice) -> {
                boolean flag = (boolean) call.getArguments()[0];
                if (choice.enhanced() && !(boolean) enhanced.invoke(call.getReceiver())) {
                    return qualityValue.invoke(qualities.get(Mode.HIGH));
                }
                if (choice.primary() == Mode.ATMOS && (hls ? !flag : flag) && (boolean) capable.invoke(null)) {
                    return 4; // the host's Atmos variant
                }
                return qualityValue.invoke(qualities.get(choice));
            });
        }
    }

    // selectTracks calls selectAllTracks synchronously. Keep the winning tier local to that invocation.
    private static final class SelectionPass {
        final Mode policy;
        Mode selected;
        SelectionPass(Mode policy) { this.policy = policy; }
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
            void reject(PluginCall call, Mode choice) throws Exception {
                last = "无法锁定：" + choice.label + "。本次在线选轨已停止。";
                call.throwException((Throwable) makeError.invoke(null, new IOException(last)));
            }
        }
        StreamingSong streaming = new StreamingSong();
        // Choose a single supported track across all audio renderers, after the host has populated its queue metadata.
        runtime.getHooks().hook(method(parent, "selectAllTracks", mapped, int[][][].class, int[].class, params, period), true, new PluginHook() {
            @Override public void after(PluginCall call) throws Exception {
                ArrayDeque<SelectionPass> stack = passes.get();
                SelectionPass pass = stack == null ? null : stack.peek();
                Mode choice = pass == null ? mode : pass.policy;
                Object[] args = call.getArguments();
                if (choice == Mode.ORIGINAL || call.getThrowable() != null || streaming.get(call, args[4]) == null) return;
                Object owner = call.getReceiver(), pc = player.get(owner);
                Mode primary = choice.primary();
                boolean lossless = (primary == Mode.LOSSLESS || primary == Mode.HI_RES || choice.fallback != null)
                        && (boolean)losslessAllowed.invoke(pc);
                boolean primaryAllowed = primary == Mode.ATMOS
                        ? (boolean)spatialAllowed.invoke(pc) && (boolean)atmosAllowed.invoke(owner)
                        : !primary.enhanced() || lossless;
                Object[] definitions = ((Object[])call.getResult()).clone();
                int[][][] support = (int[][][])args[1];
                Candidate preferred = new Candidate();
                Candidate alternative = new Candidate();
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
                            Candidate best;
                            if (primaryAllowed && streaming.matches(primary, owner, f)) {
                                best = preferred;
                            } else if (choice.fallback != null && lossless && streaming.matches(choice.fallback, owner, f)) {
                                best = alternative;
                            } else {
                                continue;
                            }
                            if (!exceed.getBoolean(args[3]) && !within.getBoolean(assess.newInstance(f, args[3], support[r][g][t]))) continue;
                            int hz = rate.getInt(f), bits = depth.getInt(f), bps = bitrate.getInt(f);
                            if (!best.prefer(hz, bits, bps)) continue;
                            best.renderer = r; best.group = tg; best.index = t;
                            best.rate = hz; best.depth = bits; best.bitrate = bps;
                        }
                    }
                }
                Candidate best = preferred.renderer >= 0 ? preferred : alternative;
                if (best.renderer < 0) {
                    streaming.reject(call, choice);
                    return;
                }
                definitions[best.renderer] = define.newInstance(best.group, new int[]{best.index});
                if (pass != null) pass.selected = best == preferred ? primary : choice.fallback;
                call.returnResult(definitions);
            }
        });
        // The host applies renderer overrides and constructs bandwidth selections after selectAllTracks.
        // Validate the effective result and publish its format only after those steps.
        runtime.getHooks().hook(method(parent, "selectTracks", mapped, int[][][].class, int[].class, period), true, new PluginHook() {
            @Override public void before(PluginCall call) {
                if (!selector.isInstance(call.getReceiver())) return;
                ArrayDeque<SelectionPass> stack = passes.get();
                if (stack == null) {
                    stack = new ArrayDeque<>();
                    passes.set(stack);
                }
                stack.push(new SelectionPass(mode));
            }
            @Override @SuppressWarnings("unchecked") public void after(PluginCall call) throws Exception {
                if (!selector.isInstance(call.getReceiver())) return;
                ArrayDeque<SelectionPass> stack = passes.get();
                SelectionPass pass = stack == null ? null : stack.pop();
                if (stack != null && stack.isEmpty()) passes.remove();
                Mode choice = pass == null ? mode : pass.policy;
                Mode expected = pass == null ? choice.primary() : pass.selected;
                Object[] args = call.getArguments();
                if (choice == Mode.ORIGINAL || call.getThrowable() != null) return;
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
                last = (expected == choice.fallback ? "杜比不可用，已回退：" : "最近一次选轨：") + expected.label + (hz > 0 ? " · " + hz + " Hz" : "")
                        + (bits > 0 ? " · " + bits + " bit" : "") + (bps > 0 ? " · " + bps / 1000 + " kb/s" : "");
            }
        });
    }

    private boolean save(Mode next) {
        FileOutputStream stream = null;
        try {
            stream = settings.startWrite();
            stream.write(next.name().getBytes(StandardCharsets.US_ASCII));
            settings.finishWrite(stream);
            mode = next;
            last = "等待下一首在线歌曲选轨";
            return true;
        } catch (IOException e) {
            if (stream != null) settings.failWrite(stream);
            runtime.log("音质设置保存失败", e);
            return false;
        }
    }

    @Override public PluginSettingsSession createSettings(Context context) {
        ScrollView scroll = new ScrollView(context);
        LinearLayout panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(context.getResources().getDisplayMetrics().density * 16);
        panel.setPadding(pad, pad, pad, pad);
        scroll.addView(panel);
        TextView hint = new TextView(context);
        hint.setText("Wi-Fi 和移动数据共用所选档位。请切换到一首未下载的歌曲试听。选择杜比后可设置回退档位。");
        panel.addView(hint);
        RadioGroup choices = new RadioGroup(context);
        panel.addView(choices);
        for (Mode option : Mode.values()) {
            if (option.fallback == null) addOption(context, choices, option, option.label);
        }
        TextView fallbackTitle = new TextView(context);
        fallbackTitle.setText("没有可播放的杜比音轨时");
        panel.addView(fallbackTitle);
        RadioGroup fallback = new RadioGroup(context);
        panel.addView(fallback);
        addOption(context, fallback, Mode.ATMOS, "停止播放");
        addOption(context, fallback, Mode.ATMOS_LOSSLESS, "回退到无损");
        addOption(context, fallback, Mode.ATMOS_HI_RES, "回退到高解析度无损");
        TextView status = new TextView(context);
        status.setText(last);
        panel.addView(status);
        Button refresh = new Button(context);
        refresh.setText("刷新选轨记录");
        refresh.setOnClickListener(v -> status.setText(last));
        panel.addView(refresh);
        class Controls {
            boolean syncing;
            void sync() {
                syncing = true;
                checkOption(choices, mode.primary());
                boolean showFallback = mode.primary() == Mode.ATMOS;
                fallbackTitle.setVisibility(showFallback ? View.VISIBLE : View.GONE);
                fallback.setVisibility(showFallback ? View.VISIBLE : View.GONE);
                if (showFallback) checkOption(fallback, mode);
                status.setText(last);
                syncing = false;
            }
            void change(Mode next) {
                if (syncing) return;
                if (next != mode && !save(next)) Toast.makeText(context, "无法保存设置", Toast.LENGTH_SHORT).show();
                sync();
            }
        }
        Controls controls = new Controls();
        controls.sync();
        choices.setOnCheckedChangeListener((group, id) -> {
            RadioButton button = group.findViewById(id);
            if (button != null) controls.change((Mode)button.getTag());
        });
        fallback.setOnCheckedChangeListener((group, id) -> {
            RadioButton button = group.findViewById(id);
            if (button != null) controls.change((Mode)button.getTag());
        });
        return new PluginSettingsSession() {
            public View getView() { return scroll; }
            public void close() {
                choices.setOnCheckedChangeListener(null);
                fallback.setOnCheckedChangeListener(null);
                refresh.setOnClickListener(null);
            }
        };
    }

    private static void addOption(Context context, RadioGroup group, Mode value, String label) {
        RadioButton button = new RadioButton(context);
        button.setId(View.generateViewId());
        button.setText(label);
        button.setTag(value);
        group.addView(button);
    }

    private static void checkOption(RadioGroup group, Mode value) {
        View option = group.findViewWithTag(value);
        if (option != null) group.check(option.getId());
    }
}
