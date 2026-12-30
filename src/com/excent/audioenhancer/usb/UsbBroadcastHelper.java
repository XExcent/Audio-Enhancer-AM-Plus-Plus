package com.excent.audioenhancer.usb;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import com.excent.audioenhancer.usb.model.UsbVolumeRoutePolicy;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

/**
 * Android broadcast registration split and optional kernel ALSA-to-USB bus verification helper.
 *
 * <p>On Android 13/14+ (API 33+), system broadcasts such as {@code VOLUME_CHANGED_ACTION} originate
 * from {@code system_server} and require {@link Context#RECEIVER_EXPORTED}, whereas the plugin's
 * own explicit-package {@code USB_PERMISSION} PendingIntent stays {@link Context#RECEIVER_NOT_EXPORTED}.
 */
public final class UsbBroadcastHelper {
    private UsbBroadcastHelper() {}

    public static void registerReceivers(
            Application app,
            BroadcastReceiver permissionReceiver,
            BroadcastReceiver systemReceiver,
            String permissionAction,
            String volumeChangedAction,
            String muteChangedAction,
            String routeChangedAction) {
        IntentFilter permFilter = new IntentFilter();
        permFilter.addAction(permissionAction);

        IntentFilter sysFilter = new IntentFilter();
        sysFilter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        sysFilter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        sysFilter.addAction(Intent.ACTION_SCREEN_OFF);
        sysFilter.addAction(Intent.ACTION_SCREEN_ON);
        sysFilter.addAction(volumeChangedAction);
        sysFilter.addAction(muteChangedAction);
        sysFilter.addAction(routeChangedAction);

        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(permissionReceiver, permFilter, Context.RECEIVER_NOT_EXPORTED);
                app.registerReceiver(systemReceiver, sysFilter, Context.RECEIVER_EXPORTED);
            } else {
                app.registerReceiver(permissionReceiver, permFilter);
                app.registerReceiver(systemReceiver, sysFilter);
            }
        } catch (RuntimeException | LinkageError error) {
            unregisterReceivers(app, permissionReceiver, systemReceiver);
            throw error;
        }
    }

    public static void unregisterReceivers(
            Application app,
            BroadcastReceiver permissionReceiver,
            BroadcastReceiver systemReceiver) {
        try { app.unregisterReceiver(systemReceiver); }
        catch (RuntimeException | LinkageError ignored) {}
        try { app.unregisterReceiver(permissionReceiver); }
        catch (RuntimeException | LinkageError ignored) {}
    }

    /**
     * Reads {@code /proc/asound/card<N>/usbbus} when permitted by SELinux and compares it against
     * {@code directDevicePath}. Returns {@code null} when unreadable (standard non-root Android).
     * Uses API-1 {@link FileInputStream} so Android 8–15 (API 26–35) never fails with
     * {@code NoSuchMethodError} on Java 11+ {@code Path.of}/{@code Files.readString}.
     */
    public static Boolean probeAlsaUsbBusMatch(int alsaCard, String directDevicePath) {
        return probeAlsaUsbBusMatch(alsaCard, directDevicePath, "/proc/asound/card" + alsaCard + "/usbbus");
    }

    public static Boolean probeAlsaUsbBusMatch(int alsaCard, String directDevicePath, String procPath) {
        if (alsaCard < 0 || directDevicePath == null || directDevicePath.isEmpty()
                || procPath == null || procPath.isEmpty()) return null;
        File file = new File(procPath);
        if (!file.canRead()) return null;
        byte[] buf = new byte[64];
        int total = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            int n;
            while (total < buf.length && (n = in.read(buf, total, buf.length - total)) > 0) {
                total += n;
            }
        } catch (IOException | RuntimeException | LinkageError ignored) {
            return null;
        }
        String content = new String(buf, 0, total, StandardCharsets.US_ASCII);
        return UsbVolumeRoutePolicy.kernelUsbBusMatchesPath(content, directDevicePath);
    }

    /**
     * Checks whether an ALSA USB output port ({@code card=X;device=Y;}) is uniquely backed by the
     * sole connected USB audio device matching {@code directDeviceId} / {@code directPath}.
     */
    public static boolean matchesSoleAlsaPort(
            Application app,
            UsbManager usbManager,
            int directDeviceId,
            String directPath,
            AudioDeviceInfo port,
            int alsaCard) {
        if (Build.VERSION.SDK_INT < 28 || app == null || usbManager == null
                || port == null || alsaCard < 0 || directPath == null) return false;
        try {
            AudioManager manager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            AudioDeviceInfo[] outputs = manager == null ? null : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            if (outputs == null) return false;
            boolean portVisible = false;
            String targetAddr = port.getAddress();
            for (AudioDeviceInfo out : outputs) {
                if (out == null || !out.isSink() || !isUsbAudioSinkType(out.getType())) continue;
                String outAddr = out.getAddress();
                if (UsbVolumeRoutePolicy.parseAlsaCard(outAddr) != alsaCard) return false;
                if (out.getId() == port.getId() && Objects.equals(outAddr, targetAddr)) portVisible = true;
            }
            if (!portVisible) return false;
            Map<String, UsbDevice> listed = usbManager.getDeviceList();
            if (listed == null) return false;
            UsbDevice sole = null;
            for (UsbDevice d : listed.values()) {
                if (!UsbDacVolumeCoordinator.isUsbAudioDevice(d)) continue;
                if (sole != null) return false;
                sole = d;
            }
            return sole != null && sole.getDeviceId() == directDeviceId && directPath.equals(sole.getDeviceName());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static boolean isUsbAudioSinkType(int type) {
        return type == AudioDeviceInfo.TYPE_USB_DEVICE
                || type == AudioDeviceInfo.TYPE_USB_HEADSET
                || type == AudioDeviceInfo.TYPE_USB_ACCESSORY;
    }
}
