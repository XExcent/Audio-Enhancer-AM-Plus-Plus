package com.excent.audioenhancer;

import java.util.*;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-Java playback session & stream-selection state machine.
 *
 * <p>Owns atomic snapshots, monotonic session tokens (to reject stale menus and
 * in-flight race conditions), per-play override priority (manual -> native bypass ->
 * automatic -> native), and a bounded cache for preloaded periods so gapless and
 * repeat-one transitions never leak overrides or lose real candidate lists.
 */
final class PlaybackSession {
    static final long NO_SESSION = 0L;
    static final long UNSET_WINDOW_SEQ = Long.MIN_VALUE;
    private static final int MAX_PREPARED_PERIODS = 16;
    private static final int MAX_RECENT_FORMATS = 16;
    static final String DEFAULT_RECORD = "播放下一首在线歌曲时生效";

    enum ControlMode {
        NATIVE,
        AUTOMATIC,
        MANUAL,
        NATIVE_BYPASS
    }

    static final class FormatInfo {
        final Mode mode;
        final String mimeType;
        final String codecs;
        final int sampleRate;
        final int bitDepth;
        final int bitrate;
        final int channelCount;

        FormatInfo(Mode mode, String mimeType, String codecs,
                   int sampleRate, int bitDepth, int bitrate, int channelCount) {
            this.mode = mode;
            this.mimeType = mimeType;
            this.codecs = codecs;
            this.sampleRate = sampleRate;
            this.bitDepth = bitDepth;
            this.bitrate = bitrate;
            this.channelCount = channelCount;
        }

        boolean isDolby() {
            return mode == Mode.ATMOS
                    || AudioFormatUtil.isDolby(mimeType, codecs)
                    || channelCount > 2;
        }

