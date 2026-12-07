package com.excent.audioenhancer;

import android.util.AtomicFile;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;

/** The caller serializes read/modify/write together with its runtime transition. */
final class SettingsStore {
    private final AtomicFile file;

    SettingsStore(File directory) {
        file = new AtomicFile(new File(directory, "modules-v2"));
    }

    Settings read() throws IOException {
        try {
            return Settings.decode(file.readFully());
        } catch (FileNotFoundException firstRun) {
            return Settings.defaults();
        }
    }

    void write(Settings next) throws IOException {
        byte[] bytes = next.encode();
        FileOutputStream stream = file.startWrite();
        try {
            stream.write(bytes);
            file.finishWrite(stream);
        } catch (IOException | RuntimeException failure) {
            file.failWrite(stream);
            throw failure;
        }
    }
}
