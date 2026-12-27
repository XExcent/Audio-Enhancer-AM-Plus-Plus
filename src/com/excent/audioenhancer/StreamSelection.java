package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.*;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Shared stream-selection runtime for Apple Music (structural ExoPlayer/PlayerTrackSelector targets).
 *
 * <p>Serves both automatic quality selection and interactive per-song quality switching
 * through a single hook owner with on-demand registration and full reverse rollback via
 * {@link HookGroup#close()}.
 */
final class StreamSelection implements AutoCloseable {
    private static final String PLAY = "com.apple.android.music.playback.";
    private static final String EXO = "com.google.android.exoplayer2.";
    private static final String SELECT = EXO + "trackselection.DefaultTrackSelector";
    private static final String NO_TRACK_MESSAGE = "无可选择的音轨，已停止播放";

    private final PluginContext runtime;
    private final Supplier<Settings> settingsSupplier;
    private final DolbyCapabilityManager dolbyCapability;
    private final boolean ownsDolbyCapability;
    private final PlaybackSession session;

    private final Object lifecycleLock = new Object();
    private final HookGroup sharedRegistrations;
    private final HookGroup stopRegistrations;
    private boolean stopHandlerInstalled;
    private HostTargets targets;

    private boolean configured;
    private volatile boolean started;
    private volatile boolean installed;
    private volatile boolean automaticEnabled;
    private volatile boolean interactiveEnabled;
    private volatile boolean singGuardEnabled;

    private final AtomicReference<WeakReference<Object>> activePlayerRef = new AtomicReference<>();
    private final AtomicReference<WeakReference<Object>> lastPlayerContextRef = new AtomicReference<>();
    private final ThreadLocal<SelectionFrame> passes = new ThreadLocal<>();
    private final WeakHashMap<Object, CapturedSourceCtor> capturedSourceCtors = new WeakHashMap<>();

    private static final class CapturedSourceCtor {
        final Constructor<?> ctor;
        final Object[] args;

        CapturedSourceCtor(Constructor<?> ctor, Object[] args) {
            this.ctor = ctor;
            this.args = args;
        }
    }

    StreamSelection(PluginContext runtime, Supplier<Settings> settings) {
        this(runtime, settings, null);
    }

    StreamSelection(
            PluginContext runtime,
            Supplier<Settings> settings,
            DolbyCapabilityManager dolbyCapability) {
        this(runtime, settings, dolbyCapability, new AtomicLong());
    }

    StreamSelection(PluginContext runtime, Supplier<Settings> settings, DolbyCapabilityManager dolbyCapability,
                    AtomicLong commands) {
        session = new PlaybackSession(commands);
        session.addListener(ignored -> { syncSpatialTimeout(); cancelResolvedHostReloadWatchdog(); });
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        sharedRegistrations = new HookGroup(runtime);
        stopRegistrations = new HookGroup(runtime);
        this.settingsSupplier = Objects.requireNonNull(settings, "settings");
        if (dolbyCapability != null) {
            this.dolbyCapability = dolbyCapability;
            this.ownsDolbyCapability = false;
        } else {
            this.dolbyCapability = new DolbyCapabilityManager(runtime);
            this.ownsDolbyCapability = true;
        }
    }

    void start() throws Exception {
        synchronized (lifecycleLock) {
            if (started) return;
            if (targets == null) {
                targets = HostTargets.resolve(runtime.getHostClassLoader());
            }
            if (!configured) {
                Settings initial = safeSettings();
                automaticEnabled = initial.enabled(Settings.Feature.QUALITY);
                interactiveEnabled = initial.enabled(Settings.Feature.QUICK_MENU)
                        || initial.enabled(Settings.Feature.FAST_MENU)
                        || initial.enabled(Settings.Feature.EXTENDED_BADGE);
                singGuardEnabled = initial.enabled(Settings.Feature.SING);
            }
            started = true;
            try {
                reconcileHooksLocked();
            } catch (Throwable error) {
                started = false;
                throw error instanceof Exception ? (Exception) error : new RuntimeException(error);
            }
        }
    }

    void configure(boolean automatic, boolean interactive) {
        configure(automatic, interactive, singGuardEnabled);
    }

    void configure(boolean automatic, boolean interactive, boolean singGuard) {
        synchronized (lifecycleLock) {
            configured = true;
            boolean prevAuto = automaticEnabled;
            boolean prevInteractive = interactiveEnabled;
            boolean prevSingGuard = singGuardEnabled;
            automaticEnabled = automatic;
            interactiveEnabled = interactive;
            singGuardEnabled = singGuard;
            if (!started) return;
            try {
                reconcileHooksLocked();
            } catch (Throwable error) {
                automaticEnabled = prevAuto;
                interactiveEnabled = prevInteractive;
                singGuardEnabled = prevSingGuard;
                try {
                    reconcileHooksLocked();
                } catch (Throwable rollbackError) {
                    closeAllLocked();
                    runtime.log("音质选轨回滚失败，已释放注册", rollbackError);
                }
                runtime.log("音质选轨配置切换失败", error);
                throw new IllegalStateException("音质选轨配置切换失败", error);
            }
        }
    }

    @Override public void close() {
        synchronized (lifecycleLock) {
            started = false;
            syncSpatialTimeout();
            closeAllLocked();
        }
        if (ownsDolbyCapability) {
            dolbyCapability.close();
        }
    }

    PlaybackSession.Snapshot snapshot() {
        return session.snapshot();
    }

    Settings.Route currentRoute() {
        WeakReference<Object> ref = lastPlayerContextRef.get();
        Object context = ref == null ? null : ref.get();
        try {
            if (context != null && targets != null) return streamingRoute(context);
        } catch (Exception ignored) {}
        return safeSettings().effective(Settings.Scene.WIFI);
    }

    static boolean preferSpatial(Settings.Route route, Collection<Mode> modes) {
        for (Mode tier : route.active()) {
            if (tier == Mode.ATMOS) return true;
            // A timeline event often precedes manifest discovery. Do not take over
            // before we know whether the higher stereo preference is satisfiable.
            if (modes.isEmpty()) return false;
            if (modes.contains(tier)) return false;
        }
        return false;
    }

    boolean canCorrectSingPosition(PlaybackSession.Snapshot before) {
        PlaybackSession.Snapshot now = snapshot();
        if (before == null || before.sessionId != now.sessionId || now.switching || now.singStereoOnly
                || now.isPlayingDolby() || before.item == null || now.item == null
                || before.item.queueId != now.item.queueId) return false;
        SpatialBadgeBridge.ExternalSpatialState se = dolbyCapability.externalSpatial();
        if (se.active || "RESOLVING".equals(se.phase) || "STARTING".equals(se.phase)) return false;
        String policy = spatialPolicy(now);
        return !SpatialBadgeBridge.ATMOS.equals(policy) && !SpatialBadgeBridge.PREFER.equals(policy);
    }

    static final String USB_BLOCKED = "USB 独占已禁止空间音频（可在 SE 开启「允许 USB 独占输出空间音频」）";

    private static boolean encodedDolby(PlaybackSession.Snapshot snap) {
        PlaybackSession.FormatInfo format = snap.actualFormat != null ? snap.actualFormat : snap.selectedFormat;
        return format != null && (format.mode == Mode.ATMOS || AudioFormatUtil.isDolby(format.mimeType, format.codecs));
    }

    // Only reprepare when the encoded track itself has to change. Switching
    // between SE and an existing stereo clock requires no host seek/reload.
    void onUsbPathChanged(boolean previouslySystem) {
        if (!started || !dolbyCapability.usbActive()) return;
        PlaybackSession.Snapshot now = snapshot();
        if (now.item == null || !now.item.isStreamingAutoEligible() || now.singStereoOnly || now.switching
                || now.actualFormat == null && now.selectedFormat == null) return;
        boolean system = dolbyCapability.currentSnapshot().systemFallback();
        if (encodedDolby(now)) {
            if (system) return;
        } else if (!system || previouslySystem || !automaticEnabled || now.manualMode != null
                || now.nativeBypassed || !preferSpatial(currentRoute(), now.availableModes)) {
            return;
        }
        refreshHostSwitchAvailability(activePlayer());
        PlaybackSession.ReloadRequest reload = session.requestUsbReselection(now.sessionId, system);
        if (reload != null) executeHostReload(reload);
    }

    boolean bypassUsbForNativeDolby(PlaybackSession.Snapshot snap) {
        if (snap == null || snap.item == null || snap.singStereoOnly || !dolbyCapability.usbActive()) return false;
        return encodedDolby(snap) && dolbyCapability.currentSnapshot().systemFallback();
    }

    String spatialPolicy(PlaybackSession.Snapshot snap) {
        if (snap.singStereoOnly) return SpatialBadgeBridge.SING;
        if (dolbyCapability.deferSpatialForUsb()) return SpatialBadgeBridge.DEFER;
        if (snap.nativeBypassed) return SpatialBadgeBridge.BYPASS;
        if (snap.manualMode != null) {
            if (snap.manualMode != Mode.ATMOS) return SpatialBadgeBridge.STEREO;
            return dolbyCapability.isSoftwareDolbySupported() ? SpatialBadgeBridge.ATMOS : SpatialBadgeBridge.DEFER;
        }
        if (session.failedSpatial(snap.sessionId)) return SpatialBadgeBridge.DEFER;
        if (!automaticEnabled) return SpatialBadgeBridge.FOLLOW;
        return snap.item != null && snap.item.isStreamingAutoEligible() && dolbyCapability.isSoftwareDolbySupported()
                && preferSpatial(currentRoute(), snap.availableModes) ? SpatialBadgeBridge.PREFER : SpatialBadgeBridge.DEFER;
    }

    private static final long SPATIAL_TIMEOUT_MS = 15_000L;
    private final Object timeoutLock = new Object();
    private android.os.Handler timeoutHandler;
    private Runnable spatialTimeout;
    private long armedCommand = -1;

    private void syncSpatialTimeout() {
        synchronized (timeoutLock) {
            long cmd = started ? session.pendingSpatialCommand() : -1;
            if (armedCommand == cmd) return;
            if (spatialTimeout != null) timeoutHandler.removeCallbacks(spatialTimeout);
            armedCommand = cmd;
            spatialTimeout = null;
            if (cmd < 0) return;
            long id = snapshot().sessionId;
            if (timeoutHandler == null) timeoutHandler = new android.os.Handler(android.os.Looper.getMainLooper());
            spatialTimeout = () -> {
                if (started && session.expireSpatial(id, cmd) && session.failedSpatial(id))
                    android.widget.Toast.makeText(runtime.getApplication(),
                            "空间音频切换超时，已恢复原音轨", android.widget.Toast.LENGTH_LONG).show();
            };
            timeoutHandler.postDelayed(spatialTimeout, SPATIAL_TIMEOUT_MS);
        }
    }

    void onSpatialChanged(SpatialBadgeBridge.ExternalSpatialState se) {
        long requestedSession = snapshot().sessionId;
        String error = session.acknowledgeSpatial(dolbyCapability.deferSpatialForUsb()
                ? SpatialBadgeBridge.ExternalSpatialState.INACTIVE : se);
        if (error != null) {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                if (session.failedSpatial(requestedSession))
                    android.widget.Toast.makeText(runtime.getApplication(), error, android.widget.Toast.LENGTH_LONG).show();
            });
        }
    }

    void invalidateSelectionPolicy() { session.invalidateSelectionPolicy(); }

    String selectionRecord() {
        return session.selectionRecord();
    }

    PluginRegistration addListener(Consumer<PlaybackSession.Snapshot> listener) {
        Runnable remove = session.addListener(listener);
        return remove::run;
    }

    PlaybackSession.SwitchResult selectMode(long expectedSessionId, Mode mode) {
        return selectMode(expectedSessionId, mode, 0);
    }

    PlaybackSession.SwitchResult selectMode(long expectedSessionId, Mode mode, int rateHz) {
        refreshHostSwitchAvailability(activePlayer());
        SpatialBadgeBridge.ExternalSpatialState se = dolbyCapability.externalSpatial();
        if (mode == Mode.ATMOS && dolbyCapability.currentSnapshot().isUsbSpatialBlocked()) {
            return new PlaybackSession.SwitchResult(PlaybackSession.SwitchResult.Status.MODE_UNAVAILABLE,
                    expectedSessionId, session.snapshot(), USB_BLOCKED);
        }
        if (mode == Mode.ATMOS && rateHz == 0 && se.version == 2 && (dolbyCapability.isSoftwareDolbySupported()
                || !dolbyCapability.usbActive() && !dolbyCapability.isHardwareDolbySupported())) {
            return session.requestSpatial(expectedSessionId, se);
        }
        if (mode == Mode.ATMOS && !dolbyCapability.nativeStreaming(activeSelectorAudioCapabilities())) {
            return new PlaybackSession.SwitchResult(
                    PlaybackSession.SwitchResult.Status.MODE_UNAVAILABLE,
                    expectedSessionId,
                    session.snapshot(),
                    "当前设备或音频路径不支持原生 Dolby Atmos");
        }
        PlaybackSession.Item item = session.snapshot().item;
        PlaybackSession.ReloadRequest req = session.requestManualMode(expectedSessionId, mode, rateHz,
                se.version == 2 && item != null && se.activeFor(item.storeId));
        if (!req.needsHostReload) {
            return req.result;
        }
        return executeHostReload(req);
    }

    private Object activeSelectorAudioCapabilities() {
        return activeSelectorAudioCapabilities(targets, null);
    }

    private Object activeSelectorAudioCapabilities(HostTargets t, Object playerContext) {
        Object player = activePlayer();
        if (t == null || player == null || t.exoTrackSelector == null || t.selectorAudioCapabilities == null) {
            return null;
        }
        try {
            Object selector = t.exoTrackSelector.get(player);
            if (selector == null
                    || (playerContext != null && t.selectorPlayerContext.get(selector) != playerContext)) {
                return null;
            }
            return t.selectorAudioCapabilities.get(selector);
        } catch (Throwable ignored) {
            return null;
        }
    }

    PlaybackSession.SwitchResult restoreNative(long expectedSessionId) {
        refreshHostSwitchAvailability(activePlayer());
        PlaybackSession.ReloadRequest req = session.requestRestoreNative(expectedSessionId, dolbyCapability.externalSpatial().ready);
        if (!req.needsHostReload) {
            return req.result;
        }
        return executeHostReload(req);
    }

    void releaseSingForTransition() {
        session.releaseSingForTransition();
    }

    PlaybackSession.SwitchResult setSingStereoOnly(boolean enable) {
        return setSingStereoOnly(enable, 0L);
    }

    /**
     * Temporarily switches Dolby Atmos playback to the best stereo track while Sing vocal
     * separation is active, and restores the original track policy when Sing stops.
     * Never modifies persisted AM++ or Apple Music Dolby settings.
     *
     * @param waitReloadMs optional bounded wait (e.g. during module teardown) so an Atmos-restore
     *                     reload finishes on the player thread before hooks are closed.
     */
    PlaybackSession.SwitchResult setSingStereoOnly(boolean enable, long waitReloadMs) {
        refreshHostSwitchAvailability(activePlayer());
        Settings.Route preferredRoute = null;
        if (automaticEnabled) {
            try {
                WeakReference<Object> pcRef = lastPlayerContextRef.get();
                Object pc = pcRef == null ? null : pcRef.get();
                if (pc != null && targets != null) {
                    preferredRoute = streamingRoute(pc);
                } else {
                    Settings s = safeSettings();
                    preferredRoute = s.effective(Settings.Scene.WIFI);
                }
            } catch (Throwable ignored) {}
        }
        PlaybackSession.ReloadRequest req = session.requestSingStereoMode(enable, preferredRoute);
        if (!req.needsHostReload) {
            return req.result;
        }
        return executeHostReload(req, waitReloadMs);
    }

    private void reconcileHooksLocked() throws Exception {
        boolean needShared = automaticEnabled || interactiveEnabled || singGuardEnabled || dolbyCapability.usbActive();
        if (!needShared) {
            closeAllLocked();
            return;
        }
        if (!installed) sharedRegistrations.requireInstallAllowed();
        if (targets == null) {
            targets = HostTargets.resolve(runtime.getHostClassLoader());
        }

        boolean installedNow = false;
        if (!installed) {
            try {
                installSharedHooks(targets, sharedRegistrations);
                installedNow = true;
            } catch (Throwable error) {
                closeGroupQuietly(sharedRegistrations);
                throw error instanceof Exception ? (Exception) error : new RuntimeException(error);
            }
        }

        if (automaticEnabled && !stopHandlerInstalled) {
            try {
                // Check before invoking the host registration API, not only when adding its result.
                stopRegistrations.requireInstallAllowed();
                stopRegistrations.add(PlaybackNotifications.installStopHandler(runtime));
                stopHandlerInstalled = true;
            } catch (Throwable error) {
                if (installedNow) closeGroupQuietly(sharedRegistrations);
                throw error instanceof Exception ? (Exception) error : new RuntimeException(error);
            }
        } else if (!automaticEnabled && stopHandlerInstalled) {
            try { stopRegistrations.close(); }
            finally { stopHandlerInstalled = false; }
        }

        if (installedNow) installed = true;

        session.setConfiguration(true, automaticEnabled, interactiveEnabled);
        refreshHostSwitchAvailability(activePlayer());
    }

    private void closeAllLocked() {
        installed = false;
        closeGroupQuietly(stopRegistrations);
        stopHandlerInstalled = false;
        closeGroupQuietly(sharedRegistrations);
        synchronized (playerAuthority) {
            activePlayerRef.set(null);
            pendingActivation = null;
            latestPrepare = null;
            retiredPlayers.clear();
            authoritativeActivation = false;
            ambiguousBootstrap = false;
        }
        cancelHostReloadWatchdog();
        passes.remove();
        synchronized (capturedSourceCtors) {
            capturedSourceCtors.clear();
        }
        session.setConfiguration(false, false, false);
    }

    private CapturedSourceCtor lookupCapturedSourceCtor(Object source) {
        if (source == null) return null;
        synchronized (capturedSourceCtors) {
            return capturedSourceCtors.get(source);
        }
    }

    private static void closeGroupQuietly(HookGroup group) {
        try {
            group.close();
        } catch (Throwable ignored) {
            // Best-effort cleanup on rollback or teardown.
        }
    }

    private Settings safeSettings() {
        Settings current = settingsSupplier.get();
        return current != null ? current : Settings.defaults();
    }

    private Settings.Route streamingRoute(Object playerContext) throws Exception {
        Settings snapshot = safeSettings();
        boolean wifi = (boolean) targets.isConnectedToWifi.invoke(playerContext);
        return snapshot.effective(wifi ? Settings.Scene.WIFI : Settings.Scene.CELLULAR);
    }

    private Object activePlayer() {
        WeakReference<Object> ref = activePlayerRef.get();
        return ref == null ? null : ref.get();
    }

    // Only explicit queue activation may replace an established player. Decoder,
    // state, selection and terminal events are observations, not ownership grants.
    private final Object playerAuthority = new Object();
    private final List<WeakReference<Object>> retiredPlayers = new ArrayList<>();
    // Method observers are paired on the invoking thread; a stack pairs nested
    // invocations without confusing a returning older prepare for a newer intent.
    // The global token is assigned on entry, never on completion.
    private static final class PrepareInvocation {
        final WeakReference<Object> player;
        final long sequence;
        final boolean eligible, priorUsable;
        final long priorQueue;
        final WeakReference<Object> priorItem, priorSource;
        PrepareInvocation(Object player, long sequence, boolean eligible, boolean priorUsable,
                          long priorQueue, Object priorItem, Object priorSource) {
            this.player = new WeakReference<>(player);
            this.sequence = sequence;
            this.eligible = eligible;
            this.priorUsable = priorUsable;
            this.priorQueue = priorQueue;
            this.priorItem = new WeakReference<>(priorItem);
            this.priorSource = new WeakReference<>(priorSource);
        }
    }
    private final ThreadLocal<ArrayDeque<PrepareInvocation>> prepareCalls =
            ThreadLocal.withInitial(ArrayDeque::new);
    private long prepareSequence;
    private PrepareInvocation latestPrepare, pendingActivation;
    private boolean authoritativeActivation;
    private volatile boolean ambiguousBootstrap;

    private boolean usablePlayerSnapshot(Object player) {
        try {
            int state = targets.exoPlaybackState.getInt(player);
            return (state == 2 || state == 3) && targets.exoPlaybackQueueId.getLong(player) >= 0
                    && targets.exoCurrentQueueItem.get(player) != null
                    && targets.exoPlaybackWindowCount.getInt(player) > 0
                    && targets.exoTrackSelector.get(player) != null;
        } catch (ReflectiveOperationException | RuntimeException unavailable) { return false; }
    }

    private PrepareInvocation capturePrepare(Object player, boolean eligible) {
        long sequence = eligible ? ++prepareSequence : -1L;
        if (!eligible) return new PrepareInvocation(player, sequence, false, false, -1L, null, null);
        try {
            return new PrepareInvocation(player, sequence, true, usablePlayerSnapshot(player),
                    targets.exoPlaybackQueueId.getLong(player), targets.exoCurrentQueueItem.get(player),
                    targets.exoMediaSource.get(player));
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            // Without a trustworthy baseline, a successful void return is not activation evidence.
            return new PrepareInvocation(player, sequence, false, false, -1L, null, null);
        }
    }

    private boolean confirmsPreparedActivation(Object player, PrepareInvocation invocation) {
        if (!usablePlayerSnapshot(player)) return false;
        if (!invocation.priorUsable) return true;
        try {
            // Do not treat the old, still-usable predecessor snapshot as evidence
            // that a new prepare actually committed. A new queue/item/source is required.
            return targets.exoPlaybackQueueId.getLong(player) != invocation.priorQueue
                    || targets.exoCurrentQueueItem.get(player) != invocation.priorItem.get()
                    || targets.exoMediaSource.get(player) != invocation.priorSource.get();
        } catch (ReflectiveOperationException | RuntimeException unavailable) { return false; }
    }

    private boolean acceptPlayer(Object player, boolean explicitActivation) {
        if (!installed || player == null || targets == null || !targets.exoMediaPlayer.isInstance(player)) return false;
        synchronized (playerAuthority) {
            Object current = activePlayer();
            boolean prepared = pendingActivation != null && pendingActivation == latestPrepare
                    && pendingActivation.player.get() == player;
            boolean verifiedActivation = prepared && confirmsPreparedActivation(player, pendingActivation);
            if (current == player && !ambiguousBootstrap) {
                if (verifiedActivation) { authoritativeActivation = true; pendingActivation = null; }
                return true;
            }
            retiredPlayers.removeIf(ref -> ref.get() == null);
            if (!verifiedActivation) {
                if (ambiguousBootstrap || retiredPlayers.stream().anyMatch(ref -> ref.get() == player)
                        || !usablePlayerSnapshot(player)) return false;
                if (current != null) {
                    // Two coherent players without explicit activation evidence: neither
                    // callback arrival order nor playWhenReady identifies the primary.
                    if (!authoritativeActivation) {
                        retiredPlayers.add(new WeakReference<>(current));
                        activePlayerRef.set(null);
                        ambiguousBootstrap = true;
                        session.onExternalQueueReset();
                    }
                    return false;
                }
            }
            if (current != null) retiredPlayers.add(new WeakReference<>(current));
            retiredPlayers.removeIf(ref -> ref.get() == player);
            activePlayerRef.set(new WeakReference<>(player));
            authoritativeActivation = verifiedActivation;
            ambiguousBootstrap = false;
            if (verifiedActivation) pendingActivation = null;
            session.onExternalQueueReset();
            refreshHostSwitchAvailability(player);
            return true;
        }
    }

    private void refreshHostSwitchAvailability(Object player) {
        HostTargets t = this.targets;
        if (!started || !installed || t == null) {
            session.setHostSwitchAvailability(false, "选轨入口未启用");
            return;
        }
        if (t.reload == null) {
            session.setHostSwitchAvailability(false, t.reloadUnavailableReason);
            return;
        }
        if (player == null) {
            session.setHostSwitchAvailability(false, "播放器尚未就绪");
            return;
        }
        try {
            int state = t.exoPlaybackState.getInt(player);
            int windowCount = t.exoPlaybackWindowCount.getInt(player);
            boolean dynamic = t.exoCurrentWindowDynamic.getBoolean(player);
            Object mediaSource = t.exoMediaSource.get(player);
            Object innerPlayer = t.exoInnerPlayer.get(player);
            Object eventHandler = t.exoEventHandler.get(player);
            if (innerPlayer == null || eventHandler == null) {
                session.setHostSwitchAvailability(false, "播放器内部调度句柄不可用");
            } else if (dynamic) {
                session.setHostSwitchAvailability(false, "直播流不支持切换音质");
            } else if (state == 1 || state == 4 || mediaSource == null || windowCount <= 0) {
                session.setHostSwitchAvailability(false, "当前播放状态下无法切换音质");
            } else {
                session.setHostSwitchAvailability(true, null);
            }
        } catch (Throwable error) {
            session.setHostSwitchAvailability(false, "读取播放器状态失败：" + error.getClass().getSimpleName());
        }
    }

    private PlaybackSession.SwitchResult failReload(PlaybackSession.ReloadRequest req, String reason) {
        SpatialBadgeBridge.ExternalSpatialState se = dolbyCapability.externalSpatial();
        PlaybackSession.Item item = req.result.snapshot.item;
        boolean restore = !dolbyCapability.deferSpatialForUsb() && se.ready && se.canTakeover && item != null
                && !se.probed(item.storeId, "UNAVAILABLE");
        return session.failReload(req, reason, restore);
    }

    private static final long HOST_RELOAD_TIMEOUT_MS = 15000L;
    private android.os.Handler hostReloadWatchdog;
    private Runnable reloadTimeout;
    private PlaybackSession.ReloadRequest watchedReload;
    private synchronized void cancelHostReloadWatchdog() {
        if (reloadTimeout != null && hostReloadWatchdog != null) hostReloadWatchdog.removeCallbacks(reloadTimeout);
        reloadTimeout = null;
        watchedReload = null;
    }
    private synchronized void cancelResolvedHostReloadWatchdog() {
        PlaybackSession.ReloadRequest req = watchedReload;
        if (req != null && !session.isReloadCurrent(req.sessionId, req.reloadToken, req.queueId))
            cancelHostReloadWatchdog();
    }
    private synchronized void armHostReloadWatchdog(PlaybackSession.ReloadRequest req) {
        cancelHostReloadWatchdog();
        if (!session.isReloadCurrent(req.sessionId, req.reloadToken, req.queueId)) return;
        watchedReload = req;
        if (hostReloadWatchdog == null) hostReloadWatchdog = new android.os.Handler(android.os.Looper.getMainLooper());
        reloadTimeout = () -> {
            if (session.expireHostReload(req)) runtime.log("音质重载未收到宿主确认，已解除等待", null);
        };
        hostReloadWatchdog.postDelayed(reloadTimeout, HOST_RELOAD_TIMEOUT_MS);
    }

    private PlaybackSession.SwitchResult executeHostReload(PlaybackSession.ReloadRequest req) {
        return executeHostReload(req, 0L);
    }

    private PlaybackSession.SwitchResult executeHostReload(PlaybackSession.ReloadRequest req, long waitReloadMs) {
        HostTargets t = this.targets;
        Object exoPlayer = activePlayer();
        if (t == null || t.reload == null) {
            return failReload(req, t == null ? "选轨目标未初始化" : t.reloadUnavailableReason);
        }
        if (exoPlayer == null) {
            return failReload(req, "播放器尚未就绪");
        }
        try {
            Object eventHandler = t.exoEventHandler.get(exoPlayer);
            if (eventHandler == null) {
                return failReload(req, "播放器事件处理器不可用");
            }
            CountDownLatch done = waitReloadMs > 0L ? new CountDownLatch(1) : null;
            Runnable reloadAction = () -> {
                try {
                    performHostReloadOnPlayerThread(t, exoPlayer, req);
                } finally {
                    if (done != null) done.countDown();
                }
            };
            armHostReloadWatchdog(req);
            boolean posted = (boolean) t.reload.handlerPost.invoke(eventHandler, reloadAction);
            if (!posted) {
                return failReload(req, "播放已结束，请重新播放后再试");
            }
            if (done != null) {
                try {
                    done.await(waitReloadMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            return req.result;
        } catch (Throwable error) {
            runtime.log("派发音质切换重载失败", error);
            return failReload(req, "无法切换音质，请重试");
        }
    }

    private void performHostReloadOnPlayerThread(HostTargets t, Object exoPlayer, PlaybackSession.ReloadRequest req) {
        if (!session.isReloadCurrent(req.sessionId, req.reloadToken, req.queueId)) return;
        boolean hostMutationStarted = false;
        try {
            if (!started || !installed || activePlayer() != exoPlayer) {
                failReload(req, "播放器已更改，请重新选择音质");
                return;
            }
            long liveQueueId = t.exoPlaybackQueueId.getLong(exoPlayer);
            int state = t.exoPlaybackState.getInt(exoPlayer);
            int windowCount = t.exoPlaybackWindowCount.getInt(exoPlayer);
            boolean dynamic = t.exoCurrentWindowDynamic.getBoolean(exoPlayer);
            Object innerPlayer = t.exoInnerPlayer.get(exoPlayer);
            if (liveQueueId != req.queueId) {
                failReload(req, "播放队列已更改，请重新选择音质");
                return;
            }
            if (innerPlayer == null || dynamic || state == 1 || state == 4 || windowCount <= 0) {
                failReload(req, "播放状态已更改，请重新打开音质菜单");
                return;
            }
            long posMs = (long) t.exoGetCurrentPosition.invoke(exoPlayer);
            long durationMs = (long) t.exoGetDuration.invoke(exoPlayer);
            Object currentSource = t.exoMediaSource.get(exoPlayer);
            CapturedSourceCtor captured = lookupCapturedSourceCtor(currentSource);
            Object replacement = t.reload.createReplacementMediaSource(t, exoPlayer, currentSource, captured);
            if (activePlayer() != exoPlayer || !session.isReloadCurrent(req.sessionId, req.reloadToken, req.queueId)
                    || t.exoPlaybackQueueId.getLong(exoPlayer) != req.queueId
                    || t.exoMediaSource.get(exoPlayer) != currentSource) {
                failReload(req, "播放源已更改，请重新选择音质");
                return;
            }
            hostMutationStarted = true;
            t.exoMediaSource.set(exoPlayer, replacement);
            // Verified 1626 ExoPlayerImpl.prepare(source, resetPosition, resetState=false):
            // cleanly tears down renderers & MediaPeriods (avoiding ProtectedSampleStream NPE) while
            // preserving timeline, playbackQueueId, and playWhenReady.
            // Guard against 1626 PlaybackAssetMediaPeriod.selectTracks ms-vs-us startPosition bug:
            // when posMs * 1000 < durationMs (early in the track), resetPosition=true restarts at 0
            // instead of feeding posMs * 1000 into PlaybackAssetMediaPeriod.startPosition.
            boolean earlyMsUsBugWindow = posMs > 0L && durationMs > 0L && posMs * 1000L < durationMs;
            if (t.reload.prepareMode == ReloadTargets.PrepareMode.SET_SOURCE_RESET_BOOL) {
                t.reload.exoSetMediaSource.invoke(innerPlayer, replacement, Boolean.valueOf(earlyMsUsBugWindow));
                t.reload.exoPrepare.invoke(innerPlayer);
            } else if (t.reload.prepareMode == ReloadTargets.PrepareMode.SET_SOURCE_START_MS) {
                long startMs = earlyMsUsBugWindow ? 0L : Math.max(0L, posMs);
                t.reload.exoSetMediaSource.invoke(innerPlayer, replacement, Long.valueOf(startMs));
                t.reload.exoPrepare.invoke(innerPlayer);
            } else {
                t.reload.exoPrepare.invoke(innerPlayer, replacement, Boolean.valueOf(earlyMsUsBugWindow), Boolean.FALSE);
            }
        } catch (Throwable error) {
            Throwable root = error instanceof InvocationTargetException && error.getCause() != null
                    ? error.getCause() : error;
            runtime.log("执行音质切换重载失败", root);
            failReload(req, "无法切换音质，请重试");
        } finally {
            if (hostMutationStarted && !session.isReloadIdentityCurrent(req) && activePlayer() == exoPlayer) {
                session.noteStaleReloadMutation(req);
                schedulePolicyCorrection(t, exoPlayer);
            }
        }
    }

    private SelectionFrame currentFrame() {
        SelectionFrame frame = passes.get();
        return frame != null && session.isSelectionPolicyCurrent(frame.plan) ? frame : null;
    }

    private void installSharedHooks(HostTargets t, HookGroup out) {
        PluginHooks hooks = runtime.getHooks();

        // 1. BaseMediaPlayerContext policy hooks (non-exclusive for coexistence).
        out.add(hooks.hook(t.shouldStreamHlsAlways, false, new PluginHook() {
            @Override public void before(PluginCall call) {
                if (needsHlsDiscovery(t, call.getReceiver())) {
                    call.returnResult(Boolean.TRUE);
                }
            }
        }));
        out.add(hooks.hook(t.getAudioQualitySetting, false, new PluginHook() {
            @Override public void before(PluginCall call) {
                try {
                    Object result = policyAudioQuality(t, call.getReceiver());
                    if (result != null) call.returnResult(result);
                } catch (Throwable error) {
                    runtime.log("读取音频质量策略失败", error);
                }
            }
        }));
        out.add(hooks.hook(t.getDolbyAtmosState, false, new PluginHook() {
            @Override public void before(PluginCall call) {
                try {
                    Object result = policyAtmosState(t, call.getReceiver());
                    if (result != null) call.returnResult(result);
                } catch (Throwable error) {
                    runtime.log("读取空间音频策略失败", error);
                }
            }
        }));
        out.add(hooks.hook(t.isLosslessEnabledBase, false, new PluginHook() {
            @Override public void before(PluginCall call) {
                try {
                    Boolean result = policyLosslessEnabled(t, call.getReceiver());
                    if (result != null) call.returnResult(result);
                } catch (Throwable error) {
                    runtime.log("读取无损策略失败", error);
                }
            }
        }));
        out.add(hooks.hook(t.getHlsVariant, PluginHooks.PRIORITY_HIGH, false, new PluginHook() {
            @Override public void before(PluginCall call) {
                try {
                    Object[] args = call.getArguments();
                    boolean flag = args.length > 0 && args[0] instanceof Boolean && (Boolean) args[0];
                    Integer result = policyVariant(t, call.getReceiver(), flag, true);
                    if (result != null) call.returnResult(result);
                } catch (Throwable error) {
                    runtime.log("读取 HLS 变体策略失败", error);
                }
            }
        }));
        out.add(hooks.hook(t.getPreferredVariant, PluginHooks.PRIORITY_HIGH, false, new PluginHook() {
            @Override public void before(PluginCall call) {
                try {
                    Object[] args = call.getArguments();
                    boolean flag = args.length > 0 && args[0] instanceof Boolean && (Boolean) args[0];
                    Integer result = policyVariant(t, call.getReceiver(), flag, false);
                    if (result != null) call.returnResult(result);
                } catch (Throwable error) {
                    runtime.log("读取首选变体策略失败", error);
                }
            }
        }));

        // 1b. Unblock MediaHlsAssetCache dedicated single-variant playlist pinning for online
        //     streaming while preserving real offline downloads and offline cached playback.
        if (t.hlsGetDedicateDownloadedPlaylist != null) {
            out.add(hooks.hook(t.hlsGetDedicateDownloadedPlaylist, false, new PluginHook() {
                @Override public void before(PluginCall call) {
                    if (!automaticEnabled && !interactiveEnabled && !singGuardEnabled) return;
                    try {
                        Object factory = call.getReceiver();
                        if (factory == null) return;
                        Object dlInfo = t.hlsFactoryDownloadInfo.get(factory);
                        if (dlInfo != null && (boolean) t.hlsDownloadInfoIsValid.invoke(dlInfo)) {
                            return;
                        }
                        Object pc = t.hlsFactoryPlayerContext.get(factory);
                        if (pc == null || !(boolean) t.canMakeNetworkRequest.invoke(pc)
                                || !needsHlsDiscovery(t, pc)) {
                            return;
                        }
                        call.returnResult(null);
                    } catch (Throwable error) {
                        runtime.log("解除 HLS 缓存单轨锁定失败", error);
                    }
                }
            }));
        }

        // A downstream call may re-enter with the same period ID, or fail while
        // constructing its frame. Hide the outer frame for the entire nested call.
        out.add(hooks.intercept(t.mappingSelectTracks, false, chain -> {
            SelectionFrame previous = passes.get();
            passes.remove();
            try {
                Object selector = chain.getThisObject();
                if (t.playerTrackSelector.isInstance(selector)) {
                    try {
                        Object[] args = chain.getArgs();
                        synchronized (playerAuthority) {
                            if (acceptPlayer(t.selectorPlayer.get(selector), false))
                                passes.set(beginSelectionFrame(t, selector, (Object[]) args[0], args[1], args[2]));
                        }
                    } catch (Throwable error) {
                        runtime.log("准备选轨上下文失败", error);
                    }
                }
                return chain.proceed();
            } finally {
                SelectionFrame completed = passes.get();
                if (previous != null && installed) passes.set(previous);
                else passes.remove();
                if (completed != null && completed.hostMutated
                        && !session.isSelectionPolicyCurrent(completed.plan)) {
                    // Don't prepare while this renderer-thread selection is still returning.
                    // Wait for the active format/timeline/READY observer to prove a usable host.
                    try {
                        if (t.selectorPlayer.get(completed.selector) == activePlayer())
                            session.noteStaleHostMutation(completed.plan, completed.queueId, completed.windowSeq);
                    } catch (Throwable failure) {
                        runtime.log("无法确认过期选轨所属播放器", failure);
                    }
                }
            }
        }));

        // 3. PlayerTrackSelector.findRenderer hook: steers TrackGroup to a renderer that actually
        //    supports the chosen Mode (e.g. SVMediaCodecAudioRenderer for Atmos, SVAudioRendererV2 for ALAC).
        out.add(hooks.hook(t.findRenderer, false, new PluginHook() {
            @Override public void before(PluginCall call) {
                try {
                    SelectionFrame frame = currentFrame();
                    if (frame == null || frame.selector != call.getReceiver()) return;
                    if (frame.plannedCandidate == null) return;
                    if (!frame.stereoEnforced
                            && frame.effectiveDecision != PlaybackSession.ControlMode.MANUAL
                            && frame.effectiveDecision != PlaybackSession.ControlMode.AUTOMATIC) return;
                    Object[] args = call.getArguments();
                    if (args.length < 2) return;
                    Object trackGroup = args[1];
                    if (trackGroup == frame.plannedCandidate.group) {
                        commitSelectionMutation(frame, () -> call.returnResult(frame.plannedCandidate.renderer));
                    }
                } catch (Throwable error) {
                    runtime.log("路由音频渲染器失败", error);
                }
            }
        }));

        // 4. DefaultTrackSelector.selectAllTracks hook: applies manual or automatic track selection.
        out.add(hooks.hook(t.selectAllTracks, false, new PluginHook() {
            @Override public void after(PluginCall call) {
                try {
                    if (call.getThrowable() != null || !t.playerTrackSelector.isInstance(call.getReceiver())) return;
                    SelectionFrame frame = currentFrame();
                    if (frame == null || frame.selector != call.getReceiver()) return;
                    if (!frame.stereoEnforced
                            && frame.effectiveDecision != PlaybackSession.ControlMode.MANUAL
                            && frame.effectiveDecision != PlaybackSession.ControlMode.AUTOMATIC) {
                        return;
                    }
                    applyTrackSelection(t, call, frame);
                } catch (Throwable error) {
                    runtime.log("应用音轨选择失败", error);
                }
            }
        }));

        // 5. DefaultTrackSelector.selectTracks hook: validates effective track, updates host
        //    targetedTrackFormat, and atomically publishes candidates & selection to PlaybackSession.
        out.add(hooks.hook(t.defaultSelectTracks, false, new PluginHook() {
            @Override public void after(PluginCall call) {
                try {
                    if (call.getThrowable() != null || !t.playerTrackSelector.isInstance(call.getReceiver())) return;
                    SelectionFrame frame = currentFrame();
                    if (frame == null || frame.selector != call.getReceiver()) return;
                    finalizeTrackSelection(t, call, frame);
                } catch (Throwable error) {
                    runtime.log("记录选轨结果失败", error);
                }
            }
        }));

        // 6. ExoMediaPlayer read-only lifecycle & format observers (zero modification, safe coexistence).
        out.add(hooks.observe(t.exoOnAudioInputFormatChanged, new PluginObserver() {
            @Override public void after(PluginObservation call) {
                try { synchronized (playerAuthority) {
                    Object player = call.getReceiver();
                    if (!acceptPlayer(player, false)) return;
                    Object[] args = call.getArguments();
                    Object fmt = t.exoFormatHasPeriodArg
                            ? (args.length >= 2 ? args[1] : null)
                            : (args.length >= 1 ? args[0] : null);
                    if (fmt == null) return;
                    long queueId = t.exoFormatHasPeriodArg && args.length >= 1 && args[0] instanceof Long
                            ? (Long) args[0]
                            : 0L;
                    if (queueId <= 0L && player != null) {
                        long liveQueueId = t.exoPlaybackQueueId.getLong(player);
                        if (liveQueueId > 0L) queueId = liveQueueId;
                    }
                    if (queueId < 0L) return;
                    if (player != null && !session.snapshot().hasItem()) {
                        syncPlayerPositionEvent(t, player, -1, true);
                    }
                    Object selector = player != null ? t.exoTrackSelector.get(player) : null;
                    PlaybackSession.FormatInfo info = toFormatInfo(t, selector, fmt);
                    PlaybackSession.Snapshot mismatch = session.onAudioInputFormatChanged(queueId, info);
                    if (mismatch != null) warnRateChange(mismatch.sessionId, mismatch.lastSelectionRecord);
                    if (session.hasStaleActivePolicy()) schedulePolicyCorrection(t, player);
                }} catch (Throwable error) {
                    runtime.log("监听解码格式变化失败", error);
                }
            }
        }));
        out.add(hooks.observe(t.exoOnPositionDiscontinuity, new PluginObserver() {
            @Override public void after(PluginObservation call) {
                try { synchronized (playerAuthority) {
                    Object player = call.getReceiver();
                    if (!acceptPlayer(player, false)) return;
                    Object[] args = call.getArguments();
                    if (args.length < 1 || !(args[0] instanceof Integer) || player == null) return;
                    syncPlayerPositionEvent(t, player, (Integer) args[0], false);
                }} catch (Throwable error) {
                    runtime.log("监听播放位置跳变失败", error);
                }
            }
        }));
        if (t.exoOnTimelineChanged != null) {
            out.add(hooks.observe(t.exoOnTimelineChanged, new PluginObserver() {
                @Override public void after(PluginObservation call) {
                    try { synchronized (playerAuthority) {
                        Object player = call.getReceiver();
                        if (!acceptPlayer(player, false)) return;
                        if (player != null) syncPlayerPositionEvent(t, player, -1, true);
                    }} catch (Throwable error) {
                        runtime.log("监听时间线更新失败", error);
                    }
                }
            }));
        }
        out.add(hooks.observe(t.exoOnPlayerStateChanged, new PluginObserver() {
            @Override public void after(PluginObservation call) {
                try { synchronized (playerAuthority) {
                    Object player = call.getReceiver();
                    if (!acceptPlayer(player, false)) return;
                    Object[] args = call.getArguments();
                    if (args.length < 2 || !(args[0] instanceof Boolean) || !(args[1] instanceof Integer)) return;
                    session.onPlayerStateChanged((Boolean) args[0], (Integer) args[1]);
                    if (session.hasStaleActivePolicy()) schedulePolicyCorrection(t, player);
                }} catch (Throwable error) {
                    runtime.log("监听播放状态变化失败", error);
                }
            }
        }));
        if (t.exoPrepareQueue != null) {
            out.add(hooks.observe(t.exoPrepareQueue, new PluginObserver() {
                @Override public void before(PluginObservation call) {
                    synchronized (playerAuthority) {
                        Object[] args = call.getArguments();
                        Object player = call.getReceiver();
                        boolean eligible = installed && player != null
                                && args.length >= 2 && args[1] instanceof Integer
                                && ((Integer) args[1]) != 7 && ((Integer) args[1]) != 8 && ((Integer) args[1]) != 9;
                        PrepareInvocation invocation = capturePrepare(player, eligible);
                        prepareCalls.get().push(invocation);
                        if (!eligible) return;
                        latestPrepare = invocation.eligible ? invocation : null;
                        // A newer invocation supersedes an unconsumed older grant even
                        // when the newer call eventually fails; no after may resurrect it.
                        pendingActivation = null;
                    }
                }
                @Override public void after(PluginObservation call) {
                    ArrayDeque<PrepareInvocation> calls = prepareCalls.get();
                    PrepareInvocation invocation = calls.poll();
                    if (calls.isEmpty()) prepareCalls.remove();
                    if (invocation == null || !invocation.eligible || invocation.player.get() != call.getReceiver()) return;
                    synchronized (playerAuthority) {
                        if (!installed || latestPrepare != invocation || invocation.sequence != prepareSequence) return;
                        if (call.getThrowable() != null) {
                            latestPrepare = null;
                            pendingActivation = null;
                            return;
                        }
                        Object player = invocation.player.get();
                        if (player == null) return;
                        if (player == activePlayer()) {
                            // Reset only for this successful latest same-player prepare.
                            // A stale/nested failure cannot discard the newer session.
                            authoritativeActivation = true;
                            pendingActivation = null;
                            session.onExternalQueueReset();
                        } else {
                            // For a new player a successful return is necessary but not
                            // sufficient: a coherent subsequent snapshot consumes the grant.
                            pendingActivation = invocation;
                        }
                    }
                }
            }));
        }
        if (t.exoOnPlaybackQueueChanged != null) {
            out.add(hooks.observe(t.exoOnPlaybackQueueChanged, new PluginObserver() {
                @Override public void before(PluginObservation call) {
                    try { synchronized (playerAuthority) {
                        if (acceptPlayer(call.getReceiver(), false)) session.onExternalQueueReset();
                    }} catch (Throwable error) {
                        runtime.log("监听队列变更失败", error);
                    }
                }
            }));
        }
        out.add(hooks.observe(t.exoStop, new PluginObserver() {
            @Override public void after(PluginObservation call) {
                try {
                    synchronized (playerAuthority) {
                        if (latestPrepare != null && latestPrepare.player.get() == call.getReceiver()) {
                            latestPrepare = null;
                            pendingActivation = null;
                        }
                        if (activePlayer() == call.getReceiver()) session.onPlayerStopped(false);
                    }
                } catch (Throwable error) {
                    runtime.log("监听播放停止失败", error);
                }
            }
        }));
        out.add(hooks.observe(t.exoRelease, new PluginObserver() {
            @Override public void after(PluginObservation call) {
                try {
                    synchronized (playerAuthority) {
                        Object current = activePlayer();
                        if (latestPrepare != null && latestPrepare.player.get() == call.getReceiver()) {
                            latestPrepare = null;
                            pendingActivation = null;
                        }
                        if (current == call.getReceiver()) {
                            retiredPlayers.add(new WeakReference<>(current));
                            activePlayerRef.set(null);
                            session.onPlayerStopped(true);
                        }
                    }
                } catch (Throwable error) {
                    runtime.log("监听播放器释放失败", error);
                }
            }
        }));
        if (t.reload != null) {
            for (Constructor<?> ctor : t.reload.queueMediaSourceCtors) {
                out.add(hooks.observe(ctor, new PluginObserver() {
                    @Override public void after(PluginObservation call) {
                        try {
                            if (call.getThrowable() != null) return;
                            Object instance = call.getReceiver();
                            Object[] rawArgs = call.getArguments();
                            if (instance == null || rawArgs == null) return;
                            synchronized (capturedSourceCtors) {
                                capturedSourceCtors.put(instance, new CapturedSourceCtor(ctor, rawArgs.clone()));
                            }
                        } catch (Throwable error) {
                            runtime.log("记录 PlaybackQueueMediaSource 构造参数失败", error);
                        }
                    }
                }));
            }
        }
    }

    private static final class EffectivePolicy {
        static final EffectivePolicy NATIVE = new EffectivePolicy(null, null);
        final Mode manualMode;
        final Settings.Route autoRoute;

        private EffectivePolicy(Mode manualMode, Settings.Route autoRoute) {
            this.manualMode = manualMode;
            this.autoRoute = autoRoute;
        }

        static EffectivePolicy manual(Mode mode) { return new EffectivePolicy(mode, null); }
        static EffectivePolicy auto(Settings.Route route) { return new EffectivePolicy(null, route); }
    }

    private boolean permitsContext(HostTargets t, Object playerContext) {
        if (playerContext == null || ambiguousBootstrap) return false;
        Object owner = activePlayer();
        if (owner == null) return true;
        try {
            Object selector = t.exoTrackSelector.get(owner);
            return selector != null && t.selectorPlayerContext.get(selector) == playerContext;
        } catch (ReflectiveOperationException | RuntimeException unavailable) { return false; }
    }

    private EffectivePolicy effectivePolicy(HostTargets t, Object playerContext) throws Exception {
        if (!permitsContext(t, playerContext)) return EffectivePolicy.NATIVE;
        SelectionFrame frame = currentFrame();
        if (frame == null || frame.plan.activeSession) lastPlayerContextRef.set(new WeakReference<>(playerContext));
        if (frame != null) {
            if (frame.effectiveDecision == PlaybackSession.ControlMode.NATIVE
                    || frame.effectiveDecision == PlaybackSession.ControlMode.NATIVE_BYPASS) {
                return EffectivePolicy.NATIVE;
            }
            if (frame.effectiveDecision == PlaybackSession.ControlMode.MANUAL && frame.plannedMode != null) {
                return EffectivePolicy.manual(frame.plannedMode);
            }
            if (frame.effectiveDecision == PlaybackSession.ControlMode.AUTOMATIC && frame.autoRoute != null) {
                return EffectivePolicy.auto(frame.autoRoute);
            }
            return EffectivePolicy.NATIVE;
        }
        PlaybackSession.PolicyOverride override = session.activePolicyOverride();
        if (override.mode == PlaybackSession.ControlMode.NATIVE_BYPASS) {
            return EffectivePolicy.NATIVE;
        }
        if (override.mode == PlaybackSession.ControlMode.MANUAL && override.manualMode != null) {
            return EffectivePolicy.manual(override.manualMode);
        }
        if (!automaticEnabled) return EffectivePolicy.NATIVE;
        Settings.Route route = streamingRoute(playerContext);
        // Apply the same fallback before the manifest is fetched as in the selector. Otherwise
        // requestStereo() would advertise efficient AAC and suppress the host's lossless setting.
        if (route.hasOnlyAtmosEnabled() && !dolbyCapability.isSoftwareDolbySupported()) {
            if (!dolbyCapability.nativeStreaming()
                    || !(boolean) t.isEnhancedAudioEnabled.invoke(playerContext)) {
                return EffectivePolicy.NATIVE;
            }
            // A preflight call can come from a different context than the active selector.
            Object caps = activeSelectorAudioCapabilities(t, playerContext);
            if (caps != null && !dolbyCapability.nativeStreaming(caps)) return EffectivePolicy.NATIVE;
        }
        return EffectivePolicy.auto(route);
    }

    private boolean needsHlsDiscovery(HostTargets t, Object playerContext) {
        if (!permitsContext(t, playerContext)) return false;
        // Menu and Sing discovery are independent of the saved automatic route.
        if (interactiveEnabled || singGuardEnabled) return true;
        if (!automaticEnabled) return false;
        try {
            return effectivePolicy(t, playerContext) != EffectivePolicy.NATIVE;
        } catch (Throwable error) {
            runtime.log("读取 HLS 发现策略失败", error);
            return false;
        }
    }

    private Object policyAudioQuality(HostTargets t, Object playerContext) throws Exception {
        EffectivePolicy policy = effectivePolicy(t, playerContext);
        if (policy.manualMode != null) return t.qualities.get(stereoCeilingFor(policy.manualMode));
        if (policy.autoRoute != null) return t.qualities.get(stereoCeiling(policy.autoRoute));
        return null;
    }

    private Object policyAtmosState(HostTargets t, Object playerContext) throws Exception {
        if (!permitsContext(t, playerContext)) return null;
        SelectionFrame frame = currentFrame();
        if ((frame != null && frame.excludeAtmos) || session.isSingStereoOnly()) {
            return t.dolbyOff;
        }
        if (!dolbyCapability.nativeStreaming()) {
            return dolbyCapability.usbActive() || dolbyCapability.isSoftwareDolbySupported() ? t.dolbyOff : null;
        }
        EffectivePolicy policy = effectivePolicy(t, playerContext);
        if (policy.manualMode != null) return policy.manualMode == Mode.ATMOS ? t.dolbyAlwaysOn : t.dolbyOff;
        if (policy.autoRoute != null) return policy.autoRoute.active().contains(Mode.ATMOS) ? t.dolbyAlwaysOn : t.dolbyOff;
        return null;
    }

    private Boolean policyLosslessEnabled(HostTargets t, Object playerContext) throws Exception {
        EffectivePolicy policy = effectivePolicy(t, playerContext);
        if (policy.manualMode != null) {
            boolean wantLossless = policy.manualMode == Mode.LOSSLESS || policy.manualMode == Mode.HI_RES;
            return wantLossless && (boolean) t.isEnhancedAudioEnabled.invoke(playerContext);
        }
        if (policy.autoRoute != null) {
            List<Mode> active = policy.autoRoute.active();
            return (active.contains(Mode.LOSSLESS) || active.contains(Mode.HI_RES)
                    || policy.autoRoute.hasOnlyAtmosEnabled() && dolbyCapability.isSoftwareDolbySupported())
                    && (boolean) t.isEnhancedAudioEnabled.invoke(playerContext);
        }
        return null;
    }

    private Integer policyVariant(HostTargets t, Object playerContext, boolean flag, boolean hls) throws Exception {
        if (!permitsContext(t, playerContext)) return null;
        SelectionFrame frame = currentFrame();
        boolean excludeAtmos = (frame != null && frame.excludeAtmos) || session.isSingStereoOnly();
        boolean nativeDolby = dolbyCapability.nativeStreaming();
        EffectivePolicy policy = effectivePolicy(t, playerContext);
        if (policy.manualMode != null) {
            if (!excludeAtmos && nativeDolby && policy.manualMode == Mode.ATMOS && (hls ? !flag : flag)
                    && (boolean) t.isEnhancedAudioEnabled.invoke(playerContext)) {
                return 4;
            }
            return (int) t.audioQualityGetValue.invoke(t.qualities.get(stereoCeilingFor(policy.manualMode)));
        }
        if (policy.autoRoute != null) {
            if (!excludeAtmos && nativeDolby && policy.autoRoute.active().contains(Mode.ATMOS) && (hls ? !flag : flag)
                    && (boolean) t.isEnhancedAudioEnabled.invoke(playerContext)) {
                return 4;
            }
            return (int) t.audioQualityGetValue.invoke(t.qualities.get(stereoCeiling(policy.autoRoute)));
        }
        if ((dolbyCapability.isSoftwareDolbySupported() || dolbyCapability.usbActive() && !nativeDolby) && playerContext != null) {
            // FOLLOW_NATIVE and NATIVE_BYPASS must keep Apple's stereo ceiling. An
            // unconfigured AE route is empty and would otherwise force efficient AAC.
            Object quality = t.getAudioQualitySetting.invoke(playerContext);
            if (!t.qualities.containsValue(quality)) quality = t.qualities.get(Mode.LOSSLESS);
            int value = (int) t.audioQualityGetValue.invoke(quality);
            return value == 4 ? (int) t.audioQualityGetValue.invoke(t.qualities.get(Mode.LOSSLESS)) : value;
        }
        if (excludeAtmos) {
            return (int) t.audioQualityGetValue.invoke(t.qualities.get(Mode.LOSSLESS));
        }
        return null;
    }

    private Mode stereoCeiling(Settings.Route route) {
        // Discover the best possible fallback even if Atmos is the only enabled tier.
        return route.hasOnlyAtmosEnabled() && dolbyCapability.isSoftwareDolbySupported()
                ? Mode.HI_RES : route.requestStereo();
    }

    private static Mode stereoCeilingFor(Mode mode) {
        return mode == Mode.ATMOS ? Mode.LOSSLESS : mode;
    }

    private boolean shouldPreferIdleRenderer(HostTargets t, Object selector) {
        if (t.selectorFadeControl == null
                || t.fadeControlIsCrossFadeEnabled == null
                || t.selectorShouldCrossFadeToNextItem == null) {
            return false;
        }
        try {
            Object fc = t.selectorFadeControl.get(selector);
            if (fc == null) return false;
            return (boolean) t.fadeControlIsCrossFadeEnabled.invoke(fc)
                    && (boolean) t.selectorShouldCrossFadeToNextItem.invoke(selector);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private SelectionFrame beginSelectionFrame(HostTargets t, Object selector, Object[] caps,
                                               Object trackGroupArray, Object periodId) throws Exception {
        Object pc = t.selectorPlayerContext.get(selector);
        long queueId = extractPeriodUid(t, periodId);
        long windowSeq = periodId == null ? PlaybackSession.UNSET_WINDOW_SEQ : t.periodWindowSeq.getLong(periodId);
        Object songObj = periodId == null ? null : t.getCurrentItem.invoke(selector, periodId);
        PlaybackSession.Item item = buildItem(t, queueId, songObj);

        PlaybackSession.SelectionPlan plan = session.planSelection(item, queueId, windowSeq);
        if (plan.activeSession && pc != null) lastPlayerContextRef.set(new WeakReference<>(pc));
        EnumMap<Mode, TrackCandidate> candidates = new EnumMap<>(Mode.class);
        // Host objects live only for this pass. Keep one winner for each known, supported Hz.
        EnumMap<Mode, Map<Integer, TrackCandidate>> byRate = new EnumMap<>(Mode.class);
        EnumMap<Mode, List<PlaybackSession.FormatInfo>> discoveredRates = new EnumMap<>(Mode.class);
        List<Mode> discoveredModes = Collections.emptyList();
        EnumMap<Mode, PlaybackSession.FormatInfo> discoveredFormats = new EnumMap<>(Mode.class);
        boolean deviceAtmos = false;
        boolean hostEnhanced = false;

        if (item != null && item.isSong() && caps != null && trackGroupArray != null) {
            Object params = t.getParameters.invoke(selector);
            Object audioCaps = t.selectorAudioCapabilities.get(selector);
            Object[] renderers = (Object[]) t.selectorRenderers.get(selector);
            hostEnhanced = (boolean) t.isEnhancedAudioEnabled.invoke(pc);
            deviceAtmos = item.downloaded ? dolbyCapability.isHardwareDolbySupported(audioCaps)
                    : dolbyCapability.nativeStreaming(audioCaps);
            // Keep supported native candidates for a live USB policy change. Eligibility
            // is checked again below and on every menu selection.
            boolean discoverAtmos = deviceAtmos || dolbyCapability.usbActive()
                    && dolbyCapability.isHardwareDolbySupported(audioCaps);
            boolean exceedConstraints = t.exceedAudioConstraints.getBoolean(params);
            boolean preferIdle = shouldPreferIdleRenderer(t, selector);

            int groupsLen = t.trackGroupArrayLength.getInt(trackGroupArray);
            for (int r = 0; r < caps.length; r++) {
                if ((int) t.rendererCapTrackType.invoke(caps[r]) != 1) continue;
                if ((boolean) t.getRendererDisabled.invoke(params, r)) continue;
                Object renderer = renderers != null && r < renderers.length ? renderers[r] : null;
                Class<?> rendererClass = renderer != null ? renderer.getClass() : null;
                boolean rendererIdle = renderer != null && (int) t.rendererGetState.invoke(renderer) == 0;
                for (int g = 0; g < groupsLen; g++) {
                    Object tg = t.trackGroupArrayGet.invoke(trackGroupArray, g);
                    int tracksLen = t.trackGroupLength.getInt(tg);
                    for (int ti = 0; ti < tracksLen; ti++) {
                        Object f = t.trackGroupGetFormat.invoke(tg, ti);
                        int support = (int) t.rendererCapSupportsFormat.invoke(caps[r], f);
                        if ((support & 7) != 4) continue;
                        if (!exceedConstraints) {
                            Object score = t.audioTrackScoreCtor.newInstance(f, params, support);
                            if (!t.scoreWithinConstraints.getBoolean(score)) continue;
                        }
                        Mode mode = classifyFormat(t, selector, f);
                        if (mode == null) continue;
                        if (mode == Mode.ATMOS && (!hostEnhanced || !discoverAtmos)) continue;
                        if ((mode == Mode.LOSSLESS || mode == Mode.HI_RES) && !hostEnhanced) continue;

                        int hz = t.formatSampleRate.getInt(f);
                        int bits = t.formatBitDepth == null ? 0 : t.formatBitDepth.getInt(f);
                        int bps = t.formatBitrate.getInt(f);
                        TrackCandidate existing = candidates.get(mode);
                        Map<Integer, TrackCandidate> rates = byRate.computeIfAbsent(mode, k -> new TreeMap<>(Collections.reverseOrder()));
                        TrackCandidate atRate = rates.get(hz);
                        boolean best = existing == null || existing.shouldReplace(hz, bits, bps, rendererIdle, preferIdle, rendererClass);
                        boolean bestAtRate = hz > 0 && (atRate == null
                                || atRate.shouldReplace(hz, bits, bps, rendererIdle, preferIdle, rendererClass));
                        if (best || bestAtRate) {
                            TrackCandidate choice = new TrackCandidate(r, tg, ti, f, hz, bits, bps, rendererIdle, rendererClass);
                            if (best) candidates.put(mode, choice);
                            if (bestAtRate) rates.put(hz, choice);
                        }
                    }
                }
            }

            List<Mode> ordered = new ArrayList<>();
            for (Mode tier : Settings.TIERS) {
                TrackCandidate c = candidates.get(tier);
                if (c != null) {
                    ordered.add(tier);
                    PlaybackSession.FormatInfo best = toFormatInfo(t, selector, c.format);
                    discoveredFormats.put(tier, best);
                    List<PlaybackSession.FormatInfo> rates = new ArrayList<>();
                    for (TrackCandidate choice : byRate.get(tier).values()) {
                        rates.add(choice == c ? best : toFormatInfo(t, selector, choice.format));
                    }
                    discoveredRates.put(tier, rates);
                }
            }
            discoveredModes = ordered;
            if (!deviceAtmos) candidates.remove(Mode.ATMOS);
        }

        PlaybackSession.ControlMode effectiveDecision = plan.decision;
        Settings.Route autoRoute = null;
        Mode plannedMode = null;
        TrackCandidate plannedCandidate = null;
        boolean usbStereo = dolbyCapability.usbActive() && !deviceAtmos
                && item != null && item.isStreamingAutoEligible();
        // The native Atmos preference and variant hooks already exclude Dolby.
        // Only Sing may override an otherwise valid native stereo selection.
        boolean excludeAtmos = plan.excludeAtmos;
        boolean stereoEnforced = false;
        boolean stereoFallback = false;

        if (item == null || !item.isSong()) {
            effectiveDecision = PlaybackSession.ControlMode.NATIVE;
            excludeAtmos = false;
        } else if (effectiveDecision == PlaybackSession.ControlMode.MANUAL) {
            Mode targetManual = plan.manualTarget;
            if ((excludeAtmos || usbStereo) && targetManual == Mode.ATMOS) {
                targetManual = pickBestStereoCandidateMode(candidates, plan.singPreferredStereo, null);
                stereoEnforced = targetManual != null;
            }
            TrackCandidate manualCandidate = targetManual == null ? null : candidates.get(targetManual);
            if (manualCandidate != null && plan.manualRateHz > 0 && !stereoEnforced) {
                manualCandidate = byRate.get(targetManual).get(plan.manualRateHz);
            }
            if (manualCandidate != null) {
                plannedMode = targetManual;
                plannedCandidate = manualCandidate;
            } else if (plan.manualRateHz > 0) {
                // The fresh manifest no longer offers that rate. Don't silently pick the tier winner.
                effectiveDecision = PlaybackSession.ControlMode.NATIVE;
            } else if (automaticEnabled && item.isStreamingAutoEligible()) {
                effectiveDecision = PlaybackSession.ControlMode.AUTOMATIC;
            } else {
                effectiveDecision = PlaybackSession.ControlMode.NATIVE;
            }
        }

        if (effectiveDecision == PlaybackSession.ControlMode.AUTOMATIC) {
            autoRoute = streamingRoute(pc);
            stereoFallback = (dolbyCapability.isSoftwareDolbySupported() || usbStereo
                    || dolbyCapability.usbActive() && !candidates.containsKey(Mode.ATMOS))
                    && autoRoute.active().contains(Mode.ATMOS);
            if (!stereoFallback && (!deviceAtmos || !hostEnhanced) && autoRoute.hasOnlyAtmosEnabled()) {
                // Let the independent Sing guard below request stereo on top of native playback.
                effectiveDecision = PlaybackSession.ControlMode.NATIVE;
            }
        }
        if (effectiveDecision == PlaybackSession.ControlMode.AUTOMATIC) {
            for (Mode tier : autoRoute.active()) {
                if ((excludeAtmos || !deviceAtmos) && tier == Mode.ATMOS) continue;
                TrackCandidate c = candidates.get(tier);
                if (c != null) {
                    plannedMode = tier;
                    plannedCandidate = c;
                    break;
                }
            }
            if ((excludeAtmos || stereoFallback) && plannedCandidate == null) {
                Mode fallbackStereo = pickBestStereoCandidateMode(candidates, plan.singPreferredStereo, autoRoute);
                if (fallbackStereo != null) {
                    plannedMode = fallbackStereo;
                    plannedCandidate = candidates.get(fallbackStereo);
                    stereoEnforced = excludeAtmos && !stereoFallback;
                }
            }
        } else if (excludeAtmos && plannedCandidate == null && item != null && item.isSong()) {
            Mode stereoTier = pickBestStereoCandidateMode(candidates, plan.singPreferredStereo, null);
            if (stereoTier != null) {
                plannedMode = stereoTier;
                plannedCandidate = candidates.get(stereoTier);
                stereoEnforced = true;
            }
        }

        return new SelectionFrame(selector, periodId, pc, songObj, item, queueId, windowSeq, plan,
                effectiveDecision, autoRoute, discoveredModes, discoveredFormats, discoveredRates,
                plannedMode, plannedCandidate, excludeAtmos, stereoEnforced, deviceAtmos, stereoFallback);
    }

    private static Mode pickBestStereoCandidateMode(
            EnumMap<Mode, TrackCandidate> candidates,
            Mode preferred,
            Settings.Route autoRoute) {
        if (preferred != null && preferred != Mode.ATMOS && candidates.containsKey(preferred)) {
            return preferred;
        }
        if (autoRoute != null) {
            for (Mode tier : autoRoute.active()) {
                if (tier != Mode.ATMOS && candidates.containsKey(tier)) return tier;
            }
        }
        for (Mode tier : Settings.TIERS) {
            if (tier != Mode.ATMOS && candidates.containsKey(tier)) return tier;
        }
        return null;
    }

    private void applyTrackSelection(HostTargets t, PluginCall call, SelectionFrame frame) throws Exception {
        Object[] args = call.getArguments();
        Object mapped = args[0];
        int[][][] support = (int[][][]) args[1];
        Object params = args[3];
        Object owner = call.getReceiver();
        Object pc = frame.playerContext;

        boolean hostEnhanced = (boolean) t.isEnhancedAudioEnabled.invoke(pc);
        boolean lossless = hostEnhanced;
        boolean spatial = hostEnhanced && frame.deviceAtmos;
        boolean exceed = t.exceedAudioConstraints.getBoolean(params);

        List<Mode> targetOrder;
        if (frame.stereoEnforced) {
            if (frame.plannedMode == null) {
                return;
            }
            targetOrder = Collections.singletonList(frame.plannedMode);
        } else if (frame.effectiveDecision == PlaybackSession.ControlMode.MANUAL) {
            if (frame.plannedMode == null) {
                frame.effectiveDecision = PlaybackSession.ControlMode.NATIVE;
                return;
            }
            targetOrder = Collections.singletonList(frame.plannedMode);
        } else {
            List<Mode> baseOrder = frame.autoRoute == null ? Collections.emptyList() : frame.autoRoute.active();
            if (frame.stereoFallback) {
                // Only stereo formats enter the host selector. Prioritize enabled tiers, then
                // fall back to any playable clock if Atmos would otherwise stop playback.
                targetOrder = new ArrayList<>(frame.autoRoute.active(false));
                for (Mode tier : Settings.TIERS) {
                    if (tier != Mode.ATMOS && !targetOrder.contains(tier)) targetOrder.add(tier);
                }
            } else if (frame.excludeAtmos) {
                List<Mode> filtered = new ArrayList<>();
                for (Mode tier : baseOrder) {
                    if (tier != Mode.ATMOS) filtered.add(tier);
                }
                if (filtered.isEmpty()) {
                    for (Mode tier : Settings.TIERS) {
                        if (tier != Mode.ATMOS) filtered.add(tier);
                    }
                }
                targetOrder = filtered;
            } else {
                targetOrder = baseOrder;
            }
        }

        Object[] definitions = ((Object[]) call.getResult()).clone();
        EnumMap<Mode, TrackCandidate> mappedCandidates = new EnumMap<>(Mode.class);
        int preferredRenderer = frame.plannedCandidate != null ? frame.plannedCandidate.renderer : -1;
        for (int r = 0; r < definitions.length; r++) {
            if ((int) t.mappedRendererType.invoke(mapped, r) != 1) continue;
            definitions[r] = null;
            if ((boolean) t.getRendererDisabled.invoke(params, r)) continue;
            Object all = t.mappedTrackGroups.invoke(mapped, r);
            int groupsLen = t.trackGroupArrayLength.getInt(all);
            for (int g = 0; g < groupsLen; g++) {
                Object tg = t.trackGroupArrayGet.invoke(all, g);
                int tracksLen = t.trackGroupLength.getInt(tg);
                for (int ti = 0; ti < tracksLen; ti++) {
                    if ((support[r][g][ti] & 7) != 4) continue;
                    Object f = t.trackGroupGetFormat.invoke(tg, ti);
                    Mode matchedTier = null;
                    for (Mode tier : targetOrder) {
                        if (tier == Mode.ATMOS && !spatial) continue;
                        if ((tier == Mode.LOSSLESS || tier == Mode.HI_RES) && !lossless) continue;
                        if (matchesMode(t, tier, owner, f)) {
                            matchedTier = tier;
                            break;
                        }
                    }
                    if (matchedTier == null) continue;
                    if (!exceed) {
                        Object score = t.audioTrackScoreCtor.newInstance(f, params, support[r][g][ti]);
                        if (!t.scoreWithinConstraints.getBoolean(score)) continue;
                    }
                    int hz = t.formatSampleRate.getInt(f);
                    if (frame.requiresExactRate() && hz != frame.plan.manualRateHz) continue;
                    int bits = t.formatBitDepth == null ? 0 : t.formatBitDepth.getInt(f);
                    int bps = t.formatBitrate.getInt(f);
                    TrackCandidate existing = mappedCandidates.get(matchedTier);
                    if (existing == null || existing.shouldReplaceForApply(hz, bits, bps, r, preferredRenderer)) {
                        mappedCandidates.put(matchedTier, new TrackCandidate(r, tg, ti, f, hz, bits, bps, false, null));
                    }
                }
            }
        }

        TrackCandidate winner = null;
        Mode winningTier = null;
        for (Mode tier : targetOrder) {
            TrackCandidate candidate = mappedCandidates.get(tier);
            if (candidate != null) {
                winner = candidate;
                winningTier = tier;
                break;
            }
        }

        if (winner == null) {
            boolean onlyHiddenAtmos = !spatial && frame.autoRoute != null && frame.autoRoute.hasOnlyAtmosEnabled();
            if (frame.effectiveDecision == PlaybackSession.ControlMode.AUTOMATIC
                    && !frame.stereoEnforced && !onlyHiddenAtmos && !frame.stereoFallback) {
                rejectNoTrack(t, call, frame);
            } else {
                frame.effectiveDecision = PlaybackSession.ControlMode.NATIVE;
            }
            return;
        }

        definitions[winner.renderer] = t.definitionCtor.newInstance(winner.group, new int[]{winner.index});
        frame.selectedTier = winningTier;
        commitSelectionMutation(frame, () -> call.returnResult(definitions));
    }

    private void commitSelectionMutation(SelectionFrame frame, PlaybackSession.CommitMutation mutation) throws Exception {
        session.commitSelectionMutation(frame.plan, () -> {
            // Mark before applying: even a throwing downstream callback may already have mutated host state.
            frame.hostMutated = true;
            mutation.apply();
        });
    }

    @SuppressWarnings("unchecked")
    private void commitTargetedFormat(HostTargets t, SelectionFrame frame, Object owner, Object format) throws Exception {
        if (frame.songObj == null || format == null) return;
        Map<Long, Object> targets = (Map<Long, Object>) t.selectorTargetedFormats.get(owner);
        if (targets == null) return;
        String storeId = (String) t.itemGetSubscriptionStoreId.invoke(frame.songObj);
        long id = (long) t.selectorParseLong.invoke(owner, storeId);
        commitSelectionMutation(frame, () -> targets.put(id, format));
    }

    private void schedulePolicyCorrection(HostTargets t, Object player) {
        if (!started || !installed || t.reload == null || player == null || activePlayer() != player
                || !session.hasStaleActivePolicy()) return;
        try {
            long queue = t.exoPlaybackQueueId.getLong(player);
            long expected = session.snapshot().sessionId;
            // Claim on the verified player handler, not the renderer thread or settings UI.
            Object handler = t.exoEventHandler.get(player);
            if (handler == null) return;
            t.reload.handlerPost.invoke(handler, (Runnable) () -> {
                try {
                    if (!started || !installed || activePlayer() != player
                            || t.exoPlaybackQueueId.getLong(player) != queue) return;
                    refreshHostSwitchAvailability(player);
                    PlaybackSession.ReloadRequest req = session.requestPolicyCorrection(expected, queue);
                    if (req != null) {
                        armHostReloadWatchdog(req);
                        performHostReloadOnPlayerThread(t, player, req);
                    }
                } catch (Throwable failure) {
                    runtime.log("重新应用音质策略失败", failure);
                }
            });
        } catch (Throwable failure) {
            runtime.log("重新应用音质策略无法调度", failure);
        }
    }

    @SuppressWarnings("unchecked")
    private void finalizeTrackSelection(HostTargets t, PluginCall call, SelectionFrame frame) throws Exception {
        if (!session.isSelectionPolicyCurrent(frame.plan)) return;
        Object[] args = call.getArguments();
        Object mapped = args[0];
        Object owner = call.getReceiver();
        Object pair = call.getResult();
        Object[] selected = pair == null ? null : (Object[]) t.pairSecond.get(pair);

        Object effective = null;
        boolean multipleOrAdaptive = false;
        if (selected != null) {
            for (int r = 0; r < selected.length; r++) {
                Object track = selected[r];
                if (track == null || (int) t.mappedRendererType.invoke(mapped, r) != 1) continue;
                int len = (int) t.selectionLength.invoke(track);
                if (effective != null || len != 1) {
                    multipleOrAdaptive = true;
                    if (effective == null && len > 0) {
                        effective = t.selectionGetFormat.invoke(track, 0);
                    }
                } else {
                    effective = t.selectionGetFormat.invoke(track, 0);
                }
            }
        }

        if (frame.effectiveDecision == PlaybackSession.ControlMode.AUTOMATIC) {
            if (multipleOrAdaptive || effective == null || frame.selectedTier == null
                    || !matchesMode(t, frame.selectedTier, owner, effective)) {
                if (!frame.stereoFallback) {
                    rejectNoTrack(t, call, frame);
                    return;
                }
                session.onSelectionCompleted(frame.plan, frame.item, frame.queueId, frame.windowSeq,
                        frame.discoveredModes, frame.discoveredFormats, frame.discoveredRates,
                        PlaybackSession.ControlMode.NATIVE, false, null,
                        effective == null ? null : toFormatInfo(t, owner, effective), null);
                return;
            }
            commitTargetedFormat(t, frame, owner, effective);
            PlaybackSession.FormatInfo fmtInfo = toFormatInfo(t, owner, effective);
            String record = "最近一次选轨：" + formatDetail(frame.selectedTier, fmtInfo);
            session.onSelectionCompleted(frame.plan, frame.item, frame.queueId, frame.windowSeq,
                    frame.discoveredModes, frame.discoveredFormats, frame.discoveredRates,
                    PlaybackSession.ControlMode.AUTOMATIC, true, frame.selectedTier, fmtInfo, record);
            return;
        }

        if (frame.effectiveDecision == PlaybackSession.ControlMode.MANUAL) {
            if (!multipleOrAdaptive && effective != null && frame.selectedTier != null
                    && matchesMode(t, frame.selectedTier, owner, effective)
                    && (!frame.requiresExactRate() || t.formatSampleRate.getInt(effective) == frame.plan.manualRateHz)) {
                commitTargetedFormat(t, frame, owner, effective);
                PlaybackSession.FormatInfo fmtInfo = toFormatInfo(t, owner, effective);
                String record = "手动选轨：" + formatDetail(frame.selectedTier, fmtInfo);
                session.onSelectionCompleted(frame.plan, frame.item, frame.queueId, frame.windowSeq,
                        frame.discoveredModes, frame.discoveredFormats, frame.discoveredRates,
                        PlaybackSession.ControlMode.MANUAL, false, null, fmtInfo, record);
                return;
            }
            // Fall back to reporting actual host-chosen track without pretending manual succeeded.
            frame.effectiveDecision = PlaybackSession.ControlMode.NATIVE;
        }

        // NATIVE, NATIVE_BYPASS, or Sing temporary stereo enforcement on top of native playback.
        if (frame.stereoEnforced && effective != null) {
            commitTargetedFormat(t, frame, owner, effective);
        }
        PlaybackSession.FormatInfo observed = effective == null ? null : toFormatInfo(t, owner, effective);
        String record = frame.stereoEnforced && observed != null
                ? (frame.plan.excludeAtmos ? "人声分离临时立体声：" : "USB 独占立体声：") + observed.summary()
                : (frame.effectiveDecision == PlaybackSession.ControlMode.NATIVE_BYPASS && observed != null
                ? "本次已恢复原生：" + observed.summary() : null);
        boolean missedRate = frame.plan.manualRateHz > 0 && !frame.stereoEnforced;
        String warning = "所选采样率已不可用，已恢复原生选轨";
        boolean current = session.onSelectionCompleted(frame.plan, frame.item, frame.queueId, frame.windowSeq,
                frame.discoveredModes, frame.discoveredFormats, frame.discoveredRates,
                frame.effectiveDecision, false, null, observed, missedRate ? warning : record);
        if (current && missedRate) warnRateChange(frame.plan.sessionId, warning);
    }

    private void warnRateChange(long expectedSession, String warning) {
        // The menu has already dismissed by the time host re-selection finishes.
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            PlaybackSession.Snapshot latest = session.snapshot();
            if (latest.sessionId == expectedSession && warning.equals(latest.lastSelectionRecord)) {
                android.widget.Toast.makeText(runtime.getApplication(), warning, android.widget.Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void rejectNoTrack(HostTargets t, PluginCall call, SelectionFrame frame) throws Exception {
        Throwable error = t.sourceErrorTakesCode
                ? (Throwable) t.makeSourceError.invoke(null, new NoTrackException(NO_TRACK_MESSAGE), 2000)
                : (Throwable) t.makeSourceError.invoke(null, new NoTrackException(NO_TRACK_MESSAGE));
        commitSelectionMutation(frame, () -> call.throwException(error));
        if (session.isSelectionPolicyCurrent(frame.plan)) session.setSelectionRecord(NO_TRACK_MESSAGE);
    }

    private void syncPlayerPositionEvent(HostTargets t, Object player, int discontinuityReason,
                                         boolean isTimelineRefresh) throws Exception {
        long queueId = t.exoPlaybackQueueId.getLong(player);
        Object queueItem = t.exoCurrentQueueItem.get(player);
        Object mediaItem = queueItem == null ? null : t.queueItemGetItem.invoke(queueItem);
        if (queueId < 0 && queueItem != null) {
            queueId = (long) t.queueItemGetPlaybackQueueId.invoke(queueItem);
        }
        PlaybackSession.Item item = buildItem(t, queueId, mediaItem);
        session.onPlaybackPositionEvent(queueId, item, discontinuityReason, isTimelineRefresh);
        if (session.hasStaleActivePolicy()) schedulePolicyCorrection(t, player);
    }

    private long extractPeriodUid(HostTargets t, Object periodId) throws Exception {
        if (periodId == null) return -1L;
        Object uid = t.periodUid.get(periodId);
        return uid instanceof Long ? (Long) uid : -1L;
    }

    private PlaybackSession.Item buildItem(HostTargets t, long queueId, Object mediaItem) throws Exception {
        if (mediaItem == null) return null;
        int mediaType = (int) t.itemGetType.invoke(mediaItem);
        int dlType = (int) t.itemGetDownloadMediaAssetType.invoke(mediaItem);
        // Trust actual on-disk asset presence rather than LibraryMediaItem.isDownloadedAsset(),
        // which only checks non-empty downloadLocation and produces false positives on un-downloaded items.
        boolean downloaded = dlType == 1 || dlType == 2;
        String subId = (String) t.itemGetSubscriptionStoreId.invoke(mediaItem);
        if (subId == null || !subId.matches("[0-9]+")) {
            subId = (String) t.itemGetPlaybackStoreId.invoke(mediaItem);
        }
        String title = (String) t.itemGetTitle.invoke(mediaItem);
        String artist = (String) t.itemGetArtistName.invoke(mediaItem);
        return new PlaybackSession.Item(queueId, subId, title, artist, mediaType, dlType, downloaded);
    }

    private boolean isAlacFormat(HostTargets t, Object format) throws Exception {
        if (t.isAlac != null && (boolean) t.isAlac.invoke(null, format)) return true;
        return AudioFormatUtil.isAlac((String) t.formatSampleMimeType.get(format),
                (String) t.formatCodecs.get(format), null);
    }

    private Mode classifyFormat(HostTargets t, Object selector, Object format) throws Exception {
        String mime = (String) t.formatSampleMimeType.get(format);
        String codecs = (String) t.formatCodecs.get(format);
        boolean aac = t.isAac != null ? (boolean) t.isAac.invoke(null, format) : AudioFormatUtil.isAac(mime, codecs);
        boolean alac = isAlacFormat(t, format);
        boolean atmos = selector != null && t.isDolbyAtmosStream != null
                ? (boolean) t.isDolbyAtmosStream.invoke(selector, format)
                : AudioFormatUtil.isDolby(mime, codecs);
        int rate = t.formatSampleRate.getInt(format);
        int bps = t.formatBitrate.getInt(format);
        for (Mode tier : Settings.TIERS) {
            if (tier.matches(aac, alac, atmos, rate, bps)) return tier;
        }
        return null;
    }

    private boolean matchesMode(HostTargets t, Mode mode, Object selector, Object format) throws Exception {
        String mime = (String) t.formatSampleMimeType.get(format);
        String codecs = (String) t.formatCodecs.get(format);
        boolean aac = t.isAac != null ? (boolean) t.isAac.invoke(null, format) : AudioFormatUtil.isAac(mime, codecs);
        boolean atmos = selector != null && t.isDolbyAtmosStream != null
                ? (boolean) t.isDolbyAtmosStream.invoke(selector, format)
                : AudioFormatUtil.isDolby(mime, codecs);
        return mode.matches(
                aac,
                isAlacFormat(t, format),
                atmos,
                t.formatSampleRate.getInt(format),
                t.formatBitrate.getInt(format));
    }

    private PlaybackSession.FormatInfo toFormatInfo(HostTargets t, Object selector, Object format) throws Exception {
        if (format == null) return null;
        Mode mode = classifyFormat(t, selector, format);
        String mime = (String) t.formatSampleMimeType.get(format);
        String codecs = (String) t.formatCodecs.get(format);
        int hz = t.formatSampleRate.getInt(format);
        int bits = t.formatBitDepth == null ? 0 : t.formatBitDepth.getInt(format);
        int bps = t.formatBitrate.getInt(format);
        int ch = t.formatChannelCount.getInt(format);
        return new PlaybackSession.FormatInfo(mode, mime, codecs, hz, bits, bps, ch);
    }

    private static String formatDetail(Mode mode, PlaybackSession.FormatInfo info) {
        return AudioFormatUtil.formatSpecLine(mode.label, info.sampleRate, info.bitDepth, info.bitrate);
    }

    private static final class TrackCandidate {
        final int renderer;
        final Object group;
        final int index;
        final Object format;
        final int rate;
        final int depth;
        final int bitrate;
        final boolean idleRenderer;
        final Class<?> rendererClass;

        TrackCandidate(int renderer, Object group, int index, Object format,
                       int rate, int depth, int bitrate, boolean idleRenderer, Class<?> rendererClass) {
            this.renderer = renderer;
            this.group = group;
            this.index = index;
            this.format = format;
            this.rate = rate;
            this.depth = depth;
            this.bitrate = bitrate;
            this.idleRenderer = idleRenderer;
            this.rendererClass = rendererClass;
        }

        boolean shouldReplace(int hz, int bits, int bps, boolean idle, boolean preferIdle, Class<?> candidateRendererClass) {
            if (hz != rate) return hz > rate;
            if (bits != depth) return bits > depth;
            if (bps != bitrate) return bps > bitrate;
            return preferIdle && idle && !idleRenderer && Objects.equals(rendererClass, candidateRendererClass);
        }

        boolean shouldReplaceForApply(int hz, int bits, int bps, int candidateRenderer, int preferredRenderer) {
            if (hz != rate) return hz > rate;
            if (bits != depth) return bits > depth;
            if (bps != bitrate) return bps > bitrate;
            return preferredRenderer >= 0 && candidateRenderer == preferredRenderer && renderer != preferredRenderer;
        }
    }

    private static final class SelectionFrame {
        final Object selector;
        final Object periodId;
        final Object playerContext;
        final Object songObj;
        final PlaybackSession.Item item;
        final long queueId;
        final long windowSeq;
        final PlaybackSession.SelectionPlan plan;
        PlaybackSession.ControlMode effectiveDecision;
        final Settings.Route autoRoute;
        final List<Mode> discoveredModes;
        final Map<Mode, PlaybackSession.FormatInfo> discoveredFormats;
        final Map<Mode, List<PlaybackSession.FormatInfo>> discoveredRates;
        final Mode plannedMode;
        final TrackCandidate plannedCandidate;
        final boolean excludeAtmos;
        final boolean stereoEnforced;
        final boolean deviceAtmos, stereoFallback;
        Mode selectedTier;
        boolean hostMutated;

        boolean requiresExactRate() {
            return effectiveDecision == PlaybackSession.ControlMode.MANUAL
                    && !stereoEnforced && plan.manualRateHz > 0;
        }

        SelectionFrame(Object selector, Object periodId, Object playerContext, Object songObj,
                       PlaybackSession.Item item, long queueId, long windowSeq,
                       PlaybackSession.SelectionPlan plan,
                       PlaybackSession.ControlMode effectiveDecision,
                       Settings.Route autoRoute,
                       List<Mode> discoveredModes,
                       Map<Mode, PlaybackSession.FormatInfo> discoveredFormats,
                       Map<Mode, List<PlaybackSession.FormatInfo>> discoveredRates,
                       Mode plannedMode, TrackCandidate plannedCandidate,
                       boolean excludeAtmos, boolean stereoEnforced, boolean deviceAtmos, boolean stereoFallback) {
            this.selector = selector;
            this.periodId = periodId;
            this.playerContext = playerContext;
            this.songObj = songObj;
            this.item = item;
            this.queueId = queueId;
            this.windowSeq = windowSeq;
            this.plan = plan;
            this.effectiveDecision = effectiveDecision;
            this.autoRoute = autoRoute;
            this.discoveredModes = discoveredModes;
            this.discoveredFormats = discoveredFormats;
            this.discoveredRates = discoveredRates;
            this.plannedMode = plannedMode;
            this.plannedCandidate = plannedCandidate;
            this.excludeAtmos = excludeAtmos;
            this.stereoEnforced = stereoEnforced;
            this.deviceAtmos = deviceAtmos;
            this.stereoFallback = stereoFallback;
        }
    }

    /** Resolved & verified 1626 reflection targets. */
    private static final class HostTargets {
        final EnumMap<Mode, Object> qualities = new EnumMap<>(Mode.class);
        final Object dolbyAlwaysOn;
        final Object dolbyOff;

        // BaseMediaPlayerContext & MediaPlayerContext
        final Method isConnectedToWifi;
        final Method canMakeNetworkRequest;
        final Method isEnhancedAudioEnabled;
        final Method getAudioQualitySetting;
        final Method getDolbyAtmosState;
        final Method isLosslessEnabledBase;
        final Method shouldStreamHlsAlways;
        final Method getHlsVariant;
        final Method getPreferredVariant;
        final Method audioQualityGetValue;

        // HLS cache manifest pinning unblocking
        final Method hlsGetDedicateDownloadedPlaylist;
        final Field hlsFactoryDownloadInfo;
        final Field hlsFactoryPlayerContext;
        final Method hlsDownloadInfoIsValid;

        // TrackSelector family
        final Class<?> playerTrackSelector;
        final Field selectorPlayerContext;
        final Field selectorTargetedFormats;
        final Field selectorPlayer;
        final Field selectorAudioCapabilities;
        final Field selectorRenderers;
        final Field selectorFadeControl;
        final Method fadeControlIsCrossFadeEnabled;
        final Method selectorShouldCrossFadeToNextItem;
        final Method isAac;
        final Method isAlac;
        final Method isDolbyAtmosStream;
        final Method getCurrentItem;
        final Method selectorParseLong;
        final Method findRenderer;
        final Method mappingSelectTracks;
        final Method getParameters;
        final Method selectAllTracks;
        final Method defaultSelectTracks;

        // ExoPlayer data types
        final Constructor<?> definitionCtor;
        final Constructor<?> audioTrackScoreCtor;
        final Field trackGroupArrayLength;
        final Field trackGroupLength;
        final Field formatSampleRate;
        final Field formatBitDepth;
        final Field formatBitrate;
        final Field formatChannelCount;
        final Field formatSampleMimeType;
        final Field formatCodecs;
        final Field scoreWithinConstraints;
        final Field exceedAudioConstraints;
        final Field periodUid;
        final Field periodWindowSeq;
        final Field pairSecond;
        final Method trackGroupArrayGet;
        final Method trackGroupGetFormat;
        final Method mappedRendererType;
        final Method mappedTrackGroups;
        final Method getRendererDisabled;
        final Method rendererCapTrackType;
        final Method rendererCapSupportsFormat;
        final Method rendererGetState;
        final Method selectionLength;
        final Method selectionGetFormat;
        final Method makeSourceError;
        final boolean sourceErrorTakesCode;

        // PlayerMediaItem & PlayerQueueItem
        final Method itemGetType;
        final Method itemGetDownloadMediaAssetType;
        final Method itemGetSubscriptionStoreId;
        final Method itemGetPlaybackStoreId;
        final Method itemGetTitle;
        final Method itemGetArtistName;
        final Method queueItemGetItem;
        final Method queueItemGetPlaybackQueueId;

        // ExoMediaPlayer observation targets
        final Class<?> exoMediaPlayer;
        final Field exoPlaybackQueueId;
        final Field exoPlaybackWindowCount;
        final Field exoPlaybackState;
        final Field exoPlayWhenReady;
        final Field exoCurrentQueueItem;
        final Field exoCurrentWindowDynamic;
        final Field exoInnerPlayer;
        final Field exoMediaSource;
        final Field exoEventHandler;
        final Field exoTrackSelector;
        final Method exoGetCurrentPosition;
        final Method exoGetDuration;
        final Method exoOnAudioInputFormatChanged;
        final boolean exoFormatHasPeriodArg;
        final Method exoOnPositionDiscontinuity;
        final Method exoOnTimelineChanged;
        final Method exoOnPlayerStateChanged;
        final Method exoOnPlaybackQueueChanged;
        final Method exoPrepareQueue;
        final Method exoStop;
        final Method exoRelease;

        // Optional/verified reload targets (nullable with concrete evidence if missing)
        final ReloadTargets reload;
        final String reloadUnavailableReason;

        private HostTargets(ClassLoader loader) throws Exception {
            Class<?> base = load(loader, PLAY + "player.BaseMediaPlayerContext");
            Class<?> quality = load(loader, PLAY + "model.AudioQuality");
            Class<?> dolby = load(loader, PLAY + "model.DolbyAtmosState");

            dolbyAlwaysOn = dolby.getField("ALWAYS_ON").get(null);
            dolbyOff = dolby.getField("OFF").get(null);
            for (Mode tier : Settings.TIERS) {
                qualities.put(tier, quality.getField(tier.quality).get(null));
            }
            isConnectedToWifi = method(base, "isConnectedToWifi");
            canMakeNetworkRequest = method(base, "canMakeNetworkRequestWithCurrentConditions");
            isEnhancedAudioEnabled = method(base, "isEnhancedAudioEnabled");
            getAudioQualitySetting = method(base, "getAudioQualitySetting");
            getDolbyAtmosState = method(base, "getDolbyAtmosState");
            isLosslessEnabledBase = method(base, "isLosslessEnabled");
            shouldStreamHlsAlways = method(base, "shouldStreamHlsAlways");
            getHlsVariant = method(base, "getHlsVariant", boolean.class);
            getPreferredVariant = method(base, "getPreferredVariant", boolean.class);
            audioQualityGetValue = method(quality, "getValue");

            Class<?> hlsDataSourceFactory = optionalLoad(loader, PLAY + "player.datasource.PlayerHlsDataSourceFactory");
            Class<?> hlsDownloadInfo = optionalLoad(loader, PLAY + "util.HlsDownloadInfo");
            Method hlsPlaylist = hlsDataSourceFactory != null
                    ? optionalMethod(hlsDataSourceFactory, "getDedicateDownloadedPlaylist") : null;
            Field hlsInfoField = hlsDataSourceFactory != null ? optionalField(hlsDataSourceFactory, "hlsDownloadInfo") : null;
            Field hlsPcField = hlsDataSourceFactory != null ? optionalField(hlsDataSourceFactory, "playerContext") : null;
            Method hlsValid = hlsDownloadInfo != null ? optionalMethod(hlsDownloadInfo, "isValid") : null;
            if (hlsPlaylist != null && hlsInfoField != null && hlsPcField != null && hlsValid != null) {
                hlsGetDedicateDownloadedPlaylist = hlsPlaylist;
                hlsFactoryDownloadInfo = hlsInfoField;
                hlsFactoryPlayerContext = hlsPcField;
                hlsDownloadInfoIsValid = hlsValid;
            } else {
                hlsGetDedicateDownloadedPlaylist = null;
                hlsFactoryDownloadInfo = null;
                hlsFactoryPlayerContext = null;
                hlsDownloadInfoIsValid = null;
            }

            playerTrackSelector = load(loader, PLAY + "player.PlayerTrackSelector");
            Class<?> mapping = load(loader, EXO + "trackselection.MappingTrackSelector");
            Class<?> defaultSelector = load(loader, SELECT);
            Class<?> mapped = load(loader, EXO + "trackselection.MappingTrackSelector$MappedTrackInfo");
            Class<?> group = load(loader, EXO + "source.TrackGroup");
            Class<?> groups = load(loader, EXO + "source.TrackGroupArray");
            Class<?> format = load(loader, EXO + "Format");
            Class<?> params = load(loader, SELECT + "$Parameters");
            Class<?> period = load(loader, EXO + "source.MediaSource$MediaPeriodId");
            Class<?> timeline = load(loader, EXO + "Timeline");
            Class<?> rendererCap = load(loader, EXO + "RendererCapabilities");
            Class<?> renderer = load(loader, EXO + "Renderer");
            Class<?> rendererCapArray = Array.newInstance(rendererCap, 0).getClass();
            Class<?> score = load(loader, SELECT + "$AudioTrackScore");
            Class<?> selection = load(loader, EXO + "trackselection.TrackSelection");
            Class<?> definition = load(loader, EXO + "trackselection.TrackSelection$Definition");
            Class<?> exoError = load(loader, EXO + "ExoPlaybackException");
            Class<?> item = load(loader, PLAY + "model.PlayerMediaItem");
            Class<?> queueItem = load(loader, PLAY + "model.PlayerQueueItem");
            Class<?> queueManager = load(loader, PLAY + "queue.PlaybackQueueManager");
            Class<?> queueProvider = load(loader, PLAY + "queue.PlaybackQueueItemProvider");

            selectorPlayerContext = field(playerTrackSelector, "playerContext");
            selectorTargetedFormats = field(playerTrackSelector, "targetedTrackFormat");
            selectorPlayer = field(playerTrackSelector, "player");
            selectorAudioCapabilities = field(playerTrackSelector, "audioCapabilities");
            selectorRenderers = field(playerTrackSelector, "renderers");
            selectorFadeControl = optionalField(playerTrackSelector, "fadeControl");
            Class<?> fadeControlType = optionalLoad(loader, EXO + "AudioFadeControl");
            fadeControlIsCrossFadeEnabled = fadeControlType == null ? null : optionalMethod(fadeControlType, "isCrossFadeEnabled");
            selectorShouldCrossFadeToNextItem = optionalMethod(playerTrackSelector, "shouldCrossFadeToNextItem");
            isAac = optionalMethod(playerTrackSelector, "isAac", format);
            isAlac = optionalMethod(playerTrackSelector, "isAlac", format);
            isDolbyAtmosStream = optionalMethod(playerTrackSelector, "isDolbyAtmosStream", format);
            getCurrentItem = method(playerTrackSelector, "getCurrentItem", period);
            selectorParseLong = method(playerTrackSelector, "parseLong", String.class);
            findRenderer = method(playerTrackSelector, "findRenderer", rendererCapArray, group, int[].class, boolean.class);
            mappingSelectTracks = method(mapping, "selectTracks", rendererCapArray, groups, period, timeline);
            getParameters = method(defaultSelector, "getParameters");
            selectAllTracks = method(defaultSelector, "selectAllTracks", mapped, int[][][].class, int[].class, params, period);
            defaultSelectTracks = method(defaultSelector, "selectTracks", mapped, int[][][].class, int[].class, period);

            definitionCtor = definition.getConstructor(group, int[].class);
            audioTrackScoreCtor = score.getConstructor(format, params, int.class);
            trackGroupArrayLength = groups.getField("length");
            trackGroupLength = group.getField("length");
            formatSampleRate = format.getField("sampleRate");
            formatBitDepth = optionalField(format, "bitDepth");
            formatBitrate = format.getField("bitrate");
            formatChannelCount = format.getField("channelCount");
            formatSampleMimeType = format.getField("sampleMimeType");
            formatCodecs = format.getField("codecs");
            scoreWithinConstraints = score.getField("isWithinConstraints");
            exceedAudioConstraints = params.getField("exceedAudioConstraintsIfNecessary");
            periodUid = period.getField("periodUid");
            periodWindowSeq = period.getField("windowSequenceNumber");
            pairSecond = load(loader, "android.util.Pair").getField("second");
            trackGroupArrayGet = method(groups, "get", int.class);
            trackGroupGetFormat = method(group, "getFormat", int.class);
            mappedRendererType = method(mapped, "getRendererType", int.class);
            mappedTrackGroups = method(mapped, "getTrackGroups", int.class);
            getRendererDisabled = method(params, "getRendererDisabled", int.class);
            rendererCapTrackType = method(rendererCap, "getTrackType");
            rendererCapSupportsFormat = method(rendererCap, "supportsFormat", format);
            rendererGetState = method(renderer, "getState");
            selectionLength = method(selection, "length");
            selectionGetFormat = method(selection, "getFormat", int.class);
            Method srcErr1 = optionalMethod(exoError, "createForSource", IOException.class);
            if (srcErr1 != null) {
                makeSourceError = srcErr1;
                sourceErrorTakesCode = false;
            } else {
                makeSourceError = method(exoError, "createForSource", IOException.class, int.class);
                sourceErrorTakesCode = true;
            }

            itemGetType = method(item, "getType");
            itemGetDownloadMediaAssetType = method(item, "getDownloadMediaAssetType");
            itemGetSubscriptionStoreId = method(item, "getSubscriptionStoreId");
            itemGetPlaybackStoreId = method(item, "getPlaybackStoreId");
            itemGetTitle = method(item, "getTitle");
            itemGetArtistName = method(item, "getArtistName");
            queueItemGetItem = method(queueItem, "getItem");
            queueItemGetPlaybackQueueId = method(queueItem, "getPlaybackQueueId");

            exoMediaPlayer = load(loader, PLAY + "player.ExoMediaPlayer");
            exoPlaybackQueueId = field(exoMediaPlayer, "playbackQueueId");
            exoPlaybackWindowCount = field(exoMediaPlayer, "playbackWindowCount");
            exoPlaybackState = field(exoMediaPlayer, "playbackState");
            exoPlayWhenReady = field(exoMediaPlayer, "playWhenReady");
            exoCurrentQueueItem = field(exoMediaPlayer, "currentQueueItem");
            exoCurrentWindowDynamic = field(exoMediaPlayer, "currentWindowDynamic");
            exoInnerPlayer = field(exoMediaPlayer, "player");
            exoMediaSource = field(exoMediaPlayer, "mediaSource");
            exoEventHandler = field(exoMediaPlayer, "eventHandler");
            exoTrackSelector = field(exoMediaPlayer, "trackSelector");
            exoGetCurrentPosition = method(exoMediaPlayer, "getCurrentPosition");
            exoGetDuration = method(exoMediaPlayer, "getDuration");
            Method fmt2 = optionalMethod(exoMediaPlayer, "onAudioInputFormatChanged", Object.class, format);
            if (fmt2 != null) {
                exoOnAudioInputFormatChanged = fmt2;
                exoFormatHasPeriodArg = true;
            } else {
                exoOnAudioInputFormatChanged = method(exoMediaPlayer, "onAudioInputFormatChanged", format);
                exoFormatHasPeriodArg = false;
            }
            exoOnPositionDiscontinuity = method(exoMediaPlayer, "onPositionDiscontinuity", int.class);
            exoOnTimelineChanged = optionalMethod(exoMediaPlayer, "onTimelineChanged", timeline, int.class);
            exoOnPlayerStateChanged = method(exoMediaPlayer, "onPlayerStateChanged", boolean.class, int.class);
            exoOnPlaybackQueueChanged = optionalMethod(exoMediaPlayer, "onPlaybackQueueChanged", queueManager, int.class);
            exoPrepareQueue = optionalMethod(exoMediaPlayer, "prepare", queueProvider, int.class, boolean.class, int.class);
            exoStop = method(exoMediaPlayer, "stop");
            exoRelease = method(exoMediaPlayer, "release");

            ReloadTargets resolvedReload = null;
            String missingReload = null;
            try {
                resolvedReload = new ReloadTargets(loader, exoMediaPlayer, exoMediaSource, queueManager);
            } catch (Throwable error) {
                missingReload = "当前版本的 Apple Music 不支持切换音质";
            }
            this.reload = resolvedReload;
            this.reloadUnavailableReason = missingReload;
        }

        static HostTargets resolve(ClassLoader loader) throws Exception {
            try {
                return new HostTargets(loader);
            } catch (ClassNotFoundException | NoSuchMethodException | NoSuchFieldException missing) {
                throw new PluginUnsupportedException("当前宿主版本缺少选轨所需目标：" + missing.getMessage());
            }
        }
    }

    private static final class ReloadTargets {
        enum PrepareMode {
            PREPARE_3ARG,
            SET_SOURCE_RESET_BOOL,
            SET_SOURCE_START_MS
        }

        final Class<?> exoMediaPlayerType;
        final Field exoQueueManager;
        final Field exoDataSourceFactory;
        final Field exoAssetRequestManager;
        final Field exoPlaybackEventControl;
        final Field exoDrmManager;
        final Method exoConvertPlayerState;
        final Constructor<?> listenerDelegateCtor;
        final boolean listenerDelegateTakesTwoArgs;

        final Class<?> mediaSourceType;
        final Class<?> queueMediaSourceClass;
        final List<Constructor<?>> queueMediaSourceCtors;
        final Constructor<?> fallbackCtor;
        final Field queueSourcePlaybackStateField;

        final Class<?> queueManagerType;
        final Class<?> dataSourceFactoryType;
        final Class<?> assetRequestManagerType;
        final Class<?> positionProviderType;
        final Class<?> eventControlType;
        final Class<?> listenerDelegateType;
        final Class<?> prepareListenerType;
        final Class<?> drmManagerType;

        final Method exoSetMediaSource;
        final Method exoPrepare;
        final PrepareMode prepareMode;
        final Method handlerPost;

        ReloadTargets(ClassLoader loader, Class<?> exoMediaPlayer, Field exoMediaSourceField,
                      Class<?> queueManager) throws Exception {
            exoMediaPlayerType = exoMediaPlayer;
            exoQueueManager = optionalField(exoMediaPlayer, "playbackQueueManager");
            exoDataSourceFactory = optionalField(exoMediaPlayer, "dataSourceFactory");
            exoAssetRequestManager = optionalField(exoMediaPlayer, "assetRequestManager");
            exoPlaybackEventControl = optionalField(exoMediaPlayer, "playbackEventControl");
            exoDrmManager = optionalField(exoMediaPlayer, "drmManager");
            exoConvertPlayerState = optionalMethod(exoMediaPlayer, "convertPlayerState", int.class, boolean.class);

            queueManagerType = queueManager;
            dataSourceFactoryType = optionalLoad(loader, PLAY + "player.datasource.PlayerDataSourceFactory");
            assetRequestManagerType = optionalLoad(loader, PLAY + "player.mediasource.PlaybackAssetRequestManager");
            positionProviderType = optionalLoad(loader, PLAY + "player.PlayerMediaItemPositionProvider");
            eventControlType = optionalLoad(loader, PLAY + "player.PlaybackEventControl");
            listenerDelegateType = optionalLoad(loader, PLAY + "player.MediaPlayer$ListenerDelegate");
            prepareListenerType = optionalLoad(loader, PLAY + "player.mediasource.MediaSourcePrepareListener");
            drmManagerType = optionalLoad(loader, EXO + "drm.appledrm.DrmManager");

            Class<?> delegateImpl = optionalLoad(loader, PLAY + "player.ExoMediaPlayer$ListenerDelegateImpl");
            if (delegateImpl == null && listenerDelegateType != null) {
                for (Class<?> nested : exoMediaPlayer.getDeclaredClasses()) {
                    if (!nested.isInterface() && listenerDelegateType.isAssignableFrom(nested)) {
                        delegateImpl = nested;
                        break;
                    }
                }
            }
            Constructor<?> delegateCtor = null;
            boolean twoArgs = false;
            if (delegateImpl != null) {
                Constructor<?> c2 = optionalConstructor(delegateImpl, exoMediaPlayer, exoMediaPlayer);
                if (c2 != null) {
                    delegateCtor = c2;
                    twoArgs = true;
                } else {
                    Constructor<?> c1 = optionalConstructor(delegateImpl, exoMediaPlayer);
                    if (c1 != null) {
                        delegateCtor = c1;
                    }
                }
            }
            listenerDelegateCtor = delegateCtor;
            listenerDelegateTakesTwoArgs = twoArgs;

            Class<?> exoPlayerType = load(loader, EXO + "ExoPlayer");
            mediaSourceType = load(loader, EXO + "source.MediaSource");
            Method prepareLegacy = optionalMethod(exoPlayerType, "prepare", mediaSourceType, boolean.class, boolean.class);
            if (prepareLegacy != null) {
                exoSetMediaSource = null;
                exoPrepare = prepareLegacy;
                prepareMode = PrepareMode.PREPARE_3ARG;
            } else {
                Method setBool = optionalMethod(exoPlayerType, "setMediaSource", mediaSourceType, boolean.class);
                if (setBool != null) {
                    exoSetMediaSource = setBool;
                    exoPrepare = method(exoPlayerType, "prepare");
                    prepareMode = PrepareMode.SET_SOURCE_RESET_BOOL;
                } else {
                    exoSetMediaSource = method(exoPlayerType, "setMediaSource", mediaSourceType, long.class);
                    exoPrepare = method(exoPlayerType, "prepare");
                    prepareMode = PrepareMode.SET_SOURCE_START_MS;
                }
            }
            Class<?> handlerType = load(loader, "android.os.Handler");
            handlerPost = findMethod(handlerType, "post", Runnable.class);

            Class<?> sourceClass = optionalLoad(loader, PLAY + "player.mediasource.PlaybackQueueMediaSource");
            if (sourceClass == null && exoMediaSourceField != null) {
                Class<?> fieldType = exoMediaSourceField.getType();
                if (mediaSourceType.isAssignableFrom(fieldType)
                        && !fieldType.isInterface()
                        && !Modifier.isAbstract(fieldType.getModifiers())) {
                    sourceClass = fieldType;
                }
            }
            if (sourceClass == null) {
                throw new ClassNotFoundException(PLAY + "player.mediasource.PlaybackQueueMediaSource");
            }
            queueMediaSourceClass = sourceClass;
            List<Constructor<?>> ctors = collectUsableConstructors(sourceClass);
            if (ctors.isEmpty()) {
                throw new NoSuchMethodException(sourceClass.getName() + ".<init>");
            }
            queueMediaSourceCtors = Collections.unmodifiableList(ctors);
            fallbackCtor = pickBestConstructor(sourceClass, ctors, exoMediaPlayer);
            queueSourcePlaybackStateField = optionalField(sourceClass, "playbackState");
        }

        private static Constructor<?> optionalConstructor(Class<?> owner, Class<?>... params) {
            try {
                Constructor<?> c = owner.getDeclaredConstructor(params);
                c.setAccessible(true);
                return c;
            } catch (NoSuchMethodException ignored) {
                return null;
            }
        }

        private static List<Constructor<?>> collectUsableConstructors(Class<?> cls) {
            List<Constructor<?>> list = new ArrayList<>();
            for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
                if (ctor.isSynthetic()) continue;
                Class<?>[] pts = ctor.getParameterTypes();
                if (pts.length > 0 && "kotlin.jvm.internal.DefaultConstructorMarker".equals(pts[pts.length - 1].getName())) {
                    continue;
                }
                ctor.setAccessible(true);
                list.add(ctor);
            }
            return list;
        }

        private Constructor<?> pickBestConstructor(Class<?> sourceClass, List<Constructor<?>> ctors,
                                                   Class<?> exoPlayerClass) {
            if (dataSourceFactoryType != null && assetRequestManagerType != null
                    && positionProviderType != null && eventControlType != null
                    && listenerDelegateType != null && prepareListenerType != null
                    && drmManagerType != null) {
                for (Constructor<?> ctor : ctors) {
                    Class<?>[] pts = ctor.getParameterTypes();
                    if (pts.length == 9
                            && pts[0] == queueManagerType
                            && pts[1] == dataSourceFactoryType
                            && pts[2] == assetRequestManagerType
                            && pts[3] == positionProviderType
                            && pts[4] == int.class
                            && pts[5] == eventControlType
                            && pts[6] == listenerDelegateType
                            && pts[7] == prepareListenerType
                            && pts[8] == drmManagerType) {
                        return ctor;
                    }
                }
            }

            Constructor<?> best = ctors.get(0);
            int bestScore = Integer.MIN_VALUE;
            int bestLen = Integer.MAX_VALUE;
            for (Constructor<?> ctor : ctors) {
                Class<?>[] pts = ctor.getParameterTypes();
                int score = 0;
                boolean hasQueueManager = false;
                for (Class<?> pt : pts) {
                    if (matchesRole(queueManagerType, pt)) {
                        hasQueueManager = true;
                    } else if (matchesRole(dataSourceFactoryType, pt)
                            || matchesRole(assetRequestManagerType, pt)
                            || matchesRole(positionProviderType, pt)
                            || matchesRole(eventControlType, pt)
                            || matchesRole(listenerDelegateType, pt)
                            || matchesRole(prepareListenerType, pt)
                            || matchesRole(drmManagerType, pt)) {
                        score += 10;
                    } else if (pt == int.class || pt == boolean.class
                            || hasFieldOfType(sourceClass, pt)
                            || hasFieldOfType(exoPlayerClass, pt)
                            || (pt != Object.class && pt.isAssignableFrom(exoPlayerClass))) {
                        score += 5;
                    } else {
                        score -= 20;
                    }
                }
                if (hasQueueManager) score += 100;
                if (score > bestScore || (score == bestScore && pts.length < bestLen)) {
                    best = ctor;
                    bestScore = score;
                    bestLen = pts.length;
                }
            }
            return best;
        }

        private static boolean matchesRole(Class<?> roleType, Class<?> paramType) {
            return roleType != null && paramType != Object.class && roleType.isAssignableFrom(paramType);
        }

        private static boolean hasFieldOfType(Class<?> owner, Class<?> targetType) {
            if (owner == null || targetType == null || targetType == Object.class) return false;
            Class<?> c = owner;
            while (c != null && c != Object.class) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    Class<?> ft = f.getType();
                    if (ft == targetType || (ft != Object.class && targetType.isAssignableFrom(ft))) {
                        return true;
                    }
                }
                c = c.getSuperclass();
            }
            return false;
        }

        private Object newListenerDelegate(Object exoPlayer) throws Exception {
            if (listenerDelegateCtor == null) return null;
            return listenerDelegateTakesTwoArgs
                    ? listenerDelegateCtor.newInstance(exoPlayer, exoPlayer)
                    : listenerDelegateCtor.newInstance(exoPlayer);
        }

        Object createReplacementMediaSource(HostTargets t, Object exoPlayer, Object currentSource,
                                            CapturedSourceCtor captured) throws Exception {
            int state = t.exoPlaybackState.getInt(exoPlayer);
            boolean ready = t.exoPlayWhenReady.getBoolean(exoPlayer);
            Integer convertedState;
            if (exoConvertPlayerState != null) {
                convertedState = (Integer) exoConvertPlayerState.invoke(null, state, ready);
            } else if (queueSourcePlaybackStateField != null && currentSource != null
                    && queueSourcePlaybackStateField.getDeclaringClass().isInstance(currentSource)) {
                convertedState = queueSourcePlaybackStateField.getInt(currentSource);
            } else {
                convertedState = state;
            }

            if (captured != null) {
                Object[] args = captured.args.clone();
                Class<?>[] types = captured.ctor.getParameterTypes();
                int intCount = 0;
                int singleIntIdx = -1;
                for (int i = 0; i < types.length; i++) {
                    if (types[i] == int.class) {
                        intCount++;
                        singleIntIdx = i;
                    }
                }
                for (int i = 0; i < types.length; i++) {
                    Class<?> pt = types[i];
                    if (matchesRole(positionProviderType, pt)) {
                        // Do not re-apply bookmark start position during an in-song quality switch.
                        args[i] = null;
                    } else if (matchesRole(listenerDelegateType, pt) && listenerDelegateCtor != null) {
                        args[i] = newListenerDelegate(exoPlayer);
                    } else if (intCount == 1 && i == singleIntIdx && convertedState != null) {
                        args[i] = convertedState;
                    }
                }
                return captured.ctor.newInstance(args);
            }

            Constructor<?> ctor = fallbackCtor;
            if (currentSource != null && currentSource.getClass() != queueMediaSourceClass
                    && mediaSourceType.isAssignableFrom(currentSource.getClass())
                    && !Modifier.isAbstract(currentSource.getClass().getModifiers())) {
                List<Constructor<?>> subCtors = collectUsableConstructors(currentSource.getClass());
                if (!subCtors.isEmpty()) {
                    ctor = pickBestConstructor(currentSource.getClass(), subCtors, exoMediaPlayerType);
                }
            }
            Class<?>[] types = ctor.getParameterTypes();
            Object[] args = new Object[types.length];
            boolean usedConvertedState = false;
            for (int i = 0; i < types.length; i++) {
                Class<?> pt = types[i];
                if (matchesRole(queueManagerType, pt)) {
                    args[i] = readFieldOrByType(exoQueueManager, exoPlayer, currentSource, pt);
                } else if (matchesRole(dataSourceFactoryType, pt)) {
                    args[i] = readFieldOrByType(exoDataSourceFactory, exoPlayer, currentSource, pt);
                } else if (matchesRole(assetRequestManagerType, pt)) {
                    args[i] = readFieldOrByType(exoAssetRequestManager, exoPlayer, currentSource, pt);
                } else if (matchesRole(positionProviderType, pt)) {
                    args[i] = null;
                } else if (matchesRole(eventControlType, pt)) {
                    args[i] = readFieldOrByType(exoPlaybackEventControl, exoPlayer, currentSource, pt);
                } else if (matchesRole(listenerDelegateType, pt)) {
                    args[i] = listenerDelegateCtor != null
                            ? newListenerDelegate(exoPlayer)
                            : findFieldValueByType(currentSource, pt);
                } else if (matchesRole(prepareListenerType, pt)) {
                    args[i] = pt.isInstance(exoPlayer) ? exoPlayer : findFieldValueByType(currentSource, pt);
                } else if (matchesRole(drmManagerType, pt)) {
                    args[i] = readFieldOrByType(exoDrmManager, exoPlayer, currentSource, pt);
                } else if (pt == int.class) {
                    if (!usedConvertedState && convertedState != null) {
                        usedConvertedState = true;
                        args[i] = convertedState;
                    } else {
                        args[i] = 0;
                    }
                } else if (pt == boolean.class) {
                    args[i] = findUniqueBooleanField(currentSource);
                } else if (pt.isPrimitive()) {
                    args[i] = defaultPrimitiveValue(pt);
                } else {
                    Object val = findFieldValueByType(currentSource, pt);
                    if (val == null) val = findFieldValueByType(exoPlayer, pt);
                    if (val == null && pt != Object.class && pt.isInstance(exoPlayer)) val = exoPlayer;
                    args[i] = val;
                }
            }
            return ctor.newInstance(args);
        }

        private static Object readFieldOrByType(Field field, Object exoPlayer, Object currentSource,
                                                Class<?> paramType) throws Exception {
            if (field != null && exoPlayer != null) {
                Object val = field.get(exoPlayer);
                if (val != null && (paramType == Object.class || paramType.isInstance(val))) {
                    return val;
                }
            }
            Object fromSource = findFieldValueByType(currentSource, paramType);
            if (fromSource != null) return fromSource;
            return findFieldValueByType(exoPlayer, paramType);
        }

        private static Object findFieldValueByType(Object owner, Class<?> targetType) throws Exception {
            if (owner == null || targetType == null || targetType == Object.class) return null;
            List<Field> exact = new ArrayList<>();
            List<Field> assignable = new ArrayList<>();
            Class<?> c = owner.getClass();
            while (c != null && c != Object.class) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    Class<?> ft = f.getType();
                    if (ft == targetType) {
                        exact.add(f);
                    } else if (ft != Object.class && targetType.isAssignableFrom(ft)) {
                        assignable.add(f);
                    }
                }
                c = c.getSuperclass();
            }
            Object chosen = pickFromFields(owner, exact);
            return chosen != null ? chosen : pickFromFields(owner, assignable);
        }

        private static Object pickFromFields(Object owner, List<Field> fields) throws Exception {
            if (fields.isEmpty()) return null;
            if (fields.size() == 1) {
                Field f = fields.get(0);
                f.setAccessible(true);
                return f.get(owner);
            }
            Object nonNull = null;
            int nonNullCount = 0;
            for (Field f : fields) {
                f.setAccessible(true);
                Object v = f.get(owner);
                if (v != null) {
                    nonNull = v;
                    nonNullCount++;
                }
            }
            return nonNullCount == 1 ? nonNull : null;
        }

        private static Boolean findUniqueBooleanField(Object owner) throws Exception {
            if (owner == null) return Boolean.FALSE;
            List<Field> boolFields = new ArrayList<>();
            Class<?> c = owner.getClass();
            while (c != null && c != Object.class) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    if (f.getType() == boolean.class) boolFields.add(f);
                }
                c = c.getSuperclass();
            }
            if (boolFields.size() == 1) {
                Field f = boolFields.get(0);
                f.setAccessible(true);
                return (Boolean) f.get(owner);
            }
            return Boolean.FALSE;
        }

        private static Object defaultPrimitiveValue(Class<?> pt) {
            if (pt == long.class) return 0L;
            if (pt == float.class) return 0.0f;
            if (pt == double.class) return 0.0d;
            if (pt == short.class) return (short) 0;
            if (pt == byte.class) return (byte) 0;
            if (pt == char.class) return '\0';
            return 0;
        }
    }

    private static Class<?> load(ClassLoader loader, String name) throws ClassNotFoundException {
        return Class.forName(name, false, loader);
    }

    private static Class<?> optionalLoad(ClassLoader loader, String name) {
        try {
            return Class.forName(name, false, loader);
        } catch (ClassNotFoundException ignored) {
            return null;
        }
    }

    private static Method method(Class<?> owner, String name, Class<?>... args) throws NoSuchMethodException {
        Method m = owner.getDeclaredMethod(name, args);
        m.setAccessible(true);
        return m;
    }

    private static Method optionalMethod(Class<?> owner, String name, Class<?>... args) {
        try {
            return method(owner, name, args);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static Method findMethod(Class<?> owner, String name, Class<?>... args) throws NoSuchMethodException {
        try {
            Method m = owner.getMethod(name, args);
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException ignored) {
            return method(owner, name, args);
        }
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Field optionalField(Class<?> owner, String name) {
        try {
            return field(owner, name);
        } catch (NoSuchFieldException ignored) {
            return null;
        }
    }
}
