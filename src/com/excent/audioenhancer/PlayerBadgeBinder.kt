package com.excent.audioenhancer

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import dev.amenhancer.plugin.api.PluginRegistration
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * Decision model for how the native 1626 player badge views should be configured.
 * Kept pure so unit tests can assert extended-badge & native-preservation rules without Android views.
 */
internal enum class PlayerBadgeVisualMode {
    NATIVE_UNMODIFIED,
    PRESERVE_LOSSLESS,
    PRESERVE_HI_RES,
    EXTENDED_DOLBY,
    EXTENDED_HIGH_QUALITY,
    EXTENDED_STANDARD,
}

internal object PlayerBadgePolicy {
    fun resolveVisualMode(config: MenuConfig, format: MenuRenderedFormat): PlayerBadgeVisualMode {
        if (!config.extendedBadgesEnabled) return PlayerBadgeVisualMode.NATIVE_UNMODIFIED
        if (!format.active) return PlayerBadgeVisualMode.NATIVE_UNMODIFIED
        return when (format.tier) {
            MenuQualityTier.LOSSLESS -> PlayerBadgeVisualMode.PRESERVE_LOSSLESS
            MenuQualityTier.HI_RES -> PlayerBadgeVisualMode.PRESERVE_HI_RES
            MenuQualityTier.ATMOS -> PlayerBadgeVisualMode.EXTENDED_DOLBY
            MenuQualityTier.HIGH -> PlayerBadgeVisualMode.EXTENDED_HIGH_QUALITY
            MenuQualityTier.EFFICIENT -> PlayerBadgeVisualMode.EXTENDED_STANDARD
            MenuQualityTier.NONE, MenuQualityTier.OTHER -> PlayerBadgeVisualMode.NATIVE_UNMODIFIED
        }
    }

    /**
     * Falls back to Apple Music's live Y0 state model when ExoPlayer format callbacks arrive late
     * (e.g., when a feature toggle changes mid-song or periodUid is omitted).
     */
    fun resolveEffectiveFormat(
        snapshotFormat: MenuRenderedFormat,
        nativeVariant: Int,
        y0BitDepth: Int,
        y0SampleRate: Int,
        y0Codec: String?,
        y0HasActiveTrack: Boolean,
    ): MenuRenderedFormat {
        if (snapshotFormat.active) return snapshotFormat
        val cleanCodec = y0Codec?.takeIf { it.isNotBlank() } ?: ""
        val tier = when (nativeVariant) {
            2 -> MenuQualityTier.LOSSLESS
            3 -> MenuQualityTier.HI_RES
            4, 5 -> MenuQualityTier.ATMOS
            1 -> MenuQualityTier.HIGH
            0 -> if (y0HasActiveTrack) MenuQualityTier.EFFICIENT else MenuQualityTier.NONE
            else -> MenuQualityTier.NONE
        }
        if (tier == MenuQualityTier.NONE) return snapshotFormat
        val effectiveCodec = if (cleanCodec.isNotEmpty()) {
            cleanCodec
        } else {
            when (nativeVariant) {
                2, 3 -> "audio/alac"
                4 -> "audio/eac3-joc"
                5 -> "audio/eac3"
                else -> "audio/mp4a-latm"
            }
        }
        return MenuRenderedFormat(
            tier = tier,
            codec = effectiveCodec,
            sampleRateHz = y0SampleRate.coerceAtLeast(0),
            bitDepth = y0BitDepth.coerceAtLeast(0),
            bitrateBps = 0,
            title = null,
            encodingSummary = null,
            sourceNote = null,
            playbackQueueId = snapshotFormat.playbackQueueId,
            active = true,
        )
    }
}

/**
 * Binds to Apple Music 7.0.3 (1626)'s actual player quality badge views via q8.qb (player_progress_seek_bar.xml).
 * Uses PluginHooks.observe on q8.qb.l() so it never creates an exclusive hook conflict with AM++ or other plugins.
 */
