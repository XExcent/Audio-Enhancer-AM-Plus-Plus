package com.excent.audioenhancer;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.os.Bundle;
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
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import dev.amenhancer.plugin.api.PluginContext;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import java.nio.ByteBuffer;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import static com.excent.audioenhancer.NeriSession.USB;

/** The application owns UsbDeviceConnection. Only NeriPlayer claims USB and owns its duplicated fd. */
final class UsbAudioDeviceController implements AutoCloseable {
    static final String ACTION_USB_PERMISSION = "com.excent.audioenhancer.USB_PERMISSION";
    private static final String ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";

    // Both broadcasts are optional hints. Public AudioManager state remains authoritative.
    private static final String ACTION_MUTE_CHANGED = "android.media.STREAM_MUTE_CHANGED_ACTION";
    private static final String ACTION_ROUTE_CHANGED = "android.media.STREAM_DEVICES_CHANGED_ACTION";


    static final class DeviceSnapshot {
        final boolean hasDevice, authorized;
        final int deviceId;
        final String productName;
        final ActiveStream stream;
        final boolean tail;
        DeviceSnapshot(UsbDevice device, boolean authorized, ActiveStream stream, boolean tail) {
            this.stream = stream;
            this.tail = tail;
            this.hasDevice = device != null;
            this.authorized = authorized;
            this.deviceId = device == null ? -1 : device.getDeviceId();
            this.productName = deviceDisplayName(device);
        }
    }

    static final class ActiveStream extends NeriSession {
        final UsbDevice device;
        final int deviceId, durationMs;
        final String deviceName;
        final UsbVolume volumeState;
        final NeriPolicy.Recovery recovery = new NeriPolicy.Recovery();
        volatile UsbVolume.View volume;
        volatile int targetBits, uacVersion;
        volatile boolean detached, fallback;
        // stateLock: a fresh reservation is not paused, even before its first play().
        volatile boolean paused;
        boolean handoff; // Finalized by the reserving session before play().
        ScheduledFuture<?> prefillRetry;
        long prefillProgressNs;
        volatile ByteBuffer prefill;
        UsbDeviceConnection connection;
        String nativeOpenStatus; // Serial USB lane only; refers to this AudioTrack epoch.
        ScheduledFuture<?> monitor, startTimeout;
        boolean hardwareAvailable, hardwareDirty, softwareOnly;
        int freshOpens;
        volatile boolean waitingForInput;
        long emptySinceNs, lastRecoveryNs, lastDryPauseNs;
        int stallRetries;
        boolean extendedBuffer;
        long lastUnderrun;
        long lastProgressNs;
        long lastHead, lastBase, recoveryHead;
        volatile boolean tailMuteRequested, checkTailVolume, cancelDrain;
        private final java.util.concurrent.atomic.AtomicInteger tailLimit =
                new java.util.concurrent.atomic.AtomicInteger(Integer.MAX_VALUE);
        boolean transferAnnounced;
        float hardwareFloor;
        long lastVerifiedNs;
        UsbVolumeUpdates updates;

        ActiveStream(UsbDevice device, int rate, int ch, int encoding, UsbVolume volumeState, int duration) {
            super(rate, ch, encoding);
            this.device = device;
            this.deviceId = device.getDeviceId();
            this.deviceName = deviceDisplayName(device);
            this.volumeState = volumeState;
            this.durationMs = duration;
            this.queueTargetMs = duration;
        }
    }

