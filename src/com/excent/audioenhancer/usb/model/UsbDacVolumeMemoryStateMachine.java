package com.excent.audioenhancer.usb.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure JVM hardware-identity and per-DAC volume memory state machine.
 *
 * <p>Enforces unseen-DAC 1/max startup safety, optional 60% auto-restore ceiling,
 * downward-floor cross-scale mapping, strict anti-pollution commit filtering,
 * and bounded LRU retention without any Android, I/O, or reflection dependencies.
 */
public final class UsbDacVolumeMemoryStateMachine {
    public static final int MAX_REMEMBERED_DACS = 32;
    public static final int MIN_SCALE_MAX = 5;
    public static final int CAP_PERCENT = 60;

    public enum CommitSource {
        EXPLICIT_SLIDER,
        CONFIRMED_USER_STEP,
        EXPLICIT_TAIL_MUTE,
        AUTOMATIC_OR_SYSTEM
    }

    public record DacIdentity(
            String storageKey,
            int vendorId,
            int productId,
            String serialNumber,
            String manufacturerName,
            String productName,
            String displayName) {

        public static DacIdentity of(
                int vendorId,
                int productId,
                String serialNumber,
                String manufacturerName,
                String productName) {
            if (vendorId <= 0 || vendorId > 0xffff || productId < 0 || productId > 0xffff) {
                return null;
            }
            int vid = vendorId;
            int pid = productId;
            String validSerial = sanitizeSerial(serialNumber);
            String cleanMfg = cleanToken(manufacturerName);
            String cleanProduct = cleanToken(productName);
            String key = validSerial != null
                    ? String.format(Locale.ROOT, "sn:%04x:%04x:%s", vid, pid, validSerial)
                    : String.format(Locale.ROOT, "id:%04x:%04x:%s:%s", vid, pid, cleanMfg, cleanProduct);
            String display = buildDisplayName(vid, pid, manufacturerName, productName);
            return new DacIdentity(
                    key,
                    vid,
                    pid,
                    validSerial,
                    trimOrEmpty(manufacturerName),
                    trimOrEmpty(productName),
                    display);
        }
    }

    public record RememberedVolume(
            int value,
            int max,
            boolean muted,
            long updatedAtMs,
            String displayName) {

        public RememberedVolume {
            if (max < MIN_SCALE_MAX) {
                throw new IllegalArgumentException("max must be >= " + MIN_SCALE_MAX + ", got " + max);
            }
            if (value < 0 || value > max) {
                throw new IllegalArgumentException("value out of range: " + value + "/" + max);
            }
            if (muted != (value == 0)) {
                throw new IllegalArgumentException("muted must equal (value == 0)");
            }
            displayName = trimOrEmpty(displayName);
        }

        public static RememberedVolume ofOrNull(
                int value, int max, boolean muted, long updatedAtMs, String displayName) {
            if (max < MIN_SCALE_MAX || value < 0 || value > max || muted != (value == 0)) {
                return null;
            }
            return new RememberedVolume(value, max, muted, updatedAtMs, displayName);
        }
    }

    public record RestoreDecision(
            int level,
            int max,
            boolean pendingFirstProof,
            boolean restoredFromMemory,
            boolean restoredMuted,
            boolean capped) {}

    private final LinkedHashMap<String, RememberedVolume> entries = new LinkedHashMap<>();

    public static RestoreDecision unseenDecision(
            int currentMax, boolean routeAndMuteKnown, boolean userOrSystemMuted) {
        int max = Math.max(MIN_SCALE_MAX, currentMax);
        if (userOrSystemMuted) {
            return new RestoreDecision(0, max, false, false, false, false);
        }
        if (!routeAndMuteKnown) {
            return new RestoreDecision(0, max, true, false, false, false);
        }
        return new RestoreDecision(1, max, false, false, false, false);
    }

    public static int capLevel(int currentMax) {
        int max = Math.max(MIN_SCALE_MAX, currentMax);
        return Math.max(1, (int) (max * (long) CAP_PERCENT / 100L));
    }

    public RestoreDecision resolveInitialLevel(
            DacIdentity identity,
            int currentMax,
            boolean routeAndMuteKnown,
            boolean userOrSystemMuted,
            boolean rememberEnabled,
            boolean capAt60Percent) {
        int max = Math.max(MIN_SCALE_MAX, currentMax);
        RememberedVolume saved = (rememberEnabled && identity != null)
                ? entries.get(identity.storageKey())
                : null;
        if (saved == null) {
            return unseenDecision(max, routeAndMuteKnown, userOrSystemMuted);
        }
        if (userOrSystemMuted || saved.muted()) {
            return new RestoreDecision(0, max, false, true, saved.muted(), false);
        }
        if (!routeAndMuteKnown) {
            return new RestoreDecision(0, max, true, false, false, false);
        }
        int mapped;
        if (saved.max() == max) {
            mapped = saved.value();
        } else {
            mapped = (int) ((long) saved.value() * max / saved.max());
            mapped = Math.max(1, Math.min(max, mapped));
        }
        int restored = mapped;
        boolean capped = false;
        if (capAt60Percent) {
            int cap = capLevel(max);
            if (restored > cap) {
                restored = cap;
                capped = true;
            }
        }
        return new RestoreDecision(restored, max, false, true, false, capped);
    }

