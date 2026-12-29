package com.excent.audioenhancer.coordinator;

import com.excent.audioenhancer.Mode;
import com.excent.audioenhancer.Settings;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Pure level-triggered cross-module policy reducer for AudioEnhancer.
 *
 * <p>Computes effective SpatialEnhancer outbound policy, USB native-Dolby bypass decisions,
 * level-triggered USB track-reselection requirements, Sing position-correction eligibility, and
 * feature module lifecycle requirements strictly from current immutable {@code Facts} snapshots
 * (zero locks, zero Android I/O, zero reflection, zero historical edge flags, order-invariant).
 */
public final class PluginPolicyReducer {
    public static final String POLICY_PREFER = "AUTO_PREFER";
    public static final String POLICY_DEFER = "AUTO_DEFER";
    public static final String POLICY_FOLLOW = "FOLLOW_NATIVE";
    public static final String POLICY_ATMOS = "MANUAL_ATMOS";
    public static final String POLICY_STEREO = "MANUAL_STEREO";
    public static final String POLICY_BYPASS = "NATIVE_BYPASS";
    public static final String POLICY_SING = "SING_BLOCKED";

    private PluginPolicyReducer() {}

    /** Immutable snapshot of current track &amp; per-session user selection state. */
    public record TrackPolicyFacts(
            boolean hasSnapshot,
            boolean hasItem,
            boolean streamingAutoEligible,
            boolean singStereoOnly,
            boolean nativeBypassed,
            boolean switching,
            boolean failedSpatial,
            boolean encodedDolby,
            boolean hasFormat,
            Mode manualMode,
            Collection<Mode> availableModes, boolean needsStereoForSing) {
        public TrackPolicyFacts {
            availableModes = availableModes == null ? List.of() : List.copyOf(availableModes);
        }

        public static TrackPolicyFacts empty() {
            return new TrackPolicyFacts(
                    false, false, false, false, false, false, false, false, false, null, List.of(), false);
        }
    }

    /** Immutable snapshot of current USB, Dolby, and user route preference capabilities. */
    public record CapabilityPolicyFacts(
            boolean automaticQualityEnabled,
            boolean usbExclusiveActive,
            boolean usbSystemFallbackAllowed,
            boolean deferSpatialForUsb,
            boolean softwareDolbySupported,
            Settings.Route activeRoute) {}

    /** Only the Sing facts relevant to other features cross the boundary. */
    public enum SingState { OFF, ACTIVE, TRANSITION }
    public enum Correction { NONE, SING, PRELOAD, USB }

    public record EffectivePolicy(
            String spatialPolicy,
            boolean usbNativeDolbyAllowed,
            boolean bypassUsbForNativeDolby,
            boolean usbReselectionNeeded) {}

    public record PlaybackPlan(EffectivePolicy policy, Correction correction) {}

    /** Exactly one owner can repair a given target. Local owners still check their receipts. */
    public static PlaybackPlan plan(TrackPolicyFacts track, CapabilityPolicyFacts cap,
                                    SingState sing, boolean stalePeriod) {
        EffectivePolicy policy = derive(track, cap);
        Correction action = Correction.NONE;
        if (!track.switching() && sing != SingState.TRANSITION) {
            if (sing == SingState.ACTIVE && track.needsStereoForSing()) action = Correction.SING;
            else if (stalePeriod) action = Correction.PRELOAD;
            else if (policy.usbReselectionNeeded()) action = Correction.USB;
        }
        return new PlaybackPlan(policy, action);
    }

    /** Pure level-triggered derivation of combined SpatialEnhancer &amp; USB Dolby routing policy. */
    public static EffectivePolicy derive(TrackPolicyFacts track, CapabilityPolicyFacts cap) {
        Objects.requireNonNull(track, "track");
        Objects.requireNonNull(cap, "cap");
        String spatial = deriveSpatialPolicy(track, cap);
        boolean allowNativeDolby = cap.usbExclusiveActive() && cap.usbSystemFallbackAllowed();
        boolean bypassUsb =
                allowNativeDolby
                        && track.hasSnapshot()
                        && track.hasItem()
                        && !track.singStereoOnly()
                        && track.encodedDolby();
        boolean reselectUsb = needsUsbReselection(track, cap);
        return new EffectivePolicy(spatial, allowNativeDolby, bypassUsb, reselectUsb);
    }

