package com.excent.audioenhancer.host;

import static com.excent.audioenhancer.host.SelectionMembers.*;
import java.lang.reflect.*;
import java.util.*;

/** Optional player reload entry points and constructor matching for the current host. */
public final class SelectionReloadTargets {
    public static final class CapturedSourceCtor {
        private final Constructor<?> ctor;
        private final Object[] args;

        public CapturedSourceCtor(Constructor<?> ctor, Object[] args) {
            this.ctor = ctor;
            this.args = args.clone();
        }
    }

    public enum PrepareMode {
        PREPARE_3ARG,
        SET_SOURCE_RESET_BOOL,
        SET_SOURCE_START_MS
    }

    private final Class<?> exoMediaPlayerType;
    private final Field exoQueueManager, exoDataSourceFactory, exoAssetRequestManager;
    private final Field exoPlaybackEventControl, exoDrmManager;
    private final Method exoConvertPlayerState;
    private final Constructor<?> listenerDelegateCtor;
    private final boolean listenerDelegateTakesTwoArgs;

    private final Class<?> mediaSourceType;
    private final Class<?> queueMediaSourceClass;
    public final List<Constructor<?>> queueMediaSourceCtors;
    private final Constructor<?> fallbackCtor;
    private final Field queueSourcePlaybackStateField;

    private final Class<?> queueManagerType, dataSourceFactoryType, assetRequestManagerType;
    private final Class<?> positionProviderType, eventControlType, listenerDelegateType;
    private final Class<?> prepareListenerType, drmManagerType;

    public final Method exoSetMediaSource;
    public final Method exoPrepare;
    public final PrepareMode prepareMode;
    public final Method handlerPost;

    public boolean post(SelectionHostTargets t, Object player, Runnable work) throws ReflectiveOperationException {
        Object handler = t.exoEventHandler.get(player);
        return handler != null && (boolean) handlerPost.invoke(handler, work);
    }

    /** Null means the current host window supports a reload. */
    public String unavailableReason(SelectionHostTargets t, Object player) throws IllegalAccessException {
        if (t.exoInnerPlayer.get(player) == null || t.exoEventHandler.get(player) == null)
            return "播放器内部调度句柄不可用";
        if (t.exoCurrentWindowDynamic.getBoolean(player)) return "直播流不支持切换音质";
        int state = t.exoPlaybackState.getInt(player);
        return state == 1 || state == 4 || t.exoMediaSource.get(player) == null || t.exoPlaybackWindowCount.getInt(player) <= 0
                ? "当前播放状态下无法切换音质" : null;
    }

    public void prepareReplacement(Object innerPlayer, Object replacement, long posMs, long durationMs)
            throws ReflectiveOperationException {
        // 1626 PlaybackAssetMediaPeriod interprets early positions as ms instead of us.
        // Reset only in that window. Keep the timeline, queue ID and playWhenReady.
        boolean reset = posMs > 0L && durationMs > 0L && posMs * 1000L < durationMs;
        switch (prepareMode) {
            case SET_SOURCE_RESET_BOOL -> exoSetMediaSource.invoke(innerPlayer, replacement, reset);
            case SET_SOURCE_START_MS -> exoSetMediaSource.invoke(innerPlayer, replacement, reset ? 0L : Math.max(0L, posMs));
            case PREPARE_3ARG -> {
                exoPrepare.invoke(innerPlayer, replacement, reset, false);
                return;
            }
        }
        exoPrepare.invoke(innerPlayer);
    }

