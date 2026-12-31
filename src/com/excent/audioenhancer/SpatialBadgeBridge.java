package com.excent.audioenhancer;
import com.excent.audioenhancer.coordinator.SpatialStartReducer.Plans;
import com.excent.audioenhancer.coordinator.SpatialStartReducer;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import dev.amenhancer.plugin.api.PluginContext;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicLong;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/** Process-local handshake with SpatialEnhancer. No plugin classes cross the loader boundary. */
final class SpatialBadgeBridge implements AutoCloseable {
    static final String PREFS_NAME = "ampp_spatial_badge_bridge_v1";
    static final int PROTOCOL_VERSION = 2;
    static final String AE_VERSION = "ae_version", AE_PID = "ae_pid", AE_ACTIVE = "ae_active", AE_SEQ = "ae_seq";
    static final String SE_VERSION = "se_version", SE_PID = "se_pid", SE_ACTIVE = "se_active";
    static final String SE_CODEC = "se_codec", SE_SAMPLE_RATE = "se_sample_rate", SE_ENGINE = "se_engine";
    static final String SE_SOURCE_NOTE = "se_source_note", SE_SEQ = "se_seq";

    interface Backend {
        Map<String, ?> snapshot();
        void writeAeState(Map<String, Object> values);
        AutoCloseable registerListener(Consumer<String> listener);
    }

    // Wire strings must survive shrinking in both plugin ClassLoaders.
    static final String PREFER = "AUTO_PREFER", DEFER = "AUTO_DEFER", FOLLOW = "FOLLOW_NATIVE",
            ATMOS = "MANUAL_ATMOS", STEREO = "MANUAL_STEREO", BYPASS = "NATIVE_BYPASS", SING = "SING_BLOCKED";

    static final class AeOutboundState {
        final Map<String, Object> values;
        final Plans plans;
        final String policy, trackId;
        final long queueId, cmdSeq;
        final boolean usbExclusive;

        AeOutboundState(boolean quality, boolean menu, boolean sing, boolean usb, boolean toast,
                        long sessionId, PlaybackSession.Item item, String policy, long cmdSeq) {
            this(quality, menu, sing, usb, toast, sessionId, item, policy, cmdSeq, Plans.EMPTY);
        }

        AeOutboundState(boolean quality, boolean menu, boolean sing, boolean usb, boolean toast,
                        long sessionId, PlaybackSession.Item item, String policy, long cmdSeq, Plans plans) {
            this.plans = plans;
            this.policy = sing ? SING : policy;
            this.cmdSeq = cmdSeq;
            usbExclusive = usb;
            queueId = item == null ? -1L : item.queueId;
            trackId = item != null && item.storeId.matches("[0-9]+") ? item.storeId : "";
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("ae_quality_enabled", quality);
            map.put("ae_menu_enabled", menu);
            map.put("ae_sing_active", sing);
            map.put("ae_usb_exclusive", usb);
            map.put("ae_toast_enabled", toast);
            map.put("ae_session_id", item == null ? 0L : sessionId);
            map.put("ae_queue_id", queueId);
            map.put("ae_track_id", trackId);
            map.put("ae_downloaded", item != null && item.downloaded);
            map.put("ae_policy", this.policy);
            map.put("ae_cmd_seq", cmdSeq);
            // Null removes the optional version in the same edit when only v2 can authorize playback.
            boolean fallback = FOLLOW.equals(this.policy) || plans.commit().isEmpty() &&
                    (PREFER.equals(this.policy) || ATMOS.equals(this.policy));
            map.put("ae_start_version", fallback ? null : 1);
            // SE yields its capability AND variant hooks together. AE only owns selection.
            map.put("ae_owns_variants", false);
            map.put("ae_prepare_plan", fallback ? "" : plans.prepare());
            map.put("ae_commit_plan", fallback ? "" : plans.commit());
            values = Collections.unmodifiableMap(map);
        }

        static AeOutboundState idle(long cmdSeq) {
            return new AeOutboundState(false, false, false, false, false, 0, null, FOLLOW, cmdSeq);
        }
    }

