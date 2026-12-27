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

    /** Immutable authority for one observed physical connection, not a reusable USB ID. */
    static final class Attachment {
        final UsbDevice device;
        final int deviceId;
        final String path;
        final long epoch;
        private Attachment(UsbDevice device, long epoch) {
            this.device = device;
            this.deviceId = device.getDeviceId();
            this.path = device.getDeviceName();
            this.epoch = epoch;
        }
        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Attachment)) return false;
            Attachment a = (Attachment) other;
            return deviceId == a.deviceId && epoch == a.epoch
                    && java.util.Objects.equals(path, a.path);
        }
        @Override public int hashCode() { return java.util.Objects.hash(deviceId, path, epoch); }
    }

    static final class RouteProof {
        final Attachment attachment;
        final int portId, type;
        final String address;
        RouteProof(Attachment a, AudioDeviceInfo port) {
            attachment = a; portId = port.getId(); type = port.getType();
            address = Api28.address(port);
        }
        boolean matches(AudioDeviceInfo port) {
            return port != null && port.isSink() && portId == port.getId() && type == port.getType()
                    && java.util.Objects.equals(address, Api28.address(port));
        }
    }

    RouteProof captureIntendedRouteProof(AudioDeviceInfo intended, Attachment exact) {
        if (Build.VERSION.SDK_INT < 28 || intended == null || exact == null) return null;
        synchronized (stateLock) {
            Attachment current = captureSystemAttachment(intended);
            return exact.equals(current) ? new RouteProof(exact, intended) : null;
        }
    }

    RouteProof captureRouteProof(AudioDeviceInfo intended, java.util.List<AudioDeviceInfo> actual) {
        RouteProof proof = captureIntendedRouteProof(intended, captureSystemAttachment(intended));
        return validRouteProof(proof, actual) ? proof : null;
    }

    boolean validRouteProof(RouteProof proof, java.util.List<AudioDeviceInfo> actual) {
        synchronized (stateLock) {
            return proof != null && sameAttachment(proof.attachment)
                    && actual != null && actual.size() == 1 && proof.matches(actual.get(0))
                    && !stalePort(proof.portId, proof.attachment.deviceId, false);
        }
    }

    boolean validRouteProof(long generation, RouteProof proof, java.util.List<AudioDeviceInfo> actual) {
        synchronized (stateLock) {
            return generation == routeGeneration && validRouteProof(proof, actual);
        }
    }

    boolean bindPort(long generation, RouteProof proof, boolean formatFallback, Object lease) {
        synchronized (stateLock) {
            if (proof == null || !sameAttachment(proof.attachment)) return false;
            try {
                AudioManager manager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
                boolean seen = false;
                for (AudioDeviceInfo port : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                    if (port == null || port.getId() != proof.portId) continue;
                    if (seen || !proof.matches(port)) return false;
                    seen = true;
                }
                return seen && bindPort(generation, proof.portId, proof.attachment, formatFallback, false, lease);
            } catch (RuntimeException unavailable) { return false; }
        }
    }

    static final class MixerLease {
        final RouteProof proof;
        MixerLease(RouteProof proof) { this.proof = proof; }
    }

    private MixerLease mixerLease;
    private enum PhysicalMode { DIRECT, RAW, SYSTEM_BOUND, MIXER }
    /** Called under stateLock; old resources remain incompatible until exact retirement. */
    private boolean compatiblePhysicalMode(PhysicalMode requested) {
        if (requested != PhysicalMode.MIXER && mixerLease != null) return false;
        if (requested != PhysicalMode.RAW && !rawPlatformLeases.isEmpty()) return false;
        if (requested != PhysicalMode.SYSTEM_BOUND && !systemLeases.isEmpty()) return false;
        return requested == PhysicalMode.DIRECT || !outputPending();
    }
    private final Set<Attachment> physicallyRemoved = new HashSet<>();
    MixerLease reserveMixerLease(Attachment a, AudioDeviceInfo port) {
        synchronized (stateLock) {
            if (mixerLease != null || closed || !compatiblePhysicalMode(PhysicalMode.MIXER)) return null;
            RouteProof proof = captureIntendedRouteProof(port, a);
            return proof == null ? null : (mixerLease = new MixerLease(proof));
        }
    }
    boolean validMixerLease(MixerLease lease, AudioDeviceInfo port) {
        synchronized (stateLock) {
            return lease != null && lease == mixerLease && lease.proof.matches(port)
                    && lease.proof.attachment.equals(captureSystemAttachment(port));
        }
    }
    boolean mixerPhysicallyRemoved(MixerLease lease) {
        synchronized (stateLock) {
            if (lease == null || lease != mixerLease || !physicallyRemoved.contains(lease.proof.attachment)) return false;
            try {
                AudioManager manager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
                if (manager == null) return false;
                AudioDeviceInfo[] outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                if (outputs == null) return false;
                for (AudioDeviceInfo output : outputs)
                    if (output != null && output.getId() == lease.proof.portId) return false;
                return true;
            } catch (RuntimeException unavailable) { return false; }
        }
    }
    boolean hasMixerLease() { synchronized (stateLock) { return mixerLease != null; } }
    void releaseMixerLease(MixerLease lease) {
        boolean released = false;
        synchronized (stateLock) {
            if (lease != null && mixerLease == lease) { physicallyRemoved.remove(lease.proof.attachment); mixerLease = null; released = true; }
        }
        if (released) notifyStateChanged();
    }

    // Physical lease lifecycle; transport playing/ready/started are orthogonal
    // facts and must not be used to decide whether another owner can claim USB.
    enum LeaseState {
        RESERVED, ACTIVE, PAUSE_REQUESTED, PAUSED, DRAINING, DISCARDING,
        PARKED, CLOSING, CLOSED, QUARANTINED;
        boolean commandable() {
            return this == RESERVED || this == ACTIVE || this == PAUSE_REQUESTED || this == PAUSED;
        }
    }

    static final class ActiveStream extends NeriSession {
        final UsbDevice device;
        final int deviceId, durationMs;
        long attachmentEpoch; // initialized before publication under stateLock
        Attachment attachment;
        volatile LeaseState leaseState = LeaseState.RESERVED;
        int closeAttempts;
        volatile long closeStartedNs;
        volatile int closeReceipt;
        long closingHandle;
        ScheduledFuture<?> closeRetry;
        final String deviceName;
        final UsbVolume volumeState;
        long volumeLease;
        volatile boolean volumeVerified;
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
        Object tailExplicitMuteToken; // stateLock, only current user request
        long tailExplicitMuteEpoch;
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
    private final Map<Attachment, UsbVolume> levels = new HashMap<>();
    private long volumeLeaseGeneration = 1;
    private Attachment volumeLeaseAttachment;
    // User preference, not route authority. Never derived from system mute or
    // an unknown route and never carries a previous positive gain across leases.
    private boolean explicitUsbMuteIntent;
    private volatile boolean hardware;
    // UsbManager enumeration may lag a driver rebind. Only retain the device
    // for the lifetime of an actual connection, including a parked interface.
    private volatile UsbDevice connectedDevice;
    private volatile ActiveStream connectedOwner;
    private volatile boolean acceptingStreams;
    private volatile boolean nativeDolby;
    private volatile UsbDevice handbackTarget;
    private volatile long routeGeneration;
    private final java.util.concurrent.atomic.AtomicLong mediaVolumeEpoch = new java.util.concurrent.atomic.AtomicLong();
    long mediaVolumeEpoch() { return mediaVolumeEpoch.get(); }
    // Physical ownership outlives policy toggles. A detached port stays quarantined
    // until AudioManager actually drops it, even across multiple DAC replacements.
    private final Map<Integer, Integer> portOwners = new HashMap<>();
    private final Map<Integer, Long> portEpochs = new HashMap<>();
    private static final int RETIRED_PORT = -1, EXACT_NAME_ONLY = -2;
    private final Set<UsbDevice> pendingPortChecks = new HashSet<>();
    // Includes ordinary format fallback, which has no Dolby handbackTarget.
    private final Set<Integer> authorizedBindings = new HashSet<>();
    private boolean unknownDetachedPorts;
    private volatile java.util.concurrent.Future<?> handback;
    private volatile ActiveStream activeStream;
    private volatile ActiveStream drainingStream;
    // A lease remains outstanding until native and Java FD closure both acknowledge.
    // No separate queue marker can erase an unconfirmed physical owner.
    private final Set<ActiveStream> closing = new HashSet<>();
    // System and exclusive admissions share stateLock; local renderer checks
    // are hints, never the final arbiter. Identity tokens survive route changes.
    private final Set<Object> systemLeases =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    // Ordinary AudioTrack passthrough while EXCLUSIVE mode is selected is
    // another owner type. Its exact authority ticket lives through actual
    // platform teardown, not just the first play/write.
    private final Set<Object> rawPlatformLeases =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private boolean unsafeClose;
    private boolean barrierClear = true;
    private long nextAttachmentEpoch;
    private final Map<Integer, Long> attachments = new HashMap<>();
    private final Map<Integer, String> attachmentPaths = new HashMap<>();
    // A raw Android broadcast has no immutable epoch. After ID reuse or a
    // listener gap, absence from enumeration is not proof that the event refers
    // to the current FD (enumeration can also be empty during a kernel rebind).
    private final Set<Integer> ambiguousDetachIds = new HashSet<>();
    private static final int CLOSE_PENDING = 1, CLOSE_CONFIRMED = 2, CLOSE_DETACHED = 3, CLOSE_FAILED = 4, CLOSE_UNSAFE = 5;
    private int barrierRetries;
    private ScheduledFuture<?> barrierRetry;
    private volatile int barrierReceipt = CLOSE_CONFIRMED;
    private volatile long barrierWaitSinceNs;
    private volatile String closeTerminalReason;
    private final AtomicBoolean closeReconcilePosted = new AtomicBoolean();
    private long attachmentEpoch(int id) {
        synchronized (stateLock) { return attachments.computeIfAbsent(id, ignored -> ++nextAttachmentEpoch); }
    }
    // Accessed only on the USB lane. Keep a muted, empty interface briefly
    // across AudioTrack recreation, never the previous track's Java clock.
    private volatile ActiveStream parked;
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
    // Every asynchronous permission observation is scoped to the exact attachment
    // and to the latest query issued for that epoch (not reusable device ID).
    private long nextPermissionQuery;
    private final Map<Attachment, Long> latestPermissionQueries = new HashMap<>();
    static final class PermissionQuery {
        final Attachment attachment;
        final long id;
        PermissionQuery(Attachment attachment, long id) { this.attachment = attachment; this.id = id; }
    }
    PermissionQuery beginPermissionQuery(Attachment attachment) {
        synchronized (stateLock) {
            if (!sameAttachment(attachment)) return null;
            long id = ++nextPermissionQuery;
            latestPermissionQueries.put(attachment, id);
            return new PermissionQuery(attachment, id);
        }
    }
    void finishPermissionQuery(PermissionQuery query, boolean granted) {
        synchronized (stateLock) {
            if (query == null || !sameAttachment(query.attachment)
                    || !java.util.Objects.equals(latestPermissionQueries.get(query.attachment), query.id)) return;
            latestPermissionQueries.remove(query.attachment);
            if (!granted) revokeOutput(query.attachment);
        }
    }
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
    private volatile boolean registered;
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
            if (closed || !registered || intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action) || Intent.ACTION_SCREEN_ON.equals(action)) {
                synchronized (stateLock) {
                    screenOff = Intent.ACTION_SCREEN_OFF.equals(action);
                    updateQueueTarget();
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (dev != null) handleRawAttach(dev);
                notifyStateChanged();
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (dev != null) {
                    // Android raw broadcasts do not carry our epoch. If the exact
                    // path is still enumerated, the event can be a delayed old
                    // callback. Retire existing tokens conservatively but do not
                    // tell native that the *current* device physically detached.
                    handleRawDetach(dev);
                }
                notifyStateChanged();
            } else if (ACTION_USB_PERMISSION.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (dev != null) {
                    synchronized (stateLock) {
                        UsbDevice current = exactCurrentDevice(dev);
                        if (current != null) {
                            routeGeneration++;
                            // Permission payload may be delayed across replug.
                            // Current Binder state supersedes this raw broadcast.
                            Attachment attachment = new Attachment(current, ensureAttachmentEpoch(current));
                            PermissionQuery query = beginPermissionQuery(attachment);
                            boolean granted = permitted(current);
                            if (granted) permissionDeniedOrAsked.remove(current.getDeviceId());
                            else permissionDeniedOrAsked.add(current.getDeviceId());
                            finishPermissionQuery(query, granted);
                        }
                    }
                }
                notifyStateChanged();
            } else if (ACTION_VOLUME_CHANGED.equals(action) || ACTION_MUTE_CHANGED.equals(action)
                    || ACTION_ROUTE_CHANGED.equals(action)) {
                // A numeric event is a bounded relative hint only. Its arrival
                // stream/token does NOT prove where the event was generated.
                if (ACTION_ROUTE_CHANGED.equals(action)) {
                    synchronized (stateLock) { mediaVolumeEpoch.incrementAndGet(); }
                }
                volumeBroadcast(intent, action);
            }
            if (closeInProgress() && (ACTION_ROUTE_CHANGED.equals(action)
                    || ACTION_USB_PERMISSION.equals(action)
                    || UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)
                    || UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action))) requestCloseReconcile();
        }
    };

    UsbAudioDeviceController(PluginContext runtime, Runnable onStateChanged) {
        this.runtime = runtime;
        this.app = runtime.getApplication();
        this.usbManager = (UsbManager) app.getSystemService(Context.USB_SERVICE);

        this.system = new UsbMediaVolume((AudioManager) app.getSystemService(Context.AUDIO_SERVICE),
                this, () -> {
                    ActiveStream owner = connectedOwner;
                    return owner == null ? null : owner.attachment;
                });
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

    boolean startListening() {
        synchronized (stateLock) {
            if (closed) return false;
            if (registered) { disabled.set(false); return true; }
            disabled.set(true);
            acceptingStreams = false;
            if (activeStream == null && drainingStream == null && closing.isEmpty() && parked == null && systemLeases.isEmpty() && mixerLease == null) {
                detachedIds.clear();
                latestPermissionQueries.clear();
                attachments.clear();
                attachmentPaths.clear();
                portOwners.clear();
                portEpochs.clear();
                authorizedBindings.clear();
                pendingPortChecks.clear();
                unknownDetachedPorts = false;
                levels.clear();
                routeGeneration++;
            }
            if (!trackingVisibility) {
                try {
                    // Covers enabling the plugin from an already visible Activity.
                    ActivityManager.RunningAppProcessInfo info = new ActivityManager.RunningAppProcessInfo();
                    ActivityManager.getMyMemoryState(info);
                    visible = info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
                    PowerManager power = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
                    screenOff = power != null && !power.isInteractive();
                } catch (RuntimeException | LinkageError ignored) { visible = false; }
                try {
                    app.registerActivityLifecycleCallbacks(lifecycle);
                    trackingVisibility = true;
                } catch (RuntimeException | LinkageError error) {
                    visible = false;
                    runtime.log("USB activity visibility unavailable", error);
                }
            }
            try {
                IntentFilter filter = new IntentFilter();
                filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
                filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
                filter.addAction(ACTION_USB_PERMISSION);
                filter.addAction(Intent.ACTION_SCREEN_OFF);
                filter.addAction(Intent.ACTION_SCREEN_ON);
                filter.addAction(ACTION_VOLUME_CHANGED);
                filter.addAction(ACTION_MUTE_CHANGED);
                filter.addAction(ACTION_ROUTE_CHANGED);
                if (Build.VERSION.SDK_INT >= 33) {
                    app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
                } else {
                    app.registerReceiver(receiver, filter);
                }
                registered = true;
                disabled.set(false);
                return true;
            } catch (RuntimeException | LinkageError error) {
                // Registration may throw after side effects. Roll back best-effort,
                // never publish an effective listener or admit unobserved attachments.
                registered = false;
                disabled.set(true);
                acceptingStreams = false;
                try { app.unregisterReceiver(receiver); }
                catch (RuntimeException | LinkageError ignored) {}
                if (trackingVisibility) {
                    trackingVisibility = false;
                    startedActivities.clear();
                    try { app.unregisterActivityLifecycleCallbacks(lifecycle); }
                    catch (RuntimeException | LinkageError ignored) {}
                }
                runtime.log("USB broadcast receiver registration failed", error);
                return false;
            }
        }
    }

    boolean listenerReady() { return registered && !closed && !disabled.get(); }

    void stopListening() {
        disabled.set(true);
        synchronized (stateLock) {
            if (trackingVisibility) {
                trackingVisibility = false;
                startedActivities.clear();
                try { app.unregisterActivityLifecycleCallbacks(lifecycle); }
                catch (RuntimeException | LinkageError ignored) {}
            }
            if (registered) {
                if (acceptingStreams) ++volumeLeaseGeneration;
                acceptingStreams = false;
                registered = false;
                // Invalidate every captured token across a gap in authoritative observation.
                ambiguousDetachIds.addAll(attachments.keySet());
                attachments.replaceAll((id, epoch) -> ++nextAttachmentEpoch);
                routeGeneration++;
                try {
                    app.unregisterReceiver(receiver);
                } catch (RuntimeException | LinkageError ignored) {}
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
        UsbDevice candidate = null;
        UsbDevice authorized = null;
        int candidates = 0, authorizedCount = 0;
        ActiveStream owner = activeStream;
        for (UsbDevice dev : map.values()) {
            if (!isUsbAudioDevice(dev)) continue;
            synchronized (stateLock) {
                if (detachedIds.contains(dev.getDeviceId())) continue;
            }
            candidate = dev;
            candidates++;
            if (permitted(dev)) {
                if (owner != null && !owner.detached && owner.deviceId == dev.getDeviceId()
                        && owner.attachmentEpoch == attachmentEpoch(dev.getDeviceId())
                        && owner.device.getDeviceName().equals(dev.getDeviceName())) return dev;
                authorized = dev;
                authorizedCount++;
            }
        }
        // One physical permission is a choice, not a proof of AudioPort identity.
        // Multiple authorized DACs need an explicit user selection, not map order.
        return authorizedCount == 1 ? authorized : authorizedCount == 0 && candidates == 1 ? candidate : null;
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
        Attachment queried;
        synchronized (stateLock) {
            UsbDevice current = exactCurrentDevice(dev);
            queried = output != null ? output.attachment : current == null ? null
                    : new Attachment(current, ensureAttachmentEpoch(current));
        }
        PermissionQuery query = beginPermissionQuery(queried);
        boolean authorized = permitted(dev);
        finishPermissionQuery(query, authorized);
        return new DeviceSnapshot(dev, authorized, output, tail);
    }

    private void revokeOutput(Attachment queried) {
        synchronized (stateLock) {
            if (!sameAttachment(queried) || permitted(queried.device)) return;
            // Authorization loss starts a new volume lease but does not change
            // physical attachment identity. Preserve explicit mute intent only;
            // UsbVolume.beginTrack resets the new lease's nonzero level.
            if (queried.equals(volumeLeaseAttachment)) ++volumeLeaseGeneration;
            int id = queried.deviceId;
            if (authorizedBindings.remove(id)) routeGeneration++;
            if (handbackTarget != null && handbackTarget.getDeviceId() == id) handbackTarget = null;
            if (drainingStream != null && queried.equals(drainingStream.attachment)) {
                drainingStream.cancelDrain = true;
                drainingStream.tailMuteRequested = true;
            }
            ActiveStream owner = activeStream;
            if (owner != null && queried.equals(owner.attachment)) {
                owner.failed = true;
                owner.gate.close();
                releaseStream(owner, false);
            }
        }
    }

    private boolean authorized(ActiveStream s) {
        // A claimed interface can disappear briefly from UsbManager enumeration
        // during a kernel rebind. The exact live connection and listener epoch
        // remain the authority for this established direct owner; a new owner
        // must capture a current attachment before opening.
        synchronized (stateLock) {
            if (sameAttachment(s.attachment) && permitted(s.device)) return true;
        }
        revokeOutput(s.attachment);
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


    boolean hasTargetOrLease() {
        synchronized (stateLock) {
            if (outputPending() || connectedDevice != null || handbackTarget != null) return true;
        }
        if (usbManager == null) return false;
        try {
            for (UsbDevice dev : usbManager.getDeviceList().values())
                if (isUsbAudioDevice(dev)) return true;
        } catch (RuntimeException unavailable) { return true; }
        return false;
    }

    boolean hasAuthorizedPlaybackCandidate(int sampleRate, int channels, int encoding) {
        return !NeriPolicy.candidates(sampleRate, channels, encoding, 0).isEmpty()
                && permitted(findPrimaryUsbAudioDevice());
    }

    // Serialize admission with the final ownership check, including paused handoffs.
    void acceptStreams(boolean value) {
        synchronized (stateLock) {
            boolean next = value && listenerReady();
            if (acceptingStreams && !next) ++volumeLeaseGeneration;
            acceptingStreams = next;
            if (!acceptingStreams && !lane.isShutdown()) lane.execute(this::discardParked);
        }
    }

    // The USB lane owns every handle, including a parked interface. Never
    // close it from a selection callback or steal a playing deck's queue.
    void setNativeDolby(boolean bypass) {
        synchronized (stateLock) {
            if (closed || nativeDolby == bypass) return;
            nativeDolby = bypass;
            if (bypass) ++volumeLeaseGeneration;
            // Keep the actual DAC identity after dispose() clears connectedDevice.
            handbackTarget = !bypass ? null : activeStream != null ? activeStream.device : connectedDevice;
            if (handbackTarget != null && detachedIds.contains(handbackTarget.getDeviceId())) handbackTarget = null;
            routeGeneration++;
            if (!bypass || lane.isShutdown()) return;
            ActiveStream owner = activeStream;
            if (owner != null && owner.paused) releaseStream(owner, false);
            handback = lane.submit(this::verifyHandback);
        }
    }

    long routeGeneration() { return routeGeneration; }

    static boolean matchesPort(UsbDevice device, AudioDeviceInfo port) {
        // USB AudioDeviceInfo usually exposes an ALSA address, not usbfs.
        // Do not infer a physical identity from its label or singleton count.
        if (Build.VERSION.SDK_INT < 28) return false;
        String address = Api28.address(port);
        String path = device.getDeviceName();
        return path != null && !path.isEmpty() && path.equals(address);
    }

    private static final class Api28 {
        static String address(AudioDeviceInfo port) { return port.getAddress(); }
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
            portEpochs.keySet().retainAll(portOwners.keySet());
            return true;
        }
    }

    boolean stalePort(int port, int deviceId, boolean alias) {
        synchronized (stateLock) {
            Integer owner = portOwners.get(port);
            return owner != null && (owner == EXACT_NAME_ONLY ? alias : owner != deviceId
                    || !java.util.Objects.equals(portEpochs.get(port), attachmentEpoch(deviceId)));
        }
    }

    boolean bindPort(long generation, int port, Attachment token, boolean formatFallback, boolean alias, Object lease) {
        synchronized (stateLock) {
            if (lease == null || !validAttachment(token) || alias || !compatiblePhysicalMode(PhysicalMode.SYSTEM_BOUND)) return false;
            int deviceId = token.deviceId;
            if (generation != routeGeneration || stalePort(port, deviceId, alias)
                    || detachedIds.contains(deviceId)) return false;
            try {
                AudioManager manager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
                if (manager == null) return false;
                AudioDeviceInfo matched = null;
                for (AudioDeviceInfo output : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                    if (output == null || output.getId() != port) continue;
                    if (matched != null || !UsbExclusiveOutput.SystemTrack.usb(output)
                            || !matchesPort(token.device, output)) return false;
                    matched = output;
                }
                if (matched == null) return false;
            } catch (RuntimeException unavailable) { return false; }
            if (formatFallback) {
                if (!formatRouteReady(deviceId)) return false;
            } else if (!systemTrackReady() || handbackTarget == null || handbackTarget.getDeviceId() != deviceId
                    || !token.path.equals(handbackTarget.getDeviceName())) {
                return false;
            }
            if (generation != routeGeneration || !sameAttachment(token)) return false;
            portOwners.put(port, deviceId);
            portEpochs.put(port, token.epoch);
            authorizedBindings.add(deviceId);
            systemLeases.add(lease);
            return true;
        }
    }

    boolean reserveRawPlatform(Object ticket) {
        synchronized (stateLock) {
            if (ticket == null || closed || !compatiblePhysicalMode(PhysicalMode.RAW)) return false;
            rawPlatformLeases.add(ticket);
            return true;
        }
    }

    void releaseRawPlatform(Object ticket) {
        synchronized (stateLock) { rawPlatformLeases.remove(ticket); }
    }

    void releaseSystemLease(Object lease) {
        synchronized (stateLock) { systemLeases.remove(lease); }
    }
    boolean hasSystemLease() {
        synchronized (stateLock) { return !systemLeases.isEmpty(); }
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

    // Capture only from a matching current USB enumeration with a live receiver.
    // Permission is deliberately not part of the epoch: revoke/regrant on the
    // same physical connection may restore permission, but detach/attach cannot.
    private UsbDevice exactCurrentDevice(UsbDevice target) {
        if (target == null || usbManager == null) return null;
        final String path = target.getDeviceName();
        if (path == null || path.isEmpty()) return null;
        UsbDevice found = null;
        try {
            Map<String, UsbDevice> listed = usbManager.getDeviceList();
            if (listed == null) return null;
            for (UsbDevice d : listed.values()) {
                if (!isUsbAudioDevice(d)) continue;
                if (d.getDeviceId() == target.getDeviceId() || path.equals(d.getDeviceName())) {
                    if (d.getDeviceId() != target.getDeviceId() || !path.equals(d.getDeviceName())
                            || found != null) return null;
                    found = d;
                }
            }
        } catch (RuntimeException unavailable) { return null; }
        return found;
    }

    Attachment captureAttachment(UsbDevice target) {
        synchronized (stateLock) {
            if (!listenerReady() || target == null || detachedIds.contains(target.getDeviceId())) return null;
            UsbDevice found = exactCurrentDevice(target);
            if (permitted(found)) return new Attachment(found, ensureAttachmentEpoch(found));
            // Only inherit a proven still-owned physical attachment when its
            // exact device object and live FD are held by the serial controller.
            ActiveStream held = connectedOwner;
            try {
                Map<String, UsbDevice> listed = usbManager.getDeviceList();
                if (listed != null && listed.isEmpty() && held != null && held.device == target
                        && held.connection != null && sameAttachment(held.attachment)
                        && permitted(target)) return held.attachment;
            } catch (RuntimeException unavailable) { /* no authority */ }
            return null;
        }
    }

    Attachment captureSystemAttachment(AudioDeviceInfo port) {
        synchronized (stateLock) {
            if (!listenerReady() || Build.VERSION.SDK_INT < 28 || port == null || !UsbExclusiveOutput.SystemTrack.usb(port)) return null;
            UsbDevice found = null;
            try {
                AudioManager manager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
                if (manager == null) return null;
                AudioDeviceInfo[] outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                if (!reconcilePorts(routeGeneration, outputs)) return null;
                boolean visible = false;
                for (AudioDeviceInfo output : outputs) {
                    if (output == null || output.getId() != port.getId()) continue;
                    if (visible || !UsbExclusiveOutput.SystemTrack.usb(output)
                            || !java.util.Objects.equals(Api28.address(output), Api28.address(port))) return null;
                    visible = true;
                }
                if (!visible) return null;
                Map<String, UsbDevice> listed = usbManager.getDeviceList();
                if (listed == null) return null;
                for (UsbDevice d : listed.values()) {
                    if (!isUsbAudioDevice(d) || !matchesPort(d, port)) continue;
                    if (found != null) return null;
                    found = d;
                }
            } catch (RuntimeException unavailable) { return null; }
            if (found == null || detachedIds.contains(found.getDeviceId()) || exactCurrentDevice(found) == null) return null;
            long epoch = ensureAttachmentEpoch(found);
            if (stalePort(port.getId(), found.getDeviceId(), false)) return null;
            Attachment captured = new Attachment(found, epoch);
            // System mixer requires no USB host permission, but owns this
            // physical port generation. Remember it so a still-visible old
            // AudioPort cannot be silently reused after detach.
            portOwners.put(port.getId(), captured.deviceId);
            portEpochs.put(port.getId(), captured.epoch);
            return captured;
        }
    }

    // Called under stateLock: exact enumeration showing a different usbfs path
    // for the same reusable ID invalidates old owners just like a raw attach.
    private long ensureAttachmentEpoch(UsbDevice device) {
        int id = device.getDeviceId();
        String oldPath = attachmentPaths.get(id);
        if (oldPath != null && !oldPath.equals(device.getDeviceName())) handleRawAttach(device);
        attachmentPaths.put(id, device.getDeviceName());
        return attachmentEpoch(id);
    }

    private boolean sameAttachment(Attachment token) {
        synchronized (stateLock) {
            return token != null && listenerReady() && !detachedIds.contains(token.deviceId)
                    && java.util.Objects.equals(attachments.get(token.deviceId), token.epoch)
                    && token.path != null && token.path.equals(attachmentPaths.get(token.deviceId))
                    && token.path.equals(token.device.getDeviceName());
        }
    }

    boolean validSystemAttachment(Attachment token) {
        synchronized (stateLock) {
            return sameAttachment(token) && exactCurrentDevice(token.device) != null;
        }
    }

    // Invalid is not necessarily retired: Binder enumeration may temporarily
    // fail. Only observed epoch replacement or detach retires a captured token.
    boolean retiredAttachment(Attachment token) {
        synchronized (stateLock) {
            if (token == null) return false;
            Long current = attachments.get(token.deviceId);
            return detachedIds.contains(token.deviceId) || current != null && current != token.epoch;
        }
    }

    boolean sameVolumeOwner(Attachment token) {
        synchronized (stateLock) {
            ActiveStream owner = connectedOwner;
            return owner != null && (owner == activeStream || owner == drainingStream)
                    && token != null && token.equals(owner.attachment) && sameAttachment(token)
                    && owner.volumeVerified && owner.connection != null && owner.handle != 0
                    && !owner.released.get() && permitted(owner.device);
        }
    }

    boolean writableVolumeOwner(Attachment token) {
        synchronized (stateLock) {
            return activeStream != null && token != null && token.equals(activeStream.attachment)
                    && volumeAuthority(activeStream);
        }
    }

    boolean validAttachment(Attachment token) {
        synchronized (stateLock) {
            return sameAttachment(token) && permitted(exactCurrentDevice(token.device));
        }
    }

    // A card label alone cannot distinguish two physically identical DACs.
    // Allow different named DACs only when the selected port identifies one.
    boolean validSystemDevice(UsbDevice target, boolean alias) {
        return !alias && captureAttachment(target) != null;
    }

    boolean formatRouteReady(int deviceId) {
        synchronized (stateLock) {
            return !closed && !disabled.get() && !detachedIds.contains(deviceId)
                    && activeStream == null && drainingStream == null && connectedDevice == null
                    && closing.isEmpty() && parked == null && !unsafeClose && barrierClear;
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
                    || drainingStream != null || !closing.isEmpty() || unsafeClose || !barrierClear
                    || handback == null || !handback.isDone()) return false;
            try {
                handback.get(); // Already completed. Also reject failed and cancelled closes.
                return parked == null && connectedDevice == null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException e) {
                return false;
            }
        }
    }

    ActiveStream owner() { return activeStream; }

    boolean closeInProgress() {
        synchronized (stateLock) { return !closing.isEmpty() || !barrierClear; }
    }

    boolean routeQuarantined() {
        synchronized (stateLock) { return unsafeClose; }
    }

    String closeWaitStatus() {
        if (closeTerminalReason != null) return closeTerminalReason;
        synchronized (stateLock) {
            if (unsafeClose) return "USB 关闭未确认，请彻底退出应用后重新启动";
            long now = System.nanoTime();
            for (ActiveStream s : closing) {
                if (s.closeStartedNs != 0 && now - s.closeStartedNs >= TimeUnit.SECONDS.toNanos(2))
                    return "USB 关闭尚未确认，已保留路由保护，正在自动重查";
            }
            if (!barrierClear && barrierWaitSinceNs != 0
                    && now - barrierWaitSinceNs >= TimeUnit.SECONDS.toNanos(2))
                return "USB 底层关闭尚未确认，正在自动重查";
            return null;
        }
    }

    boolean outputPending() {
        synchronized (stateLock) {
            return activeStream != null || drainingStream != null || parked != null
                    || connectedOwner != null || connectedDevice != null
                    || !closing.isEmpty() || unsafeClose || !barrierClear;
        }
    }

    boolean busy() {
        synchronized (stateLock) {
            return unsafeClose || mixerLease != null || !systemLeases.isEmpty() || !rawPlatformLeases.isEmpty() || !closing.isEmpty() && drainingStream == null
                    || activeStream != null && activeStream.leaseState != LeaseState.PAUSED
                    && activeStream.leaseState != LeaseState.PAUSE_REQUESTED;
        }
    }

    // Reserve at play(), never at AudioTrack construction or preload. One serial lane
    // orders opens after previous native close, including fast release/recreate.
    ActiveStream openStream(int rate, int channels, int encoding, UsbExclusiveConfig config) throws Busy {
        if (!listenerReady() || !USB.ensureLoaded()) return null;
        if (busy()) throw new Busy();
        UsbDevice device = findPrimaryUsbAudioDevice();
        Attachment attachment = captureAttachment(device);
        if (attachment == null) return null;
        synchronized (stateLock) {
            if (!sameAttachment(attachment) || !acceptingStreams || nativeDolby || closed || disabled.get() || unsafeClose
                    || detachedIds.contains(device.getDeviceId())) return null;
            if (!compatiblePhysicalMode(PhysicalMode.DIRECT)
                    || !closing.isEmpty() && drainingStream == null) throw new Busy();
            boolean handoff = activeStream != null;
            if (handoff) {
                if (activeStream.leaseState != LeaseState.PAUSED
                        && activeStream.leaseState != LeaseState.PAUSE_REQUESTED) throw new Busy();
                // Queue retirement before the new owner can post prepare() on the same lane.
                releaseStream(activeStream, false);
            }
            if (!attachment.equals(volumeLeaseAttachment)) {
                ++volumeLeaseGeneration;
                volumeLeaseAttachment = attachment;
            }
            UsbVolume volume = levels.computeIfAbsent(attachment, ignored -> new UsbVolume());
            int duration = config.bufferDurationMs == UsbExclusiveConfig.DEFAULT_BUFFER_MS
                    ? NeriPolicy.FOREGROUND_MS : Math.max(100, config.bufferDurationMs);
            ActiveStream stream = new ActiveStream(device, rate, channels, encoding, volume, duration);
            stream.handoff = handoff;
            stream.attachment = attachment;
            stream.attachmentEpoch = attachment.epoch;
            stream.volumeLease = volumeLeaseGeneration;
            stream.updates = new UsbVolumeUpdates(lane, (origin, index, step) -> updateLevel(stream, origin, index, step));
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
        return activeStream == s && s.leaseState.commandable() && !s.retiring && !s.detached && !closed && !disabled.get()
                && !s.released.get() && sameAttachment(s.attachment);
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
                || activeStream != null || s.detached || !validAttachment(s.attachment)) return false;
        try {
            if (Build.VERSION.SDK_INT < 33) return false;
            AudioManager manager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (manager == null) return false;
            android.media.AudioAttributes media = new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build();
            java.util.List<AudioDeviceInfo> planned = manager.getAudioDevicesForAttributes(media);
            return planned != null && planned.size() == 1
                    && captureIntendedRouteProof(planned.get(0), s.attachment) != null;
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
        ActiveStream old;
        synchronized (stateLock) {
            old = parked;
            // Publish closing ownership before withdrawing parked ownership.
            // No AudioTrack callback may observe a false idle between them.
            if (old != null) {
                closing.add(old);
                old.leaseState = LeaseState.DISCARDING;
            }
            parked = null;
            if (parkTimeout != null) parkTimeout.cancel(false);
            parkTimeout = null;
        }
        if (old != null) dispose(old); // JNI and FD operations remain on lane, outside lock
        notifyStateChanged();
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
            if (!acceptingStreams || nativeDolby || closed || disabled.get() || s.detached
                    || lane.isShutdown() || s.attachmentEpoch != attachmentEpoch(s.deviceId)) return false;
            parkTimeout = lane.schedule(this::discardParked, 750, TimeUnit.MILLISECONDS);
            parked = s;
            s.leaseState = LeaseState.PARKED;
        }
        return true;
    }

    private boolean inheritInterface(ActiveStream s) {
        synchronized (stateLock) {
            ActiveStream old = parked;
            if (old == null) return false;
            if (owns(s) && connectedOwner == old && old.connection != null && old.handle != 0
                    && old.deviceId == s.deviceId && old.attachmentEpoch == s.attachmentEpoch
                    && old.volumeState == s.volumeState && old.volumeLease == s.volumeLease && !old.detached
                    && old.durationMs == s.durationMs && old.compatibleWith(s)) {
                // Transfer the exact FD and native handle to the already-reserved
                // new owner before withdrawing parked authority, atomically.
                if (parkTimeout != null) parkTimeout.cancel(false);
                parkTimeout = null;
                s.connection = old.connection;
                s.handle = old.handle;
                connectedOwner = s;
                connectedDevice = s.device;
                old.connection = null;
                old.handle = 0;
                old.released.set(true);
                old.leaseState = LeaseState.CLOSED;
                s.hardwareFloor = old.hardwareFloor;
                s.hardwareAvailable = old.hardwareAvailable;
                s.hardwareDirty = old.hardwareDirty;
                s.capacityFrames = old.capacityFrames;
                s.outputFrameBytes = old.outputFrameBytes;
                s.uacVersion = old.uacVersion;
                s.targetBits = old.targetBits;
                parked = null;
                return true;
            }
        }
        discardParked();
        return false;
    }

    private boolean prepare(ActiveStream s) {
        s.nativeOpenStatus = null;
        s.volumeVerified = false; // actual report for the new/inherited handle is required again
        if (!owns(s) || !permitted(s.device)) return false;
        synchronized (stateLock) {
            if (unsafeClose || !closing.isEmpty()) return false;
        }
        if (!verifyBarrier()) return false;
        if (inheritInterface(s)) {
            if (!s.applyStartupMute()) return false;
            NeriPolicy.Report report = NeriPolicy.parseReport(USB.runtimeReport(s.handle));
            if (report.getValid() && !report.getTransportFailed()
                    && report.getSampleRate() == s.sampleRate && report.getNegotiatedRate() == s.sampleRate
                    && report.getChannelCount() == s.channels && report.getBitDepth() == s.targetBits
                    && verifiedRate(report.getUacVersion(), report.getRateControl())) {
                if (!authorized(s)) return false;
                if (!beginVolumeTrack(s)) return false;
                if (!level(s, null, 0, true) || !owns(s)) return false;
                s.ready = true;
                return s.applySystemGain(s.systemGain, s.hardwareVolumeActive);
            }
            if (!closeHandle(s)) return false;
            s.hardwareDirty = false;
        }
        synchronized (stateLock) {
            if (!owns(s) || unsafeClose || !closing.isEmpty() || connectedOwner != null) return false;
        }
        if (!verifyBarrier()) return false;
        UsbDeviceConnection opened = usbManager.openDevice(s.device);
        synchronized (stateLock) {
            s.connection = opened;
            if (opened != null) {
                connectedDevice = s.device;
                connectedOwner = s;
            }
        }
        if (opened == null || opened.getFileDescriptor() < 0) return false;
        String reason = "";
        NeriPolicy.OpenRateEvidence rateEvidence = new NeriPolicy.OpenRateEvidence(s.sampleRate);
        for (NeriPolicy.Candidate c : NeriPolicy.candidates(s.sampleRate, s.channels, s.sourceEncoding, 0)) {
            if (!owns(s)) return false;
            long h = USB.open(s.connection, s.sampleRate, s.channels, c.getBitDepth(), c.getSubslotBytes());
            if (h == 0) {
                reason = USB.lastOpenError();
                if (!verifyBarrier()) return false;
                rateEvidence.observe(reason);
                if (!NeriPolicy.allowsAlternativeOutputRetry(reason)) break;
                continue;
            }
            s.handle = h;
            if (!owns(s) || !s.applyStartupMute()) return false;
            s.hardwareFloor = USB.hasHardwareVolume(h) ? USB.hardwareFloorGain(h) : 0f;
            s.hardwareAvailable = s.hardwareFloor > 0f && s.hardwareFloor <= 1f;
            if (!owns(s)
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
            if (s.capacityFrames <= 0 || !authorized(s) || !owns(s)) return false;
            if (!beginVolumeTrack(s)) return false;
            if (!level(s, null, 0, true) || !owns(s)) return false;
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
            s.leaseState = LeaseState.ACTIVE;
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
            s.leaseState = LeaseState.PAUSE_REQUESTED;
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
                synchronized (stateLock) {
                    if (owns(s) && s.paused) s.leaseState = LeaseState.PAUSED;
                }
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
            s.leaseState = stop ? LeaseState.DRAINING : LeaseState.DISCARDING;
            closing.add(s);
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
                        else synchronized (stateLock) { closing.remove(s); }
                    } finally {
                        synchronized (stateLock) {
                            if (drainingStream == s) drainingStream = null;
                        }
                        notifyStateChanged();
                    }
                }
            });
            if (handBack) handback = lane.submit(this::verifyHandback);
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
            UsbVolume.Reading observed = null;
            if (s.checkTailVolume || (poll && s.volume != null && s.volume.following)) {
                s.checkTailVolume = false;
                observed = system.read();
                int limit = s.volumeState.tailCeiling(observed);
                s.tailLimit.accumulateAndGet(limit, Math::min);
            }
            // The lane is occupied by drain(). Apply decreases here without
            // moving hardware controls, increasing gain or reopening the stream.
            UsbVolume.View level = s.volume;
            int cap = s.tailMuteRequested ? 0 : s.tailLimit.get();
            if ((cap == 0 && s.systemGain > 0f) || (level != null && cap < level.value)) {
                float gain = cap == 0 ? 0f : s.systemGain * softwareVolume(cap, level.value);
                if (!s.applySystemGain(gain, s.hardwareVolumeActive)) return;
                if (level != null) {
                    s.volume = level.attenuated(cap);
                    s.volumeState.retainTailAttenuation(s.volume, observed);
                }
                if (cap == 0) commitTailMuteIntent(s);
                notifyStateChanged();
            }
            java.util.concurrent.locks.LockSupport.parkNanos(4_000_000L);
        }
    }

    private static long receiptDelayMs(int attempts) {
        if (attempts <= 8) return 50;
        return Math.min(5000L, 100L << Math.min(6, (attempts - 9) / 4));
    }

    // Explicit route/device events can accelerate a delayed receipt check, but
    // never create another worker or release an unresolved owner.
    void requestCloseReconcile() {
        if (lane.isShutdown() || !closeReconcilePosted.compareAndSet(false, true)) return;
        try {
            lane.execute(() -> {
                closeReconcilePosted.set(false);
                reconcileCloseReceipts();
            });
        } catch (RejectedExecutionException stopped) { closeReconcilePosted.set(false); }
    }

    private void reconcileCloseReceipts() {
        ActiveStream[] pending;
        synchronized (stateLock) { pending = closing.toArray(new ActiveStream[0]); }
        for (ActiveStream s : pending) {
            if (s.closeReceipt == CLOSE_FAILED || s.closeReceipt == CLOSE_UNSAFE) continue;
            if (s.closeRetry != null) s.closeRetry.cancel(false);
            s.closeRetry = null;
            retryClose(s);
        }
        if (!barrierClear && barrierReceipt != CLOSE_FAILED && barrierReceipt != CLOSE_UNSAFE) {
            if (barrierRetry != null) barrierRetry.cancel(false);
            barrierRetry = null;
            verifyBarrier();
        }
        notifyStateChanged();
        maybeFinishShutdown();
    }

    private boolean verifyBarrier() {
        synchronized (stateLock) {
            if (unsafeClose) return false;
        }
        int status;
        try { status = USB.closeBarrier(); }
        catch (RuntimeException | LinkageError e) { status = CLOSE_FAILED; runtime.log("USB close barrier", e); }
        boolean safe = status == CLOSE_CONFIRMED;
        synchronized (stateLock) {
            barrierClear = safe;
            barrierReceipt = status;
            if (safe) barrierWaitSinceNs = 0;
            else if (barrierWaitSinceNs == 0) barrierWaitSinceNs = System.nanoTime();
            if (status == CLOSE_FAILED || status == CLOSE_UNSAFE) {
                unsafeClose = true;
                closeTerminalReason = status == CLOSE_UNSAFE
                        ? "USB 底层资源已关闭，但硬件音量或接口恢复未确认，请彻底退出应用后重新启动"
                        : "USB 底层关闭失败，资源释放未确认，请彻底退出应用后重新启动";
            }
        }
        if (safe) {
            barrierRetries = 0;
            if (barrierRetry != null) barrierRetry.cancel(false);
            barrierRetry = null;
        } else if (status != CLOSE_FAILED && status != CLOSE_UNSAFE && barrierRetry == null
                && !lane.isShutdown()) {
            barrierRetries = Math.min(barrierRetries + 1, 100);
            barrierRetry = lane.schedule(() -> {
                barrierRetry = null;
                verifyBarrier();
                notifyStateChanged();
                maybeFinishShutdown();
            }, receiptDelayMs(barrierRetries), TimeUnit.MILLISECONDS);
        }
        return safe;
    }

    private void verifyHandback() {
        discardParked();
        reconcileCloseReceipts();
        verifyBarrier();
        notifyStateChanged();
    }

    // Called only on the serial lane. A Pending receipt never drops the fd.
    // Pending/unknown receipts remain guarded with capped exponential backoff;
    // terminal failure never redoes a partial native finalizer.
    private boolean closeHandle(ActiveStream s) {
        if (s.closeReceipt == CLOSE_FAILED || s.closeReceipt == CLOSE_UNSAFE) return false;
        if (s.closeStartedNs == 0) s.closeStartedNs = System.nanoTime();
        s.volumeVerified = false;
        s.ready = false;
        s.started = false;
        s.gate.close();
        synchronized (stateLock) {
            // Explicit ownership for in-place recovery closes too. An active
            // session may be concurrently retired by a playback callback.
            closing.add(s);
            s.leaseState = LeaseState.CLOSING;
        }
        long h = s.handle;
        if (h != 0) {
            int status;
            try {
                if (s.closingHandle == 0) {
                    s.closingHandle = h;
                    if (s.detached) USB.markDeviceDetached(h);
                    status = USB.closeVerified(h);
                } else {
                    if (s.detached) USB.markDeviceDetached(h);
                    status = USB.closeStatus(h);
                    if (status == 0) status = USB.closeVerified(h);
                }
            } catch (RuntimeException | LinkageError e) {
                status = 0;
                runtime.log("USB close receipt unavailable", e);
            }
            s.closeReceipt = status;
            if (status != CLOSE_CONFIRMED && status != CLOSE_DETACHED && status != CLOSE_UNSAFE) {
                synchronized (stateLock) { closing.add(s); barrierClear = false; }
                if (status == CLOSE_FAILED) synchronized (stateLock) {
                    unsafeClose = true; s.leaseState = LeaseState.QUARANTINED;
                    barrierReceipt = CLOSE_FAILED;
                    if (barrierRetry != null) barrierRetry.cancel(false);
                    barrierRetry = null;
                    closeTerminalReason = "USB 关闭失败，底层资源未确认释放，请彻底退出应用后重新启动";
                }
                if (status != CLOSE_FAILED && s.closeRetry == null && !lane.isShutdown()) {
                    s.closeAttempts = Math.min(s.closeAttempts + 1, 100);
                    s.closeRetry = lane.schedule(() -> {
                        s.closeRetry = null;
                        retryClose(s);
                    }, receiptDelayMs(s.closeAttempts), TimeUnit.MILLISECONDS);
                }
                else runtime.log("USB close not confirmed; route quarantined", null);
                return false;
            }
            if (status == CLOSE_UNSAFE) synchronized (stateLock) {
                unsafeClose = true; s.leaseState = LeaseState.QUARANTINED;
                barrierClear = false;
                barrierReceipt = CLOSE_UNSAFE;
                if (barrierRetry != null) barrierRetry.cancel(false);
                barrierRetry = null;
                closeTerminalReason = "USB 底层资源已关闭，但恢复硬件音量或接口失败，请彻底退出应用后重新启动";
            }
            if (s.closeRetry != null) s.closeRetry.cancel(false);
            s.closeRetry = null;
            if (status != CLOSE_UNSAFE) {
                try { USB.forgetClose(h); }
                catch (RuntimeException | LinkageError e) { runtime.log("USB safe receipt retention", e); }
            }
            s.closeAttempts = 0;
            synchronized (stateLock) { s.handle = s.closingHandle = 0; }
        }
        UsbDeviceConnection connection = s.connection;
        if (connection != null) {
            try { connection.close(); }
            catch (RuntimeException e) {
                synchronized (stateLock) {
                    closing.add(s); unsafeClose = true; s.leaseState = LeaseState.QUARANTINED;
                    barrierClear = false;
                    barrierReceipt = CLOSE_FAILED;
                    if (barrierRetry != null) barrierRetry.cancel(false);
                    barrierRetry = null;
                    s.closeReceipt = CLOSE_FAILED;
                    closeTerminalReason = "USB 文件描述符关闭未确认，请彻底退出应用后重新启动";
                }
                runtime.log("USB fd closure unconfirmed; route quarantined", e);
                return false;
            }
            synchronized (stateLock) {
                s.connection = null;
                if (connectedOwner == s) { connectedOwner = null; connectedDevice = null; }
            }
        }
        verifyBarrier();
        releaseWakeLockLocked();
        synchronized (stateLock) {
            closing.remove(s);
            // In-place recovery may reuse the Java epoch only after exact
            // native closure; retiring sessions cannot return to ACTIVE.
            if (s.leaseState != LeaseState.QUARANTINED)
                s.leaseState = !s.retiring && activeStream == s
                        ? (s.paused ? LeaseState.PAUSED : LeaseState.ACTIVE) : LeaseState.CLOSED;
        }
        s.closeStartedNs = 0;
        maybeFinishShutdown();
        return true; // exact receipt verified; global barrier independently guards new claims
    }

    private void retryClose(ActiveStream s) {
        // A failed recovery must retire the stream; no old handle may be reopened.
        if (!s.released.get() && (s.retiring || s.failed || closed)) {
            if (closeHandle(s)) s.released.set(true);
            notifyStateChanged();
            maybeFinishShutdown();
        }
    }

    private void dispose(ActiveStream s) {
        if (s.released.get()) return;
        cancelChecks(s);
        s.volume = null;
        s.startRequest = null;
        if (closeHandle(s)) s.released.set(true);
    }

    private void fail(ActiveStream s, String reason) {
        synchronized (stateLock) {
            if (activeStream != s || s.retiring || s.released.get()) return;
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
            if (!closeHandle(s)) {
                fail(s, "USB 旧会话关闭未确认"); return;
            }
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
        return level(s, origin, index, initial, null);
    }

    private boolean beginVolumeTrack(ActiveStream s) {
        synchronized (stateLock) {
            if (!owns(s) || connectedOwner != s || s.connection == null || s.handle == 0
                    || !permitted(s.device)) return false;
            s.volumeVerified = true;
            s.volumeState.beginTrack(s.volumeLease, explicitUsbMuteIntent);
            return true;
        }
    }

    private void commitMuteIntent(ActiveStream s, UsbVolume.View prior, UsbVolume.View next,
                                  UsbVolume.View gesture, int requested, UsbVolume.Step step,
                                  long epoch, boolean raw) {
        synchronized (stateLock) {
            if (!gainAuthority(s, epoch, raw) || prior == null || next == null
                    || s.volume != prior || prior.token != next.token) return;
            // Matching a current gesture's requested output is a commit receipt,
            // including an explicit zero when the already-owned output is zero.
            if (gesture != null && gesture.token == prior.token && gesture.max == prior.max
                    && next.max == gesture.max && requested >= 0 && requested <= gesture.max
                    && next.value == requested) {
                if (requested == 0 && next.muted && s.systemGain == 0f) explicitUsbMuteIntent = true;
                else if (requested > 0 && !next.muted && s.systemGain > 0f) explicitUsbMuteIntent = false;
            } else if (gesture == null && raw && step != null && step.origin != null
                    && step.origin.token == prior.token && prior.muted && prior.value == 0
                    && next.value == 1 && !next.muted && s.systemGain > 0f) {
                // Policy is the only source of such a bounded zero-to-one rise;
                // a raw mute/zero or unconfirmed read never creates user intent.
                explicitUsbMuteIntent = false;
            }
        }
    }

    private boolean volumeAuthority(ActiveStream s) {
        synchronized (stateLock) {
            // Closing admission is not physical retirement: the existing
            // exact direct owner may finish and still respond to its own slider.
            // The generation controls future owners, never a new admission here.
            return owns(s) && connectedOwner == s && s.volumeVerified
                    && s.connection != null && s.handle != 0 && permitted(s.device);
        }
    }
    private boolean gainAuthority(ActiveStream s, long mediaEpoch, boolean raw) {
        return volumeAuthority(s) && mediaVolumeEpoch() == mediaEpoch
                && (!raw || rawCommitAuthority(s));
    }

    private boolean staleGain(ActiveStream s) {
        // A route update arrived during a potentially blocking control call.
        // Refuse stale gain; zero the still-owned native handle before retirement.
        // This is not an atomic Android route-bound volume API.
        if (owns(s) && connectedOwner == s && s.handle != 0) s.applySystemGain(0f, false);
        return false;
    }

    private boolean level(ActiveStream s, UsbVolume.View origin, int index, boolean initial, UsbVolume.Step step) {
        if (!volumeAuthority(s)) return false;
        // The event epoch may change after the policy read, but before native
        // gain is applied. Discard that command and reconcile once as a poll.
        long routeEpoch = mediaVolumeEpoch();
        s.volumeState.observeMediaEpoch(routeEpoch);
        long commitEpoch = routeEpoch;
        UsbVolume.View prior = s.volume;
        UsbVolume.View committedGesture = origin;
        UsbVolume.Step audibleStep = step != null && rawStepAuthority(s) ? step : null;
        final boolean requestedRaw = audibleStep != null;
        boolean raw = requestedRaw;
        UsbVolume.View next = s.volumeState.update(system, origin, index,
                () -> gainAuthority(s, routeEpoch, requestedRaw) && (origin == null || s.playing), audibleStep);
        if (mediaVolumeEpoch() != routeEpoch && volumeAuthority(s)) {
            long retryEpoch = mediaVolumeEpoch();
            s.volumeState.observeMediaEpoch(retryEpoch);
            next = s.volumeState.update(system, null, 0,
                    () -> gainAuthority(s, retryEpoch, false));
            commitEpoch = retryEpoch;
            committedGesture = null;
            raw = false;
        }
        if (next == null || !gainAuthority(s, commitEpoch, raw)) return staleGain(s);
        boolean want = hardware && s.hardwareAvailable && !s.softwareOnly;
        boolean verify = want && s.hardwareVolumeActive && System.nanoTime() - s.lastVerifiedNs >= 1_000_000_000L;
        if (!initial && !verify && next.matches(s.volume) && (want == s.hardwareVolumeActive || next.muted)) {
            commitMuteIntent(s, prior, next, committedGesture, index, audibleStep, commitEpoch, raw);
            return true;
        }

        float ratio = next.ratio();
        boolean hw = want && ratio > 0;
        boolean pauseForChange = needsVolumePause(s.started, s.hardwareVolumeActive, want, s.hardwareDirty, ratio);
        boolean wasHardware = s.hardwareDirty;
        if (pauseForChange) {
            if (!s.suspendWrites() || !USB.pausePlayerPcm(s.handle)) return false;
            s.started = false;
        }
        if (!gainAuthority(s, commitEpoch, raw)) return staleGain(s);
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
        if (!gainAuthority(s, commitEpoch, raw)) return staleGain(s);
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
        if (!gainAuthority(s, commitEpoch, raw)) return staleGain(s);
        float gain = hw ? hardwareResidual(ratio, s.hardwareFloor)
                : softwareVolume(next.muted ? 0 : next.value, next.max);
        boolean changed = !next.matches(s.volume) || s.systemGain != gain || s.hardwareVolumeActive != hw;
        if (!s.applySystemGain(gain, hw)) return false;
        if (!gainAuthority(s, commitEpoch, raw)) return staleGain(s);
        commitMuteIntent(s, prior, next, committedGesture, index, audibleStep, commitEpoch, raw);
        s.volume = next;
        if (pauseForChange && owns(s) && s.playing) {
            if (!USB.playPlayerPcm(s.handle)) return false;
            s.started = true;
            if (s.prefill == null) s.allowWrites();
        }
        if (initial || changed) notifyStateChanged();
        return true;
    }

    private boolean rawStepAuthority(ActiveStream s) {
        synchronized (stateLock) { return s.started && rawCommitAuthority(s); }
    }

    private boolean rawCommitAuthority(ActiveStream s) {
        synchronized (stateLock) {
            // The lane may intentionally pause USB while changing hardware gain;
            // this does not revoke the just-validated command. A real host pause,
            // seek resetting transferred, exit, or attachment loss does revoke it.
            return s.playing && s.ready && s.transferred && acceptingStreams && !nativeDolby
                    && s.volumeLease == volumeLeaseGeneration && volumeAuthority(s);
        }
    }

    private void volumeBroadcast(Intent intent, String action) {
        ActiveStream tail = drainingStream;
        if (tail != null) tail.checkTailVolume = true;
        ActiveStream s = activeStream;
        if (s == null || !s.playing || !owns(s)) return;
        UsbVolume.View origin = s.volume;
        if (ACTION_VOLUME_CHANGED.equals(action) && origin != null
                && rawStepAuthority(s)
                && intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) == AudioManager.STREAM_MUSIC) {
            int previous = intent.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1);
            int current = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1);
            if (previous >= 0 && current >= 0 && current != previous) {
                s.updates.step(new UsbVolume.Step(origin, previous, current, System.nanoTime()));
                return;
            }
        }
        s.updates.invalidateStep();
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

    private void updateLevel(ActiveStream s, UsbVolume.View gesture, int value, UsbVolume.Step step) {
        if (!owns(s) || !s.ready || !s.playing) return;
        try {
            if (!level(s, gesture, value, false, step) && s.playing) fail(s, "USB 音量更新失败，已停止");
        } catch (RuntimeException | LinkageError error) {
            runtime.log("NeriPlayer USB volume", error);
            fail(s, "USB 音量更新失败，已停止");
        }
    }

    private boolean currentTailMuteOwner(ActiveStream tail, UsbVolume.View view) {
        return activeStream == null && drainingStream == tail && connectedOwner == tail
                && tail != null && tail.volumeVerified && tail.connection != null && tail.handle != 0
                && !tail.released.get() && !tail.detached && !tail.cancelDrain
                && sameAttachment(tail.attachment) && permitted(tail.device)
                && view != null && tail.volume != null && view.token == tail.volume.token;
    }

    private void commitTailMuteIntent(ActiveStream tail) {
        synchronized (stateLock) {
            UsbVolume.View view = tail.volume;
            if (currentTailMuteOwner(tail, view) && tail.tailExplicitMuteToken == view.token
                    && tail.tailExplicitMuteEpoch == mediaVolumeEpoch() && view.muted
                    && tail.systemGain == 0f) explicitUsbMuteIntent = true;
        }
    }

    void setVolume(UsbVolume.View origin, int index) {
        ActiveStream tail = drainingStream;
        UsbVolume.View tailVolume = tail != null ? tail.volume : null;
        if (origin != null && tailVolume != null && origin.token == tailVolume.token) {
            if (index == 0) {
                synchronized (stateLock) {
                    if (currentTailMuteOwner(tail, origin)) {
                        tail.tailExplicitMuteToken = origin.token;
                        tail.tailExplicitMuteEpoch = mediaVolumeEpoch();
                        if (tail.volume.muted && tail.systemGain == 0f) explicitUsbMuteIntent = true;
                    }
                    tail.tailMuteRequested = true;
                }
            }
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
        handleDetached(id, removed, attachmentEpoch(id));
    }

    private void handleRawAttach(UsbDevice dev) {
        synchronized (stateLock) {
            if (!isUsbAudioDevice(dev) && !attachments.containsKey(dev.getDeviceId())) return;
            detachedIds.remove(dev.getDeviceId());
            if (isUsbAudioDevice(dev) || attachments.containsKey(dev.getDeviceId())) {
                if (attachments.containsKey(dev.getDeviceId())) ambiguousDetachIds.add(dev.getDeviceId());
                attachments.put(dev.getDeviceId(), ++nextAttachmentEpoch);
                attachmentPaths.put(dev.getDeviceId(), dev.getDeviceName());
                authorizedBindings.remove(dev.getDeviceId());
                portOwners.replaceAll((port, owner) -> owner == dev.getDeviceId() ? RETIRED_PORT : owner);
                routeGeneration++;
                ActiveStream owner = activeStream;
                if (owner != null && owner.deviceId == dev.getDeviceId()) {
                    owner.failed = true;
                    releaseStream(owner, false);
                }
                if (drainingStream != null && drainingStream.deviceId == dev.getDeviceId()) {
                    drainingStream.cancelDrain = true;
                    drainingStream.tailMuteRequested = true;
                }
                ActiveStream held = parked;
                if (held != null && held.deviceId == dev.getDeviceId() && !lane.isShutdown())
                    lane.execute(() -> { if (parked == held) discardParked(); });
                if (handbackTarget != null && handbackTarget.getDeviceId() == dev.getDeviceId())
                    handbackTarget = null;
            }
            latestPermissionQueries.keySet().removeIf(a -> a.deviceId == dev.getDeviceId());
            permissionDeniedOrAsked.remove(dev.getDeviceId());
            levels.keySet().removeIf(a -> a.deviceId == dev.getDeviceId());
            clearOpenError(dev.getDeviceId());
        }
        if (closeInProgress()) requestCloseReconcile();
    }

    private void handleRawDetach(UsbDevice removed) {
        synchronized (stateLock) {
            int id = removed.getDeviceId();
            if (!isUsbAudioDevice(removed) && !attachments.containsKey(id)) return;
            String knownPath = attachmentPaths.get(id);
            if (knownPath != null && !knownPath.equals(removed.getDeviceName())) return; // provably stale path
            boolean absent = false;
            try {
                Map<String, UsbDevice> map = usbManager.getDeviceList();
                if (map != null) {
                    absent = true;
                    for (UsbDevice device : map.values()) {
                        if (device.getDeviceId() == id || java.util.Objects.equals(
                                device.getDeviceName(), removed.getDeviceName())) {
                            absent = false; break;
                        }
                    }
                }
            } catch (RuntimeException unavailable) { /* ambiguous */ }
            handleDetached(id, removed, attachmentEpoch(id), absent && !ambiguousDetachIds.contains(id));
        }
        requestCloseReconcile();
    }

    private void handleDetached(int id, UsbDevice removed, long expectedEpoch) {
        handleDetached(id, removed, expectedEpoch, true);
    }

    private void handleDetached(int id, UsbDevice removed, long expectedEpoch, boolean physicalConfirmed) {
        // A detach may precede the very first pin. Quarantine still-visible
        // unbound ports too, before a replacement can inherit their ROM label.
        AudioDeviceInfo[] visible = null;
        try {
            AudioManager manager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (manager != null) visible = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        } catch (RuntimeException ignored) { /* no reliable port snapshot */ }
        synchronized (stateLock) {
            if (attachmentEpoch(id) != expectedEpoch) return; // stale detach callback
            if (!lane.isShutdown()) lane.execute(() -> {
                if (parked != null && parked.deviceId == id && parked.attachmentEpoch == expectedEpoch) {
                    parked.detached = physicalConfirmed;
                    parked.cancelDrain = true;
                    discardParked();
                }
            });
            if (physicalConfirmed) {
                detachedIds.add(id);
                if (removed != null && mixerLease != null
                        && mixerLease.proof.attachment.equals(new Attachment(removed, expectedEpoch)))
                    physicallyRemoved.add(mixerLease.proof.attachment);
            }
            ambiguousDetachIds.add(id);
            latestPermissionQueries.keySet().removeIf(a -> a.deviceId == id);
            attachments.put(id, ++nextAttachmentEpoch);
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
            levels.keySet().removeIf(a -> a.deviceId == id);
            permissionDeniedOrAsked.remove(id);
            for (ActiveStream pending : closing)
                if (pending.deviceId == id && pending.attachmentEpoch == expectedEpoch && physicalConfirmed) pending.detached = true;
            ActiveStream tail = drainingStream;
            if (tail != null && tail.deviceId == id && tail.attachmentEpoch == expectedEpoch) {
                tail.detached = physicalConfirmed; tail.cancelDrain = true; tail.tailMuteRequested = true;
            }
            ActiveStream s = activeStream;
            if (s != null && s.deviceId == id && s.attachmentEpoch == expectedEpoch) {
                s.detached = physicalConfirmed;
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

    private void maybeFinishShutdown() {
        if (!closed || lane.isShutdown()) return;
        synchronized (stateLock) {
            if (activeStream != null || drainingStream != null || parked != null) return;
            if (connectedOwner != null && connectedOwner.closeReceipt != CLOSE_FAILED
                    && connectedOwner.closeReceipt != CLOSE_UNSAFE) return;
            if (connectedOwner == null && connectedDevice != null) return;
            for (ActiveStream s : closing)
                if (s.closeReceipt != CLOSE_FAILED && s.closeReceipt != CLOSE_UNSAFE) return;
            if (!barrierClear && barrierReceipt != CLOSE_FAILED && barrierReceipt != CLOSE_UNSAFE) return;
            lane.shutdown();
        }
    }

    @Override public void close() {
        // One caller owns shutdown admission, retirement scheduling and the
        // final executor check. maybeFinishShutdown also takes stateLock;
        // it cannot terminate the lane between isShutdown and execute here.
        synchronized (stateLock) {
            if (closed) return;
            closed = true;
            stopListening();
            resetAllStreams();
            // A late native receipt remains consumable even after plugin shutdown.
            // Terminal FAILED/UNSAFE owners remain quarantined, not retried.
            if (!lane.isShutdown()) lane.execute(this::maybeFinishShutdown);
            levels.clear();
            permissionDeniedOrAsked.clear();
        }
        main.removeCallbacksAndMessages(null);
    }
}
