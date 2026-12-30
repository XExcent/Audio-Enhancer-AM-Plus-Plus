package com.excent.audioenhancer.core;

import android.app.Application;
import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginRegistration;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Thin Android I/O adapter for continuous process-scoped logcat + plugin-event recording
 * and single-file {@code .txt} export. All session/cap invariants live in
 * {@link DiagnosticRecorderStateMachine}.
 */
public final class DiagnosticLogRecorder implements AutoCloseable {
    private static final long SNAPSHOT_LOGCAT_TIMEOUT_MS = 4_000L;
    private static final long NOTIFY_THROTTLE_MS = 250L;

    private final DiagnosticRecorderStateMachine machine;
    private final DiagnosticLogBuffer buffer;
    private final Object lock = new Object();
    private final Set<Consumer<DiagnosticRecorderStateMachine.Snapshot>> observers =
            Collections.newSetFromMap(new IdentityHashMap<>());

    private PluginContext delegate;
    private Process logcatProcess;
    private Thread logcatThread;
    private OutputStream recordingStream;
    private File recordingFile;
    private long activeSessionId;
    private long lastProgressNotifyMs;
    private volatile boolean closed;

    public DiagnosticLogRecorder() {
        this(new DiagnosticRecorderStateMachine(), new DiagnosticLogBuffer());
    }

    public DiagnosticLogRecorder(DiagnosticRecorderStateMachine machine, DiagnosticLogBuffer buffer) {
        this.machine = machine;
        this.buffer = buffer;
    }

    /** Wraps {@code context} once so every {@code PluginContext.log} feeds memory ring and active recordings. */
    public PluginContext wrap(PluginContext context) {
        if (context == null) return null;
        synchronized (lock) {
            this.delegate = context;
        }
        return new LoggingPluginContext(context);
    }

    public DiagnosticRecorderStateMachine.Snapshot snapshot() {
        synchronized (lock) { return machine.snapshot(); }
    }

    public int bufferedEventCount() {
        return buffer.size();
    }

    public AutoCloseable observe(Consumer<DiagnosticRecorderStateMachine.Snapshot> observer) {
        if (observer == null) return () -> {};
        DiagnosticRecorderStateMachine.Snapshot current;
        synchronized (lock) {
            if (!closed) observers.add(observer);
            current = machine.snapshot();
        }
        safeNotify(observer, current);
        return () -> { synchronized (lock) { observers.remove(observer); } };
    }

    /** Starts continuous background recording (start snapshot + streaming logcat + plugin events). */
    public boolean startRecording(Supplier<String> startSnapshotSupplier) {
        long now = System.currentTimeMillis();
        DiagnosticRecorderStateMachine.StartReceipt receipt;
        DiagnosticRecorderStateMachine.Snapshot snap;
        List<Consumer<DiagnosticRecorderStateMachine.Snapshot>> targets;
        boolean failed = false;
        synchronized (lock) {
            if (closed) return false;
            receipt = machine.start(now);
            if (!receipt.accepted()) return false;
            try {
                File dir = DiagnosticLogExporter.ensureTempDir(delegate == null ? null : delegate.getCacheDirectory());
                DiagnosticLogExporter.cleanupOrphans(dir);
                File tempFile = new File(dir, "ae-recording-" + receipt.sessionId() + ".txt");
                recordingStream = new BufferedOutputStream(new FileOutputStream(tempFile, false), 16 * 1024);
                recordingFile = tempFile;
                activeSessionId = receipt.sessionId();
                lastProgressNotifyMs = now;
            } catch (IOException error) {
                machine.abort();
                machine.recordInstantExport(DiagnosticLogExporter.failedSummary(true, "无法创建临时录制文件: " + error.getMessage()));
                failed = true;
            }
            snap = machine.snapshot();
            targets = new ArrayList<>(observers);
        }
        notifyOutsideLock(targets, snap);
        if (failed) return false;

        String header = safeSnapshot(startSnapshotSupplier, "开始快照");
        appendToRecording(receipt.sessionId(),
                header + "\n=== 实时日志流 (logcat --pid=" + safePid() + " + 插件事件) ===\n", false);

        Thread reader = new Thread(() -> runStreamingLogcat(receipt.sessionId()), "AM++ Logcat Recorder");
        reader.setDaemon(true);
        synchronized (lock) {
            if (closed || activeSessionId != receipt.sessionId()) return false;
            logcatThread = reader;
        }
        reader.start();
        return true;
    }

