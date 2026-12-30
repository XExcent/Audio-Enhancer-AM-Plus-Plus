package com.excent.audioenhancer.core;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Thread-safe bounded ring buffer retaining recent {@code PluginContext.log} events
 * in chronological order without global mutable static state.
 */
public final class DiagnosticLogBuffer {
    public static final int DEFAULT_MAX_ENTRIES = 500;
    public static final int DEFAULT_MAX_ENTRY_CHARS = 4096;

    private final int maxEntries;
    private final int maxEntryChars;
    private final ArrayDeque<String> entries = new ArrayDeque<>();
    private long totalRecorded;
    private long droppedOnOverflow;

    public DiagnosticLogBuffer() {
        this(DEFAULT_MAX_ENTRIES, DEFAULT_MAX_ENTRY_CHARS);
    }

    public DiagnosticLogBuffer(int maxEntries, int maxEntryChars) {
        if (maxEntries <= 0 || maxEntryChars < 64) {
            throw new IllegalArgumentException("Invalid ring buffer bounds");
        }
        this.maxEntries = maxEntries;
        this.maxEntryChars = maxEntryChars;
    }

    public String append(long epochMs, String threadName, String message, Throwable error) {
        String formatted = formatEntry(epochMs, threadName, message, error, maxEntryChars);
        synchronized (this) {
            totalRecorded++;
            if (entries.size() >= maxEntries) {
                entries.removeFirst();
                droppedOnOverflow++;
            }
            entries.addLast(formatted);
        }
        return formatted;
    }

    public synchronized List<String> snapshotLines() {
        return new ArrayList<>(entries);
    }

    public synchronized List<String> tailLines(int maxCount) {
        if (maxCount <= 0 || entries.isEmpty()) return List.of();
        int skip = Math.max(0, entries.size() - maxCount);
        List<String> out = new ArrayList<>(entries.size() - skip);
        int idx = 0;
        for (String entry : entries) {
            if (idx++ >= skip) out.add(entry);
        }
        return out;
    }

    public synchronized int size() {
        return entries.size();
    }

    public synchronized long totalRecorded() {
        return totalRecorded;
    }

    public synchronized long droppedOnOverflow() {
        return droppedOnOverflow;
    }

    static String formatTimestamp(long epochMs) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date(epochMs));
    }

    static String formatEntry(
            long epochMs,
            String threadName,
            String message,
            Throwable error,
            int maxChars) {
        StringBuilder sb = new StringBuilder(160);
        sb.append(formatTimestamp(epochMs))
                .append(" [")
                .append(threadName == null || threadName.isEmpty() ? "unknown" : threadName)
                .append("] ")
                .append(message == null ? "" : message);
        if (error != null) {
            sb.append('\n');
            StringWriter sw = new StringWriter(256);
            PrintWriter pw = new PrintWriter(sw);
            error.printStackTrace(pw);
            pw.flush();
            sb.append(sw.toString().trim());
        }
        if (sb.length() > maxChars) {
            sb.setLength(Math.max(0, maxChars - 16));
            sb.append("... [truncated]");
        }
        return sb.toString();
    }
}