    public boolean recordUserCommittedVolume(
            DacIdentity identity,
            CommitSource source,
            boolean rememberEnabled,
            boolean verifiedOwner,
            int value,
            int max,
            boolean muted,
            long nowMs) {
        if (!rememberEnabled || identity == null || !verifiedOwner || source == null
                || source == CommitSource.AUTOMATIC_OR_SYSTEM) {
            return false;
        }
        if (source == CommitSource.EXPLICIT_TAIL_MUTE && (value != 0 || !muted)) {
            return false;
        }
        RememberedVolume next = RememberedVolume.ofOrNull(value, max, muted, nowMs, identity.displayName());
        if (next == null) {
            return false;
        }
        String key = identity.storageKey();
        entries.remove(key);
        entries.put(key, next);
        evictOverflow();
        return true;
    }

    public RememberedVolume lookup(DacIdentity identity) {
        return identity == null ? null : entries.get(identity.storageKey());
    }

    public int count() {
        return entries.size();
    }

    public int clear() {
        int removed = entries.size();
        entries.clear();
        return removed;
    }

    public Map<String, RememberedVolume> snapshot() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(entries));
    }

    public void loadEntries(Map<String, RememberedVolume> loaded) {
        entries.clear();
        if (loaded == null || loaded.isEmpty()) {
            return;
        }
        List<Map.Entry<String, RememberedVolume>> valid = new ArrayList<>();
        for (Map.Entry<String, RememberedVolume> entry : loaded.entrySet()) {
            String key = entry.getKey();
            RememberedVolume vol = entry.getValue();
            if (key == null || key.trim().isEmpty() || vol == null) {
                continue;
            }
            valid.add(entry);
        }
        valid.sort(Comparator.comparingLong(e -> e.getValue().updatedAtMs()));
        int start = Math.max(0, valid.size() - MAX_REMEMBERED_DACS);
        for (int i = start; i < valid.size(); i++) {
            Map.Entry<String, RememberedVolume> entry = valid.get(i);
            entries.put(entry.getKey(), entry.getValue());
        }
    }

    private void evictOverflow() {
        while (entries.size() > MAX_REMEMBERED_DACS) {
            String oldestKey = null;
            long oldestTs = Long.MAX_VALUE;
            for (Map.Entry<String, RememberedVolume> entry : entries.entrySet()) {
                long ts = entry.getValue().updatedAtMs();
                if (oldestKey == null || ts < oldestTs) {
                    oldestKey = entry.getKey();
                    oldestTs = ts;
                }
            }
            if (oldestKey == null) {
                break;
            }
            entries.remove(oldestKey);
        }
    }

    static String sanitizeSerial(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F || Character.isISOControl(c)) {
                return null;
            }
        }
        if ("unknown".equalsIgnoreCase(trimmed) || "null".equalsIgnoreCase(trimmed) || isAllZeros(trimmed)) {
            return null;
        }
        // Properties escapes punctuation. Lossy replacement or truncation here
        // would alias different serials and could restore another DAC's gain.
        return trimmed;
    }

    static String cleanToken(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(trimmed.length(), 64));
        boolean prevUnderscore = false;
        for (int i = 0; i < trimmed.length() && out.length() < 64; i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F || Character.isISOControl(c)) {
                continue;
            }
            if (Character.isLetterOrDigit(c) || c == '.' || c == '-' || c == '_') {
                out.append(c);
                prevUnderscore = (c == '_');
            } else if (!prevUnderscore && out.length() > 0) {
                out.append('_');
                prevUnderscore = true;
            }
        }
        int end = out.length();
        while (end > 0 && out.charAt(end - 1) == '_') {
            end--;
        }
        return out.substring(0, end);
    }

    private static boolean isAllZeros(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) != '0') {
                return false;
            }
        }
        return !value.isEmpty();
    }

    private static String trimOrEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static String buildDisplayName(int vid, int pid, String manufacturerName, String productName) {
        String prod = trimOrEmpty(productName);
        if (!prod.isEmpty()) {
            return prod;
        }
        String mfg = trimOrEmpty(manufacturerName);
        if (!mfg.isEmpty()) {
            return mfg;
        }
        return String.format(Locale.ROOT, "USB DAC (%04X:%04X)", vid, pid);
    }
}
