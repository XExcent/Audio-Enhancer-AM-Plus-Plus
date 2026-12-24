package com.excent.audioenhancer;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import dev.amenhancer.plugin.api.PluginContext;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/** Process-local handshake with SpatialEnhancer. No plugin classes cross the loader boundary. */
final class SpatialBadgeBridge implements AutoCloseable {
    static final String PREFS_NAME = "ampp_spatial_badge_bridge_v1";
    static final int PROTOCOL_VERSION = 1;
    static final String AE_VERSION = "ae_version", AE_PID = "ae_pid", AE_ACTIVE = "ae_active", AE_SEQ = "ae_seq";
    static final String SE_VERSION = "se_version", SE_PID = "se_pid", SE_ACTIVE = "se_active";
    static final String SE_CODEC = "se_codec", SE_SAMPLE_RATE = "se_sample_rate", SE_ENGINE = "se_engine";
    static final String SE_SOURCE_NOTE = "se_source_note", SE_SEQ = "se_seq";

    interface Backend {
        Map<String, ?> snapshot();
        void writeAeState(int version, int pid, boolean active, long seq);
        AutoCloseable registerListener(Consumer<String> listener);
    }

    static final class ExternalBadgeState {
        static final ExternalBadgeState INACTIVE = new ExternalBadgeState(false, "", 0, "", "");
        final boolean active;
        final String codec, engine, sourceNote;
        final int sampleRateHz;

        private ExternalBadgeState(boolean active, String codec, int rate, String engine, String note) {
            this.active = active;
            this.codec = codec;
            this.sampleRateHz = rate;
            this.engine = engine;
            this.sourceNote = note;
        }

        private static String text(Object value, String fallback) {
            return value instanceof String s && !s.trim().isEmpty() ? s : fallback;
        }

        static ExternalBadgeState read(Map<String, ?> values, int pid) {
            if (pid <= 0 || !Integer.valueOf(PROTOCOL_VERSION).equals(values.get(SE_VERSION))
                    || !Integer.valueOf(pid).equals(values.get(SE_PID))
                    || !Boolean.TRUE.equals(values.get(SE_ACTIVE))) return INACTIVE;
            String engine = text(values.get(SE_ENGINE), "");
            return new ExternalBadgeState(true, text(values.get(SE_CODEC), "Dolby Atmos"),
                    values.get(SE_SAMPLE_RATE) instanceof Integer rate && rate > 0 ? rate : 48000,
                    engine, text(values.get(SE_SOURCE_NOTE),
                            engine.isEmpty() ? "SpatialEnhancer" : "SpatialEnhancer · " + engine));
        }

        MenuRenderedFormat toRenderedFormat(long playbackQueueId) {
            if (!active) return MenuRenderedFormat.inactive();
            return new MenuRenderedFormat(MenuQualityTier.ATMOS, codec, sampleRateHz, 0, 0,
                    "Dolby Atmos", null, sourceNote, playbackQueueId, true);
        }

        // se_seq signals a publication, not a change in what the player should display.
        @Override public boolean equals(Object other) {
            return other instanceof ExternalBadgeState s && s.active == active && s.sampleRateHz == sampleRateHz
                    && codec.equals(s.codec) && engine.equals(s.engine) && sourceNote.equals(s.sourceNote);
        }

        @Override public int hashCode() {
            return Objects.hash(active, codec, sampleRateHz, engine, sourceNote);
        }
    }

    private final Backend backend;
    private final IntSupplier pidSupplier;
    private final Consumer<ExternalBadgeState> onChange;
    private AutoCloseable subscription;
    private ExternalBadgeState last = ExternalBadgeState.INACTIVE;
    private int pid;
    private long seq;
    private boolean closed;

    SpatialBadgeBridge(PluginContext runtime, Consumer<ExternalBadgeState> listener) {
        this(open(runtime), () -> android.os.Process.myPid(), listener);
    }

    SpatialBadgeBridge(Backend backend, IntSupplier pidSupplier, Consumer<ExternalBadgeState> listener) {
        this.backend = backend;
        this.pidSupplier = pidSupplier;
        this.onChange = listener;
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

    synchronized void start() {
        if (closed || subscription != null || backend == null) return;
        try {
            pid = pidSupplier.getAsInt();
            if (pid <= 0) return;
            if (backend.snapshot().get(AE_SEQ) instanceof Long previous) seq = previous;
            subscription = backend.registerListener(key -> {
                if (key == null || key.startsWith("se_")) refresh();
            });
            backend.writeAeState(PROTOCOL_VERSION, pid, true, ++seq);
        } catch (Exception | LinkageError unavailable) {
            close();
            return;
        }
        refresh();
    }

    synchronized ExternalBadgeState currentState() {
        if (closed || subscription == null) return ExternalBadgeState.INACTIVE;
        try {
            // getAll() gives a consistent copy of a single multi-key apply().
            return ExternalBadgeState.read(backend.snapshot(), pid);
        } catch (Exception | LinkageError unavailable) {
            return ExternalBadgeState.INACTIVE;
        }
    }

    private void refresh() {
        ExternalBadgeState next;
        synchronized (this) {
            if (closed) return;
            next = currentState();
            if (next.equals(last)) return;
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
        try { backend.writeAeState(PROTOCOL_VERSION, pid, false, ++seq); }
        catch (Exception | LinkageError ignored) {}
    }

    private static final class AndroidPrefsBackend implements Backend {
        private final SharedPreferences prefs;
        AndroidPrefsBackend(SharedPreferences prefs) { this.prefs = prefs; }

        @Override public Map<String, ?> snapshot() { return prefs.getAll(); }

        @Override public void writeAeState(int version, int pid, boolean active, long seq) {
            prefs.edit().putInt(AE_VERSION, version).putInt(AE_PID, pid)
                    .putBoolean(AE_ACTIVE, active).putLong(AE_SEQ, seq).apply();
        }

        @Override public AutoCloseable registerListener(Consumer<String> listener) {
            SharedPreferences.OnSharedPreferenceChangeListener strong = (store, key) -> listener.accept(key);
            prefs.registerOnSharedPreferenceChangeListener(strong);
            // SharedPreferences holds listeners weakly. The live subscription owns this reference.
            return () -> prefs.unregisterOnSharedPreferenceChangeListener(strong);
        }
    }
}
