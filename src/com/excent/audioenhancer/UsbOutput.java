package com.excent.audioenhancer;

import android.os.Build;
import dev.amenhancer.plugin.api.PluginContext;

interface UsbOutput extends AutoCloseable {
    final class Status {
        final boolean supported;
        final String message;
        Status(boolean supported, String message) {
            this.supported = supported;
            this.message = message;
        }
    }
    Status status();
    void setEnabled(boolean enabled);
    void close();

    static UsbOutput create(PluginContext context) {
        if (Build.VERSION.SDK_INT < 34) return unavailable("需要 Android 14 或更高版本");
        try {
            return new UsbOutput34(context);
        } catch (Exception | LinkageError failure) {
            context.log("USB output initialization failed", failure);
            return unavailable("无法初始化 USB 输出检测，请查看插件日志");
        }
    }
    static UsbOutput unavailable(String reason) {
        return new UsbOutput() {
            private final Status status = new Status(false, reason);
            public Status status() { return status; }
            public void setEnabled(boolean enabled) {}
            public void close() {}
        };
    }
}
