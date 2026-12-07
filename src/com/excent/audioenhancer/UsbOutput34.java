package com.excent.audioenhancer;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.*;
import android.os.Handler;
import android.os.Looper;
import dev.amenhancer.plugin.api.*;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Loaded only on Android 14+. All AudioManager requests are scoped to the host UID.
 *
 * <p>While the Bit-perfect switch is off only an AudioDeviceCallback is registered (for the status line);
 * AudioTrack hooks, routing listeners and the mixer listener exist only while it is on. The preferred
 * mixer is requested right before {@code AudioTrack.play()} so the stream opens on the bit-perfect mixer.
 */
final class UsbOutput34 implements UsbOutput {
    private static final String[] STOP_METHODS = {"pause", "stop", "release"};
    private static final int MAX_REFRESH_PASSES = 4;

    private final PluginContext runtime;
    private final AudioManager manager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Executor mainExecutor = main::post;
    private final Observers observers;
    /** Media tracks seen by the play hook; true while play() is in flight. Weak so released tracks vanish. */
    private final Map<AudioTrack, Boolean> tracks = new WeakHashMap<>();
    private final Set<AudioTrack> routed = Collections.newSetFromMap(new WeakHashMap<>());
    private final List<PluginRegistration> hooks = new ArrayList<>();
    private boolean enabled, closed, refreshing, dirty, mixerListening, hookFailed;
    /** Our live request, with the preference that existed before it so it can be put back. */
    private Request applied;
    /** Last request the system refused; not retried until device, attributes or format change. */
    private Request rejected;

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
        boolean same(AudioAttributes attributes, AudioDeviceInfo device, AudioMixerAttributes desired) {
            return this.device.getId() == device.getId()
                    && this.attributes.equals(attributes) && this.desired.equals(desired);
        }
    }

    UsbOutput34(PluginContext runtime) throws Exception {
        this.runtime = runtime;
        manager = (AudioManager)runtime.getApplication().getSystemService(Context.AUDIO_SERVICE);
        if (manager == null) throw new IllegalStateException("Audio service unavailable");
        observers = new Observers(runtime, new Status(false, "正在检测 USB 音频设备"));
        try {
            manager.registerAudioDeviceCallback(devices, main);
            refresh();
        } catch (Exception | LinkageError error) {
            close();
            throw error;
        }
    }

    @Override public Status status() { return observers.current(); }
    @Override public AutoCloseable observe(Consumer<Status> observer) { return observers.add(observer); }

    @Override public synchronized void setEnabled(boolean value) {
        if (closed) return;
        // Turning on again after a failed hook installation retries it.
        if (enabled == value && !(value && hookFailed)) return;
        if (!value) restore();
        enabled = value;
        if (value) attach();
        else detach();
        refresh();
        if (value && hookFailed) throw new IllegalStateException("USB 播放监听未能启用");
    }

    private void attach() {
        detach();
        try {
            hooks.add(runtime.getHooks().observe(AudioTrack.class.getDeclaredMethod("play"), new PluginObserver() {
                @Override public void before(PluginObservation call) {
                    prepare((AudioTrack)call.getReceiver());
                }
                @Override public void after(PluginObservation call) {
                    played((AudioTrack)call.getReceiver());
                }
            }));
            for (String name : STOP_METHODS) {
                boolean release = name.equals("release");
                hooks.add(runtime.getHooks().observe(AudioTrack.class.getDeclaredMethod(name), new PluginObserver() {
                    @Override public void after(PluginObservation call) {
                        if (call.getThrowable() == null) stopped((AudioTrack)call.getReceiver(), release);
                    }
                }));
            }
            manager.addOnPreferredMixerAttributesChangedListener(mainExecutor, mixer);
            mixerListening = true;
            // Tracks known from an earlier "on" period may already be playing again.
            for (AudioTrack track : tracks.keySet()) listen(track);
        } catch (Exception | LinkageError error) {
            runtime.log("USB playback hooks unavailable", error);
            detach();
            hookFailed = true;
        }
    }

    private void detach() {
        hookFailed = false;
        for (PluginRegistration hook : hooks) {
            try { hook.close(); }
            catch (RuntimeException error) { runtime.log("USB hook cleanup failed", error); }
        }
        hooks.clear();
        if (mixerListening) {
            mixerListening = false;
            try { manager.removeOnPreferredMixerAttributesChangedListener(mixer); }
            catch (RuntimeException error) { runtime.log("USB mixer listener cleanup failed", error); }
        }
        for (AudioTrack track : routed) {
            try { track.removeOnRoutingChangedListener(routing); }
            catch (RuntimeException error) { runtime.log("USB route listener removal failed", error); }
        }
        routed.clear();
        // A play() that was in flight when the hooks went away may never report back.
        for (Map.Entry<AudioTrack, Boolean> entry : tracks.entrySet()) entry.setValue(false);
    }

    private void listen(AudioTrack track) {
        if (!routed.add(track)) return;
        try {
            track.addOnRoutingChangedListener(routing, main);
        } catch (RuntimeException error) {
            routed.remove(track);
            runtime.log("USB route listener registration failed", error);
        }
    }

    private synchronized void prepare(AudioTrack track) {
        if (closed || !enabled) return;
        try {
            if (track.getAudioAttributes().getUsage() != AudioAttributes.USAGE_MEDIA) return;
            tracks.put(track, true); // The play call is about to start this stream.
            listen(track);
            refresh();
        } catch (RuntimeException error) {
            failed(error);
        }
    }
    private synchronized void played(AudioTrack track) {
        if (closed || !tracks.containsKey(track)) return;
        tracks.put(track, false); // From here the real play state decides.
        refresh();
    }
    private synchronized void stopped(AudioTrack track, boolean released) {
        if (closed || !tracks.containsKey(track)) return;
        if (released) {
            tracks.remove(track);
            if (routed.remove(track)) {
                try { track.removeOnRoutingChangedListener(routing); }
                catch (RuntimeException error) { runtime.log("USB route listener removal failed", error); }
            }
        } else {
            tracks.put(track, false);
        }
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
    private boolean connected(int id) {
        for (AudioDeviceInfo device : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (device.getId() == id) return true;
        }
        return false;
    }

    private synchronized void refresh() {
        if (closed) return;
        if (refreshing) { // Re-entrant callback: run one more pass instead of dropping it.
            dirty = true;
            return;
        }
        refreshing = true;
        try {
            int passes = 0;
            do {
                dirty = false;
                try {
                    refreshState();
                } catch (RuntimeException error) {
                    failed(error);
                }
            } while (dirty && !closed && ++passes < MAX_REFRESH_PASSES);
        } finally {
            refreshing = false;
        }
    }
    private void publish(boolean supported, String message) {
        observers.publish(new Status(supported, message));
    }
    private void refreshState() {
        if (runtime.getApplication().checkSelfPermission(Manifest.permission.MODIFY_AUDIO_SETTINGS)
                != PackageManager.PERMISSION_GRANTED) {
            restore();
            publish(false, "Apple Music 缺少修改音频设置权限");
            return;
        }
        boolean anyUsb = false, anyPerfect = false;
        for (AudioDeviceInfo device : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (!usb(device)) continue;
            anyUsb = true;
            if (!perfectFormats(device).isEmpty()) anyPerfect = true;
        }
        if (!anyUsb) {
            restore();
            publish(false, "未连接 USB 音频设备，请接入小尾巴");
            return;
        }
        if (!anyPerfect) {
            restore();
            publish(false, "系统未向已连接的 USB 设备提供 Bit-perfect 模式");
            return;
        }
        if (!enabled) {
            restore();
            rejected = null;
            publish(true, "已检测到支持 Bit-perfect 的 USB 设备，开启后将在播放时申请原样输出");
            return;
        }
        if (hookFailed) {
            restore();
            publish(true, "无法监听 Apple Music 播放，Bit-perfect 未生效，详情见插件日志");
            return;
        }
        AudioTrack current = null;
        AudioDeviceInfo device = null;
        for (Map.Entry<AudioTrack, Boolean> entry : tracks.entrySet()) {
            AudioTrack track = entry.getKey();
            AudioDeviceInfo output;
            try {
                if (!entry.getValue() && track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) continue;
                output = destination(track);
            } catch (RuntimeException error) {
                continue; // Released or otherwise unusable track.
            }
            if (output == null || !usb(output)) continue;
            if (current != null) {
                restore();
                publish(true, "多个音频流同时播放，等待单路输出后申请原样输出");
                return;
            }
            current = track;
            device = output;
        }
        if (current == null) {
            restore();
            rejected = null;
            publish(true, "已开启，将在 Apple Music 下次开始播放时申请原样输出");
            return;
        }
        List<AudioMixerAttributes> formats = perfectFormats(device);
        if (formats.isEmpty()) {
            restore();
            publish(false, "当前 USB 输出设备未提供 Bit-perfect 模式");
            return;
        }
        AudioFormat actual = current.getFormat();
        AudioMixerAttributes matched = null;
        for (AudioMixerAttributes candidate : formats) {
            if (matches(actual, candidate.getFormat())) { matched = candidate; break; }
        }
        if (matched == null) {
            restore();
            publish(true, "设备支持原样输出，但本次音频格式不匹配 · " + actual.getSampleRate() + " Hz");
            return;
        }
        AudioAttributes attributes = current.getAudioAttributes();
        if (applied == null || !applied.same(attributes, device, matched)) {
            if (rejected != null && rejected.same(attributes, device, matched)) {
                restore();
                publish(true, "系统拒绝本次 Bit-perfect 请求，当前使用系统默认输出");
                return;
            }
            restore();
            rejected = null;
            AudioMixerAttributes previous = manager.getPreferredMixerAttributes(attributes, device);
            if (!manager.setPreferredMixerAttributes(attributes, device, matched)) {
                rejected = new Request(attributes, device, matched, null);
                publish(true, "系统拒绝本次 Bit-perfect 请求，当前使用系统默认输出");
                return;
            }
            applied = new Request(attributes, device, matched, previous);
        }
        AudioMixerAttributes preference = manager.getPreferredMixerAttributes(attributes, device);
        if (!matched.equals(preference)) {
            // Someone else changed it; do not fight back, and restore() will leave theirs alone.
            publish(true, "原样输出请求已被系统或其他设置更改，等待重新播放");
            return;
        }
        AudioDeviceInfo route = current.getRoutedDevice();
        String progress = route != null && route.getId() == device.getId()
                ? "系统已接受原样输出请求，USB 路由与输出格式已匹配"
                : "系统已接受原样输出请求，等待 USB 路由确认";
        publish(true, progress + " · " + actual.getSampleRate() + " Hz");
    }

    /**
     * Withdraws our request. The earlier preference is put back only while ours is still the active one,
     * so a value another plugin set afterwards is never overwritten.
     */
    private void restore() {
        Request request = applied;
        if (request == null) return;
        boolean present = connected(request.device.getId());
        try {
            AudioMixerAttributes current = manager.getPreferredMixerAttributes(request.attributes, request.device);
            if (request.desired.equals(current)) {
                boolean success = request.previous == null
                        ? manager.clearPreferredMixerAttributes(request.attributes, request.device)
                        : manager.setPreferredMixerAttributes(request.attributes, request.device, request.previous);
                if (!success) throw new IllegalStateException("Could not restore preferred USB mixer");
            }
        } catch (RuntimeException error) {
            if (present) throw error; // Keep the record and retry on the next refresh.
            runtime.log("Disconnected USB preference cleanup skipped", error);
        }
        applied = null;
    }
    private void failed(RuntimeException error) {
        runtime.log("USB output request failed", error);
        publish(false, "USB 输出检测或配置失败，详情见插件日志");
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            detach();
            try { manager.unregisterAudioDeviceCallback(devices); }
            catch (RuntimeException error) { runtime.log("USB callback cleanup failed", error); }
            try { restore(); }
            catch (RuntimeException error) { runtime.log("USB settings restoration failed", error); }
            applied = null;
            tracks.clear();
            main.removeCallbacksAndMessages(null);
        }
        observers.close();
    }
}
