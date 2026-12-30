package com.excent.audioenhancer.core;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Pure text formatter for diagnostic snapshots, recording headers/footers, and clipboard summaries. */
public final class DiagnosticReportFormatter {
    public static final int CLIPBOARD_SUMMARY_MAX_CHARS = 48 * 1024;

    private DiagnosticReportFormatter() {}

    public static String fileNameFor(long epochMs) {
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date(epochMs));
        return "AudioEnhancer-log-" + stamp + ".txt";
    }

    public static String formatSnapshot(
            String sectionTitle,
            long epochMs,
            String hostVersion,
            String deviceSummary,
            String moduleSwitches,
            String moduleErrors,
            String usbSummary,
            String usbNativeDetail,
            String playbackSummary,
            String dolbySummary,
            String singSummary) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("=== ").append(sectionTitle).append(" ===\n");
        sb.append("time: ").append(DiagnosticLogBuffer.formatTimestamp(epochMs)).append('\n');
        sb.append("plugin: ").append(DiagnosticMetadata.PLUGIN_NAME)
                .append(" v").append(DiagnosticMetadata.PLUGIN_VERSION_NAME)
                .append(" (").append(DiagnosticMetadata.PLUGIN_VERSION_CODE).append(")\n");
        sb.append("host: ").append(nonBlank(hostVersion)).append('\n');
        sb.append("device: ").append(nonBlank(deviceSummary)).append('\n');
        sb.append("switches: ").append(nonBlank(moduleSwitches)).append('\n');
        sb.append("moduleErrors: ").append(nonBlank(moduleErrors)).append('\n');
        sb.append("dolby: ").append(nonBlank(dolbySummary)).append('\n');
        sb.append("playback: ").append(nonBlank(playbackSummary)).append('\n');
        sb.append("sing: ").append(nonBlank(singSummary)).append('\n');
        sb.append("usbStatus: ").append(nonBlank(usbSummary)).append('\n');
        sb.append("usbNative: ").append(nonBlank(usbNativeDetail)).append('\n');
        return sb.toString();
    }

    public static String formatClipboardSummary(
            String liveSnapshot,
            List<String> recentEvents,
            long totalRecorded,
            long droppedOnOverflow) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append(liveSnapshot);
        sb.append("\n=== 插件最近事件 (")
                .append(recentEvents.size())
                .append(" / total=")
                .append(totalRecorded)
                .append(", dropped=")
                .append(droppedOnOverflow)
                .append(") ===\n");
        for (String line : recentEvents) {
            sb.append(line).append('\n');
        }
        if (sb.length() > CLIPBOARD_SUMMARY_MAX_CHARS) {
            sb.setLength(CLIPBOARD_SUMMARY_MAX_CHARS - 32);
            sb.append("\n... [摘要已截断，完整内容请导出 txt]\n");
        }
        return sb.toString();
    }

    public static String formatByteSize(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    public static String formatDuration(long durationMs) {
        long totalSec = Math.max(0L, durationMs / 1000L);
        long min = totalSec / 60L;
        long sec = totalSec % 60L;
        return String.format(Locale.US, "%02d:%02d", min, sec);
    }

    private static String nonBlank(String value) {
        return value == null || value.trim().isEmpty() ? "none" : value.trim();
    }
}
