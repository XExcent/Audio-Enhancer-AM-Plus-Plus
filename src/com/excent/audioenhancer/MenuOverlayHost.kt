package com.excent.audioenhancer

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.runtime.mutableStateOf
import dev.amenhancer.plugin.api.PluginContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Same-window anchored overlay mounted directly on the player Activity's DecorView as a sibling
 * of the host content root. This preserves continuous touch streams during iOS Quick Actions
 * long-press slide gestures and enables live AM++ ViewBackdrop capture without recursion.
 */
internal class MenuOverlayHost(
    private val runtime: PluginContext,
    private val resources: PlayerBadgeResources,
    private val actionDelegate: MenuActionDelegate,
    private val onSnapshotUpdated: (MenuPlaybackSnapshot) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val hitTargets = ConcurrentHashMap<String, MenuHitTarget>()
    @Volatile private var activeMenuBounds: MenuBounds? = null
    @Volatile private var lastResolvedTier: MenuMaterialTier = MenuMaterialTier.UNAVAILABLE
    @Volatile private var lastLoggedMaterialReason: String? = null

    @Volatile var lyricsTimer: LyricsControls? = null
    private var activeSession: Session? = null
    @Volatile private var closed = false
    private var lifecycleCallbacks: Application.ActivityLifecycleCallbacks? = null

    val isOpen: Boolean get() = activeSession != null
    val resolvedMaterialTier: MenuMaterialTier get() = lastResolvedTier

    fun currentMenuBounds(): MenuBounds? {
        val base = activeMenuBounds ?: return null
        val side = activeSession?.ratePanelBounds ?: return base
        // Include the crossing corridor for hover feedback, never as a selectable target.
        return MenuBounds(base.left, minOf(base.top, side.top), side.right, maxOf(base.bottom, side.bottom))
    }

    fun currentHitTargets(): List<MenuHitTarget> = hitTargets.values.toList()

    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post(action)
    }

    fun show(
        anchorView: View,
        hostContext: Context,
        mode: MenuPresentationMode,
        config: MenuConfig,
        snapshot: MenuPlaybackSnapshot,
        startInDragSession: Boolean,
        onDismissComplete: () -> Unit,
    ) {
        runOnMain {
            if (closed || !anchorView.isAttachedToWindow) { onDismissComplete(); return@runOnMain }
            val activity = PlayerBadgeResources.findActivity(hostContext)
                ?: PlayerBadgeResources.findActivity(anchorView.context)
            if (activity == null || activity.isFinishing || activity.isDestroyed) {
                onDismissComplete()
                return@runOnMain
            }
            val decor = activity.window?.decorView as? ViewGroup
            if (decor == null || decor.width <= 0 || decor.height <= 0) {
                onDismissComplete()
                return@runOnMain
            }

            // Close any previous overlay cleanly before mounting a fresh one.
            dismissInternal(immediate = true)

            val sourceView = decor.getChildAt(0) ?: activity.findViewById(android.R.id.content) ?: decor
            val materialDecision = MenuMaterialResolver.probe(activity, sourceView, resources, config.liquidGlassMenuEnabled, runtime)
            lastResolvedTier = materialDecision.tier
            val diagKey = "${materialDecision.tier}:${materialDecision.reason}:lb=${MenuMaterialResolver.resolveLiquidButtonMethod() != null}"
            if (diagKey != lastLoggedMaterialReason) {
                lastLoggedMaterialReason = diagKey
                runtime.log("音质菜单材质解析: $diagKey", null)
            }
            if (materialDecision.tier == MenuMaterialTier.UNAVAILABLE) {
                runtime.log("音质菜单三级材质全部不可用：${materialDecision.reason}", null)
                runCatching { actionDelegate.onMaterialFallbackExhausted(materialDecision.reason) }
                onDismissComplete()
                return@runOnMain
            }

            val anchorBounds = PlayerBadgeResources.viewWindowBounds(anchorView)
            val safeBounds = computeSafeWindowBounds(decor)
            val session = Session(
                activity = activity,
                decor = decor,
                anchorView = anchorView,
                hostContext = hostContext,
                sourceView = sourceView,
                initialMaterial = materialDecision,
                mode = mode,
                config = config,
                snapshot = snapshot,
                anchorBounds = anchorBounds,
                safeWindowBounds = safeBounds,
                startInDragSession = startInDragSession,
                onDismissComplete = onDismissComplete,
            )
            activeSession = session
            ensureLifecycleRegistered(activity.application)
            try {
                session.mount()
            } catch (failure: Throwable) {
                runtime.log("音质菜单挂载失败", failure)
                dismissInternal(immediate = true)
            }
        }
    }

    fun updateSnapshot(current: () -> MenuPlaybackSnapshot) {
        // Queued player events must not reinstall the pre-handoff format on the UI thread.
        runOnMain { activeSession?.updateSnapshot(current()) }
    }

    fun updateConfig(config: MenuConfig) {
        runOnMain { activeSession?.updateConfig(config) }
    }

    fun updateDragHighlight(hoveredItemId: String?, inCancelZone: Boolean) {
        runOnMain { activeSession?.updateDrag(hoveredItemId, inCancelZone) }
    }

    fun transitionDragToPersistentTap() {
        runOnMain { activeSession?.transitionToPersistent() }
    }

    fun commitDraggedItem(itemId: String) {
        runOnMain { activeSession?.commitItemById(itemId) }
    }

    fun dismiss(immediate: Boolean = false) {
        runOnMain { dismissInternal(immediate) }
    }

    fun close() {
        closed = true
        runOnMain {
            dismissInternal(immediate = true)
            lifecycleCallbacks?.let { cb ->
                runCatching { runtime.application.unregisterActivityLifecycleCallbacks(cb) }
            }
            lifecycleCallbacks = null
        }
    }

    private fun dismissInternal(immediate: Boolean) {
        val session = activeSession ?: return
        if (immediate) {
            activeSession = null
            hitTargets.clear()
            activeMenuBounds = null
            session.destroyImmediate()
        } else {
            session.requestDismiss()
        }
    }

    private fun ensureLifecycleRegistered(application: Application) {
        if (lifecycleCallbacks != null) return
        val cb = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) {
                if (activeSession?.activity === activity) dismissInternal(immediate = true)
            }
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                if (activeSession?.activity === activity) dismissInternal(immediate = true)
            }
        }
        lifecycleCallbacks = cb
        application.registerActivityLifecycleCallbacks(cb)
    }

    private fun computeSafeWindowBounds(decor: ViewGroup): MenuBounds {
        val w = decor.width.toFloat()
        val h = decor.height.toFloat()
        if (Build.VERSION.SDK_INT >= 30) {
            val insets = decor.rootWindowInsets?.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            if (insets != null) {
                return MenuBounds(
                    left = insets.left.toFloat(),
                    top = insets.top.toFloat(),
                    right = (w - insets.right).coerceAtLeast(insets.left + 1f),
                    bottom = (h - insets.bottom).coerceAtLeast(insets.top + 1f),
                )
            }
        }
        return MenuBounds(0f, 0f, w, h)
    }

    private inner class Session(
        val activity: Activity,
        private val decor: ViewGroup,
        private val anchorView: View,
        private val hostContext: Context,
        private val sourceView: View,
        initialMaterial: MenuMaterialDecision,
        mode: MenuPresentationMode,
        config: MenuConfig,
        snapshot: MenuPlaybackSnapshot,
        anchorBounds: MenuBounds,
        safeWindowBounds: MenuBounds,
        startInDragSession: Boolean,
        private val onDismissComplete: () -> Unit,
    ) {
        private var backdropSession: AmppBackdropSession? = null
        private var backCallback: Any? = null
        private var destroyed = false
        private var actionInFlight = false
        private fun permitsAction() = !destroyed && !closed && activeSession === this &&
            uiState.value.visible && !actionInFlight
        private var exitAnimationDurationMs: Long = 200L
        private var prevFocusRef: java.lang.ref.WeakReference<View>? = null
        private var prevFocusWasEditText: Boolean = false

        private val uiState = mutableStateOf(
            MenuOverlayUiState(
                visible = true,
                mode = mode,
                config = config,
                snapshot = snapshot,
                anchorBounds = anchorBounds,
                safeWindowBounds = safeWindowBounds,
                materialDecision = initialMaterial,
                backdropSession = null,
                dragging = startInDragSession,
                hoveredItemId = null,
                inCancelZone = false,
                feedbackMessage = null,
            ),
        )

        var ratePanelBounds: MenuBounds? = null
            private set

        private val rateDwell = MenuRateDwell(
            schedule = { main.postDelayed(it, ViewConfiguration.getLongPressTimeout().toLong()) },
            unschedule = { main.removeCallbacks(it) },
            open = { id ->
                val state = uiState.value
                if (state.dragging && state.hoveredItemId == MenuRateDwell.arrowId(id)) showRates(id)
            },
        )

        private fun showRates(id: String?) {
            val state = uiState.value
            if (destroyed || !state.visible || id == state.expandedId) return
            if (id != null && (!state.snapshot.canSwitchTrack || state.snapshot.orderedCandidates.none {
                    it.id == id && it.available && it.rateOptions.isNotEmpty()
                })) return
            state.expandedCandidate?.rateOptions?.forEach { hitTargets.remove(it.id) }
            ratePanelBounds = null
            uiState.value = state.copy(expandedId = id)
        }

        private fun handleBack() {
            rateDwell.cancel()
            if (uiState.value.expandedId != null) showRates(null) else requestDismiss()
        }

        private val anchorDetachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                if (activeSession === this@Session) {
                    dismissInternal(immediate = true)
                }
            }
        }

        // On Android 13+, OnBackInvokedCallback intercepts Back without stealing window focus,
        // preventing Android from focusing Apple Music's hidden search EditText and popping up
        // the soft keyboard when the overlay is removed.
        private val island = SettingsHostView(
            context = activity,
            onBackPressed = if (Build.VERSION.SDK_INT >= 33) null else ({ handleBack() }),
        )

        fun mount() {
            if (destroyed) return
            if (uiState.value.materialDecision.tier == MenuMaterialTier.AMPP_BOTTOM_BAR_GLASS) {
                val started = MenuMaterialResolver.startAmppBackdrop(sourceView) { error ->
                    main.post { downgradeFromAmppGlass(error) }
                }
                if (started != null) {
                    backdropSession = started
                    uiState.value = uiState.value.copy(backdropSession = started)
                } else {
                    downgradeFromAmppGlass(IllegalStateException("AM++ ViewBackdrop unavailable"))
                }
            }

            island.content {
                MenuAnchoredOverlayContent(
                    state = uiState.value,
                    hostContext = hostContext,
                    resources = resources,
                    onMenuBoundsChanged = { bounds -> if (activeSession === this@Session && !destroyed) activeMenuBounds = bounds },
                    onItemBoundsChanged = { id, bounds, enabled ->
                        if (activeSession === this@Session && !destroyed) {
                            if (bounds != null && bounds.isValid()) hitTargets[id] = MenuHitTarget(id, bounds, enabled)
                            else hitTargets.remove(id)
                        }
                    },
                    onRatePanelBoundsChanged = { ratePanelBounds = it },
                    onToggleRates = { id -> showRates(id.takeUnless { it == uiState.value.expandedId }) },
                    onSelectCandidate = { candidate -> handleCandidateSelection(candidate) },
                    onExitTakeover = { handleExitTakeover() },
                    onOpenSettings = { handleOpenSettings() },
                    onDismissRequest = { requestDismiss() },
                    onDismissAnimationFinished = { finishDismiss() },
                    onExitDurationKnown = { durationMs -> exitAnimationDurationMs = durationMs.toLong() },
                    onAmppBackdropRuntimeFailed = { error -> main.post { downgradeFromAmppGlass(error) } },
                )
            }

            val currentFocused = activity.currentFocus
            prevFocusRef = currentFocused?.let { java.lang.ref.WeakReference(it) }
            prevFocusWasEditText = currentFocused is EditText
            if (Build.VERSION.SDK_INT >= 33) {
                // Prevent ComposeView / AndroidComposeView from stealing touch-mode focus on Android 13+;
                // touch input & OnBackInvokedCallback work without changing window focus.
                island.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                island.compose.isFocusable = false
                island.compose.isFocusableInTouchMode = false
            }
            anchorView.addOnAttachStateChangeListener(anchorDetachListener)
            decor.addView(
                island,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            island.elevation = 24f * activity.resources.displayMetrics.density
            if (Build.VERSION.SDK_INT < 33) {
                island.requestFocus()
            }
            registerBackCallback()
            // Both press modes own this same island until the final exit animation ends.
            // Its detach releases the hold even on immediate dismiss, rotation or cancellation.
            if (!destroyed && activeSession === this) lyricsTimer?.holdQualityMenu(anchorView, island)
        }

        fun updateSnapshot(snapshot: MenuPlaybackSnapshot) {
            if (destroyed) return
            if (snapshot.sessionId != uiState.value.snapshot.sessionId) {
                dismissInternal(immediate = true)
                return
            }
            val expanded = uiState.value.expandedId
            if (expanded != null && (!snapshot.canSwitchTrack || snapshot.orderedCandidates.none {
                    it.id == expanded && it.available && it.rateOptions.isNotEmpty()
                })) showRates(null)
            uiState.value = uiState.value.copy(snapshot = snapshot)
        }

        fun updateConfig(config: MenuConfig) {
            if (destroyed) return
            val enabled = when (uiState.value.mode) {
                MenuPresentationMode.SHORT_PRESS_FULL -> config.shortPressMenuEnabled
                MenuPresentationMode.LONG_PRESS_QUICK -> config.longPressMenuEnabled
            }
            if (!enabled) {
                dismissInternal(immediate = true)
                return
            }
            if (config.liquidGlassMenuEnabled != uiState.value.config.liquidGlassMenuEnabled) {
                val nextDecision = MenuMaterialResolver.probe(
                    activity = activity,
                    sourceView = sourceView,
                    resources = resources,
                    liquidGlassMenuEnabled = config.liquidGlassMenuEnabled,
                    runtime = runtime,
                )
                if (nextDecision.tier == MenuMaterialTier.UNAVAILABLE) {
                    dismissInternal(immediate = true)
                    return
                }
                if (nextDecision.tier == MenuMaterialTier.AMPP_BOTTOM_BAR_GLASS) {
                    if (backdropSession == null) {
                        val started = MenuMaterialResolver.startAmppBackdrop(sourceView) { error ->
                            main.post { downgradeFromAmppGlass(error) }
                        }
                        if (started != null) {
                            backdropSession = started
                        } else {
                            uiState.value = uiState.value.copy(config = config)
                            downgradeFromAmppGlass(IllegalStateException("AM++ ViewBackdrop unavailable"))
                            return
                        }
                    }
                } else {
                    backdropSession?.close()
                    backdropSession = null
                }
                lastResolvedTier = nextDecision.tier
                uiState.value = uiState.value.copy(
                    config = config,
                    materialDecision = nextDecision,
                    backdropSession = backdropSession,
                )
                return
            }
            uiState.value = uiState.value.copy(config = config)
        }

        fun updateDrag(hoveredItemId: String?, inCancelZone: Boolean) {
            if (destroyed || !uiState.value.visible) return
            rateDwell.hover(hoveredItemId.takeUnless { inCancelZone })
            uiState.value = uiState.value.copy(
                dragging = true,
                hoveredItemId = hoveredItemId,
                inCancelZone = inCancelZone,
            )
        }

        fun transitionToPersistent() {
            if (destroyed) return
            rateDwell.cancel()
            uiState.value = uiState.value.copy(
                dragging = false,
                hoveredItemId = null,
                inCancelZone = false,
            )
        }

        fun commitItemById(itemId: String) {
            if (destroyed || !uiState.value.visible) return
            rateDwell.cancel()
            if (itemId == MENU_ITEM_EXIT_TAKEOVER_ID) {
                handleExitTakeover()
                return
            }
            val state = uiState.value
            val candidate = state.snapshot.orderedCandidates.firstOrNull { it.id == itemId }
                ?: state.expandedCandidate?.rateOptions?.firstOrNull { it.id == itemId }
            if (state.snapshot.canSwitchTrack && candidate?.available == true) {
                handleCandidateSelection(candidate)
            } else {
                requestDismiss()
            }
        }

        fun requestDismiss() {
            if (destroyed || !uiState.value.visible) return
            rateDwell.cancel()
            uiState.value = uiState.value.copy(
                visible = false, dragging = false, hoveredItemId = null, inCancelZone = false, expandedId = null,
            )
            // Safety timeout in case animation cannot tick (e.g., animator duration scale = 0 or detached).
            main.postDelayed({ finishDismiss() }, maxOf(260L, exitAnimationDurationMs + 80L))
        }

        private fun finishDismiss() {
            if (activeSession === this) {
                activeSession = null
                hitTargets.clear()
                activeMenuBounds = null
            }
            destroyImmediate()
        }

        fun destroyImmediate() {
            if (destroyed) return
            destroyed = true
            rateDwell.cancel()
            unregisterBackCallback()
            runCatching { anchorView.removeOnAttachStateChangeListener(anchorDetachListener) }
            backdropSession?.close()
            backdropSession = null
            // Block descendant focus search while detaching our overlay so Android never auto-focuses
            // an underlying EditText (e.g. Apple Music's search input) and pops up the soft keyboard.
            val oldDescFocusability = decor.descendantFocusability
            decor.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            try {
                island.isFocusable = false
                island.isFocusableInTouchMode = false
                island.clearFocus()
                island.close()
                (island.parent as? ViewGroup)?.removeView(island)
            } finally {
                decor.descendantFocusability = oldDescFocusability
            }
            if (!prevFocusWasEditText) {
                val prev = prevFocusRef?.get()
                if (prev != null && prev.isAttachedToWindow && prev !is EditText) {
                    runCatching { prev.requestFocus() }
                }
                val clearStrayIme = Runnable {
                    val cur = activity.currentFocus
                    if (cur is EditText) {
                        runCatching { cur.clearFocus() }
                        runCatching {
                            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                            imm?.hideSoftInputFromWindow(decor.windowToken, 0)
                        }
                    }
                }
                clearStrayIme.run()
                // Never post a global focus clear: a later frame may already belong to
                // a new overlay or a legitimate host EditText interaction.
            }
            runCatching { onDismissComplete() }
        }

        private fun handleCandidateSelection(candidate: MenuTrackCandidate) {
            if (!permitsAction()) return
            actionInFlight = true
            val result = runCatching { actionDelegate.onSelectCandidate(uiState.value.snapshot.sessionId, candidate) }
                .getOrElse { MenuActionResult.rejected("无法切换音质，请重试。") }
            if (result.updatedSnapshot != null) {
                onSnapshotUpdated(result.updatedSnapshot)
            }
            if (result.accepted) {
                requestDismiss()
            } else {
                actionInFlight = false
                if (!result.message.isNullOrBlank()) {
                    uiState.value = uiState.value.copy(feedbackMessage = result.message, dragging = false)
                }
            }
        }

        private fun handleExitTakeover() {
            if (!permitsAction()) return
            actionInFlight = true
            val result = runCatching { actionDelegate.onExitTakeoverForCurrentPlay(uiState.value.snapshot.sessionId) }
                .getOrElse { MenuActionResult.rejected("无法恢复默认音质，请重试。") }
            if (result.updatedSnapshot != null) {
                onSnapshotUpdated(result.updatedSnapshot)
            }
            if (result.accepted) {
                requestDismiss()
            } else {
                actionInFlight = false
                if (!result.message.isNullOrBlank()) {
                    uiState.value = uiState.value.copy(feedbackMessage = result.message, dragging = false)
                }
            }
        }

        private fun handleOpenSettings() {
            if (!permitsAction()) return
            actionInFlight = true
            requestDismiss()
            val handled = runCatching { actionDelegate.onOpenAudioQualitySettings(hostContext) }.getOrDefault(false)
            if (!handled) {
                resources.openNativeAudioQualitySettings(hostContext)
            }
        }

        private fun downgradeFromAmppGlass(error: Throwable) {
            if (destroyed) return
            backdropSession?.close()
            backdropSession = null
            val liquidGlassEnabled = uiState.value.config.liquidGlassMenuEnabled
            val fallbackDecision = MenuMaterialPolicy.resolve(
                MenuMaterialProbe(
                    sdkInt = Build.VERSION.SDK_INT,
                    hardwareAccelerated = sourceView.isHardwareAccelerated,
                    amppGlassEnabledInPrefs = false,
                    amppGlassRuntimeHealthy = false,
                    amppBackdropAvailable = false,
                    amppPanelBlurDp = 0,
                    miuixAvailable = MenuMaterialResolver.isMiuixAvailable(),
                    appleMusicBottomBarColor = resources.nativeBottomBarSurfaceColor(activity),
                    liquidGlassMenuEnabled = liquidGlassEnabled,
                ),
            )
            lastResolvedTier = fallbackDecision.tier
            uiState.value = uiState.value.copy(
                materialDecision = fallbackDecision,
                backdropSession = null,
            )
            runtime.log("AM++ 底栏玻璃运行时回退至 ${fallbackDecision.tier}", error)
        }

        private fun registerBackCallback() {
            if (Build.VERSION.SDK_INT < 33) return
            runCatching {
                val cb = OnBackInvokedCallback { handleBack() }
                activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                    cb,
                )
                backCallback = cb
            }
        }

        private fun unregisterBackCallback() {
            if (Build.VERSION.SDK_INT < 33) return
            val cb = backCallback as? OnBackInvokedCallback ?: return
            backCallback = null
            runCatching { activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb) }
        }
    }
}
