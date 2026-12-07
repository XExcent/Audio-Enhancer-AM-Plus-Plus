package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginObservation;
import dev.amenhancer.plugin.api.PluginObserver;
import dev.amenhancer.plugin.api.PluginRegistration;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

/**
 * Coordinator-facing entry point for Apple Music 7.0.3 (1626) player quality badge binding,
 * extended badges (Standard / High Quality / Dolby), short-press full menu, and iOS Quick Actions
 * long-press anchored menu.
 *
 * <p>Supports two wiring modes:
 * <ul>
 *   <li>Direct plugin integration via {@link #MenuIntegration(PluginContext)} and
 *       {@link #configure(Settings, StreamSelection)} (used by {@code QualityPlugin}).</li>
 *   <li>Interface-based integration via
 *       {@link #install(PluginContext, MenuConfig, MenuDataProvider, MenuActionDelegate)}.</li>
 * </ul>
 */
public final class MenuIntegration implements AutoCloseable {
    private final PluginContext runtime;
    private final PlayerBadgeResources resources;
    private final Object lock = new Object();

    private volatile MenuDataProvider dataProvider;
    private volatile MenuActionDelegate actionDelegate;
    private volatile MenuConfig config = MenuConfig.defaults();
    private volatile MenuPlaybackSnapshot snapshot = MenuPlaybackSnapshot.empty();
    private volatile boolean installed;
    private volatile boolean closed;

    private MenuOverlayHost overlayHost;
    private PlayerBadgeBinder badgeBinder;

    // Optional StreamSelection bridge state (when wired via configure(Settings, StreamSelection)).
    private StreamSelection boundSelection;
    private PluginRegistration selectionListenerReg;

    // Lightweight read-only ExoMediaPlayer format observer used when EXTENDED_BADGE is enabled
    // without an active StreamSelection instance.
    private final List<PluginRegistration> fallbackFormatRegs = new ArrayList<>();
    private final Map<Object, FallbackPlayerState> fallbackPlayers = Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * Creates a lazy integration handle for {@code QualityPlugin}; hooks are installed on first
     * {@link #configure(Settings, StreamSelection)} call.
     */
    public MenuIntegration(PluginContext runtime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.resources = new PlayerBadgeResources(runtime.getHostPackageName(), runtime.getHostClassLoader());
        this.dataProvider = () -> this.snapshot;
        this.actionDelegate = new StreamSelectionDelegate();
        initComponents();
    }

    private MenuIntegration(
            PluginContext runtime,
            MenuConfig initialConfig,
            MenuDataProvider dataProvider,
            MenuActionDelegate actionDelegate) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.resources = new PlayerBadgeResources(runtime.getHostPackageName(), runtime.getHostClassLoader());
        this.config = initialConfig != null ? initialConfig : MenuConfig.defaults();
        this.dataProvider = Objects.requireNonNull(dataProvider, "dataProvider");
        this.actionDelegate = Objects.requireNonNull(actionDelegate, "actionDelegate");
        MenuPlaybackSnapshot initial = safePullSnapshot(dataProvider);
        if (initial != null) this.snapshot = initial;
        initComponents();
    }

    private void initComponents() {
        this.overlayHost = new MenuOverlayHost(
                runtime,
                resources,
                new DelegatingActionCallback(),
                updated -> {
                    if (updated != null) {
                        this.snapshot = updated;
                        refreshBinderIfReady();
                    }
                    return kotlin.Unit.INSTANCE;
                });
        this.badgeBinder = new PlayerBadgeBinder(
                runtime,
                resources,
                overlayHost,
                () -> this.config,
                () -> this.snapshot,
                this::pullAndStoreSnapshot);
    }

    /**
     * Installs non-exclusive native player badge observation on Apple Music 1626 and binds cleanup
     * to {@link PluginContext#onClose(Runnable)}.
     */
    public static MenuIntegration install(
            PluginContext context,
            MenuConfig initialConfig,
            MenuDataProvider dataProvider,
            MenuActionDelegate actionDelegate) throws ReflectiveOperationException {
        Objects.requireNonNull(context, "context");
        MenuIntegration integration = new MenuIntegration(context, initialConfig, dataProvider, actionDelegate);
        integration.ensureBinderInstalled();
        context.onClose(integration::close);
        return integration;
    }

