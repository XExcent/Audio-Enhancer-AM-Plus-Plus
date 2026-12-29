package com.excent.audioenhancer;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import com.excent.audioenhancer.coordinator.PluginPolicyReducer;
import com.excent.audioenhancer.coordinator.PluginPolicyReducer.CapabilityPolicyFacts;
import com.excent.audioenhancer.coordinator.PluginPolicyReducer.EffectivePolicy;
import com.excent.audioenhancer.coordinator.PluginPolicyReducer.TrackPolicyFacts;
import com.excent.audioenhancer.usb.UsbDacVolumeStore;
import dev.amenhancer.plugin.api.*;
import java.io.IOException;
import java.util.EnumMap;
import java.util.function.Consumer;
import static com.excent.audioenhancer.Settings.Feature.*;

public final class QualityPlugin extends AmppPlugin {
    static final String SAVED_ON = "已保存并启用设置";
    static final String SAVED_OFF = "已保存并停用设置";
    static final String SAVED_RESTART = "已保存设置，重启 Apple Music 后启用或停用";

    enum EffectTiming { IMMEDIATE, RESTART_REQUIRED }

    static EffectTiming effectTiming(Settings.Feature feature) {
        if (feature == null) throw new IllegalArgumentException("Expected a feature");
        return EffectTiming.IMMEDIATE;
    }

    static String saveToast(Settings.Feature feature, boolean checked) {
        return saveToast(effectTiming(feature), checked);
    }

    static String saveToast(EffectTiming timing, boolean checked) {
        return timing == EffectTiming.RESTART_REQUIRED ? SAVED_RESTART : (checked ? SAVED_ON : SAVED_OFF);
    }

    private PluginContext runtime;
    private HostResolver hostResolver;
    private DolbyCapabilityManager dolbyCapability;
    private SettingsStore store;
    private volatile Settings config = Settings.defaults();
    private final EnumMap<Settings.Feature, String> errors = new EnumMap<>(Settings.Feature.class);
    private volatile QualityTakeover quality;
    private volatile AudioOutputController usb;
    private AudioRouteAuthority routeAuthority;
    private volatile PlaybackNotifications notifications;
    private AutoCloseable usbSubscription, networkSubscription;
    private volatile boolean exclusiveActive;
    private PluginRegistration spatialSelectionListener;
    private volatile StreamSelection selection;
    private volatile MenuIntegration menu;
    private volatile SpatialBadgeBridge spatialBadgeBridge;
    private volatile SpatialBadgeBridge.ExternalSpatialState externalSpatialBadge =
            SpatialBadgeBridge.ExternalSpatialState.INACTIVE;
    private SingController sing;
    private LyricsControls lyricsControls;
    private volatile boolean closed;

    @Override public synchronized void onLoad(PluginContext context) throws Exception {
        if (!"com.apple.android.music".equals(context.getHostPackageName())) {
            throw new PluginUnsupportedException("仅支持 Apple Music");
        }
        runtime = context;
        hostResolver = new HostResolver(context);
        dolbyCapability = new DolbyCapabilityManager(context);
        store = new SettingsStore(runtime.getDataDirectory());
        try {
            config = store.read();
        } catch (IOException | IllegalArgumentException problem) {
            runtime.log("无法读取模块配置，本次使用默认设置", problem);
        }
        context.onClose(this::close);
        // Host scope is still PREPARING during onLoad: callbacks registered
        // here are not alive yet. Do not acquire a USB route or manufacture an
        // observation window before AM++ calls onStart on its active scope.
        spatialBadgeBridge = new SpatialBadgeBridge(context, this::onExternalSpatialBadgeChanged);
        for (Settings.Feature module : new Settings.Feature[]{QUALITY, MENU, TOAST, SING, KEEP_LYRICS_CONTROLS})
            startSavedModule(module);
        spatialBadgeBridge.start(captureOutbound(spatialBadgeBridge));
        publishSpatial();
    }

