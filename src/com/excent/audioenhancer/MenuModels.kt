package com.excent.audioenhancer

import java.util.Collections

/**
 * Audio quality tier classification reported by the coordinator from actual rendered / candidate tracks.
 */
enum class MenuQualityTier {
    NONE,
    EFFICIENT,
    HIGH,
    LOSSLESS,
    HI_RES,
    ATMOS,
    OTHER,
}

/**
 * Runtime material tier resolved for the anchored overlay menu in strict priority order:
 * 1. AM++ enabled & usable liquid-glass bottom bar
 * 2. Miuix 0.9.4-rc01 menu material
 * 3. Apple Music 1626 / AM++ native bottom bar
 */
enum class MenuMaterialTier {
    AMPP_BOTTOM_BAR_GLASS,
    MIUIX_MENU,
    APPLE_MUSIC_BOTTOM_BAR,
    UNAVAILABLE,
}

/**
 * Presentation mode of the player badge menu.
 */
enum class MenuPresentationMode {
    SHORT_PRESS_FULL,
    LONG_PRESS_QUICK,
}

/**
 * Independent feature switches for player badge presentation, menus, and optional shared-element transitions.
 * All switches default to false so host views remain untouched until explicitly enabled.
 */
class MenuConfig @JvmOverloads constructor(
    @JvmField val extendedBadgesEnabled: Boolean,
    @JvmField val shortPressMenuEnabled: Boolean,
    @JvmField val longPressMenuEnabled: Boolean,
    @JvmField val shortPressSharedElementEnabled: Boolean,
    @JvmField val longPressSharedElementEnabled: Boolean,
    @JvmField val liquidGlassMenuEnabled: Boolean = false,
) {
    fun withExtendedBadges(enabled: Boolean): MenuConfig = MenuConfig(
        extendedBadgesEnabled = enabled,
        shortPressMenuEnabled = shortPressMenuEnabled,
        longPressMenuEnabled = longPressMenuEnabled,
        shortPressSharedElementEnabled = shortPressSharedElementEnabled,
        longPressSharedElementEnabled = longPressSharedElementEnabled,
        liquidGlassMenuEnabled = liquidGlassMenuEnabled,
    )

    fun withShortPressMenu(enabled: Boolean): MenuConfig = MenuConfig(
        extendedBadgesEnabled = extendedBadgesEnabled,
        shortPressMenuEnabled = enabled,
        longPressMenuEnabled = longPressMenuEnabled,
        shortPressSharedElementEnabled = shortPressSharedElementEnabled,
        longPressSharedElementEnabled = longPressSharedElementEnabled,
        liquidGlassMenuEnabled = liquidGlassMenuEnabled,
    )

    fun withLongPressMenu(enabled: Boolean): MenuConfig = MenuConfig(
        extendedBadgesEnabled = extendedBadgesEnabled,
        shortPressMenuEnabled = shortPressMenuEnabled,
        longPressMenuEnabled = enabled,
        shortPressSharedElementEnabled = shortPressSharedElementEnabled,
        longPressSharedElementEnabled = longPressSharedElementEnabled,
        liquidGlassMenuEnabled = liquidGlassMenuEnabled,
    )

    fun withShortPressSharedElement(enabled: Boolean): MenuConfig = MenuConfig(
        extendedBadgesEnabled = extendedBadgesEnabled,
        shortPressMenuEnabled = shortPressMenuEnabled,
        longPressMenuEnabled = longPressMenuEnabled,
        shortPressSharedElementEnabled = enabled,
        longPressSharedElementEnabled = longPressSharedElementEnabled,
        liquidGlassMenuEnabled = liquidGlassMenuEnabled,
    )

    fun withLongPressSharedElement(enabled: Boolean): MenuConfig = MenuConfig(
        extendedBadgesEnabled = extendedBadgesEnabled,
        shortPressMenuEnabled = shortPressMenuEnabled,
        longPressMenuEnabled = longPressMenuEnabled,
        shortPressSharedElementEnabled = shortPressSharedElementEnabled,
        longPressSharedElementEnabled = enabled,
        liquidGlassMenuEnabled = liquidGlassMenuEnabled,
    )

    fun withLiquidGlassMenu(enabled: Boolean): MenuConfig = MenuConfig(
        extendedBadgesEnabled = extendedBadgesEnabled,
        shortPressMenuEnabled = shortPressMenuEnabled,
        longPressMenuEnabled = longPressMenuEnabled,
        shortPressSharedElementEnabled = shortPressSharedElementEnabled,
        longPressSharedElementEnabled = longPressSharedElementEnabled,
        liquidGlassMenuEnabled = enabled,
    )

    fun sharedElementEnabled(mode: MenuPresentationMode): Boolean = when (mode) {
        MenuPresentationMode.SHORT_PRESS_FULL -> shortPressSharedElementEnabled
        MenuPresentationMode.LONG_PRESS_QUICK -> longPressSharedElementEnabled
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MenuConfig) return false
        return extendedBadgesEnabled == other.extendedBadgesEnabled &&
            shortPressMenuEnabled == other.shortPressMenuEnabled &&
            longPressMenuEnabled == other.longPressMenuEnabled &&
            shortPressSharedElementEnabled == other.shortPressSharedElementEnabled &&
            longPressSharedElementEnabled == other.longPressSharedElementEnabled &&
            liquidGlassMenuEnabled == other.liquidGlassMenuEnabled
    }

    override fun hashCode(): Int {
        var result = extendedBadgesEnabled.hashCode()
        result = 31 * result + shortPressMenuEnabled.hashCode()
        result = 31 * result + longPressMenuEnabled.hashCode()
        result = 31 * result + shortPressSharedElementEnabled.hashCode()
        result = 31 * result + longPressSharedElementEnabled.hashCode()
        result = 31 * result + liquidGlassMenuEnabled.hashCode()
        return result
    }

    override fun toString(): String =
        "MenuConfig(extended=$extendedBadgesEnabled, short=$shortPressMenuEnabled, long=$longPressMenuEnabled, " +
            "shortShared=$shortPressSharedElementEnabled, longShared=$longPressSharedElementEnabled, " +
            "liquidGlass=$liquidGlassMenuEnabled)"

    companion object {
        private val DEFAULT = MenuConfig(
            extendedBadgesEnabled = false,
            shortPressMenuEnabled = false,
            longPressMenuEnabled = false,
            shortPressSharedElementEnabled = false,
            longPressSharedElementEnabled = false,
            liquidGlassMenuEnabled = false,
        )

        @JvmStatic
        fun defaults(): MenuConfig = DEFAULT
    }
}