    /**
     * Direct integration entry point used by {@code QualityPlugin#configureMenu(Settings)}.
     */
    void configure(Settings settings, StreamSelection selection) throws Exception {
        synchronized (lock) {
            if (closed) return;
            Settings resolved = settings != null ? settings : Settings.defaults();
            MenuConfig nextConfig = fromSettings(resolved);
            ensureBinderInstalled();
            rebindSelectionLocked(selection, nextConfig.extendedBadgesEnabled);
            this.config = nextConfig;
            overlayHost.updateConfig(nextConfig);
            if (selection != null) {
                MenuPlaybackSnapshot adapted = adaptSessionSnapshot(selection.snapshot());
                this.snapshot = adapted;
                overlayHost.updateSnapshot(adapted);
            }
            badgeBinder.refreshAll();
        }
    }

    static MenuConfig fromSettings(Settings settings) {
        if (settings == null) return MenuConfig.defaults();
        return new MenuConfig(
                settings.enabled(Settings.Feature.EXTENDED_BADGE),
                settings.enabled(Settings.Feature.QUICK_MENU),
                settings.enabled(Settings.Feature.FAST_MENU),
                settings.enabled(Settings.Feature.QUICK_ANIMATION),
                settings.enabled(Settings.Feature.FAST_ANIMATION),
                settings.enabled(Settings.Feature.LIQUID_GLASS_MENU));
    }

    /**
     * Immediately applies updated independent feature switches to all bound player badges and any open menu.
     */
    public void updateConfig(MenuConfig next) {
        if (closed) return;
        MenuConfig resolved = next != null ? next : MenuConfig.defaults();
        this.config = resolved;
        overlayHost.updateConfig(resolved);
        refreshBinderIfReady();
    }

    /**
     * Pushes a fresh playback snapshot (ordered candidates, rendered format, actual auto-takeover state).
     */
    public void updateSnapshot(MenuPlaybackSnapshot next) {
        if (closed) return;
        MenuPlaybackSnapshot resolved = next != null ? next : MenuPlaybackSnapshot.empty();
        this.snapshot = resolved;
        overlayHost.updateSnapshot(resolved);
        refreshBinderIfReady();
    }

    /**
     * Pulls the latest snapshot from {@link MenuDataProvider} and refreshes bound badges and open menu.
     */
    public void refresh() {
        if (closed) return;
        MenuPlaybackSnapshot latest = pullAndStoreSnapshot();
        overlayHost.updateSnapshot(latest);
        refreshBinderIfReady();
    }

    public MenuConfig getConfig() {
        return config;
    }

    public MenuPlaybackSnapshot getSnapshot() {
        return snapshot;
    }

    public MenuMaterialTier getLastResolvedMaterialTier() {
        return overlayHost.getResolvedMaterialTier();
    }

    public boolean isMenuOpen() {
        return overlayHost.isOpen();
    }