    SelectionReloadTargets(ClassLoader loader, Class<?> exoMediaPlayer, Field exoMediaSourceField,
                  Class<?> queueManager) throws Exception {
        exoMediaPlayerType = exoMediaPlayer;
        exoQueueManager = optionalField(exoMediaPlayer, "playbackQueueManager");
        exoDataSourceFactory = optionalField(exoMediaPlayer, "dataSourceFactory");
        exoAssetRequestManager = optionalField(exoMediaPlayer, "assetRequestManager");
        exoPlaybackEventControl = optionalField(exoMediaPlayer, "playbackEventControl");
        exoDrmManager = optionalField(exoMediaPlayer, "drmManager");
        exoConvertPlayerState = optionalMethod(exoMediaPlayer, "convertPlayerState", int.class, boolean.class);

        queueManagerType = queueManager;
        dataSourceFactoryType = optionalLoad(loader, PLAY + "player.datasource.PlayerDataSourceFactory");
        assetRequestManagerType = optionalLoad(loader, PLAY + "player.mediasource.PlaybackAssetRequestManager");
        positionProviderType = optionalLoad(loader, PLAY + "player.PlayerMediaItemPositionProvider");
        eventControlType = optionalLoad(loader, PLAY + "player.PlaybackEventControl");
        listenerDelegateType = optionalLoad(loader, PLAY + "player.MediaPlayer$ListenerDelegate");
        prepareListenerType = optionalLoad(loader, PLAY + "player.mediasource.MediaSourcePrepareListener");
        drmManagerType = optionalLoad(loader, EXO + "drm.appledrm.DrmManager");

        Class<?> delegateImpl = optionalLoad(loader, PLAY + "player.ExoMediaPlayer$ListenerDelegateImpl");
        if (delegateImpl == null && listenerDelegateType != null) {
            for (Class<?> nested : exoMediaPlayer.getDeclaredClasses()) {
                if (!nested.isInterface() && listenerDelegateType.isAssignableFrom(nested)) {
                    delegateImpl = nested;
                    break;
                }
            }
        }
        Constructor<?> delegateCtor = null;
        boolean twoArgs = false;
        if (delegateImpl != null) {
            Constructor<?> c2 = optionalConstructor(delegateImpl, exoMediaPlayer, exoMediaPlayer);
            if (c2 != null) {
                delegateCtor = c2;
                twoArgs = true;
            } else {
                Constructor<?> c1 = optionalConstructor(delegateImpl, exoMediaPlayer);
                if (c1 != null) {
                    delegateCtor = c1;
                }
            }
        }
        listenerDelegateCtor = delegateCtor;
        listenerDelegateTakesTwoArgs = twoArgs;

        Class<?> exoPlayerType = load(loader, EXO + "ExoPlayer");
        mediaSourceType = load(loader, EXO + "source.MediaSource");
        Method prepareLegacy = optionalMethod(exoPlayerType, "prepare", mediaSourceType, boolean.class, boolean.class);
        if (prepareLegacy != null) {
            exoSetMediaSource = null;
            exoPrepare = prepareLegacy;
            prepareMode = PrepareMode.PREPARE_3ARG;
        } else {
            Method setBool = optionalMethod(exoPlayerType, "setMediaSource", mediaSourceType, boolean.class);
            if (setBool != null) {
                exoSetMediaSource = setBool;
                exoPrepare = method(exoPlayerType, "prepare");
                prepareMode = PrepareMode.SET_SOURCE_RESET_BOOL;
            } else {
                exoSetMediaSource = method(exoPlayerType, "setMediaSource", mediaSourceType, long.class);
                exoPrepare = method(exoPlayerType, "prepare");
                prepareMode = PrepareMode.SET_SOURCE_START_MS;
            }
        }
        Class<?> handlerType = load(loader, "android.os.Handler");
        handlerPost = findMethod(handlerType, "post", Runnable.class);

        Class<?> sourceClass = optionalLoad(loader, PLAY + "player.mediasource.PlaybackQueueMediaSource");
        if (sourceClass == null && exoMediaSourceField != null) {
            Class<?> fieldType = exoMediaSourceField.getType();
            if (mediaSourceType.isAssignableFrom(fieldType)
                    && !fieldType.isInterface()
                    && !Modifier.isAbstract(fieldType.getModifiers())) {
                sourceClass = fieldType;
            }
        }
        if (sourceClass == null) {
            throw new ClassNotFoundException(PLAY + "player.mediasource.PlaybackQueueMediaSource");
        }
        queueMediaSourceClass = sourceClass;
        List<Constructor<?>> ctors = collectUsableConstructors(sourceClass);
        if (ctors.isEmpty()) {
            throw new NoSuchMethodException(sourceClass.getName() + ".<init>");
        }
        queueMediaSourceCtors = Collections.unmodifiableList(ctors);
        fallbackCtor = pickBestConstructor(sourceClass, ctors, exoMediaPlayer);
        queueSourcePlaybackStateField = optionalField(sourceClass, "playbackState");
    }

