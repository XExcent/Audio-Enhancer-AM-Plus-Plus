package com.excent.audioenhancer

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.amenhancer.plugin.api.PluginContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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

    private var activeSession: Session? = null
    private var lifecycleCallbacks: Application.ActivityLifecycleCallbacks? = null

    val isOpen: Boolean get() = activeSession != null
    val resolvedMaterialTier: MenuMaterialTier get() = lastResolvedTier

    fun currentMenuBounds(): MenuBounds? = activeMenuBounds

    fun currentHitTargets(): List<MenuHitTarget> = hitTargets.values.toList()

    fun show(
        anchorView: View,
        hostContext: Context,
        mode: MenuPresentationMode,
        config: MenuConfig,
        snapshot: MenuPlaybackSnapshot,
        startInDragSession: Boolean,
        onDismissComplete: () -> Unit,
    ) {
        val runShow = Runnable {
            val activity = PlayerBadgeResources.findActivity(hostContext)
                ?: PlayerBadgeResources.findActivity(anchorView.context)
            if (activity == null || activity.isFinishing || activity.isDestroyed) {
                onDismissComplete()
                return@Runnable
            }
            val decor = activity.window?.decorView as? ViewGroup
            if (decor == null || decor.width <= 0 || decor.height <= 0) {
                onDismissComplete()
                return@Runnable
            }

            // Close any previous overlay cleanly before mounting a fresh one.
            dismissInternal(immediate = true)

            val sourceView = decor.getChildAt(0) ?: activity.findViewById(android.R.id.content) ?: decor
            val materialDecision = MenuMaterialResolver.probe(activity, sourceView, resources, config.liquidGlassMenuEnabled)
            lastResolvedTier = materialDecision.tier
            if (materialDecision.tier == MenuMaterialTier.UNAVAILABLE) {
                runtime.log("音质菜单三级材质全部不可用：${materialDecision.reason}", null)
                runCatching { actionDelegate.onMaterialFallbackExhausted(materialDecision.reason) }
                onDismissComplete()
                return@Runnable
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
            session.mount()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) runShow.run() else main.post(runShow)
    }

    fun updateSnapshot(snapshot: MenuPlaybackSnapshot) {
        val task = Runnable { activeSession?.updateSnapshot(snapshot) }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else main.post(task)
    }

    fun updateConfig(config: MenuConfig) {
        val task = Runnable { activeSession?.updateConfig(config) }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else main.post(task)
    }

    fun updateDragHighlight(hoveredItemId: String?, inCancelZone: Boolean) {
        val task = Runnable { activeSession?.updateDrag(hoveredItemId, inCancelZone) }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else main.post(task)
    }

    fun transitionDragToPersistentTap() {
        val task = Runnable { activeSession?.transitionToPersistent() }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else main.post(task)
    }

    fun commitDraggedItem(itemId: String) {
        val task = Runnable { activeSession?.commitItemById(itemId) }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else main.post(task)
    }

    fun dismiss(immediate: Boolean = false) {
        val task = Runnable { dismissInternal(immediate) }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else main.post(task)
    }

    fun close() {
        dismiss(immediate = true)
        lifecycleCallbacks?.let { cb ->
            runCatching { runtime.application.unregisterActivityLifecycleCallbacks(cb) }
        }
        lifecycleCallbacks = null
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

        private val anchorDetachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                if (activeSession === this@Session) {
                    dismissInternal(immediate = true)
                }
            }
        }

        private val island = MenuIslandView(activity) {
            requestDismiss()
        }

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

            island.setContent {
                MenuAnchoredOverlayContent(
                    state = uiState.value,
                    hostContext = hostContext,
                    resources = resources,
                    onMenuBoundsChanged = { bounds -> activeMenuBounds = bounds },
                    onItemBoundsChanged = { id, bounds, enabled ->
                        hitTargets[id] = MenuHitTarget(id, bounds, enabled)
                    },
                    onSelectCandidate = { candidate -> handleCandidateSelection(candidate) },
                    onExitTakeover = { handleExitTakeover() },
                    onOpenSettings = { handleOpenSettings() },
                    onDismissRequest = { requestDismiss() },
                    onDismissAnimationFinished = { finishDismiss() },
                    onAmppBackdropRuntimeFailed = { error -> main.post { downgradeFromAmppGlass(error) } },
                )
            }

            anchorView.addOnAttachStateChangeListener(anchorDetachListener)
            decor.addView(
                island,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            island.elevation = 24f * activity.resources.displayMetrics.density
            island.requestFocus()
            registerBackCallback()
        }

        fun updateSnapshot(snapshot: MenuPlaybackSnapshot) {
            if (destroyed) return
            if (snapshot.sessionId != uiState.value.snapshot.sessionId) {
                dismissInternal(immediate = true)
                return
            }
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
            if (destroyed) return
            uiState.value = uiState.value.copy(
                dragging = true,
                hoveredItemId = hoveredItemId,
                inCancelZone = inCancelZone,
            )
        }

        fun transitionToPersistent() {
            if (destroyed) return
            uiState.value = uiState.value.copy(
                dragging = false,
                hoveredItemId = null,
                inCancelZone = false,
            )
        }

        fun commitItemById(itemId: String) {
            if (destroyed) return
            if (itemId == MENU_ITEM_EXIT_TAKEOVER_ID) {
                handleExitTakeover()
                return
            }
            val candidate = uiState.value.snapshot.orderedCandidates.firstOrNull { it.id == itemId }
            if (candidate != null) {
                handleCandidateSelection(candidate)
            } else {
                requestDismiss()
            }
        }

        fun requestDismiss() {
            if (destroyed || !uiState.value.visible) return
            uiState.value = uiState.value.copy(visible = false, dragging = false, hoveredItemId = null, inCancelZone = false)
            // Safety timeout in case animation cannot tick (e.g., animator duration scale = 0 or detached).
            main.postDelayed({ finishDismiss() }, 260L)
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
            unregisterBackCallback()
            runCatching { anchorView.removeOnAttachStateChangeListener(anchorDetachListener) }
            backdropSession?.close()
            backdropSession = null
            island.close()
            (island.parent as? ViewGroup)?.removeView(island)
            runCatching { onDismissComplete() }
        }

        private fun handleCandidateSelection(candidate: MenuTrackCandidate) {
            if (destroyed) return
            val result = runCatching { actionDelegate.onSelectCandidate(uiState.value.snapshot.sessionId, candidate) }
                .getOrElse { MenuActionResult.rejected("切换音轨失败：${it.message ?: it.javaClass.simpleName}") }
            if (result.updatedSnapshot != null) {
                uiState.value = uiState.value.copy(snapshot = result.updatedSnapshot)
                onSnapshotUpdated(result.updatedSnapshot)
            }
            if (result.accepted) {
                requestDismiss()
            } else if (!result.message.isNullOrBlank()) {
                uiState.value = uiState.value.copy(feedbackMessage = result.message, dragging = false)
            }
        }

        private fun handleExitTakeover() {
            if (destroyed) return
            val result = runCatching { actionDelegate.onExitTakeoverForCurrentPlay(uiState.value.snapshot.sessionId) }
                .getOrElse { MenuActionResult.rejected("退出接管失败：${it.message ?: it.javaClass.simpleName}") }
            if (result.updatedSnapshot != null) {
                uiState.value = uiState.value.copy(snapshot = result.updatedSnapshot)
                onSnapshotUpdated(result.updatedSnapshot)
            }
            if (result.accepted) {
                requestDismiss()
            } else if (!result.message.isNullOrBlank()) {
                uiState.value = uiState.value.copy(feedbackMessage = result.message, dragging = false)
            }
        }

        private fun handleOpenSettings() {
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
                    miuixAvailable = liquidGlassEnabled,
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
                val cb = OnBackInvokedCallback { requestDismiss() }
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

    /**
     * Self-contained Compose/AndroidX island owned exclusively by the plugin module.
     * Mirrors SettingsHostView isolation so host obfuscated AndroidX owners are never read.
     */
    private class MenuIslandView(
        context: Context,
        private val onBackPressed: () -> Unit,
    ) : FrameLayout(context) {
        private var owner = Owner()
        private var compositionScope: CoroutineScope? = null
        private var recomposer: Recomposer? = null
        private val compose = ComposeView(context).apply {
            clipChildren = false
            clipToPadding = false
            id = View.generateViewId()
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
        }

        init {
            clipChildren = false
            clipToPadding = false
            isFocusable = true
            isFocusableInTouchMode = true
            bindOwners()
            addView(compose, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

        fun setContent(block: @Composable () -> Unit) {
            compose.setContent(block)
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                    onBackPressed()
                }
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        private fun bindOwners() {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
        }

        override fun onAttachedToWindow() {
            if (owner.lifecycle.currentState == Lifecycle.State.DESTROYED) {
                owner = Owner()
                bindOwners()
            }
            owner.registry.currentState = Lifecycle.State.RESUMED
            val dispatcher = AndroidUiDispatcher.CurrentThread
            val ownRecomposer = Recomposer(dispatcher).also { recomposer = it }
            compositionScope = CoroutineScope(dispatcher + SupervisorJob()).also { scope ->
                scope.launch { ownRecomposer.runRecomposeAndApplyChanges() }
            }
            compose.setParentCompositionContext(ownRecomposer)
            super.onAttachedToWindow()
        }

        fun close() {
            compose.disposeComposition()
            recomposer?.cancel()
            compositionScope?.cancel()
            recomposer = null
            compositionScope = null
            if (owner.lifecycle.currentState != Lifecycle.State.DESTROYED) {
                owner.registry.currentState = Lifecycle.State.DESTROYED
            }
        }

        override fun onDetachedFromWindow() {
            close()
            super.onDetachedFromWindow()
        }

        private class Owner : LifecycleOwner, SavedStateRegistryOwner {
            val registry = LifecycleRegistry(this)
            private val controller = SavedStateRegistryController.create(this)
            override val lifecycle: Lifecycle get() = registry
            override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry

            init {
                controller.performAttach()
                controller.performRestore(null)
                registry.currentState = Lifecycle.State.CREATED
            }
        }
    }
}