internal class PlayerBadgeBinder(
    private val runtime: PluginContext,
    private val resources: PlayerBadgeResources,
    private val overlayHost: MenuOverlayHost,
    private val configSupplier: () -> MenuConfig,
    private val snapshotSupplier: () -> MenuPlaybackSnapshot,
    private val onRefreshRequest: () -> MenuPlaybackSnapshot,
) {
    private val main = Handler(Looper.getMainLooper())
    private val bindings = Collections.synchronizedMap(WeakHashMap<Any, WeakReference<BoundBadge>>())
    private var registration: PluginRegistration? = null
    @Volatile private var closed = false

    private lateinit var fieldNoTextBadge: Field      // q8.pb.X (ImageView, audio_badge_no_text)
    private lateinit var fieldBadgeText: Field        // q8.pb.Y (CustomTextView, audio_badge_text)
    private lateinit var fieldWithTextBadge: Field    // q8.pb.Z (LinearLayout, audio_badge_with_text)
    private lateinit var fieldKaraokeBadge: Field     // q8.pb.b0 (FullWidthAlphaGradientFlexboxLayout)
    private lateinit var fieldStateModel: Field       // q8.pb.g0 (com.apple.android.music.player.Y0)
    private lateinit var fieldPresenter: Field        // q8.pb.h0 (com.apple.android.music.player.e1)
    private lateinit var fieldNativeClick: Field      // q8.qb.n0 (U8.b, View.OnClickListener)
    private lateinit var fieldNativeVariant: Field    // Y0.W (int audio variant)
    private var fieldY0BitDepth: Field? = null        // Y0.T (int bitDepth)
    private var fieldY0SampleRate: Field? = null      // Y0.U (int sampleRate)
    private var fieldY0Codec: Field? = null           // Y0.V (String codecMimeType)
    private var fieldY0Duration: Field? = null        // Y0.c (int duration)
    private var fieldY0Live: Field? = null            // Y0.a (boolean live)
    private var methodPresenterContext: Method? = null // e1.K() -> Context

    @Throws(ReflectiveOperationException::class)
    fun install() {
        val loader = runtime.hostClassLoader
        val qbClass = Class.forName(PlayerBadgeResources.BINDING_CLASS, false, loader)
        val pbClass = Class.forName(PlayerBadgeResources.BINDING_BASE_CLASS, false, loader)
        val executeBindings = qbClass.getDeclaredMethod(PlayerBadgeResources.BINDING_EXECUTE_METHOD)
            .apply { isAccessible = true }

        fieldNoTextBadge = pbClass.getDeclaredField("X").apply { isAccessible = true }
        fieldBadgeText = pbClass.getDeclaredField("Y").apply { isAccessible = true }
        fieldWithTextBadge = pbClass.getDeclaredField("Z").apply { isAccessible = true }
        fieldKaraokeBadge = pbClass.getDeclaredField("b0").apply { isAccessible = true }
        fieldStateModel = pbClass.getDeclaredField("g0").apply { isAccessible = true }
        fieldPresenter = pbClass.getDeclaredField("h0").apply { isAccessible = true }
        fieldNativeClick = qbClass.getDeclaredField("n0").apply { isAccessible = true }

        val y0Class = Class.forName("com.apple.android.music.player.Y0", false, loader)
        fieldNativeVariant = y0Class.getDeclaredField("W").apply { isAccessible = true }
        fieldY0BitDepth = runCatching { y0Class.getDeclaredField("T").apply { isAccessible = true } }.getOrNull()
        fieldY0SampleRate = runCatching { y0Class.getDeclaredField("U").apply { isAccessible = true } }.getOrNull()
        fieldY0Codec = runCatching { y0Class.getDeclaredField("V").apply { isAccessible = true } }.getOrNull()
        fieldY0Duration = runCatching { y0Class.getDeclaredField("c").apply { isAccessible = true } }.getOrNull()
        fieldY0Live = runCatching { y0Class.getDeclaredField("a").apply { isAccessible = true } }.getOrNull()
        methodPresenterContext = runCatching {
            Class.forName("com.apple.android.music.player.e1", false, loader)
                .getMethod("K").apply { isAccessible = true }
        }.getOrNull()

        registration = runtime.hooks.observe(executeBindings, object : PluginObserver {
            override fun after(call: PluginObservation) {
                if (closed || call.throwable != null) return
                val binding = call.receiver ?: return
                try {
                    onBindingExecuted(binding)
                } catch (error: Throwable) {
                    runtime.log("播放器音质标识绑定失败", error)
                }
            }
        })
    }

    fun refreshAll() {
        if (closed) return
        val task = Runnable {
            if (closed) return@Runnable
            val snapshot = snapshotSupplier()
            val config = configSupplier()
            val entries = synchronized(bindings) { bindings.values.mapNotNull { it.get() } }
            entries.forEach { bound -> bound.apply(config, snapshot, force = true) }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else main.post(task)
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching { registration?.close() }
        registration = null
        val cleanup = Runnable {
            val entries = synchronized(bindings) {
                val list = bindings.values.mapNotNull { it.get() }
                bindings.clear()
                list
            }
            entries.forEach { it.restoreAll() }
            overlayHost.dismiss(immediate = true)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) cleanup.run() else main.post(cleanup)
    }

    private fun onBindingExecuted(binding: Any) {
        val noText = fieldNoTextBadge.get(binding) as? ImageView ?: return
        val badgeText = fieldBadgeText.get(binding) as? TextView ?: return
        val withText = fieldWithTextBadge.get(binding) as? LinearLayout ?: return
        val karaoke = fieldKaraokeBadge.get(binding) as? View
        val nativeClick = fieldNativeClick.get(binding) as? View.OnClickListener
        val stateModel = fieldStateModel.get(binding)
        val nativeVariant = if (stateModel != null) runCatching { fieldNativeVariant.getInt(stateModel) }.getOrDefault(-1) else -1
        val y0BitDepth = if (stateModel != null) runCatching { fieldY0BitDepth?.getInt(stateModel) ?: 0 }.getOrDefault(0) else 0
        val y0SampleRate = if (stateModel != null) runCatching { fieldY0SampleRate?.getInt(stateModel) ?: 0 }.getOrDefault(0) else 0
        val y0Codec = if (stateModel != null) runCatching { fieldY0Codec?.get(stateModel) as? String }.getOrNull() else null
        val y0Duration = if (stateModel != null) runCatching { fieldY0Duration?.getInt(stateModel) ?: 0 }.getOrDefault(0) else 0
        val y0Live = if (stateModel != null) runCatching { fieldY0Live?.getBoolean(stateModel) ?: false }.getOrDefault(false) else false
        val y0HasActiveTrack = y0Duration > 0 || y0SampleRate > 0 || !y0Codec.isNullOrBlank() || y0Live
        val presenter = fieldPresenter.get(binding)

        val bound = synchronized(bindings) {
            bindings[binding]?.get() ?: run {
                val iconId = resources.audioBadgeIconId(withText.context)
                val iconView = if (iconId != 0) withText.findViewById<ImageView>(iconId) else null
                BoundBadge(
                    noTextBadge = noText,
                    badgeText = badgeText,
                    withTextBadge = withText,
                    badgeIcon = iconView,
                    karaokeBadge = karaoke,
                ).also {
                    withText.addOnAttachStateChangeListener(it)
                    bindings[binding] = WeakReference(it)
                }
            }
        }
        bound.nativeClickListener = nativeClick
        bound.nativeVariant = nativeVariant
        bound.y0BitDepth = y0BitDepth
        bound.y0SampleRate = y0SampleRate
        bound.y0Codec = y0Codec
        bound.y0HasActiveTrack = y0HasActiveTrack
        bound.presenter = presenter
        bound.apply(configSupplier(), snapshotSupplier(), force = false, fromHostBind = true)
    }

    private inner class BoundBadge(
        val noTextBadge: ImageView,
        val badgeText: TextView,
        val withTextBadge: LinearLayout,
        val badgeIcon: ImageView?,
        val karaokeBadge: View?,
    ) : View.OnAttachStateChangeListener {
        var nativeClickListener: View.OnClickListener? = null
        var nativeVariant: Int = -1
        var y0BitDepth: Int = 0
        var y0SampleRate: Int = 0
        var y0Codec: String? = null
        var y0HasActiveTrack: Boolean = false
        var presenter: Any? = null

        // Captured native baselines before any plugin visual mutation.
        private val originalNoTextBackground: Drawable? = noTextBadge.background
        private val originalNoTextPadding = intArrayOf(
            noTextBadge.paddingLeft,
            noTextBadge.paddingTop,
            noTextBadge.paddingRight,
            noTextBadge.paddingBottom,
        )
        private val originalNoTextClickable: Boolean = noTextBadge.isClickable
        private val originalNoTextLongClickable: Boolean = noTextBadge.isLongClickable
        private val originalNoTextContentDescription: CharSequence? = noTextBadge.contentDescription
        private val originalNoTextTint: ColorStateList? = noTextBadge.imageTintList
        private val originalNoTextDrawable: Drawable? = noTextBadge.drawable

        private val originalWithTextContentDescription: CharSequence? = withTextBadge.contentDescription
        private val originalWithTextClickable = withTextBadge.isClickable
        private val originalWithTextLongClickable: Boolean = withTextBadge.isLongClickable
        private val originalIconVisibility: Int = badgeIcon?.visibility ?: View.VISIBLE
        private val originalIconDrawable: Drawable? = badgeIcon?.drawable
        private val originalBadgeTextMarginStart: Int =
            (badgeText.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart ?: 0

        private var visualMutated = false
        private var dolbyStyledUiMode: Int = Int.MIN_VALUE
        private var listenersInstalled = false
        private var ownsTouch = false
        private var ownsClick = false
        private val openShortMenu = View.OnClickListener { anchor ->
            openMenu(anchor, MenuPresentationMode.SHORT_PRESS_FULL, isTouchDrag = false)
        }
        private var lastConfig: MenuConfig? = null
        private var lastFormat: MenuRenderedFormat? = null
        private var lastVariantApplied: Int = Int.MIN_VALUE

        private val touchSlop = ViewConfiguration.get(withTextBadge.context).scaledTouchSlop.toFloat().coerceAtLeast(8f)
        private val longPressTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong().coerceAtLeast(250L)
        private val anchorTolerance = withTextBadge.resources.displayMetrics.density * 14f

        private val withTextTouch = BadgeTouchController(withTextBadge, isNoTextDolby = false)
        private val noTextTouch = BadgeTouchController(noTextBadge, isNoTextDolby = true)

        fun apply(
            config: MenuConfig,
            snapshot: MenuPlaybackSnapshot,
            force: Boolean,
            fromHostBind: Boolean = false,
        ) {
            val format = PlayerBadgePolicy.resolveEffectiveFormat(
                snapshotFormat = snapshot.renderedFormat,
                nativeVariant = nativeVariant,
                y0BitDepth = y0BitDepth,
                y0SampleRate = y0SampleRate,
                y0Codec = y0Codec,
                y0HasActiveTrack = y0HasActiveTrack,
            )
            val effectiveSnapshot = withEffectiveFormat(snapshot, format)
            val unchanged = !force &&
                !fromHostBind &&
                config == lastConfig &&
                format == lastFormat &&
                nativeVariant == lastVariantApplied &&
                listenersInstalled
            if (unchanged) return

            lastConfig = config
            lastFormat = format
            lastVariantApplied = nativeVariant

            applyVisuals(config, format)
            applyInteractionHooks(config, effectiveSnapshot)
        }

        private fun withEffectiveFormat(
            snapshot: MenuPlaybackSnapshot,
            format: MenuRenderedFormat,
        ): MenuPlaybackSnapshot {
            if (format == snapshot.renderedFormat) return snapshot
            return MenuPlaybackSnapshot(
                renderedFormat = format,
                orderedCandidates = snapshot.orderedCandidates,
                takeoverState = snapshot.takeoverState,
                canSwitchTrack = snapshot.canSwitchTrack,
                switchUnavailableReason = snapshot.switchUnavailableReason,
                sessionId = snapshot.sessionId,
            )
        }

        private fun setBadgeTextMarginStart(startPx: Int) {
            val lp = badgeText.layoutParams as? ViewGroup.MarginLayoutParams ?: return
            if (lp.marginStart != startPx) {
                lp.marginStart = startPx
                badgeText.layoutParams = lp
            }
        }

        private fun applyVisuals(config: MenuConfig, format: MenuRenderedFormat) {
            val mode = PlayerBadgePolicy.resolveVisualMode(config, format)
            if (mode == PlayerBadgeVisualMode.NATIVE_UNMODIFIED ||
                mode == PlayerBadgeVisualMode.PRESERVE_LOSSLESS || mode == PlayerBadgeVisualMode.PRESERVE_HI_RES) {
                if (visualMutated) {
                    restoreNativeVisuals()
                }
                return
            }

            val context = withTextBadge.context
            when (mode) {
                PlayerBadgeVisualMode.EXTENDED_DOLBY -> {
                    val nightMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                    if (dolbyStyledUiMode != nightMode) {
                        val padH = resources.badgePillHorizontalPaddingPx(context)
                        val padV = resources.badgePillVerticalPaddingPx(context)
                        resources.dolbyNowPlayingIcon(context)?.let { noTextBadge.setImageDrawable(it) }
                        noTextBadge.background = resources.losslessBadgePillBackground(context) ?: originalNoTextBackground
                        noTextBadge.setPadding(padH, padV, padH, padV)
                        resources.loadColorStateList(context, PlayerBadgeResources.COLOR_SELECTOR_AUDIO_BADGE)
                            ?.let { noTextBadge.imageTintList = it }
                        dolbyStyledUiMode = nightMode
                    }
                    noTextBadge.visibility = View.VISIBLE
                    withTextBadge.visibility = View.GONE
                    karaokeBadge?.visibility = View.INVISIBLE
                    visualMutated = true
                }
                PlayerBadgeVisualMode.EXTENDED_HIGH_QUALITY,
                PlayerBadgeVisualMode.EXTENDED_STANDARD -> {
                    val tier = if (mode == PlayerBadgeVisualMode.EXTENDED_HIGH_QUALITY) {
                        MenuQualityTier.HIGH
                    } else {
                        MenuQualityTier.EFFICIENT
                    }
                    restoreNoTextVisualsOnly()
                    badgeIcon?.visibility = View.GONE
                    setBadgeTextMarginStart(0)
                    val label = resources.badgeLabel(context, tier)
                    if (badgeText.text?.toString() != label) {
                        badgeText.text = label
                    }
                    badgeText.visibility = View.VISIBLE
                    withTextBadge.visibility = View.VISIBLE
                    noTextBadge.visibility = View.GONE
                    karaokeBadge?.visibility = View.INVISIBLE
                    visualMutated = true
                }
                PlayerBadgeVisualMode.NATIVE_UNMODIFIED,
                PlayerBadgeVisualMode.PRESERVE_LOSSLESS,
                PlayerBadgeVisualMode.PRESERVE_HI_RES -> Unit
            }
        }

        private fun restoreNoTextVisualsOnly() {
            if (dolbyStyledUiMode == Int.MIN_VALUE) return
            dolbyStyledUiMode = Int.MIN_VALUE
            noTextBadge.background = originalNoTextBackground
            noTextBadge.setPadding(
                originalNoTextPadding[0],
                originalNoTextPadding[1],
                originalNoTextPadding[2],
                originalNoTextPadding[3],
            )
            noTextBadge.imageTintList = originalNoTextTint
            if (originalNoTextDrawable != null) {
                noTextBadge.setImageDrawable(originalNoTextDrawable)
            }
        }

        private fun restoreNativeVisuals() {
            visualMutated = false
            restoreNoTextVisualsOnly()
            setBadgeTextMarginStart(originalBadgeTextMarginStart)
            badgeIcon?.visibility = originalIconVisibility
            if (originalIconDrawable != null) {
                badgeIcon?.setImageDrawable(originalIconDrawable)
            }
            // Re-apply verified 1626 q8.W2 visibility rules for the host's actual nativeVariant (Y0.W).
            when (nativeVariant) {
                2 -> {
                    badgeText.text = resources.badgeLabel(withTextBadge.context, MenuQualityTier.LOSSLESS)
                    badgeText.visibility = View.VISIBLE
                    withTextBadge.visibility = View.VISIBLE
                    noTextBadge.visibility = View.GONE
                    karaokeBadge?.visibility = View.INVISIBLE
                }
                3 -> {
                    badgeText.text = resources.badgeLabel(withTextBadge.context, MenuQualityTier.HI_RES)
                    badgeText.visibility = View.VISIBLE
                    withTextBadge.visibility = View.VISIBLE
                    noTextBadge.visibility = View.GONE
                    karaokeBadge?.visibility = View.INVISIBLE
                }
                4 -> {
                    noTextBadge.visibility = View.VISIBLE
                    withTextBadge.visibility = View.GONE
                    karaokeBadge?.visibility = View.INVISIBLE
                }
                else -> {
                    withTextBadge.visibility = View.GONE
                    noTextBadge.visibility = View.GONE
                }
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        private fun applyInteractionHooks(config: MenuConfig, snapshot: MenuPlaybackSnapshot) {
            val interactive = config.shortPressMenuEnabled || config.longPressMenuEnabled
            if (!interactive) {
                if (listenersInstalled) {
                    clearInteractionHooks()
                }
                return
            }

            if (config.longPressMenuEnabled) {
                withTextBadge.setOnTouchListener(withTextTouch)
                noTextBadge.setOnTouchListener(noTextTouch)
            } else if (ownsTouch) {
                withTextTouch.cancelPending()
                noTextTouch.cancelPending()
                withTextBadge.setOnTouchListener(null)
                noTextBadge.setOnTouchListener(null)
            }
            ownsTouch = config.longPressMenuEnabled
            if (config.shortPressMenuEnabled) {
                withTextBadge.setOnClickListener(openShortMenu)
                noTextBadge.setOnClickListener(openShortMenu)
            } else if (ownsClick) {
                withTextBadge.setOnClickListener(nativeClickListener)
                noTextBadge.setOnClickListener(null)
            }
            ownsClick = config.shortPressMenuEnabled
            withTextBadge.isClickable = true
            withTextBadge.isLongClickable = config.longPressMenuEnabled || originalWithTextLongClickable
            withTextBadge.accessibilityDelegate = createAccessibilityDelegate(withTextBadge, config, snapshot)

            noTextBadge.isClickable = true
            noTextBadge.isLongClickable = config.longPressMenuEnabled || originalNoTextLongClickable
            noTextBadge.accessibilityDelegate = createAccessibilityDelegate(noTextBadge, config, snapshot)

            val description = buildAccessibilityDescription(snapshot)
            withTextBadge.contentDescription.let { existing ->
                if (existing?.toString() != description) withTextBadge.contentDescription = description
            }
            noTextBadge.contentDescription.let { existing ->
                if (existing?.toString() != description) noTextBadge.contentDescription = description
            }
            listenersInstalled = true
        }

        private fun clearInteractionHooks() {
            withTextTouch.cancelPending()
            noTextTouch.cancelPending()
            if (ownsTouch) {
                withTextBadge.setOnTouchListener(null)
                noTextBadge.setOnTouchListener(null)
                ownsTouch = false
            }
            if (ownsClick) {
                withTextBadge.setOnClickListener(nativeClickListener)
                noTextBadge.setOnClickListener(null)
                ownsClick = false
            }
            withTextBadge.isClickable = originalWithTextClickable
            withTextBadge.accessibilityDelegate = null
            withTextBadge.isLongClickable = originalWithTextLongClickable
            withTextBadge.contentDescription = originalWithTextContentDescription

            noTextBadge.accessibilityDelegate = null
            noTextBadge.isClickable = originalNoTextClickable
            noTextBadge.isLongClickable = originalNoTextLongClickable
            noTextBadge.contentDescription = originalNoTextContentDescription
            listenersInstalled = false
        }

        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) {
            withTextTouch.cancelPending()
            noTextTouch.cancelPending()
        }

        fun restoreAll() {
            withTextBadge.removeOnAttachStateChangeListener(this)
            if (listenersInstalled) clearInteractionHooks()
            if (visualMutated) {
                restoreNativeVisuals()
            }
        }

        private fun buildAccessibilityDescription(snapshot: MenuPlaybackSnapshot): String {
            val context = withTextBadge.context
            val format = snapshot.renderedFormat
            val title = if (format.active) {
                resources.tierTitle(context, format.tier, format.title)
            } else {
                badgeText.text?.toString().orEmpty().ifBlank { "音质标识" }
            }
            val encoding = if (format.active) resources.formatEncodingSummary(context, format) else ""
            val takeover = snapshot.takeoverState.statusSummary.orEmpty()
            return listOf(title, encoding, takeover).filter { it.isNotBlank() }.joinToString("，")
        }

        private fun createAccessibilityDelegate(
            anchor: View,
            config: MenuConfig,
            snapshot: MenuPlaybackSnapshot,
        ): View.AccessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.contentDescription = buildAccessibilityDescription(snapshot)
                info.isClickable = true
                info.isLongClickable = config.longPressMenuEnabled
                if (config.shortPressMenuEnabled) {
                    info.addAction(
                        AccessibilityNodeInfo.AccessibilityAction(
                            AccessibilityNodeInfo.ACTION_CLICK,
                            "打开完整音质菜单",
                        ),
                    )
                }
                if (config.longPressMenuEnabled) {
                    info.addAction(
                        AccessibilityNodeInfo.AccessibilityAction(
                            AccessibilityNodeInfo.ACTION_LONG_CLICK,
                            "打开快捷音质切换菜单",
                        ),
                    )
                }
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                val latestConfig = configSupplier()
                return when {
                    action == AccessibilityNodeInfo.ACTION_CLICK && latestConfig.shortPressMenuEnabled -> {
                        openMenu(anchor, MenuPresentationMode.SHORT_PRESS_FULL, isTouchDrag = false)
                        true
                    }
                    action == AccessibilityNodeInfo.ACTION_LONG_CLICK && latestConfig.longPressMenuEnabled -> {
                        performHaptic(anchor, PlayerBadgeHaptic.LONG_PRESS_OPEN)
                        openMenu(anchor, MenuPresentationMode.LONG_PRESS_QUICK, isTouchDrag = false)
                        true
                    }
                    else -> super.performAccessibilityAction(host, action, args)
                }
            }
        }

        private fun openMenu(anchor: View, mode: MenuPresentationMode, isTouchDrag: Boolean) {
            val hostContext = resolveHostContext(anchor)
            val rawSnapshot = onRefreshRequest()
            val effectiveFormat = PlayerBadgePolicy.resolveEffectiveFormat(
                snapshotFormat = rawSnapshot.renderedFormat,
                nativeVariant = nativeVariant,
                y0BitDepth = y0BitDepth,
                y0SampleRate = y0SampleRate,
                y0Codec = y0Codec,
                y0HasActiveTrack = y0HasActiveTrack,
            )
            val snapshot = withEffectiveFormat(rawSnapshot, effectiveFormat)
            val config = configSupplier()
            overlayHost.show(
                anchorView = anchor,
                hostContext = hostContext,
                mode = mode,
                config = config,
                snapshot = snapshot,
                startInDragSession = isTouchDrag,
                onDismissComplete = {
                    withTextTouch.onMenuDismissed()
                    noTextTouch.onMenuDismissed()
                },
            )
        }

        private fun resolveHostContext(anchor: View): android.content.Context {
            val presenterInstance = presenter
            if (presenterInstance != null) {
                val fromPresenter = runCatching {
                    methodPresenterContext?.invoke(presenterInstance) as? android.content.Context
                }.getOrNull()
                if (fromPresenter != null) return fromPresenter
            }
            return anchor.context
        }

        private inner class BadgeTouchController(
            private val anchor: View,
            private val isNoTextDolby: Boolean,
        ) : View.OnTouchListener {
            private val state = PlayerBadgeGestureState(touchSlop, anchorTolerance)
            private val windowOffset = IntArray(2)
            private var longPressRunnable: Runnable? = null

            fun cancelPending() {
                longPressRunnable?.let { main.removeCallbacks(it) }
                longPressRunnable = null
                state.reset()
                anchor.isPressed = false
            }

            fun onMenuDismissed() {
                longPressRunnable?.let { main.removeCallbacks(it) }
                longPressRunnable = null
                state.onMenuDismissed()
            }

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                val config = configSupplier()
                if (!config.shortPressMenuEnabled && !config.longPressMenuEnabled) {
                    return false
                }
                val (winX, winY) = toWindowCoordinates(v, event)
                val anchorBounds = PlayerBadgeResources.viewWindowBounds(v)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val started = state.onDown(winX, winY, config.shortPressMenuEnabled, config.longPressMenuEnabled)
                        if (!started) return false
                        v.isPressed = true
                        if (config.longPressMenuEnabled) {
                            scheduleLongPress(v)
                        }
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val effect = state.onMove(
                            x = winX,
                            y = winY,
                            anchorBounds = anchorBounds,
                            menuBounds = overlayHost.currentMenuBounds(),
                            targets = overlayHost.currentHitTargets(),
                        )
                        if (state.phase == PlayerBadgeGesturePhase.IDLE) {
                            cancelLongPressTimer()
                            v.isPressed = false
                        }
                        applyEffect(v, effect)
                        return state.phase != PlayerBadgeGesturePhase.IDLE
                    }
                    MotionEvent.ACTION_UP -> {
                        cancelLongPressTimer()
                        v.isPressed = false
                        val effect = state.onUp(
                            x = winX,
                            y = winY,
                            anchorBounds = anchorBounds,
                            menuBounds = overlayHost.currentMenuBounds(),
                            targets = overlayHost.currentHitTargets(),
                            shortPressMenuEnabled = config.shortPressMenuEnabled,
                        )
                        applyEffect(v, effect)
                        return true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        cancelLongPressTimer()
                        v.isPressed = false
                        val effect = state.onCancel()
                        applyEffect(v, effect)
                        return true
                    }
                }
                return false
            }

            private fun scheduleLongPress(v: View) {
                cancelLongPressTimer()
                val task = Runnable {
                    longPressRunnable = null
                    val effect = state.onLongPressTimeout(configSupplier().longPressMenuEnabled)
                    if (effect is PlayerBadgeGestureEffect.OpenLongPressMenu) {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        v.isPressed = false
                        performHaptic(v, effect.haptic)
                        openMenu(v, MenuPresentationMode.LONG_PRESS_QUICK, isTouchDrag = true)
                    }
                }
                longPressRunnable = task
                main.postDelayed(task, longPressTimeoutMs)
            }

            private fun cancelLongPressTimer() {
                longPressRunnable?.let { main.removeCallbacks(it) }
                longPressRunnable = null
            }

            private fun applyEffect(v: View, effect: PlayerBadgeGestureEffect) {
                when (effect) {
                    PlayerBadgeGestureEffect.None -> Unit
                    PlayerBadgeGestureEffect.ForwardNativeClick -> {
                        if (!isNoTextDolby) {
                            nativeClickListener?.onClick(v) ?: v.performClick()
                        }
                    }
                    PlayerBadgeGestureEffect.OpenShortPressMenu -> {
                        openMenu(v, MenuPresentationMode.SHORT_PRESS_FULL, isTouchDrag = false)
                    }
                    is PlayerBadgeGestureEffect.OpenLongPressMenu -> {
                        performHaptic(v, effect.haptic)
                        openMenu(v, MenuPresentationMode.LONG_PRESS_QUICK, isTouchDrag = true)
                    }
                    is PlayerBadgeGestureEffect.HoverChanged -> {
                        performHaptic(v, effect.haptic)
                        overlayHost.updateDragHighlight(effect.hoveredId, effect.inCancelZone)
                    }
                    is PlayerBadgeGestureEffect.CommitItem -> {
                        performHaptic(v, effect.haptic)
                        overlayHost.commitDraggedItem(effect.itemId)
                    }
                    PlayerBadgeGestureEffect.KeepMenuOpenForTap -> {
                        overlayHost.transitionDragToPersistentTap()
                    }
                    is PlayerBadgeGestureEffect.CancelMenu -> {
                        performHaptic(v, effect.haptic)
                        overlayHost.dismiss(immediate = false)
                    }
                }
            }

            private fun toWindowCoordinates(v: View, event: MotionEvent): Pair<Float, Float> {
                v.getLocationInWindow(windowOffset)
                return (windowOffset[0] + event.x) to (windowOffset[1] + event.y)
            }
        }
    }

    companion object {
        internal fun performHaptic(view: View, haptic: PlayerBadgeHaptic) {
            val constant = when (haptic) {
                PlayerBadgeHaptic.NONE -> return
                PlayerBadgeHaptic.LONG_PRESS_OPEN -> HapticFeedbackConstants.LONG_PRESS
                PlayerBadgeHaptic.SELECTION_TICK ->
                    if (Build.VERSION.SDK_INT >= 27) HapticFeedbackConstants.TEXT_HANDLE_MOVE
                    else HapticFeedbackConstants.CLOCK_TICK
                PlayerBadgeHaptic.CONFIRM ->
                    if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM
                    else HapticFeedbackConstants.KEYBOARD_TAP
                PlayerBadgeHaptic.CANCEL ->
                    if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT
                    else HapticFeedbackConstants.CLOCK_TICK
            }
            runCatching { view.performHapticFeedback(constant) }
        }
    }
}