    private static long number(Object value) { return value instanceof Long l ? l : 0L; }

    static final class ExternalSpatialState {
        static final ExternalSpatialState INACTIVE = new ExternalSpatialState(Collections.emptyMap(), 0);
        final int version, sampleRateHz, probeBitrate;
        final boolean active, ready, canTakeover, usbSpatialEnabled;
        final String codec, engine, sourceNote, nativeDolby, unavailableReason, probeTrackId,
                probeStatus, phase, activeTrackId, error;
        final long ackCmdSeq, seq;

        private ExternalSpatialState(Map<String, ?> v, int version) {
            this.version = version;
            active = Boolean.TRUE.equals(v.get(SE_ACTIVE));
            codec = text(v.get(SE_CODEC), "Dolby Atmos");
            sampleRateHz = v.get(SE_SAMPLE_RATE) instanceof Integer hz && hz > 0 ? hz : 48000;
            engine = text(v.get(SE_ENGINE), "");
            sourceNote = text(v.get(SE_SOURCE_NOTE), engine.isEmpty() ? "SpatialEnhancer" : "SpatialEnhancer · " + engine);
            seq = number(v.get(SE_SEQ));
            if (version < 2) v = Collections.emptyMap();
            usbSpatialEnabled = Boolean.TRUE.equals(v.get("se_usb_spatial_enabled"));
            ready = Boolean.TRUE.equals(v.get("se_ready"));
            canTakeover = Boolean.TRUE.equals(v.get("se_can_takeover"));
            nativeDolby = text(v.get("se_native_dolby"), "UNKNOWN");
            unavailableReason = text(v.get("se_unavailable_reason"), "");
            probeTrackId = text(v.get("se_probe_track_id"), "");
            probeStatus = text(v.get("se_probe_status"), "UNKNOWN");
            probeBitrate = v.get("se_probe_bitrate") instanceof Integer bps && bps > 0 ? bps : 0;
            phase = text(v.get("se_phase"), "IDLE");
            activeTrackId = text(v.get("se_active_track_id"), "");
            error = text(v.get("se_error"), "");
            ackCmdSeq = number(v.get("se_ack_cmd_seq"));
        }

        private static String text(Object value, String fallback) {
            return value instanceof String s && !s.trim().isEmpty() ? s : fallback;
        }

        static ExternalSpatialState read(Map<String, ?> values, int pid) {
            if (pid <= 0 || !Integer.valueOf(pid).equals(values.get(SE_PID))
                    || !(values.get(SE_VERSION) instanceof Integer version)
                    || !(version == 2 || version == 1 && Boolean.TRUE.equals(values.get(SE_ACTIVE)))) return INACTIVE;
            return new ExternalSpatialState(values, version);
        }

        boolean activeFor(String track) {
            return active && (version == 1 || !track.isEmpty() && activeTrackId.equals(track));
        }

        boolean probed(String track, String status) {
            return !track.isEmpty() && probeTrackId.equals(track) && probeStatus.equals(status);
        }

        MenuRenderedFormat toRenderedFormat(long playbackQueueId) {
            if (!active) return MenuRenderedFormat.inactive();
            return new MenuRenderedFormat(MenuQualityTier.ATMOS, codec, sampleRateHz, 0, 0,
                    "Dolby Atmos", null, sourceNote, playbackQueueId, true);
        }

        // se_seq alone has no effect on presentation or policy.
        @Override public boolean equals(Object other) {
            return other instanceof ExternalSpatialState s && version == s.version && active == s.active
                    && ready == s.ready && usbSpatialEnabled == s.usbSpatialEnabled && canTakeover == s.canTakeover && sampleRateHz == s.sampleRateHz
                    && probeBitrate == s.probeBitrate && ackCmdSeq == s.ackCmdSeq && codec.equals(s.codec)
                    && engine.equals(s.engine) && sourceNote.equals(s.sourceNote) && nativeDolby.equals(s.nativeDolby)
                    && unavailableReason.equals(s.unavailableReason) && probeTrackId.equals(s.probeTrackId)
                    && probeStatus.equals(s.probeStatus) && phase.equals(s.phase)
                    && activeTrackId.equals(s.activeTrackId) && error.equals(s.error);
        }