    /** Stops the active recording, appends the end snapshot, exports a single .txt file, and cleans temp storage. */
    public DiagnosticRecorderStateMachine.ExportSummary stopRecordingAndExport(Supplier<String> endSnapshotSupplier) {
        DiagnosticRecorderStateMachine.StopReceipt stop;
        Process proc;
        Thread reader;
        File tempFile;
        DiagnosticRecorderStateMachine.Snapshot stoppingSnap;
        List<Consumer<DiagnosticRecorderStateMachine.Snapshot>> stoppingTargets;
        synchronized (lock) {
            stop = machine.beginStop();
            if (!stop.accepted()) return DiagnosticLogExporter.failedSummary(true, "当前未在录制日志");
            proc = logcatProcess;
            logcatProcess = null;
            reader = logcatThread;
            logcatThread = null;
            tempFile = recordingFile;
            stoppingSnap = machine.snapshot();
            stoppingTargets = new ArrayList<>(observers);
        }
        notifyOutsideLock(stoppingTargets, stoppingSnap);

        destroyProcessQuietly(proc);
        if (reader != null && reader != Thread.currentThread()) {
            try { reader.join(1_500L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }

        long now = System.currentTimeMillis();
        long durationMs = DiagnosticRecorderStateMachine.elapsedMs(stop.startedAtMs(), now);
        StringBuilder footer = new StringBuilder(1024);
        footer.append("\n=== 录制结束统计 ===\n")
                .append("durationMs: ").append(durationMs).append('\n')
                .append("capturedBytes: ").append(stop.bytesWritten()).append('\n')
                .append("capturedLines: ").append(stop.linesCaptured()).append('\n')
                .append("droppedLinesOnCap: ").append(stop.droppedLines()).append('\n')
                .append("truncated: ").append(stop.truncated()).append("\n\n")
                .append(safeSnapshot(endSnapshotSupplier, "结束快照"));
        appendPluginRingFooter(footer);

        OutputStream streamToClose;
        Application app;
        File dataBase;
        synchronized (lock) {
            streamToClose = recordingStream;
            recordingStream = null;
            recordingFile = null;
            activeSessionId = 0L;
            app = delegate == null ? null : delegate.getApplication();
            dataBase = delegate == null ? null : delegate.getDataDirectory();
        }
        try {
            if (streamToClose != null) {
                streamToClose.write(footer.toString().getBytes(StandardCharsets.UTF_8));
                streamToClose.flush();
                streamToClose.close();
            }
        } catch (IOException ignored) {
            closeQuietly(streamToClose);
        }

        DiagnosticRecorderStateMachine.ExportSummary summary = (tempFile == null || !tempFile.isFile())
                ? DiagnosticLogExporter.failedSummary(true, "临时录制文件不存在")
                : DiagnosticLogExporter.exportTempFile(app, dataBase, tempFile, now,
                        stop.linesCaptured(), stop.droppedLines(), durationMs, stop.truncated(), true);
        DiagnosticLogExporter.deleteQuietly(tempFile);

        DiagnosticRecorderStateMachine.Snapshot doneSnap;
        List<Consumer<DiagnosticRecorderStateMachine.Snapshot>> doneTargets;
        synchronized (lock) {
            machine.completeStop(stop.sessionId(), summary);
            doneSnap = machine.snapshot();
            doneTargets = new ArrayList<>(observers);
        }
        notifyOutsideLock(doneTargets, doneSnap);
        return summary;
    }

    public void stopRecordingAndExportAsync(
            Supplier<String> endSnapshotSupplier,
            Consumer<DiagnosticRecorderStateMachine.ExportSummary> callback) {
        Thread worker = new Thread(() -> {
            DiagnosticRecorderStateMachine.ExportSummary summary = stopRecordingAndExport(endSnapshotSupplier);
            if (callback != null) { try { callback.accept(summary); } catch (Throwable ignored) {} }
        }, "AM++ Log Export");
        worker.setDaemon(true);
        worker.start();
    }

    /** One-shot fallback export (live snapshot + plugin ring buffer + logcat -d) without prior recording. */
    public DiagnosticRecorderStateMachine.ExportSummary exportInstantSnapshot(Supplier<String> liveSnapshotSupplier) {
        long now = System.currentTimeMillis();
        File tempFile = null;
        long lines = 0L;
        boolean truncated = false;
        long maxBytes = machine.maxBytes();
        Application app;
        File dataBase;
        File cacheBase;
        synchronized (lock) {
            if (closed) return DiagnosticLogExporter.failedSummary(false, "插件已关闭");
            app = delegate == null ? null : delegate.getApplication();
            dataBase = delegate == null ? null : delegate.getDataDirectory();
            cacheBase = delegate == null ? null : delegate.getCacheDirectory();
        }
        DiagnosticRecorderStateMachine.ExportSummary summary;
        try {
            File dir = DiagnosticLogExporter.ensureTempDir(cacheBase);
            tempFile = new File(dir, "ae-instant-" + now + ".txt");
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tempFile, false), 16 * 1024)) {
                StringBuilder header = new StringBuilder(2048);
                header.append(safeSnapshot(liveSnapshotSupplier, "实时诊断快照"));
                appendPluginRingFooter(header);
                int pid = safePid();
                header.append("\n=== 进程 Logcat 抓取 (logcat -d --pid=").append(pid).append(") ===\n");
                byte[] headerBytes = header.toString().getBytes(StandardCharsets.UTF_8);
                out.write(headerBytes);
                long written = headerBytes.length;

                Process proc = null;
                try {
                    if (pid <= 0) {
                        out.write("[logcat 仅在 Android 运行时可用]\n".getBytes(StandardCharsets.UTF_8));
                    } else {
                        proc = new ProcessBuilder("logcat", "-d", "-v", "threadtime", "--pid=" + pid)
                                .redirectErrorStream(true).start();
                        try (BufferedReader reader = new BufferedReader(
                                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8), 8192)) {
                            String line;
                            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SNAPSHOT_LOGCAT_TIMEOUT_MS);
                            while ((line = reader.readLine()) != null) {
                                if (System.nanoTime() > deadline) {
                                    out.write("\n--- [logcat 读取超时，已停止] ---\n".getBytes(StandardCharsets.UTF_8));
                                    truncated = true;
                                    break;
                                }
                                byte[] lineBytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
                                if (written + lineBytes.length > maxBytes) {
                                    out.write("\n--- [已达到 4 MB 导出上限，后续 logcat 已截断] ---\n".getBytes(StandardCharsets.UTF_8));
                                    truncated = true;
                                    break;
                                }
                                out.write(lineBytes);
                                written += lineBytes.length;
                                lines++;
                            }
                        }
                        proc.waitFor(500L, TimeUnit.MILLISECONDS);
                    }
                } catch (Throwable error) {
                    out.write(("[logcat 不可用: " + error.getMessage() + "]\n").getBytes(StandardCharsets.UTF_8));
                } finally {
                    destroyProcessQuietly(proc);
                }
                out.flush();
            }
            summary = DiagnosticLogExporter.exportTempFile(app, dataBase, tempFile, now, lines, 0L, 0L, truncated, false);
        } catch (IOException error) {
            summary = DiagnosticLogExporter.failedSummary(false, "导出诊断日志失败: " + error.getMessage());
        } finally {
            DiagnosticLogExporter.deleteQuietly(tempFile);
        }
        DiagnosticRecorderStateMachine.Snapshot snap;
        List<Consumer<DiagnosticRecorderStateMachine.Snapshot>> targets;
        synchronized (lock) {
            machine.recordInstantExport(summary);
            snap = machine.snapshot();
            targets = new ArrayList<>(observers);
        }
        notifyOutsideLock(targets, snap);
        return summary;
    }

    public void exportInstantSnapshotAsync(
            Supplier<String> liveSnapshotSupplier,
            Consumer<DiagnosticRecorderStateMachine.ExportSummary> callback) {
        Thread worker = new Thread(() -> {
            DiagnosticRecorderStateMachine.ExportSummary summary = exportInstantSnapshot(liveSnapshotSupplier);
            if (callback != null) { try { callback.accept(summary); } catch (Throwable ignored) {} }
        }, "AM++ Log Snapshot");
        worker.setDaemon(true);
        worker.start();
    }

    public String buildClipboardSummary(Supplier<String> liveSnapshotSupplier) {
        return DiagnosticReportFormatter.formatClipboardSummary(
                safeSnapshot(liveSnapshotSupplier, "实时诊断快照"),
                buffer.tailLines(40), buffer.totalRecorded(), buffer.droppedOnOverflow());
    }

    @Override public void close() {
        Process proc;
        OutputStream stream;
        File temp;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            machine.abort();
            proc = logcatProcess;
            logcatProcess = null;
            logcatThread = null;
            stream = recordingStream;
            recordingStream = null;
            temp = recordingFile;
            recordingFile = null;
            activeSessionId = 0L;
            observers.clear();
        }
        destroyProcessQuietly(proc);
        closeQuietly(stream);
        DiagnosticLogExporter.deleteQuietly(temp);
    }

    private void runStreamingLogcat(long sessionId) {
        int pid = safePid();
        if (pid <= 0) {
            appendToRecording(sessionId, "[logcat 仅在 Android 运行时可用，继续录制插件内部事件]\n", false);
            return;
        }
        Process proc = null;
        try {
            proc = new ProcessBuilder("logcat", "-v", "threadtime", "--pid=" + pid, "-T", "1")
                    .redirectErrorStream(true).start();
            synchronized (lock) {
                if (closed || activeSessionId != sessionId) { destroyProcessQuietly(proc); return; }
                logcatProcess = proc;
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8), 8192)) {
                String line;
                while (!closed && (line = reader.readLine()) != null) {
                    if (!appendToRecording(sessionId, line + "\n", true)) break;
                }
            }
        } catch (Throwable error) {
            appendToRecording(sessionId, "[logcat 流停止或不可用: " + error.getMessage() + "]\n", false);
        } finally {
            synchronized (lock) { if (logcatProcess == proc) logcatProcess = null; }
            destroyProcessQuietly(proc);
        }
    }

    private boolean appendToRecording(long sessionId, String text, boolean countAsLine) {
        if (text == null || text.isEmpty()) return true;
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        boolean shouldStopLogcat = false;
        DiagnosticRecorderStateMachine.Snapshot toNotify = null;
        List<Consumer<DiagnosticRecorderStateMachine.Snapshot>> targets = null;
        synchronized (lock) {
            if (closed || recordingStream == null || activeSessionId != sessionId) return false;
            DiagnosticRecorderStateMachine.AppendReceipt receipt =
                    machine.recordChunk(sessionId, bytes.length, countAsLine ? 1 : 0);
            if (!receipt.accepted()) return false;
            try {
                if (receipt.bytesToWrite() > 0) recordingStream.write(bytes, 0, receipt.bytesToWrite());
                if (receipt.justTruncated()) {
                    recordingStream.write("\n--- [已达到 4 MB 录制上限，后续日志已截断，请停止录制以导出] ---\n"
                            .getBytes(StandardCharsets.UTF_8));
                    recordingStream.flush();
                    shouldStopLogcat = true;
                    toNotify = machine.snapshot();
                    targets = new ArrayList<>(observers);
                } else {
                    long now = System.currentTimeMillis();
                    if (now - lastProgressNotifyMs >= NOTIFY_THROTTLE_MS) {
                        recordingStream.flush();
                        lastProgressNotifyMs = now;
                        toNotify = machine.snapshot();
                        targets = new ArrayList<>(observers);
                    }
                }
            } catch (IOException ignored) { return false; }
        }
        if (targets != null && toNotify != null) notifyOutsideLock(targets, toNotify);
        return !shouldStopLogcat;
    }

    private void appendPluginRingFooter(StringBuilder out) {
        List<String> lines = buffer.snapshotLines();
        out.append("\n=== 插件内部事件日志 (").append(lines.size())
                .append(" / total=").append(buffer.totalRecorded())
                .append(", dropped=").append(buffer.droppedOnOverflow()).append(") ===\n");
        for (String line : lines) out.append(line).append('\n');
    }

    private static void notifyOutsideLock(
            List<Consumer<DiagnosticRecorderStateMachine.Snapshot>> targets,
            DiagnosticRecorderStateMachine.Snapshot snap) {
        if (targets == null || snap == null) return;
        for (Consumer<DiagnosticRecorderStateMachine.Snapshot> observer : targets) safeNotify(observer, snap);
    }

    private static void safeNotify(
            Consumer<DiagnosticRecorderStateMachine.Snapshot> observer,
            DiagnosticRecorderStateMachine.Snapshot snapshot) {
        try { observer.accept(snapshot); } catch (Throwable ignored) {}
    }

    private static String safeSnapshot(Supplier<String> supplier, String fallbackTitle) {
        if (supplier == null) return "=== " + fallbackTitle + " ===\n(unavailable)\n";
        try {
            String value = supplier.get();
            return value == null ? "=== " + fallbackTitle + " ===\n(empty)\n" : value;
        } catch (Throwable error) {
            return "=== " + fallbackTitle + " ===\nerror: " + error.getMessage() + "\n";
        }
    }

    private static int safePid() {
        try { return android.os.Process.myPid(); } catch (Throwable ignored) { return -1; }
    }

    private static void destroyProcessQuietly(Process proc) {
        if (proc != null) { try { proc.destroyForcibly(); } catch (Throwable ignored) {} }
    }

    private static void closeQuietly(OutputStream out) {
        if (out != null) { try { out.close(); } catch (Throwable ignored) {} }
    }

    private final class LoggingPluginContext implements PluginContext {
        private final PluginContext target;
        LoggingPluginContext(PluginContext target) { this.target = target; }
        @Override public Application getApplication() { return target.getApplication(); }
        @Override public ClassLoader getHostClassLoader() { return target.getHostClassLoader(); }
        @Override public String getHostPackageName() { return target.getHostPackageName(); }
        @Override public String getHostVersionName() { return target.getHostVersionName(); }
        @Override public long getHostVersionCode() { return target.getHostVersionCode(); }
        @Override public File getDataDirectory() { return target.getDataDirectory(); }
        @Override public File getCacheDirectory() { return target.getCacheDirectory(); }
        @Override public InputStream openAsset(String path) throws IOException { return target.openAsset(path); }
        @Override public PluginHooks getHooks() { return target.getHooks(); }
        @Override public PluginRegistration claimResource(String key, boolean exclusive) { return target.claimResource(key, exclusive); }
        @Override public void onClose(Runnable action) { target.onClose(action); }
        @Override public void log(String message, Throwable error) { recordPluginLog(message, error); target.log(message, error); }

        private void recordPluginLog(String message, Throwable error) {
            String entry = buffer.append(System.currentTimeMillis(), Thread.currentThread().getName(), message, error);
            long sessionId;
            synchronized (lock) { sessionId = activeSessionId; }
            if (sessionId > 0L) appendToRecording(sessionId, "[AE] " + entry + "\n", true);
        }
    }
}
