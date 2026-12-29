package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginRegistration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Coordinator-facing entry point for Apple Music player quality badge binding, extended badges
 * (Standard / High Quality / Dolby), short-press full menu, and iOS Quick Actions long-press
 * anchored menu.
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
    private final HostResolver resolver;
    private final DolbyCapabilityManager dolbyCapability;
    private final PlayerBadgeResources resources;
    private final Object lock = new Object();

    private volatile MenuDataProvider dataProvider;
    private volatile MenuActionDelegate actionDelegate;
    private volatile MenuConfig config = MenuConfig.defaults();
    private volatile MenuPlaybackSnapshot baseSnapshot = MenuPlaybackSnapshot.empty();
    private volatile MenuPlaybackSnapshot snapshot = baseSnapshot;
    private volatile SpatialBadgeBridge.ExternalSpatialState externalSpatialBadge =
            SpatialBadgeBridge.ExternalSpatialState.INACTIVE;
    private volatile boolean installed;
    private volatile boolean closed;

    private MenuOverlayHost overlayHost;
    private PlayerBadgeBinder badgeBinder;

    // Optional StreamSelection bridge state (when wired via configure(Settings, StreamSelection)).
    private volatile StreamSelection boundSelection;
    private PluginRegistration selectionListenerReg;
    private AutoCloseable dolbyListenerReg;

    // Lightweight read-only ExoMediaPlayer format observer used when EXTENDED_BADGE is enabled
    // without an active StreamSelection instance.
    private volatile PlaybackObserver fallbackObserver;

    /**
     * Creates a lazy integration handle for {@code QualityPlugin}; hooks are installed on first
     * {@link #configure(Settings, StreamSelection)} call.
     */
    public MenuIntegration(PluginContext runtime) {
        this(runtime, new HostResolver(runtime), null);
    }

    MenuIntegration(PluginContext runtime, HostResolver resolver) {
        this(runtime, resolver, null);
    }

    MenuIntegration(PluginContext runtime, HostResolver resolver, DolbyCapabilityManager dolbyCapability) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.resolver = resolver != null ? resolver : new HostResolver(runtime);
        this.dolbyCapability = dolbyCapability;
        this.resources = new PlayerBadgeResources(
                runtime.getHostPackageName(),
                runtime.getHostClassLoader(),
                this.resolver);
        this.dataProvider = null;
        this.actionDelegate = new StreamSelectionDelegate();
        initComponents();
    }

    private MenuIntegration(
            PluginContext runtime,
            MenuConfig initialConfig,
            MenuDataProvider dataProvider,
            MenuActionDelegate actionDelegate) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.resolver = new HostResolver(runtime);
        this.dolbyCapability = null;
        this.resources = new PlayerBadgeResources(
                runtime.getHostPackageName(),
                runtime.getHostClassLoader(),
                this.resolver);
        this.config = initialConfig != null ? initialConfig : MenuConfig.defaults();
        this.dataProvider = Objects.requireNonNull(dataProvider, "dataProvider");
        this.actionDelegate = Objects.requireNonNull(actionDelegate, "actionDelegate");
        MenuPlaybackSnapshot initial = safePullSnapshot(dataProvider);
        if (initial != null) storeBase(initial);
        initComponents();
    }

    private void initComponents() {
        this.overlayHost = new MenuOverlayHost(
                runtime,
                resources,
                new DelegatingActionCallback(),
                updated -> {
                    if (updated != null) updateSnapshot(updated);
                    return kotlin.Unit.INSTANCE;
                });
        this.badgeBinder = new PlayerBadgeBinder(
                runtime,
                resolver,
                resources,
                overlayHost,
                () -> this.config,
                () -> this.snapshot,
                this::pullAndStoreSnapshot,
                () -> this.externalSpatialBadge.active && !usbDefersSpatial());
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
            this.config = nextConfig;
            ensureBinderInstalled();
            rebindSelectionLocked(selection, nextConfig.extendedBadgesEnabled);
            overlayHost.updateConfig(nextConfig);
            if (selection != null) {
                MenuPlaybackSnapshot adapted = adaptBound(selection);
                storeBase(adapted);
                ensureDolbyObserverLocked();
            } else {
                closeDolbyObserverLocked();
            }
            refreshViews();
        }
    }

    static MenuConfig fromSettings(Settings settings) {
        if (settings == null) return MenuConfig.defaults();
        return new MenuConfig(
                settings.enabled(Settings.Feature.EXTENDED_BADGE),
                settings.enabled(Settings.Feature.QUICK_MENU),
                settings.enabled(Settings.Feature.FAST_MENU),
                false,
                false,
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
        storeBase(next != null ? next : MenuPlaybackSnapshot.empty());
        refreshViews();
    }

    static MenuPlaybackSnapshot applyExternalBadgeOverride(MenuPlaybackSnapshot base,
            SpatialBadgeBridge.ExternalSpatialState external) {
        if (external == null || !external.active) return base;
        return new MenuPlaybackSnapshot(external.toRenderedFormat(base.renderedFormat.playbackQueueId),
                base.orderedCandidates, base.takeoverState, base.canSwitchTrack,
                base.switchUnavailableReason, base.sessionId);
    }

    private boolean usbDefersSpatial() {
        return dolbyCapability != null && dolbyCapability.deferSpatialForUsb();
    }

    private synchronized void storeBase(MenuPlaybackSnapshot next) {
        baseSnapshot = next;
        StreamSelection selection = boundSelection;
        SpatialBadgeBridge.ExternalSpatialState se = externalSpatialBadge;
        if (usbDefersSpatial()) {
            snapshot = next;
            return;
        }
        if (selection != null && se.version == 2) {
            PlaybackSession.Snapshot current = selection.snapshot();
            if (current.item != null && !current.item.storeId.isEmpty() && !se.activeFor(current.item.storeId)) {
                snapshot = next;
                return;
            }
        }
        snapshot = applyExternalBadgeOverride(next, se);
    }

    void updateExternalSpatialBadge(SpatialBadgeBridge.ExternalSpatialState next) {
        synchronized (this) {
            if (closed || externalSpatialBadge.equals(next)) return;
            externalSpatialBadge = next;
            StreamSelection selection = boundSelection;
            storeBase(selection == null ? baseSnapshot : adaptBound(selection));
        }
        refreshViews();
    }

    private void refreshViews() {
        overlayHost.updateSnapshot(this::getSnapshot);
        refreshBinderIfReady();
    }

    /**
     * Pulls the latest snapshot from {@link MenuDataProvider} and refreshes bound badges and open menu.
     */
    public void refresh() {
        if (closed) return;
        pullAndStoreSnapshot();
        refreshViews();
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

    void setLyricsTimer(LyricsControls timer) {
        overlayHost.setLyricsTimer(timer);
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
            Throwable failure = QualityPlugin.closeSteps(
                    this::closeSelectionBindingLocked, this::closeDolbyObserverLocked,
                    this::closeFallbackFormatObserversLocked, badgeBinder::close, overlayHost::close);
            if (failure != null) throw new IllegalStateException("Menu cleanup unconfirmed", failure);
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
                this.dataProvider = () -> adaptBound(selection);
                selectionListenerReg = selection.addListener(sessionSnap -> {
                    if (closed || boundSelection != selection || !selection.isCurrent(sessionSnap)) return;
                    updateSnapshot(adaptBound(selection, sessionSnap));
                });
            } else {
                this.dataProvider = null;
                storeBase(MenuPlaybackSnapshot.empty());
            }
        }
        if (selection == null && needFormatForBadge) ensureFallbackFormatObserversLocked();
        else closeFallbackFormatObserversLocked();
    }

    private void closeSelectionBindingLocked() {
        if (selectionListenerReg != null) {
            try { selectionListenerReg.close(); } catch (Throwable ignored) {}
            selectionListenerReg = null;
        }
        boundSelection = null;
    }

    private MenuPlaybackSnapshot adaptBound(StreamSelection selection) {
        return adaptBound(selection, selection.snapshot());
    }

    private MenuPlaybackSnapshot adaptBound(StreamSelection selection, PlaybackSession.Snapshot snap) {
        return adaptSessionSnapshot(snap, dolbyCapability == null ? null : dolbyCapability.currentSnapshot(),
                externalSpatialBadge, selection.currentRoute().order);
    }

    private void ensureDolbyObserverLocked() {
        if (dolbyCapability == null || dolbyListenerReg != null) return;
        dolbyListenerReg = dolbyCapability.observe(capSnap -> {
            if (closed) return;
            StreamSelection sel = boundSelection;
            if (sel != null) updateSnapshot(adaptSessionSnapshot(sel.snapshot(), capSnap,
                    externalSpatialBadge, sel.currentRoute().order));
        });
    }

    private void closeDolbyObserverLocked() {
        if (dolbyListenerReg != null) {
            try { dolbyListenerReg.close(); } catch (Throwable ignored) {}
            dolbyListenerReg = null;
        }
    }

    private void closeFallbackFormatObserversLocked() {
        if (fallbackObserver != null) {
            try { fallbackObserver.close(); } catch (Throwable ignored) {}
            fallbackObserver = null;
        }
    }

    /**
     * Observes ExoMediaPlayer read-only format events when EXTENDED_BADGE is enabled without
     * an active StreamSelection, so Standard / High Quality / Dolby badges still reflect actual
     * rendered format without fabricating state.
     */
    private void ensureFallbackFormatObserversLocked() throws Exception {
        if (fallbackObserver != null) return;
        PlaybackObserver observer = new PlaybackObserver(runtime, "菜单扩展标识", (player, qid, pbState, ready, fmt, periodReset) -> {
            if (closed || boundSelection != null || fmt == null) return;
            boolean playingOrReady = pbState == 3 || (pbState == 2 && ready);
            if (!playingOrReady) return;
            PlaybackObserver active = fallbackObserver;
            String alac = active != null ? active.codecs.alac : "alac";
            MenuQualityTier tier = AudioFormatUtil.classifyTier(fmt.mime, fmt.codecs, alac, fmt.sampleRate, fmt.bitrate);
            String codecLabel = AudioFormatUtil.displayCodec(fmt.mime, fmt.codecs, alac);
            MenuRenderedFormat rendered = new MenuRenderedFormat(
                    tier, codecLabel, fmt.sampleRate, fmt.bitDepth, fmt.bitrate,
                    null, null, null, qid, true);
            MenuPlaybackSnapshot next = new MenuPlaybackSnapshot(
                    rendered,
                    Collections.emptyList(),
                    MenuTakeoverState.inactive(),
                    false,
                    "快捷选轨未开启");
            updateSnapshot(next);
        });
        try {
            observer.install();
            fallbackObserver = observer;
        } catch (Throwable failure) {
            try { observer.close(); }
            catch (Throwable cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    static MenuPlaybackSnapshot adaptSessionSnapshot(PlaybackSession.Snapshot s) {
        return adaptSessionSnapshot(s, true);
    }

    static MenuPlaybackSnapshot adaptSessionSnapshot(PlaybackSession.Snapshot s, boolean allowDolbyCandidate) {
        return adaptSessionSnapshot(s, allowDolbyCandidate, SpatialBadgeBridge.ExternalSpatialState.INACTIVE, Settings.TIERS);
    }

    static MenuPlaybackSnapshot adaptSessionSnapshot(PlaybackSession.Snapshot s, boolean allowDolbyCandidate,
            SpatialBadgeBridge.ExternalSpatialState se, List<Mode> order) {
        return adaptSessionSnapshot(s, allowDolbyCandidate, se, order, false);
    }

    static MenuPlaybackSnapshot adaptSessionSnapshot(PlaybackSession.Snapshot s, DolbyCapabilityManager.Snapshot caps,
            SpatialBadgeBridge.ExternalSpatialState se, List<Mode> order) {
        return adaptSessionSnapshot(s, caps == null || caps.nativeStreaming(), se, order,
                caps != null && caps.isUsbSpatialBlocked());
    }

    private static MenuPlaybackSnapshot adaptSessionSnapshot(PlaybackSession.Snapshot s, boolean allowDolbyCandidate,
            SpatialBadgeBridge.ExternalSpatialState se, List<Mode> order, boolean blocked) {
        if (s == null) return MenuPlaybackSnapshot.empty();
        String track = s.item == null ? "" : s.item.storeId;
        boolean manualAtmos = s.controlMode == PlaybackSession.ControlMode.MANUAL && s.manualMode == Mode.ATMOS;
        boolean inject = !blocked && !allowDolbyCandidate && se.ready && s.item != null && s.item.isSong()
                && (se.probed(track, "AVAILABLE") || se.activeFor(track));
        boolean spatialSelected = inject && (se.activeFor(track) || manualAtmos);
        PlaybackSession.FormatInfo fmt = s.actualFormat;
        long queueId = s.item != null ? s.item.queueId : -1L;
        MenuRenderedFormat rendered;
        if (fmt != null && s.hasItem()) {
            MenuQualityTier tier = AudioFormatUtil.adaptMode(fmt.mode, fmt.mimeType, fmt.codecs, fmt.sampleRate, fmt.bitrate);
            String codecLabel = AudioFormatUtil.displayCodec(fmt.mimeType, fmt.codecs, "alac");
            rendered = new MenuRenderedFormat(
                    tier, codecLabel, fmt.sampleRate, fmt.bitDepth, fmt.bitrate,
                    null, null, null, queueId, true);
        } else {
            rendered = inject ? new MenuRenderedFormat(MenuQualityTier.NONE, null, 0, 0, 0,
                    null, null, null, queueId, false) : MenuRenderedFormat.inactive();
        }

        Mode currentMode = fmt != null ? fmt.mode : null;
        if (currentMode == null && inject && s.selectedFormat != null) currentMode = s.selectedFormat.mode;
        boolean local = inject && s.item.downloaded;
        if (local && currentMode == null) currentMode = s.bestStereoMode(null);
        List<MenuTrackCandidate> candidates = new ArrayList<>();
        if (s.availableModes != null) {
            for (Mode mode : s.availableModes) {
                if (!allowDolbyCandidate && mode == Mode.ATMOS) continue;
                boolean singBlocked = s.singStereoOnly && mode == Mode.ATMOS;
                PlaybackSession.FormatInfo cf = s.candidateFormats != null ? s.candidateFormats.get(mode) : null;
                boolean isSelected = !singBlocked && !spatialSelected && (s.manualMode != null && !manualAtmos
                        ? s.manualMode == mode : currentMode == mode);
                String subtitle = cf != null ? formatCandidateSubtitle(cf) : modeSubtitleFallback(mode);
                List<PlaybackSession.FormatInfo> rates = singBlocked ? null : s.rateFormats.get(mode);
                List<MenuTrackCandidate> options = Collections.emptyList();
                if (rates != null && rates.size() > 1) {
                    options = new ArrayList<>(rates.size());
                    List<String> labels = new ArrayList<>(rates.size());
                    for (PlaybackSession.FormatInfo rate : rates) {
                        String label = java.math.BigDecimal.valueOf(rate.sampleRate, 3).stripTrailingZeros().toPlainString();
                        labels.add(label);
                        options.add(new MenuTrackCandidate(
                                mode.name() + ":" + rate.sampleRate,
                                AudioFormatUtil.adaptMode(mode, rate.mimeType, rate.codecs, rate.sampleRate, rate.bitrate),
                                label + " kHz", formatCandidateSubtitle(rate),
                                rate.sampleRate, rate.bitDepth, rate.bitrate,
                                AudioFormatUtil.displayCodec(rate.mimeType, rate.codecs, "alac"),
                                isSelected && fmt != null && currentMode == mode && fmt.sampleRate == rate.sampleRate,
                                true, null, Collections.emptyList(), mode.name()));
                    }
                    subtitle = "多采样率 · " + String.join(" / ", labels) + " kHz";
                }
                String tag = singBlocked ? "人声分离中"
                        : isSelected && s.controlMode == PlaybackSession.ControlMode.MANUAL && s.manualMode == mode
                        ? (s.switching ? "切换中" : "本次手动") : isSelected ? "当前" : null;
                candidates.add(new MenuTrackCandidate(
                        mode.name(),
                        AudioFormatUtil.adaptMode(mode, cf != null ? cf.mimeType : null, cf != null ? cf.codecs : null,
                                cf != null ? cf.sampleRate : 0, cf != null ? cf.bitrate : 0),
                        local && currentMode == mode ? "本地曲目" : mode.label,
                        subtitle,
                        cf != null ? cf.sampleRate : 0,
                        cf != null ? cf.bitDepth : 0,
                        cf != null ? cf.bitrate : 0,
                        cf != null ? AudioFormatUtil.displayCodec(cf.mimeType, cf.codecs, "alac") : null,
                        isSelected,
                        !singBlocked && (!inject || s.switchable || currentMode == mode),
                        tag, options));
            }
        }

        if (blocked && (se.probed(track, "AVAILABLE") || se.activeFor(track) || s.availableModes.contains(Mode.ATMOS))) {
            candidates.add(new MenuTrackCandidate(Mode.ATMOS.name(), MenuQualityTier.ATMOS, Mode.ATMOS.label,
                    StreamSelection.USB_BLOCKED, 48000, 0, 0, "Dolby Atmos", false, false, "USB 限制"));
            candidates.sort(java.util.Comparator.comparingInt(c -> order.indexOf(Mode.valueOf(c.id))));
        }
        if (inject) {
            if (local && currentMode != null && currentMode != Mode.ATMOS && !s.availableModes.contains(currentMode)) {
                candidates.add(new MenuTrackCandidate(currentMode.name(),
                        AudioFormatUtil.adaptMode(currentMode, null, null, 0, 0), "本地曲目",
                        fmt == null ? modeSubtitleFallback(currentMode) : formatCandidateSubtitle(fmt),
                        0, 0, 0, null, !spatialSelected, true, spatialSelected ? null : "当前"));
            }
            int bps = se.probeTrackId.equals(track) ? se.probeBitrate : 0;
            String subtitle = "48 kHz · Dolby Atmos" + (bps > 0 ? " · " + bps / 1000 + " kb/s" : "")
                    + " · SpatialEnhancer";
            String tag = s.singStereoOnly ? "人声分离中" : manualAtmos ? (s.switching ? "切换中" : "本次手动")
                    : spatialSelected ? "当前" : null;
            candidates.add(new MenuTrackCandidate(Mode.ATMOS.name(), MenuQualityTier.ATMOS, Mode.ATMOS.label,
                    subtitle, 48000, 0, bps, "Dolby Atmos", spatialSelected, !s.singStereoOnly && se.canTakeover, tag));
            candidates.sort(java.util.Comparator.comparingInt(c -> order.indexOf(Mode.valueOf(c.id))));
            if (local && candidates.size() == 1) {
                // The menu can be enabled after a local period was selected. No known
                // stereo tier yet, but handing the existing clock back is still safe.
                candidates.add(new MenuTrackCandidate("LOCAL", MenuQualityTier.OTHER, "本地曲目",
                        "已下载 · 使用本地音轨", 0, 0, 0, null, !spatialSelected, true, spatialSelected ? null : "当前"));
            }
        }

        boolean autoActive = s.automaticApplied || spatialSelected && !manualAtmos;
        boolean bypassed = s.nativeBypassed || s.controlMode == PlaybackSession.ControlMode.NATIVE_BYPASS;
        boolean manual = s.controlMode == PlaybackSession.ControlMode.MANUAL;
        String overrideId = manual && s.manualMode != null ? s.manualMode.name() : null;
        String statusSummary;
        if (s.switching) {
            statusSummary = "正在切换音轨…";
        } else if (manual && s.manualMode != null) {
            statusSummary = "本次播放已手动切换：" + s.manualMode.label;
        } else if (bypassed) {
            statusSummary = "本次使用默认音质";
        } else if (inject && !se.canTakeover && !se.unavailableReason.isEmpty()) {
            statusSummary = se.unavailableReason;
        } else if (autoActive) {
            statusSummary = "按音质优先顺序播放";
        } else {
            statusSummary = "使用默认音质";
        }

        MenuTakeoverState takeover = new MenuTakeoverState(autoActive, bypassed, manual, overrideId, statusSummary,
                !allowDolbyCandidate && se.ready);
        return new MenuPlaybackSnapshot(rendered, candidates, takeover, s.switchable || inject,
                inject ? null : s.switchUnavailableReason, s.sessionId);
    }

    static String formatCandidateSubtitle(PlaybackSession.FormatInfo cf) {
        List<String> parts = new ArrayList<>(3);
        String khzText = null;
        if (cf.sampleRate > 0) {
            float khz = cf.sampleRate / 1000f;
            khzText = (khz % 1f == 0f ? Integer.toString((int) khz) : String.format(Locale.US, "%.1f", khz)) + " kHz";
        }
        if (cf.bitDepth > 0 && khzText != null) {
            parts.add(cf.bitDepth + " 位/" + khzText);
        } else if (cf.bitDepth > 0) {
            parts.add(cf.bitDepth + " 位");
        } else if (khzText != null) {
            parts.add(khzText);
        }
        String codec = AudioFormatUtil.displayCodec(cf.mimeType, cf.codecs, "alac");
        if (codec != null && !codec.isEmpty()) parts.add(codec);
        if (cf.bitrate > 0) parts.add((cf.bitrate / 1000) + " kb/s");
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

    private MenuPlaybackSnapshot pullAndStoreSnapshot() {
        MenuPlaybackSnapshot pulled = safePullSnapshot(dataProvider);
        if (pulled != null) {
            storeBase(pulled);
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
            if ("LOCAL".equals(candidate.id)) return onExitTakeoverForCurrentPlay(sessionId);
            Mode target;
            try {
                target = Mode.valueOf(candidate.parentId != null ? candidate.parentId : candidate.id);
            } catch (IllegalArgumentException e) {
                return MenuActionResult.rejected("无法识别目标音质：" + candidate.title);
            }
            PlaybackSession.SwitchResult res = sel.selectMode(sessionId, target,
                    candidate.parentId != null ? candidate.sampleRateHz : 0);
            MenuPlaybackSnapshot updated = res.snapshot != null
                    ? adaptBound(sel) : null;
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
            MenuPlaybackSnapshot updated = res.snapshot != null
                    ? adaptBound(sel) : null;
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