    /** Pure level-triggered SpatialEnhancer wire policy derivation. */
    public static String deriveSpatialPolicy(TrackPolicyFacts track, CapabilityPolicyFacts cap) {
        if (!track.hasSnapshot()) {
            return (cap.automaticQualityEnabled() || cap.deferSpatialForUsb())
                    ? POLICY_DEFER
                    : POLICY_FOLLOW;
        }
        if (track.singStereoOnly()) return POLICY_SING;
        if (cap.deferSpatialForUsb()) return POLICY_DEFER;
        if (track.nativeBypassed()) return POLICY_BYPASS;
        if (track.manualMode() != null) {
            if (track.manualMode() != Mode.ATMOS) return POLICY_STEREO;
            return cap.softwareDolbySupported() ? POLICY_ATMOS : POLICY_DEFER;
        }
        if (track.failedSpatial()) return POLICY_DEFER;
        if (!cap.automaticQualityEnabled()) return POLICY_FOLLOW;
        boolean prefer =
                track.hasItem()
                        && track.streamingAutoEligible()
                        && cap.softwareDolbySupported()
                        && preferSpatial(cap.activeRoute(), track.availableModes());
        return prefer ? POLICY_PREFER : POLICY_DEFER;
    }

    /**
     * Pure tier-priority evaluation: returns {@code true} iff {@link Mode#ATMOS} outranks every
     * currently satisfiable stereo tier in {@code route}.
     */
    public static boolean preferSpatial(Settings.Route route, Collection<Mode> availableModes) {
        if (route == null) return false;
        Collection<Mode> modes = availableModes == null ? List.of() : availableModes;
        for (Mode tier : route.active()) {
            if (tier == Mode.ATMOS) return true;
            if (modes.isEmpty()) return false;
            if (modes.contains(tier)) return false;
        }
        return false;
    }

    /**
     * Pure level-triggered decision on whether the current track's selected/actual format conflicts
     * with the active USB spatial policy and requires a bounded host reselection.
     *
     * <p>Depends strictly on current facts (no historical {@code previouslySystem} edge flags):
     * <ul>
     *   <li>Encoded Dolby while USB disallows native fallback always requires stereo reselection.</li>
     *   <li>Stereo while USB allows native fallback requests Atmos only when automatic quality is
     *       enabled, Atmos is present and outranks stereo, and the user has neither manually pinned
     *       stereo nor bypassed automatic selection.</li>
     * </ul>
     */
    public static boolean needsUsbReselection(TrackPolicyFacts track, CapabilityPolicyFacts cap) {
        if (!cap.usbExclusiveActive()
                || !track.hasSnapshot()
                || !track.hasItem()
                || !track.streamingAutoEligible()
                || !track.hasFormat()) {
            return false;
        }
        if (track.encodedDolby()) {
            return !cap.usbSystemFallbackAllowed();
        }
        return !track.singStereoOnly()
                && cap.usbSystemFallbackAllowed()
                && cap.automaticQualityEnabled()
                && track.manualMode() == null
                && !track.nativeBypassed()
                && track.availableModes().contains(Mode.ATMOS)
                && preferSpatial(cap.activeRoute(), track.availableModes());
    }

    /** Pure eligibility check for post-Sing manual mic-off seek correction. */
    public static boolean canCorrectSingPosition(
            boolean sameActiveQueueItem,
            boolean switching,
            boolean singStereoOnly,
            boolean playingDolby,
            boolean seActive,
            String sePhase,
            String currentSpatialPolicy) {
        if (!sameActiveQueueItem || switching || singStereoOnly || playingDolby) return false;
        if (seActive || "RESOLVING".equals(sePhase) || "STARTING".equals(sePhase)) return false;
        return !POLICY_ATMOS.equals(currentSpatialPolicy)
                && !POLICY_PREFER.equals(currentSpatialPolicy);
    }

    public static boolean isInteractiveMenuEnabled(Settings settings) {
        return settings != null
                && (settings.enabled(Settings.Feature.QUICK_MENU)
                        || settings.enabled(Settings.Feature.FAST_MENU));
    }

    public static boolean needsNetworkWatch(
            boolean closed, Settings settings, boolean externalSpatialReady) {
        return !closed
                && settings != null
                && settings.checked(Settings.Feature.QUALITY)
                && externalSpatialReady;
    }

    public static boolean needsStreamSelection(
            boolean automaticQuality,
            boolean interactiveMenu,
            boolean singGuard,
            boolean usbExclusiveActive) {
        return automaticQuality || interactiveMenu || singGuard || usbExclusiveActive;
    }

    public static boolean needsMenuIntegration(
            Settings settings, boolean externalSpatialActive, boolean deferSpatialForUsb) {
        if (settings != null
                && (isInteractiveMenuEnabled(settings)
                        || settings.enabled(Settings.Feature.EXTENDED_BADGE))) {
            return true;
        }
        return externalSpatialActive && !deferSpatialForUsb;
    }

    public static boolean needsLyricsTimer(
            Settings settings, boolean singActive, boolean interactiveMenu) {
        return singActive
                || interactiveMenu
                || (settings != null && settings.checked(Settings.Feature.KEEP_LYRICS_CONTROLS));
    }
}