        String summary() {
            String label;
            if (mode != null) {
                label = mode.label;
            } else if (AudioFormatUtil.isDolby(mimeType, codecs)) {
                label = Mode.ATMOS.label;
            } else if (AudioFormatUtil.isAlac(mimeType, codecs, null)) {
                label = sampleRate > 48000 ? Mode.HI_RES.label : Mode.LOSSLESS.label;
            } else if (AudioFormatUtil.isAac(mimeType, codecs)) {
                label = bitrate <= 0 ? "AAC" : bitrate >= 256000 ? Mode.HIGH.label : Mode.EFFICIENT.label;
            } else {
                label = mimeType != null ? mimeType : "未知格式";
            }
            return AudioFormatUtil.formatSpecLine(label, sampleRate, bitDepth, bitrate);
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof FormatInfo)) return false;
            FormatInfo other = (FormatInfo) o;
            return mode == other.mode
                    && sampleRate == other.sampleRate
                    && bitDepth == other.bitDepth
                    && bitrate == other.bitrate
                    && channelCount == other.channelCount
                    && Objects.equals(mimeType, other.mimeType)
                    && Objects.equals(codecs, other.codecs);
        }

        @Override public int hashCode() {
            return Objects.hash(mode, mimeType, codecs, sampleRate, bitDepth, bitrate, channelCount);
        }

        @Override public String toString() { return summary(); }
    }

    static final class Item {
        final long queueId;
        final String storeId;
        final String title;
        final String artist;
        final int mediaType;
        final int downloadAssetType;
        final boolean downloaded;

        Item(long queueId, String storeId, String title, String artist,
             int mediaType, int downloadAssetType, boolean downloaded) {
            this.queueId = queueId;
            this.storeId = storeId == null ? "" : storeId;
            this.title = title == null ? "" : title;
            this.artist = artist == null ? "" : artist;
            this.mediaType = mediaType;
            this.downloadAssetType = downloadAssetType;
            this.downloaded = downloaded || downloadAssetType == 1 || downloadAssetType == 2;
        }

        boolean isSong() { return mediaType == 1; }

        boolean isStreamingAutoEligible() { return mediaType == 1 && !downloaded; }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Item)) return false;
            Item other = (Item) o;
            return queueId == other.queueId
                    && mediaType == other.mediaType
                    && downloadAssetType == other.downloadAssetType
                    && downloaded == other.downloaded
                    && storeId.equals(other.storeId)
                    && title.equals(other.title)
                    && artist.equals(other.artist);
        }

        @Override public int hashCode() {
            return Objects.hash(queueId, storeId, title, artist, mediaType, downloadAssetType, downloaded);
        }
    }

    static final class Snapshot {
        final long sessionId;
        final long revision;
        final Item item;
        final List<Mode> availableModes;
        final Map<Mode, FormatInfo> candidateFormats;
        final Map<Mode, List<FormatInfo>> rateFormats;
        final ControlMode controlMode;
        final boolean automaticApplied;
        final Mode automaticMode;
        final Mode manualMode;
        final boolean nativeBypassed;
        final boolean switching;
        final FormatInfo actualFormat;
        final FormatInfo selectedFormat;
        final boolean switchable;
        final String switchUnavailableReason;
        final String lastSelectionRecord;
        final boolean singStereoOnly;

        Snapshot(long sessionId, long revision, Item item,
                 List<Mode> availableModes, Map<Mode, FormatInfo> candidateFormats,
                 ControlMode controlMode, boolean automaticApplied, Mode automaticMode,
                 Mode manualMode, boolean nativeBypassed, boolean switching,
                 FormatInfo actualFormat, FormatInfo selectedFormat,
                 boolean switchable, String switchUnavailableReason, String lastSelectionRecord) {
            this(sessionId, revision, item, availableModes, candidateFormats, controlMode,
                    automaticApplied, automaticMode, manualMode, nativeBypassed, switching,
                    actualFormat, selectedFormat, switchable, switchUnavailableReason,
                    lastSelectionRecord, false, Collections.emptyMap());
        }

        Snapshot(long sessionId, long revision, Item item,
                 List<Mode> availableModes, Map<Mode, FormatInfo> candidateFormats,
                 ControlMode controlMode, boolean automaticApplied, Mode automaticMode,
                 Mode manualMode, boolean nativeBypassed, boolean switching,
                 FormatInfo actualFormat, FormatInfo selectedFormat,
                 boolean switchable, String switchUnavailableReason, String lastSelectionRecord,
                 boolean singStereoOnly) {
            this(sessionId, revision, item, availableModes, candidateFormats, controlMode,
                    automaticApplied, automaticMode, manualMode, nativeBypassed, switching,
                    actualFormat, selectedFormat, switchable, switchUnavailableReason,
                    lastSelectionRecord, singStereoOnly, Collections.emptyMap());
        }

        Snapshot(long sessionId, long revision, Item item,
                 List<Mode> availableModes, Map<Mode, FormatInfo> candidateFormats,
                 ControlMode controlMode, boolean automaticApplied, Mode automaticMode,
                 Mode manualMode, boolean nativeBypassed, boolean switching,
                 FormatInfo actualFormat, FormatInfo selectedFormat,
                 boolean switchable, String switchUnavailableReason, String lastSelectionRecord,
                 boolean singStereoOnly, Map<Mode, List<FormatInfo>> rateFormats) {
            this.sessionId = sessionId;
            this.revision = revision;
            this.item = item;
            this.availableModes = availableModes;
            this.candidateFormats = candidateFormats;
            this.rateFormats = rateFormats;
            this.controlMode = controlMode;
            this.automaticApplied = automaticApplied;
            this.automaticMode = automaticMode;
            this.manualMode = manualMode;
            this.nativeBypassed = nativeBypassed;
            this.switching = switching;
            this.actualFormat = actualFormat;
            this.selectedFormat = selectedFormat;
            this.switchable = switchable;
            this.switchUnavailableReason = switchUnavailableReason;
            this.lastSelectionRecord = lastSelectionRecord;
            this.singStereoOnly = singStereoOnly;
        }

        boolean hasItem() { return item != null; }

        boolean isPlayingDolby() {
            if (actualFormat != null) return actualFormat.isDolby();
            return selectedFormat != null && selectedFormat.isDolby();
        }

        Mode bestStereoMode(Settings.Route preferredRoute) {
            if (preferredRoute != null) {
                for (Mode tier : preferredRoute.active()) {
                    if (tier != Mode.ATMOS && availableModes.contains(tier)) return tier;
                }
            }
            for (Mode tier : Settings.TIERS) {
                if (tier != Mode.ATMOS && availableModes.contains(tier)) return tier;
            }
            return null;
        }

        boolean canRestoreNative() {
            return switchable && (controlMode == ControlMode.MANUAL || controlMode == ControlMode.AUTOMATIC);
        }
    }

    static final class SwitchResult {
        enum Status {
            APPLIED,
            NO_OP,
            STALE_SESSION,
            MODE_UNAVAILABLE,
            UNSUPPORTED_ITEM,
            NOT_ACTIVE,
            HOST_UNAVAILABLE
        }

        final Status status;
        final long sessionId;
        final Snapshot snapshot;
        final String reason;

        SwitchResult(Status status, long sessionId, Snapshot snapshot, String reason) {
            this.status = status;
            this.sessionId = sessionId;
            this.snapshot = snapshot;
            this.reason = reason;
        }

        boolean isAccepted() { return status == Status.APPLIED || status == Status.NO_OP; }
    }

    static final class SelectionPlan {
        final boolean activeSession;
        final long sessionId;
        final long reloadToken;
        final ControlMode decision;
        final Mode manualTarget;
        final int manualRateHz; // Zero preserves the original tier-only policy.
        final boolean excludeAtmos;
        final Mode singPreferredStereo;

        final long configurationEpoch;
        final long queueId, windowSeq, windowAtPlan;

        SelectionPlan(boolean activeSession, long sessionId, long reloadToken,
                      ControlMode decision, Mode manualTarget,
                      boolean excludeAtmos, Mode singPreferredStereo, int manualRateHz,
                      long configurationEpoch, long queueId, long windowSeq, long windowAtPlan) {
            this.configurationEpoch = configurationEpoch;
            this.queueId = queueId;
            this.windowSeq = windowSeq;
            this.windowAtPlan = windowAtPlan;
            this.manualRateHz = manualRateHz;
            this.activeSession = activeSession;
            this.sessionId = sessionId;
            this.reloadToken = reloadToken;
            this.decision = decision;
            this.manualTarget = manualTarget;
            this.excludeAtmos = excludeAtmos;
            this.singPreferredStereo = singPreferredStereo;
        }
    }

    static final class ReloadRequest {
        final long sessionId;
        final long reloadToken;
        final long queueId;
        final boolean needsHostReload;
        final SwitchResult result;
        final OverrideSnapshot rollbackState;

        ReloadRequest(long sessionId, long reloadToken, long queueId,
                      boolean needsHostReload, SwitchResult result, OverrideSnapshot rollbackState) {
            this.sessionId = sessionId;
            this.reloadToken = reloadToken;
            this.queueId = queueId;
            this.needsHostReload = needsHostReload;
            this.result = result;
            this.rollbackState = rollbackState;
        }
    }

    static final class OverrideSnapshot {
        final ControlMode override;
        final Mode manualMode;
        final int manualRateHz;
        final ControlMode controlMode;
        final boolean automaticApplied;
        final Mode automaticMode;
        final boolean manualSpatial;
        final boolean spatialFailed;
        OverrideSnapshot(ControlMode override, Mode manualMode, int manualRateHz, ControlMode controlMode,
                         boolean automaticApplied, Mode automaticMode,
                         boolean manualSpatial, boolean spatialFailed) {
            this.override = override;
            this.manualRateHz = manualRateHz;
            this.manualMode = manualMode;
            this.controlMode = controlMode;
            this.automaticApplied = automaticApplied;
            this.automaticMode = automaticMode;
            this.manualSpatial = manualSpatial;
            this.spatialFailed = spatialFailed;
        }
    }

    static final class PolicyOverride {
        final ControlMode mode;
        final Mode manualMode;

        PolicyOverride(ControlMode mode, Mode manualMode) {
            this.mode = mode;
            this.manualMode = manualMode;
        }
    }

    private static final class PeriodKey {
        final long queueId;
        final long windowSeq;

        PeriodKey(long queueId, long windowSeq) {
            this.queueId = queueId;
            this.windowSeq = windowSeq;
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof PeriodKey)) return false;
            PeriodKey other = (PeriodKey) o;
            return queueId == other.queueId && windowSeq == other.windowSeq;
        }

        @Override public int hashCode() { return Objects.hash(queueId, windowSeq); }
    }

    private static final class PreparedPeriod {
        final PeriodKey key;
        final Item item;
        final List<Mode> availableModes;
        final Map<Mode, FormatInfo> candidateFormats;
        final Map<Mode, List<FormatInfo>> rateFormats;
        final ControlMode controlMode;
        final boolean automaticApplied;
        final Mode automaticMode;
        final FormatInfo selectedFormat;
        final long configurationEpoch;

        PreparedPeriod(PeriodKey key, Item item, List<Mode> availableModes,
                       Map<Mode, FormatInfo> candidateFormats, Map<Mode, List<FormatInfo>> rateFormats,
                       ControlMode controlMode,
                       boolean automaticApplied, Mode automaticMode, FormatInfo selectedFormat, long configurationEpoch) {
            this.configurationEpoch = configurationEpoch;
            this.key = key;
            this.item = item;
            this.availableModes = availableModes;
            this.candidateFormats = candidateFormats;
            this.rateFormats = rateFormats;
            this.controlMode = controlMode;
            this.automaticApplied = automaticApplied;
            this.automaticMode = automaticMode;
            this.selectedFormat = selectedFormat;
        }
    }

    private final Object lock = new Object();
    // The companion override is layered over the real host clock. Decoder callbacks and
    // ExoPlayer READY cannot acknowledge a companion command or erase a previous Hz pin.
    private final AtomicLong commands;
    // The host reload token and SE command are independent. Only the command
    // which actually left SE can roll back the companion selection.
    private long spatialExitCommand = -1L;
    private boolean manualSpatial;
    private boolean spatialPending;
    private boolean spatialFailed;

    PlaybackSession() { this(new AtomicLong()); }
    PlaybackSession(AtomicLong commands) { this.commands = commands; }

    private void clearSpatialLocked() {
        spatialExitCommand = -1L;
        manualSpatial = false;
        spatialPending = false;
        spatialFailed = false;
    }

    private void changeSingLocked(boolean enable) {
        if (singStereoOnly == enable) return;
        singStereoOnly = enable;
        decisionGeneration++;
        commands.incrementAndGet();
        spatialPending = manualSpatial && !enable;
    }

    SwitchResult requestSpatial(long expected, SpatialBadgeBridge.ExternalSpatialState se) {
        Snapshot next;
        synchronized (lock) {
            if (!active || expected != sessionId || expected <= NO_SESSION)
                return rejected(SwitchResult.Status.STALE_SESSION, "歌曲已切换，请重新打开音质菜单").result;
            if (currentItem == null || !currentItem.isSong() || activeQueueId < 0
                    || !currentItem.storeId.matches("[0-9]+"))
                return rejected(SwitchResult.Status.UNSUPPORTED_ITEM, "当前歌曲缺少在线音轨信息").result;
            String reason = singStereoOnly ? "人声分离开启中，请先关闭人声分离再切换空间音频"
                    : !se.ready || !se.canTakeover ? (se.unavailableReason.isEmpty() ? "空间音频暂不可用" : se.unavailableReason)
                    : se.probed(currentItem.storeId, "UNAVAILABLE") ? "这首歌没有杜比全景声版本" : null;
            if (reason != null) return rejected(SwitchResult.Status.MODE_UNAVAILABLE, reason).result;
            spatialExitCommand = -1L;
            manualSpatial = true;
            spatialFailed = false;
            commands.incrementAndGet();
            spatialPending = true;
            revision++;
            next = buildSnapshotLocked();
        }
        dispatch(next);
        return new SwitchResult(SwitchResult.Status.APPLIED, expected, next, "正在切换至空间音频");
    }

    String acknowledgeSpatial(SpatialBadgeBridge.ExternalSpatialState se) {
        Snapshot next;
        String error = null;
        synchronized (lock) {
            if (!manualSpatial || currentItem == null) return null;
            if (!se.ready) {
                clearSpatialLocked();
            } else {
                // While manualSpatial is set, the last emitted command is the request or its
                // post-Sing resume. A later failure of that request (e.g. route loss) still counts.
                if (singStereoOnly || se.ackCmdSeq < commands.get()
                        || !currentItem.storeId.equals(se.activeTrackId)) return null;
                if ("FAILED".equals(se.phase)) {
                    error = se.error.isEmpty() ? "空间音频播放失败，已恢复原音轨" : se.error;
                    clearSpatialLocked();
                    spatialFailed = true;
                } else if (spatialPending && se.active && "ACTIVE".equals(se.phase)) {
                    spatialPending = false;
                } else return null;
            }
            revision++;
            next = buildSnapshotLocked();
        }
        dispatch(next);
        return error;
    }

    long pendingSpatialCommand() {
        synchronized (lock) {
            return manualSpatial && spatialPending && !singStereoOnly ? commands.get() : -1L;
        }
    }

    boolean expireSpatial(long expectedSession, long cmd) {
        Snapshot notify;
        synchronized (lock) {
            if (cmd < 0 || sessionId != expectedSession || pendingSpatialCommand() != cmd) return false;
            clearSpatialLocked();
            spatialFailed = true;
            revision++;
            notify = buildSnapshotLocked();
        }
        dispatch(notify);
        return true;
    }

    boolean failedSpatial(long expected) {
        synchronized (lock) { return sessionId == expected && spatialFailed; }
    }

    private final List<Consumer<Snapshot>> listeners = new ArrayList<>();
    private final LinkedHashMap<PeriodKey, PreparedPeriod> preparedPeriods = new LinkedHashMap<>();
    private final LinkedHashMap<Long, FormatInfo> recentFormats = new LinkedHashMap<>();

    private boolean active;
    private boolean automaticEnabled;
    private boolean interactiveEnabled;
    private boolean hostSwitchAvailable;
    private String hostSwitchUnavailableReason = "播放器尚未就绪";

    private long sessionSequence = 0L;
    private long revision = 0L;
    private long configurationEpoch;
    // A definitions/renderer mutation is not undone merely by discarding its UI snapshot.
    private final LinkedHashSet<PeriodKey> staleHostPeriods = new LinkedHashSet<>();
    private long correctionSession = NO_SESSION, correctionEpoch = -1L;
    private long decisionGeneration;
    private long reloadTokenSequence = 0L;

    private long sessionId = NO_SESSION;
    private long activeQueueId = -1L;
    private long activeWindowSeq = UNSET_WINDOW_SEQ;
    private Item currentItem;
    private List<Mode> availableModes = Collections.emptyList();
    private Map<Mode, FormatInfo> candidateFormats = Collections.emptyMap();
    private Map<Mode, List<FormatInfo>> rateFormats = Collections.emptyMap();

    // Explicit per-play override: NATIVE (none), MANUAL, or NATIVE_BYPASS.
    private ControlMode overrideState = ControlMode.NATIVE;
    private Mode manualMode;
    private int manualRateHz;

    // Transient (never persisted) Sing stereo-only guard state.
    private boolean singStereoOnly;
    private boolean singForcedStereoOnCurrentSession;
    private Mode singTargetStereoMode;
    private OverrideSnapshot preSingOverride;

    // Effective observed selection state for the current play.
    private ControlMode controlMode = ControlMode.NATIVE;
    private boolean automaticApplied;
    private Mode automaticMode;
    private boolean switching;
    private boolean awaitingReloadSelection;
    private long activeReloadToken = 0L;
    private OverrideSnapshot pendingRollback;
    private long singReloadToken = -1L;
    private FormatInfo selectedFormat;
    private FormatInfo actualFormat;
    private String lastSelectionRecord = DEFAULT_RECORD;

    void setConfiguration(boolean active, boolean automatic, boolean interactive) {
        Snapshot notify = null;
        synchronized (lock) {
            boolean changed = this.active != active
                    || this.automaticEnabled != automatic
                    || this.interactiveEnabled != interactive;
            if (changed) invalidateSelectionPolicyLocked();
            this.active = active;
            this.automaticEnabled = automatic;
            this.interactiveEnabled = interactive;
            if (!interactive && (manualSpatial || spatialFailed)) {
                clearSpatialLocked();
                changed = true;
            }
            if (!active) {
                resetSessionLocked(false);
                changeSingLocked(false);
                singForcedStereoOnCurrentSession = false;
                singTargetStereoMode = null;
                preSingOverride = null;
                preparedPeriods.clear();
                staleHostPeriods.clear();
                recentFormats.clear();
                hostSwitchAvailable = false;
                hostSwitchUnavailableReason = "音质切换未开启";
                lastSelectionRecord = DEFAULT_RECORD;
                changed = true;
            } else if ((!interactive && overrideState != ControlMode.NATIVE)
                    || (!automatic && overrideState == ControlMode.NATIVE_BYPASS)) {
                overrideState = ControlMode.NATIVE;
                controlMode = ControlMode.NATIVE;
                manualMode = null;
                manualRateHz = 0;
                switching = false;
                awaitingReloadSelection = false;
                activeReloadToken = ++reloadTokenSequence;
                changed = true;
            }
            if (!automatic && controlMode == ControlMode.AUTOMATIC) {
                controlMode = ControlMode.NATIVE;
                automaticApplied = false;
                automaticMode = null;
            }
            if (changed) {
                revision++;
                notify = buildSnapshotLocked();
            }
        }
        if (notify != null) dispatch(notify);
    }

    boolean isSelectionPolicyCurrent(SelectionPlan plan) {
        synchronized (lock) { return isSelectionPolicyCurrentLocked(plan); }
    }

    private boolean isSelectionPolicyCurrentLocked(SelectionPlan plan) {
        if (!active || plan == null || plan.configurationEpoch != configurationEpoch
                || plan.excludeAtmos != singStereoOnly) return false;
        if (!plan.activeSession) {
            // A preloaded period may become current while its definition is still being built.
            return plan.queueId != activeQueueId || plan.windowSeq != activeWindowSeq;
        }
        return plan.sessionId == sessionId && plan.reloadToken == activeReloadToken
                && plan.queueId == activeQueueId
                && (plan.windowAtPlan == activeWindowSeq || plan.windowSeq == activeWindowSeq);
    }

    @FunctionalInterface interface CommitMutation { void apply() throws Exception; }

    // Serialize just the publication of a Hook return value/field, not host selection or prepare.
    boolean commitSelectionMutation(SelectionPlan plan, CommitMutation mutation) throws Exception {
        synchronized (lock) {
            if (!isSelectionPolicyCurrentLocked(plan)) return false;
            mutation.apply();
            return true;
        }
    }

    void noteStaleHostMutation(SelectionPlan plan, long queueId, long windowSeq) {
        synchronized (lock) {
            if (!active || plan == null || queueId < 0 || isSelectionPolicyCurrentLocked(plan)) return;
            if (plan.activeSession && (plan.sessionId != sessionId || queueId != activeQueueId
                    || (windowSeq != activeWindowSeq && plan.windowAtPlan != activeWindowSeq))) return;
            // A canceled explicit reload may have created a new window not yet published
            // to the session. Correct only the same active period it was created to replace.
            markStalePeriodLocked(new PeriodKey(queueId, plan.activeSession ? activeWindowSeq : windowSeq));
        }
    }

    private void markStalePeriodLocked(PeriodKey key) {
        staleHostPeriods.add(key);
        while (staleHostPeriods.size() > MAX_PREPARED_PERIODS)
            staleHostPeriods.remove(staleHostPeriods.iterator().next());
    }

    boolean hasStaleActivePolicy() {
        synchronized (lock) {
            return active && staleHostPeriods.contains(new PeriodKey(activeQueueId, activeWindowSeq))
                    && (correctionSession != sessionId || correctionEpoch != decisionGeneration)
                    && !awaitingReloadSelection && !switching && hostSwitchAvailable
                    && !singStereoOnly && !manualSpatial && !spatialPending;
        }
    }

    /** Claim at most one correction per active session/config epoch; legitimate user reloads win. */
    ReloadRequest requestPolicyCorrection(long expectedSession, long queueId) {
        Snapshot next;
        ReloadRequest req;
        synchronized (lock) {
            PeriodKey key = new PeriodKey(activeQueueId, activeWindowSeq);
            if (!active || sessionId != expectedSession || activeQueueId != queueId || !hostSwitchAvailable
                    || currentItem == null || !currentItem.isStreamingAutoEligible() || singStereoOnly
                    || manualSpatial || spatialPending || awaitingReloadSelection || switching
                    || !staleHostPeriods.contains(key)
                    || (correctionSession == sessionId && correctionEpoch == decisionGeneration)) return null;
            staleHostPeriods.remove(key);
            correctionSession = sessionId;
            correctionEpoch = decisionGeneration;
            OverrideSnapshot rollback = currentOverrideLocked();
            pendingRollback = rollback;
            activeReloadToken = ++reloadTokenSequence;
            switching = awaitingReloadSelection = true;
            revision++;
            next = buildSnapshotLocked();
            req = new ReloadRequest(sessionId, activeReloadToken, activeQueueId, true,
                    new SwitchResult(SwitchResult.Status.APPLIED, sessionId, next, "正在重新应用音质策略"), rollback);
        }
        dispatch(next);
        return req;
    }

    void invalidateSelectionPolicy() {
        Snapshot notify;
        synchronized (lock) {
            invalidateSelectionPolicyLocked();
            revision++;
            notify = buildSnapshotLocked();
        }
        dispatch(notify);
    }

    private void invalidateSelectionPolicyLocked() {
        configurationEpoch++;
        decisionGeneration++;
        if (!awaitingReloadSelection) return;
        // An old posted reload must not leave the UI permanently switching when
        // its selection pass is discarded. Revert the unconfirmed host override,
        // but retain independent Sing/companion guard state and actual-format evidence.
        if (pendingRollback != null) {
            overrideState = pendingRollback.override;
            manualMode = pendingRollback.manualMode;
            manualRateHz = pendingRollback.manualRateHz;
            controlMode = pendingRollback.controlMode;
            automaticApplied = pendingRollback.automaticApplied;
            automaticMode = pendingRollback.automaticMode;
        }
        switching = false;
        awaitingReloadSelection = false;
        pendingRollback = null;
        activeReloadToken = ++reloadTokenSequence;
        singReloadToken = -1L;
    }

    void setHostSwitchAvailability(boolean available, String reason) {
        Snapshot notify = null;
        synchronized (lock) {
            String normalized = available ? null : (reason == null || reason.isEmpty() ? "当前版本的 Apple Music 不支持切换音质" : reason);
            if (this.hostSwitchAvailable != available || !Objects.equals(this.hostSwitchUnavailableReason, normalized)) {
                this.hostSwitchAvailable = available;
                this.hostSwitchUnavailableReason = normalized;
                revision++;
                notify = buildSnapshotLocked();
            }
        }
        if (notify != null) dispatch(notify);
    }

    boolean isReloadIdentityCurrent(ReloadRequest req) {
        synchronized (lock) {
            return active && req != null && req.sessionId == sessionId && req.reloadToken == activeReloadToken
                    && req.queueId == activeQueueId;
        }
    }

    void noteStaleReloadMutation(ReloadRequest req) {
        synchronized (lock) {
            if (!active || req == null || req.sessionId != sessionId || req.queueId != activeQueueId
                    || req.reloadToken == activeReloadToken) return;
            PeriodKey key = new PeriodKey(activeQueueId, activeWindowSeq);
            markStalePeriodLocked(key);
        }
    }

    void setSelectionRecord(String record) {
        Snapshot notify = null;
        synchronized (lock) {
            String value = record == null || record.isEmpty() ? DEFAULT_RECORD : record;
            if (!value.equals(this.lastSelectionRecord)) {
                this.lastSelectionRecord = value;
                revision++;
                notify = buildSnapshotLocked();
            }
        }
        if (notify != null) dispatch(notify);
    }

    String selectionRecord() {
        synchronized (lock) { return lastSelectionRecord; }
    }

    boolean isSingStereoOnly() {
        synchronized (lock) { return singStereoOnly; }
    }

    Snapshot snapshot() {
        synchronized (lock) { return buildSnapshotLocked(); }
    }

    PolicyOverride activePolicyOverride() {
        synchronized (lock) {
            if (active && activeQueueId >= 0) {
                if (overrideState == ControlMode.MANUAL && manualMode != null) {
                    return new PolicyOverride(ControlMode.MANUAL, manualMode);
                }
                if (overrideState == ControlMode.NATIVE_BYPASS) {
                    return new PolicyOverride(ControlMode.NATIVE_BYPASS, null);
                }
            }
            return new PolicyOverride(ControlMode.NATIVE, null);
        }
    }

    Runnable addListener(Consumer<Snapshot> listener) {
        Objects.requireNonNull(listener, "listener");
        synchronized (lock) {
            listeners.add(listener);
        }
        return () -> {
            synchronized (lock) {
                listeners.remove(listener);
            }
        };
    }

    /**
     * Decide how a given MediaPeriodId should be selected when MappingTrackSelector.selectTracks starts.
     */
    SelectionPlan planSelection(Item item, long queueId, long windowSeq) {
        synchronized (lock) {
            boolean isActive;
            if (queueId < 0) {
                isActive = false;
            } else if (activeQueueId == -1L) {
                // First period prepared before ExoMediaPlayer updated playbackQueueId: adopt it.
                startNewSessionLocked(queueId, item, windowSeq);
                isActive = true;
            } else if (queueId == activeQueueId) {
                if (awaitingReloadSelection) {
                    // This is the reload we explicitly requested for the current session: keep sessionId & override!
                    isActive = true;
                } else if (activeWindowSeq == UNSET_WINDOW_SEQ || activeWindowSeq == windowSeq) {
                    activeWindowSeq = windowSeq;
                    if (item != null) currentItem = item;
                    isActive = true;
                } else {
                    // Same queueId, different windowSequenceNumber, and NOT our reload:
                    // ExoPlayer is preloading the next repeat-one iteration! Never leak override.
                    isActive = false;
                }
            } else {
                // Different queueId: preloading another song in the queue. Never leak override.
                isActive = false;
            }

            boolean excludeAtmos = singStereoOnly;
            Mode singStereo = isActive && singStereoOnly ? singTargetStereoMode : null;
            if (isActive) {
                if (overrideState == ControlMode.MANUAL && manualMode != null) {
                    return new SelectionPlan(true, sessionId, activeReloadToken,
                            ControlMode.MANUAL, manualMode, excludeAtmos, singStereo, manualRateHz, configurationEpoch, queueId, windowSeq, activeWindowSeq);
                }
                if (overrideState == ControlMode.NATIVE_BYPASS) {
                    return new SelectionPlan(true, sessionId, activeReloadToken,
                            ControlMode.NATIVE_BYPASS, null, excludeAtmos, singStereo, 0, configurationEpoch, queueId, windowSeq, activeWindowSeq);
                }
            }
            if (automaticEnabled && item != null && item.isStreamingAutoEligible()) {
                return new SelectionPlan(isActive, isActive ? sessionId : NO_SESSION,
                        isActive ? activeReloadToken : 0L, ControlMode.AUTOMATIC, null,
                        excludeAtmos, singStereo, 0, configurationEpoch, queueId, windowSeq, activeWindowSeq);
            }
            return new SelectionPlan(isActive, isActive ? sessionId : NO_SESSION,
                    isActive ? activeReloadToken : 0L, ControlMode.NATIVE, null,
                    excludeAtmos, singStereo, 0, configurationEpoch, queueId, windowSeq, activeWindowSeq);
        }
    }

    /**
     * Record the discovered real candidates and final selected track for a period.
     */
    void onSelectionCompleted(SelectionPlan plan, Item item, long queueId, long windowSeq,
                              List<Mode> discoveredModes, Map<Mode, FormatInfo> discoveredFormats,
                              ControlMode effectiveControl, boolean effectiveAutomatic,
                              Mode effectiveAutomaticMode, FormatInfo chosenFormat,
                              String selectionRecordUpdate) {
        onSelectionCompleted(plan, item, queueId, windowSeq, discoveredModes, discoveredFormats,
                Collections.emptyMap(), effectiveControl, effectiveAutomatic, effectiveAutomaticMode,
                chosenFormat, selectionRecordUpdate);
    }

    boolean onSelectionCompleted(SelectionPlan plan, Item item, long queueId, long windowSeq,
                              List<Mode> discoveredModes, Map<Mode, FormatInfo> discoveredFormats,
                              Map<Mode, List<FormatInfo>> discoveredRates,
                              ControlMode effectiveControl, boolean effectiveAutomatic,
                              Mode effectiveAutomaticMode, FormatInfo chosenFormat,
                              String selectionRecordUpdate) {
        Snapshot notify = null;
        boolean matchesActive;
        synchronized (lock) {
            // A stale policy pass must not overwrite either active or preloaded decisions.
            if (!isSelectionPolicyCurrentLocked(plan)) return false;
            // Do not let late reloads replace the active choices or the cached period for a repeat.
            matchesActive = plan != null && plan.activeSession && plan.sessionId == this.sessionId
                    && queueId == this.activeQueueId && plan.reloadToken == this.activeReloadToken;
            if (plan != null && plan.activeSession && !matchesActive) return false;
            List<Mode> cleanModes = Collections.unmodifiableList(new ArrayList<>(discoveredModes));
            Map<Mode, FormatInfo> cleanFormats = discoveredFormats.isEmpty()
                    ? Collections.emptyMap()
                    : Collections.unmodifiableMap(new EnumMap<>(discoveredFormats));
            EnumMap<Mode, List<FormatInfo>> rates = new EnumMap<>(Mode.class);
            for (Map.Entry<Mode, List<FormatInfo>> entry : discoveredRates.entrySet()) {
                rates.put(entry.getKey(), Collections.unmodifiableList(new ArrayList<>(entry.getValue())));
            }
            Map<Mode, List<FormatInfo>> cleanRates = Collections.unmodifiableMap(rates);
            PeriodKey key = new PeriodKey(queueId, windowSeq);
            staleHostPeriods.remove(key);
            PreparedPeriod prepared = new PreparedPeriod(key, item, cleanModes, cleanFormats, cleanRates,
                    effectiveControl, effectiveAutomatic, effectiveAutomaticMode, chosenFormat, configurationEpoch);
            putPreparedLocked(prepared);

            if (matchesActive) {
                this.activeWindowSeq = windowSeq;
                if (item != null) this.currentItem = item;
                this.availableModes = cleanModes;
                this.candidateFormats = cleanFormats;
                this.rateFormats = cleanRates;
                this.controlMode = effectiveControl;
                this.automaticApplied = effectiveAutomatic;
                this.automaticMode = effectiveAutomatic ? effectiveAutomaticMode : null;
                this.selectedFormat = chosenFormat;
                if (effectiveControl != ControlMode.MANUAL) {
                    if (overrideState == ControlMode.MANUAL) {
                        // Manual target could not be satisfied on reload (never pretend success).
                        overrideState = ControlMode.NATIVE;
                        manualMode = null;
                        manualRateHz = 0;
                    }
                }
                if (awaitingReloadSelection && plan.reloadToken == this.activeReloadToken) {
                    if (this.actualFormat != null && !Objects.equals(this.actualFormat, chosenFormat)) {
                        this.actualFormat = null;
                    }
                    awaitingReloadSelection = false;
                    pendingRollback = null;
                }
                if (plan.excludeAtmos && singStereoOnly && cleanModes.contains(Mode.ATMOS)
                        && chosenFormat != null && !chosenFormat.isDolby()) {
                    this.singForcedStereoOnCurrentSession = true;
                }
                if (selectionRecordUpdate != null && !selectionRecordUpdate.isEmpty()) {
                    lastSelectionRecord = selectionRecordUpdate;
                }
                revision++;
                notify = buildSnapshotLocked();
            } else if (selectionRecordUpdate != null && !selectionRecordUpdate.isEmpty()
                    && (activeQueueId == -1L || queueId == activeQueueId)) {
                lastSelectionRecord = selectionRecordUpdate;
                revision++;
                notify = buildSnapshotLocked();
            }
        }
        if (notify != null) dispatch(notify);
        return matchesActive;
    }

    /**
     * Returns the snapshot to warn about only when a known rendered format contradicts a pin.
     */
    Snapshot onAudioInputFormatChanged(long queueId, FormatInfo format) {
        if (queueId < 0 || format == null) return null;
        Snapshot notify = null;
        boolean missedRate = false;
        synchronized (lock) {
            if (queueId == activeQueueId && awaitingReloadSelection) {
                // Ignore stale decoder callback from the previous period before our reload selected tracks.
                return null;
            }
            FormatInfo effective = format;
            if (queueId == activeQueueId) {
                effective = normalizeIncomingFormatLocked(format);
            }
            putRecentFormatLocked(queueId, effective);
            if (queueId == activeQueueId) {
                boolean changed = !Objects.equals(this.actualFormat, effective) || this.switching;
                this.actualFormat = effective;
                this.switching = false;
                if (manualRateHz > 0 && !(singStereoOnly && manualMode == Mode.ATMOS)
                        && format.sampleRate > 0 && (format.sampleRate != manualRateHz
                        || (effective.mode != null && effective.mode != manualMode))) {
                    missedRate = true;
                    overrideState = ControlMode.NATIVE;
                    controlMode = ControlMode.NATIVE;
                    manualMode = null;
                    manualRateHz = 0;
                    lastSelectionRecord = "所选采样率未生效，实际播放：" + effective.summary();
                }
                if (changed || missedRate) {
                    revision++;
                    notify = buildSnapshotLocked();
                }
            }
        }
        if (notify != null) dispatch(notify);
        return missedRate ? notify : null;
    }

    private FormatInfo normalizeIncomingFormatLocked(FormatInfo incoming) {
        if (incoming.mode != null || selectedFormat == null || selectedFormat.mode == null) {
            return incoming;
        }
        if (!sameCodecFamily(incoming, selectedFormat)) {
            return incoming;
        }
        return new FormatInfo(
                selectedFormat.mode,
                incoming.mimeType != null ? incoming.mimeType : selectedFormat.mimeType,
                incoming.codecs != null ? incoming.codecs : selectedFormat.codecs,
                incoming.sampleRate > 0 ? incoming.sampleRate : selectedFormat.sampleRate,
                incoming.bitDepth > 0 ? incoming.bitDepth : selectedFormat.bitDepth,
                incoming.bitrate > 0 ? incoming.bitrate : selectedFormat.bitrate,
                incoming.channelCount > 0 ? incoming.channelCount : selectedFormat.channelCount);
    }

    private static boolean sameCodecFamily(FormatInfo a, FormatInfo b) {
        if (AudioFormatUtil.isAac(a.mimeType, a.codecs) && AudioFormatUtil.isAac(b.mimeType, b.codecs)) return true;
        if (AudioFormatUtil.isAlac(a.mimeType, a.codecs, null) && AudioFormatUtil.isAlac(b.mimeType, b.codecs, null)) return true;
        return AudioFormatUtil.isDolby(a.mimeType, a.codecs) && AudioFormatUtil.isDolby(b.mimeType, b.codecs);
    }

    /**
     * Called on ExoMediaPlayer.onPositionDiscontinuity(reason) and onTimelineChanged.
     * reason == 0 is DISCONTINUITY_REASON_PERIOD_TRANSITION (next track or repeat-one loop).
     */
    void onPlaybackPositionEvent(long queueId, Item item, int discontinuityReason, boolean isTimelineRefresh) {
        Snapshot notify = null;
        synchronized (lock) {
            if (queueId < 0) {
                if (activeQueueId != -1L && !isTimelineRefresh) {
                    resetSessionLocked(true);
                    revision++;
                    notify = buildSnapshotLocked();
                }
            } else if (activeQueueId != queueId) {
                long prevQueue = activeQueueId;
                PreparedPeriod prepared = findPreparedLocked(queueId, UNSET_WINDOW_SEQ);
                startNewSessionLocked(queueId, item != null ? item : (prepared != null ? prepared.item : null),
                        prepared != null ? prepared.key.windowSeq : UNSET_WINDOW_SEQ);
                if (prepared != null) {
                    hydrateFromPreparedLocked(prepared);
                }
                FormatInfo cachedFmt = recentFormats.get(queueId);
                if (cachedFmt != null && prevQueue != queueId) {
                    actualFormat = cachedFmt;
                }
                revision++;
                notify = buildSnapshotLocked();
            } else if (discontinuityReason == 0) {
                // Same queueId with DISCONTINUITY_REASON_PERIOD_TRANSITION: repeat-one next play!
                // Clear per-play override, bump sessionId, and promote the preloaded next iteration if available.
                long previousWindowSeq = activeWindowSeq;
                PreparedPeriod nextIteration = findPreparedExcludingLocked(queueId, previousWindowSeq);
                if (nextIteration == null) {
                    nextIteration = findPreparedLocked(queueId, UNSET_WINDOW_SEQ);
                }
                Item effectiveItem = item != null ? item : (nextIteration != null ? nextIteration.item : currentItem);
                startNewSessionLocked(queueId, effectiveItem,
                        nextIteration != null ? nextIteration.key.windowSeq : UNSET_WINDOW_SEQ);
                if (nextIteration != null) {
                    hydrateFromPreparedLocked(nextIteration);
                }
                revision++;
                notify = buildSnapshotLocked();
            } else {
                // Seek (reason 1/2), internal reselect (4), or same-item timeline refresh (-1):
                // Preserve sessionId and per-play override!
                if (item != null && !Objects.equals(currentItem, item)) {
                    currentItem = item;
                    revision++;
                    notify = buildSnapshotLocked();
                }
            }
        }
        if (notify != null) dispatch(notify);
    }

    /**
     * Called on external queue reset / manual re-tap of even the same song
     * (ExoMediaPlayer.prepare(PlaybackQueueItemProvider, ...) or onPlaybackQueueChanged).
     */
    void onExternalQueueReset() {
        Snapshot notify = null;
        synchronized (lock) {
            // Bump sessionId and clear override & active binding so re-tapping the same song starts fresh.
            resetSessionLocked(true);
            preparedPeriods.clear();
            staleHostPeriods.clear();
            recentFormats.clear();
            revision++;
            notify = buildSnapshotLocked();
        }
        if (notify != null) dispatch(notify);
    }

    /**
     * Called on ExoMediaPlayer.stop() or release().
     */
    void onPlayerStopped(boolean released) {
        Snapshot notify = null;
        synchronized (lock) {
            if (activeQueueId != -1L || currentItem != null || overrideState != ControlMode.NATIVE || switching) {
                resetSessionLocked(true);
                if (released) {
                    preparedPeriods.clear();
                staleHostPeriods.clear();
                    recentFormats.clear();
                    hostSwitchAvailable = false;
                    hostSwitchUnavailableReason = "播放器已释放";
                }
                revision++;
                notify = buildSnapshotLocked();
            }
        }
        if (notify != null) dispatch(notify);
    }

    /**
     * Called on ExoMediaPlayer.onPlayerStateChanged(playWhenReady, playbackState).
     * Pause/resume/buffering preserve the current session and override; STATE_IDLE (1)
     * and STATE_READY (3) clear switching once reload track selection has finished.
     */
    void onPlayerStateChanged(boolean playWhenReady, int playbackState) {
        Snapshot notify = null;
        synchronized (lock) {
            if ((playbackState == 1 || playbackState == 3) && switching && !awaitingReloadSelection) {
                switching = false;
                revision++;
                notify = buildSnapshotLocked();
            }
        }
        if (notify != null) dispatch(notify);
    }

    /** Re-evaluate an online period after a USB path change, without issuing a menu command. */
    ReloadRequest requestUsbReselection(long expectedSessionId, boolean nativePath) {
        Snapshot next;
        ReloadRequest req;
        synchronized (lock) {
            if (!active || sessionId != expectedSessionId || !hostSwitchAvailable || activeQueueId < 0
                    || currentItem == null || !currentItem.isStreamingAutoEligible() || singStereoOnly
                    || awaitingReloadSelection || switching || spatialPending) return null;
            decisionGeneration++;
            OverrideSnapshot rollback = currentOverrideLocked();
            if (!nativePath && manualMode == Mode.ATMOS) {
                overrideState = controlMode = ControlMode.NATIVE;
                manualMode = null;
                manualRateHz = 0;
            }
            spatialExitCommand = -1L;
            pendingRollback = rollback;
            activeReloadToken = ++reloadTokenSequence;
            switching = awaitingReloadSelection = true;
            revision++;
            next = buildSnapshotLocked();
            req = new ReloadRequest(sessionId, activeReloadToken, activeQueueId, true,
                    new SwitchResult(SwitchResult.Status.APPLIED, sessionId, next, "正在更新 USB 音频路径"), rollback);
        }
        dispatch(next);
        return req;
    }

    ReloadRequest requestManualMode(long expectedSessionId, Mode mode) {
        return requestManualMode(expectedSessionId, mode, 0);
    }

    ReloadRequest requestManualMode(long expectedSessionId, Mode mode, int rateHz) {
        return requestManualMode(expectedSessionId, mode, rateHz, false);
    }

    ReloadRequest requestManualMode(long expectedSessionId, Mode mode, int rateHz, boolean spatialPlaying) {
        Snapshot notify = null;
        ReloadRequest req;
        synchronized (lock) {
            if (!active) {
                return rejected(SwitchResult.Status.NOT_ACTIVE, "音质切换未开启");
            }
            if (expectedSessionId <= NO_SESSION || expectedSessionId != this.sessionId) {
                return rejected(SwitchResult.Status.STALE_SESSION, "歌曲已切换，请重新打开音质菜单");
            }
            if (currentItem == null || !currentItem.isSong() || activeQueueId < 0) {
                return rejected(SwitchResult.Status.UNSUPPORTED_ITEM, "当前没有可切换音质的歌曲");
            }
            FormatInfo playing = actualFormat != null ? actualFormat : selectedFormat;
            boolean leavingSpatial = manualSpatial || spatialPlaying;
            boolean localClock = currentItem.downloaded && leavingSpatial && playing != null && playing.mode == mode;
            if (mode == null || !availableModes.contains(mode) && !localClock) {
                return rejected(SwitchResult.Status.MODE_UNAVAILABLE, "这首歌没有所选音质的音轨");
            }
            if (rateHz != 0 && (rateHz < 0 || !rateFormats.containsKey(mode)
                    || rateFormats.get(mode).stream().noneMatch(f -> f.sampleRate == rateHz))) {
                return rejected(SwitchResult.Status.MODE_UNAVAILABLE, "所选采样率已不可用，请重新打开音质菜单");
            }
            boolean alreadyPlaying = !switching && playing != null && playing.mode == mode
                    && (rateHz == 0 || playing.sampleRate == rateHz);
            if (!hostSwitchAvailable && !(leavingSpatial && alreadyPlaying)) {
                return rejected(SwitchResult.Status.HOST_UNAVAILABLE, hostSwitchUnavailableReason);
            }
            if (!leavingSpatial && !spatialFailed && overrideState == ControlMode.MANUAL && manualMode == mode && !switching
                    && manualRateHz == rateHz && (rateHz == 0 || alreadyPlaying)) {
                Snapshot snap = buildSnapshotLocked();
                return new ReloadRequest(sessionId, activeReloadToken, activeQueueId, false,
                        new SwitchResult(SwitchResult.Status.NO_OP, sessionId, snap, "当前已使用此音质"), null);
            }

            decisionGeneration++;
            OverrideSnapshot rollback = captureOverrideLocked();
            clearSpatialLocked();
            if (mode != Mode.ATMOS) spatialExitCommand = commands.incrementAndGet();
            // A tier tap after a pinned rate restores its ordinary best candidate.
            boolean resetToDefault = rateHz == 0 && manualRateHz > 0 && manualMode == mode
                    && candidateFormats.containsKey(mode) && candidateFormats.get(mode).sampleRate != manualRateHz;
            // A native adaptive group can currently render this Hz without being pinned.
            // Make the first explicit rate request a fixed selection, even when the badge matches.
            boolean firstPin = !leavingSpatial && rateHz > 0 && manualRateHz != rateHz;
            if (alreadyPlaying && !resetToDefault && !firstPin) {
                // Even a no-reload pin supersedes in-flight auto decisions.
                activeReloadToken = ++reloadTokenSequence;
                // Already playing the exact candidate: pin manual override atomically without audio glitch.
                overrideState = ControlMode.MANUAL;
                manualMode = mode;
                manualRateHz = rateHz;
                controlMode = ControlMode.MANUAL;
                automaticApplied = false;
                automaticMode = null;
                switching = false;
                awaitingReloadSelection = false;
                revision++;
                Snapshot snap = buildSnapshotLocked();
                notify = snap;
                req = new ReloadRequest(sessionId, activeReloadToken, activeQueueId, false,
                        new SwitchResult(SwitchResult.Status.APPLIED, sessionId, snap, "本次播放使用" + mode.label),
                        rollback);
            } else {
                long token = ++reloadTokenSequence;
                overrideState = ControlMode.MANUAL;
                manualMode = mode;
                manualRateHz = rateHz;
                controlMode = ControlMode.MANUAL;
                automaticApplied = false;
                automaticMode = null;
                switching = true;
                awaitingReloadSelection = true;
                activeReloadToken = token;
                pendingRollback = rollback;
                revision++;
                Snapshot snap = buildSnapshotLocked();
                notify = snap;
                req = new ReloadRequest(sessionId, token, activeQueueId, true,
                        new SwitchResult(SwitchResult.Status.APPLIED, sessionId, snap, "正在切换至" + mode.label),
                        rollback);
            }
        }
        if (notify != null) dispatch(notify);
        return req;
    }

    ReloadRequest requestRestoreNative(long expectedSessionId) {
        return requestRestoreNative(expectedSessionId, false);
    }

    ReloadRequest requestRestoreNative(long expectedSessionId, boolean companion) {
        Snapshot notify = null;
        ReloadRequest req;
        synchronized (lock) {
            if (!active) {
                return rejected(SwitchResult.Status.NOT_ACTIVE, "音质切换未开启");
            }
            if (expectedSessionId <= NO_SESSION || expectedSessionId != this.sessionId) {
                return rejected(SwitchResult.Status.STALE_SESSION, "歌曲已切换，请重新打开音质菜单");
            }
            if (currentItem == null || !currentItem.isSong() || activeQueueId < 0) {
                return rejected(SwitchResult.Status.UNSUPPORTED_ITEM, "当前没有正在播放的歌曲");
            }
            boolean nativeClock = !switching && !automaticApplied && overrideState != ControlMode.MANUAL;
            boolean keepClock = (manualSpatial || companion) && (nativeClock || currentItem.downloaded);
            if (!hostSwitchAvailable && !keepClock) {
                return rejected(SwitchResult.Status.HOST_UNAVAILABLE, hostSwitchUnavailableReason);
            }
            if (!keepClock && (overrideState == ControlMode.NATIVE_BYPASS
                    || (overrideState == ControlMode.NATIVE && !automaticApplied && controlMode == ControlMode.NATIVE))
                    && !switching) {
                Snapshot snap = buildSnapshotLocked();
                return new ReloadRequest(sessionId, activeReloadToken, activeQueueId, false,
                        new SwitchResult(SwitchResult.Status.NO_OP, sessionId, snap, "当前已使用默认音质"), null);
            }

            decisionGeneration++;
            OverrideSnapshot rollback = captureOverrideLocked();
            clearSpatialLocked();
            spatialExitCommand = commands.incrementAndGet();
            long token = ++reloadTokenSequence;
            overrideState = ControlMode.NATIVE_BYPASS;
            manualMode = null;
            manualRateHz = 0;
            controlMode = ControlMode.NATIVE_BYPASS;
            automaticApplied = false;
            automaticMode = null;
            switching = !keepClock;
            awaitingReloadSelection = !keepClock;
            activeReloadToken = token;
            pendingRollback = keepClock ? null : rollback;
            revision++;
            Snapshot snap = buildSnapshotLocked();
            notify = snap;
            req = new ReloadRequest(sessionId, token, activeQueueId, !keepClock,
                    new SwitchResult(SwitchResult.Status.APPLIED, sessionId, snap, "正在恢复本次播放的默认音质"),
                    rollback);
        }
        if (notify != null) dispatch(notify);
        return req;
    }

    /**
     * Temporarily enforces stereo-only track selection while Sing vocal separation is actively running,
     * switching a Dolby Atmos song to the best available stereo track and restoring the original
     * Dolby/auto/native strategy when Sing stops — without ever mutating persisted user settings.
     */
    ReloadRequest requestSingStereoMode(boolean enable, Settings.Route preferredAutoRoute) {
        return requestSingStereoMode(enable, preferredAutoRoute, true);
    }

    void releaseSingForTransition() {
        requestSingStereoMode(false, null, false);
    }

    private ReloadRequest requestSingStereoMode(boolean enable, Settings.Route preferredAutoRoute,
                                                boolean allowReload) {
        Snapshot notify = null;
        ReloadRequest req;
        synchronized (lock) {
            if (!active) {
                return rejected(SwitchResult.Status.NOT_ACTIVE, "暂时无法切换至立体声");
            }
            if (enable) {
                if (singStereoOnly && !isPlayingDolbyLocked()) {
                    Snapshot snap = buildSnapshotLocked();
                    return new ReloadRequest(sessionId, activeReloadToken, activeQueueId, false,
                            new SwitchResult(SwitchResult.Status.NO_OP, sessionId, snap, "人声分离正在使用立体声"), null);
                }
                if (currentItem == null || !currentItem.isSong() || activeQueueId < 0) {
                    changeSingLocked(true);
                    singForcedStereoOnCurrentSession = false;
                    singTargetStereoMode = null;
                    preSingOverride = null;
                    revision++;
                    Snapshot snap = buildSnapshotLocked();
                    notify = snap;
                    req = new ReloadRequest(sessionId, activeReloadToken, activeQueueId, false,
                            new SwitchResult(SwitchResult.Status.NO_OP, sessionId, snap, "人声分离已就绪，播放时将使用立体声"), null);
                } else if (!isPlayingDolbyLocked()) {
                    changeSingLocked(true);
                    singForcedStereoOnCurrentSession = false;
                    singTargetStereoMode = null;
                    preSingOverride = null;
                    revision++;
                    Snapshot snap = buildSnapshotLocked();
                    notify = snap;
                    req = new ReloadRequest(sessionId, activeReloadToken, activeQueueId, false,
                            new SwitchResult(SwitchResult.Status.NO_OP, sessionId, snap, "当前已是立体声音轨"), null);
                } else {
                    Mode bestStereo = findBestStereoModeLocked(preferredAutoRoute);
                    if (bestStereo == null || !hostSwitchAvailable) {
                        boolean changed = singStereoOnly || singForcedStereoOnCurrentSession;
                        changeSingLocked(false);
                        singForcedStereoOnCurrentSession = false;
                        singTargetStereoMode = null;
                        preSingOverride = null;
                        if (changed) {
                            revision++;
                            notify = buildSnapshotLocked();
                        }
                        req = bestStereo == null
                                ? rejected(SwitchResult.Status.MODE_UNAVAILABLE,
                                        "这首歌没有可用的立体声音轨，无法开启人声分离")
                                : rejected(SwitchResult.Status.HOST_UNAVAILABLE,
                                        "无法切换杜比音轨（" + (hostSwitchUnavailableReason != null ? hostSwitchUnavailableReason : "宿主不可用") + "）");
                    } else {
                        OverrideSnapshot rollback = captureOverrideLocked();
                        long token = ++reloadTokenSequence;
                        preSingOverride = rollback;
                        changeSingLocked(true);
                        singForcedStereoOnCurrentSession = true;
                        singTargetStereoMode = bestStereo;
                        singReloadToken = token;
                        switching = true;
                        awaitingReloadSelection = true;
                        activeReloadToken = token;
                        pendingRollback = rollback;
                        revision++;
                        Snapshot snap = buildSnapshotLocked();
                        notify = snap;
                        req = new ReloadRequest(sessionId, token, activeQueueId, true,
                                new SwitchResult(SwitchResult.Status.APPLIED, sessionId, snap,
                                        "人声分离已临时从杜比全景声切换至立体声：" + bestStereo.label),
                                rollback);
                    }
                }
            } else {
                if (!singStereoOnly && !singForcedStereoOnCurrentSession) {
                    Snapshot snap = buildSnapshotLocked();
                    return new ReloadRequest(sessionId, activeReloadToken, activeQueueId, false,
                            new SwitchResult(SwitchResult.Status.NO_OP, sessionId, snap, "当前使用原有音质设置"), null);
                }
                // The two decks already have their tracks. Never rebuild either during a fade.
                if (singReloadToken == activeReloadToken && awaitingReloadSelection) {
                    activeReloadToken = ++reloadTokenSequence;
                    awaitingReloadSelection = false;
                    switching = false;
                }
                boolean shouldRestoreAtmos = allowReload && singForcedStereoOnCurrentSession
                        && currentItem != null && currentItem.isSong() && activeQueueId >= 0
                        && hostSwitchAvailable
                        && (availableModes.isEmpty() || availableModes.contains(Mode.ATMOS));
                OverrideSnapshot restoreTarget = preSingOverride;
                changeSingLocked(false);
                singForcedStereoOnCurrentSession = false;
                singTargetStereoMode = null;
                preSingOverride = null;
                if (restoreTarget != null) {
                    overrideState = restoreTarget.override;
                    manualMode = restoreTarget.manualMode;
                    manualRateHz = restoreTarget.manualRateHz;
                }
                if (shouldRestoreAtmos) {
                    // Rolling back a host reload must never turn the microphone back on.
                    OverrideSnapshot rollback = currentOverrideLocked();
                    pendingRollback = rollback;
                    long token = ++reloadTokenSequence;
                    switching = true;
                    awaitingReloadSelection = true;
                    activeReloadToken = token;
                    revision++;
                    Snapshot snap = buildSnapshotLocked();
                    notify = snap;
                    req = new ReloadRequest(sessionId, token, activeQueueId, true,
                            new SwitchResult(SwitchResult.Status.APPLIED, sessionId, snap,
                                    "人声分离已关闭，正在恢复杜比全景声"),
                            rollback);
                } else {
                    revision++;
                    Snapshot snap = buildSnapshotLocked();
                    notify = snap;
                    req = new ReloadRequest(sessionId, activeReloadToken, activeQueueId, false,
                            new SwitchResult(SwitchResult.Status.NO_OP, sessionId, snap,
                                    "人声分离已关闭，已恢复原有音质设置"),
                            null);
                }
            }
        }
        if (notify != null) dispatch(notify);
        return req;
    }

    private boolean isPlayingDolbyLocked() {
        if (actualFormat != null) return actualFormat.isDolby();
        return selectedFormat != null && selectedFormat.isDolby();
    }

    private Mode findBestStereoModeLocked(Settings.Route preferredAutoRoute) {
        if (preferredAutoRoute != null) {
            for (Mode tier : preferredAutoRoute.active()) {
                if (tier != Mode.ATMOS && availableModes.contains(tier)) return tier;
            }
        }
        for (Mode tier : Settings.TIERS) {
            if (tier != Mode.ATMOS && availableModes.contains(tier)) return tier;
        }
        return null;
    }

    /**
     * Checks whether a posted host reload is still the latest valid reload for this session.
     */
    boolean isReloadCurrent(long expectedSessionId, long expectedReloadToken, long expectedQueueId) {
        synchronized (lock) {
            return active
                    && this.sessionId == expectedSessionId
                    && this.activeReloadToken == expectedReloadToken
                    && this.activeQueueId == expectedQueueId
                    && this.awaitingReloadSelection;
        }
    }

    /**
     * Rolls back an accepted reload request if dispatching or executing on the host player failed.
     */
    boolean expireHostReload(ReloadRequest req) {
        Snapshot notify;
        synchronized (lock) {
            if (req == null || !isReloadCurrent(req.sessionId, req.reloadToken, req.queueId)) return false;
            awaitingReloadSelection = false;
            switching = false;
            pendingRollback = null;
            activeReloadToken = ++reloadTokenSequence;
            singReloadToken = -1L;
            controlMode = ControlMode.NATIVE;
            overrideState = ControlMode.NATIVE;
            manualMode = null;
            manualRateHz = 0;
            automaticApplied = false;
            automaticMode = null;
            lastSelectionRecord = "宿主未确认音轨切换，保留实际播放状态";
            revision++;
            notify = buildSnapshotLocked();
        }
        dispatch(notify);
        return true;
    }

    SwitchResult failReload(ReloadRequest req, String reason) {
        return failReload(req, reason, true);
    }

    SwitchResult failReload(ReloadRequest req, String reason, boolean canRestoreSpatial) {
        Snapshot notify = null;
        SwitchResult failed;
        synchronized (lock) {
            if (req != null && req.rollbackState != null
                    && this.sessionId == req.sessionId
                    && this.activeReloadToken == req.reloadToken && awaitingReloadSelection
                    && req.queueId == activeQueueId && req.needsHostReload) {
                OverrideSnapshot prev = req.rollbackState;
                this.overrideState = prev.override;
                this.manualMode = prev.manualMode;
                this.manualRateHz = prev.manualRateHz;
                this.controlMode = prev.controlMode;
                this.automaticApplied = prev.automaticApplied;
                this.automaticMode = prev.automaticMode;
                switching = false;
                awaitingReloadSelection = false;
                pendingRollback = null;
                // Never resurrect an older pending task. Only the Sing activation itself
                // can undo its guard on failure, independent of later microphone changes.
                if (req.reloadToken == singReloadToken) {
                    changeSingLocked(false);
                    singForcedStereoOnCurrentSession = false;
                    singTargetStereoMode = null;
                    preSingOverride = null;
                }
                if (interactiveEnabled && spatialExitCommand == commands.get()) {
                    spatialExitCommand = -1L;
                    spatialFailed = prev.spatialFailed;
                    if (prev.manualSpatial && canRestoreSpatial) {
                        manualSpatial = true;
                        spatialPending = !singStereoOnly;
                        commands.incrementAndGet();
                    }
                }
                revision++;
                notify = buildSnapshotLocked();
            }
            Snapshot snap = notify != null ? notify : buildSnapshotLocked();
            failed = new SwitchResult(SwitchResult.Status.HOST_UNAVAILABLE, snap.sessionId, snap,
                    reason == null || reason.isEmpty() ? "无法切换音质，请重试" : reason);
        }
        if (notify != null) dispatch(notify);
        return failed;
    }

    private ReloadRequest rejected(SwitchResult.Status status, String reason) {
        Snapshot snap = buildSnapshotLocked();
        return new ReloadRequest(snap.sessionId, activeReloadToken, activeQueueId, false,
                new SwitchResult(status, snap.sessionId, snap, reason), null);
    }

    private OverrideSnapshot captureOverrideLocked() {
        if (!awaitingReloadSelection || pendingRollback == null) return currentOverrideLocked();
        OverrideSnapshot host = pendingRollback;
        // Repeated stereo taps share the last stable choice. A newer SE request
        // (including a rejection or timeout) replaces only the companion state.
        if (spatialExitCommand == commands.get()) return host;
        return new OverrideSnapshot(host.override, host.manualMode, host.manualRateHz, host.controlMode,
                host.automaticApplied, host.automaticMode, manualSpatial, spatialFailed);
    }

    private OverrideSnapshot currentOverrideLocked() {
        return new OverrideSnapshot(overrideState, manualMode, manualRateHz, controlMode,
                automaticApplied, automaticMode, manualSpatial, spatialFailed);
    }

    private void startNewSessionLocked(long queueId, Item item, long windowSeq) {
        clearSpatialLocked();
        this.sessionId = ++sessionSequence;
        this.activeQueueId = queueId;
        this.activeWindowSeq = windowSeq;
        this.currentItem = item;
        this.availableModes = Collections.emptyList();
        this.candidateFormats = Collections.emptyMap();
        this.rateFormats = Collections.emptyMap();
        this.overrideState = ControlMode.NATIVE;
        this.manualMode = null;
        this.manualRateHz = 0;
        this.controlMode = ControlMode.NATIVE;
        this.automaticApplied = false;
        this.automaticMode = null;
        this.switching = false;
        this.awaitingReloadSelection = false;
        pendingRollback = null;
        this.selectedFormat = null;
        this.actualFormat = null;
        this.singForcedStereoOnCurrentSession = false;
        this.singTargetStereoMode = null;
        this.preSingOverride = null;
    }

    private void resetSessionLocked(boolean bumpSessionId) {
        clearSpatialLocked();
        if (bumpSessionId) {
            this.sessionId = ++sessionSequence;
        } else {
            this.sessionId = NO_SESSION;
        }
        this.activeQueueId = -1L;
        this.activeWindowSeq = UNSET_WINDOW_SEQ;
        this.currentItem = null;
        this.availableModes = Collections.emptyList();
        this.candidateFormats = Collections.emptyMap();
        this.rateFormats = Collections.emptyMap();
        this.overrideState = ControlMode.NATIVE;
        this.manualMode = null;
        this.manualRateHz = 0;
        this.controlMode = ControlMode.NATIVE;
        this.automaticApplied = false;
        this.automaticMode = null;
        this.switching = false;
        this.awaitingReloadSelection = false;
        pendingRollback = null;
        this.selectedFormat = null;
        this.actualFormat = null;
        this.singForcedStereoOnCurrentSession = false;
        this.singTargetStereoMode = null;
        this.preSingOverride = null;
    }

    private void hydrateFromPreparedLocked(PreparedPeriod prepared) {
        this.activeWindowSeq = prepared.key.windowSeq;
        if (prepared.item != null) this.currentItem = prepared.item;
        this.availableModes = prepared.availableModes;
        this.candidateFormats = prepared.candidateFormats;
        this.rateFormats = prepared.rateFormats;
        boolean currentPolicy = prepared.configurationEpoch == configurationEpoch;
        if (!currentPolicy && prepared.automaticApplied) {
            markStalePeriodLocked(prepared.key);
        }
        this.controlMode = currentPolicy ? prepared.controlMode : ControlMode.NATIVE;
        this.automaticApplied = currentPolicy && prepared.automaticApplied && automaticEnabled;
        this.automaticMode = this.automaticApplied ? prepared.automaticMode : null;
        this.selectedFormat = prepared.selectedFormat;
        if (this.singStereoOnly && prepared.availableModes.contains(Mode.ATMOS)
                && prepared.selectedFormat != null && !prepared.selectedFormat.isDolby()) {
            this.singForcedStereoOnCurrentSession = true;
        }
    }

    private void putPreparedLocked(PreparedPeriod prepared) {
        preparedPeriods.remove(prepared.key);
        preparedPeriods.put(prepared.key, prepared);
        while (preparedPeriods.size() > MAX_PREPARED_PERIODS) {
            preparedPeriods.remove(preparedPeriods.keySet().iterator().next());
        }
    }

    private void putRecentFormatLocked(long queueId, FormatInfo format) {
        recentFormats.remove(queueId);
        recentFormats.put(queueId, format);
        while (recentFormats.size() > MAX_RECENT_FORMATS) {
            recentFormats.remove(recentFormats.keySet().iterator().next());
        }
    }

    private PreparedPeriod findPreparedLocked(long queueId, long preferredWindowSeq) {
        PreparedPeriod latest = null;
        for (PreparedPeriod entry : preparedPeriods.values()) {
            if (entry.key.queueId != queueId) continue;
            if (preferredWindowSeq != UNSET_WINDOW_SEQ && entry.key.windowSeq == preferredWindowSeq) {
                return entry;
            }
            latest = entry;
        }
        return latest;
    }

    private PreparedPeriod findPreparedExcludingLocked(long queueId, long excludedWindowSeq) {
        if (excludedWindowSeq == UNSET_WINDOW_SEQ) return null;
        PreparedPeriod latest = null;
        for (PreparedPeriod entry : preparedPeriods.values()) {
            if (entry.key.queueId == queueId && entry.key.windowSeq != excludedWindowSeq) {
                latest = entry;
            }
        }
        return latest;
    }

    private Snapshot buildSnapshotLocked() {
        boolean canSwitch = false;
        String reason = null;
        if (!active) {
            reason = "音质切换未开启";
        } else if (currentItem == null || activeQueueId < 0) {
            reason = "当前没有正在播放的歌曲";
        } else if (!currentItem.isSong()) {
            reason = "当前内容不支持切换音质";
        } else if (availableModes.isEmpty()) {
            reason = "尚未获取可用音轨，请重新播放后再试";
        } else if (!hostSwitchAvailable) {
            reason = hostSwitchUnavailableReason != null ? hostSwitchUnavailableReason : "当前版本的 Apple Music 不支持切换音质";
        } else {
            canSwitch = true;
        }
        return new Snapshot(
                sessionId,
                revision,
                currentItem,
                availableModes,
                candidateFormats,
                manualSpatial ? ControlMode.MANUAL : controlMode,
                !manualSpatial && automaticEnabled && automaticApplied,
                manualSpatial ? null : automaticMode,
                manualSpatial ? Mode.ATMOS : overrideState == ControlMode.MANUAL ? manualMode : null,
                !manualSpatial && overrideState == ControlMode.NATIVE_BYPASS,
                manualSpatial ? spatialPending : switching,
                actualFormat,
                selectedFormat,
                canSwitch,
                reason,
                lastSelectionRecord,
                singStereoOnly,
                rateFormats
        );
    }

    private void dispatch(Snapshot snapshot) {
        List<Consumer<Snapshot>> copy;
        synchronized (lock) {
            if (listeners.isEmpty()) return;
            copy = new ArrayList<>(listeners);
        }
        for (Consumer<Snapshot> listener : copy) {
            try {
                listener.accept(snapshot);
            } catch (Throwable ignored) {
                // Listeners must not break playback callbacks.
            }
        }
    }
}
