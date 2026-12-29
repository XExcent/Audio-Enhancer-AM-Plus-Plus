package com.excent.audioenhancer;

/** Shared audio codec constants, format classification, and display formatting helpers. */
public final class AudioFormatUtil {
    static final class AudioCodecs {
        final String alac;
        final String aacLc;
        final String heAac;
        final String eac3Joc;

        AudioCodecs(String alac, String aacLc, String heAac, String eac3Joc) {
            this.alac = alac;
            this.aacLc = aacLc;
            this.heAac = heAac;
            this.eac3Joc = eac3Joc;
        }

        static AudioCodecs load(ClassLoader loader) {
            try {
                Class<?> c = Class.forName("com.apple.android.music.playback.player.AudioCodec", false, loader);
                return new AudioCodecs(
                        stringField(c, "AUDIO_CODEC_ALAC", "alac"),
                        stringField(c, "AUDIO_CODEC_AAC_LC", "mp4a.40.2"),
                        stringField(c, "AUDIO_CODEC_HE_AAC", "mp4a.40.5"),
                        stringField(c, "AUDIO_CODEC_EAC3_JOC", "ec-3"));
            } catch (Throwable ignored) {
                return new AudioCodecs("alac", "mp4a.40.2", "mp4a.40.5", "ec-3");
            }
        }

        private static String stringField(Class<?> owner, String name, String fallback) {
            try {
                Object val = owner.getField(name).get(null);
                return val instanceof String && !((String) val).isEmpty() ? (String) val : fallback;
            } catch (Throwable ignored) {
                return fallback;
            }
        }
    }

    private AudioFormatUtil() {}

    public static boolean isDolby(String mime, String codecs) {
        return "audio/eac3-joc".equals(mime)
                || "audio/eac3".equals(mime)
                || "audio/ac3".equals(mime)
                || "ec-3".equals(codecs)
                || "ac-3".equals(codecs);
    }

    public static boolean isAlac(String mime, String codecs, String alacCodec) {
        return "audio/alac".equals(mime)
                || "alac".equals(codecs)
                || (alacCodec != null && alacCodec.equals(codecs));
    }

    public static boolean isAac(String mime, String codecs) {
        return "audio/mp4a-latm".equals(mime)
                || "audio/mp4a".equals(mime)
                || "audio/aac".equals(mime)
                || (codecs != null && codecs.startsWith("mp4a"));
    }

    static MenuQualityTier classifyTier(String mime, String codecs, String alacCodec, int hz, int bps) {
        if (isDolby(mime, codecs)) return MenuQualityTier.ATMOS;
        if (isAlac(mime, codecs, alacCodec)) return hz > 48000 ? MenuQualityTier.HI_RES : MenuQualityTier.LOSSLESS;
        if (isAac(mime, codecs)) return (bps > 0 && bps < 256000) ? MenuQualityTier.EFFICIENT : MenuQualityTier.HIGH;
        return MenuQualityTier.OTHER;
    }

    static MenuQualityTier adaptMode(Mode mode, String mime, String codecs, int hz, int bps) {
        if (mode != null) {
            switch (mode) {
                case EFFICIENT: return MenuQualityTier.EFFICIENT;
                case HIGH: return MenuQualityTier.HIGH;
                case LOSSLESS: return MenuQualityTier.LOSSLESS;
                case HI_RES: return MenuQualityTier.HI_RES;
                case ATMOS: return MenuQualityTier.ATMOS;
            }
        }
        return classifyTier(mime, codecs, "alac", hz, bps);
    }

    static String displayCodec(String mime, String codecs, String alacCodec) {
        if ("audio/eac3-joc".equals(mime) || "ec-3".equals(codecs)) return "Dolby Atmos";
        if ("audio/eac3".equals(mime) || "audio/ac3".equals(mime) || "ac-3".equals(codecs)) return "Dolby Audio";
        if (isAlac(mime, codecs, alacCodec)) return "ALAC";
        if (isAac(mime, codecs)) return "AAC";
        return codecs != null && !codecs.isEmpty() ? codecs : mime;
    }

    static String formatSpecLine(String label, int hz, int bits, int bps) {
        StringBuilder out = new StringBuilder(label);
        if (hz > 0) out.append(" · ").append(hz).append(" Hz");
        if (bits > 0) out.append(" · ").append(bits).append(" bit");
        if (bps > 0) out.append(" · ").append(bps / 1000).append(" kb/s");
        return out.toString();
    }

    static String describeToastLabel(Mode mode, String mime, String codecs, String alacCodec, int hz, int bps) {
        if ("audio/eac3-joc".equals(mime) || mode == Mode.ATMOS) return "空间音频 · Dolby Atmos";
        if ("audio/eac3".equals(mime) || "audio/ac3".equals(mime) || "ec-3".equals(codecs) || "ac-3".equals(codecs)) {
            return "空间音频 · Dolby Audio";
        }
        if (isAlac(mime, codecs, alacCodec)) return hz > 48000 ? "高解析度无损" : "无损";
        if (isAac(mime, codecs)) return bps <= 0 ? "AAC" : bps >= 256000 ? "高质量 AAC" : "高效 AAC";
        return mime != null ? mime : "未知格式";
    }
}
