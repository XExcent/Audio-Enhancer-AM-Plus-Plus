package local.ampp.quality;

enum Mode {
    ORIGINAL("跟随 Apple Music", (String) null),
    EFFICIENT("高效 AAC", "HIGH_EFFICIENCY"),
    HIGH("高音质 AAC", "HIGH_QUALITY"),
    LOSSLESS("无损 ALAC（最高 48 kHz）", "LOSSLESS"),
    HI_RES("高解析度无损 ALAC（高于 48 kHz）", "HIGH_RES_LOSSLESS"),
    ATMOS("杜比全景声（Dolby Atmos）", "LOSSLESS"),
    ATMOS_LOSSLESS("杜比优先，回退无损", LOSSLESS),
    ATMOS_HI_RES("杜比优先，回退高解析度无损", HI_RES);

    final String label, quality;
    final Mode fallback;

    Mode(String label, String quality) {
        this.label = label;
        this.quality = quality;
        this.fallback = null;
    }

    Mode(String label, Mode fallback) {
        this.label = label;
        this.quality = fallback.quality;
        this.fallback = fallback;
    }

    Mode primary() { return fallback == null ? this : ATMOS; }

    boolean matches(boolean aac, boolean alac, boolean joc, int rate, int bitrate) {
        switch (this) {
            case EFFICIENT: return aac && bitrate > 0 && bitrate < 256000;
            case HIGH: return aac && bitrate >= 256000;
            case LOSSLESS: return alac && rate > 0 && rate <= 48000;
            case HI_RES: return alac && rate > 48000;
            case ATMOS: return joc;
            default: return false;
        }
    }

    boolean enhanced() { return this == LOSSLESS || this == HI_RES || primary() == ATMOS; }
}