        @Override public int hashCode() {
            return Objects.hash(version, active, ready, usbSpatialEnabled, canTakeover, sampleRateHz, probeBitrate, ackCmdSeq,
                    codec, engine, sourceNote, nativeDolby, unavailableReason, probeTrackId, probeStatus,
                    phase, activeTrackId, error);
        }
    }

    record Receipts(long seq, String buffered, String ready) {
        static final Receipts NONE = new Receipts(0, "", "");
        static Receipts read(Map<String, ?> packet, ExternalSpatialState se, Plans plans) {
            if (se.version != 2 || se.seq <= 0 || !Integer.valueOf(1).equals(packet.get("se_start_version"))
                    || number(packet.get("se_start_seq")) != se.seq) return NONE;
            return new Receipts(se.seq,
                    se.ready && plans.prepare().equals(packet.get("se_buffered_plan")) ? plans.prepare() : "",
                    se.active && plans.commit().equals(packet.get("se_ready_plan")) ? plans.commit() : "");
        }
    }
    private Receipts receipts = Receipts.NONE;
    private final Backend backend;
    private final Consumer<String> trace;

    synchronized Plans plans(SpatialStartReducer.Facts facts) {
        return SpatialStartReducer.plan(outbound == null ? Plans.EMPTY : outbound.plans, facts, nextSequence());
    }

    private long nextSequence() { return seq <= 0 || seq == Long.MAX_VALUE ? 1 : seq + 1; }
    private void log(String stage) {
        try { trace.accept("SE start " + stage + " tNs=" + System.nanoTime() + " seq=" + seq); }
        catch (RuntimeException | LinkageError ignored) {}
    }
    private final IntSupplier pidSupplier;
    private final Consumer<ExternalSpatialState> onChange;
    private AutoCloseable subscription;
    private ExternalSpatialState last = ExternalSpatialState.INACTIVE;
    private int pid;
    private long seq;
    final AtomicLong commands = new AtomicLong();
    private AeOutboundState outbound;
    private boolean closed;

    SpatialBadgeBridge(PluginContext runtime, Consumer<ExternalSpatialState> listener) {
        this(open(runtime), () -> android.os.Process.myPid(), listener, line -> runtime.log(line, null));
    }

    SpatialBadgeBridge(Backend backend, IntSupplier pidSupplier, Consumer<ExternalSpatialState> listener) {
        this(backend, pidSupplier, listener, ignored -> {});
    }

    SpatialBadgeBridge(Backend backend, IntSupplier pidSupplier, Consumer<ExternalSpatialState> listener,
                       Consumer<String> trace) {
        this.trace = trace;
        this.backend = backend;
        this.pidSupplier = pidSupplier;
        this.onChange = listener;
        if (backend != null) {
            try {
                Map<String, ?> saved = backend.snapshot();
                seq = number(saved.get(AE_SEQ));
                commands.set(Math.max(number(saved.get("ae_cmd_seq")), number(saved.get("se_ack_cmd_seq"))));
            } catch (Exception | LinkageError ignored) {}
        }
    }

