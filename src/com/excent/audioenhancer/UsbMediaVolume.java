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
    private long observedRoute;

    UsbMediaVolume(AudioManager audio) { this.audio = audio; }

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

    private long route() {
        if (Build.VERSION.SDK_INT < 33 || audio.isVolumeFixed()
                || audio.getMode() != AudioManager.MODE_NORMAL) return 0;
        List<AudioDeviceInfo> devices = audio.getAudioDevicesForAttributes(media);
        if (devices.size() != 1) return 0;
        AudioDeviceInfo device = devices.get(0);
        if (!device.isSink() || device.getId() <= 0 || localTarget(device.getType()) == null) return 0;
        return ((long) device.getType() << 32) | (device.getId() & 0xffffffffL);
    }

    @Override public UsbVolume.Reading read() {
        observedRoute = 0;
        long before = route();
        int value = audio.getStreamVolume(MUSIC);
        boolean muted = audio.isStreamMute(MUSIC);
        int min = Build.VERSION.SDK_INT >= 28 ? audio.getStreamMinVolume(MUSIC) : 0;
        int max = audio.getStreamMaxVolume(MUSIC);
        if (before != 0 && before == route()) observedRoute = before;
        return new UsbVolume.Reading(observedRoute, localTarget((int) (observedRoute >>> 32)),
                min, max, value, muted);
    }

    @Override public void write(int index, BooleanSupplier current) {
        // setStreamVolume has no route-bound overload. Check just before the call,
        // then let UsbVolume confirm the actual route and index on readback.
        if (observedRoute == 0 || route() != observedRoute || !current.getAsBoolean()) throw new IllegalStateException("媒体路由已变化");
        audio.setStreamVolume(MUSIC, index, 0);
    }
}
