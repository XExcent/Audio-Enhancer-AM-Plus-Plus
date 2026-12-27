package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.PluginContext;
import java.util.function.Supplier;

/** Download policy and native preferences follow the effective automatic selection state. */
final class QualityTakeover implements AutoCloseable {
    private final PluginContext runtime;
    private final HostResolver resolver;
    private final Supplier<Settings> settings;
    private final DolbyCapabilityManager dolbyCapability;
    private final boolean ownsDolbyCapability;
    private DownloadPolicy downloads;
    private NativeQualityPage nativePage;
    private volatile boolean active;

    QualityTakeover(PluginContext runtime, HostResolver resolver, Supplier<Settings> settings) {
        this(runtime, resolver, settings, null);
    }

    QualityTakeover(
            PluginContext runtime,
            HostResolver resolver,
            Supplier<Settings> settings,
            DolbyCapabilityManager dolbyCapability) {
        this.runtime = runtime;
        this.resolver = resolver;
        this.settings = settings;
        if (dolbyCapability != null) {
            this.dolbyCapability = dolbyCapability;
            this.ownsDolbyCapability = false;
        } else {
            this.dolbyCapability = new DolbyCapabilityManager(runtime);
            this.ownsDolbyCapability = true;
        }
    }

    void install() {
        DownloadPolicy dl = new DownloadPolicy(
                runtime,
                resolver,
                () -> settings.get().effective(Settings.Scene.DOWNLOAD),
                dolbyCapability::isHardwareDolbySupported, () -> dolbyCapability.externalSpatial().version == 2);
        try {
            dl.install();
            downloads = dl;
        } catch (Throwable error) {
            dl.close();
            runtime.log("下载音质接管在当前宿主版本不可用，已跳过", error);
        }
        try {
            NativeQualityPage np = new NativeQualityPage(
                    runtime,
                    () -> active,
                    dolbyCapability::isHardwareDolbySupportedForVisibleSetting);
            try {
                np.install();
                nativePage = np;
            } catch (Throwable error) {
                np.close();
                throw error;
            }
        } catch (Throwable error) {
            runtime.log("原生设置页接管在当前宿主版本不可用，已跳过", error);
        }
        active = true;
    }

    @Override public void close() {
        active = false;
        NativeQualityPage page = nativePage;
        DownloadPolicy dl = downloads;
        nativePage = null;
        downloads = null;
        Throwable failure = QualityPlugin.closeSteps(
                () -> { if (page != null) page.close(); },
                () -> { if (dl != null) dl.close(); },
                () -> { if (ownsDolbyCapability) dolbyCapability.close(); });
        if (failure != null) runtime.log("音质接管关闭时部分清理失败", failure);
    }
}
