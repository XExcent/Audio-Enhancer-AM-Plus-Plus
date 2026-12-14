package com.excent.audioenhancer;

import java.nio.ByteBuffer;

/** JNI bridge to libaudioenhancer_usb.so (UAC 1.0/2.0 user-space isochronous USB engine). */
final class UsbNativeBridge {
    private static volatile boolean loaded;
    private static volatile String loadError = "";

    private UsbNativeBridge() {}

    static synchronized boolean ensureLoaded() {
        if (loaded) return true;
        try {
            System.loadLibrary("audioenhancer_usb");
            loaded = true;
            loadError = "";
            return true;
        } catch (UnsatisfiedLinkError | SecurityException error) {
            String msg = error.getMessage();
            loadError = msg != null && !msg.trim().isEmpty()
                    ? msg.trim()
                    : error.getClass().getSimpleName();
            return false;
        }
    }

    static boolean isLoaded() {
        return loaded;
    }

    static String lastLoadError() {
        return loadError;
    }

    static native long nativeOpen(
            int fd,
            int outEp,
            int feedbackEp,
            int feedbackBytes,
            int uacVersion,
            int sampleRate,
            int channels,
            int subslotBytes,
            int validBits,
            int maxPacketSize,
            int bInterval,
            int syncType,
            int ringFramesHint);

    static native void nativeStart(long handle);

    static native void nativePause(long handle);

    static native void nativeStop(long handle);

    static native void nativeFlush(long handle);

    static native void nativeClose(long handle);

    static native int nativeWriteDirect(
            long handle, ByteBuffer buffer, int offset, int length, int srcEncoding, boolean blocking);

    static native int nativeWriteArray(
            long handle, byte[] array, int offset, int length, int srcEncoding, boolean blocking);

    static native void nativeSetSystemGain(long handle, float gain);

    static native void nativeSetSoftwareGain(long handle, float gain);

    static native void nativeGetClockSnapshot(long handle, long[] out);

    static native boolean nativeIsDisconnected(long handle);

    static native void nativeGetDiagnostics(long handle, double[] out);
}
