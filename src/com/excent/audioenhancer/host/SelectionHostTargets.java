package com.excent.audioenhancer.host;

import static com.excent.audioenhancer.host.SelectionMembers.*;
import com.excent.audioenhancer.Mode;
import dev.amenhancer.plugin.api.PluginUnsupportedException;
import java.io.IOException;
import java.lang.reflect.*;
import java.util.*;

/** Resolved & verified 1626 reflection targets. */
public final class SelectionHostTargets {
    public final Map<Mode, Object> qualities;
    public final Object dolbyAlwaysOn;
    public final Object dolbyOff;

    // BaseMediaPlayerContext & MediaPlayerContext
    public final Method isConnectedToWifi;
    public final Method canMakeNetworkRequest;
    public final Method isEnhancedAudioEnabled;
    public final Method getAudioQualitySetting;
    public final Method getDolbyAtmosState;
    public final Method isLosslessEnabledBase;
    public final Method shouldStreamHlsAlways;
    public final Method getHlsVariant;
    public final Method getPreferredVariant;
    public final Method audioQualityGetValue;

    // HLS cache manifest pinning unblocking
    public final Method hlsGetDedicateDownloadedPlaylist;
    public final Field hlsFactoryDownloadInfo;
    public final Field hlsFactoryPlayerContext;
    public final Method hlsDownloadInfoIsValid;

    // TrackSelector family
    public final Class<?> playerTrackSelector;
    public final Field selectorPlayerContext;
    public final Field selectorTargetedFormats;
    public final Field selectorPlayer;
    public final Field selectorAudioCapabilities;
    public final Field selectorRenderers;
    public final Field selectorFadeControl;
    public final Method fadeControlIsCrossFadeEnabled;
    public final Method selectorShouldCrossFadeToNextItem;
    public final Method isAac;
    public final Method isAlac;
    public final Method isDolbyAtmosStream;
    public final Method getCurrentItem;
    public final Method selectorParseLong;
    public final Method findRenderer;
    public final Method mappingSelectTracks;
    public final Method getParameters;
    public final Method selectAllTracks;
    public final Method defaultSelectTracks;

    // ExoPlayer data types
    public final Constructor<?> definitionCtor;
    public final Constructor<?> audioTrackScoreCtor;
    public final Field trackGroupArrayLength;
    public final Field trackGroupLength;
    public final Field formatSampleRate;
    public final Field formatBitDepth;
    public final Field formatBitrate;
    public final Field formatChannelCount;
    public final Field formatSampleMimeType;
    public final Field formatCodecs;
    public final Field scoreWithinConstraints;
    public final Field exceedAudioConstraints;
    public final Field periodUid;
    public final Field periodWindowSeq;
    public final Field pairSecond;
    public final Method trackGroupArrayGet;
    public final Method trackGroupGetFormat;
    public final Method mappedRendererType;
    public final Method mappedTrackGroups;
    public final Method getRendererDisabled;
    public final Method rendererCapTrackType;
    public final Method rendererCapSupportsFormat;
    public final Method rendererGetState;
    public final Method selectionLength;
    public final Method selectionGetFormat;
    public final Method makeSourceError;
    public final boolean sourceErrorTakesCode;

    // PlayerMediaItem & PlayerQueueItem
    public final Method itemGetType;
    public final Method itemGetDownloadMediaAssetType;
    public final Method itemGetSubscriptionStoreId;
    public final Method itemGetPlaybackStoreId;
    public final Method itemGetTitle;
    public final Method itemGetArtistName;
    public final Method queueItemGetItem;
    public final Method queueItemGetPlaybackQueueId;

    // ExoMediaPlayer observation targets
    public final Class<?> exoMediaPlayer;
    public final Field exoPlaybackQueueId;
    public final Field exoPlaybackWindowCount;
    public final Field exoPlaybackState;
    public final Field exoPlayWhenReady;
    public final Field exoCurrentQueueItem;
    public final Field exoCurrentWindowDynamic;
    public final Field exoInnerPlayer;
    public final Field exoMediaSource;
    public final Field exoEventHandler;
    public final Field exoTrackSelector;
    public final Method exoGetCurrentPosition;
    public final Method exoGetDuration;
    public final Method exoOnAudioInputFormatChanged;
    public final boolean exoFormatHasPeriodArg;
    public final Method exoOnPositionDiscontinuity;
    public final Method exoOnTimelineChanged;
    public final Method exoOnPlayerStateChanged;
    public final Method exoOnPlaybackQueueChanged;
    public final Method exoPrepareQueue;
    public final Method exoStop;
    public final Method exoRelease;