/**
 * Actual rendered audio format for the active playback item.
 */
class MenuRenderedFormat(
    @JvmField val tier: MenuQualityTier,
    @JvmField val codec: String?,
    @JvmField val sampleRateHz: Int,
    @JvmField val bitDepth: Int,
    @JvmField val bitrateBps: Int,
    @JvmField val title: String?,
    @JvmField val encodingSummary: String?,
    @JvmField val sourceNote: String?,
    @JvmField val playbackQueueId: Long,
    @JvmField val active: Boolean,
) {
    // Ordinary long-press menus remain compact. Only a sourced Atmos render needs a header.
    val showSpatialHeader: Boolean
        get() = active && tier == MenuQualityTier.ATMOS && !sourceNote.isNullOrBlank()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MenuRenderedFormat) return false
        return tier == other.tier &&
            codec == other.codec &&
            sampleRateHz == other.sampleRateHz &&
            bitDepth == other.bitDepth &&
            bitrateBps == other.bitrateBps &&
            title == other.title &&
            encodingSummary == other.encodingSummary &&
            sourceNote == other.sourceNote &&
            playbackQueueId == other.playbackQueueId &&
            active == other.active
    }

    override fun hashCode(): Int {
        var result = tier.hashCode()
        result = 31 * result + (codec?.hashCode() ?: 0)
        result = 31 * result + sampleRateHz
        result = 31 * result + bitDepth
        result = 31 * result + bitrateBps
        result = 31 * result + (title?.hashCode() ?: 0)
        result = 31 * result + (encodingSummary?.hashCode() ?: 0)
        result = 31 * result + (sourceNote?.hashCode() ?: 0)
        result = 31 * result + playbackQueueId.hashCode()
        result = 31 * result + active.hashCode()
        return result
    }

    companion object {
        private val INACTIVE = MenuRenderedFormat(
            tier = MenuQualityTier.NONE,
            codec = null,
            sampleRateHz = 0,
            bitDepth = 0,
            bitrateBps = 0,
            title = null,
            encodingSummary = null,
            sourceNote = null,
            playbackQueueId = -1L,
            active = false,
        )

        @JvmStatic
        fun inactive(): MenuRenderedFormat = INACTIVE
    }
}

