package com.excent.audioenhancer;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import com.excent.audioenhancer.usb.UsbBroadcastHelper;
import com.excent.audioenhancer.usb.model.UsbVolumeRoutePolicy;
import com.excent.audioenhancer.usb.model.UsbVolumeRoutePolicy.Facts;
import com.excent.audioenhancer.usb.model.UsbVolumeRoutePolicy.Resolution;
import com.excent.audioenhancer.usb.model.UsbVolumeRoutePolicy.RouteKind;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** The Android media route is the slider's target, not necessarily the USB transport. */
final class UsbMediaVolume implements UsbVolume.SystemVolume {
    private static final int MUSIC = AudioManager.STREAM_MUSIC;
    private final AudioManager audio;
    private final AudioAttributes media = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
    private final AtomicBoolean linkEnabled = new AtomicBoolean(true);
    private final AtomicBoolean liveLinkConfigured = new AtomicBoolean(false);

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

    void configureLink(boolean enabled) {
        if (!liveLinkConfigured.get()) linkEnabled.set(enabled);
    }

    void markLiveLinkConfigured() {
        liveLinkConfigured.set(true);
    }

    void setLinkEnabled(boolean enabled) {
        liveLinkConfigured.set(true);
        linkEnabled.set(enabled);
    }

    boolean isLinkEnabled() {
        return linkEnabled.get();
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

    private static RouteKind routeKind(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE:
                return RouteKind.SPEAKER;
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                return RouteKind.WIRED;
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                return RouteKind.USB;
            default:
                return RouteKind.UNSUPPORTED;
        }
    }

    private static boolean isCompetingExternalSink(AudioDeviceInfo device) {
        if (device == null || !device.isSink()) return false;
        int type = device.getType();
        if (type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                || type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE
                || type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                || type == AudioDeviceInfo.TYPE_TELEPHONY
                || UsbExclusiveOutput.SystemTrack.usb(device)) {
            return false;
        }
        return true;
    }

    private AudioDeviceInfo legacyUsbRoute() {
        AudioDeviceInfo[] outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        if (outputs == null) return null;
        AudioDeviceInfo usb = null;
        int card = -1;
        for (AudioDeviceInfo out : outputs) {
            if (out == null || !out.isSink()) continue;
            if (isCompetingExternalSink(out)) return null;
            if (!UsbExclusiveOutput.SystemTrack.usb(out)) continue;
            if (usb == null) {
                usb = out;
                card = UsbVolumeRoutePolicy.parseAlsaCard(out.getAddress());
            } else {
                int nextCard = UsbVolumeRoutePolicy.parseAlsaCard(out.getAddress());
                if (card < 0 || nextCard != card) return null;
            }
        }
        return usb;
    }

    private Fingerprint route() {
        boolean linked = linkEnabled.get();
        boolean apiSupported = Build.VERSION.SDK_INT >= 28;
        boolean audioAvailable = audio != null && !audio.isVolumeFixed() && audio.getMode() == AudioManager.MODE_NORMAL;
        if (!linked || !apiSupported || !audioAvailable) return null;
        long epoch = physical.mediaVolumeEpoch();
        UsbAudioDeviceController.Attachment direct = owner.get();
        boolean ownerActive = direct != null && physical.sameVolumeOwner(direct);
        if (!ownerActive) return null;

        int routeCount;
        AudioDeviceInfo device;
        if (Build.VERSION.SDK_INT >= 33) {
            List<AudioDeviceInfo> devices = audio.getAudioDevicesForAttributes(media);
            if (devices == null) return null;
            routeCount = devices.size();
            device = routeCount == 1 ? devices.get(0) : null;
        } else {
            device = legacyUsbRoute();
            routeCount = device != null ? 1 : 0;
        }

        RouteKind kind = device == null ? RouteKind.NONE : routeKind(device.getType());
        String address = device != null ? device.getAddress() : null;
        boolean sinkAndValid = device != null && device.isSink() && device.getId() > 0 && address != null;
        UsbAudioDeviceController.Attachment exactUsb = null;
        int alsaCard = -1;
        Boolean kernelBusMatches = null;
        boolean soleUsbAndUniqueCard = false;
        if (routeCount == 1 && sinkAndValid && kind == RouteKind.USB) {
            exactUsb = physical.captureSystemAttachment(device);
            if (exactUsb == null) {
                alsaCard = UsbVolumeRoutePolicy.parseAlsaCard(address);
                if (alsaCard >= 0) {
                    kernelBusMatches = UsbBroadcastHelper.probeAlsaUsbBusMatch(alsaCard, direct.path);
                    if (kernelBusMatches == null) {
                        soleUsbAndUniqueCard = physical.matchesSoleAlsaVolumePort(direct, device, alsaCard);
                    }
                }
            }
        }

        Resolution resolution = UsbVolumeRoutePolicy.resolve(new Facts(
                linked,
                apiSupported,
                audioAvailable,
                ownerActive,
                routeCount,
                kind,
                sinkAndValid,
                exactUsb != null && direct.equals(exactUsb),
                exactUsb != null && !direct.equals(exactUsb),
                alsaCard,
                kernelBusMatches,
                soleUsbAndUniqueCard,
                soleUsbAndUniqueCard));
        if (!resolution.linksToSystem()) return null;
        UsbAudioDeviceController.Attachment resolvedUsb = resolution.matchesDirectUsb() ? direct : null;
        return epoch == physical.mediaVolumeEpoch() ? new Fingerprint(direct, resolvedUsb, device, epoch) : null;
    }

    @Override public synchronized UsbVolume.Reading read() {
        observedRoute = null;
        if (!linkEnabled.get()) {
            return UsbVolume.Reading.independent();
        }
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
        if (!linkEnabled.get() || expected == null || !expected.writable || !writable(now) || !expected.route.equals(now)
                || !current.getAsBoolean())
            throw new IllegalStateException("当前媒体路由不是同一个已确认 USB 设备");
        audio.setStreamVolume(MUSIC, index, 0);
    }
}