    // Optional/verified reload targets (nullable with concrete evidence if missing)
    public final SelectionReloadTargets reload;
    public final String reloadUnavailableReason;

    private SelectionHostTargets(ClassLoader loader) throws Exception {
        Class<?> base = load(loader, PLAY + "player.BaseMediaPlayerContext");
        Class<?> quality = load(loader, PLAY + "model.AudioQuality");
        Class<?> dolby = load(loader, PLAY + "model.DolbyAtmosState");

        dolbyAlwaysOn = dolby.getField("ALWAYS_ON").get(null);
        dolbyOff = dolby.getField("OFF").get(null);
        EnumMap<Mode, Object> bindings = new EnumMap<>(Mode.class);
        for (Mode tier : Mode.values()) {
            bindings.put(tier, quality.getField(tier.quality).get(null));
        }
        qualities = Collections.unmodifiableMap(bindings);
        isConnectedToWifi = method(base, "isConnectedToWifi");
        canMakeNetworkRequest = method(base, "canMakeNetworkRequestWithCurrentConditions");
        isEnhancedAudioEnabled = method(base, "isEnhancedAudioEnabled");
        getAudioQualitySetting = method(base, "getAudioQualitySetting");
        getDolbyAtmosState = method(base, "getDolbyAtmosState");
        isLosslessEnabledBase = method(base, "isLosslessEnabled");
        shouldStreamHlsAlways = method(base, "shouldStreamHlsAlways");
        getHlsVariant = method(base, "getHlsVariant", boolean.class);
        getPreferredVariant = method(base, "getPreferredVariant", boolean.class);
        audioQualityGetValue = method(quality, "getValue");

        Class<?> hlsDataSourceFactory = optionalLoad(loader, PLAY + "player.datasource.PlayerHlsDataSourceFactory");
        Class<?> hlsDownloadInfo = optionalLoad(loader, PLAY + "util.HlsDownloadInfo");
        Method hlsPlaylist = hlsDataSourceFactory != null
                ? optionalMethod(hlsDataSourceFactory, "getDedicateDownloadedPlaylist") : null;
        Field hlsInfoField = hlsDataSourceFactory != null ? optionalField(hlsDataSourceFactory, "hlsDownloadInfo") : null;
        Field hlsPcField = hlsDataSourceFactory != null ? optionalField(hlsDataSourceFactory, "playerContext") : null;
        Method hlsValid = hlsDownloadInfo != null ? optionalMethod(hlsDownloadInfo, "isValid") : null;
        if (hlsPlaylist != null && hlsInfoField != null && hlsPcField != null && hlsValid != null) {
            hlsGetDedicateDownloadedPlaylist = hlsPlaylist;
            hlsFactoryDownloadInfo = hlsInfoField;
            hlsFactoryPlayerContext = hlsPcField;
            hlsDownloadInfoIsValid = hlsValid;
        } else {
            hlsGetDedicateDownloadedPlaylist = null;
            hlsFactoryDownloadInfo = null;
            hlsFactoryPlayerContext = null;
            hlsDownloadInfoIsValid = null;
        }

        playerTrackSelector = load(loader, PLAY + "player.PlayerTrackSelector");
        Class<?> mapping = load(loader, EXO + "trackselection.MappingTrackSelector");
        Class<?> defaultSelector = load(loader, SELECT);
        Class<?> mapped = load(loader, EXO + "trackselection.MappingTrackSelector$MappedTrackInfo");
        Class<?> group = load(loader, EXO + "source.TrackGroup");
        Class<?> groups = load(loader, EXO + "source.TrackGroupArray");
        Class<?> format = load(loader, EXO + "Format");
        Class<?> params = load(loader, SELECT + "$Parameters");
        Class<?> period = load(loader, EXO + "source.MediaSource$MediaPeriodId");
        Class<?> timeline = load(loader, EXO + "Timeline");
        Class<?> rendererCap = load(loader, EXO + "RendererCapabilities");
        Class<?> renderer = load(loader, EXO + "Renderer");
        Class<?> rendererCapArray = Array.newInstance(rendererCap, 0).getClass();
        Class<?> score = load(loader, SELECT + "$AudioTrackScore");
        Class<?> selection = load(loader, EXO + "trackselection.TrackSelection");
        Class<?> definition = load(loader, EXO + "trackselection.TrackSelection$Definition");
        Class<?> exoError = load(loader, EXO + "ExoPlaybackException");
        Class<?> item = load(loader, PLAY + "model.PlayerMediaItem");
        Class<?> queueItem = load(loader, PLAY + "model.PlayerQueueItem");
        Class<?> queueManager = load(loader, PLAY + "queue.PlaybackQueueManager");
        Class<?> queueProvider = load(loader, PLAY + "queue.PlaybackQueueItemProvider");

        selectorPlayerContext = field(playerTrackSelector, "playerContext");
        selectorTargetedFormats = field(playerTrackSelector, "targetedTrackFormat");
        selectorPlayer = field(playerTrackSelector, "player");
        selectorAudioCapabilities = field(playerTrackSelector, "audioCapabilities");
        selectorRenderers = field(playerTrackSelector, "renderers");
        selectorFadeControl = optionalField(playerTrackSelector, "fadeControl");
        Class<?> fadeControlType = optionalLoad(loader, EXO + "AudioFadeControl");
        fadeControlIsCrossFadeEnabled = fadeControlType == null ? null : optionalMethod(fadeControlType, "isCrossFadeEnabled");
        selectorShouldCrossFadeToNextItem = optionalMethod(playerTrackSelector, "shouldCrossFadeToNextItem");
        isAac = optionalMethod(playerTrackSelector, "isAac", format);
        isAlac = optionalMethod(playerTrackSelector, "isAlac", format);
        isDolbyAtmosStream = optionalMethod(playerTrackSelector, "isDolbyAtmosStream", format);
        getCurrentItem = method(playerTrackSelector, "getCurrentItem", period);
        selectorParseLong = method(playerTrackSelector, "parseLong", String.class);
        findRenderer = method(playerTrackSelector, "findRenderer", rendererCapArray, group, int[].class, boolean.class);
        mappingSelectTracks = method(mapping, "selectTracks", rendererCapArray, groups, period, timeline);
        getParameters = method(defaultSelector, "getParameters");
        selectAllTracks = method(defaultSelector, "selectAllTracks", mapped, int[][][].class, int[].class, params, period);
        defaultSelectTracks = method(defaultSelector, "selectTracks", mapped, int[][][].class, int[].class, period);

        definitionCtor = definition.getConstructor(group, int[].class);
        audioTrackScoreCtor = score.getConstructor(format, params, int.class);
        trackGroupArrayLength = groups.getField("length");
        trackGroupLength = group.getField("length");
        formatSampleRate = format.getField("sampleRate");
        formatBitDepth = optionalField(format, "bitDepth");
        formatBitrate = format.getField("bitrate");
        formatChannelCount = format.getField("channelCount");
        formatSampleMimeType = format.getField("sampleMimeType");
        formatCodecs = format.getField("codecs");
        scoreWithinConstraints = score.getField("isWithinConstraints");
        exceedAudioConstraints = params.getField("exceedAudioConstraintsIfNecessary");
        periodUid = period.getField("periodUid");
        periodWindowSeq = period.getField("windowSequenceNumber");
        pairSecond = load(loader, "android.util.Pair").getField("second");
        trackGroupArrayGet = method(groups, "get", int.class);
        trackGroupGetFormat = method(group, "getFormat", int.class);
        mappedRendererType = method(mapped, "getRendererType", int.class);
        mappedTrackGroups = method(mapped, "getTrackGroups", int.class);
        getRendererDisabled = method(params, "getRendererDisabled", int.class);
        rendererCapTrackType = method(rendererCap, "getTrackType");
        rendererCapSupportsFormat = method(rendererCap, "supportsFormat", format);
        rendererGetState = method(renderer, "getState");
        selectionLength = method(selection, "length");
        selectionGetFormat = method(selection, "getFormat", int.class);
        Method srcErr1 = optionalMethod(exoError, "createForSource", IOException.class);
        if (srcErr1 != null) {
            makeSourceError = srcErr1;
            sourceErrorTakesCode = false;
        } else {
            makeSourceError = method(exoError, "createForSource", IOException.class, int.class);
            sourceErrorTakesCode = true;
        }

        itemGetType = method(item, "getType");
        itemGetDownloadMediaAssetType = method(item, "getDownloadMediaAssetType");
        itemGetSubscriptionStoreId = method(item, "getSubscriptionStoreId");
        itemGetPlaybackStoreId = method(item, "getPlaybackStoreId");
        itemGetTitle = method(item, "getTitle");
        itemGetArtistName = method(item, "getArtistName");
        queueItemGetItem = method(queueItem, "getItem");
        queueItemGetPlaybackQueueId = method(queueItem, "getPlaybackQueueId");

        exoMediaPlayer = load(loader, PLAY + "player.ExoMediaPlayer");
        exoPlaybackQueueId = field(exoMediaPlayer, "playbackQueueId");
        exoPlaybackWindowCount = field(exoMediaPlayer, "playbackWindowCount");
        exoPlaybackState = field(exoMediaPlayer, "playbackState");
        exoPlayWhenReady = field(exoMediaPlayer, "playWhenReady");
        exoCurrentQueueItem = field(exoMediaPlayer, "currentQueueItem");
        exoCurrentWindowDynamic = field(exoMediaPlayer, "currentWindowDynamic");
        exoInnerPlayer = field(exoMediaPlayer, "player");
        exoMediaSource = field(exoMediaPlayer, "mediaSource");
        exoEventHandler = field(exoMediaPlayer, "eventHandler");
        exoTrackSelector = field(exoMediaPlayer, "trackSelector");
        exoGetCurrentPosition = method(exoMediaPlayer, "getCurrentPosition");
        exoGetDuration = method(exoMediaPlayer, "getDuration");
        Method fmt2 = optionalMethod(exoMediaPlayer, "onAudioInputFormatChanged", Object.class, format);
        if (fmt2 != null) {
            exoOnAudioInputFormatChanged = fmt2;
            exoFormatHasPeriodArg = true;
        } else {
            exoOnAudioInputFormatChanged = method(exoMediaPlayer, "onAudioInputFormatChanged", format);
            exoFormatHasPeriodArg = false;
        }
        exoOnPositionDiscontinuity = method(exoMediaPlayer, "onPositionDiscontinuity", int.class);
        exoOnTimelineChanged = optionalMethod(exoMediaPlayer, "onTimelineChanged", timeline, int.class);
        exoOnPlayerStateChanged = method(exoMediaPlayer, "onPlayerStateChanged", boolean.class, int.class);
        exoOnPlaybackQueueChanged = optionalMethod(exoMediaPlayer, "onPlaybackQueueChanged", queueManager, int.class);
        exoPrepareQueue = optionalMethod(exoMediaPlayer, "prepare", queueProvider, int.class, boolean.class, int.class);
        exoStop = method(exoMediaPlayer, "stop");
        exoRelease = method(exoMediaPlayer, "release");

        SelectionReloadTargets resolvedReload = null;
        String missingReload = null;
        try {
            resolvedReload = new SelectionReloadTargets(loader, exoMediaPlayer, exoMediaSource, queueManager);
        } catch (Throwable error) {
            missingReload = "当前版本的 Apple Music 不支持切换音质";
        }
        this.reload = resolvedReload;
        this.reloadUnavailableReason = missingReload;
    }

    public static SelectionHostTargets resolve(ClassLoader loader) throws Exception {
        try {
            return new SelectionHostTargets(loader);
        } catch (ClassNotFoundException | NoSuchMethodException | NoSuchFieldException missing) {
            throw new PluginUnsupportedException("当前宿主版本缺少选轨所需目标：" + missing.getMessage());
        }
    }
}