    private Constructor<?> pickBestConstructor(Class<?> sourceClass, List<Constructor<?>> ctors,
                                               Class<?> exoPlayerClass) {
        if (dataSourceFactoryType != null && assetRequestManagerType != null
                && positionProviderType != null && eventControlType != null
                && listenerDelegateType != null && prepareListenerType != null
                && drmManagerType != null) {
            for (Constructor<?> ctor : ctors) {
                Class<?>[] pts = ctor.getParameterTypes();
                if (pts.length == 9
                        && pts[0] == queueManagerType
                        && pts[1] == dataSourceFactoryType
                        && pts[2] == assetRequestManagerType
                        && pts[3] == positionProviderType
                        && pts[4] == int.class
                        && pts[5] == eventControlType
                        && pts[6] == listenerDelegateType
                        && pts[7] == prepareListenerType
                        && pts[8] == drmManagerType) {
                    return ctor;
                }
            }
        }

        Constructor<?> best = ctors.get(0);
        int bestScore = Integer.MIN_VALUE;
        int bestLen = Integer.MAX_VALUE;
        for (Constructor<?> ctor : ctors) {
            Class<?>[] pts = ctor.getParameterTypes();
            int score = 0;
            boolean hasQueueManager = false;
            for (Class<?> pt : pts) {
                if (matchesRole(queueManagerType, pt)) {
                    hasQueueManager = true;
                } else if (matchesRole(dataSourceFactoryType, pt)
                        || matchesRole(assetRequestManagerType, pt)
                        || matchesRole(positionProviderType, pt)
                        || matchesRole(eventControlType, pt)
                        || matchesRole(listenerDelegateType, pt)
                        || matchesRole(prepareListenerType, pt)
                        || matchesRole(drmManagerType, pt)) {
                    score += 10;
                } else if (pt == int.class || pt == boolean.class
                        || hasFieldOfType(sourceClass, pt)
                        || hasFieldOfType(exoPlayerClass, pt)
                        || (pt != Object.class && pt.isAssignableFrom(exoPlayerClass))) {
                    score += 5;
                } else {
                    score -= 20;
                }
            }
            if (hasQueueManager) score += 100;
            if (score > bestScore || (score == bestScore && pts.length < bestLen)) {
                best = ctor;
                bestScore = score;
                bestLen = pts.length;
            }
        }
        return best;
    }

    private Object newListenerDelegate(Object exoPlayer) throws Exception {
        if (listenerDelegateCtor == null) return null;
        return listenerDelegateTakesTwoArgs
                ? listenerDelegateCtor.newInstance(exoPlayer, exoPlayer)
                : listenerDelegateCtor.newInstance(exoPlayer);
    }

