package com.excent.audioenhancer.host;

import com.excent.audioenhancer.AudioFormatUtil;
import com.excent.audioenhancer.Mode;
import com.excent.audioenhancer.Settings;
import java.util.EnumMap;
import java.util.Objects;

/**
 * Host Anti-Corruption Layer helpers for classifying ExoPlayer {@code Format} instances and
 * ranking audio {@code TrackCandidate}s without leaking reflection into domain logic.
 */
public final class SelectionTrackClassifier {
    private SelectionTrackClassifier() {}

    public record Media(long queue, String id, String title, String artist, int type, int asset, boolean downloaded) {}
    public record AudioFormat(Mode mode, String mime, String codecs, int rate, int bits, int bitrate, int channels) {}
    public static Media media(SelectionHostTargets t, long queueId, Object mediaItem) throws Exception {
        int mediaType = (int) t.itemGetType.invoke(mediaItem);
        int dlType = (int) t.itemGetDownloadMediaAssetType.invoke(mediaItem);
        // Trust actual on-disk asset presence rather than LibraryMediaItem.isDownloadedAsset(),
        // which only checks non-empty downloadLocation and produces false positives on un-downloaded items.
        boolean downloaded = dlType == 1 || dlType == 2;
        String subId = SelectionTrackClassifier.resolveStoreId(t, mediaItem);
        String title = (String) t.itemGetTitle.invoke(mediaItem);
        String artist = (String) t.itemGetArtistName.invoke(mediaItem);
        return new Media(queueId, subId, title, artist, mediaType, dlType, downloaded);
    }

    public static AudioFormat format(SelectionHostTargets t, Object selector, Object format) throws Exception {
        if (format == null) return null;
        Mode mode = SelectionTrackClassifier.classifyFormat(t, selector, format);
        String mime = (String) t.formatSampleMimeType.get(format);
        String codecs = (String) t.formatCodecs.get(format);
        int hz = t.formatSampleRate.getInt(format);
        int bits = t.formatBitDepth == null ? 0 : t.formatBitDepth.getInt(format);
        int bps = t.formatBitrate.getInt(format);
        int ch = t.formatChannelCount.getInt(format);
        return new AudioFormat(mode, mime, codecs, hz, bits, bps, ch);
    }

    public static final class TrackCandidate {
        public final int renderer;
        public final Object group;
        public final int index;
        public final Object format;
        public final int rate;
        public final int depth;
        public final int bitrate;
        public final boolean idleRenderer;
        public final Class<?> rendererClass;

        public TrackCandidate(
                int renderer,
                Object group,
                int index,
                Object format,
                int rate,
                int depth,
                int bitrate,
                boolean idleRenderer,
                Class<?> rendererClass) {
            this.renderer = renderer;
            this.group = group;
            this.index = index;
            this.format = format;
            this.rate = rate;
            this.depth = depth;
            this.bitrate = bitrate;
            this.idleRenderer = idleRenderer;
            this.rendererClass = rendererClass;
        }

        public boolean shouldReplace(
                int hz, int bits, int bps, boolean idle, boolean preferIdle, Class<?> candidateRendererClass) {
            if (hz != rate) return hz > rate;
            if (bits != depth) return bits > depth;
            if (bps != bitrate) return bps > bitrate;
            return preferIdle && idle && !idleRenderer && Objects.equals(rendererClass, candidateRendererClass);
        }

        public boolean shouldReplaceForApply(
                int hz, int bits, int bps, int candidateRenderer, int preferredRenderer) {
            if (hz != rate) return hz > rate;
            if (bits != depth) return bits > depth;
            if (bps != bitrate) return bps > bitrate;
            return preferredRenderer >= 0 && candidateRenderer == preferredRenderer && renderer != preferredRenderer;
        }
    }

    public static long extractPeriodUid(SelectionHostTargets t, Object periodId) throws Exception {
        if (periodId == null) return -1L;
        Object uid = t.periodUid.get(periodId);
        return uid instanceof Long ? (Long) uid : -1L;
    }

    public static String resolveStoreId(SelectionHostTargets t, Object mediaItem) throws Exception {
        String subId = (String) t.itemGetSubscriptionStoreId.invoke(mediaItem);
        if (subId != null && subId.matches("[0-9]+")) return subId;
        String playId = (String) t.itemGetPlaybackStoreId.invoke(mediaItem);
        return (playId != null && !playId.isEmpty()) ? playId : subId;
    }

    public static String resolveNumericStoreId(SelectionHostTargets t, Object mediaItem) throws Exception {
        String id = resolveStoreId(t, mediaItem);
        return (id != null && id.matches("[0-9]+")) ? id : null;
    }

    public static boolean isAlacFormat(SelectionHostTargets t, Object format) throws Exception {
        if (t.isAlac != null && (boolean) t.isAlac.invoke(null, format)) return true;
        return AudioFormatUtil.isAlac(
                (String) t.formatSampleMimeType.get(format),
                (String) t.formatCodecs.get(format),
                null);
    }

    public static Mode classifyFormat(SelectionHostTargets t, Object selector, Object format) throws Exception {
        String mime = (String) t.formatSampleMimeType.get(format);
        String codecs = (String) t.formatCodecs.get(format);
        boolean aac = t.isAac != null ? (boolean) t.isAac.invoke(null, format) : AudioFormatUtil.isAac(mime, codecs);
        boolean alac = isAlacFormat(t, format);
        boolean atmos = selector != null && t.isDolbyAtmosStream != null
                ? (boolean) t.isDolbyAtmosStream.invoke(selector, format)
                : AudioFormatUtil.isDolby(mime, codecs);
        int rate = t.formatSampleRate.getInt(format);
        int bps = t.formatBitrate.getInt(format);
        for (Mode tier : Settings.TIERS) {
            if (tier.matches(aac, alac, atmos, rate, bps)) return tier;
        }
        return null;
    }

    public static boolean matchesMode(
            SelectionHostTargets t, Mode mode, Object selector, Object format) throws Exception {
        String mime = (String) t.formatSampleMimeType.get(format);
        String codecs = (String) t.formatCodecs.get(format);
        boolean aac = t.isAac != null ? (boolean) t.isAac.invoke(null, format) : AudioFormatUtil.isAac(mime, codecs);
        boolean atmos = selector != null && t.isDolbyAtmosStream != null
                ? (boolean) t.isDolbyAtmosStream.invoke(selector, format)
                : AudioFormatUtil.isDolby(mime, codecs);
        return mode.matches(
                aac,
                isAlacFormat(t, format),
                atmos,
                t.formatSampleRate.getInt(format),
                t.formatBitrate.getInt(format));
    }

    public static Mode pickBestStereoCandidateMode(
            EnumMap<Mode, TrackCandidate> candidates, Mode preferred, Settings.Route autoRoute) {
        if (preferred != null && preferred != Mode.ATMOS && candidates.containsKey(preferred)) {
            return preferred;
        }
        if (autoRoute != null) {
            for (Mode tier : autoRoute.active()) {
                if (tier != Mode.ATMOS && candidates.containsKey(tier)) return tier;
            }
        }
        for (Mode tier : Settings.TIERS) {
            if (tier != Mode.ATMOS && candidates.containsKey(tier)) return tier;
        }
        return null;
    }
}
