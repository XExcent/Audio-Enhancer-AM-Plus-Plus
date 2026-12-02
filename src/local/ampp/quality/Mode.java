package local.ampp.quality;

enum Mode {
    ORIGINAL("跟随 Apple Music", null),
    EFFICIENT("高效 AAC", "HIGH_EFFICIENCY"),
    HIGH("高音质 AAC", "HIGH_QUALITY"),
    LOSSLESS("无损 ALAC（最高 48 kHz）", "LOSSLESS"),
    HI_RES("高解析度无损 ALAC（高于 48 kHz）", "HIGH_RES_LOSSLESS"),
    ATMOS("杜比全景声（Dolby Atmos）", "LOSSLESS");

    final String label, quality;
    Mode(String label, String quality) { this.label = label; this.quality = quality; }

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

    boolean enhanced() { return this == LOSSLESS || this == HI_RES || this == ATMOS; }
}