    public void dismissMenu() {
        overlayHost.dismiss(false);
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true;
            closeSelectionBindingLocked();
            closeFallbackFormatObserversLocked();
            badgeBinder.close();
            overlayHost.close();
        }
    }

    private void ensureBinderInstalled() throws ReflectiveOperationException {
        if (installed) return;
        badgeBinder.install();
        installed = true;
    }

    private void refreshBinderIfReady() {
        PlayerBadgeBinder binder = this.badgeBinder;
        if (binder != null && installed && !closed) {
            binder.refreshAll();
        }
    }

    private void rebindSelectionLocked(StreamSelection selection, boolean needFormatForBadge) throws Exception {
        if (boundSelection != selection) {
            closeSelectionBindingLocked();
            boundSelection = selection;
            if (selection != null) {
                this.dataProvider = () -> adaptSessionSnapshot(selection.snapshot());
                selectionListenerReg = selection.addListener(sessionSnap -> {
                    if (closed) return;
                    MenuPlaybackSnapshot adapted = adaptSessionSnapshot(sessionSnap);
                    this.snapshot = adapted;
                    overlayHost.updateSnapshot(adapted);
                    refreshBinderIfReady();
                });
            } else {
                this.dataProvider = () -> this.snapshot;
            }
        }
        if (selection == null && needFormatForBadge) {
            ensureFallbackFormatObserversLocked();
        } else {
            closeFallbackFormatObserversLocked();
        }
    }

    private void closeSelectionBindingLocked() {
        if (selectionListenerReg != null) {
            try { selectionListenerReg.close(); } catch (Throwable ignored) {}
            selectionListenerReg = null;
        }
        boundSelection = null;
    }

    private void closeFallbackFormatObserversLocked() {
        for (int i = fallbackFormatRegs.size() - 1; i >= 0; i--) {
            try { fallbackFormatRegs.get(i).close(); } catch (Throwable ignored) {}
        }
        fallbackFormatRegs.clear();
        fallbackPlayers.clear();
    }

    /**
     * Observes ExoMediaPlayer read-only format events when EXTENDED_BADGE is enabled without
     * an active StreamSelection, so Standard / High Quality / Dolby badges still reflect actual
     * rendered format without fabricating state.
     */
    private void ensureFallbackFormatObserversLocked() throws Exception {
        if (!fallbackFormatRegs.isEmpty()) return;
        ClassLoader loader = runtime.getHostClassLoader();
        Class<?> player = Class.forName("com.apple.android.music.playback.player.ExoMediaPlayer", false, loader);
        Class<?> format = Class.forName("com.google.android.exoplayer2.Format", false, loader);
        Field queueField = declaredField(player, "playbackQueueId");
        Field readyField = declaredField(player, "playWhenReady");
        Field stateField = declaredField(player, "playbackState");
        Field currentFormatField = optionalDeclaredField(player, "currentTrackFormat");
        Field rateField = format.getField("sampleRate");
        Field depthField = format.getField("bitDepth");
        Field bitrateField = format.getField("bitrate");
        Field mimeField = format.getField("sampleMimeType");
        Field codecField = format.getField("codecs");
        String alac = (String) Class.forName("com.apple.android.music.playback.player.AudioCodec", false, loader)
                .getField("AUDIO_CODEC_ALAC").get(null);

        Runnable[] noop = new Runnable[0];
        class Publisher {
            void publish(Object owner) throws Exception {
                if (closed || boundSelection != null) return;
                int pbState = stateField.getInt(owner);
                boolean playingOrReady = pbState == 3 || (pbState == 2 && readyField.getBoolean(owner));
                FallbackPlayerState st = fallbackState(owner);
                MenuRenderedFormat rendered = null;
                synchronized (st) {
                    long qid = queueField.getLong(owner);
                    Object f = st.formats.get(qid);
                    if (f == null && currentFormatField != null) {
                        f = currentFormatField.get(owner);
                    }
                    if (f != null && playingOrReady) {
                        int hz = rateField.getInt(f);
                        int bits = depthField.getInt(f);
                        int bps = bitrateField.getInt(f);
                        String mime = (String) mimeField.get(f);
                        String codecs = (String) codecField.get(f);
                        MenuQualityTier tier = classifyRawFormat(mime, codecs, alac, hz, bps);
                        String codecLabel = displayCodec(mime, codecs, alac);
                        rendered = new MenuRenderedFormat(tier, codecLabel, hz, bits, bps, null, null, null, qid, true);
                    }
                }
                if (rendered != null) {
                    MenuPlaybackSnapshot next = new MenuPlaybackSnapshot(
                            rendered,
                            Collections.emptyList(),
                            MenuTakeoverState.inactive(),
                            false,
                            "快捷选轨未开启");
                    snapshot = next;
                    overlayHost.updateSnapshot(next);
                    refreshBinderIfReady();
                }
            }
        }
        Publisher publisher = new Publisher();
        fallbackFormatRegs.add(runtime.getHooks().observe(
                player.getDeclaredMethod("onAudioInputFormatChanged", Object.class, format),
                new PluginObserver() {
                    @Override public void after(PluginObservation call) {
                        try {
                            Object owner = call.getReceiver();
                            Object[] args = call.getArguments();
                            if (owner == null || args.length < 2 || args[1] == null) return;
                            long queueId = args[0] instanceof Long ? (Long) args[0] : 0L;
                            if (queueId <= 0L) {
                                long live = queueField.getLong(owner);
                                if (live > 0L) queueId = live;
                            }
                            if (queueId < 0L) return;
                            FallbackPlayerState st = fallbackState(owner);
                            synchronized (st) {
                                st.formats.put(queueId, args[1]);
                                while (st.formats.size() > 16) st.formats.remove(st.formats.keySet().iterator().next());
                            }
                            publisher.publish(owner);
                        } catch (Throwable error) {
                            runtime.log("菜单扩展标识监听解码格式失败", error);
                        }
                    }
                }));
        for (java.lang.reflect.Method event : new java.lang.reflect.Method[]{
                player.getDeclaredMethod("onPlayerStateChanged", boolean.class, int.class),
                player.getDeclaredMethod("onIsPlayingChanged", boolean.class),
                player.getDeclaredMethod("onRenderedAudioFirstFrame"),
                player.getDeclaredMethod("onPositionDiscontinuity", int.class)}) {
            fallbackFormatRegs.add(runtime.getHooks().observe(event, new PluginObserver() {
                @Override public void after(PluginObservation call) {
                    try {
                        Object owner = call.getReceiver();
                        if (owner != null) publisher.publish(owner);
                    } catch (Throwable error) {
                        runtime.log("菜单扩展标识监听播放状态失败", error);
                    }
                }
            }));
        }
    }

    private FallbackPlayerState fallbackState(Object player) {
        synchronized (fallbackPlayers) {
            return fallbackPlayers.computeIfAbsent(player, k -> new FallbackPlayerState());
        }
    }

    private static final class FallbackPlayerState {
        final LinkedHashMap<Long, Object> formats = new LinkedHashMap<>();
    }

    private static Field declaredField(Class<?> owner, String name) throws ReflectiveOperationException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Field optionalDeclaredField(Class<?> owner, String name) {
        try {
            Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException ignored) {
            return null;
        }
    }

    static MenuPlaybackSnapshot adaptSessionSnapshot(PlaybackSession.Snapshot s) {
        if (s == null) return MenuPlaybackSnapshot.empty();
        PlaybackSession.FormatInfo fmt = s.actualFormat;
        long queueId = s.item != null ? s.item.queueId : -1L;
        MenuRenderedFormat rendered;
        if (fmt != null && s.hasItem()) {
            MenuQualityTier tier = adaptMode(fmt.mode, fmt.mimeType, fmt.codecs, fmt.sampleRate, fmt.bitrate);
            String codecLabel = displayCodec(fmt.mimeType, fmt.codecs, "alac");
            rendered = new MenuRenderedFormat(
                    tier, codecLabel, fmt.sampleRate, fmt.bitDepth, fmt.bitrate,
                    null, null, null, queueId, true);
        } else {
            rendered = MenuRenderedFormat.inactive();
        }

        Mode currentMode = fmt != null ? fmt.mode : null;
        List<MenuTrackCandidate> candidates = new ArrayList<>();
        if (s.availableModes != null) {
            for (Mode mode : s.availableModes) {
                PlaybackSession.FormatInfo cf = s.candidateFormats != null ? s.candidateFormats.get(mode) : null;
                boolean isSelected = (s.controlMode == PlaybackSession.ControlMode.MANUAL && s.manualMode == mode)
                        || (currentMode == mode);
                String subtitle = cf != null ? formatCandidateSubtitle(cf) : modeSubtitleFallback(mode);
                String tag = null;
                if (s.controlMode == PlaybackSession.ControlMode.MANUAL && s.manualMode == mode) {
                    tag = s.switching ? "切换中" : "本次手动";
                } else if (isSelected) {
                    tag = "当前";
                }
                candidates.add(new MenuTrackCandidate(
                        mode.name(),
                        adaptMode(mode, cf != null ? cf.mimeType : null, cf != null ? cf.codecs : null,
                                cf != null ? cf.sampleRate : 0, cf != null ? cf.bitrate : 0),
                        mode.label,
                        subtitle,
                        cf != null ? cf.sampleRate : 0,
                        cf != null ? cf.bitDepth : 0,
                        cf != null ? cf.bitrate : 0,
                        cf != null ? displayCodec(cf.mimeType, cf.codecs, "alac") : null,
                        isSelected,
                        true,
                        tag));
            }
        }

        boolean autoActive = s.automaticApplied;
        boolean bypassed = s.nativeBypassed || s.controlMode == PlaybackSession.ControlMode.NATIVE_BYPASS;
        boolean manual = s.controlMode == PlaybackSession.ControlMode.MANUAL;
        String overrideId = manual && s.manualMode != null ? s.manualMode.name() : null;
        String statusSummary;
        if (s.switching) {
            statusSummary = "正在切换音轨…";
        } else if (manual && s.manualMode != null) {
            statusSummary = "本次播放已手动切换：" + s.manualMode.label;
        } else if (bypassed) {
            statusSummary = "本次播放已退出自动接管";
        } else if (autoActive) {
            statusSummary = "自动接管生效中";
        } else {
            statusSummary = "原生选轨";
        }

        MenuTakeoverState takeover = new MenuTakeoverState(autoActive, bypassed, manual, overrideId, statusSummary);
        return new MenuPlaybackSnapshot(rendered, candidates, takeover, s.switchable, s.switchUnavailableReason, s.sessionId);
    }

    private static String formatCandidateSubtitle(PlaybackSession.FormatInfo cf) {
        List<String> parts = new ArrayList<>(4);
        if (cf.bitDepth > 0) parts.add(cf.bitDepth + "-bit");
        if (cf.sampleRate > 0) {
            float khz = cf.sampleRate / 1000f;
            parts.add((khz % 1f == 0f ? Integer.toString((int) khz) : String.format(Locale.US, "%.1f", khz)) + " kHz");
        }
        if (cf.bitrate > 0) parts.add((cf.bitrate / 1000) + " kb/s");
        String codec = displayCodec(cf.mimeType, cf.codecs, "alac");
        if (codec != null && !codec.isEmpty()) parts.add(codec);
        return String.join(" · ", parts);
    }

    private static String modeSubtitleFallback(Mode mode) {
        switch (mode) {
            case HI_RES: return "ALAC · 高于 48 kHz";
            case LOSSLESS: return "ALAC · 最高 48 kHz";
            case ATMOS: return "Dolby Atmos";
            case HIGH: return "AAC · 至少 256 kb/s";
            case EFFICIENT: return "AAC · 低于 256 kb/s";
            default: return "";
        }
    }

    private static MenuQualityTier adaptMode(Mode mode, String mime, String codecs, int hz, int bps) {
        if (mode != null) {
            switch (mode) {
                case EFFICIENT: return MenuQualityTier.EFFICIENT;
                case HIGH: return MenuQualityTier.HIGH;
                case LOSSLESS: return MenuQualityTier.LOSSLESS;
                case HI_RES: return MenuQualityTier.HI_RES;
                case ATMOS: return MenuQualityTier.ATMOS;
                default: break;
            }
        }
        return classifyRawFormat(mime, codecs, "alac", hz, bps);
    }

    private static MenuQualityTier classifyRawFormat(String mime, String codecs, String alac, int hz, int bps) {
        if ("audio/eac3-joc".equals(mime) || "audio/eac3".equals(mime) || "audio/ac3".equals(mime)
                || "ec-3".equals(codecs) || "ac-3".equals(codecs)) {
            return MenuQualityTier.ATMOS;
        }
        if ("audio/alac".equals(mime) || (alac != null && alac.equals(codecs))) {
            return hz > 48000 ? MenuQualityTier.HI_RES : MenuQualityTier.LOSSLESS;
        }
        if ("audio/mp4a-latm".equals(mime) || "audio/mp4a".equals(mime)) {
            if (bps > 0 && bps < 256000) return MenuQualityTier.EFFICIENT;
            return MenuQualityTier.HIGH;
        }
        return MenuQualityTier.OTHER;
    }

    private static String displayCodec(String mime, String codecs, String alac) {
        if ("audio/eac3-joc".equals(mime) || "ec-3".equals(codecs)) return "Dolby Atmos";
        if ("audio/eac3".equals(mime) || "audio/ac3".equals(mime) || "ac-3".equals(codecs)) return "Dolby Audio";
        if ("audio/alac".equals(mime) || (alac != null && alac.equals(codecs))) return "ALAC";
        if ("audio/mp4a-latm".equals(mime) || "audio/mp4a".equals(mime)) return "AAC";
        return codecs != null && !codecs.isEmpty() ? codecs : mime;
    }

    private MenuPlaybackSnapshot pullAndStoreSnapshot() {
        MenuPlaybackSnapshot pulled = safePullSnapshot(dataProvider);
        if (pulled != null) {
            this.snapshot = pulled;
        }
        return this.snapshot;
    }

    private static MenuPlaybackSnapshot safePullSnapshot(MenuDataProvider provider) {
        if (provider == null) return null;
        try {
            return provider.currentSnapshot();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private final class DelegatingActionCallback implements MenuActionDelegate {
        @Override
        public MenuActionResult onSelectCandidate(long sessionId, MenuTrackCandidate candidate) {
            return actionDelegate.onSelectCandidate(sessionId, candidate);
        }

        @Override
        public MenuActionResult onExitTakeoverForCurrentPlay(long sessionId) {
            return actionDelegate.onExitTakeoverForCurrentPlay(sessionId);
        }

        @Override
        public boolean onOpenAudioQualitySettings(android.content.Context hostContext) {
            return actionDelegate.onOpenAudioQualitySettings(hostContext);
        }

        @Override
        public void onMaterialFallbackExhausted(String reason) {
            actionDelegate.onMaterialFallbackExhausted(reason);
        }
    }

    private final class StreamSelectionDelegate implements MenuActionDelegate {
        @Override
        public MenuActionResult onSelectCandidate(long sessionId, MenuTrackCandidate candidate) {
            StreamSelection sel = boundSelection;
            if (sel == null) {
                return MenuActionResult.rejected("选轨服务未启用");
            }
            Mode target;
            try {
                target = Mode.valueOf(candidate.id);
            } catch (IllegalArgumentException e) {
                return MenuActionResult.rejected("无法识别目标音质：" + candidate.title);
            }
            PlaybackSession.SwitchResult res = sel.selectMode(sessionId, target);
            MenuPlaybackSnapshot updated = res.snapshot != null ? adaptSessionSnapshot(res.snapshot) : null;
            return res.isAccepted()
                    ? MenuActionResult.accepted(res.reason, updated)
                    : MenuActionResult.rejected(res.reason);
        }

        @Override
        public MenuActionResult onExitTakeoverForCurrentPlay(long sessionId) {
            StreamSelection sel = boundSelection;
            if (sel == null) {
                return MenuActionResult.rejected("选轨服务未启用");
            }
            PlaybackSession.SwitchResult res = sel.restoreNative(sessionId);
            MenuPlaybackSnapshot updated = res.snapshot != null ? adaptSessionSnapshot(res.snapshot) : null;
            return res.isAccepted()
                    ? MenuActionResult.accepted(res.reason, updated)
                    : MenuActionResult.rejected(res.reason);
        }

        @Override
        public void onMaterialFallbackExhausted(String reason) {
            runtime.log("音质菜单材质不可用，需要协调方确认替代方案：" + reason, null);
        }
    }
}
