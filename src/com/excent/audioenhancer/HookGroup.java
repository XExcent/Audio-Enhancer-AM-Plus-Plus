package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.PluginRegistration;
import java.util.ArrayList;
import java.util.List;

/** Holds only registrations owned by one running feature. */
final class HookGroup implements AutoCloseable {
    private final List<PluginRegistration> entries = new ArrayList<>();

    void add(PluginRegistration registration) { entries.add(registration); }

    @Override public void close() {
        for (int i = entries.size() - 1; i >= 0; i--) entries.get(i).close();
        entries.clear();
    }
}