/**
 * Single ordered track candidate exposed by the coordinator for the current playback.
 */
class MenuTrackCandidate @JvmOverloads constructor(
    @JvmField val id: String,
    @JvmField val tier: MenuQualityTier,
    @JvmField val title: String,
    @JvmField val subtitle: String?,
    @JvmField val sampleRateHz: Int,
    @JvmField val bitDepth: Int,
    @JvmField val bitrateBps: Int,
    @JvmField val codec: String?,
    @JvmField val selected: Boolean,
    @JvmField val available: Boolean,
    @JvmField val badgeTag: String?,
    rateOptions: List<MenuTrackCandidate> = emptyList(),
    /** Non-null only for a specific Hz child; a tier's representative Hz is not a pin. */
    @JvmField val parentId: String? = null,
) {
    @JvmField val rateOptions: List<MenuTrackCandidate> =
        if (rateOptions.isEmpty()) emptyList() else Collections.unmodifiableList(ArrayList(rateOptions))

    init {
        require(parentId == null || (sampleRateHz > 0 && rateOptions.isEmpty()))
        require(id.isNotBlank()) { "MenuTrackCandidate.id must not be blank" }
        require(title.isNotBlank()) { "MenuTrackCandidate.title must not be blank" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MenuTrackCandidate) return false
        return id == other.id &&
            tier == other.tier &&
            title == other.title &&
            subtitle == other.subtitle &&
            sampleRateHz == other.sampleRateHz &&
            bitDepth == other.bitDepth &&
            bitrateBps == other.bitrateBps &&
            codec == other.codec &&
            selected == other.selected &&
            available == other.available &&
            badgeTag == other.badgeTag &&
            rateOptions == other.rateOptions &&
            parentId == other.parentId
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + tier.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + (subtitle?.hashCode() ?: 0)
        result = 31 * result + sampleRateHz
        result = 31 * result + bitDepth
        result = 31 * result + bitrateBps
        result = 31 * result + (codec?.hashCode() ?: 0)
        result = 31 * result + selected.hashCode()
        result = 31 * result + available.hashCode()
        result = 31 * result + (badgeTag?.hashCode() ?: 0)
        result = 31 * result + rateOptions.hashCode()
        result = 31 * result + (parentId?.hashCode() ?: 0)
        return result
    }
}

/**
 * Actual auto-takeover runtime state for the current playback.
 */