    @Override public synchronized void onStart() {
        if (closed || routeAuthority != null) return;
        // Observe from the earliest active plugin lifecycle. Pre-start tracks
        // have no USB grant. Their play/write calls are guarded individually.
        routeAuthority = new AudioRouteAuthority(runtime);
        try { routeAuthority.installAndProbe(); }
        catch (RuntimeException | LinkageError failure) {
            runtime.log("USB 音轨生命周期监听未就绪", failure);
        }
        if (!closed) startSavedModule(USB);
    }

    private void startSavedModule(Settings.Feature module) {
        if (closed || !config.checked(module)) return;
        if (HookGroup.installBlocked(runtime)) {
            errors.put(module, "Hook 注销未确认，请重启 Apple Music 后检查");
            return;
        }
        try {
            apply(module, config);
            errors.remove(module);
        } catch (Exception | LinkageError failure) {
            try {
                if (!closed) apply(module, config.withSwitch(module, false));
            } catch (Exception | LinkageError cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            errors.put(module, "已保存的设置未能启用，请查看插件日志");
            runtime.log("无法启动模块 " + module, failure);
        }
    }

    @Override public void onStop() { close(); }

    private void watchNetwork() {
        boolean needed = PluginPolicyReducer.needsNetworkWatch(closed, config, externalSpatialBadge.ready);
        if (!needed && networkSubscription != null) {
            try { networkSubscription.close(); } catch (Exception ignored) {}
            networkSubscription = null;
        }
        if (!needed || networkSubscription != null) return;
        try {
            ConnectivityManager manager = runtime.getApplication().getSystemService(ConnectivityManager.class);
            if (manager == null) return;
            ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) { networkChanged(); }
                @Override public void onLost(Network network) { networkChanged(); }
            };
            manager.registerDefaultNetworkCallback(callback, new Handler(Looper.getMainLooper()));
            networkSubscription = () -> manager.unregisterNetworkCallback(callback);
        } catch (RuntimeException | LinkageError ignored) {
            // The host may lack ACCESS_NETWORK_STATE. Selection events still refresh the scene.
        }
    }

    private synchronized void networkChanged() {
        if (closed || networkSubscription == null) return;
        publishSpatial();
        if (menu != null) menu.refresh();
    }

    private CapabilityPolicyFacts currentCapabilityFacts(StreamSelection sel) {
        if (sel != null) return sel.toCapabilityFacts();
        DolbyCapabilityManager.Snapshot dSnap = dolbyCapability != null ? dolbyCapability.currentSnapshot() : null;
        return new CapabilityPolicyFacts(
                quality != null, exclusiveActive,
                dSnap != null && dSnap.systemFallback(),
                dSnap != null && dSnap.deferSpatialForUsb(),
                dSnap != null && dSnap.isSoftwareDolbySupported(),
                config.effective(Settings.Scene.WIFI));
    }

    private SpatialBadgeBridge.AeOutboundState buildOutbound(
            PlaybackSession.Snapshot snap, EffectivePolicy effective, long command) {
        MenuIntegration currentMenu = menu;
        MenuConfig effectiveMenu = currentMenu == null ? null : currentMenu.getConfig();
        return new SpatialBadgeBridge.AeOutboundState(quality != null,
                effectiveMenu != null && (effectiveMenu.shortPressMenuEnabled || effectiveMenu.longPressMenuEnabled),
                snap != null && snap.singStereoOnly, exclusiveActive, notifications != null,
                snap == null ? 0 : snap.sessionId, snap == null ? null : snap.item,
                effective.spatialPolicy(), command);
    }

    private SpatialBadgeBridge.AeOutboundState captureOutbound(SpatialBadgeBridge bridge) {
        StreamSelection current = selection;
        PlaybackSession.Snapshot snap = current == null ? null : current.snapshot();
        TrackPolicyFacts track = current != null && snap != null ? current.toTrackFacts(snap) : TrackPolicyFacts.empty();
        return buildOutbound(snap, PluginPolicyReducer.derive(track, currentCapabilityFacts(current)), bridge.commands.get());
    }

    // Session listeners may run on the player thread during teardown; avoid plugin lock.
    // Publish USB, notifications, and SE from one snapshot and single Reducer evaluation.
    private void publishSpatial() {
        SpatialBadgeBridge bridge = spatialBadgeBridge;
        if (closed || bridge == null) return;
        synchronized (bridge) {
            if (closed || bridge != spatialBadgeBridge) return;
            AudioOutputController output = usb;
            StreamSelection current = selection;
            long command = bridge.commands.get();
            PlaybackSession.Snapshot snap = current == null ? null : current.snapshot();
            TrackPolicyFacts track = current != null && snap != null ? current.toTrackFacts(snap) : TrackPolicyFacts.empty();
            EffectivePolicy effective = PluginPolicyReducer.derive(track, currentCapabilityFacts(current));
            if (output != null) output.setBypassUsbForNativeDolby(
                    effective.usbNativeDolbyAllowed(), effective.bypassUsbForNativeDolby());
            SpatialBadgeBridge.AeOutboundState state = buildOutbound(snap, effective, command);
            PlaybackNotifications observer = notifications;
            if (observer != null) observer.updateSpatial(state, externalSpatialBadge);
            bridge.publishAeState(state);
        }
    }

    private void disconnectSelection() {
        PluginRegistration listener = spatialSelectionListener;
        StreamSelection old = selection;
        spatialSelectionListener = null;
        selection = null;
        try { if (listener != null) listener.close(); }
        finally { if (old != null) old.close(); }
    }

    private synchronized void updateUsbRoute(boolean active) {
        AudioOutputController output = usb;
        if (closed || output == null) return;
        exclusiveActive = active;
        if (!dolbyCapability.updateUsb(active, output.exclusiveConfig().spatialAudioPolicy)) return;
        try {
            // USB alone needs to recognize native playback without enabling other modules.
            if (selection == null || (quality == null && !interactive(config) && sing == null)) {
                configureSelection(quality != null, interactive(config), sing != null);
            }
            if (selection != null) {
                selection.onSpatialChanged(externalSpatialBadge);
                selection.onUsbPathChanged();
            }
            if (menu != null || externalSpatialBadge.active) configureMenu(config, true);
        } catch (Exception | LinkageError failure) {
            runtime.log("无法更新 USB 空间音频策略", failure);
        }
        publishSpatial();
    }

    private void disconnectUsb() {
        if (usbSubscription != null) {
            try { usbSubscription.close(); }
            catch (Exception | LinkageError failure) { runtime.log("USB 状态订阅注销未确认", failure); }
            usbSubscription = null;
        }
        if (!closed && exclusiveActive) updateUsbRoute(false);
        exclusiveActive = false;
        if (usb != null) usb.close();
        else if (routeAuthority != null) routeAuthority.close();
        usb = null;
        routeAuthority = null;
    }

    Settings currentSettings() { return config; }
    synchronized String moduleStatus(Settings.Feature module) { return errors.getOrDefault(module, ""); }

    synchronized DolbyCapabilityManager.Snapshot dolbyCapabilitySnapshot() {
        return dolbyCapability != null ? dolbyCapability.currentSnapshot()
                : new DolbyCapabilityManager.Snapshot(DolbyCapabilityManager.Status.UNKNOWN, "uninitialized", "plugin not loaded", 0L, 0L);
    }

    synchronized DolbyCapabilityManager.Snapshot refreshDolbyCapability() {
        return dolbyCapability == null ? dolbyCapabilitySnapshot() : dolbyCapability.refresh();
    }

    synchronized AutoCloseable observeDolbyCapability(Consumer<DolbyCapabilityManager.Snapshot> observer) {
        if (dolbyCapability != null) return dolbyCapability.observe(observer);
        observer.accept(dolbyCapabilitySnapshot());
        return () -> {};
    }

    synchronized UsbOutput.Status usbStatus() { return usb == null ? new UsbOutput.Status(false, "音频输出已关闭") : usb.bitPerfectStatus(); }
    synchronized AutoCloseable observeUsbStatus(Consumer<UsbOutput.Status> observer) {
        if (usb != null) return usb.observeBitPerfectStatus(observer);
        observer.accept(usbStatus()); return () -> {};
    }
    synchronized UsbOutput.Status usbExclusiveStatus() { return usb == null ? new UsbOutput.Status(false, "音频输出已关闭") : usb.exclusiveStatus(); }
    synchronized AutoCloseable observeUsbExclusiveStatus(Consumer<UsbOutput.Status> observer) {
        if (usb != null) return usb.observeExclusiveStatus(observer);
        observer.accept(usbExclusiveStatus()); return () -> {};
    }
    synchronized UsbExclusiveConfig usbExclusiveConfig() {
        return usb != null ? usb.exclusiveConfig()
                : runtime == null ? UsbExclusiveConfig.defaults() : new UsbExclusiveConfig.Store(runtime.getDataDirectory()).read();
    }

    synchronized String updateUsbExclusiveConfig(UsbExclusiveConfig next) {
        if (closed) return "设置页面已关闭";
        UsbExclusiveConfig previous = usbExclusiveConfig();
        String saved = UsbExclusiveConfig.updateToast(previous, next);
        if (usb != null) {
            if (!usb.updateExclusiveConfig(next)) return "保存设置失败，请重试";
            updateUsbRoute(usb.exclusiveStatus().active);
            return saved;
        }
        if (runtime == null) return "设置尚未就绪";
        try {
            new UsbExclusiveConfig.Store(runtime.getDataDirectory()).write(next);
            return saved;
        } catch (IOException | RuntimeException error) {
            runtime.log("保存 USB 独占设置失败", error);
            return "保存失败，请重试";
        }
    }

    synchronized int rememberedDacVolumeCount() {
        if (usb != null) return usb.rememberedDacVolumeCount();
        return runtime == null ? 0 : new UsbDacVolumeStore(runtime.getDataDirectory()).count();
    }

    synchronized String clearRememberedDacVolumes() {
        if (closed) return "设置页面已关闭";
        if (usb != null) return UsbDacVolumeStore.clearToast(usb.clearRememberedDacVolumes());
        if (runtime == null) return "设置尚未就绪";
        try { return UsbDacVolumeStore.clearToast(new UsbDacVolumeStore(runtime.getDataDirectory()).clear()); }
        catch (IOException | RuntimeException error) {
            runtime.log("清除 USB DAC 音量记忆失败", error);
            return "清除失败，请重试";
        }
    }

    synchronized void setUsbExclusiveVolume(UsbVolume.View origin, int index) { if (!closed && usb != null) usb.setExclusiveVolume(origin, index); }
    synchronized boolean requestUsbPermission() { return usb != null && usb.requestUsbPermission(); }
    synchronized SingController singController() { return sing; }

    synchronized SingUiState singUiState() {
        if (sing != null) return sing.state();
        SingDeviceProfile profile = SingDeviceProfile.detect();
        SingConfig cfg = SingConfig.defaults();
        if (runtime != null) {
            try { cfg = new SingConfigStore(runtime.getDataDirectory()).read(); }
            catch (Throwable ignored) {}
        }
        return new SingUiState(false, false, false, false, false, "",
                false, false, false, false, "未启用", profile.getSummaryText(),
                cfg, SingModelCatalog.builtInCatalog(), null, false, false, "", "", null, false);
    }

    synchronized AutoCloseable observeSingState(Consumer<SingUiState> observer) {
        if (sing != null) return sing.observe(observer);
        observer.accept(singUiState());
        return () -> {};
    }

    synchronized String setSwitch(Settings.Feature feature, boolean checked) {
        if (closed) return "设置页面已关闭";
        if (feature.parent != null && !config.enabled(feature.parent)) return "请先启用上级设置";
        if (checked && HookGroup.installBlocked(runtime)) return "Hook 注销未确认，请重启 Apple Music 后再启用";
        Settings previous = config;
        Settings next = previous.withSwitch(feature, checked);
        Settings.Feature module = feature;
        while (module.parent != null) module = module.parent;
        try {
            store.write(next);
        } catch (IOException | RuntimeException failure) {
            runtime.log("保存设置失败", failure);
            return "保存失败，请重试";
        }
        config = next;
        try {
            apply(module, next);
            if (HookGroup.installBlocked(runtime)) {
                errors.put(module, "已保存设置；注销未确认，请重启 Apple Music 后检查");
                return errors.get(module);
            }
            errors.remove(module);
            if (!checked && (feature == USB || feature == Settings.Feature.USB_EXCLUSIVE)
                    && usb != null && usb.isDraining()) return "已保存，当前音轨停止后退出 USB 独占";
            return saveToast(feature, checked);
        } catch (Exception | LinkageError failure) {
            if (HookGroup.installBlocked(runtime)) {
                // Do not try to re-register into an unresolved cleanup scope.
                // Persist the requested state for a fresh host lifetime.
                errors.put(module, "已保存设置；注销未确认，请重启 Apple Music 后检查");
                runtime.log("模块注销未确认", failure);
                return errors.get(module);
            }
            config = previous;
            try {
                apply(module, previous);
                store.write(previous);
            } catch (Exception | LinkageError rollback) {
                failure.addSuppressed(rollback);
                errors.put(module, "设置未完全恢复，请重启 Apple Music 后检查");
                runtime.log("恢复设置失败", failure);
                return errors.get(module);
            }
            runtime.log("应用设置失败 " + feature, failure);
            return "设置未能生效，已恢复原配置，请查看插件日志";
        }
    }

    synchronized String saveRoutes(Settings draft) {
        if (closed || quality == null) return "请先开启「音质选择增强」再保存";
        Settings next = config.withRoutesFrom(draft);
        try {
            store.write(next);
            config = next;
            StreamSelection current = selection;
            if (current != null) current.invalidateSelectionPolicy();
            publishSpatial();
            if (menu != null) menu.refresh();
            return "已保存音质设置";
        } catch (IOException | RuntimeException failure) {
            runtime.log("保存音质路线失败", failure);
            return "保存失败，请重试";
        }
    }

    private void apply(Settings.Feature module, Settings next) throws Exception {
        switch (module) {
            case QUALITY:
                if (!next.checked(QUALITY) && quality != null) {
                    quality.close();
                    quality = null;
                }
                configureSelection(next.checked(QUALITY), menu != null && interactive(next), next.checked(SING));
                if (next.checked(QUALITY) && quality == null) {
                    QualityTakeover candidate = new QualityTakeover(runtime, hostResolver, this::currentSettings, dolbyCapability);
                    candidate.install();
                    quality = candidate;
                }
                if (menu != null) menu.configure(next, interactive(next) ? selection : null);
                break;
            case USB:
                // SDK settings are normally exposed only after activation;
                // a saved pre-start intent is still just a setting, not a grant.
                if (routeAuthority == null) break;
                if (next.checked(USB)) {
                    if (usb == null) {
                        usb = new AudioOutputController(
                                runtime, new UsbExclusiveConfig.Store(runtime.getDataDirectory()), routeAuthority);
                        usb.setSpatialRendering(externalSpatialBadge.active);
                        usbSubscription = usb.observeExclusiveStatus(status -> updateUsbRoute(status.active));
                    }
                    usb.apply(next);
                    updateUsbRoute(usb.exclusiveStatus().active);
                } else if (usb != null) {
                    AudioOutputController old = usb;
                    old.apply(next);
                    updateUsbRoute(old.exclusiveStatus().active);
                    // The coordinator survives a disabled USB master so later
                    // toggles cannot start a second, blind track lifecycle window.
                    publishSpatial();
                }
                break;
            case TOAST:
                if (next.checked(TOAST) && notifications == null) {
                    PlaybackNotifications candidate = new PlaybackNotifications(runtime);
                    try {
                        candidate.install();
                        notifications = candidate;
                    } catch (Exception | LinkageError failure) {
                        candidate.close();
                        throw failure;
                    }
                } else if (!next.checked(TOAST) && notifications != null) {
                    notifications.close();
                    notifications = null;
                }
                break;
            case MENU:
                configureMenu(next);
                break;
            case KEEP_LYRICS_CONTROLS:
                if (next.checked(KEEP_LYRICS_CONTROLS)) {
                    ensureLyricsTimer().setExtrasEnabled(true);
                } else if (lyricsControls != null) {
                    lyricsControls.setExtrasEnabled(false);
                    if (!PluginPolicyReducer.needsLyricsTimer(next, sing != null, menu != null && interactive(next))) {
                        closeLyricsTimer();
                    }
                }
                break;
            case SING:
                configureSing(next);
                break;
            default:
                throw new IllegalArgumentException("Expected a module");
        }
        if (module == QUALITY) watchNetwork();
        publishSpatial();
    }

    private static boolean interactive(Settings settings) {
        return PluginPolicyReducer.isInteractiveMenuEnabled(settings);
    }

    private void configureSelection(boolean automatic, boolean interactive, boolean singGuard) throws Exception {
        if (!PluginPolicyReducer.needsStreamSelection(automatic, interactive, singGuard, exclusiveActive)) {
            disconnectSelection();
            if (sing != null) sing.refreshSelectionBinding();
            return;
        }
        if (selection == null) {
            StreamSelection candidate = new StreamSelection(runtime, this::currentSettings, dolbyCapability, spatialBadgeBridge.commands);
            try {
                candidate.configure(automatic, interactive, singGuard);
                candidate.start();
                selection = candidate;
                spatialSelectionListener = candidate.addListener(ignored -> publishSpatial());
            } catch (Exception | LinkageError failure) {
                candidate.close();
                throw failure;
            }
        } else {
            selection.configure(automatic, interactive, singGuard);
        }
        if (sing != null) sing.refreshSelectionBinding();
    }

    private void configureSing(Settings next) throws Exception {
        boolean wantSing = next.checked(SING);
        if (!wantSing) {
            if (sing != null) {
                sing.close();
                sing = null;
            }
            if (!PluginPolicyReducer.needsLyricsTimer(next, false, interactive(next))) closeLyricsTimer();
            configureSelection(quality != null, menu != null && interactive(next), false);
            return;
        }
        configureSelection(quality != null, menu != null && interactive(next), true);
        if (sing == null) {
            SingController candidate = new SingController(runtime, hostResolver, () -> selection);
            try {
                candidate.start();
                sing = candidate;
                try {
                    candidate.setLyricsTimer(ensureLyricsTimer());
                } catch (Exception | LinkageError unsupported) {
                    runtime.log("无法在唱歌标识动画期间暂停播控计时", unsupported);
                }
            } catch (Exception | LinkageError failure) {
                candidate.close();
                throw failure;
            }
        } else {
            sing.refreshSelectionBinding();
        }
    }

    private LyricsControls ensureLyricsTimer() {
        if (lyricsControls == null) lyricsControls = LyricsControls.install(runtime, hostResolver);
        return lyricsControls;
    }

    private void closeLyricsTimer() {
        LyricsControls previous = lyricsControls;
        lyricsControls = null;
        if (previous != null) previous.close();
    }

    synchronized void onExternalSpatialBadgeChanged(SpatialBadgeBridge.ExternalSpatialState next) {
        if (closed || externalSpatialBadge.equals(next)) return;
        boolean usbPathChanged = PluginPolicyReducer.didUsbSpatialInputsChange(
                exclusiveActive, externalSpatialBadge.usbSpatialEnabled, externalSpatialBadge.ready,
                externalSpatialBadge.nativeDolby, next.usbSpatialEnabled, next.ready, next.nativeDolby);
        externalSpatialBadge = next;
        if (dolbyCapability != null) dolbyCapability.updateSpatial(next);
        if (selection != null) {
            selection.onSpatialChanged(next);
            if (usbPathChanged) selection.onUsbPathChanged();
        }
        watchNetwork();
        if (usb != null) usb.setSpatialRendering(next.active);
        publishSpatial();
        if (!externalSpatialBadge.equals(next)) return;
        try {
            if (menu != null && (interactive(config) || config.enabled(EXTENDED_BADGE))) {
                menu.updateExternalSpatialBadge(next);
            } else {
                configureMenu(config, true);
            }
        } catch (Exception | LinkageError failure) {
            runtime.log("无法同步 SpatialEnhancer 音质标识", failure);
        }
    }

    private void configureMenu(Settings next) throws Exception {
        configureMenu(next, false);
    }

    private void configureMenu(Settings next, boolean externalChange) throws Exception {
        boolean interactive = interactive(next);
        boolean deferForUsb = dolbyCapability != null && dolbyCapability.deferSpatialForUsb();
        boolean active = PluginPolicyReducer.needsMenuIntegration(next, externalSpatialBadge.active, deferForUsb);
        if (!active && menu != null) {
            menu.close();
            menu = null;
        }
        // An SE notification must never reconfigure the playback or lyrics modules.
        if (!externalChange) configureSelection(quality != null, interactive, next.checked(SING));
        if (active) {
            MenuIntegration candidate = menu != null ? menu : new MenuIntegration(runtime, hostResolver, dolbyCapability);
            try {
                candidate.updateExternalSpatialBadge(externalSpatialBadge);
                candidate.configure(next, interactive ? selection : null);
                menu = candidate;
            } catch (Exception | LinkageError failure) {
                if (menu == null) candidate.close();
                throw failure;
            }
            LyricsControls timer = null;
            if (interactive) {
                try {
                    timer = ensureLyricsTimer();
                } catch (Exception | LinkageError unsupported) {
                    runtime.log("当前宿主不支持音质菜单暂停歌词页计时，保留原菜单", unsupported);
                }
            }
            menu.setLyricsTimer(timer);
        }
        if (!externalChange && !PluginPolicyReducer.needsLyricsTimer(next, sing != null, interactive)) closeLyricsTimer();
    }

    // Each independent feature gets its cleanup attempt, even when another hook registration fails.
    static Throwable closeSteps(Runnable... steps) {
        Throwable first = null;
        for (Runnable step : steps) {
            try { step.run(); }
            catch (Throwable failure) {
                if (first == null) first = failure;
                else if (first != failure) first.addSuppressed(failure);
            }
        }
        return first;
    }

    private synchronized void close() {
        if (closed) return;
        closed = true;
        // AM++ may already have revoked every logical hook before onStop /
        // context.onClose. We cannot retain that scope. Retire our owned output
        // first to limit the interval, without pretending to guard future host
        // calls after scope revocation or bypassing the host's hook cleanup.
        Throwable failure = closeSteps(
                this::disconnectUsb,
                () -> { if (spatialBadgeBridge != null) spatialBadgeBridge.close(); },
                () -> { spatialBadgeBridge = null; watchNetwork(); },
                this::closeLyricsTimer,
                () -> { if (sing != null) sing.close(); },
                () -> { if (menu != null) menu.close(); },
                () -> { if (quality != null) quality.close(); },
                this::disconnectSelection,
                () -> { if (notifications != null) notifications.close(); },
                () -> { if (dolbyCapability != null) dolbyCapability.close(); });
        externalSpatialBadge = SpatialBadgeBridge.ExternalSpatialState.INACTIVE;
        sing = null;
        menu = null;
        quality = null;
        notifications = null;
        dolbyCapability = null;
        if (failure != null) runtime.log("模块关闭时部分清理失败", failure);
    }

    @Override public PluginSettingsSession createSettings(Context context) {
        return new QualitySettings(context, this);
    }
}
