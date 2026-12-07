package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.PluginContext;
import java.util.function.Supplier;

/** Download policy and native preferences follow the effective automatic selection state. */
final class QualityTakeover implements AutoCloseable {
    private final DownloadPolicy downloads;
    private final NativeQualityPage nativePage;
    private volatile boolean active;

    QualityTakeover(PluginContext runtime, Supplier<Settings> settings) throws ReflectiveOperationException {
        downloads = new DownloadPolicy(runtime, () -> settings.get().effective(Settings.Scene.DOWNLOAD));
        nativePage = new NativeQualityPage(runtime, () -> active);
    }

    void install() throws Exception {
        try {
            downloads.install();
            nativePage.install();
            active = true;
        } catch (Exception | LinkageError failure) {
            close();
            throw failure;
        }
    }

    @Override public void close() {
        active = false;
        nativePage.close();
        downloads.close();
    }
}