    public Object createReplacementMediaSource(SelectionHostTargets t, Object exoPlayer, Object currentSource,
                                        CapturedSourceCtor captured) throws Exception {
        int state = t.exoPlaybackState.getInt(exoPlayer);
        boolean ready = t.exoPlayWhenReady.getBoolean(exoPlayer);
        Integer convertedState;
        if (exoConvertPlayerState != null) {
            convertedState = (Integer) exoConvertPlayerState.invoke(null, state, ready);
        } else if (queueSourcePlaybackStateField != null && currentSource != null
                && queueSourcePlaybackStateField.getDeclaringClass().isInstance(currentSource)) {
            convertedState = queueSourcePlaybackStateField.getInt(currentSource);
        } else {
            convertedState = state;
        }

        if (captured != null) {
            Object[] args = captured.args.clone();
            Class<?>[] types = captured.ctor.getParameterTypes();
            int intCount = 0;
            int singleIntIdx = -1;
            for (int i = 0; i < types.length; i++) {
                if (types[i] == int.class) {
                    intCount++;
                    singleIntIdx = i;
                }
            }
            for (int i = 0; i < types.length; i++) {
                Class<?> pt = types[i];
                if (matchesRole(positionProviderType, pt)) {
                    // Do not re-apply bookmark start position during an in-song quality switch.
                    args[i] = null;
                } else if (matchesRole(listenerDelegateType, pt) && listenerDelegateCtor != null) {
                    args[i] = newListenerDelegate(exoPlayer);
                } else if (intCount == 1 && i == singleIntIdx && convertedState != null) {
                    args[i] = convertedState;
                }
            }
            return captured.ctor.newInstance(args);
        }

        Constructor<?> ctor = fallbackCtor;
        if (currentSource != null && currentSource.getClass() != queueMediaSourceClass
                && mediaSourceType.isAssignableFrom(currentSource.getClass())
                && !Modifier.isAbstract(currentSource.getClass().getModifiers())) {
            List<Constructor<?>> subCtors = collectUsableConstructors(currentSource.getClass());
            if (!subCtors.isEmpty()) {
                ctor = pickBestConstructor(currentSource.getClass(), subCtors, exoMediaPlayerType);
            }
        }
        Class<?>[] types = ctor.getParameterTypes();
        Object[] args = new Object[types.length];
        boolean usedConvertedState = false;
        for (int i = 0; i < types.length; i++) {
            Class<?> pt = types[i];
            if (matchesRole(queueManagerType, pt)) {
                args[i] = readFieldOrByType(exoQueueManager, exoPlayer, currentSource, pt);
            } else if (matchesRole(dataSourceFactoryType, pt)) {
                args[i] = readFieldOrByType(exoDataSourceFactory, exoPlayer, currentSource, pt);
            } else if (matchesRole(assetRequestManagerType, pt)) {
                args[i] = readFieldOrByType(exoAssetRequestManager, exoPlayer, currentSource, pt);
            } else if (matchesRole(positionProviderType, pt)) {
                args[i] = null;
            } else if (matchesRole(eventControlType, pt)) {
                args[i] = readFieldOrByType(exoPlaybackEventControl, exoPlayer, currentSource, pt);
            } else if (matchesRole(listenerDelegateType, pt)) {
                args[i] = listenerDelegateCtor != null
                        ? newListenerDelegate(exoPlayer)
                        : findFieldValueByType(currentSource, pt);
            } else if (matchesRole(prepareListenerType, pt)) {
                args[i] = pt.isInstance(exoPlayer) ? exoPlayer : findFieldValueByType(currentSource, pt);
            } else if (matchesRole(drmManagerType, pt)) {
                args[i] = readFieldOrByType(exoDrmManager, exoPlayer, currentSource, pt);
            } else if (pt == int.class) {
                if (!usedConvertedState && convertedState != null) {
                    usedConvertedState = true;
                    args[i] = convertedState;
                } else {
                    args[i] = 0;
                }
            } else if (pt == boolean.class) {
                args[i] = findUniqueBooleanField(currentSource);
            } else if (pt.isPrimitive()) {
                args[i] = defaultPrimitiveValue(pt);
            } else {
                Object val = findFieldValueByType(currentSource, pt);
                if (val == null) val = findFieldValueByType(exoPlayer, pt);
                if (val == null && pt != Object.class && pt.isInstance(exoPlayer)) val = exoPlayer;
                args[i] = val;
            }
        }
        return ctor.newInstance(args);
    }


}
