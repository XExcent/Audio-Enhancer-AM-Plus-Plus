package com.excent.audioenhancer;

import android.Manifest;
import android.app.Application;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import dev.amenhancer.plugin.api.PluginContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages USB Audio Class 1.0/2.0 device discovery, UsbManager permissions, UAC control transfers
 * (sample rate & hardware Feature Unit volume), WakeLock lifecycle, and native URB stream handles.
 */
final class UsbAudioDeviceController implements AutoCloseable {
    static final String ACTION_USB_PERMISSION = "com.excent.audioenhancer.USB_PERMISSION";
    private static final String ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";

    private static final int USB_DIR_OUT = 0x00;
    private static final int USB_DIR_IN = 0x80;
    private static final int USB_TYPE_CLASS = 0x20;
    private static final int USB_RECIP_INTERFACE = 0x01;
    private static final int USB_RECIP_ENDPOINT = 0x02;

    private static final int REQ_SET_IF_OUT = USB_DIR_OUT | USB_TYPE_CLASS | USB_RECIP_INTERFACE; // 0x21
    private static final int REQ_GET_IF_IN = USB_DIR_IN | USB_TYPE_CLASS | USB_RECIP_INTERFACE;   // 0xA1
    private static final int REQ_SET_EP_OUT = USB_DIR_OUT | USB_TYPE_CLASS | USB_RECIP_ENDPOINT;  // 0x22

    private static final int UAC2_CUR = 0x01;
    private static final int UAC2_RANGE = 0x02;
    private static final int UAC1_SET_CUR = 0x01;
    private static final int UAC1_GET_MIN = 0x82;
    private static final int UAC1_GET_MAX = 0x83;
    private static final int UAC1_GET_RES = 0x84;

    private static final int CS_SAM_FREQ_CONTROL = 0x01;
    private static final int CX_CLOCK_SELECTOR_CONTROL = 0x01;
    private static final int FU_MUTE_CONTROL = 0x01;
    private static final int FU_VOLUME_CONTROL = 0x02;

    static final class DeviceSnapshot {
        final boolean hasDevice;
        final boolean authorized;
        final String productName;
        final int uacVersion;
        final int maxRateHz;
        final int maxBits;
        final boolean supportsHardwareVolume;

        DeviceSnapshot(boolean hasDevice, boolean authorized, String productName,
                       int uacVersion, int maxRateHz, int maxBits, boolean supportsHardwareVolume) {
            this.hasDevice = hasDevice;
            this.authorized = authorized;
            this.productName = productName;
            this.uacVersion = uacVersion;
            this.maxRateHz = maxRateHz;
            this.maxBits = maxBits;
            this.supportsHardwareVolume = supportsHardwareVolume;
        }
    }

    static final class ActiveStream {
        final int deviceId;
        final int sampleRate;
        final int channels;
        final int targetBits;
        final int sourceEncoding;
        final int uacVersion;
        final String deviceName;
        volatile boolean hardwareVolumeActive;
        final int bufferDurationMs;
        final long nativeHandle;
        final AtomicBoolean released = new AtomicBoolean();
        volatile String hardwareVolumeLabel;

        ActiveStream(int deviceId, int sampleRate, int channels, int targetBits, int sourceEncoding,
                     int uacVersion, String deviceName, boolean hardwareVolumeActive,
                     int bufferDurationMs, long nativeHandle, String hardwareVolumeLabel) {
            this.deviceId = deviceId;
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.targetBits = targetBits;
            this.sourceEncoding = sourceEncoding;
            this.uacVersion = uacVersion;
            this.deviceName = deviceName;
            this.hardwareVolumeActive = hardwareVolumeActive;
            this.bufferDurationMs = bufferDurationMs;
            this.nativeHandle = nativeHandle;
            this.hardwareVolumeLabel = hardwareVolumeLabel;
        }
    }

    private static final class CachedDevice {
        final UsbDevice device;
        final UsbAudioDescriptorParser.DeviceProfile profile;
        List<Integer> clockRates;
        int volMinRaw = -15360;
        int volMaxRaw = 0;
        int volResRaw = 256;
        boolean volRangeQueried;

