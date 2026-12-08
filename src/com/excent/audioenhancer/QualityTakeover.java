package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.PluginContext;
import java.util.function.Supplier;

/** Download policy and native preferences follow the effective automatic selection state. */
final class QualityTakeover implements AutoCloseable {
    private final PluginContext runtime;
    private final HostResolver resolver;
    private final Supplier<Settings> settings;
    private DownloadPolicy downloads;
    private NativeQualityPage nativePage;
    private volatile boolean active;

    QualityTakeover(PluginContext runtime, HostResolver resolver, Supplier<Settings> settings) {
        this.runtime = runtime;
        this.resolver = resolver;
        this.settings = settings;
    }

    void install() {
        DownloadPolicy dl = new DownloadPolicy(runtime, resolver, () -> settings.get().effective(Settings.Scene.DOWNLOAD));
        try {
            dl.install();
            downloads = dl;
        } catch (Throwable error) {
            dl.close();
            runtime.log("下载音质接管在当前宿主版本不可用，已跳过", error);
        }
        try {
            NativeQualityPage np = new NativeQualityPage(runtime, () -> active);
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
        if (nativePage != null) {
            nativePage.close();
            nativePage = null;
        }
        if (downloads != null) {
            downloads.close();
            downloads = null;
        }
    }
}
