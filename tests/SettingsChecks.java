package com.excent.audioenhancer;

import com.excent.audioenhancer.core.DiagnosticLogBuffer;
import com.excent.audioenhancer.core.DiagnosticLogRecorder;
import com.excent.audioenhancer.core.DiagnosticMetadata;
import com.excent.audioenhancer.core.DiagnosticRecorderStateMachine;
import com.excent.audioenhancer.core.DiagnosticReportFormatter;
import dev.amenhancer.plugin.api.PluginContext;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** Runnable on a JDK, with no Android or host dependencies. */
public final class SettingsChecks {
    private static int count;
    static void check(boolean passed, String name) {
        if (!passed) throw new AssertionError(name);
        count++;
    }

    public static void main(String[] args) throws IOException {
        int[] cleanup = {0};
        RuntimeException one = new IllegalStateException("first"), two = new IllegalStateException("second");
        Throwable failures = QualityPlugin.closeSteps(() -> { throw one; }, () -> cleanup[0]++,
                () -> { throw two; }, () -> cleanup[0]++);
        check(cleanup[0] == 2 && failures == one && failures.getSuppressed().length == 1
                && failures.getSuppressed()[0] == two, "all teardown stages attempted and failures aggregated");
        Settings defaults = Settings.defaults();
        Settings controls = Settings.decode(defaults.withSwitch(Settings.Feature.KEEP_LYRICS_CONTROLS, true).encode());
        check(controls.enabled(Settings.Feature.KEEP_LYRICS_CONTROLS) && !controls.enabled(Settings.Feature.SING),
                "lyrics controls setting persists independently of Sing");
        for (Settings.Feature feature : Settings.Feature.values()) {
            check(!defaults.checked(feature), "default " + feature);
            Settings only = defaults.withSwitch(feature, true);
            check(only.enabled(feature) == (feature.parent == null), "independent switch " + feature);
        }
        for (Settings.Scene scene : Settings.Scene.values()) {
            check(defaults.stored(scene).active().isEmpty(), "default tiers " + scene);
            check(!defaults.same(scene), "default inheritance " + scene);
        }

        Settings saved = defaults.withSwitch(Settings.Feature.QUALITY, true);
        Settings draft = saved.withRoute(Settings.Scene.WIFI, saved.stored(Settings.Scene.WIFI)
                .toggle(Mode.LOSSLESS, true).toggle(Mode.ATMOS, true).move(1, 0))
                .withSame(Settings.Scene.CELLULAR, true);
        Settings switched = saved.withSwitch(Settings.Feature.USB, true)
                .withSwitch(Settings.Feature.BIT_PERFECT, true);
        check(switched.stored(Settings.Scene.WIFI).active().isEmpty(), "USB edit did not commit quality draft");
        check(switched.withSwitch(Settings.Feature.QUALITY, false).effective(Settings.Scene.CELLULAR)
                .active().isEmpty(), "disabling quality did not commit draft");
        Settings applied = switched.withRoutesFrom(draft);
        check(applied.enabled(Settings.Feature.BIT_PERFECT), "route edit retained USB changes");
        check(applied.effective(Settings.Scene.CELLULAR).active().equals(List.of(Mode.ATMOS, Mode.LOSSLESS)),
                "effective route uses Wi-Fi order");
        check(applied.stored(Settings.Scene.CELLULAR).active().isEmpty(), "inherited route preserved local tiers");
        for (boolean quick : new boolean[]{false, true}) {
            for (boolean fast : new boolean[]{false, true}) {
                Settings menu = applied.withSwitch(Settings.Feature.MENU, true)
                        .withSwitch(Settings.Feature.QUICK_MENU, quick).withSwitch(Settings.Feature.FAST_MENU, fast);
                Settings off = menu.withSwitch(Settings.Feature.MENU, false);
                check(!off.enabled(Settings.Feature.QUICK_MENU) && !off.enabled(Settings.Feature.FAST_MENU),
                        "menu master disables features");
                Settings reloaded = Settings.decode(off.encode()).withSwitch(Settings.Feature.MENU, true);
                check(reloaded.enabled(Settings.Feature.QUICK_MENU) == quick && reloaded.enabled(Settings.Feature.FAST_MENU) == fast,
                        "menu settings restored independently");
            }
        }
        // Legacy modules-v2 files containing removed QUICK_ANIMATION/FAST_ANIMATION keys still decode cleanly.
        String legacyAnimV2 = new String(applied.encode(), java.nio.charset.StandardCharsets.ISO_8859_1)
                + "QUICK_ANIMATION=true\nFAST_ANIMATION=true\n";
        Settings legacyAnimDecoded = Settings.decode(legacyAnimV2.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        check(legacyAnimDecoded.checked(Settings.Feature.QUALITY), "legacy animation keys ignored safely");

        // In 1.3.x the standalone switch and the native audio tier had the same name.
        String previous = new String(applied.withSwitch(Settings.Feature.SING, true)
                .withSwitch(Settings.Feature.TOAST, true).encode(),
                java.nio.charset.StandardCharsets.ISO_8859_1).replace("KEEP_LYRICS_CONTROLS=false", "") + "ATMOS=true\n";
        Settings upgraded = Settings.decode(previous.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        check(upgraded.enabled(Settings.Feature.TOAST), "existing track notification setting is retained");
        Settings both = Settings.decode(upgraded.withSwitch(Settings.Feature.KEEP_LYRICS_CONTROLS, true).encode());
        check(both.enabled(Settings.Feature.TOAST) && both.enabled(Settings.Feature.KEEP_LYRICS_CONTROLS),
                "both other settings can be enabled");
        check(both.withSwitch(Settings.Feature.TOAST, false).enabled(Settings.Feature.KEEP_LYRICS_CONTROLS),
                "disabling track notifications leaves lyrics controls enabled");
        check(!upgraded.checked(Settings.Feature.KEEP_LYRICS_CONTROLS),
                "lyrics controls remain off for existing users");
        check(upgraded.enabled(Settings.Feature.QUALITY) && upgraded.enabled(Settings.Feature.SING)
                && upgraded.enabled(Settings.Feature.BIT_PERFECT), "upgrade preserves independent modules");
        java.util.Properties rewritten = new java.util.Properties();
        rewritten.load(new java.io.ByteArrayInputStream(upgraded.encode()));
        check(!rewritten.containsKey("ATMOS"), "retired module switch is not saved again");
        check(Settings.decode(upgraded.encode()).effective(Settings.Scene.CELLULAR).active()
                .equals(List.of(Mode.ATMOS, Mode.LOSSLESS)), "upgrade preserves native tier order and inheritance");

        Settings glassOn = defaults.withSwitch(Settings.Feature.MENU, true)
                .withSwitch(Settings.Feature.LIQUID_GLASS_MENU, true);
        check(glassOn.enabled(Settings.Feature.LIQUID_GLASS_MENU), "liquid glass menu enabled under MENU");
        check(!glassOn.withSwitch(Settings.Feature.MENU, false).enabled(Settings.Feature.LIQUID_GLASS_MENU),
                "liquid glass menu gated by MENU");
        Settings glassReloaded = Settings.decode(glassOn.encode());
        check(glassReloaded.enabled(Settings.Feature.LIQUID_GLASS_MENU), "liquid glass menu survives encode/decode");
        String legacyV2 = new String(glassOn.encode(), java.nio.charset.StandardCharsets.ISO_8859_1)
                .replaceFirst("LIQUID_GLASS_MENU=true\\r?\\n?", "");
        Settings legacyDecoded = Settings.decode(legacyV2.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        check(!legacyDecoded.checked(Settings.Feature.LIQUID_GLASS_MENU),
                "legacy v2 properties without LIQUID_GLASS_MENU default to false");

        // Verify all three runtime-effect save toasts and feature timing classification.
        check("已保存并启用设置".equals(QualityPlugin.SAVED_ON), "SAVED_ON wording");
        check("已保存并停用设置".equals(QualityPlugin.SAVED_OFF), "SAVED_OFF wording");
        check("已保存设置，重启 Apple Music 后启用或停用".equals(QualityPlugin.SAVED_RESTART), "SAVED_RESTART wording");
        check(QualityPlugin.SAVED_RESTART.equals(QualityPlugin.saveToast(QualityPlugin.EffectTiming.RESTART_REQUIRED, true)),
                "restart toast ON");
        check(QualityPlugin.SAVED_RESTART.equals(QualityPlugin.saveToast(QualityPlugin.EffectTiming.RESTART_REQUIRED, false)),
                "restart toast OFF");
        for (Settings.Feature feature : Settings.Feature.values()) {
            check(QualityPlugin.effectTiming(feature) == QualityPlugin.EffectTiming.IMMEDIATE,
                    "effectTiming IMMEDIATE for " + feature);
            check(QualityPlugin.SAVED_ON.equals(QualityPlugin.saveToast(feature, true)),
                    "saveToast ON for " + feature);
            check(QualityPlugin.SAVED_OFF.equals(QualityPlugin.saveToast(feature, false)),
                    "saveToast OFF for " + feature);
        }
        // Older modules-v2 files before USB_EXCLUSIVE existed still decode cleanly.
        String legacyUsbV2 = new String(defaults.withSwitch(Settings.Feature.USB, true)
                .withSwitch(Settings.Feature.BIT_PERFECT, true).encode(),
                java.nio.charset.StandardCharsets.ISO_8859_1)
                .replaceFirst("USB_EXCLUSIVE=false\\r?\\n?", "");
        Settings legacyUsbDecoded = Settings.decode(legacyUsbV2.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        check(!legacyUsbDecoded.checked(Settings.Feature.USB_EXCLUSIVE)
                && legacyUsbDecoded.enabled(Settings.Feature.BIT_PERFECT),
                "legacy properties without USB_EXCLUSIVE default to false");

        verifyDiagnostics();
        System.out.println(count + " configuration checks passed");
    }

    private static void verifyDiagnostics() throws IOException {
        // 1. Bounded ring buffer evicts oldest entries cleanly and formats stack traces safely.
        DiagnosticLogBuffer buf = new DiagnosticLogBuffer(3, 128);
        buf.append(1000L, "t1", "first", null);
        buf.append(1001L, "t2", "second", null);
        buf.append(1002L, "t3", "third", new IllegalStateException("boom"));
        buf.append(1003L, "t4", "fourth", null);
        check(buf.size() == 3 && buf.totalRecorded() == 4 && buf.droppedOnOverflow() == 1,
                "ring buffer maintains exact bound and overflow count");
        List<String> lines = buf.snapshotLines();
        check(lines.size() == 3 && lines.get(0).contains("second") && lines.get(2).contains("fourth"),
                "ring buffer retains newest entries in chronological order");
        check(buf.tailLines(1).size() == 1 && buf.tailLines(1).get(0).contains("fourth"), "tailLines returns tail");
        check(DiagnosticReportFormatter.formatByteSize(512).equals("512 B")
                && DiagnosticReportFormatter.formatByteSize(2048).equals("2.0 KB")
                && DiagnosticReportFormatter.formatDuration(65_000L).equals("01:05"),
                "formatter renders byte sizes and mm:ss durations");
        check(DiagnosticMetadata.PLUGIN_VERSION_NAME.matches("\\d+\\.\\d+\\.\\d+")
                && DiagnosticMetadata.PLUGIN_VERSION_CODE > 0, "diagnostic metadata valid");

        // 2. End-to-end DiagnosticLogRecorder lifecycle (wrap PluginContext -> record -> cap -> stop & export -> instant -> close).
        File tmpDir = Files.createTempDirectory("ae-diag-test-").toFile();
        File cacheDir = new File(tmpDir, "cache");
        File dataDir = new File(tmpDir, "data");
        List<String> forwardedLogs = new ArrayList<>();
        PluginContext mockCtx = (PluginContext) Proxy.newProxyInstance(
                PluginContext.class.getClassLoader(),
                new Class<?>[]{PluginContext.class},
                (proxy, method, methodArgs) -> switch (method.getName()) {
                    case "getCacheDirectory" -> cacheDir;
                    case "getDataDirectory" -> dataDir;
                    case "getHostPackageName" -> "com.apple.android.music";
                    case "getHostVersionName" -> "5.1.0";
                    case "getHostVersionCode" -> 1635L;
                    case "log" -> {
                        forwardedLogs.add(String.valueOf(methodArgs[0]));
                        yield null;
                    }
                    default -> null;
                });
        DiagnosticLogRecorder recorder = new DiagnosticLogRecorder(
                new DiagnosticRecorderStateMachine(4096L), new DiagnosticLogBuffer(32, 1024));
        try {
            PluginContext wrapped = recorder.wrap(mockCtx);
            wrapped.log("pre-start event", null);
            check(forwardedLogs.size() == 1 && recorder.bufferedEventCount() == 1,
                    "wrapped PluginContext forwards log and populates memory ring");
            check(recorder.startRecording(() -> "=== START SNAPSHOT ===\nusbNative: ok\n"),
                    "startRecording succeeds");
            check(!recorder.startRecording(() -> "duplicate"), "double startRecording rejected");
            check(recorder.snapshot().phase() == DiagnosticRecorderStateMachine.Phase.RECORDING,
                    "phase is RECORDING");
            wrapped.log("during-recording usb drop check", null);
            // Overflow cap cleanly without throwing or exceeding byte budget.
            String big = "x".repeat(600);
            for (int i = 0; i < 12; i++) wrapped.log("burst-" + i + "-" + big, null);
            var snapDuring = recorder.snapshot();
            check(snapDuring.truncated() && snapDuring.bytesWritten() <= 4096L && snapDuring.droppedLines() > 0,
                    "recording enforces byte cap and tracks dropped lines");

            var exported = recorder.stopRecordingAndExport(() -> "=== END SNAPSHOT ===\nusbNative: settled\n");
            check(exported.succeeded() && exported.fromRecording() && exported.fileName().endsWith(".txt"),
                    "stopRecordingAndExport succeeds with .txt file: " + exported.error());
            File outFile = new File(exported.displayLocation());
            check(outFile.isFile() && outFile.length() > 0, "exported txt file exists on disk");
            String body = Files.readString(outFile.toPath(), StandardCharsets.UTF_8);
            check(body.contains("=== START SNAPSHOT ===")
                    && body.contains("during-recording usb drop check")
                    && body.contains("=== END SNAPSHOT ===")
                    && body.contains("pre-start event")
                    && body.contains("已达到 4 MB 录制上限"),
                    "exported recording contains start/end snapshots, live events, ring buffer, and cap notice");
            check(recorder.snapshot().phase() == DiagnosticRecorderStateMachine.Phase.IDLE,
                    "recorder returns to IDLE after export");

            // Instant fallback export works independently while idle.
            var instant = recorder.exportInstantSnapshot(() -> "=== INSTANT ===\nusbNative: idle\n");
            check(instant.succeeded() && !instant.fromRecording() && new File(instant.displayLocation()).isFile(),
                    "instant snapshot export writes .txt cleanly");
            String clip = recorder.buildClipboardSummary(() -> "=== CLIP ===\n");
            check(clip.contains("=== CLIP ===") && clip.contains("pre-start event")
                    && clip.length() <= DiagnosticReportFormatter.CLIPBOARD_SUMMARY_MAX_CHARS,
                    "clipboard summary stays bounded and complete");

            // Closing while recording aborts cleanly and cleans temp recording file.
            check(recorder.startRecording(() -> "aborted"), "second recording starts");
            recorder.close();
            check(recorder.snapshot().phase() == DiagnosticRecorderStateMachine.Phase.IDLE
                    && !recorder.startRecording(() -> "after-close"),
                    "close aborts active session and refuses subsequent starts");
        } finally {
            recorder.close();
            deleteTree(tmpDir);
        }
    }

    private static void deleteTree(File root) {
        if (root == null || !root.exists()) return;
        File[] children = root.listFiles();
        if (children != null) {
            for (File child : children) deleteTree(child);
        }
        root.delete();
    }
}
