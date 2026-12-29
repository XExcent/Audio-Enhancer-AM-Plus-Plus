package com.excent.audioenhancer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.Properties;

/** Pure-Java configuration for USB exclusive output (hardware volume control & ring buffer duration). */
final class UsbExclusiveConfig {
    static final String FILENAME = "usb-exclusive.properties";
    static final int DEFAULT_BUFFER_MS = 120;
    static final int MIN_BUFFER_MS = 40;
    static final int MAX_BUFFER_MS = 400;

    enum SpatialAudioPolicy {
        BLOCK_SPATIAL, SYSTEM_FALLBACK;

        static SpatialAudioPolicy parse(String value) {
            return SYSTEM_FALLBACK.name().equals(value) ? SYSTEM_FALLBACK : BLOCK_SPATIAL;
        }
    }

    final SpatialAudioPolicy spatialAudioPolicy;
    final boolean hardwareVolume;
    final int bufferDurationMs;
    final boolean rememberDacVolume;
    final boolean capRememberedDacVolume;

    UsbExclusiveConfig(boolean hardwareVolume, int bufferDurationMs) {
        this(hardwareVolume, bufferDurationMs, SpatialAudioPolicy.BLOCK_SPATIAL, true, true);
    }

    private UsbExclusiveConfig(
            boolean hardwareVolume,
            int bufferDurationMs,
            SpatialAudioPolicy policy,
            boolean rememberDacVolume,
            boolean capRememberedDacVolume) {
        this.spatialAudioPolicy = Objects.requireNonNull(policy);
        this.hardwareVolume = hardwareVolume;
        this.bufferDurationMs = clampBufferMs(bufferDurationMs);
        this.rememberDacVolume = rememberDacVolume;
        this.capRememberedDacVolume = capRememberedDacVolume;
    }

    static UsbExclusiveConfig defaults() {
        return new UsbExclusiveConfig(true, DEFAULT_BUFFER_MS);
    }

    static int clampBufferMs(int ms) {
        return Math.max(MIN_BUFFER_MS, Math.min(MAX_BUFFER_MS, ms));
    }

    UsbExclusiveConfig withHardwareVolume(boolean enabled) {
        return new UsbExclusiveConfig(
                enabled, bufferDurationMs, spatialAudioPolicy, rememberDacVolume, capRememberedDacVolume);
    }

    UsbExclusiveConfig withBufferDurationMs(int ms) {
        return new UsbExclusiveConfig(
                hardwareVolume, ms, spatialAudioPolicy, rememberDacVolume, capRememberedDacVolume);
    }

    UsbExclusiveConfig withSpatialAudioPolicy(SpatialAudioPolicy policy) {
        return new UsbExclusiveConfig(
                hardwareVolume, bufferDurationMs, policy, rememberDacVolume, capRememberedDacVolume);
    }

    UsbExclusiveConfig withRememberDacVolume(boolean enabled) {
        return new UsbExclusiveConfig(
                hardwareVolume, bufferDurationMs, spatialAudioPolicy, enabled, capRememberedDacVolume);
    }

    UsbExclusiveConfig withCapRememberedDacVolume(boolean enabled) {
        return new UsbExclusiveConfig(
                hardwareVolume, bufferDurationMs, spatialAudioPolicy, rememberDacVolume, enabled);
    }

    static String updateToast(UsbExclusiveConfig previous, UsbExclusiveConfig next) {
        if (previous != null && next != null) {
            if (previous.spatialAudioPolicy != next.spatialAudioPolicy) {
                return "已更新 USB 空间音频回退策略";
            }
            if (previous.rememberDacVolume != next.rememberDacVolume) {
                return next.rememberDacVolume ? "已开启各 USB DAC 音量记忆" : "已关闭各 USB DAC 音量记忆";
            }
            if (previous.capRememberedDacVolume != next.capRememberedDacVolume) {
                return next.capRememberedDacVolume
                        ? "已开启重插恢复音量上限保护（60%）"
                        : "已关闭重插恢复音量上限保护";
            }
        }
        return "已更新硬件音量设置";
    }

    byte[] encode() throws IOException {
        Properties props = new Properties();
        props.setProperty("version", "1");
        props.setProperty("spatialAudioPolicy", spatialAudioPolicy.name());
        props.setProperty("hardwareVolume", Boolean.toString(hardwareVolume));
        props.setProperty("bufferDurationMs", Integer.toString(bufferDurationMs));
        props.setProperty("rememberDacVolume", Boolean.toString(rememberDacVolume));
        props.setProperty("capRememberedDacVolume", Boolean.toString(capRememberedDacVolume));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        props.store(out, null);
        return out.toByteArray();
    }

    private static boolean parseBoolean(String raw, boolean defaultValue) {
        if (raw == null) return defaultValue;
        String trimmed = raw.trim();
        if ("true".equalsIgnoreCase(trimmed)) return true;
        if ("false".equalsIgnoreCase(trimmed)) return false;
        return defaultValue;
    }

    static UsbExclusiveConfig decode(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0) return defaults();
        Properties props = new Properties();
        props.load(new ByteArrayInputStream(bytes));
        boolean hwVol = Boolean.parseBoolean(props.getProperty("hardwareVolume", "true"));
        int bufMs = DEFAULT_BUFFER_MS;
        String rawMs = props.getProperty("bufferDurationMs");
        if (rawMs != null) {
            try {
                bufMs = Integer.parseInt(rawMs.trim());
            } catch (NumberFormatException ignored) {}
        }
        boolean rememberVol = parseBoolean(props.getProperty("rememberDacVolume"), true);
        boolean capVol = parseBoolean(props.getProperty("capRememberedDacVolume"), true);
        return new UsbExclusiveConfig(
                hwVol, bufMs, SpatialAudioPolicy.parse(props.getProperty("spatialAudioPolicy")), rememberVol, capVol);
    }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof UsbExclusiveConfig)) return false;
        UsbExclusiveConfig that = (UsbExclusiveConfig) other;
        return hardwareVolume == that.hardwareVolume && bufferDurationMs == that.bufferDurationMs
                && spatialAudioPolicy == that.spatialAudioPolicy
                && rememberDacVolume == that.rememberDacVolume
                && capRememberedDacVolume == that.capRememberedDacVolume;
    }

    @Override public int hashCode() {
        return Objects.hash(
                hardwareVolume, bufferDurationMs, spatialAudioPolicy, rememberDacVolume, capRememberedDacVolume);
    }

    static final class Store {
        private final File file;

        Store(File dataDir) {
            this.file = new File(dataDir, FILENAME);
        }

        UsbExclusiveConfig read() {
            if (!file.isFile()) return defaults();
            try {
                return decode(Files.readAllBytes(file.toPath()));
            } catch (IOException | RuntimeException ignored) {
                return defaults();
            }
        }

        void write(UsbExclusiveConfig config) throws IOException {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("Cannot create config directory: " + parent);
            }
            File temp = new File(parent, FILENAME + ".tmp");
            Files.write(temp.toPath(), config.encode());
            try {
                Files.move(temp.toPath(), file.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }
}
