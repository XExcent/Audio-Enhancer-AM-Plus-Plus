package com.excent.audioenhancer;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;

import java.util.List;
import java.util.function.BooleanSupplier;

/** The Android media route is the slider's target, not necessarily the USB transport. */
final class UsbMediaVolume implements UsbVolume.SystemVolume {
    private static final int MUSIC = AudioManager.STREAM_MUSIC;
    private final AudioManager audio;
    private final AudioAttributes media = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
    static final class Fingerprint {
        final UsbAudioDeviceController.Attachment owner, usb;
        final int type, id;
        final long mediaEpoch;
        final String address;
        Fingerprint(UsbAudioDeviceController.Attachment owner, UsbAudioDeviceController.Attachment usb, AudioDeviceInfo port, long mediaEpoch) {
            this.owner = owner; this.usb = usb; this.mediaEpoch = mediaEpoch; type = port.getType(); id = port.getId(); address = port.getAddress();
        }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Fingerprint)) return false;
            Fingerprint fp = (Fingerprint) other;
            return mediaEpoch == fp.mediaEpoch && java.util.Objects.equals(owner, fp.owner) && java.util.Objects.equals(usb, fp.usb)
                    && type == fp.type && id == fp.id && java.util.Objects.equals(address, fp.address);
        }
        @Override public int hashCode() { return java.util.Objects.hash(owner, usb, type, id, address, mediaEpoch); }
    }
    private Fingerprint observedRoute;
    private final UsbAudioDeviceController physical;
    private final java.util.function.Supplier<UsbAudioDeviceController.Attachment> owner;

    UsbMediaVolume(AudioManager audio, UsbAudioDeviceController physical,
                   java.util.function.Supplier<UsbAudioDeviceController.Attachment> owner) {
        this.audio = audio; this.physical = physical; this.owner = owner;
    }

    static String localTarget(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE:
                return "扬声器";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                return "有线耳机";
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                return "USB";
            default:
                return null;
        }
    }

    private Fingerprint route() {
        if (Build.VERSION.SDK_INT < 33 || audio == null || audio.isVolumeFixed()
                || audio.getMode() != AudioManager.MODE_NORMAL) return null;
        long epoch = physical.mediaVolumeEpoch();
        UsbAudioDeviceController.Attachment direct = owner.get();
        if (direct == null || !physical.sameVolumeOwner(direct)) return null;
        List<AudioDeviceInfo> devices = audio.getAudioDevicesForAttributes(media);
        if (devices == null || devices.size() != 1) return null;
        AudioDeviceInfo device = devices.get(0);
        if (device == null || !device.isSink() || device.getId() <= 0 || localTarget(device.getType()) == null
                || device.getAddress() == null) return null;
        UsbAudioDeviceController.Attachment usb = null;
        if ("USB".equals(localTarget(device.getType()))) {
            usb = physical.captureSystemAttachment(device);
            // A different confirmed USB DAC is not the current direct DAC's
            // volume-control route. Never borrow its absolute or relative steps.
            if (usb == null || !direct.equals(usb)) return null;
        }
        return epoch == physical.mediaVolumeEpoch() ? new Fingerprint(direct, usb, device, epoch) : null;
    }

    @Override public synchronized UsbVolume.Reading read() {
        observedRoute = null;
        Fingerprint before = route();
        int value = audio.getStreamVolume(MUSIC);
        boolean muted = audio.isStreamMute(MUSIC);
        int min = Build.VERSION.SDK_INT >= 28 ? audio.getStreamMinVolume(MUSIC) : 0;
        int max = audio.getStreamMaxVolume(MUSIC);
        if (before != null && before.equals(route())) observedRoute = before;
        return new UsbVolume.Reading(observedRoute, observedRoute == null ? null : localTarget(observedRoute.type),
                min, max, value, muted, writable(observedRoute));
    }

    private boolean writable(Fingerprint route) {
        return route != null && route.usb != null && route.owner.equals(route.usb)
                && physical.writableVolumeOwner(route.owner);
    }

    @Override public synchronized void write(int index, BooleanSupplier current) {
        throw new IllegalStateException("Expected route fingerprint required");
    }
    @Override public synchronized void write(int index, UsbVolume.Reading expected, BooleanSupplier current) {
        Fingerprint now = route();
        if (expected == null || !expected.writable || !writable(now) || !expected.route.equals(now)
                || !current.getAsBoolean())
            throw new IllegalStateException("当前媒体路由不是同一个已确认 USB 设备");
        audio.setStreamVolume(MUSIC, index, 0);
    }
}
