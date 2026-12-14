package com.excent.audioenhancer;

import dev.amenhancer.plugin.api.PluginRegistration;
import java.util.ArrayList;
import java.util.List;

/** Holds only registrations owned by one running feature. */
final class HookGroup implements AutoCloseable {
    private final List<PluginRegistration> entries = new ArrayList<>();

    void add(PluginRegistration registration) { entries.add(registration); }

    @Override public void close() {
        RuntimeException first = null;
        while (!entries.isEmpty()) {
            PluginRegistration registration = entries.remove(entries.size() - 1);
            try {
                registration.close();
            } catch (RuntimeException error) {
                if (first == null) first = error;
                else if (first != error) first.addSuppressed(error);
            }
        }
        if (first != null) throw first;
    }
}
