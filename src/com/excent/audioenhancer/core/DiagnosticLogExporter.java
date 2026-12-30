package com.excent.audioenhancer.core;

import android.app.Application;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Zero-permission {@code .txt} export via MediaStore Downloads (API 29+) with external-docs fallback (API 26–28). */
final class DiagnosticLogExporter {
    static final String DOWNLOAD_SUBDIR = "AudioEnhancer";

    private DiagnosticLogExporter() {}

    static File ensureTempDir(File cacheBase) throws IOException {
        File base = cacheBase != null ? cacheBase : new File(System.getProperty("java.io.tmpdir", "."));
        File dir = new File(base, "diagnostics");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("mkdirs failed: " + dir.getAbsolutePath());
        }
        return dir;
    }

    static void cleanupOrphans(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) {
            String name = file.getName();
            if (name.startsWith("ae-recording-") || name.startsWith("ae-instant-")) {
                deleteQuietly(file);
            }
        }
    }

    static DiagnosticRecorderStateMachine.ExportSummary exportTempFile(
            Application app,
            File dataBase,
            File sourceFile,
            long nowMs,
            long linesCaptured,
            long droppedLines,
            long durationMs,
            boolean truncated,
            boolean fromRecording) {
        String fileName = DiagnosticReportFormatter.fileNameFor(nowMs);
        long totalBytes = sourceFile.length();

        if (app != null && Build.VERSION.SDK_INT >= 29) {
            DiagnosticRecorderStateMachine.ExportSummary mediaStore = exportViaMediaStore(
                    app, sourceFile, fileName, totalBytes, linesCaptured, droppedLines, durationMs, truncated, fromRecording);
            if (mediaStore != null) return mediaStore;
        }

        try {
            File targetDir = resolveFallbackExportDir(app, dataBase);
            if (!targetDir.isDirectory() && !targetDir.mkdirs()) {
                throw new IOException("无法创建导出目录: " + targetDir.getAbsolutePath());
            }
            File target = new File(targetDir, fileName);
            copyFile(sourceFile, target);
            return new DiagnosticRecorderStateMachine.ExportSummary(
                    fileName, target.getAbsolutePath(), null, target.length(),
                    linesCaptured, droppedLines, durationMs, truncated, fromRecording, null);
        } catch (IOException error) {
            return failedSummary(fromRecording, "导出失败: " + error.getMessage());
        }
    }

    static DiagnosticRecorderStateMachine.ExportSummary failedSummary(boolean fromRecording, String error) {
        return new DiagnosticRecorderStateMachine.ExportSummary(
                "", "", null, 0L, 0L, 0L, 0L, false, fromRecording, error);
    }

    static void deleteQuietly(File file) {
        if (file != null) {
            try { file.delete(); } catch (Throwable ignored) {}
        }
    }

    private static DiagnosticRecorderStateMachine.ExportSummary exportViaMediaStore(
            Application app,
            File sourceFile,
            String fileName,
            long totalBytes,
            long linesCaptured,
            long droppedLines,
            long durationMs,
            boolean truncated,
            boolean fromRecording) {
        ContentResolver resolver = app.getContentResolver();
        if (resolver == null) return null;
        Uri inserted = null;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + DOWNLOAD_SUBDIR);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            inserted = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (inserted == null) return null;
            try (InputStream in = new BufferedInputStream(new FileInputStream(sourceFile), 16 * 1024);
                 OutputStream out = resolver.openOutputStream(inserted, "w")) {
                if (out == null) throw new IOException("openOutputStream returned null");
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n > 0) out.write(buf, 0, n);
                }
                out.flush();
            }
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(inserted, ready, null, null);
            return new DiagnosticRecorderStateMachine.ExportSummary(
                    fileName,
                    "Download/" + DOWNLOAD_SUBDIR + "/" + fileName,
                    inserted.toString(),
                    totalBytes,
                    linesCaptured,
                    droppedLines,
                    durationMs,
                    truncated,
                    fromRecording,
                    null);
        } catch (Throwable ignored) {
            if (inserted != null) {
                try { resolver.delete(inserted, null, null); } catch (Throwable ignoredDelete) {}
            }
            return null;
        }
    }

    private static File resolveFallbackExportDir(Application app, File dataBase) {
        if (app != null) {
            try {
                File ext = app.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS);
                if (ext != null) return new File(ext, DOWNLOAD_SUBDIR);
            } catch (Throwable ignored) {}
        }
        if (dataBase != null) return new File(dataBase, "diagnostics");
        return new File(System.getProperty("java.io.tmpdir", "."), "diagnostics");
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(src), 16 * 1024);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dst, false), 16 * 1024)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) out.write(buf, 0, n);
            }
            out.flush();
        }
    }
}
