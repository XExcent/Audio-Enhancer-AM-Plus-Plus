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
        final boolean hardwareVolumeActive;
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
    private int activeIfNum = -1;
    private int activeAltSetting = -1;
    private int activeSampleRate = -1;
    private ActiveStream activeStream;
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

    ActiveStream openStream(int sampleRate, int channels, int sourceEncoding, UsbExclusiveConfig config) {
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
            if (activeStream != null) {
                try {
                    UsbNativeBridge.nativeClose(activeStream.nativeHandle);
                } catch (Throwable ignored) {}
                activeStream.released.set(true);
                activeStream = null;
            }

            if (openConnection != null && openDeviceId != dev.getDeviceId()) {
                closeConnectionLocked();
            }
            if (openConnection == null) {
                openConnection = usbManager.openDevice(dev);
                if (openConnection == null) return null;
                openDeviceId = dev.getDeviceId();
                activeIfNum = -1;
                activeAltSetting = -1;
                activeSampleRate = -1;
            }

            int fd = openConnection.getFileDescriptor();
            if (fd < 0) {
                closeConnectionLocked();
                return null;
            }

            boolean needReclaim = (activeIfNum != alt.interfaceNumber || activeAltSetting != alt.alternateSetting);
            if (needReclaim) {
                releaseClaimedInterfacesLocked();
                UsbInterface acIntf = findAndroidInterface(dev, cached.profile.controlInterface, 0);
                UsbInterface asZero = findAndroidInterface(dev, alt.interfaceNumber, 0);
                UsbInterface asTarget = findAndroidInterface(dev, alt.interfaceNumber, alt.alternateSetting);
                if (asTarget == null) {
                    closeConnectionLocked();
                    return null;
                }
                if (acIntf != null) {
                    if (openConnection.claimInterface(acIntf, true)) {
                        claimedInterfaces.add(acIntf);
                    }
                    if (cached.profile.uacVersion == 2 && cached.clockRates.isEmpty()
                            && alt.clock != null && alt.clock.clockId > 0) {
                        List<Integer> freshRates = queryUac2ClockRates(
                                openConnection, cached.profile.controlInterface, alt.clock.clockId);
                        if (!freshRates.isEmpty()) {
                            cached.clockRates = freshRates;
                        }
                    }
                    if (cached.profile.featureUnit != null
                            && cached.profile.featureUnit.supportsVolume()
                            && !cached.volRangeQueried) {
                        queryFeatureUnitRange(
                                openConnection, cached.profile.uacVersion, cached.profile.featureUnit, cached);
                    }
                }
                if (alt.interfaceNumber != cached.profile.controlInterface) {
                    if (!openConnection.claimInterface(asTarget, true)) {
                        releaseClaimedInterfacesLocked();
                        closeConnectionLocked();
                        return null;
                    }
                    claimedInterfaces.add(asTarget);
                }
                if (asZero != null && alt.alternateSetting != 0) {
                    openConnection.setInterface(asZero);
                }
                if (alt.uacVersion == 2) {
                    applySampleRate(openConnection, cached.profile.controlInterface, alt, sampleRate);
                }
                if (!openConnection.setInterface(asTarget)) {
                    releaseClaimedInterfacesLocked();
                    closeConnectionLocked();
                    return null;
                }
                if (alt.uacVersion == 1) {
                    applySampleRate(openConnection, cached.profile.controlInterface, alt, sampleRate);
                }
                activeIfNum = alt.interfaceNumber;
                activeAltSetting = alt.alternateSetting;
                activeSampleRate = sampleRate;
            } else if (activeSampleRate != sampleRate) {
                UsbInterface asZero = findAndroidInterface(dev, alt.interfaceNumber, 0);
                UsbInterface asTarget = findAndroidInterface(dev, alt.interfaceNumber, alt.alternateSetting);
                if (asZero != null && alt.alternateSetting != 0) {
                    openConnection.setInterface(asZero);
                }
                if (alt.uacVersion == 2) {
                    applySampleRate(openConnection, cached.profile.controlInterface, alt, sampleRate);
                }
                if (asTarget != null) {
                    openConnection.setInterface(asTarget);
                }
                if (alt.uacVersion == 1) {
                    applySampleRate(openConnection, cached.profile.controlInterface, alt, sampleRate);
                }
                activeSampleRate = sampleRate;
            }

            String volLabel = "数字直出";
            boolean hwVolActive = false;
            if (cached.profile.featureUnit != null) {
                UsbAudioDescriptorParser.FeatureUnitInfo fu = cached.profile.featureUnit;
                if (fu.hasMasterMute) {
                    setFeatureMute(openConnection, cached.profile.uacVersion, fu, false);
                }
                if (effectiveCfg.hardwareVolume && fu.supportsVolume()) {
                    String applied = applySystemVolumeToFeatureUnit(openConnection, cached, fu);
                    if (applied != null) {
                        hwVolActive = true;
                        volLabel = applied;
                    }
                }
            }

            boolean isHs = alt.uacVersion == 2 || alt.maxPacketSize > 1023 || alt.bInterval > 1;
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
                    alt.maxPacketSize,
                    alt.bInterval,
                    alt.syncType,
                    isHs,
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
                    hwVolActive,
                    effectiveCfg.bufferDurationMs,
                    handle,
                    volLabel);
            activeStream = stream;
            notifyStateChanged();
            return stream;
        }
    }

    void releaseStream(ActiveStream stream) {
        if (stream == null || !stream.released.compareAndSet(false, true)) return;
        try {
            UsbNativeBridge.nativeClose(stream.nativeHandle);
        } catch (Throwable ignored) {}

        synchronized (stateLock) {
            if (activeStream == stream) {
                activeStream = null;
                releaseClaimedInterfacesLocked();
                closeConnectionLocked();
                releaseWakeLockLocked();
                notifyStateChanged();
            }
        }
    }

    void resetAllStreams() {
        ActiveStream current;
        synchronized (stateLock) {
            current = activeStream;
            activeStream = null;
            releaseClaimedInterfacesLocked();
            closeConnectionLocked();
            releaseWakeLockLocked();
        }
        if (current != null && current.released.compareAndSet(false, true)) {
            try {
                UsbNativeBridge.nativeClose(current.nativeHandle);
            } catch (Throwable ignored) {}
        }
        notifyStateChanged();
    }

    void syncLiveHardwareVolume() {
        synchronized (stateLock) {
            ActiveStream stream = activeStream;
            if (stream == null || openConnection == null || !stream.hardwareVolumeActive) return;
            CachedDevice cached = probedCache.get(stream.deviceId);
            if (cached == null || cached.profile.featureUnit == null) return;
            String label = applySystemVolumeToFeatureUnit(openConnection, cached, cached.profile.featureUnit);
            if (label != null) {
                stream.hardwareVolumeLabel = label;
                notifyStateChanged();
            }
        }
    }

    private void handleDetached(int deviceId) {
        ActiveStream detachedStream = null;
        synchronized (stateLock) {
            probedCache.remove(deviceId);
            permissionDeniedOrAsked.remove(deviceId);
            if (openDeviceId == deviceId) {
                detachedStream = activeStream;
                activeStream = null;
                claimedInterfaces.clear();
                if (openConnection != null) {
                    try {
                        openConnection.close();
                    } catch (RuntimeException ignored) {}
                    openConnection = null;
                }
                openDeviceId = -1;
                activeIfNum = -1;
                activeAltSetting = -1;
                activeSampleRate = -1;
                releaseWakeLockLocked();
            }
        }
        if (detachedStream != null && detachedStream.released.compareAndSet(false, true)) {
            try {
                UsbNativeBridge.nativeClose(detachedStream.nativeHandle);
            } catch (Throwable ignored) {}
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
        activeIfNum = -1;
        activeAltSetting = -1;
        activeSampleRate = -1;
    }

    private void closeConnectionLocked() {
        if (openConnection != null) {
            try {
                openConnection.close();
            } catch (RuntimeException ignored) {}
            openConnection = null;
        }
        openDeviceId = -1;
        activeIfNum = -1;
        activeAltSetting = -1;
        activeSampleRate = -1;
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

    private void applySampleRate(
            UsbDeviceConnection conn, int acIf,
            UsbAudioDescriptorParser.StreamingAltSetting alt, int sampleRate) {
        if (alt.uacVersion == 2 && alt.clock != null && alt.clock.clockId > 0) {
            if (alt.clock.selectorId > 0 && alt.clock.selectorPin > 0) {
                byte[] pinBuf = new byte[]{(byte) alt.clock.selectorPin};
                conn.controlTransfer(
                        REQ_SET_IF_OUT, UAC2_CUR, CX_CLOCK_SELECTOR_CONTROL << 8,
                        ((alt.clock.selectorId & 0xFF) << 8) | (acIf & 0xFF), pinBuf, 1, 500);
            }
            byte[] freq = new byte[]{
                    (byte) (sampleRate & 0xFF),
                    (byte) ((sampleRate >> 8) & 0xFF),
                    (byte) ((sampleRate >> 16) & 0xFF),
                    (byte) ((sampleRate >> 24) & 0xFF)
            };
            int res = conn.controlTransfer(
                    REQ_SET_IF_OUT, UAC2_CUR, CS_SAM_FREQ_CONTROL << 8,
                    ((alt.clock.clockId & 0xFF) << 8) | (acIf & 0xFF), freq, 4, 500);
            if (res < 0) {
                runtime.log("UAC2 sample rate SET_CUR failed for " + sampleRate + " Hz", null);
            }
        } else if (alt.uacVersion == 1 && alt.uac1SamplingFreqControl) {
            byte[] freq = new byte[]{
                    (byte) (sampleRate & 0xFF),
                    (byte) ((sampleRate >> 8) & 0xFF),
                    (byte) ((sampleRate >> 16) & 0xFF)
            };
            int res = conn.controlTransfer(
                    REQ_SET_EP_OUT, UAC1_SET_CUR, CS_SAM_FREQ_CONTROL << 8,
                    alt.outEndpointAddress & 0xFF, freq, 3, 500);
            if (res < 0) {
                runtime.log("UAC1 sample rate SET_CUR failed for " + sampleRate + " Hz", null);
            }
        }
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

    private String applySystemVolumeToFeatureUnit(
            UsbDeviceConnection conn, CachedDevice cached, UsbAudioDescriptorParser.FeatureUnitInfo fu) {
        if (!fu.supportsVolume() || audioManager == null) return null;
        int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        float ratio = max > 0 ? (float) cur / (float) max : 1.0f;
        int raw = UsbAudioDescriptorParser.UsbVolumeMath.volumeRatioToUacRaw(
                ratio, cached.volMinRaw, cached.volMaxRaw, cached.volResRaw);
        byte[] payload = new byte[]{(byte) (raw & 0xFF), (byte) ((raw >> 8) & 0xFF)};
        int req = cached.profile.uacVersion == 2 ? UAC2_CUR : UAC1_SET_CUR;
        int wIndex = ((fu.unitId & 0xFF) << 8) | (fu.controlInterface & 0xFF);

        boolean ok = false;
        if (fu.hasMasterVolume) {
            ok = conn.controlTransfer(REQ_SET_IF_OUT, req, (FU_VOLUME_CONTROL << 8), wIndex, payload, 2, 300) >= 0;
        }
        if (!ok && fu.hasPerChannelVolume) {
            boolean any = true;
            for (int ch = 1; ch <= fu.channels; ch++) {
                int r = conn.controlTransfer(
                        REQ_SET_IF_OUT, req, (FU_VOLUME_CONTROL << 8) | ch, wIndex, payload, 2, 300);
                if (r < 0) any = false;
            }
            ok = any;
        }
        return ok ? UsbAudioDescriptorParser.UsbVolumeMath.uacRawToDbString(raw) : null;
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
