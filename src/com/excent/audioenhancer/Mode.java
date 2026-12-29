package com.excent.audioenhancer;

public enum Mode {
    EFFICIENT("高效", "HIGH_EFFICIENCY"),
    HIGH("高质量", "HIGH_QUALITY"),
    LOSSLESS("无损", "LOSSLESS"),
    HI_RES("高解析度无损", "HIGH_RES_LOSSLESS"),
    ATMOS("空间音频", "LOSSLESS");

    final String label;
    public final String quality;

    Mode(String label, String quality) {
        this.label = label;
        this.quality = quality;
    }

    public boolean matches(boolean aac, boolean alac, boolean joc, int rate, int bitrate) {
        switch (this) {
            case EFFICIENT: return aac && bitrate > 0 && bitrate < 256000;
            case HIGH: return aac && bitrate >= 256000;
            case LOSSLESS: return alac && rate > 0 && rate <= 48000;
            case HI_RES: return alac && rate > 48000;
            case ATMOS: return joc;
            default: return false;
        }
    }
}
