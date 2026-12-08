package com.excent.audioenhancer

import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Owns only module AndroidX objects. Never reads the host application's AndroidX owners. */
internal class SettingsHostView(
    context: Context,
    private val onBackPressed: (() -> Unit)? = null,
) : FrameLayout(context) {
    private var owner = Owner()
    private var compositionScope: CoroutineScope? = null
    private var recomposer: Recomposer? = null
    val compose = ComposeView(context).apply {
        clipChildren = false
        clipToPadding = false
        id = View.generateViewId()
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
    }

    init {
        clipChildren = false
        clipToPadding = false
        if (onBackPressed != null) {
            isFocusable = true
            isFocusableInTouchMode = true
        }
        bindOwners()
        addView(compose, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun content(block: @Composable () -> Unit) {
        compose.setContent(block)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (onBackPressed != null && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                onBackPressed.invoke()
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
        // WindowRecomposer searches the host's content root, whose obfuscated AndroidX
        // owners cannot satisfy our module's types. Keep recomposition inside this island.
        val context = AndroidUiDispatcher.CurrentThread
        val ownRecomposer = Recomposer(context).also { recomposer = it }
        compositionScope = CoroutineScope(context + SupervisorJob()).also { scope ->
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