        CachedDevice(UsbDevice device, UsbAudioDescriptorParser.DeviceProfile profile, List<Integer> clockRates) {
            this.device = device;
            this.profile = profile;
            this.clockRates = clockRates;
        }
    }

    private final PluginContext runtime;
    private final Application app;
    private final UsbManager usbManager;
    private final AudioManager audioManager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PowerManager.WakeLock wakeLock;
    private final Object stateLock = new Object();
    private final Map<Integer, CachedDevice> probedCache = new HashMap<>();
    private final Set<Integer> permissionDeniedOrAsked = new HashSet<>();
    private final Runnable onStateChanged;

    private UsbDeviceConnection openConnection;
    private int openDeviceId = -1;
    private final List<UsbInterface> claimedInterfaces = new ArrayList<>();
    private ActiveStream activeStream;
    private boolean preferHardwareVolume;
    volatile String lastOpenError;
    static final class Busy extends Exception {}
    private boolean registered;
    private volatile boolean closed;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (closed || intent == null) return;
            String action = intent.getAction();
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (dev != null) {
                    synchronized (stateLock) {
                        permissionDeniedOrAsked.remove(dev.getDeviceId());
                        probedCache.remove(dev.getDeviceId());
                    }
                }
                notifyStateChanged();
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (dev != null) handleDetached(dev.getDeviceId());
                notifyStateChanged();
            } else if (ACTION_USB_PERMISSION.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (dev != null) {
                    synchronized (stateLock) {
                        if (granted) {
                            permissionDeniedOrAsked.remove(dev.getDeviceId());
                            probedCache.remove(dev.getDeviceId());
                        } else {
                            permissionDeniedOrAsked.add(dev.getDeviceId());
                        }
                    }
                }
                notifyStateChanged();
            } else if (ACTION_VOLUME_CHANGED.equals(action)) {
                syncLiveHardwareVolume();
            }
        }
    };

    UsbAudioDeviceController(PluginContext runtime, Runnable onStateChanged) {
        this.runtime = runtime;
        this.app = runtime.getApplication();
        this.usbManager = (UsbManager) app.getSystemService(Context.USB_SERVICE);
        this.audioManager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        this.onStateChanged = onStateChanged;

        PowerManager.WakeLock wl = null;
        if (app.checkSelfPermission(Manifest.permission.WAKE_LOCK) == PackageManager.PERMISSION_GRANTED) {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                try {
                    wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "audioenhancer:usb_exclusive");
                    wl.setReferenceCounted(false);
                } catch (RuntimeException error) {
                    runtime.log("WakeLock creation failed", error);
                }
            }
        }
        this.wakeLock = wl;
    }

    boolean isUsbHostAvailable() {
        return usbManager != null;
    }

    void startListening() {
        synchronized (stateLock) {
            if (closed || registered) return;
            IntentFilter filter = new IntentFilter();
            filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
            filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
            filter.addAction(ACTION_USB_PERMISSION);
            filter.addAction(ACTION_VOLUME_CHANGED);
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
                } else {
                    app.registerReceiver(receiver, filter);
                }
                registered = true;
            } catch (RuntimeException error) {
                runtime.log("USB broadcast receiver registration failed", error);
            }
        }
    }

    void stopListening() {
        synchronized (stateLock) {
            if (registered) {
                registered = false;
                try {
                    app.unregisterReceiver(receiver);
                } catch (RuntimeException ignored) {}
            }
        }
    }

    static boolean isUsbAudioDevice(UsbDevice device) {
        if (device == null) return false;
        int count = device.getInterfaceCount();
        for (int i = 0; i < count; i++) {
            UsbInterface intf = device.getInterface(i);
            if (intf != null
                    && intf.getInterfaceClass() == UsbConstants.USB_CLASS_AUDIO
                    && intf.getInterfaceSubclass() == 2) {
                return true;
            }
        }
        return false;
    }

    static String deviceDisplayName(UsbDevice device) {
        if (device == null) return "USB DAC";
        String product = device.getProductName();
        String mfg = device.getManufacturerName();
        if (product != null && !product.trim().isEmpty()) {
            return product.trim();
        }
        if (mfg != null && !mfg.trim().isEmpty()) {
            return mfg.trim();
        }
        return String.format(java.util.Locale.ROOT, "USB DAC (%04X:%04X)",
                device.getVendorId(), device.getProductId());
    }

    private UsbDevice findPrimaryUsbAudioDevice() {
        if (usbManager == null) return null;
        Map<String, UsbDevice> map;
        try {
            map = usbManager.getDeviceList();
        } catch (RuntimeException error) {
            runtime.log("UsbManager.getDeviceList failed", error);
            return null;
        }
        if (map == null || map.isEmpty()) return null;
        UsbDevice firstAuthorized = null;
        UsbDevice firstCandidate = null;
        for (UsbDevice dev : map.values()) {
            if (!isUsbAudioDevice(dev)) continue;
            if (firstCandidate == null) firstCandidate = dev;
            if (usbManager.hasPermission(dev)) {
                firstAuthorized = dev;
                break;
            }
        }
        return firstAuthorized != null ? firstAuthorized : firstCandidate;
    }

    DeviceSnapshot snapshot() {
        UsbDevice dev = findPrimaryUsbAudioDevice();
        if (dev == null || usbManager == null) {
            return new DeviceSnapshot(false, false, "", 0, 0, 0, false);
        }
        String name = deviceDisplayName(dev);
        boolean authorized = false;
        try {
            authorized = usbManager.hasPermission(dev);
        } catch (RuntimeException ignored) {}
        if (!authorized) {
            return new DeviceSnapshot(true, false, name, 0, 0, 0, false);
        }
        CachedDevice cached = ensureProbed(dev);
        if (cached == null || cached.profile == null) {
            return new DeviceSnapshot(true, true, name, 0, 0, 0, false);
        }
        int maxRate = 0;
        for (Integer r : cached.clockRates) {
            if (r > maxRate) maxRate = r;
        }
        int maxBits = 0;
        for (UsbAudioDescriptorParser.StreamingAltSetting alt : cached.profile.playbackAlts) {
            for (Integer r : alt.discreteRates) {
                if (r > maxRate) maxRate = r;
            }
            int bits = alt.bitResolution > 0 ? alt.bitResolution : (alt.subslotBytes * 8);
            if (bits > maxBits) maxBits = bits;
        }
        boolean hwVol = cached.profile.featureUnit != null && cached.profile.featureUnit.supportsVolume();
        return new DeviceSnapshot(true, true, name, cached.profile.uacVersion, maxRate, maxBits, hwVol);
    }

    boolean requestPermission(boolean forcePrompt) {
        UsbDevice dev = findPrimaryUsbAudioDevice();
        if (dev == null || usbManager == null || closed) return false;
        try {
            if (usbManager.hasPermission(dev)) return true;
        } catch (RuntimeException ignored) {
            return false;
        }
        synchronized (stateLock) {
            if (!forcePrompt && !permissionDeniedOrAsked.add(dev.getDeviceId())) {
                return false;
            }
            if (forcePrompt) permissionDeniedOrAsked.add(dev.getDeviceId());
        }
        try {
            Intent permIntent = new Intent(ACTION_USB_PERMISSION).setPackage(app.getPackageName());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(app, 0, permIntent, flags);
            usbManager.requestPermission(dev, pi);
            return true;
        } catch (RuntimeException error) {
            runtime.log("UsbManager.requestPermission failed", error);
            return false;
        }
    }

    boolean hasAuthorizedPlaybackCandidate(int sampleRate, int channels, int encoding) {
        int bits = UsbAudioDescriptorParser.sourceBitDepth(encoding);
        if (bits <= 0) return false;
        UsbDevice dev = findPrimaryUsbAudioDevice();
        if (dev == null || usbManager == null) return false;
        try {
            if (!usbManager.hasPermission(dev)) return false;
        } catch (RuntimeException ignored) {
            return false;
        }
        CachedDevice cached = ensureProbed(dev);
        if (cached == null || cached.profile == null) return false;
        return UsbAudioDescriptorParser.selectBestAltSetting(
                cached.profile, cached.clockRates, sampleRate, channels, bits) != null;
    }

    private CachedDevice ensureProbed(UsbDevice dev) {
        synchronized (stateLock) {
            CachedDevice existing = probedCache.get(dev.getDeviceId());
            if (existing != null) return existing;
        }
        UsbDeviceConnection tempConn = null;
        boolean reuseExistingConn = false;
        UsbDeviceConnection conn;
        synchronized (stateLock) {
            if (openConnection != null && openDeviceId == dev.getDeviceId()) {
                conn = openConnection;
                reuseExistingConn = true;
            } else {
                tempConn = usbManager.openDevice(dev);
                conn = tempConn;
            }
        }
        if (conn == null) return null;
        try {
            byte[] rawDesc = conn.getRawDescriptors();
            UsbAudioDescriptorParser.DeviceProfile profile = UsbAudioDescriptorParser.parse(rawDesc);
            if (profile == null) return null;

            List<Integer> clockRates = Collections.emptyList();
            if (profile.uacVersion == 2 && !profile.playbackAlts.isEmpty()) {
                UsbAudioDescriptorParser.ClockInfo clk = profile.playbackAlts.get(0).clock;
                if (clk != null && clk.clockId > 0) {
                    clockRates = queryUac2ClockRates(conn, profile.controlInterface, clk.clockId);
                }
            }
            CachedDevice cached = new CachedDevice(dev, profile, clockRates);
            if (profile.featureUnit != null && profile.featureUnit.supportsVolume()) {
                queryFeatureUnitRange(conn, profile.uacVersion, profile.featureUnit, cached);
            }
            synchronized (stateLock) {
                probedCache.put(dev.getDeviceId(), cached);
            }
            return cached;
        } catch (RuntimeException error) {
            runtime.log("USB descriptor probe failed", error);
            return null;
        } finally {
            if (!reuseExistingConn && tempConn != null) {
                try {
                    tempConn.close();
                } catch (RuntimeException ignored) {}
            }
        }
    }

    ActiveStream openStream(int sampleRate, int channels, int sourceEncoding, UsbExclusiveConfig config) throws Busy {
        if (closed || !UsbNativeBridge.ensureLoaded()) return null;
        int srcBits = UsbAudioDescriptorParser.sourceBitDepth(sourceEncoding);
        if (srcBits <= 0) return null;

        UsbDevice dev = findPrimaryUsbAudioDevice();
        if (dev == null || usbManager == null) return null;
        try {
            if (!usbManager.hasPermission(dev)) return null;
        } catch (RuntimeException ignored) {
            return null;
        }
        CachedDevice cached = ensureProbed(dev);
        if (cached == null || cached.profile == null) return null;

        UsbAudioDescriptorParser.StreamingAltSetting alt =
                UsbAudioDescriptorParser.selectBestAltSetting(
                        cached.profile, cached.clockRates, sampleRate, channels, srcBits);
        if (alt == null) return null;

        UsbExclusiveConfig effectiveCfg = config != null ? config : UsbExclusiveConfig.defaults();
        synchronized (stateLock) {
            if (closed) return null;
            if (activeStream != null) throw new Busy();
            lastOpenError = null;
            try {
                openConnection = usbManager.openDevice(dev);
                if (openConnection == null) return null;
                openDeviceId = dev.getDeviceId();
                return startStreamLocked(dev, cached, alt, sampleRate, sourceEncoding, effectiveCfg);
            } catch (RuntimeException | LinkageError error) {
                runtime.log("USB exclusive setup failed", error);
                return null;
            } finally {
                if (activeStream == null) {
                    releaseClaimedInterfacesLocked();
                    closeConnectionLocked();
                    releaseWakeLockLocked();
                    if (lastOpenError == null) lastOpenError = "USB 独占启动失败，已回退系统输出";
                    notifyStateChanged();
                }
            }
        }
    }

    private ActiveStream startStreamLocked(UsbDevice dev, CachedDevice cached,
            UsbAudioDescriptorParser.StreamingAltSetting alt, int sampleRate, int sourceEncoding,
            UsbExclusiveConfig effectiveCfg) {
        int fd = openConnection.getFileDescriptor();
        if (fd < 0) return null;
        UsbInterface control = findAndroidInterface(dev, cached.profile.controlInterface, 0);
        UsbInterface idle = findAndroidInterface(dev, alt.interfaceNumber, 0);
        UsbInterface target = findAndroidInterface(dev, alt.interfaceNumber, alt.alternateSetting);
        if (target == null) return null;
        if (control != null && openConnection.claimInterface(control, true)) claimedInterfaces.add(control);
        if (!openConnection.claimInterface(target, true)) return null;
        claimedInterfaces.add(target);
        if (idle != null && alt.alternateSetting != 0 && !openConnection.setInterface(idle)) return null;
        if (alt.uacVersion == 1 && !openConnection.setInterface(target)) return null;
        if (!applySampleRate(openConnection, cached.profile.controlInterface, alt, sampleRate)) {
            lastOpenError = "DAC 未确认 " + sampleRate + " Hz，已回退系统输出";
            runtime.log(lastOpenError, null);
            return null;
        }
        if (alt.uacVersion == 2 && !openConnection.setInterface(target)) return null;
        if (!cached.volRangeQueried && cached.profile.featureUnit != null
                && cached.profile.featureUnit.supportsVolume()) {
            queryFeatureUnitRange(openConnection, cached.profile.uacVersion, cached.profile.featureUnit, cached);
        }

        int ringFrames = Math.max(2048, (sampleRate * effectiveCfg.bufferDurationMs) / 1000);
        int fbBytes = alt.feedbackMaxPacketSize >= 4 ? 4 : 3;

        long handle = UsbNativeBridge.nativeOpen(
                fd,
                alt.outEndpointAddress,
                alt.feedbackEndpointAddress,
                fbBytes,
                alt.uacVersion,
                sampleRate,
                alt.channels,
                alt.subslotBytes,
                alt.bitResolution,
                alt.maxPacketSize,
                alt.bInterval,
                alt.syncType,
                ringFrames);
        if (handle == 0L) {
            releaseClaimedInterfacesLocked();
            closeConnectionLocked();
            return null;
        }

        acquireWakeLockLocked();
        int targetBits = alt.bitResolution > 0 ? alt.bitResolution : (alt.subslotBytes * 8);
        ActiveStream stream = new ActiveStream(
                dev.getDeviceId(),
                sampleRate,
                alt.channels,
                targetBits,
                sourceEncoding,
                alt.uacVersion,
                deviceDisplayName(dev),
                false,
                effectiveCfg.bufferDurationMs,
                handle,
                "");
        activeStream = stream;
        preferHardwareVolume = effectiveCfg.hardwareVolume;
        try {
            updateVolumeLocked(stream, cached);
        } catch (RuntimeException | LinkageError error) {
            closeActiveLocked();
            throw error;
        }
        notifyStateChanged();
        return stream;
    }

    // Serialize claims and teardown. The I/O thread must exit before its fd is released.
    private void closeActiveLocked() {
        ActiveStream old = activeStream;
        activeStream = null;
        if (old != null && old.released.compareAndSet(false, true)) {
            UsbNativeBridge.nativeClose(old.nativeHandle);
        }
        releaseClaimedInterfacesLocked();
        closeConnectionLocked();
        releaseWakeLockLocked();
    }

    void onStreamFailure(ActiveStream stream) {
        synchronized (stateLock) {
            if (stream != activeStream) return;
            lastOpenError = "USB 传输中断，请重新播放或检查 DAC 连接";
            closeActiveLocked();
        }
        notifyStateChanged();
    }

    void releaseStream(ActiveStream stream) {
        synchronized (stateLock) {
            if (stream == null || activeStream != stream) return;
            closeActiveLocked();
        }
        notifyStateChanged();
    }

    void resetAllStreams() {
        synchronized (stateLock) {
            closeActiveLocked();
            lastOpenError = null;
        }
        notifyStateChanged();
    }

    void syncLiveHardwareVolume(boolean preferHardware) {
        synchronized (stateLock) {
            preferHardwareVolume = preferHardware;
            syncLiveHardwareVolume();
        }
    }

    private void syncLiveHardwareVolume() {
        synchronized (stateLock) {
            if (activeStream == null || openConnection == null) return;
            CachedDevice cached = probedCache.get(activeStream.deviceId);
            if (cached != null) updateVolumeLocked(activeStream, cached);
        }
        notifyStateChanged();
    }

    static float softwareVolume(int current, int max) {
        if (current <= 0 || max <= 0) return 0f;
        float ratio = Math.min(1f, (float) current / max);
        return ratio * ratio;
    }

    private void updateVolumeLocked(ActiveStream stream, CachedDevice cached) {
        UsbAudioDescriptorParser.FeatureUnitInfo fu = cached.profile.featureUnit;
        String label = null;
        float gain = 0f;
        try {
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int cur = audioManager.isStreamMute(AudioManager.STREAM_MUSIC) ? 0
                    : audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            gain = softwareVolume(cur, max);
            if (gain == 0) UsbNativeBridge.nativeSetSystemGain(stream.nativeHandle, 0f);
            if (gain > 0 && preferHardwareVolume && fu != null && fu.supportsVolume()
                    && cached.volRangeQueried && cached.volMinRaw < cached.volMaxRaw
                    && cached.volMinRaw <= 0) {
                label = applySystemVolumeToFeatureUnit(openConnection, cached, fu, (float) cur / max);
                if (label != null && fu.hasMasterMute) {
                    setFeatureMute(openConnection, cached.profile.uacVersion, fu, false);
                }
            }
        } catch (RuntimeException error) {
            runtime.log("USB volume control unavailable", error);
            label = null;
        }
        stream.hardwareVolumeActive = label != null;
        stream.hardwareVolumeLabel = label == null ? "" : label;
        UsbNativeBridge.nativeSetSystemGain(stream.nativeHandle, label == null ? gain : 1f);
    }

    private void handleDetached(int deviceId) {
        synchronized (stateLock) {
            probedCache.remove(deviceId);
            permissionDeniedOrAsked.remove(deviceId);
            if (openDeviceId == deviceId) closeActiveLocked();
            lastOpenError = null;
        }
    }

    private static UsbInterface findAndroidInterface(UsbDevice device, int ifNum, int altSetting) {
        int count = device.getInterfaceCount();
        for (int i = 0; i < count; i++) {
            UsbInterface intf = device.getInterface(i);
            if (intf != null && intf.getId() == ifNum && intf.getAlternateSetting() == altSetting) {
                return intf;
            }
        }
        return null;
    }

    private void releaseClaimedInterfacesLocked() {
        if (openConnection != null) {
            for (UsbInterface intf : claimedInterfaces) {
                try {
                    openConnection.releaseInterface(intf);
                } catch (RuntimeException ignored) {}
            }
        }
        claimedInterfaces.clear();
    }

    private void closeConnectionLocked() {
        if (openConnection != null) {
            try {
                openConnection.close();
            } catch (RuntimeException ignored) {}
            openConnection = null;
        }
        openDeviceId = -1;
    }

    private void acquireWakeLockLocked() {
        if (wakeLock != null && !wakeLock.isHeld()) {
            try {
                wakeLock.acquire();
            } catch (RuntimeException error) {
                runtime.log("WakeLock acquire failed", error);
            }
        }
    }

    private void releaseWakeLockLocked() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (RuntimeException ignored) {}
        }
    }

    private static List<Integer> queryUac2ClockRates(UsbDeviceConnection conn, int acIf, int clockId) {
        byte[] buf = new byte[258];
        int n = conn.controlTransfer(
                REQ_GET_IF_IN, UAC2_RANGE, CS_SAM_FREQ_CONTROL << 8,
                ((clockId & 0xFF) << 8) | (acIf & 0xFF), buf, buf.length, 500);
        if (n < 14) return Collections.emptyList();
        byte[] trimmed = new byte[n];
        System.arraycopy(buf, 0, trimmed, 0, n);
        return UsbAudioDescriptorParser.parseUac2ClockRange(trimmed);
    }

    static boolean matchesRate(byte[] bytes, int count, int rate) {
        if (count != bytes.length || (count != 3 && count != 4)) return false;
        for (int i = 0; i < count; i++) {
            if (bytes[i] != (byte) (rate >>> (8 * i))) return false;
        }
        return true;
    }

    private boolean applySampleRate(UsbDeviceConnection conn, int acIf,
            UsbAudioDescriptorParser.StreamingAltSetting alt, int sampleRate) {
        boolean uac2 = alt.uacVersion == 2;
        int index;
        if (uac2) {
            if (alt.clock == null || alt.clock.clockId <= 0) return false;
            if (alt.clock.selectorId > 0 && alt.clock.selectorPin > 0) {
                int selector = (alt.clock.selectorId << 8) | acIf;
                byte[] pin = {(byte) alt.clock.selectorPin};
                conn.controlTransfer(REQ_SET_IF_OUT, UAC2_CUR, CX_CLOCK_SELECTOR_CONTROL << 8,
                        selector, pin, 1, 300);
                pin[0] = 0;
                if (conn.controlTransfer(REQ_GET_IF_IN, UAC2_CUR, CX_CLOCK_SELECTOR_CONTROL << 8,
                        selector, pin, 1, 300) != 1 || (pin[0] & 255) != alt.clock.selectorPin) return false;
            }
            index = (alt.clock.clockId << 8) | acIf;
        } else {
            if (!alt.uac1SamplingFreqControl) {
                return alt.discreteRates.size() == 1 && alt.discreteRates.get(0) == sampleRate;
            }
            index = alt.outEndpointAddress;
        }
        int width = uac2 ? 4 : 3;
        byte[] freq = new byte[width];
        for (int i = 0; i < width; i++) freq[i] = (byte) (sampleRate >>> (8 * i));
        int request = uac2 ? REQ_SET_IF_OUT : REQ_SET_EP_OUT;
        int control = CS_SAM_FREQ_CONTROL << 8;
        // Read-only clocks may reject SET_CUR when already at the requested rate.
        conn.controlTransfer(request, 1, control, index, freq, width, 400);
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) android.os.SystemClock.sleep(10);
            byte[] read = new byte[width];
            int received = conn.controlTransfer(request | USB_DIR_IN, uac2 ? UAC2_CUR : 0x81,
                    control, index, read, width, 300);
            if (matchesRate(read, received, sampleRate)) return true;
        }
        return false;
    }

    private static void queryFeatureUnitRange(
            UsbDeviceConnection conn, int uacVersion,
            UsbAudioDescriptorParser.FeatureUnitInfo fu, CachedDevice cached) {
        if (cached.volRangeQueried) return;
        int channel = fu.hasMasterVolume ? 0 : 1;
        int wValue = (FU_VOLUME_CONTROL << 8) | channel;
        int wIndex = ((fu.unitId & 0xFF) << 8) | (fu.controlInterface & 0xFF);
        if (uacVersion == 2) {
            byte[] buf = new byte[14];
            int n = conn.controlTransfer(REQ_GET_IF_IN, UAC2_RANGE, wValue, wIndex, buf, buf.length, 400);
            if (n >= 8) {
                cached.volMinRaw = (short) ((buf[2] & 0xFF) | ((buf[3] & 0xFF) << 8));
                cached.volMaxRaw = (short) ((buf[4] & 0xFF) | ((buf[5] & 0xFF) << 8));
                cached.volResRaw = (buf[6] & 0xFF) | ((buf[7] & 0xFF) << 8);
                cached.volRangeQueried = true;
            }
        } else {
            byte[] minB = new byte[2], maxB = new byte[2], resB = new byte[2];
            int n1 = conn.controlTransfer(REQ_GET_IF_IN, UAC1_GET_MIN, wValue, wIndex, minB, 2, 400);
            int n2 = conn.controlTransfer(REQ_GET_IF_IN, UAC1_GET_MAX, wValue, wIndex, maxB, 2, 400);
            int n3 = conn.controlTransfer(REQ_GET_IF_IN, UAC1_GET_RES, wValue, wIndex, resB, 2, 400);
            if (n1 == 2 && n2 == 2) {
                cached.volMinRaw = (short) ((minB[0] & 0xFF) | ((minB[1] & 0xFF) << 8));
                cached.volMaxRaw = (short) ((maxB[0] & 0xFF) | ((maxB[1] & 0xFF) << 8));
                cached.volResRaw = n3 == 2 ? ((resB[0] & 0xFF) | ((resB[1] & 0xFF) << 8)) : 256;
                cached.volRangeQueried = true;
            }
        }
    }

    private static void setFeatureMute(
            UsbDeviceConnection conn, int uacVersion,
            UsbAudioDescriptorParser.FeatureUnitInfo fu, boolean mute) {
        int req = uacVersion == 2 ? UAC2_CUR : UAC1_SET_CUR;
        byte[] val = new byte[]{(byte) (mute ? 1 : 0)};
        int wIndex = ((fu.unitId & 0xFF) << 8) | (fu.controlInterface & 0xFF);
        conn.controlTransfer(REQ_SET_IF_OUT, req, (FU_MUTE_CONTROL << 8), wIndex, val, 1, 300);
    }

    private String applySystemVolumeToFeatureUnit(UsbDeviceConnection conn, CachedDevice cached,
            UsbAudioDescriptorParser.FeatureUnitInfo fu, float ratio) {
        int raw = UsbAudioDescriptorParser.UsbVolumeMath.volumeRatioToUacRaw(
                ratio, cached.volMinRaw, Math.min(0, cached.volMaxRaw), cached.volResRaw);
        byte[] payload = new byte[]{(byte) (raw & 0xFF), (byte) ((raw >> 8) & 0xFF)};
        boolean uac2 = cached.profile.uacVersion == 2;
        int wIndex = ((fu.unitId & 0xFF) << 8) | (fu.controlInterface & 0xFF);

        boolean ok = fu.hasMasterVolume && writeVolume(conn, uac2, wIndex, 0, payload);
        if (!ok && fu.hasPerChannelVolume && fu.channels > 0) {
            ok = true;
            for (int ch = 1; ch <= fu.channels; ch++) {
                if (!writeVolume(conn, uac2, wIndex, ch, payload)) ok = false;
            }
        }
        return ok ? UsbAudioDescriptorParser.UsbVolumeMath.uacRawToDbString(raw) : null;
    }

    private static boolean writeVolume(UsbDeviceConnection conn, boolean uac2, int index,
                                       int channel, byte[] volume) {
        int value = (FU_VOLUME_CONTROL << 8) | channel;
        if (conn.controlTransfer(REQ_SET_IF_OUT, uac2 ? UAC2_CUR : UAC1_SET_CUR,
                value, index, volume, 2, 100) != 2) return false;
        byte[] actual = new byte[2];
        return conn.controlTransfer(REQ_GET_IF_IN, uac2 ? UAC2_CUR : 0x81,
                value, index, actual, 2, 100) == 2
                && actual[0] == volume[0] && actual[1] == volume[1];
    }

    private void notifyStateChanged() {
        if (onStateChanged != null && !closed) {
            main.post(onStateChanged);
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        stopListening();
        resetAllStreams();
        synchronized (stateLock) {
            probedCache.clear();
            permissionDeniedOrAsked.clear();
        }
        main.removeCallbacksAndMessages(null);
    }
}
