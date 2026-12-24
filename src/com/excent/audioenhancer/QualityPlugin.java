package com.excent.audioenhancer;

import android.content.Context;
import dev.amenhancer.plugin.api.*;
import java.io.IOException;
import java.util.EnumMap;
import java.util.function.Consumer;
import static com.excent.audioenhancer.Settings.Feature.*;

public final class QualityPlugin extends AmppPlugin {
    static final String SAVED_ON = "已保存并启用设置";
    static final String SAVED_OFF = "已保存并停用设置";
    static final String SAVED_RESTART = "已保存设置，重启 Apple Music 后启用或停用";

    enum EffectTiming {
        IMMEDIATE,
        RESTART_REQUIRED
    }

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
    private QualityTakeover quality;
    private AudioOutputController usb;
    private PlaybackNotifications notifications;
    private StreamSelection selection;
    private MenuIntegration menu;
    private SpatialBadgeBridge spatialBadgeBridge;
    private volatile SpatialBadgeBridge.ExternalBadgeState externalSpatialBadge =
            SpatialBadgeBridge.ExternalBadgeState.INACTIVE;
    private SingController sing;
    private LyricsControls lyricsControls;
    private boolean closed;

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
        for (Settings.Feature module : new Settings.Feature[]{QUALITY, USB, MENU, TOAST, SING, KEEP_LYRICS_CONTROLS}) {
            if (!config.checked(module)) continue;
            try {
                apply(module, config);
            } catch (Exception | LinkageError failure) {
                try {
                    apply(module, config.withSwitch(module, false));
                } catch (Exception | LinkageError cleanup) {
                    failure.addSuppressed(cleanup);
                }
                errors.put(module, "已保存的设置未能启用，请查看插件日志");
                runtime.log("无法启动模块 " + module, failure);
            }
        }
        spatialBadgeBridge = new SpatialBadgeBridge(context, this::onExternalSpatialBadgeChanged);
        spatialBadgeBridge.start(); // Also reads the state after SE's synchronous response.
    }

    Settings currentSettings() { return config; }
    synchronized String moduleStatus(Settings.Feature module) { return errors.getOrDefault(module, ""); }

    synchronized DolbyCapabilityManager.Snapshot dolbyCapabilitySnapshot() {
        return dolbyCapability == null
                ? new DolbyCapabilityManager.Snapshot(
                        DolbyCapabilityManager.Status.UNKNOWN, "uninitialized", "plugin not loaded", 0L, 0L)
                : dolbyCapability.currentSnapshot();
    }

    synchronized DolbyCapabilityManager.Snapshot refreshDolbyCapability() {
        return dolbyCapability == null ? dolbyCapabilitySnapshot() : dolbyCapability.refresh();
    }

    synchronized AutoCloseable observeDolbyCapability(Consumer<DolbyCapabilityManager.Snapshot> observer) {
        if (dolbyCapability != null) return dolbyCapability.observe(observer);
        observer.accept(dolbyCapabilitySnapshot());
        return () -> {};
    }

    synchronized UsbOutput.Status usbStatus() {
        return usb == null ? new UsbOutput.Status(false, "音频输出已关闭") : usb.bitPerfectStatus();
    }

    synchronized AutoCloseable observeUsbStatus(Consumer<UsbOutput.Status> observer) {
        if (usb != null) return usb.observeBitPerfectStatus(observer);
        observer.accept(usbStatus());
        return () -> {};
    }

    synchronized UsbOutput.Status usbExclusiveStatus() {
        return usb == null ? new UsbOutput.Status(false, "音频输出已关闭") : usb.exclusiveStatus();
    }

    synchronized AutoCloseable observeUsbExclusiveStatus(Consumer<UsbOutput.Status> observer) {
        if (usb != null) return usb.observeExclusiveStatus(observer);
        observer.accept(usbExclusiveStatus());
        return () -> {};
    }

    synchronized UsbExclusiveConfig usbExclusiveConfig() {
        if (usb != null) return usb.exclusiveConfig();
        return runtime == null
                ? UsbExclusiveConfig.defaults()
                : new UsbExclusiveConfig.Store(runtime.getDataDirectory()).read();
    }

    synchronized String updateUsbExclusiveConfig(UsbExclusiveConfig next) {
        if (closed) return "设置页面已关闭";
        String saved = "已更新硬件音量设置";
        if (usb != null) {
            return usb.updateExclusiveConfig(next) ? saved : "保存设置失败，请重试";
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

    synchronized void setUsbExclusiveVolume(UsbVolume.View origin, int index) {
        if (!closed && usb != null) usb.setExclusiveVolume(origin, index);
    }

    synchronized boolean requestUsbPermission() {
        return usb != null && usb.requestUsbPermission();
    }

    synchronized SingController singController() {
        return sing;
    }

    synchronized SingUiState singUiState() {
        if (sing != null) return sing.state();
        SingDeviceProfile profile = SingDeviceProfile.detect();
        SingConfig cfg = SingConfig.defaults();
        if (runtime != null) {
            try {
                cfg = new SingConfigStore(runtime.getDataDirectory()).read();
            } catch (Throwable ignored) {}
        }
        return new SingUiState(
                false, false, false, false, false, "",
                false, false, false, false, "未启用",
                profile.getSummaryText(),
                cfg,
                SingModelCatalog.builtInCatalog(),
                null,
                false,
                false,
                "",
                ""
        );
    }

    synchronized AutoCloseable observeSingState(Consumer<SingUiState> observer) {
        if (sing != null) return sing.observe(observer);
        observer.accept(singUiState());
        return () -> {};
    }

    synchronized String setSwitch(Settings.Feature feature, boolean checked) {
        if (closed) return "设置页面已关闭";
        if (feature.parent != null && !config.enabled(feature.parent)) return "请先启用上级设置";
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
            errors.remove(module);
            return saveToast(feature, checked);
        } catch (Exception | LinkageError failure) {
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
                if (next.checked(USB)) {
                    if (usb == null) {
                        usb = new AudioOutputController(
                                runtime, new UsbExclusiveConfig.Store(runtime.getDataDirectory()));
                    }
                    usb.apply(next);
                } else if (usb != null) {
                    usb.close();
                    usb = null;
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
                    if (menu == null || !interactive(next)) closeLyricsTimer();
                }
                break;
            case SING:
                configureSing(next);
                break;
            default:
                throw new IllegalArgumentException("Expected a module");
        }
    }

    private static boolean interactive(Settings settings) {
        return settings.enabled(QUICK_MENU) || settings.enabled(FAST_MENU);
    }

    private void configureSelection(boolean automatic, boolean interactive, boolean singGuard) throws Exception {
        if (!automatic && !interactive && !singGuard) {
            if (selection != null) selection.close();
            selection = null;
            if (sing != null) sing.refreshSelectionBinding();
            return;
        }
        if (selection == null) {
            StreamSelection candidate = new StreamSelection(runtime, this::currentSettings, dolbyCapability);
            try {
                candidate.configure(automatic, interactive, singGuard);
                candidate.start();
                selection = candidate;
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
            configureSelection(quality != null, menu != null && interactive(next), false);
            return;
        }
        configureSelection(quality != null, menu != null && interactive(next), true);
        if (sing == null) {
            SingController candidate = new SingController(runtime, hostResolver, () -> selection,
                    () -> externalSpatialBadge.active);
            try {
                candidate.start();
                sing = candidate;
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

    synchronized void onExternalSpatialBadgeChanged(SpatialBadgeBridge.ExternalBadgeState next) {
        if (closed || externalSpatialBadge.equals(next)) return;
        externalSpatialBadge = next;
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
        boolean menuConfigured = interactive || next.enabled(EXTENDED_BADGE);
        boolean active = menuConfigured || externalSpatialBadge.active;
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
        if (!externalChange && !interactive && !next.checked(KEEP_LYRICS_CONTROLS)) closeLyricsTimer();
    }

    private synchronized void close() {
        closed = true;
        if (spatialBadgeBridge != null) spatialBadgeBridge.close();
        spatialBadgeBridge = null;
        externalSpatialBadge = SpatialBadgeBridge.ExternalBadgeState.INACTIVE;
        closeLyricsTimer();
        if (sing != null) sing.close();
        if (menu != null) menu.close();
        if (quality != null) quality.close();
        if (selection != null) selection.close();
        if (notifications != null) notifications.close();
        if (usb != null) usb.close();
        if (dolbyCapability != null) dolbyCapability.close();
        sing = null;
        menu = null;
        quality = null;
        selection = null;
        notifications = null;
        usb = null;
        dolbyCapability = null;
    }

    @Override public PluginSettingsSession createSettings(Context context) {
        return new QualitySettings(context, this);
    }
}
