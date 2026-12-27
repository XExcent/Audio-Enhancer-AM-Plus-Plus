package com.excent.audioenhancer

import android.annotation.SuppressLint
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
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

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
    SING_AVOIDANCE,
}

internal object PlayerBadgePolicy {
    fun resolveVisualMode(config: MenuConfig, format: MenuRenderedFormat): PlayerBadgeVisualMode =
        resolveVisualMode(config, format, singActive = false)

    fun resolveVisualMode(
        config: MenuConfig,
        format: MenuRenderedFormat,
        singActive: Boolean,
    ): PlayerBadgeVisualMode = resolveVisualMode(config, format, singActive, false)

    fun resolveVisualMode(
        config: MenuConfig,
        format: MenuRenderedFormat,
        singActive: Boolean,
        externalDolbyOverride: Boolean,
    ): PlayerBadgeVisualMode {
        if (singActive) return PlayerBadgeVisualMode.SING_AVOIDANCE
        if (externalDolbyOverride && format.active && format.tier == MenuQualityTier.ATMOS) {
            return PlayerBadgeVisualMode.EXTENDED_DOLBY
        }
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
 * Binds to Apple Music's player quality badge views resolved structurally via HostResolver.
 * Uses PluginHooks.observe on executeBindings so it never creates an exclusive hook conflict with AM++ or other plugins.
 */
internal class PlayerBadgeBinder(
    private val runtime: PluginContext,
    private val resolver: HostResolver,
    private val resources: PlayerBadgeResources,
    private val overlayHost: MenuOverlayHost,
    private val configSupplier: () -> MenuConfig,
    private val snapshotSupplier: () -> MenuPlaybackSnapshot,
    private val onRefreshRequest: () -> MenuPlaybackSnapshot,
    private val externalDolbyOverrideSupplier: () -> Boolean = { false },
) {
    private val main = Handler(Looper.getMainLooper())
    private val bindings = Collections.synchronizedMap(WeakHashMap<Any, WeakReference<BoundBadge>>())
    private val hooks = HookGroup(runtime)
    @Volatile private var singBadgeSub: AutoCloseable? = null
    @Volatile private var singBinderOwnership: AutoCloseable? = null
    @Volatile private var hostTarget: HostResolver.PlayerBadgeTarget? = null
    @Volatile private var closed = false

    @Throws(ReflectiveOperationException::class)
    fun install() {
        hooks.requireInstallAllowed()
        val target = resolver.resolvePlayerBadge()
            ?: throw ReflectiveOperationException("无法解析宿主播放器音质标识绑定类")
        hostTarget = target
        singBinderOwnership = SingBadgeState.registerBadgeBinder()
        singBadgeSub = SingBadgeState.addListener(Runnable { refreshAll() })
        target.impls.forEach { impl ->
            hooks.add(
                runtime.hooks.observe(impl.executeBindings, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        if (closed || call.throwable != null) return
                        val binding = call.receiver ?: return
                        try {
                            onBindingExecuted(binding, target, impl)
                        } catch (error: Throwable) {
                            runtime.log("播放器音质标识绑定失败", error)
                        }
                    }
                }),
            )
        }
        // A temporary binder can arrive after the player's last executeBindings call.
        if (externalDolbyOverrideSupplier() && Build.VERSION.SDK_INT >= 29) {
            val attach = Runnable {
                if (closed) return@Runnable
                runCatching {
                    for (root in android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                        val tagId = resources.resolveId(root.context, "dataBinding")
                        val badgeId = resources.resolveId(root.context, "audio_badge_no_text")
                        if (tagId == 0 || badgeId == 0) continue
                        var view = root.findViewById<View>(badgeId)
                        while (view != null) {
                            val binding = view.getTag(tagId)
                            val impl = target.impls.firstOrNull { it.implClass.isInstance(binding) }
                            if (impl != null && binding != null) {
                                onBindingExecuted(binding, target, impl)
                                break
                            }
                            view = view.parent as? View
                        }
                    }
                }.onFailure { runtime.log("等待播放页下次绑定音质标识", it) }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) attach.run() else main.post(attach)
        }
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
        runCatching { singBadgeSub?.close() }
        singBadgeSub = null
        runCatching { singBinderOwnership?.close() }
        singBinderOwnership = null
        runCatching { hooks.close() }
        hostTarget = null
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

    private fun onBindingExecuted(
        binding: Any,
        target: HostResolver.PlayerBadgeTarget,
        impl: HostResolver.PlayerBadgeImplTarget,
    ) {
        val rootView = target.rootViewField?.let { runCatching { it.get(binding) as? View }.getOrNull() }
        val rootCtx = rootView?.context
        val noText = (if (rootCtx != null) rootView.findViewById<ImageView>(resources.resolveId(rootCtx, "audio_badge_no_text")) else null)
            ?: target.fallbackNoTextBadge?.let { runCatching { it.get(binding) as? ImageView }.getOrNull() }
            ?: return
        val badgeText = (if (rootCtx != null) rootView.findViewById<TextView>(resources.resolveId(rootCtx, "audio_badge_text")) else null)
            ?: target.fallbackBadgeText?.let { runCatching { it.get(binding) as? TextView }.getOrNull() }
            ?: return
        val withText = (if (rootCtx != null) rootView.findViewById<LinearLayout>(resources.resolveId(rootCtx, "audio_badge_with_text")) else null)
            ?: target.fallbackWithTextBadge?.let { runCatching { it.get(binding) as? LinearLayout }.getOrNull() }
            ?: return
        val karaoke = target.karaokeBadgeField?.let { runCatching { it.get(binding) as? View }.getOrNull() }
        val nativeClick = impl.nativeClickField?.let { runCatching { it.get(binding) as? View.OnClickListener }.getOrNull() }
        val stateModel = target.stateModelField?.let { runCatching { it.get(binding) }.getOrNull() }
        val nativeVariant = if (stateModel != null) {
            runCatching { target.y0Variant?.getInt(stateModel) ?: -1 }.getOrDefault(-1)
        } else -1
        val y0BitDepth = if (stateModel != null) runCatching { target.y0BitDepth?.getInt(stateModel) ?: 0 }.getOrDefault(0) else 0
        val y0SampleRate = if (stateModel != null) runCatching { target.y0SampleRate?.getInt(stateModel) ?: 0 }.getOrDefault(0) else 0
        val y0Codec = if (stateModel != null) runCatching { target.y0Codec?.get(stateModel) as? String }.getOrNull() else null
        val y0Duration = if (stateModel != null) runCatching { target.y0Duration?.getInt(stateModel) ?: 0 }.getOrDefault(0) else 0
        val y0Live = if (stateModel != null) runCatching { target.y0Live?.getBoolean(stateModel) ?: false }.getOrDefault(false) else false
        val y0HasActiveTrack = y0Duration > 0 || y0SampleRate > 0 || !y0Codec.isNullOrBlank() || y0Live
        val presenter = target.presenterField?.let { runCatching { it.get(binding) }.getOrNull() }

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
                    SingBadgeState.markManagedView(withText)
                    SingBadgeState.markManagedView(noText)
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

    // Android does not expose click/touch getters. Use best-effort identity inspection
    // only for these two known host badge views; no global setter hooks or hidden-API policy changes.
    private data class ListenerRead<T>(val known: Boolean, val value: T?)

    private class ListenerLease<T : Any>(
        val own: T,
        val read: () -> ListenerRead<T>,
        val write: (T?) -> Unit,
        val fallback: () -> T?,
    ) {
        private var installed = false
        private var previous: T? = null
        fun install() {
            val current = read()
            if (current.known && current.value === own) return
            if (!installed || current.known) previous = if (current.known) current.value else fallback()
            write(own)
            installed = true
        }
        fun release() {
            if (!installed) return
            val current = read()
            // If the host or a second plugin has rebound this view, leave its new listener untouched.
            if (!current.known || current.value === own) write(previous)
            installed = false
            previous = null
        }
    }

    private fun <T : Any> readViewListener(view: View, field: String, type: Class<T>): ListenerRead<T> =
        runCatching {
            val infoField = View::class.java.getDeclaredField("mListenerInfo").apply { isAccessible = true }
            val info = infoField.get(view)
            if (info == null) ListenerRead<T>(true, null) else {
                val listenerField = info.javaClass.getDeclaredField(field).apply { isAccessible = true }
                ListenerRead(true, type.cast(listenerField.get(info)))
            }
        }.getOrElse { ListenerRead(false, null) }

    private fun readAccessibilityDelegate(view: View): ListenerRead<View.AccessibilityDelegate> =
        runCatching {
            val current = if (Build.VERSION.SDK_INT >= 29) view.accessibilityDelegate
                else View::class.java.getDeclaredField("mAccessibilityDelegate")
                    .apply { isAccessible = true }.get(view) as? View.AccessibilityDelegate
            ListenerRead(true, current)
        }.getOrElse { ListenerRead(false, null) }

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
        private val originalNoTextClickable: Boolean = noTextBadge.isClickable
        private val originalNoTextLongClickable: Boolean = noTextBadge.isLongClickable
        private val originalNoTextContentDescription: CharSequence? = noTextBadge.contentDescription
        private var originalNoTextDrawable: Drawable? = null
        private var appliedDolbyDrawable: Drawable? = null
        private var externalDescription = false

        private val originalWithTextContentDescription: CharSequence? = withTextBadge.contentDescription
        private val originalWithTextClickable = withTextBadge.isClickable
        private val originalWithTextLongClickable: Boolean = withTextBadge.isLongClickable
        private val originalIconVisibility: Int = badgeIcon?.visibility ?: View.VISIBLE
        private val originalIconDrawable: Drawable? = badgeIcon?.drawable
        private val originalBadgeTextMarginStart: Int =
            (badgeText.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart ?: 0

        private var visualMutated = false
        private var listenersInstalled = false
        private val openShortMenu = View.OnClickListener { anchor ->
            if (closed || SingBadgeState.isSingBadgeAvoidanceActive || !configSupplier().shortPressMenuEnabled)
                return@OnClickListener
            openMenu(anchor, MenuPresentationMode.SHORT_PRESS_FULL, isTouchDrag = false)
        }
        private var lastConfig: MenuConfig? = null
        private var lastFormat: MenuRenderedFormat? = null
        private var lastEffectiveSnapshot: MenuPlaybackSnapshot = MenuPlaybackSnapshot.empty()
        private var lastVariantApplied: Int = Int.MIN_VALUE
        private var lastSingActiveApplied: Boolean = false
        private var lastExternalDolby = false
        private var lastHandledSingTransitionSeq: Long = -1L
        private var fadingOutBadges: Boolean = false
        private var wasSuppressedBySing: Boolean = false

        private val touchSlop = ViewConfiguration.get(withTextBadge.context).scaledTouchSlop.toFloat().coerceAtLeast(8f)
        private val longPressTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong().coerceAtLeast(250L)
        private val anchorTolerance = withTextBadge.resources.displayMetrics.density * 14f

        private val withTextTouch = BadgeTouchController(withTextBadge, isNoTextDolby = false)
        private val noTextTouch = BadgeTouchController(noTextBadge, isNoTextDolby = true)
        private val withTextA11y = BadgeAccessibilityDelegate(withTextBadge)
        private val noTextA11y = BadgeAccessibilityDelegate(noTextBadge)
        private val withTextTouchLease = ListenerLease<View.OnTouchListener>(
            withTextTouch, { readViewListener(withTextBadge, "mOnTouchListener", View.OnTouchListener::class.java) },
            { withTextBadge.setOnTouchListener(it) }, { null },
        )
        private val noTextTouchLease = ListenerLease<View.OnTouchListener>(
            noTextTouch, { readViewListener(noTextBadge, "mOnTouchListener", View.OnTouchListener::class.java) },
            { noTextBadge.setOnTouchListener(it) }, { null },
        )
        private val withTextClickLease = ListenerLease<View.OnClickListener>(
            openShortMenu, { readViewListener(withTextBadge, "mOnClickListener", View.OnClickListener::class.java) },
            { withTextBadge.setOnClickListener(it) }, { nativeClickListener },
        )
        private val noTextClickLease = ListenerLease<View.OnClickListener>(
            openShortMenu, { readViewListener(noTextBadge, "mOnClickListener", View.OnClickListener::class.java) },
            { noTextBadge.setOnClickListener(it) }, { null },
        )
        private val withTextA11yLease = ListenerLease<View.AccessibilityDelegate>(
            withTextA11y, { readAccessibilityDelegate(withTextBadge) },
            { withTextBadge.accessibilityDelegate = it }, { null },
        )
        private val noTextA11yLease = ListenerLease<View.AccessibilityDelegate>(
            noTextA11y, { readAccessibilityDelegate(noTextBadge) },
            { noTextBadge.accessibilityDelegate = it }, { null },
        )
        private var installedDescription: String? = null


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
            val singActive = SingBadgeState.isSingBadgeAvoidanceActive
            val externalDolby = externalDolbyOverrideSupplier()
            val singTransition = SingBadgeState.lastTransition
            val singTransitionSeq = SingBadgeState.transitionSeq
            val effectiveSnapshot = withEffectiveFormat(snapshot, format)
            val unchanged = !force &&
                !fromHostBind &&
                config == lastConfig &&
                format == lastFormat &&
                effectiveSnapshot == lastEffectiveSnapshot &&
                nativeVariant == lastVariantApplied &&
                singActive == lastSingActiveApplied &&
                externalDolby == lastExternalDolby &&
                singTransitionSeq == lastHandledSingTransitionSeq &&
                listenersInstalled
            if (unchanged) return

            lastConfig = config
            lastFormat = format
            lastEffectiveSnapshot = effectiveSnapshot
            lastVariantApplied = nativeVariant
            lastSingActiveApplied = singActive
            if (lastExternalDolby && !externalDolby) restoreNoTextDrawable()
            lastExternalDolby = externalDolby

            applyVisuals(config, format, singActive, singTransition, singTransitionSeq, fromHostBind, externalDolby)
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

        private fun fadeOutViewForSing(view: View) {
            if (view.visibility == View.VISIBLE && view.alpha > 0.01f) {
                fadingOutBadges = true
                view.animate()?.cancel()
                view.animate()
                    ?.alpha(0f)
                    ?.setDuration(SingBadgeState.FADE_OUT_DURATION_MS)
                    ?.withEndAction {
                        fadingOutBadges = false
                        if (SingBadgeState.isSingBadgeAvoidanceActive) {
                            view.alpha = 0f
                            view.visibility = View.INVISIBLE
                        }
                    }
                    ?.start()
            } else {
                view.animate()?.cancel()
                view.alpha = 0f
                if (view.visibility == View.VISIBLE) {
                    view.visibility = View.INVISIBLE
                }
            }
        }

        private fun finishRestoreAlpha(view: View, animateFadeIn: Boolean) {
            view.animate()?.cancel()
            if (animateFadeIn && view.visibility == View.VISIBLE) {
                view.alpha = 0f
                view.animate()
                    ?.alpha(1f)
                    ?.setDuration(SingBadgeState.FADE_IN_DURATION_MS)
                    ?.start()
            } else {
                view.alpha = 1f
            }
        }

        private fun applyVisuals(
            config: MenuConfig,
            format: MenuRenderedFormat,
            singActive: Boolean,
            singTransition: SingBadgeTransition,
            singTransitionSeq: Long,
            fromHostBind: Boolean,
            externalDolby: Boolean,
        ) {
            val mode = PlayerBadgePolicy.resolveVisualMode(config, format, singActive, externalDolby)
            if (mode != PlayerBadgeVisualMode.EXTENDED_DOLBY && mode != PlayerBadgeVisualMode.SING_AVOIDANCE) {
                restoreNoTextDrawable()
            }
            val exitingSing = wasSuppressedBySing && mode != PlayerBadgeVisualMode.SING_AVOIDANCE
            val animateFadeIn = exitingSing &&
                !fromHostBind &&
                singTransition == SingBadgeTransition.FADE_IN &&
                singTransitionSeq != lastHandledSingTransitionSeq

            if (mode == PlayerBadgeVisualMode.NATIVE_UNMODIFIED ||
                mode == PlayerBadgeVisualMode.PRESERVE_LOSSLESS || mode == PlayerBadgeVisualMode.PRESERVE_HI_RES) {
                if (exitingSing) {
                    wasSuppressedBySing = false
                    fadingOutBadges = false
                    lastHandledSingTransitionSeq = singTransitionSeq
                }
                if (visualMutated) {
                    restoreNativeVisuals(animateFadeIn = animateFadeIn)
                }
                return
            }

            val context = withTextBadge.context
            when (mode) {
                PlayerBadgeVisualMode.SING_AVOIDANCE -> {
                    // Yield the badge slot smoothly to Apple Music's native "唱歌模式开 / 关" pill
                    // without ever cancelling or overriding karaokeBadge's own fade animations.
                    val shouldAnimateFadeOut = !fromHostBind &&
                        singTransition == SingBadgeTransition.FADE_OUT &&
                        singTransitionSeq != lastHandledSingTransitionSeq
                    lastHandledSingTransitionSeq = singTransitionSeq
                    wasSuppressedBySing = true
                    if (shouldAnimateFadeOut) {
                        fadeOutViewForSing(withTextBadge)
                        fadeOutViewForSing(noTextBadge)
                    } else if (!fadingOutBadges) {
                        withTextBadge.animate()?.cancel()
                        noTextBadge.animate()?.cancel()
                        withTextBadge.alpha = 0f
                        noTextBadge.alpha = 0f
                        if (withTextBadge.visibility == View.VISIBLE) withTextBadge.visibility = View.INVISIBLE
                        if (noTextBadge.visibility == View.VISIBLE) noTextBadge.visibility = View.INVISIBLE
                    }
                    visualMutated = true
                }
                PlayerBadgeVisualMode.EXTENDED_DOLBY -> {
                    // SE's HE-AAC clock track may leave an unrelated drawable on this view.
                    if ((externalDolby || noTextBadge.drawable == null) &&
                        (appliedDolbyDrawable == null || noTextBadge.drawable !== appliedDolbyDrawable)) {
                        val id = resources.resolveDrawableId(context, PlayerBadgeResources.DRAWABLE_NOWPLAYING_DOLBY)
                        if (id != 0) {
                            originalNoTextDrawable = noTextBadge.drawable
                            noTextBadge.setImageResource(id)
                            appliedDolbyDrawable = noTextBadge.drawable
                        }
                    }
                    if (exitingSing) {
                        wasSuppressedBySing = false
                        fadingOutBadges = false
                        lastHandledSingTransitionSeq = singTransitionSeq
                    }
                    noTextBadge.visibility = View.VISIBLE
                    withTextBadge.visibility = View.GONE
                    finishRestoreAlpha(noTextBadge, animateFadeIn)
                    withTextBadge.alpha = 1f
                    visualMutated = true
                }
                PlayerBadgeVisualMode.EXTENDED_HIGH_QUALITY,
                PlayerBadgeVisualMode.EXTENDED_STANDARD -> {
                    if (exitingSing) {
                        wasSuppressedBySing = false
                        fadingOutBadges = false
                        lastHandledSingTransitionSeq = singTransitionSeq
                    }
                    val tier = if (mode == PlayerBadgeVisualMode.EXTENDED_HIGH_QUALITY) {
                        MenuQualityTier.HIGH
                    } else {
                        MenuQualityTier.EFFICIENT
                    }
                    badgeIcon?.visibility = View.GONE
                    setBadgeTextMarginStart(0)
                    val label = resources.badgeLabel(context, tier)
                    if (badgeText.text?.toString() != label) {
                        badgeText.text = label
                    }
                    badgeText.visibility = View.VISIBLE
                    withTextBadge.visibility = View.VISIBLE
                    noTextBadge.visibility = View.GONE
                    finishRestoreAlpha(withTextBadge, animateFadeIn)
                    noTextBadge.alpha = 1f
                    visualMutated = true
                }
                PlayerBadgeVisualMode.NATIVE_UNMODIFIED,
                PlayerBadgeVisualMode.PRESERVE_LOSSLESS,
                PlayerBadgeVisualMode.PRESERVE_HI_RES -> Unit
            }
        }

        private fun restoreNoTextDrawable() {
            // A subsequent host binding may already have supplied its own new icon.
            if (appliedDolbyDrawable != null && noTextBadge.drawable === appliedDolbyDrawable) {
                noTextBadge.setImageDrawable(originalNoTextDrawable)
            }
            appliedDolbyDrawable = null
            originalNoTextDrawable = null
        }

        private fun restoreNativeVisuals(animateFadeIn: Boolean = false) {
            restoreNoTextDrawable()
            visualMutated = false
            fadingOutBadges = false
            setBadgeTextMarginStart(originalBadgeTextMarginStart)
            badgeIcon?.visibility = originalIconVisibility
            if (originalIconDrawable != null) {
                badgeIcon?.setImageDrawable(originalIconDrawable)
            }
            // Re-apply verified 1626 q8.W2 visibility rules for the host's actual nativeVariant (Y0.W).
            // Never clobber karaokeBadge here so Apple Music's native Sing pill animations run smoothly.
            when (nativeVariant) {
                2 -> {
                    badgeText.text = resources.badgeLabel(withTextBadge.context, MenuQualityTier.LOSSLESS)
                    badgeText.visibility = View.VISIBLE
                    withTextBadge.visibility = View.VISIBLE
                    noTextBadge.visibility = View.GONE
                    finishRestoreAlpha(withTextBadge, animateFadeIn)
                    noTextBadge.alpha = 1f
                }
                3 -> {
                    badgeText.text = resources.badgeLabel(withTextBadge.context, MenuQualityTier.HI_RES)
                    badgeText.visibility = View.VISIBLE
                    withTextBadge.visibility = View.VISIBLE
                    noTextBadge.visibility = View.GONE
                    finishRestoreAlpha(withTextBadge, animateFadeIn)
                    noTextBadge.alpha = 1f
                }
                4, 5 -> {
                    noTextBadge.visibility = View.VISIBLE
                    withTextBadge.visibility = View.GONE
                    finishRestoreAlpha(noTextBadge, animateFadeIn)
                    withTextBadge.alpha = 1f
                }
                else -> {
                    withTextBadge.animate()?.cancel()
                    noTextBadge.animate()?.cancel()
                    withTextBadge.alpha = 1f
                    noTextBadge.alpha = 1f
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
                if (lastExternalDolby) {
                    noTextBadge.contentDescription = buildAccessibilityDescription(snapshot)
                    externalDescription = true
                } else if (externalDescription) {
                    noTextBadge.contentDescription = originalNoTextContentDescription
                    externalDescription = false
                }
                return
            }
            externalDescription = false

            if (config.longPressMenuEnabled) {
                withTextTouchLease.install()
                noTextTouchLease.install()
            } else {
                withTextTouch.cancelPending()
                noTextTouch.cancelPending()
                withTextTouchLease.release()
                noTextTouchLease.release()
            }
            if (config.shortPressMenuEnabled) {
                withTextClickLease.install()
                noTextClickLease.install()
            } else {
                withTextClickLease.release()
                noTextClickLease.release()
            }

            withTextBadge.isClickable = true
            withTextBadge.isLongClickable = config.longPressMenuEnabled || originalWithTextLongClickable
            // Preserve a foreign delegate when we can identify it; native clicks/touch remain accessible.
            val withTextDelegate = readAccessibilityDelegate(withTextBadge)
            if (!withTextDelegate.known || withTextDelegate.value == null || withTextDelegate.value === withTextA11y)
                withTextA11yLease.install()

            noTextBadge.isClickable = true
            noTextBadge.isLongClickable = config.longPressMenuEnabled || originalNoTextLongClickable
            val noTextDelegate = readAccessibilityDelegate(noTextBadge)
            if (!noTextDelegate.known || noTextDelegate.value == null || noTextDelegate.value === noTextA11y)
                noTextA11yLease.install()

            val description = buildAccessibilityDescription(snapshot)
            withTextBadge.contentDescription.let { existing ->
                if (existing?.toString() != description) withTextBadge.contentDescription = description
            }
            noTextBadge.contentDescription.let { existing ->
                if (existing?.toString() != description) noTextBadge.contentDescription = description
            }
            installedDescription = description
            listenersInstalled = true
        }

        private fun clearInteractionHooks() {
            withTextTouch.cancelPending()
            noTextTouch.cancelPending()
            withTextTouchLease.release()
            noTextTouchLease.release()
            withTextClickLease.release()
            noTextClickLease.release()
            withTextA11yLease.release()
            noTextA11yLease.release()
            withTextBadge.isClickable = originalWithTextClickable
            withTextBadge.isLongClickable = originalWithTextLongClickable
            if (withTextBadge.contentDescription?.toString() == installedDescription)
                withTextBadge.contentDescription = originalWithTextContentDescription

            noTextBadge.isClickable = originalNoTextClickable
            noTextBadge.isLongClickable = originalNoTextLongClickable
            if (noTextBadge.contentDescription?.toString() == installedDescription)
                noTextBadge.contentDescription = originalNoTextContentDescription
            installedDescription = null
            listenersInstalled = false
        }

        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) {
            withTextTouch.cancelPending()
            noTextTouch.cancelPending()
        }

        fun restoreAll() {
            withTextBadge.removeOnAttachStateChangeListener(this)
            SingBadgeState.unmarkManagedView(withTextBadge)
            SingBadgeState.unmarkManagedView(noTextBadge)
            if (listenersInstalled) clearInteractionHooks()
            if (externalDescription) noTextBadge.contentDescription = originalNoTextContentDescription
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
            return listOf(title, encoding, format.sourceNote.orEmpty(), takeover)
                .filter { it.isNotBlank() }.joinToString("，")
        }

        private inner class BadgeAccessibilityDelegate(
            private val anchor: View,
        ) : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                val cfg = lastConfig ?: configSupplier()
                info.contentDescription = buildAccessibilityDescription(lastEffectiveSnapshot)
                info.isClickable = true
                info.isLongClickable = cfg.longPressMenuEnabled
                if (cfg.shortPressMenuEnabled) {
                    info.addAction(
                        AccessibilityNodeInfo.AccessibilityAction(
                            AccessibilityNodeInfo.ACTION_CLICK,
                            "打开完整音质菜单",
                        ),
                    )
                }
                if (cfg.longPressMenuEnabled) {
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
            if (closed || !anchor.isAttachedToWindow || SingBadgeState.isSingBadgeAvoidanceActive) return
            val latest = configSupplier()
            if (mode == MenuPresentationMode.SHORT_PRESS_FULL && !latest.shortPressMenuEnabled ||
                mode == MenuPresentationMode.LONG_PRESS_QUICK && !latest.longPressMenuEnabled) return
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
                    hostTarget?.presenterContextMethod?.invoke(presenterInstance) as? android.content.Context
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
                if (SingBadgeState.isSingBadgeAvoidanceActive) {
                    return false
                }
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