class MenuTakeoverState @JvmOverloads constructor(
    @JvmField val autoTakeoverActive: Boolean,
    @JvmField val bypassedForCurrentPlay: Boolean,
    @JvmField val manualOverrideActive: Boolean,
    @JvmField val activeOverrideCandidateId: String?,
    @JvmField val statusSummary: String?,
    private val spatialMenu: Boolean = false,
) {
    fun canExitForCurrentPlay(): Boolean = !bypassedForCurrentPlay &&
        (autoTakeoverActive || (manualOverrideActive && spatialMenu))

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MenuTakeoverState) return false
        return spatialMenu == other.spatialMenu && autoTakeoverActive == other.autoTakeoverActive &&
            bypassedForCurrentPlay == other.bypassedForCurrentPlay &&
            manualOverrideActive == other.manualOverrideActive &&
            activeOverrideCandidateId == other.activeOverrideCandidateId &&
            statusSummary == other.statusSummary
    }

    override fun hashCode(): Int {
        var result = 31 * spatialMenu.hashCode() + autoTakeoverActive.hashCode()
        result = 31 * result + bypassedForCurrentPlay.hashCode()
        result = 31 * result + manualOverrideActive.hashCode()
        result = 31 * result + (activeOverrideCandidateId?.hashCode() ?: 0)
        result = 31 * result + (statusSummary?.hashCode() ?: 0)
        return result
    }

    companion object {
        private val INACTIVE = MenuTakeoverState(
            autoTakeoverActive = false,
            bypassedForCurrentPlay = false,
            manualOverrideActive = false,
            activeOverrideCandidateId = null,
            statusSummary = null,
        )

        @JvmStatic
        fun inactive(): MenuTakeoverState = INACTIVE
    }
}

/**
 * Immutable playback snapshot consumed by player badge rendering and short/long-press menus.
 */
class MenuPlaybackSnapshot @JvmOverloads constructor(
    renderedFormat: MenuRenderedFormat?,
    orderedCandidates: List<MenuTrackCandidate>?,
    takeoverState: MenuTakeoverState?,
    @JvmField val canSwitchTrack: Boolean,
    @JvmField val switchUnavailableReason: String?,
    @JvmField val sessionId: Long = PlaybackSession.NO_SESSION,
) {
    @JvmField
    val renderedFormat: MenuRenderedFormat = renderedFormat ?: MenuRenderedFormat.inactive()

    @JvmField
    val orderedCandidates: List<MenuTrackCandidate> = if (orderedCandidates.isNullOrEmpty()) {
        Collections.emptyList()
    } else {
        Collections.unmodifiableList(ArrayList(orderedCandidates))
    }

    @JvmField
    val takeoverState: MenuTakeoverState = takeoverState ?: MenuTakeoverState.inactive()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MenuPlaybackSnapshot) return false
        return sessionId == other.sessionId && renderedFormat == other.renderedFormat &&
            orderedCandidates == other.orderedCandidates &&
            takeoverState == other.takeoverState &&
            canSwitchTrack == other.canSwitchTrack &&
            switchUnavailableReason == other.switchUnavailableReason
    }

    override fun hashCode(): Int {
        var result = 31 * sessionId.hashCode() + renderedFormat.hashCode()
        result = 31 * result + orderedCandidates.hashCode()
        result = 31 * result + takeoverState.hashCode()
        result = 31 * result + canSwitchTrack.hashCode()
        result = 31 * result + (switchUnavailableReason?.hashCode() ?: 0)
        return result
    }

    companion object {
        private val EMPTY = MenuPlaybackSnapshot(
            renderedFormat = MenuRenderedFormat.inactive(),
            orderedCandidates = Collections.emptyList(),
            takeoverState = MenuTakeoverState.inactive(),
            canSwitchTrack = false,
            switchUnavailableReason = null,
        )

        @JvmStatic
        fun empty(): MenuPlaybackSnapshot = EMPTY
    }
}

/**
 * Result returned by coordinator callbacks after handling track selection or temporary takeover opt-out.
 */
class MenuActionResult(
    @JvmField val accepted: Boolean,
    @JvmField val message: String?,
    @JvmField val updatedSnapshot: MenuPlaybackSnapshot?,
) {
    companion object {
        @JvmStatic
        fun accepted(message: String?, updatedSnapshot: MenuPlaybackSnapshot?): MenuActionResult =
            MenuActionResult(true, message, updatedSnapshot)

        @JvmStatic
        fun rejected(message: String?): MenuActionResult =
            MenuActionResult(false, message, null)
    }
}
