package com.excent.audioenhancer;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioMixerAttributes;
import android.media.AudioRouting;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;

import dev.amenhancer.plugin.api.PluginCall;
import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginHook;
import dev.amenhancer.plugin.api.PluginObservation;
import dev.amenhancer.plugin.api.PluginObserver;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Android 14+ USB DAC bit-perfect mixer request with pre-creation hook and lossless Float PCM alignment. */
final class UsbOutput34 implements UsbOutput {
    private static final String[] STOP_METHODS = {"pause", "stop", "release"};
    private static final int MAX_REFRESH_PASSES = 4;

    private final PluginContext runtime;
    private final AudioManager manager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Executor mainExecutor = main::post;
    private final Observers observers;
    private final Object conversionLock = new Object();
    /** Media tracks seen by the play hook; true while play() is in flight. Weak so released tracks vanish. */
    private final Map<AudioTrack, Boolean> tracks = new WeakHashMap<>();
    /** Converted tracks currently open; write hooks stay alive until every converted track releases. */
    private final Map<AudioTrack, TrackConversion> conversions = new WeakHashMap<>();
    private final Map<AudioTrack.Builder, BuilderState> builders = new WeakHashMap<>();
    private final Set<AudioTrack> routed = Collections.newSetFromMap(new WeakHashMap<>());
    private final HookGroup playbackHooks = new HookGroup();
    private final HookGroup writeHooks = new HookGroup();
    private final ThreadLocal<Deque<PendingCreation>> pendingCreations = ThreadLocal.withInitial(ArrayDeque::new);
    private final ThreadLocal<PendingWrite> activeWrite = new ThreadLocal<>();
    private boolean enabled, closed, refreshing, dirty, mixerListening, hookFailed, writeHooksInstalled;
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

    private interface BuilderUpdater {
        void apply(BuilderState state, Object arg);
    }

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

    private static final class TrackConversion {
        final UsbPcmConverter.Mode mode;
        final int sourceEncoding;
        ByteBuffer scratch;

        TrackConversion(UsbPcmConverter.Mode mode, int sourceEncoding) {
            this.mode = mode;
            this.sourceEncoding = sourceEncoding;
        }
    }

    private static final class BuilderState {
        AudioAttributes attributes;
        AudioFormat format;
        int bufferSize = -1;
        int transferMode = AudioTrack.MODE_STREAM;
        boolean adjusting;
    }

    private static final class PendingCreation {
        static final PendingCreation EMPTY = new PendingCreation(null, 0);
        final UsbPcmConverter.Mode mode;
        final int sourceEncoding;

        PendingCreation(UsbPcmConverter.Mode mode, int sourceEncoding) {
            this.mode = mode;
            this.sourceEncoding = sourceEncoding;
        }
    }

    private static final class PendingWrite {
        final ByteBuffer src;
        final int origPos;
        final int requestedInput;
        final UsbPcmConverter.Mode mode;
        int depth;

        PendingWrite(ByteBuffer src, int origPos, int requestedInput, UsbPcmConverter.Mode mode) {
            this.src = src;
            this.origPos = origPos;
            this.requestedInput = requestedInput;
            this.mode = mode;
        }
    }

    private static final class PreparedTrack {
        final AudioFormat format;
        final int bufferSize;
        final UsbPcmConverter.Mode mode;
        final int sourceEncoding;

        PreparedTrack(AudioFormat format, int bufferSize, UsbPcmConverter.Mode mode, int sourceEncoding) {
            this.format = format;
            this.bufferSize = bufferSize;
            this.mode = mode;
            this.sourceEncoding = sourceEncoding;
        }
    }

    private static final class SelectedMixer {
        final AudioMixerAttributes mixer;
        final UsbPcmConverter.Mode mode;
        final int priority;