    private final ScheduledThreadPoolExecutor lane = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "AM++ USB session");
        t.setDaemon(true);
        return t;
    });
    private final UsbVolume.SystemVolume system;
    private final Map<Integer, UsbVolume> levels = new HashMap<>();
    private volatile boolean hardware;
    // UsbManager enumeration may lag a driver rebind. Only retain the device
    // for the lifetime of an actual connection, including a parked interface.
    private volatile UsbDevice connectedDevice;
    private volatile boolean acceptingStreams = true;
    private volatile boolean nativeDolby;
    private volatile UsbDevice handbackTarget;
    private volatile long routeGeneration;
    // Physical ownership outlives policy toggles. A detached port stays quarantined
    // until AudioManager actually drops it, even across multiple DAC replacements.
    private final Map<Integer, Integer> portOwners = new HashMap<>();
    private static final int RETIRED_PORT = -1, EXACT_NAME_ONLY = -2;
    private final Set<UsbDevice> pendingPortChecks = new HashSet<>();
    // Includes ordinary format fallback, which has no Dolby handbackTarget.
    private final Set<Integer> authorizedBindings = new HashSet<>();
    private boolean unknownDetachedPorts;
    private volatile java.util.concurrent.Future<?> handback;
    private volatile ActiveStream activeStream;
    private volatile ActiveStream drainingStream;
    // Accessed only on the USB lane. Keep a muted, empty interface briefly
    // across AudioTrack recreation, never the previous track's Java clock.
    private ActiveStream parked;
    private ScheduledFuture<?> parkTimeout;
    private final AtomicBoolean refreshPosted = new AtomicBoolean();
    private final AtomicBoolean disabled = new AtomicBoolean(true);

    private final PluginContext runtime;
    private final Application app;
    private final UsbManager usbManager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PowerManager.WakeLock wakeLock;
    private final Object stateLock = new Object();
    private final Set<Integer> detachedIds = new HashSet<>();
    private final Set<Integer> permissionDeniedOrAsked = new HashSet<>();
    private final Runnable onStateChanged;

    private static final class OpenError {
        final int deviceId;
        final String message;
        OpenError(int deviceId, String message) {
            this.deviceId = deviceId;
            this.message = message;
        }
    }

    private volatile OpenError lastOpenError;

    String lastOpenError(DeviceSnapshot device) {
        OpenError error = lastOpenError;
        return error != null && error.deviceId == device.deviceId ? error.message : null;
    }
    static final class Busy extends Exception {}
    private boolean registered;
    private volatile boolean closed;

    private boolean trackingVisibility, visible, screenOff;
    private final Set<Activity> startedActivities =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    // Activity lifecycle, not process importance during playback: a media
    // foreground service can remain important with the entire UI hidden.
    private final Application.ActivityLifecycleCallbacks lifecycle = new Application.ActivityLifecycleCallbacks() {
        @Override public void onActivityStarted(Activity a) { activityChanged(a, true); }
        @Override public void onActivityResumed(Activity a) { activityChanged(a, true); }
        @Override public void onActivityStopped(Activity a) { activityChanged(a, false); }
        @Override public void onActivityDestroyed(Activity a) { activityChanged(a, false); }
        @Override public void onActivityPaused(Activity a) {}
        @Override public void onActivityCreated(Activity a, Bundle b) {}
        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
    };

    private void activityChanged(Activity a, boolean started) {
        synchronized (stateLock) {
            if (!trackingVisibility || closed || disabled.get()) return;
            if (started) startedActivities.add(a);
            else startedActivities.remove(a);
            visible = !startedActivities.isEmpty();
            updateQueueTarget();
        }
    }

    // stateLock. A smaller target simply defers new writes until the excess
    // has played. Never resize, flush or restart on a visibility transition.
    private void updateQueueTarget() {
        ActiveStream s = activeStream;
        if (s == null) return;
        int target = visible && !screenOff ? s.durationMs
                : s.extendedBuffer ? NeriPolicy.BACKGROUND_MS : NeriPolicy.backgroundQueueMs();
        if (s.queueTargetMs == target) return;
        s.queueTargetMs = target;
        if (!s.ready) return;
        execute(s, () -> {
            if (s.queueTargetMs == target) {
                runtime.log("USB PCM target=" + target + " ms", null);
                notifyStateChanged();
            }
        });
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (closed || intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action) || Intent.ACTION_SCREEN_ON.equals(action)) {
                synchronized (stateLock) {
                    screenOff = Intent.ACTION_SCREEN_OFF.equals(action);
                    updateQueueTarget();
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (dev != null) {
                    synchronized (stateLock) {
                        detachedIds.remove(dev.getDeviceId());
                        if (isUsbAudioDevice(dev)) routeGeneration++;
                        permissionDeniedOrAsked.remove(dev.getDeviceId());
                        levels.remove(dev.getDeviceId());
                        clearOpenError(dev.getDeviceId());
                    }
                }
                notifyStateChanged();
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (isUsbAudioDevice(dev)) handleDetached(dev.getDeviceId(), dev);
                notifyStateChanged();
            } else if (ACTION_USB_PERMISSION.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (dev != null) {
                    synchronized (stateLock) {
                        routeGeneration++;
                        if (granted) {
                            permissionDeniedOrAsked.remove(dev.getDeviceId());
                            levels.remove(dev.getDeviceId());
                        } else {
                            permissionDeniedOrAsked.add(dev.getDeviceId());
                        }
                    }
                    if (!granted && !permitted(dev)) revokeOutput(dev.getDeviceId());
                }
                notifyStateChanged();
            } else if (ACTION_VOLUME_CHANGED.equals(action) || ACTION_MUTE_CHANGED.equals(action)
                    || ACTION_ROUTE_CHANGED.equals(action)) {
                volumeHint();
            }
        }
    };

    UsbAudioDeviceController(PluginContext runtime, Runnable onStateChanged) {
        this.runtime = runtime;
        this.app = runtime.getApplication();
        this.usbManager = (UsbManager) app.getSystemService(Context.USB_SERVICE);

        this.system = new UsbMediaVolume((AudioManager) app.getSystemService(Context.AUDIO_SERVICE));
        lane.setRemoveOnCancelPolicy(true);
        lane.setKeepAliveTime(1L, TimeUnit.SECONDS);
        lane.allowCoreThreadTimeOut(true);
        lane.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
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
        disabled.set(false);
        synchronized (stateLock) {
            if (closed || registered) return;
            detachedIds.clear();
            if (!trackingVisibility) {
                try {
                    // Covers enabling the plugin from an already visible Activity.
                    ActivityManager.RunningAppProcessInfo info = new ActivityManager.RunningAppProcessInfo();
                    ActivityManager.getMyMemoryState(info);
                    visible = info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
                    PowerManager power = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
                    screenOff = power != null && !power.isInteractive();
                } catch (RuntimeException ignored) { visible = false; }
                try {
                    app.registerActivityLifecycleCallbacks(lifecycle);
                    trackingVisibility = true;
                } catch (RuntimeException error) {
                    visible = false;
                    runtime.log("USB activity visibility unavailable", error);
                }
            }
            IntentFilter filter = new IntentFilter();
            filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
            filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
            filter.addAction(ACTION_USB_PERMISSION);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(ACTION_VOLUME_CHANGED);
            filter.addAction(ACTION_MUTE_CHANGED);
            filter.addAction(ACTION_ROUTE_CHANGED);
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
        disabled.set(true);
        synchronized (stateLock) {
            if (trackingVisibility) {
                trackingVisibility = false;
                startedActivities.clear();
                try { app.unregisterActivityLifecycleCallbacks(lifecycle); }
                catch (RuntimeException ignored) {}
            }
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
                for (int j = 0; j < intf.getEndpointCount(); j++) {
                    android.hardware.usb.UsbEndpoint endpoint = intf.getEndpoint(j);
                    if (endpoint != null && endpoint.getDirection() == UsbConstants.USB_DIR_OUT
                            && endpoint.getType() == UsbConstants.USB_ENDPOINT_XFER_ISOC) return true;
                }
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
        if (map == null || map.isEmpty()) {
            ActiveStream owner = activeStream;
            UsbDevice held = owner != null && !owner.detached ? owner.device : connectedDevice;
            if (!permitted(held)) return null;
            synchronized (stateLock) {
                return detachedIds.contains(held.getDeviceId()) ? null : held;
            }
        }
        UsbDevice firstAuthorized = null;
        UsbDevice firstCandidate = null;
        for (UsbDevice dev : map.values()) {
            if (!isUsbAudioDevice(dev)) continue;
            synchronized (stateLock) {
                if (detachedIds.contains(dev.getDeviceId())) continue;
            }
            if (firstCandidate == null) firstCandidate = dev;
            if (permitted(dev)) {
                firstAuthorized = dev;
                break;
            }
        }
        return firstAuthorized != null ? firstAuthorized : firstCandidate;
    }


    DeviceSnapshot snapshot() {
        ActiveStream output;
        boolean tail;
        synchronized (stateLock) {
            // The next reservation cannot prepare until the serial drain finishes.
            tail = drainingStream != null;
            output = tail ? drainingStream : activeStream;
        }
        // Check permission for the actual output, even if another DAC is
        // enumerated while the previous one is confirming its final frames.
        UsbDevice dev = output != null && !output.detached ? output.device : findPrimaryUsbAudioDevice();
        boolean authorized = permitted(dev);
        if (dev != null && !authorized) revokeOutput(dev.getDeviceId());
        return new DeviceSnapshot(dev, authorized, output, tail);
    }

    private void revokeOutput(int id) {
        synchronized (stateLock) {
            if (authorizedBindings.remove(id)) routeGeneration++;
            if (handbackTarget != null && handbackTarget.getDeviceId() == id) handbackTarget = null;
            if (drainingStream != null && drainingStream.deviceId == id) {
                drainingStream.cancelDrain = true;
                drainingStream.tailMuteRequested = true;
            }
            ActiveStream owner = activeStream;
            if (owner != null && owner.deviceId == id) {
                owner.failed = true;
                owner.gate.close();
                releaseStream(owner, false);
            }
        }
    }

    private boolean authorized(ActiveStream s) {
        if (permitted(s.device)) return true;
        revokeOutput(s.deviceId);
        return false;
    }

    private boolean permitted(UsbDevice dev) {
        if (dev == null || usbManager == null) return false;
        // A failed Binder query isn't a denial. Recheck once at the existing
        // control point, never cache a grant or retry an explicit denial.
        try { return usbManager.hasPermission(dev); }
        catch (RuntimeException transientFailure) {
            try { return usbManager.hasPermission(dev); }
            catch (RuntimeException unavailable) { return false; }
        }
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
        return !NeriPolicy.candidates(sampleRate, channels, encoding, 0).isEmpty()
                && permitted(findPrimaryUsbAudioDevice());
    }

    // Serialize admission with the final ownership check, including paused handoffs.
    void acceptStreams(boolean value) {
        synchronized (stateLock) { acceptingStreams = value; }
    }

    // The USB lane owns every handle, including a parked interface. Never
    // close it from a selection callback or steal a playing deck's queue.
    void setNativeDolby(boolean bypass) {
        synchronized (stateLock) {
            if (closed || nativeDolby == bypass) return;
            nativeDolby = bypass;
            // Keep the actual DAC identity after dispose() clears connectedDevice.
            handbackTarget = !bypass ? null : activeStream != null ? activeStream.device : connectedDevice;
            if (handbackTarget != null && detachedIds.contains(handbackTarget.getDeviceId())) handbackTarget = null;
            routeGeneration++;
            if (!bypass || lane.isShutdown()) return;
            ActiveStream owner = activeStream;
            if (owner != null && owner.paused) releaseStream(owner, false);
            handback = lane.submit(this::discardParked);
        }
    }

    long routeGeneration() { return routeGeneration; }

    static boolean matchesPort(UsbDevice device, AudioDeviceInfo port) {
        String label = String.valueOf(port.getProductName()).trim();
        String product = deviceDisplayName(device);
        String maker = device.getManufacturerName();
        return product.equalsIgnoreCase(label) || maker != null
                && (maker.trim() + " " + product).equalsIgnoreCase(label);
    }

    // AudioManager may publish the next DAC before the old detach broadcast,
    // or retain a new port ID for the old DAC. Never infer ownership by count.
    private void checkDetachedPorts(AudioDeviceInfo[] outputs) {
        for (AudioDeviceInfo port : outputs) {
            if (!UsbExclusiveOutput.SystemTrack.usb(port)) continue;
            int id = port.getId();
            Integer owner = portOwners.get(id);
            if (owner != null && owner != EXACT_NAME_ONLY) continue;
            int restriction = EXACT_NAME_ONLY;
            for (UsbDevice old : pendingPortChecks) {
                if (matchesPort(old, port)) {
                    restriction = RETIRED_PORT;
                    break;
                }
            }
            portOwners.put(id, restriction);
        }
    }

    boolean reconcilePorts(long generation, AudioDeviceInfo[] outputs) {
        synchronized (stateLock) {
            if (generation != routeGeneration || outputs == null) return false;
            if (unknownDetachedPorts) {
                checkDetachedPorts(outputs);
                pendingPortChecks.clear();
                unknownDetachedPorts = false;
            }
            portOwners.keySet().removeIf(port -> {
                for (AudioDeviceInfo output : outputs) {
                    if (output != null && output.getId() == port) return false;
                }
                return true;
            });
            return true;
        }
    }

    boolean stalePort(int port, int deviceId, boolean alias) {
        synchronized (stateLock) {
            Integer owner = portOwners.get(port);
            return owner != null && (owner == EXACT_NAME_ONLY ? alias : owner != deviceId);
        }
    }

    boolean bindPort(long generation, int port, int deviceId, boolean formatFallback, boolean alias) {
        synchronized (stateLock) {
            if (generation != routeGeneration || stalePort(port, deviceId, alias)
                    || detachedIds.contains(deviceId)) return false;
            if (formatFallback) {
                if (!formatRouteReady(deviceId)) return false;
            } else if (!nativeDolby || handbackTarget == null || handbackTarget.getDeviceId() != deviceId) {
                return false;
            }
            portOwners.put(port, deviceId);
            authorizedBindings.add(deviceId);
            return true;
        }
    }

    // Empty enumeration alone is not evidence of unplugging (e.g. kernel rebind).
    boolean confirmedUnplug(int deviceId) {
        synchronized (stateLock) {
            if (!detachedIds.contains(deviceId)) return false;
        }
        Map<String, UsbDevice> listed = usbManager.getDeviceList();
        if (listed == null) return false;
        for (UsbDevice device : listed.values()) {
            if (!isUsbAudioDevice(device)) continue;
            synchronized (stateLock) {
                if (!detachedIds.contains(device.getDeviceId())) return false;
            }
        }
        synchronized (stateLock) {
            return detachedIds.contains(deviceId) && handbackTarget == null;
        }
    }

    UsbDevice systemTarget() {
        UsbDevice target = handbackTarget;
        if (target == null) target = findPrimaryUsbAudioDevice();
        if (!permitted(target)) return null;
        synchronized (stateLock) {
            if (!nativeDolby || detachedIds.contains(target.getDeviceId())) return null;
            if (handbackTarget == null) handbackTarget = target;
            return handbackTarget;
        }
    }

    // A card label alone cannot distinguish two physically identical DACs.
    // Allow different named DACs only when the selected port identifies one.
    boolean validSystemDevice(UsbDevice target, boolean alias) {
        if (!permitted(target)) return false;
        boolean found = false;
        String name = deviceDisplayName(target);
        for (UsbDevice device : usbManager.getDeviceList().values()) {
            if (!isUsbAudioDevice(device)) continue;
            if (device.getDeviceId() == target.getDeviceId()) {
                if (!name.equalsIgnoreCase(deviceDisplayName(device))) return false;
                found = true;
            } else if (alias || name.equalsIgnoreCase(deviceDisplayName(device))) {
                return false;
            }
        }
        return found;
    }

    boolean formatRouteReady(int deviceId) {
        synchronized (stateLock) {
            return !closed && !disabled.get() && !detachedIds.contains(deviceId)
                    && activeStream == null && drainingStream == null && connectedDevice == null;
        }
    }

    // A marker queued before a late pause cannot certify the subsequent close.
    // Recheck the current marker and both owners after waiting outside stateLock.
    boolean beforeSystemTrack() {
        java.util.concurrent.Future<?> pending = handback;
        if (!nativeDolby || pending == null || activeStream != null) return false;
        try {
            pending.get(120, TimeUnit.MILLISECONDS);
            return systemTrackReady();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException
                | java.util.concurrent.CancellationException e) {
            runtime.log("USB interface handback pending or interrupted", e);
        }
        return false;
    }

    boolean systemTrackReady() {
        synchronized (stateLock) {
            if (!nativeDolby || closed || disabled.get() || activeStream != null
                    || handbackTarget != null && detachedIds.contains(handbackTarget.getDeviceId())
                    || drainingStream != null || handback == null || !handback.isDone()) return false;
            try {
                handback.get(); // Already completed. Also reject failed and cancelled closes.
                return parked == null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException e) {
                return false;
            }
        }
    }

    ActiveStream owner() { return activeStream; }

    boolean outputPending() {
        synchronized (stateLock) { return activeStream != null || drainingStream != null; }
    }

    boolean busy() {
        synchronized (stateLock) {
            return activeStream != null && (activeStream.playing || !activeStream.paused);
        }
    }

    // Reserve at play(), never at AudioTrack construction or preload. One serial lane
    // orders opens after previous native close, including fast release/recreate.
    ActiveStream openStream(int rate, int channels, int encoding, UsbExclusiveConfig config) throws Busy {
        if (closed || disabled.get() || !USB.ensureLoaded()) return null;
        if (busy()) throw new Busy();
        UsbDevice device = findPrimaryUsbAudioDevice();
        if (!permitted(device)) return null;
        synchronized (stateLock) {
            if (!acceptingStreams || nativeDolby || closed || disabled.get() || detachedIds.contains(device.getDeviceId())) return null;
            boolean handoff = activeStream != null;
            if (handoff) {
                if (activeStream.playing || !activeStream.paused) throw new Busy();
                // Queue retirement before the new owner can post prepare() on the same lane.
                releaseStream(activeStream, false);
            }
            UsbVolume volume = levels.computeIfAbsent(device.getDeviceId(), ignored -> new UsbVolume());
            int duration = config.bufferDurationMs == UsbExclusiveConfig.DEFAULT_BUFFER_MS
                    ? NeriPolicy.FOREGROUND_MS : Math.max(100, config.bufferDurationMs);
            ActiveStream stream = new ActiveStream(device, rate, channels, encoding, volume, duration);
            stream.handoff = handoff;
            stream.updates = new UsbVolumeUpdates(lane, (origin, index) -> updateLevel(stream, origin, index));
            stream.startRequest = () -> execute(stream, () -> startWhenReady(stream, false));
            hardware = config.hardwareVolume;
            lastOpenError = null;
            activeStream = stream;
            routeGeneration++;
            updateQueueTarget();
            return stream;
        }
    }

    private boolean owns(ActiveStream s) {
        return activeStream == s && !s.retiring && !s.detached && !closed && !disabled.get()
                && !s.released.get();
    }

    private void execute(ActiveStream s, Runnable command) {
        if (closed || lane.isShutdown()) return;
        try {
            lane.execute(() -> {
                if (!owns(s)) return;
                try { command.run(); }
                catch (RuntimeException | LinkageError error) {
                    runtime.log("NeriPlayer USB session", error);
                    fail(s, "USB 会话异常，请重新播放");
                }
            });
        } catch (RejectedExecutionException ignored) { /* concurrent shutdown */ }
    }

    boolean mayFallback(ActiveStream s) {
        // No speakers, unverified routes or consumed bytes on an unsupported format.
        if (s.handoff || !s.fallback || s.acceptedFrames != 0 || s.prefill != null
                || activeStream != null || s.detached || !permitted(s.device)) return false;
        try {
            UsbVolume.Reading route = system.read();
            return route != null && route.usable() && "USB".equals(route.target);
        } catch (RuntimeException ignored) { return false; }
    }

    static boolean verifiedRate(int uac, String status) {
        if (uac == 2) return "active_alt_get_cur_verified".equals(status);
        return uac == 1 && ("set_cur_verified".equals(status)
                || "set_cur_verified_after_settle".equals(status)
                || "fixed_descriptor_no_control".equals(status)
                || status != null && status.startsWith("fixed_descriptor_set_cur_unsupported:"));
    }

    private boolean verified(ActiveStream s, NeriPolicy.Report report, NeriPolicy.Candidate c) {
        return report.getValid() && !report.getTransportFailed()
                && report.getSampleRate() == s.sampleRate && report.getNegotiatedRate() == s.sampleRate
                && report.getChannelCount() == s.channels && report.getBitDepth() == c.getBitDepth()
                && report.getSubslotBytes() == c.getSubslotBytes()
                && verifiedRate(report.getUacVersion(), report.getRateControl());
    }

    private void discardParked() {
        ActiveStream old = parked;
        parked = null;
        if (parkTimeout != null) parkTimeout.cancel(false);
        parkTimeout = null;
        if (old != null) dispose(old);
    }

    private boolean park(ActiveStream s) {
        if (!acceptingStreams || nativeDolby || closed || disabled.get() || s.failed || s.detached || s.cancelDrain || !s.ready
                || s.handle == 0 || s.fallback || parked != null || s.softwareOnly) return false;
        long h = s.handle;
        if (!USB.setPlayerFocusMuted(h, true) || !USB.flushPlayerPcm(h)
                || USB.completedAudioFrames(h) != 0 || USB.queuedPlayerFrames(h) != 0) return false;
        s.ready = s.started = s.playing = false;
        s.startRequest = null;
        s.volume = null;
        releaseWakeLockLocked();
        synchronized (stateLock) {
            if (nativeDolby || closed || disabled.get() || s.detached || lane.isShutdown()) return false;
            parkTimeout = lane.schedule(this::discardParked, 750, TimeUnit.MILLISECONDS);
            parked = s;
        }
        return true;
    }

    private boolean inheritInterface(ActiveStream s) {
        ActiveStream old = parked;
        if (old == null) return false;
        if (old.deviceId != s.deviceId || old.volumeState != s.volumeState || old.detached
                || old.durationMs != s.durationMs || !old.compatibleWith(s)) {
            discardParked();
            return false;
        }
        parkTimeout.cancel(false);
        parkTimeout = null;
        parked = null;
        s.connection = old.connection;
        old.connection = null;
        s.handle = old.handle;
        old.handle = 0;
        old.released.set(true);
        s.hardwareFloor = old.hardwareFloor;
        s.hardwareAvailable = old.hardwareAvailable;
        s.hardwareDirty = old.hardwareDirty;
        s.capacityFrames = old.capacityFrames;
        s.outputFrameBytes = old.outputFrameBytes;
        s.uacVersion = old.uacVersion;
        s.targetBits = old.targetBits;
        return true;
    }

    private boolean prepare(ActiveStream s) {
        s.nativeOpenStatus = null;
        if (!owns(s) || !permitted(s.device)) return false;
        if (inheritInterface(s)) {
            NeriPolicy.Report report = NeriPolicy.parseReport(USB.runtimeReport(s.handle));
            if (report.getValid() && !report.getTransportFailed()
                    && report.getSampleRate() == s.sampleRate && report.getNegotiatedRate() == s.sampleRate
                    && report.getChannelCount() == s.channels && report.getBitDepth() == s.targetBits
                    && verifiedRate(report.getUacVersion(), report.getRateControl())) {
                s.volumeState.newSession();
                if (!level(s, null, 0, true) || !owns(s)) return false;
                s.ready = true;
                return s.applySystemGain(s.systemGain, s.hardwareVolumeActive);
            }
            closeHandle(s);
            s.hardwareDirty = false;
        }
        s.connection = usbManager.openDevice(s.device);
        if (s.connection == null || s.connection.getFileDescriptor() < 0) return false;
        connectedDevice = s.device;
        String reason = "";
        NeriPolicy.OpenRateEvidence rateEvidence = new NeriPolicy.OpenRateEvidence(s.sampleRate);
        for (NeriPolicy.Candidate c : NeriPolicy.candidates(s.sampleRate, s.channels, s.sourceEncoding, 0)) {
            if (!owns(s)) return false;
            long h = USB.open(s.connection, s.sampleRate, s.channels, c.getBitDepth(), c.getSubslotBytes());
            if (h == 0) {
                reason = USB.lastOpenError();
                rateEvidence.observe(reason);
                if (!NeriPolicy.allowsAlternativeOutputRetry(reason)) break;
                continue;
            }
            s.handle = h;
            if (!owns(s)) return false;
            s.hardwareFloor = USB.hasHardwareVolume(h) ? USB.hardwareFloorGain(h) : 0f;
            s.hardwareAvailable = s.hardwareFloor > 0f && s.hardwareFloor <= 1f;
            s.volumeState.newSession();
            if (!level(s, null, 0, true) || !owns(s)
                    || !USB.configurePlayerBufferDuration(h, NeriPolicy.BACKGROUND_MS)
                    || !USB.configurePlayerTransferWindow(h, s.queueTargetMs > s.durationMs
                            ? NeriPolicy.transferWindowMs(NeriPolicy.BACKGROUND_MS, false)
                            : NeriPolicy.transferWindowMs(s.durationMs))
                    || !USB.preparePlayerPcm(h, s.sampleRate, s.channels, c.getNativeEncoding())) return false;
            NeriPolicy.Report report = NeriPolicy.parseReport(USB.runtimeReport(h));
            if (!verified(s, report, c)) {
                runtime.log("NeriPlayer refused " + s.sampleRate + " Hz: " + report.getRateControl()
                        + " / " + report.getError(), null);
                return false;
            }
            s.uacVersion = report.getUacVersion();
            s.targetBits = report.getBitDepth();
            s.outputFrameBytes = report.getSubslotBytes() * s.channels;
            s.capacityFrames = report.getPcmCapacityBytes() / s.outputFrameBytes;
            if (s.capacityFrames <= 0) return false;
            s.ready = true;
            // A focus or player-volume change may have arrived during the blocking open.
            if (!s.applySystemGain(s.systemGain, s.hardwareVolumeActive)) return false;
            return true;
        }
        s.fallback = !s.handoff && s.acceptedFrames == 0 && s.prefill == null &&
                permitted(s.device) && NeriPolicy.allowsAlternativeOutputRetry(reason);
        s.nativeOpenStatus = rateEvidence.status(s.fallback);
        runtime.log("NeriPlayer USB " + s.sampleRate + " Hz: " + reason, null);
        return false;
    }

    void play(ActiveStream s) {
        synchronized (stateLock) {
            if (!owns(s) || s.playing) return;
            s.paused = false;
            s.playing = true;
            execute(s, () -> resume(s));
        }
    }

    private void resume(ActiveStream s) {
        if (!s.playing || !owns(s) || !authorized(s)) return;
        boolean reopening = s.ready;
        if (!s.ready && !prepare(s)) {
            fail(s, s.nativeOpenStatus != null ? s.nativeOpenStatus :
                    "无法确认 DAC 的 " + s.sampleRate + " Hz 输出或安全音量，请检查设备");
            return;
        }
        if (!s.playing || !owns(s)) return;
        if (reopening && !level(s, null, 0, true)) {
            fail(s, "USB 恢复前无法确认音量"); return;
        }
        s.waitingForInput = false;
        s.emptySinceNs = 0;
        s.prefillProgressNs = System.nanoTime();
        finishResume(s, reopening);
    }

    // Keep the public gate closed until every staged byte has reached the ring.
    // Yield the lane between chunks so pause, unplug and volume updates can run.
    private void finishResume(ActiveStream s, boolean reopening) {
        if (!owns(s) || !s.playing) return;
        ByteBuffer data = s.prefill;
        if (data != null && data.hasRemaining()) {
            int end = data.limit();
            int chunk = Math.min(data.remaining() / s.frameBytes,
                    Math.min(65536 / s.frameBytes, Math.max(1, s.sampleRate * 75 / 1000)));
            int taken;
            try {
                data.limit(data.position() + chunk * s.frameBytes);
                taken = s.prime(data);
            } finally {
                data.limit(end);
            }
            if (taken > 0) {
                data.position(data.position() + taken);
                s.prefillProgressNs = System.nanoTime();
            }
            if (!owns(s)) return;
            if (taken < 0 || taken == 0 && System.nanoTime() - s.prefillProgressNs > 2_000_000_000L) {
                fail(s, "USB 预载写入中断，请重新播放");
                return;
            }
            if (data.hasRemaining()) {
                if (!s.playing) return;
                acquireWakeLockLocked();
                startWhenReady(s, true);
                if (!owns(s) || !s.playing) return;
                s.prefillRetry = lane.schedule(() -> {
                    s.prefillRetry = null;
                    try { finishResume(s, reopening); }
                    catch (RuntimeException | LinkageError error) {
                        runtime.log("USB prefill", error);
                        fail(s, "USB 预载失败，请重新播放");
                    }
                }, 4, TimeUnit.MILLISECONDS);
                return;
            }
            s.prefill = null;
        }
        if (!owns(s) || !s.playing) return;
        acquireWakeLockLocked();
        s.allowWrites();
        if (reopening || data != null) startWhenReady(s, reopening);
        if (!owns(s)) return;
        s.lastProgressNs = System.nanoTime();
        scheduleMonitor(s);
        notifyStateChanged();
    }

    private void startWhenReady(ActiveStream s, boolean shortPreroll) {
        if (!owns(s) || !s.ready || !s.playing || s.started || s.failed) return;
        long queued = USB.queuedPlayerFrames(s.handle);
        if (queued == 0) {
            s.startPosted.set(false); return;
        }
        if (!NeriPolicy.shouldStart(queued, s.sampleRate,
                Math.min(s.capacityFrames, s.sampleRate * (long) s.queueTargetMs / 1000), shortPreroll)) {
            if (s.startTimeout == null) {
                // One fallback deadline also covers tiny tracks that will never fill the ring.
                s.startTimeout = lane.schedule(() -> {
                    s.startTimeout = null;
                    execute(s, () -> startWhenReady(s, true));
                }, Math.min(120, s.durationMs / 2), TimeUnit.MILLISECONDS);
            }
            return;
        }
        if (!authorized(s)) return;
        if (s.waitingForInput && !level(s, null, 0, true)) {
            fail(s, "USB 恢复前无法确认权限或音量"); return;
        }
        if (!owns(s) || !s.playing) return;
        if (!USB.playPlayerPcm(s.handle)) {
            fail(s, "USB 无法开始传输，请检查时钟或设备"); return;
        }
        s.started = true;
        s.lastProgressNs = System.nanoTime();
        notifyStateChanged();
    }

    void pause(ActiveStream s) {
        synchronized (stateLock) {
            if (!owns(s) || s.paused) return;
            s.head();
            s.playing = false;
            s.updates.cancel();
            s.gate.close();
            s.paused = true;
            if (nativeDolby) {
                releaseStream(s, false);
                return;
            }
            execute(s, () -> {
                if (!s.suspendWrites() || (s.started && !USB.pausePlayerPcm(s.handle))) {
                    fail(s, "USB 暂停未能保留队列"); return;
                }
                s.started = false;
                s.startPosted.set(false);
                cancelChecks(s);
                releaseWakeLockLocked();
                notifyStateChanged();
            });
        }
    }

    // Flush invalidates the whole epoch, not just the current buffer. The next play/write
    // obtains a new generation, hence no old transfer completion can advance its clock.
    void releaseStream(ActiveStream s) { releaseStream(s, false); }

    void releaseStream(ActiveStream s, boolean stop) {
        synchronized (stateLock) {
            if (s == null || s != activeStream) return;
            s.retiring = true;
            if (s.updates.cancel()) s.tailMuteRequested = true;
            if (stop && s.volume != null && s.volume.following) s.checkTailVolume = true;
            s.gate.close();
            activeStream = null;
            // A second stop can retire a reservation queued behind the audible
            // tail. That reservation has no handle and must not steal its controls.
            if (stop && drainingStream == null) drainingStream = s;
            boolean handBack = nativeDolby;
            lane.execute(() -> {
                boolean retained = false;
                try {
                    cancelChecks(s);
                    boolean clear = s.suspendWrites();
                    if (clear && stop && s.playing && s.ready && !s.failed) drain(s);
                    if (clear && !handBack) retained = park(s);
                } catch (RuntimeException | LinkageError error) {
                    runtime.log("USB drain interrupted", error);
                } finally {
                    try {
                        if (!retained) dispose(s);
                    } finally {
                        synchronized (stateLock) {
                            if (drainingStream == s) drainingStream = null;
                        }
                        notifyStateChanged();
                    }
                }
            });
            if (handBack) handback = lane.submit(this::discardParked);
        }
    }

    private void drain(ActiveStream s) {
        long h = s.handle;
        if (h == 0 || s.detached || s.cancelDrain || disabled.get() || closed || !authorized(s)) return;
        if (!USB.drainPlayerPcm(h)) { runtime.log("USB drain refused", null); return; }
        if (!s.started && USB.queuedPlayerFrames(h) > 0 && !USB.playPlayerPcm(h)) {
            runtime.log("USB drain could not start", null); return;
        }
        long deadline = System.nanoTime() + (NeriPolicy.BACKGROUND_MS + 1000L) * 1_000_000L;
        long nextPoll = 0;
        while (USB.queuedPlayerFrames(h) > 0 || USB.completedAudioFrames(h) + s.lastBase < s.acceptedFrames) {
            if (closed || disabled.get() || s.detached || s.cancelDrain || Thread.currentThread().isInterrupted()) return;
            if (System.nanoTime() >= deadline) {
                runtime.log("USB drain timed out; some queued frames unconfirmed", null); return;
            }
            long now = System.nanoTime();
            boolean poll = nextPoll == 0 || now >= nextPoll;
            if (poll) {
                nextPoll = now + 350_000_000L;
                if (!authorized(s)) return;
            }
            if (s.checkTailVolume || (poll && s.volume != null && s.volume.following)) {
                s.checkTailVolume = false;
                int limit = s.volumeState.tailCeiling(system.read());
                s.tailLimit.accumulateAndGet(limit, Math::min);
            }
            // The lane is occupied by drain(). Apply decreases here without
            // moving hardware controls, increasing gain or reopening the stream.
            UsbVolume.View level = s.volume;
            int cap = s.tailMuteRequested ? 0 : s.tailLimit.get();
            if ((cap == 0 && s.systemGain > 0f) || (level != null && cap < level.value)) {
                float gain = cap == 0 ? 0f : s.systemGain * softwareVolume(cap, level.value);
                if (!s.applySystemGain(gain, s.hardwareVolumeActive)) return;
                if (level != null) s.volume = level.attenuated(cap);
                notifyStateChanged();
            }
            java.util.concurrent.locks.LockSupport.parkNanos(4_000_000L);
        }
    }

    private void closeHandle(ActiveStream s) {
        s.ready = false;
        s.started = false;
        s.gate.close();
        long h = s.handle;
        s.handle = 0;
        try {
            if (h != 0) {
                if (s.detached) USB.markDeviceDetached(h);
                USB.close(h);
            }
        } finally {
            UsbDeviceConnection connection = s.connection;
            s.connection = null;
            if (connection != null) {
                connectedDevice = null;
                try { connection.close(); }
                catch (RuntimeException e) { runtime.log("USB close", e); }
            }
            releaseWakeLockLocked();
        }
    }

    private void dispose(ActiveStream s) {
        if (!s.released.compareAndSet(false, true)) return;
        cancelChecks(s);
        s.volume = null;
        s.startRequest = null;
        closeHandle(s);
    }

    private void fail(ActiveStream s, String reason) {
        synchronized (stateLock) {
            if (!owns(s)) return;
            s.failed = true;
            s.gate.close();
            lastOpenError = new OpenError(s.deviceId, reason);
        }
        runtime.log(reason, null);
        releaseStream(s, false);
    }

    void resetAllStreams() {
        ActiveStream s = activeStream;
        if (s != null) releaseStream(s, false);
        ActiveStream d = drainingStream;
        if (d != null) d.cancelDrain = true;
        synchronized (stateLock) {
            if (!lane.isShutdown()) lane.execute(this::discardParked);
        }
        lastOpenError = null;
        notifyStateChanged();
    }

    private void cancelChecks(ActiveStream s) {
        if (s.monitor != null) s.monitor.cancel(false);
        if (s.startTimeout != null) s.startTimeout.cancel(false);
        if (s.prefillRetry != null) s.prefillRetry.cancel(false);
        s.prefillRetry = s.startTimeout = s.monitor = null;
    }

    private void scheduleMonitor(ActiveStream s) {
        if (!owns(s) || !s.playing || s.monitor != null) return;
        s.monitor = lane.schedule(() -> {
            s.monitor = null;
            execute(s, () -> sample(s));
        }, 350, TimeUnit.MILLISECONDS);
    }

    private void sample(ActiveStream s) {
        if (!owns(s) || !s.playing || !s.ready || !authorized(s)) return;
        if (s.failed) {
            fail(s, "USB 写入或增益控制失败，已停止"); return;
        }
        if (!level(s, null, 0, false) && s.playing) {
            fail(s, "USB 音量安全检查失败，已停止"); return;
        }
        NeriPolicy.Report r = NeriPolicy.parseReport(USB.runtimeReport(s.handle));
        boolean underrun = r.getUnderrunBytes() > s.lastUnderrun;
        s.lastUnderrun = r.getUnderrunBytes();
        int episodes = s.underruns();
        s.observeUnderrun(s.lastUnderrun);
        String action = s.recovery.evaluate(s.handle, r, System.nanoTime() / 1_000_000L);
        if (!owns(s) || !s.playing) return;
        if ("SameHandleRearm".equals(action)) {
            if (!s.suspendWrites()) {
                fail(s, "USB 等待写入结束超时"); return;
            }
            if (!owns(s) || !s.playing) return;
            if (!permitted(s.device) || !USB.playPlayerPcm(s.handle)) {
                fail(s, "USB 原会话无法重新启动，请重新播放"); return;
            }
            s.allowWrites();
            s.lastProgressNs = System.nanoTime();
        } else if ("FreshOpen".equals(action)) {
            // Never silently drop or replay data accepted by a terminal handle. Only an
            // empty, fully accounted-for epoch is safe to re-open inside AudioTrack.
            if (++s.freshOpens > 1 || !s.suspendWrites() || USB.queuedPlayerFrames(s.handle) != 0
                    || s.head() != s.acceptedFrames) {
                fail(s, "USB 需要重开，已请求播放器重建音轨"); return;
            }
            s.lastBase = s.acceptedFrames;
            closeHandle(s);
            s.resetClock(true);
            s.hardwareDirty = s.transferAnnounced = false;
            s.lastUnderrun = 0;
            resume(s);
            return;
        } else if ("StopPreserveIntent".equals(action) || !r.getValid() || r.getTransportFailed()) {
            fail(s, "USB 传输中断，保留独占设置，请重播"); return;
        }
        long head = s.head();
        if (!s.transferAnnounced && s.transferred) {
            s.transferAnnounced = true;
            notifyStateChanged();
        }
        long now = System.nanoTime();
        if (episodes != s.underruns()) {
            synchronized (stateLock) {
                if (owns(s) && s.queueTargetMs > s.durationMs && !s.extendedBuffer) {
                    s.extendedBuffer = true;
                    updateQueueTarget();
                }
            }
            notifyStateChanged();
        }

        // Empty input and a wedged bus have opposite recovery requirements.
        // A slow producer must never be treated as lost/failed USB transfers.
        boolean empty = head == s.acceptedFrames;
        if (s.started && empty && underrun && head == s.lastHead) {
            if (s.emptySinceNs == 0) s.emptySinceNs = now;
            if (!s.waitingForInput && now - s.emptySinceNs >= 700_000_000L) {
                s.waitingForInput = true;
                runtime.log("USB waiting for PCM, confirmed=" + head + " underruns=" + s.underruns(), null);
                notifyStateChanged();
                // Stop transmitting silence after sustained starvation. A new
                // write re-primes the same handle. Never cycle on brief gaps.
                if (s.lastDryPauseNs == 0 || now - s.lastDryPauseNs >= 30_000_000_000L) {
                    if (!pauseEmptyTransport(s, now)) return;
                }
            }
        } else {
            s.emptySinceNs = 0;
            if (s.waitingForInput && head > s.lastHead) {
                s.waitingForInput = false;
                runtime.log("USB PCM resumed", null);
                notifyStateChanged();
            }
        }

        if (s.started && !empty && head == s.lastHead) {
            if (now - s.lastProgressNs > 3_000_000_000L && !recoverStall(s, now)) return;
        } else {
            s.lastHead = head;
            s.lastProgressNs = now;
            if (s.stallRetries > 0 && head > s.recoveryHead
                    && now - s.lastRecoveryNs >= 30_000_000_000L) s.stallRetries = 0;
        }
        scheduleMonitor(s);
    }

    private boolean pauseEmptyTransport(ActiveStream s, long now) {
        if (!s.suspendWrites()) {
            fail(s, "USB 等待写入结束超时"); return false;
        }
        if (!owns(s) || !s.playing) return false;
        // A producer may have refilled between the monitor sample and the gate.
        if (s.head() == s.acceptedFrames && USB.queuedPlayerFrames(s.handle) == 0) {
            if (!USB.pausePlayerPcm(s.handle)) {
                fail(s, "USB 空队列暂停失败"); return false;
            }
            s.started = false;
            s.startPosted.set(false);
            s.lastDryPauseNs = now;
        }
        s.allowWrites();
        return true;
    }

    // Only for a stalled clock on an otherwise healthy transport. Terminal
    // native errors still go through the upstream recovery policy above.
    private boolean recoverStall(ActiveStream s, long now) {
        if (s.stallRetries >= 1 || !s.suspendWrites()) {
            fail(s, "USB 未能确认播放进度，请重播"); return false;
        }
        if (!owns(s) || !s.playing) return false;
        if (s.head() == s.lastHead) {
            if (!USB.pausePlayerPcm(s.handle)) {
                fail(s, "USB 传输停滞，未能保留队列"); return false;
            }
            s.started = false;
            long completed = USB.completedAudioFrames(s.handle);
            long queued = USB.queuedPlayerFrames(s.handle);
            if (completed < 0 || s.lastBase + completed < s.lastHead
                    || queued < 0 || s.acceptedFrames - s.lastBase - completed != queued) {
                fail(s, "USB 队列与播放进度不一致，已停止"); return false;
            }
            if (!owns(s) || !s.playing) return false;
            if (!permitted(s.device) || !level(s, null, 0, true)) {
                fail(s, "USB 恢复前无法确认权限或音量"); return false;
            }
            if (!owns(s) || !s.playing) return false;
            s.startPosted.set(false);
            startWhenReady(s, true);
            if (!owns(s)) return false;
            s.stallRetries++;
            s.lastRecoveryNs = now;
            s.recoveryHead = s.lastHead;
            runtime.log("USB stalled, rearmed same handle, queued=" + queued, null);
            notifyStateChanged();
        }
        s.lastProgressNs = System.nanoTime();
        s.allowWrites();
        return true;
    }

    // nativeGetQueuedPlayerFrames includes ring, staged USB transfers and paused replay.
    // Releasing an attenuated hardware control is only safe after all three have
    // emptied and all pre-existing audio has independently completed on the bus.
    static boolean emptyEpoch(long accepted, long base, long completed, long queued) {
        return queued == 0 && base >= 0 && completed >= 0 && accepted >= base
                && accepted - base == completed;
    }

    // The hardware already attenuates to the requested step, except below its
    // floor. Fill only the missing attenuation; never compensate a quieter step.
    static float hardwareResidual(float ratio, float floor) {
        if (!(floor > 0f && floor <= 1f && ratio > 0f && ratio <= 1f)) return 0f;
        return Math.min(1f, ratio * ratio / floor);
    }

    static boolean needsVolumePause(boolean started, boolean wasHardware, boolean wantHardware,
                                    boolean dirty, float ratio) {
        // Ongoing hardware-to-hardware adjustments only use a verified control
        // transfer. The old test backend stopped and re-armed the whole USB bus.
        return started && ratio > 0f && (wantHardware || dirty) && !(wasHardware && wantHardware);
    }

    private boolean level(ActiveStream s, UsbVolume.View origin, int index, boolean initial) {
        if (!owns(s)) return false;
        UsbVolume.View next = s.volumeState.update(system, origin, index, () -> owns(s) && (origin == null || s.playing));
        if (next == null || !owns(s)) return false;
        boolean want = hardware && s.hardwareAvailable && !s.softwareOnly;
        boolean verify = want && s.hardwareVolumeActive && System.nanoTime() - s.lastVerifiedNs >= 1_000_000_000L;
        if (!initial && !verify && next.matches(s.volume) && (want == s.hardwareVolumeActive || next.muted))
            return true;

        float ratio = next.ratio();
        boolean hw = want && ratio > 0;
        boolean pauseForChange = needsVolumePause(s.started, s.hardwareVolumeActive, want, s.hardwareDirty, ratio);
        boolean wasHardware = s.hardwareDirty;
        if (pauseForChange) {
            if (!s.suspendWrites() || !USB.pausePlayerPcm(s.handle)) return false;
            s.started = false;
        }
        if (hw) {
            s.hardwareDirty = true;
            if (USB.setHardwareVolume(s.handle, ratio)) {
                s.lastVerifiedNs = System.nanoTime();
            } else {
                s.softwareOnly = true;
                hw = false;
                // Never restore potentially louder defaults on an active stream.
                // Native leaves the failed control dirty and latched muted. If
                // pre-existing frames remain, retire instead of replaying them.
                if (s.started) {
                    if (!s.applySystemGain(0f, false) || !s.suspendWrites()
                            || !USB.pausePlayerPcm(s.handle)) return false;
                    s.started = false;
                    pauseForChange = true;
                }
            }
        }
        if (ratio > 0 && !hw && s.hardwareDirty) {
            // Paused transfers can contain post-gain USB payload in the native replay
            // buffer. Never replay unity-gain bytes after restoring louder DAC controls.
            // A new AudioTrack starts empty and may safely use software attenuation.
            if (wasHardware && !emptyEpoch(s.acceptedFrames, s.lastBase,
                    USB.completedAudioFrames(s.handle), USB.queuedPlayerFrames(s.handle)))
                return false;
            if (!USB.restoreHardwareVolume(s.handle)) return false;
            s.hardwareDirty = false;
            // Do not promote an unverified hardware write to digital unity.
            if (s.softwareOnly && ratio >= 1f) return false;
        }
        if (!owns(s)) return false;
        float gain = hw ? hardwareResidual(ratio, s.hardwareFloor)
                : softwareVolume(next.muted ? 0 : next.value, next.max);
        boolean changed = !next.matches(s.volume) || s.systemGain != gain || s.hardwareVolumeActive != hw;
        if (!s.applySystemGain(gain, hw)) return false;
        s.volume = next;
        if (pauseForChange && owns(s) && s.playing) {
            if (!USB.playPlayerPcm(s.handle)) return false;
            s.started = true;
            if (s.prefill == null) s.allowWrites();
        }
        if (initial || changed) notifyStateChanged();
        return true;
    }

    private void volumeHint() {
        ActiveStream tail = drainingStream;
        if (tail != null) tail.checkTailVolume = true;
        ActiveStream s = activeStream;
        if (s != null && s.playing && owns(s)) s.updates.hint();
    }

    void syncLiveHardwareVolume(boolean preferHardware) {
        hardware = preferHardware;
        volumeHint();
    }

    private void updateLevel(ActiveStream s, UsbVolume.View gesture, int value) {
        if (!owns(s) || !s.ready || !s.playing) return;
        try {
            if (!level(s, gesture, value, false) && s.playing) fail(s, "USB 音量更新失败，已停止");
        } catch (RuntimeException | LinkageError error) {
            runtime.log("NeriPlayer USB volume", error);
            fail(s, "USB 音量更新失败，已停止");
        }
    }

    void setVolume(UsbVolume.View origin, int index) {
        ActiveStream tail = drainingStream;
        UsbVolume.View tailVolume = tail != null ? tail.volume : null;
        if (origin != null && tailVolume != null && origin.token == tailVolume.token) {
            if (index == 0) tail.tailMuteRequested = true;
            else if (index > 0 && index < tailVolume.value) tail.tailLimit.accumulateAndGet(index, Math::min);
        }
        ActiveStream s = activeStream;
        UsbVolume.View current = s == null ? null : s.volume;
        if (current == null || origin == null || origin.token != current.token
                || index < 0 || index > origin.max) return;
        if (s.playing && owns(s)) s.updates.gesture(origin, index);
    }

    // Caller holds stateLock. Never carry a rate finding across device sessions.
    private void clearOpenError(int id) {
        OpenError error = lastOpenError;
        if (error != null && error.deviceId == id) lastOpenError = null;
    }

    private void handleDetached(int id) {
        handleDetached(id, null);
    }

    private void handleDetached(int id, UsbDevice removed) {
        // A detach may precede the very first pin. Quarantine still-visible
        // unbound ports too, before a replacement can inherit their ROM label.
        AudioDeviceInfo[] visible = null;
        try {
            AudioManager manager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (manager != null) visible = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        } catch (RuntimeException ignored) { /* no reliable port snapshot */ }
        synchronized (stateLock) {
            if (!lane.isShutdown()) lane.execute(() -> {
                if (parked != null && parked.deviceId == id) {
                    parked.detached = true;
                    discardParked();
                }
            });
            detachedIds.add(id);
            authorizedBindings.remove(id);
            routeGeneration++;
            if (removed == null && handbackTarget != null && handbackTarget.getDeviceId() == id)
                removed = handbackTarget;
            if (removed != null) pendingPortChecks.add(removed);
            portOwners.replaceAll((port, owner) -> owner == id ? RETIRED_PORT : owner);
            // Recheck at the next pin as well: the framework may still be
            // replacing an old port ID while delivering this broadcast.
            unknownDetachedPorts = true;
            if (visible != null) checkDetachedPorts(visible);
            // Another authorized DAC may keep the published USB route active.
            // Invalidate both the physical target and every cached AudioTrack port
            // even if there is no off/on transition in the companion policy.
            if (handbackTarget != null && handbackTarget.getDeviceId() == id) {
                handbackTarget = null;
            }
            clearOpenError(id);
            levels.remove(id);
            permissionDeniedOrAsked.remove(id);
            ActiveStream tail = drainingStream;
            if (tail != null && tail.deviceId == id) tail.detached = true;
            ActiveStream s = activeStream;
            if (s != null && s.deviceId == id) {
                s.detached = true;
                s.failed = true;
                releaseStream(s, false);
            }
        }
    }

    static float softwareVolume(int current, int max) {
        if (current <= 0 || max <= 0) return 0f;
        float ratio = Math.min(1f, (float) current / max);
        return ratio * ratio;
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


    void notifyStateChanged() {
        if (onStateChanged != null && !closed && refreshPosted.compareAndSet(false, true)) {
            main.post(() -> {
                refreshPosted.set(false);
                if (!closed) onStateChanged.run();
            });
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        stopListening();
        resetAllStreams();
        lane.shutdown();
        synchronized (stateLock) {
            levels.clear();
            permissionDeniedOrAsked.clear();
        }
        main.removeCallbacksAndMessages(null);
    }
}
