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

    final boolean hardwareVolume;
    final boolean pureDecoder;
    final int bufferDurationMs;

    UsbExclusiveConfig(boolean hardwareVolume, int bufferDurationMs) {
        this(hardwareVolume, bufferDurationMs, false);
    }

    private UsbExclusiveConfig(boolean hardwareVolume, int bufferDurationMs, boolean pureDecoder) {
        this.pureDecoder = pureDecoder;
        this.hardwareVolume = hardwareVolume;
        this.bufferDurationMs = clampBufferMs(bufferDurationMs);
    }

    static UsbExclusiveConfig defaults() {
        return new UsbExclusiveConfig(true, DEFAULT_BUFFER_MS);
    }

    static int clampBufferMs(int ms) {
        return Math.max(MIN_BUFFER_MS, Math.min(MAX_BUFFER_MS, ms));
    }

    UsbExclusiveConfig withHardwareVolume(boolean enabled) {
        return new UsbExclusiveConfig(enabled, bufferDurationMs, pureDecoder);
    }

    UsbExclusiveConfig withPureDecoder(boolean enabled) {
        return new UsbExclusiveConfig(hardwareVolume, bufferDurationMs, enabled);
    }

    UsbExclusiveConfig withBufferDurationMs(int ms) {
        return new UsbExclusiveConfig(hardwareVolume, ms, pureDecoder);
    }

    byte[] encode() throws IOException {
        Properties props = new Properties();
        props.setProperty("version", "1");
        props.setProperty("pureDecoder", Boolean.toString(pureDecoder));
        props.setProperty("hardwareVolume", Boolean.toString(hardwareVolume));
        props.setProperty("bufferDurationMs", Integer.toString(bufferDurationMs));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        props.store(out, null);
        return out.toByteArray();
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
        return new UsbExclusiveConfig(hwVol, bufMs, Boolean.parseBoolean(props.getProperty("pureDecoder")));
    }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof UsbExclusiveConfig)) return false;
        UsbExclusiveConfig that = (UsbExclusiveConfig) other;
        return hardwareVolume == that.hardwareVolume && bufferDurationMs == that.bufferDurationMs
                && pureDecoder == that.pureDecoder;
    }

    @Override public int hashCode() {
        return Objects.hash(hardwareVolume, bufferDurationMs, pureDecoder);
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