        SelectedMixer(AudioMixerAttributes mixer, UsbPcmConverter.Mode mode, int priority) {
            this.mixer = mixer;
            this.mode = mode;
            this.priority = priority;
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
            attachCreationHooks();
            playbackHooks.add(runtime.getHooks().observe(AudioTrack.class.getDeclaredMethod("play"), new PluginObserver() {
                @Override public void before(PluginObservation call) {
                    prepare((AudioTrack)call.getReceiver());
                }
                @Override public void after(PluginObservation call) {
                    played((AudioTrack)call.getReceiver());
                }
            }));
            for (String name : STOP_METHODS) {
                boolean release = name.equals("release");
                playbackHooks.add(runtime.getHooks().observe(AudioTrack.class.getDeclaredMethod(name), new PluginObserver() {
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

    private void observeBuilderSetter(String method, Class<?> argType, Class<?> expectedValue, BuilderUpdater updater)
            throws NoSuchMethodException {
        playbackHooks.add(runtime.getHooks().observe(
                AudioTrack.Builder.class.getDeclaredMethod(method, argType),
                new PluginObserver() {
                    @Override public void after(PluginObservation call) {
                        if (closed || !enabled || call.getThrowable() != null) return;
                        Object recv = call.getReceiver();
                        Object[] args = call.getArguments();
                        if (!(recv instanceof AudioTrack.Builder) || args == null || args.length < 1) return;
                        if (!expectedValue.isInstance(args[0])) return;
                        synchronized (conversionLock) {
                            BuilderState state = builderStateLocked((AudioTrack.Builder) recv);
                            if (!state.adjusting) updater.apply(state, args[0]);
                        }
                    }
                }));
    }

    private void finishCreatedTrack(Object created, Throwable error) {
        Deque<PendingCreation> deque = pendingCreations.get();
        PendingCreation pending = deque.pollFirst();
        if (deque.isEmpty()) pendingCreations.remove();
        if (pending == null || pending.mode == null || pending.mode == UsbPcmConverter.Mode.NONE) return;
        if (error != null) {
            runtime.log("USB converted AudioTrack creation failed", error);
            synchronized (this) {
                if (applied != null) {
                    rejected = new Request(applied.attributes, applied.device, applied.desired, null);
                    try { restore(); }
                    catch (RuntimeException restoreError) {
                        runtime.log("USB restore after creation failure failed", restoreError);
                    }
                    main.post(this::refresh);
                }
            }
            return;
        }
        if (created instanceof AudioTrack) {
            synchronized (conversionLock) {
                conversions.put((AudioTrack) created, new TrackConversion(pending.mode, pending.sourceEncoding));
            }
        }
    }

    private void attachCreationHooks() throws NoSuchMethodException {
        playbackHooks.add(runtime.getHooks().hook(
                AudioTrack.class.getDeclaredConstructor(
                        AudioAttributes.class, AudioFormat.class, int.class, int.class, int.class),
                false,
                new PluginHook() {
                    @Override public void before(PluginCall call) {
                        PendingCreation pending = PendingCreation.EMPTY;
                        try {
                            Object[] args = call.getArguments();
                            if (args != null && args.length >= 5
                                    && args[0] instanceof AudioAttributes
                                    && args[1] instanceof AudioFormat
                                    && args[2] instanceof Integer
                                    && args[3] instanceof Integer
                                    && (Integer) args[3] == AudioTrack.MODE_STREAM) {
                                PreparedTrack prep = prepareTrackCreation(
                                        (AudioAttributes) args[0],
                                        (AudioFormat) args[1],
                                        (Integer) args[2]);
                                if (prep != null) {
                                    pending = new PendingCreation(prep.mode, prep.sourceEncoding);
                                    if (prep.mode != UsbPcmConverter.Mode.NONE) {
                                        args[1] = prep.format;
                                        args[2] = prep.bufferSize;
                                    }
                                }
                            }
                        } finally {
                            pendingCreations.get().push(pending);
                        }
                    }

                    @Override public void after(PluginCall call) {
                        finishCreatedTrack(call.getReceiver(), call.getThrowable());
                    }
                }));

        observeBuilderSetter("setAudioAttributes", AudioAttributes.class, AudioAttributes.class,
                (state, arg) -> state.attributes = (AudioAttributes) arg);
        observeBuilderSetter("setAudioFormat", AudioFormat.class, AudioFormat.class,
                (state, arg) -> state.format = (AudioFormat) arg);
        observeBuilderSetter("setBufferSizeInBytes", int.class, Integer.class,
                (state, arg) -> state.bufferSize = (Integer) arg);
        observeBuilderSetter("setTransferMode", int.class, Integer.class,
                (state, arg) -> state.transferMode = (Integer) arg);

        playbackHooks.add(runtime.getHooks().hook(
                AudioTrack.Builder.class.getDeclaredMethod("build"),
                false,
                new PluginHook() {
                    @Override public void before(PluginCall call) {
                        PendingCreation pending = PendingCreation.EMPTY;
                        try {
                            Object recv = call.getReceiver();
                            if (!(recv instanceof AudioTrack.Builder)) return;
                            AudioTrack.Builder builder = (AudioTrack.Builder) recv;
                            AudioAttributes attrs;
                            AudioFormat fmt;
                            int bufSize;
                            int transferMode;
                            synchronized (conversionLock) {
                                BuilderState state = builders.get(builder);
                                if (state == null) return;
                                attrs = state.attributes;
                                fmt = state.format;
                                bufSize = state.bufferSize;
                                transferMode = state.transferMode;
                            }
                            if (transferMode != AudioTrack.MODE_STREAM || attrs == null || fmt == null) return;
                            PreparedTrack prep = prepareTrackCreation(attrs, fmt, Math.max(0, bufSize));
                            if (prep == null) return;
                            pending = new PendingCreation(prep.mode, prep.sourceEncoding);
                            if (prep.mode != UsbPcmConverter.Mode.NONE) {
                                synchronized (conversionLock) {
                                    builderStateLocked(builder).adjusting = true;
                                }
                                try {
                                    builder.setAudioFormat(prep.format);
                                    if (bufSize > 0 && prep.bufferSize > 0) {
                                        builder.setBufferSizeInBytes(prep.bufferSize);
                                    }
                                } finally {
                                    synchronized (conversionLock) {
                                        BuilderState state = builders.get(builder);
                                        if (state != null) state.adjusting = false;
                                    }
                                }
                            }
                        } finally {
                            pendingCreations.get().push(pending);
                        }
                    }

                    @Override public void after(PluginCall call) {
                        finishCreatedTrack(call.getResult(), call.getThrowable());
                    }
                }));
    }

    private BuilderState builderStateLocked(AudioTrack.Builder builder) {
        BuilderState state = builders.get(builder);
        if (state == null) {
            state = new BuilderState();
            builders.put(builder, state);
        }
        return state;
    }

    private boolean ensureWriteHooks() {
        if (writeHooksInstalled) return true;
        PluginHook writeHook = new PluginHook() {
            @Override public void before(PluginCall call) {
                if (closed) return;
                PendingWrite current = activeWrite.get();
                if (current != null) {
                    current.depth++;
                    return;
                }
                if (!(call.getReceiver() instanceof AudioTrack)) return;
                AudioTrack track = (AudioTrack) call.getReceiver();
                TrackConversion conv;
                synchronized (conversionLock) {
                    conv = conversions.get(track);
                }
                if (conv == null || conv.mode == UsbPcmConverter.Mode.NONE) return;
                Object[] args = call.getArguments();
                if (args == null || args.length < 2) return;
                if (!(args[0] instanceof ByteBuffer) || !(args[1] instanceof Integer)) return;
                ByteBuffer src = (ByteBuffer) args[0];
                int sizeInBytes = (Integer) args[1];
                if (sizeInBytes <= 0 || src.remaining() <= 0) return;

                int origPos = src.position();
                int requestedInput = Math.min(sizeInBytes, src.remaining());
                ByteBuffer converted;
                synchronized (conv) {
                    converted = UsbPcmConverter.convert(conv.mode, src, requestedInput, conv.scratch);
                    conv.scratch = converted;
                }
                activeWrite.set(new PendingWrite(src, origPos, requestedInput, conv.mode));
                args[0] = converted;
                args[1] = converted.remaining();
            }

            @Override public void after(PluginCall call) {
                PendingWrite pw = activeWrite.get();
                if (pw == null) return;
                if (pw.depth > 0) {
                    pw.depth--;
                    return;
                }
                activeWrite.remove();
                if (call.getThrowable() != null) return;
                Object res = call.getResult();
                if (!(res instanceof Integer)) return;
                int writtenOut = (Integer) res;
                if (writtenOut <= 0) return;
                int consumed = UsbPcmConverter.consumedInputBytes(pw.mode, writtenOut, pw.requestedInput);
                pw.src.position(Math.min(pw.src.limit(), pw.origPos + consumed));
                call.returnResult(consumed);
            }
        };
        try {
            writeHooks.add(runtime.getHooks().hook(
                    AudioTrack.class.getDeclaredMethod("write", ByteBuffer.class, int.class, int.class),
                    false, writeHook));
            writeHooks.add(runtime.getHooks().hook(
                    AudioTrack.class.getDeclaredMethod("write", ByteBuffer.class, int.class, int.class, long.class),
                    false, writeHook));
            // Keep release observed while converted tracks stay open after Bit-perfect is switched off mid-track.
            writeHooks.add(runtime.getHooks().observe(
                    AudioTrack.class.getDeclaredMethod("release"),
                    new PluginObserver() {
                        @Override public void after(PluginObservation call) {
                            if (closed || call.getThrowable() != null) return;
                            if (call.getReceiver() instanceof AudioTrack) {
                                releaseConversion((AudioTrack) call.getReceiver());
                            }
                        }
                    }));
            writeHooksInstalled = true;
            return true;
        } catch (Exception | LinkageError error) {
            runtime.log("USB write hooks unavailable", error);
            try { writeHooks.close(); }
            catch (RuntimeException cleanupError) { runtime.log("USB write hook cleanup failed", cleanupError); }
            writeHooksInstalled = false;
            return false;
        }
    }

    private void releaseConversion(AudioTrack track) {
        boolean becameEmpty;
        synchronized (conversionLock) {
            if (conversions.remove(track) == null) return;
            becameEmpty = conversions.isEmpty();
        }
        if (becameEmpty) main.post(this::maybeDetachWriteHooks);
    }

    private synchronized void maybeDetachWriteHooks() {
        if (closed || !writeHooksInstalled || enabled) return;
        synchronized (conversionLock) {
            if (!conversions.isEmpty()) return;
        }
        try { writeHooks.close(); }
        catch (RuntimeException error) { runtime.log("USB write hook cleanup failed", error); }
        writeHooksInstalled = false;
    }

    private void detach() {
        hookFailed = false;
        try { playbackHooks.close(); }
        catch (RuntimeException error) { runtime.log("USB hook cleanup failed", error); }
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
        synchronized (conversionLock) {
            builders.clear();
        }
        maybeDetachWriteHooks();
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

    private PreparedTrack prepareTrackCreation(AudioAttributes attributes, AudioFormat format, int bufferSize) {
        if (closed || !enabled) return null;
        if (attributes == null || format == null) return null;
        if (attributes.getUsage() != AudioAttributes.USAGE_MEDIA) return null;
        if (format.getSampleRate() <= 0 || format.getChannelCount() <= 0) return null;
        if (!UsbPcmConverter.isLinearPcm(format.getEncoding())) return null;
        if (runtime.getApplication().checkSelfPermission(Manifest.permission.MODIFY_AUDIO_SETTINGS)
                != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        synchronized (this) {
            if (closed || !enabled) return null;
            AudioDeviceInfo device = plannedUsbDevice(attributes);
            if (device == null) return null;
            SelectedMixer selected = selectBestMixerAttributes(device, format);
            if (selected == null) return null;
            if (!requestMixerAttributes(attributes, device, selected.mixer)) {
                main.post(this::refresh);
                return null;
            }
            if (selected.mode == UsbPcmConverter.Mode.NONE) {
                return new PreparedTrack(format, bufferSize, UsbPcmConverter.Mode.NONE, format.getEncoding());
            }
            if (!ensureWriteHooks()) return null;
            AudioFormat converted = new AudioFormat.Builder(format)
                    .setEncoding(selected.mode.outputEncoding)
                    .build();
            int minBytes = 0;
            if (format.getChannelMask() != AudioFormat.CHANNEL_INVALID && format.getChannelMask() != 0) {
                int reported = AudioTrack.getMinBufferSize(
                        format.getSampleRate(), format.getChannelMask(), selected.mode.outputEncoding);
                if (reported > 0) minBytes = reported;
            }
            int targetBuf = UsbPcmConverter.targetBufferSize(
                    selected.mode, bufferSize, format.getChannelCount(), minBytes);
            return new PreparedTrack(converted, targetBuf, selected.mode, format.getEncoding());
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
        if (released) releaseConversion(track);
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
    static boolean sameGeometry(AudioFormat actual, AudioFormat supported) {
        return actual.getSampleRate() == supported.getSampleRate()
                && actual.getChannelMask() == supported.getChannelMask()
                && actual.getChannelIndexMask() == supported.getChannelIndexMask();
    }
    static boolean matches(AudioFormat actual, AudioFormat supported) {
        return sameGeometry(actual, supported) && actual.getEncoding() == supported.getEncoding();
    }
    private SelectedMixer selectBestMixerAttributes(AudioDeviceInfo device, AudioFormat actual) {
        List<AudioMixerAttributes> formats = perfectFormats(device);
        if (formats.isEmpty()) return null;
        SelectedMixer best = null;
        for (AudioMixerAttributes candidate : formats) {
            AudioFormat supported = candidate.getFormat();
            if (!sameGeometry(actual, supported)) continue;
            int priority = UsbPcmConverter.conversionPriority(actual.getEncoding(), supported.getEncoding());
            if (priority < 0) continue;
            if (best == null || priority < best.priority) {
                best = new SelectedMixer(
                        candidate,
                        UsbPcmConverter.selectConversion(actual.getEncoding(), supported.getEncoding()),
                        priority);
                if (priority == 0) break;
            }
        }
        return best;
    }
    private AudioDeviceInfo plannedUsbDevice(AudioAttributes attributes) {
        List<AudioDeviceInfo> planned = manager.getAudioDevicesForAttributes(attributes);
        return planned.size() == 1 && usb(planned.get(0)) ? planned.get(0) : null;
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

    private boolean requestMixerAttributes(
            AudioAttributes attributes, AudioDeviceInfo device, AudioMixerAttributes matched) {
        if (applied != null && applied.same(attributes, device, matched)) {
            return true;
        }
        if (rejected != null && rejected.same(attributes, device, matched)) {
            restore();
            return false;
        }
        restore();
        rejected = null;
        AudioMixerAttributes previous = manager.getPreferredMixerAttributes(attributes, device);
        if (!manager.setPreferredMixerAttributes(attributes, device, matched)) {
            rejected = new Request(attributes, device, matched, null);
            return false;
        }
        applied = new Request(attributes, device, matched, previous);
        return true;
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
            SelectedMixer fallback = actual.getEncoding() == AudioFormat.ENCODING_PCM_FLOAT
                    ? selectBestMixerAttributes(device, actual) : null;
            if (fallback != null && rejected != null
                    && rejected.same(current.getAudioAttributes(), device, fallback.mixer)) {
                publish(true, "系统拒绝本次 Bit-perfect 请求，当前使用系统默认输出");
            } else if (fallback != null) {
                publish(true, "设备支持原样输出，当前音轨使用 Float PCM，切歌或重新播放后将尝试对齐 · "
                        + actual.getSampleRate() + " Hz");
            } else {
                publish(true, "设备支持原样输出，但本次音频格式不匹配 · " + actual.getSampleRate() + " Hz");
            }
            return;
        }
        AudioAttributes attributes = current.getAudioAttributes();
        if (!requestMixerAttributes(attributes, device, matched)) {
            publish(true, "系统拒绝本次 Bit-perfect 请求，当前使用系统默认输出");
            return;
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
        TrackConversion conv;
        synchronized (conversionLock) {
            conv = conversions.get(current);
        }
        String detail = conv != null
                ? " · " + actual.getSampleRate() + " Hz (" + UsbPcmConverter.encodingLabel(conv.mode.outputEncoding) + " 已对齐)"
                : " · " + actual.getSampleRate() + " Hz";
        publish(true, progress + detail);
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
            try { playbackHooks.close(); }
            catch (RuntimeException error) { runtime.log("USB hook cleanup failed", error); }
            try { writeHooks.close(); }
            catch (RuntimeException error) { runtime.log("USB write hook cleanup failed", error); }
            writeHooksInstalled = false;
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
            try { restore(); }
            catch (RuntimeException error) { runtime.log("USB settings restoration failed", error); }
            applied = null;
            tracks.clear();
            synchronized (conversionLock) {
                conversions.clear();
                builders.clear();
            }
            main.removeCallbacksAndMessages(null);
        }
        observers.close();
    }
}
