package com.excent.audioenhancer.ui.chrome;

/**
 * Single pure arbitrator for the shared Apple Music player quality / karaoke badge slot and Sing
 * lyrics-slider motion indicator.
 *
 * <p>Evaluates a total deterministic priority order across competing badge owners:
 * {@code SING_AVOIDANCE (GLOW / DIM) > EXTERNAL_SPATIAL_ATMOS > EXTENDED_BADGE > NATIVE_UNMODIFIED}.
 *
 * <p>100% pure JVM domain logic (zero Android View, Drawable, Handler, or reflection imports).
 */
public final class PlayerChromeArbitrator {
    private PlayerChromeArbitrator() {}

    /** Priority winner for the karaoke overlay slot. */
    public enum SingOverlayState {
        EMPTY,
        GLOW,
        DIM
    }

    /** Normalized quality tier independent of UI rendering models. */
    public enum QualityTier {
        NONE,
        EFFICIENT,
        HIGH,
        LOSSLESS,
        HI_RES,
        ATMOS,
        OTHER
    }

    /** Winner for the host quality badge binding slot. */
    public enum QualityBadgeMode {
        NATIVE_UNMODIFIED,
        PRESERVE_LOSSLESS,
        PRESERVE_HI_RES,
        EXTENDED_DOLBY,
        EXTENDED_HIGH_QUALITY,
        EXTENDED_STANDARD,
        SING_AVOIDANCE
    }

    /** Pure level-triggered resolution of the Sing karaoke slot overlay. */
    public static SingOverlayState resolveSingOverlay(
            boolean containerShown, boolean nativeKaraokeVisible, boolean singMicEnabled) {
        if (!containerShown) return SingOverlayState.EMPTY;
        if (nativeKaraokeVisible) return SingOverlayState.GLOW;
        if (singMicEnabled) return SingOverlayState.DIM;
        return SingOverlayState.EMPTY;
    }

    /** Pure level-triggered resolution of the player quality badge visual mode. */
    public static QualityBadgeMode resolveQualityBadgeMode(
            boolean extendedBadgesEnabled,
            boolean formatActive,
            QualityTier tier,
            boolean singAvoidanceActive,
            boolean externalDolbyOverride) {
        if (singAvoidanceActive) return QualityBadgeMode.SING_AVOIDANCE;
        if (externalDolbyOverride && formatActive && tier == QualityTier.ATMOS) {
            return QualityBadgeMode.EXTENDED_DOLBY;
        }
        if (!extendedBadgesEnabled || !formatActive || tier == null) {
            return QualityBadgeMode.NATIVE_UNMODIFIED;
        }
        return switch (tier) {
            case LOSSLESS -> QualityBadgeMode.PRESERVE_LOSSLESS;
            case HI_RES -> QualityBadgeMode.PRESERVE_HI_RES;
            case ATMOS -> QualityBadgeMode.EXTENDED_DOLBY;
            case HIGH -> QualityBadgeMode.EXTENDED_HIGH_QUALITY;
            case EFFICIENT -> QualityBadgeMode.EXTENDED_STANDARD;
            case NONE, OTHER -> QualityBadgeMode.NATIVE_UNMODIFIED;
        };
    }

    /** Resolved fallback format computed from Apple Music's native Y0 view-model fields. */
    public record FallbackBadgeFormat(QualityTier tier, String codec, int sampleRateHz, int bitDepth) {}

    /**
     * Pure fallback format resolution when ExoPlayer format callbacks arrive late relative to
     * Apple Music's native binding variant. Returns {@code null} when no fallback applies.
     */
    public static FallbackBadgeFormat resolveFallbackFormat(
            int nativeVariant, int y0BitDepth, int y0SampleRate, String y0Codec, boolean y0HasActiveTrack) {
        QualityTier tier = switch (nativeVariant) {
            case 2 -> QualityTier.LOSSLESS;
            case 3 -> QualityTier.HI_RES;
            case 4, 5 -> QualityTier.ATMOS;
            case 1 -> QualityTier.HIGH;
            case 0 -> y0HasActiveTrack ? QualityTier.EFFICIENT : QualityTier.NONE;
            default -> QualityTier.NONE;
        };
        if (tier == QualityTier.NONE) return null;
        String cleanCodec = (y0Codec != null && !y0Codec.isBlank()) ? y0Codec : switch (nativeVariant) {
            case 2, 3 -> "audio/alac";
            case 4 -> "audio/eac3-joc";
            case 5 -> "audio/eac3";
            default -> "audio/mp4a-latm";
        };
        return new FallbackBadgeFormat(tier, cleanCodec, Math.max(0, y0SampleRate), Math.max(0, y0BitDepth));
    }

    /**
     * Pure state machine governing whether the Sing slider emblem animates.
     * Animates only within [0, 320] ms of confirmed forward separated-frame progress while system
     * animations are enabled.
     */
    public static final class WaveMotionStateMachine {
        public static final long ACTIVE_WINDOW_MS = 320L;

        private long observedFrames = -1L;
        private long lastAdvanceMs = -1L;

        public void clear() { observedFrames = lastAdvanceMs = -1L; }

        public boolean step(long separatedFrames, long nowMs, boolean systemAnimationsEnabled) {
            if (separatedFrames != observedFrames) {
                lastAdvanceMs = (observedFrames >= 0L && separatedFrames > observedFrames) ? nowMs : -1L;
                observedFrames = separatedFrames;
            }
            if (!systemAnimationsEnabled || lastAdvanceMs < 0L) {
                return false;
            }
            long elapsed = nowMs - lastAdvanceMs;
            return elapsed >= 0L && elapsed <= ACTIVE_WINDOW_MS;
        }
    }
}
