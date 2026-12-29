package com.excent.audioenhancer.usb;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.CommitSource;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.DacIdentity;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.RememberedVolume;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.RestoreDecision;
import com.excent.audioenhancer.usb.model.UsbVolumeSafetyStateMachine.Level;
import java.io.File;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Thread-safe adapter bridging Android {@link UsbDevice} identification,
 * {@link UsbDacVolumeMemoryStateMachine}, and {@link UsbDacVolumeStore}.
 */
public final class UsbDacVolumeCoordinator {
    private final Object lock = new Object();
    private final UsbDacVolumeMemoryStateMachine memory = new UsbDacVolumeMemoryStateMachine();
    private final UsbDacVolumeStore store;
    private final LongSupplier clockMs;
    private boolean rememberEnabled;
    private boolean capAt60Percent;
    private boolean livePolicy;
    private volatile long epoch;

    public long epoch() { return epoch; }

    // A delayed open may carry an older configuration snapshot. Once a live
    // policy is supplied, only that controller can change it.
    public void configureStream(boolean remember, boolean cap) {
        synchronized (lock) {
            if (!livePolicy) applyPolicy(remember, cap);
        }
    }

    private void applyPolicy(boolean remember, boolean cap) {
        if (rememberEnabled != remember) epoch++;
        rememberEnabled = remember;
        capAt60Percent = cap;
    }

    public UsbDacVolumeCoordinator(File dataDirectory, boolean rememberEnabled, boolean capAt60Percent) {
        this(dataDirectory, rememberEnabled, capAt60Percent, System::currentTimeMillis);
    }

    public UsbDacVolumeCoordinator(
            File dataDirectory, boolean rememberEnabled, boolean capAt60Percent, LongSupplier clockMs) {
        this.store = new UsbDacVolumeStore(dataDirectory);
        this.clockMs = clockMs;
        this.rememberEnabled = rememberEnabled;
        this.capAt60Percent = capAt60Percent;
        this.memory.loadEntries(this.store.load());
    }

    public void updatePolicy(boolean rememberEnabled, boolean capAt60Percent) {
        synchronized (lock) {
            livePolicy = true;
            applyPolicy(rememberEnabled, capAt60Percent);
        }
    }

    public RestoreDecision resolveInitialLevel(
            DacIdentity identity, int currentMax, boolean routeAndMuteKnown, boolean userOrSystemMuted) {
        synchronized (lock) {
            return memory.resolveInitialLevel(
                    identity, currentMax, routeAndMuteKnown, userOrSystemMuted, rememberEnabled, capAt60Percent);
        }
    }

    public boolean recordLiveCommit(
            DacIdentity identity,
            boolean verifiedOwner,
            Level prior,
            Level next,
            Level gesture,
            int requested,
            boolean raw,
            Object stepToken,
            long commandEpoch,
            float appliedGain,
            Consumer<Throwable> onError) {
        if (identity == null || !verifiedOwner || prior == null || next == null
                || prior.token() == null || prior.token() != next.token()) {
            return false;
        }
        boolean gainMatches = next.muted()
                ? (next.value() == 0 && appliedGain == 0f)
                : (next.value() > 0 && appliedGain > 0f);
        if (!gainMatches) {
            return false;
        }
        if (gesture != null && gesture.token() == prior.token() && gesture.max() == prior.max()
                && next.max() == gesture.max() && requested >= 0 && requested <= gesture.max()
                && next.value() == requested) {
            return recordCommittedVolume(
                    identity, CommitSource.EXPLICIT_SLIDER, commandEpoch, next.value(), next.max(), next.muted(), onError);
        }
        if (gesture == null && raw && stepToken == prior.token()
                && next.max() == prior.max() && Math.abs(next.value() - prior.value()) == 1) {
            return recordCommittedVolume(
                    identity, CommitSource.CONFIRMED_USER_STEP, commandEpoch, next.value(), next.max(), next.muted(), onError);
        }
        return false;
    }

    public boolean recordCommittedVolume(
            DacIdentity identity,
            CommitSource source,
            long commandEpoch,
            int value,
            int max,
            boolean muted,
            Consumer<Throwable> onError) {
        synchronized (lock) {
            boolean updated = memory.recordUserCommittedVolume(
                    identity, source, rememberEnabled, commandEpoch == epoch, value, max, muted, clockMs.getAsLong());
            if (!updated) {
                return false;
            }
            Map<String, RememberedVolume> snap = memory.snapshot();
            try {
                store.save(snap);
            } catch (IOException | RuntimeException error) {
                if (onError != null) {
                    onError.accept(error);
                }
            }
            return true;
        }
    }

    public int rememberedCount() {
        synchronized (lock) {
            return memory.count();
        }
    }

    public int clearAll(Consumer<Throwable> onError) {
        synchronized (lock) {
            epoch++; // Queued gestures may still affect playback, but cannot recreate cleared entries.
            int inMemory = memory.clear();
            try {
                return Math.max(inMemory, store.clear());
            } catch (IOException | RuntimeException error) {
                if (onError != null) {
                    onError.accept(error);
                }
                return -1;
            }
        }
    }

    public static DacIdentity identify(UsbDevice device) {
        if (device == null) {
            return null;
        }
        int vid = 0;
        int pid = 0;
        try {
            vid = device.getVendorId();
            pid = device.getProductId();
        } catch (RuntimeException ignored) {
            return null;
        }
        String serial = null;
        try {
            serial = device.getSerialNumber();
        } catch (RuntimeException ignored) {
            // A denied serial query cannot prove this is the serial-less model.
            return null;
        }
        String manufacturer = null;
        try {
            manufacturer = device.getManufacturerName();
        } catch (RuntimeException ignored) {
            manufacturer = null;
        }
        String product = null;
        try {
            product = device.getProductName();
        } catch (RuntimeException ignored) {
            product = null;
        }
        return DacIdentity.of(vid, pid, serial, manufacturer, product);
    }

    public static boolean isUsbAudioDevice(UsbDevice device) {
        if (device == null) {
            return false;
        }
        int count = device.getInterfaceCount();
        for (int i = 0; i < count; i++) {
            UsbInterface intf = device.getInterface(i);
            if (intf != null
                    && intf.getInterfaceClass() == UsbConstants.USB_CLASS_AUDIO
                    && intf.getInterfaceSubclass() == 2) {
                for (int j = 0; j < intf.getEndpointCount(); j++) {
                    UsbEndpoint endpoint = intf.getEndpoint(j);
                    if (endpoint != null && endpoint.getDirection() == UsbConstants.USB_DIR_OUT
                            && endpoint.getType() == UsbConstants.USB_ENDPOINT_XFER_ISOC) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static String deviceDisplayName(UsbDevice device) {
        if (device == null) {
            return "USB DAC";
        }
        String product = device.getProductName();
        String mfg = device.getManufacturerName();
        if (product != null && !product.trim().isEmpty()) {
            return product.trim();
        }
        if (mfg != null && !mfg.trim().isEmpty()) {
            return mfg.trim();
        }
        return String.format(Locale.ROOT, "USB DAC (%04X:%04X)", device.getVendorId(), device.getProductId());
    }
}