    private static Backend open(PluginContext runtime) {
        try {
            Application app = runtime.getApplication();
            if (app == null) return null;
            SharedPreferences prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            return prefs == null ? null : new AndroidPrefsBackend(prefs);
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    void start() { start(AeOutboundState.idle(commands.get())); }

    synchronized void start(AeOutboundState initial) {
        if (closed || subscription != null || backend == null) return;
        try {
            pid = pidSupplier.getAsInt();
            if (pid <= 0) return;
            subscription = backend.registerListener(key -> {
                if (key == null || key.startsWith("se_")) refresh();
            });
            write(initial, true);
        } catch (Exception | LinkageError unavailable) {
            close();
            return;
        }
        refresh();
    }

    synchronized void publishAeState(AeOutboundState state) {
        if (closed || subscription == null || outbound != null &&
                (outbound.values.equals(state.values) || state.cmdSeq < outbound.cmdSeq)) return;
        try { write(state, true); } catch (Exception | LinkageError ignored) {}
    }

    private void write(AeOutboundState state, boolean active) {
        Map<String, Object> fields = new LinkedHashMap<>(state.values);
        fields.put(AE_VERSION, PROTOCOL_VERSION);
        fields.put(AE_PID, pid);
        fields.put(AE_ACTIVE, active);
        seq = nextSequence();
        fields.put(AE_SEQ, seq);
        fields.put("ae_start_seq", seq);
        if (!active) fields.put("ae_start_version", 1);
        AeOutboundState previous = outbound;
        outbound = state; // apply() may synchronously provoke a reply.
        try {
            backend.writeAeState(fields);
            if (outbound != state) return;
            Plans prior = previous == null ? Plans.EMPTY : previous.plans;
            if (!prior.prepare().equals(state.plans.prepare()))
                log(state.plans.prepare().isEmpty() ? "cancel" : "prepare");
            if (!prior.commit().equals(state.plans.commit()))
                log(state.plans.commit().isEmpty() ? "revoke" : "commit");
        } catch (RuntimeException | LinkageError failed) {
            if (outbound == state) outbound = previous;
            throw failed;
        }
    }

    synchronized ExternalSpatialState currentState() {
        if (closed || subscription == null) return ExternalSpatialState.INACTIVE;
        try {
            // getAll() gives a consistent copy of a single multi-key apply().
            Map<String, ?> packet = backend.snapshot();
            ExternalSpatialState se = ExternalSpatialState.read(packet, pid);
            Receipts ack = Receipts.read(packet, se, outbound == null ? Plans.EMPTY : outbound.plans);
            if (ack.seq > receipts.seq) {
                Receipts prior = receipts;
                receipts = ack;
                if (!ack.buffered.isEmpty() && !ack.buffered.equals(prior.buffered)) log("buffered");
                if (!ack.ready.isEmpty() && !ack.ready.equals(prior.ready)) log("ready");
            }
            return se;
        } catch (Exception | LinkageError unavailable) {
            return ExternalSpatialState.INACTIVE;
        }
    }

    private void refresh() {
        ExternalSpatialState next;
        synchronized (this) {
            if (closed) return;
            next = currentState();
            if (next.equals(last)) return;
            if (next.active != last.active) log(next.active ? "active" : "native");
            last = next;
        }
        onChange.accept(next);
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        if (subscription == null) return;
        try { subscription.close(); } catch (Exception | LinkageError ignored) {}
        subscription = null;
        try { write(AeOutboundState.idle(outbound == null ? commands.get() : outbound.cmdSeq), false); }
        catch (Exception | LinkageError ignored) {}
    }

    private static final class AndroidPrefsBackend implements Backend {
        private final SharedPreferences prefs;
        AndroidPrefsBackend(SharedPreferences prefs) { this.prefs = prefs; }

        @Override public Map<String, ?> snapshot() { return prefs.getAll(); }

        @Override public void writeAeState(Map<String, Object> values) {
            SharedPreferences.Editor editor = prefs.edit();
            for (Map.Entry<String, Object> entry : values.entrySet()) {
                String key = entry.getKey();
                Object value = entry.getValue();
                if (value instanceof Integer i) editor.putInt(key, i);
                else if (value instanceof Long l) editor.putLong(key, l);
                else if (value instanceof Boolean b) editor.putBoolean(key, b);
                else editor.putString(key, (String) value);
            }
            editor.apply();
        }

        @Override public AutoCloseable registerListener(Consumer<String> listener) {
            SharedPreferences.OnSharedPreferenceChangeListener strong = (store, key) -> listener.accept(key);
            prefs.registerOnSharedPreferenceChangeListener(strong);
            // SharedPreferences holds listeners weakly. The live subscription owns this reference.
            return () -> prefs.unregisterOnSharedPreferenceChangeListener(strong);
        }
    }
}
