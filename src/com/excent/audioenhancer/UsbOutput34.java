package com.excent.audioenhancer;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.*;
import android.os.Handler;
import android.os.Looper;
import dev.amenhancer.plugin.api.*;
import java.util.*;

/** Loaded only on Android 14+. All AudioManager requests are scoped to the host UID. */
final class UsbOutput34 implements UsbOutput {
    private final PluginContext runtime;
    private final AudioManager manager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<AudioTrack, Boolean> tracks = new WeakHashMap<>();
    private final List<PluginRegistration> hooks = new ArrayList<>();
    private boolean enabled, closed, refreshing;
    private volatile Status status = new Status(false, "正在检测 USB 音频设备");
    private Request applied;
    private final AudioRouting.OnRoutingChangedListener routing = router -> refresh();
    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) { refresh(); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) { refresh(); }
    };
    private final AudioManager.OnPreferredMixerAttributesChangedListener mixer =
            (attributes, device, settings) -> refresh();

    private static final class Request {
        final AudioAttributes attributes;
        final AudioDeviceInfo device;
        final AudioMixerAttributes desired, previous;
        Request(AudioAttributes attributes, AudioDeviceInfo device,
                AudioMixerAttributes desired, AudioMixerAttributes previous) {
            this.attributes = attributes;
            this.device = device;
            this.desired = desired;
            this.previous = previous;
        }
    }

    UsbOutput34(PluginContext runtime) throws Exception {
        this.runtime = runtime;
        manager = (AudioManager)runtime.getApplication().getSystemService(Context.AUDIO_SERVICE);
        if (manager == null) throw new IllegalStateException("Audio service unavailable");
        try {
            hooks.add(runtime.getHooks().observe(AudioTrack.class.getDeclaredMethod("play"), new PluginObserver() {
                @Override public void before(PluginObservation call) {
                    prepare((AudioTrack)call.getReceiver());
                }
                @Override public void after(PluginObservation call) {
                    played((AudioTrack)call.getReceiver(), call.getThrowable() == null);
                }
            }));
            for (String name : new String[]{"pause", "stop", "release"}) {
                hooks.add(runtime.getHooks().observe(AudioTrack.class.getDeclaredMethod(name), new PluginObserver() {
                    @Override public void after(PluginObservation call) {
                        if (call.getThrowable() == null) remove((AudioTrack)call.getReceiver());
                    }
                }));
            }
            manager.registerAudioDeviceCallback(devices, main);
            manager.addOnPreferredMixerAttributesChangedListener(command -> main.post(command), mixer);
            runtime.onClose(this::close);
            refresh();
        } catch (Exception | LinkageError error) {
            close();
            throw error;
        }
    }

    public Status status() { return status; }
    public synchronized void setEnabled(boolean enabled) {
        this.enabled = enabled;
        refresh();
    }

    private synchronized void prepare(AudioTrack track) {
        if (closed) return;
        try {
            if (track.getAudioAttributes().getUsage() != AudioAttributes.USAGE_MEDIA) return;
            if (!tracks.containsKey(track)) track.addOnRoutingChangedListener(routing, main);
            tracks.put(track, true); // The play call is about to start this stream.
            refresh();
        } catch (RuntimeException error) {
            failed(error);
        }
    }
    private synchronized void played(AudioTrack track, boolean success) {
        if (!tracks.containsKey(track)) return;
        if (!success) remove(track);
        else {
            tracks.put(track, false);
            refresh();
        }
    }
    private synchronized void remove(AudioTrack track) {
        if (tracks.remove(track) == null) return;
        try { track.removeOnRoutingChangedListener(routing); }
        catch (RuntimeException error) { runtime.log("USB route listener removal failed", error); }
        refresh();
    }

    private static boolean usb(AudioDeviceInfo device) {
        return device.isSink() && (device.getType() == AudioDeviceInfo.TYPE_USB_DEVICE
                || device.getType() == AudioDeviceInfo.TYPE_USB_HEADSET
                || device.getType() == AudioDeviceInfo.TYPE_USB_ACCESSORY);
    }
    private List<AudioMixerAttributes> perfectFormats(AudioDeviceInfo device) {
        List<AudioMixerAttributes> formats = new ArrayList<>();
        for (AudioMixerAttributes attributes : manager.getSupportedMixerAttributes(device)) {
            if (attributes.getMixerBehavior() == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT) formats.add(attributes);
        }
        return formats;
    }
    static boolean matches(AudioFormat actual, AudioFormat supported) {
        return actual.getSampleRate() == supported.getSampleRate()
                && actual.getEncoding() == supported.getEncoding()
                && actual.getChannelMask() == supported.getChannelMask()
                && actual.getChannelIndexMask() == supported.getChannelIndexMask();
    }
    private AudioDeviceInfo destination(AudioTrack track) {
        AudioDeviceInfo routed = track.getRoutedDevice();
        if (routed != null) return routed;
        // Before play(), routing may not yet exist. Query the system's planned media route.
        List<AudioDeviceInfo> planned = manager.getAudioDevicesForAttributes(track.getAudioAttributes());
        return planned.size() == 1 ? planned.get(0) : null;
    }

    private synchronized void refresh() {
        if (closed || refreshing) return;
        refreshing = true;
        try {
            refreshState();
        } catch (RuntimeException error) {
            failed(error);
        } finally {
            refreshing = false;
        }
    }
    private void refreshState() {
        if (runtime.getApplication().checkSelfPermission(Manifest.permission.MODIFY_AUDIO_SETTINGS)
                != PackageManager.PERMISSION_GRANTED) {
            restore();
            status = new Status(false, "Apple Music 缺少修改音频设置权限");
            return;
        }
        List<AudioDeviceInfo> connected = new ArrayList<>();
        List<AudioDeviceInfo> supported = new ArrayList<>();
        for (AudioDeviceInfo device : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (!usb(device)) continue;
            connected.add(device);
            if (!perfectFormats(device).isEmpty()) supported.add(device);
        }
        if (connected.isEmpty()) {
            restore();
            status = new Status(false, "未连接 USB 音频设备，请接入小尾巴");
            return;
        }
        if (supported.isEmpty()) {
            restore();
            status = new Status(false, "系统未向已连接的 USB 设备提供 Bit-perfect 模式");
            return;
        }
        if (!enabled) {
            restore();
            status = new Status(true, "已检测到支持原样输出的 USB 设备，开启后点击确定");
            return;
        }
        AudioTrack current = null;
        AudioDeviceInfo device = null;
        for (Map.Entry<AudioTrack, Boolean> entry : tracks.entrySet()) {
            AudioTrack track = entry.getKey();
            if (!entry.getValue() && track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) continue;
            AudioDeviceInfo output = destination(track);
            if (output == null || !usb(output)) continue;
            if (current != null) {
                restore();
                status = new Status(true, "多个音频流同时播放，等待单路输出后申请原样输出");
                return;
            }
            current = track;
            device = output;
        }
        if (current == null) {
            restore();
            status = new Status(true, "已开启，等待 Apple Music 向 USB 设备播放音频");
            return;
        }
        List<AudioMixerAttributes> formats = perfectFormats(device);
        if (formats.isEmpty()) {
            restore();
            status = new Status(false, "当前 USB 输出设备未提供 Bit-perfect 模式");
            return;
        }
        AudioFormat actual = current.getFormat();
        AudioMixerAttributes matched = null;
        for (AudioMixerAttributes candidate : formats) {
            if (matches(actual, candidate.getFormat())) { matched = candidate; break; }
        }
        if (matched == null) {
            restore();
            status = new Status(true, "设备支持原样输出，但本次音频格式不匹配 · " + actual.getSampleRate() + " Hz");
            return;
        }
        AudioAttributes attributes = current.getAudioAttributes();
        if (applied == null || applied.device.getId() != device.getId()
                || !applied.attributes.equals(attributes) || !applied.desired.equals(matched)) {
            restore();
            AudioMixerAttributes previous = manager.getPreferredMixerAttributes(attributes, device);
            if (!manager.setPreferredMixerAttributes(attributes, device, matched)) {
                status = new Status(true, "系统拒绝本次 Bit-perfect 请求，当前使用系统默认输出");
                return;
            }
            applied = new Request(attributes, device, matched, previous);
        }
        AudioMixerAttributes preference = manager.getPreferredMixerAttributes(attributes, device);
        if (!matched.equals(preference)) {
            status = new Status(true, "原样输出请求已被系统或其他设置更改，等待重新播放");
            return;
        }
        AudioDeviceInfo routed = current.getRoutedDevice();
        String progress = routed != null && routed.getId() == device.getId()
                ? "系统已接受原样输出请求，USB 路由与输出格式已匹配"
                : "系统已接受原样输出请求，等待 USB 路由确认";
        status = new Status(true, progress + " · " + actual.getSampleRate() + " Hz");
    }

    private void restore() {
        if (applied == null) return;
        Request request = applied;
        boolean connected = false;
        for (AudioDeviceInfo device : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (device.getId() == request.device.getId()) connected = true;
        }
        if (!connected) {
            try { manager.clearPreferredMixerAttributes(request.attributes, request.device); }
            catch (RuntimeException error) { runtime.log("Disconnected USB preference cleanup", error); }
            applied = null;
            return;
        }
        AudioMixerAttributes current = manager.getPreferredMixerAttributes(request.attributes, request.device);
        if (request.desired.equals(current)) {
            boolean success = request.previous == null
                    ? manager.clearPreferredMixerAttributes(request.attributes, request.device)
                    : manager.setPreferredMixerAttributes(request.attributes, request.device, request.previous);
            if (!success) throw new IllegalStateException("Could not restore preferred USB mixer");
        }
        applied = null;
    }
    private void failed(RuntimeException error) {
        runtime.log("USB output request failed", error);
        status = new Status(false, "USB 输出检测或配置失败，详情见插件日志");
    }
    public synchronized void close() {
        if (closed) return;
        closed = true;
        for (PluginRegistration hook : hooks) hook.close();
        try { manager.unregisterAudioDeviceCallback(devices); }
        catch (RuntimeException error) { runtime.log("USB callback cleanup failed", error); }
        try { manager.removeOnPreferredMixerAttributesChangedListener(mixer); }
        catch (RuntimeException error) { runtime.log("USB mixer listener cleanup failed", error); }
        for (AudioTrack track : tracks.keySet()) {
            try { track.removeOnRoutingChangedListener(routing); }
            catch (RuntimeException error) { runtime.log("USB track cleanup failed", error); }
        }
        tracks.clear();
        try { restore(); }
        catch (RuntimeException error) { runtime.log("USB settings restoration failed", error); }
        main.removeCallbacksAndMessages(null);
    }
}
