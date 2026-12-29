package com.excent.audioenhancer

import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import com.excent.audioenhancer.host.PlaybackAndLyricsHostTargets
import com.excent.audioenhancer.ui.chrome.LyricsHoldArbitrator
import com.excent.audioenhancer.ui.chrome.LyricsHoldArbitrator.HoldSlot
import com.excent.audioenhancer.ui.chrome.LyricsHoldArbitrator.TimerEffect
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import java.lang.ref.WeakReference

/** Thin side-effect adapter delegating all hold-slot lease math to [LyricsHoldArbitrator]. */
internal class LyricsInteractions<T : Any>(
    private val pause: () -> Unit,
    private val restart: () -> Unit,
    private val watch: (T) -> Unit,
    private val unwatch: (T) -> Unit,
) {
    private val arbitrator = LyricsHoldArbitrator<T>()
    val held: Boolean get() = arbitrator.isHeld

    private fun apply(tx: LyricsHoldArbitrator.Transition<T>) {
        tx.unwatched.forEach(unwatch)
        tx.newlyWatched.forEach(watch)
        when (tx.timerEffect) {
            TimerEffect.PAUSE_FADE_TIMER -> pause()
            TimerEffect.RESTART_FADE_TIMER -> restart()
            TimerEffect.NONE -> Unit
        }
    }

    fun singGlow(badge: T, visible: Boolean) = apply(arbitrator.updateSingGlow(badge, visible))

    fun qualityMenu(overlay: T) = apply(arbitrator.setSlot(HoldSlot.QUALITY_MENU, overlay, false))

    fun clearExtras() = apply(arbitrator.clearOptionalExtras())

    fun timerStarted() {
        if (arbitrator.onHostTimerStarted() == TimerEffect.PAUSE_FADE_TIMER) pause()
    }

    fun translation(window: T?) = apply(arbitrator.setSlot(HoldSlot.TRANSLATION_POPUP, window, true))

    fun press(control: T) = apply(arbitrator.setSlot(HoldSlot.SING_SLIDER_DRAG, control, false))

    fun release(view: T) = apply(arbitrator.releaseToken(view))

    fun clear(resume: Boolean) = apply(arbitrator.clearAll(resume))
}

/** Scoped to the lyrics fragment. Never replaces click, touch or PopupWindow dismiss listeners. */
internal class LyricsControls private constructor(
    private val runtime: PluginContext,
    private val targets: HostResolver.LyricsTargets,
) : AutoCloseable, View.OnAttachStateChangeListener {
    companion object {
        @JvmStatic
        fun install(runtime: PluginContext, resolver: HostResolver): LyricsControls {
            val targets = checkNotNull(resolver.resolveLyricsControls())
            val instance = LyricsControls(runtime, targets)
            try {
                instance.register()
                return instance
            } catch (failure: Throwable) {
                instance.close()
                throw failure
            }
        }
    }

    private val hooks = HookGroup(runtime)
    private val extraHooks = HookGroup(runtime)
    @Volatile private var extrasEnabled = false
    private val main = Handler(Looper.getMainLooper())
    private val pageTarget = PlaybackAndLyricsHostTargets.lyricsPage(
        runtime.hostClassLoader,
        HostResolver.LYRICS_PAGE,
        checkNotNull(targets.start),
        checkNotNull(targets.cancel),
    )
    private val buttonId = id("translations_button")
    private val fragmentTag = id("fragment_container_view_tag")
    private fun id(name: String) = runtime.application.resources.getIdentifier(name, "id", runtime.hostPackageName)

    init {
        check(targets.timerId != 0 && id("message_start_player_controls_fade_timer") == targets.timerId)
    }

    @Volatile private var closed = false
    private var current = WeakReference<Any>(null)
    private val interactions = LyricsInteractions<View>(
        pause = { resetTimer(false) },
        restart = { resetTimer(true) },
        watch = { it.addOnAttachStateChangeListener(this) },
        unwatch = { it.removeOnAttachStateChangeListener(this) },
    )

    private fun observer(group: HookGroup = hooks, action: (Any, PluginObservation) -> Unit): PluginObserver =
        object : PluginObserver {
            override fun after(call: PluginObservation) {
                if (closed || call.throwable != null || Looper.myLooper() != main.looper) return
                if (group === extraHooks && !extrasEnabled) return
                val receiver = call.receiver ?: return
                runCatching { action(receiver, call) }.onFailure {
                    runtime.log("歌词页播放控件交互处理失败", it)
                }
            }
        }

    private fun register() {
        hooks.requireInstallAllowed()
        hooks.add(pageTarget.observeOnResume(runtime.hooks, observer { page, _ ->
            bind(page)
            if (extrasEnabled && pageTarget.getPopupWindow(page)?.isShowing == true) translation(page)
        }))
        hooks.add(pageTarget.observeOnHiddenChanged(runtime.hooks, observer { page, call ->
            if (call.arguments[0] == true) forget(page) else bind(page)
        }))
        for (name in listOf("onPause", "onDestroyView")) {
            hooks.add(pageTarget.observeLifecycleMethod(runtime.hooks, name, observer { page, _ -> forget(page) }))
        }
        // Playback events can arm the timer again even while the menu is still on screen.
        hooks.add(pageTarget.observeStartTimer(runtime.hooks, observer { page, _ ->
            if (!pageTarget.isPageInstance(page)) return@observer
            if (current.get() == null) bind(page)
            if (current.get() === page) interactions.timerStarted()
        }))
    }

    // Existing setting applies only to translation and Sing. Do not observe these
    // listeners when only a quality menu is enabled.
    fun setExtrasEnabled(enabled: Boolean) {
        if (extrasEnabled == enabled) return
        if (!enabled) {
            extrasEnabled = false
            try {
                extraHooks.close()
            } finally {
                main.post { if (!closed && !extrasEnabled) interactions.clearExtras() }
            }
            return
        }
        try {
            registerExtras()
            extrasEnabled = true
        } catch (failure: Throwable) {
            extraHooks.close()
            throw failure
        }
    }

    private fun registerExtras() {
        extraHooks.requireInstallAllowed()
        check(buttonId != 0)
        val extras = pageTarget.resolveExtras(checkNotNull(targets.click), checkNotNull(targets.touch))
        extraHooks.add(extras.observeClick(runtime.hooks, observer(extraHooks) { listener, call ->
            val button = call.arguments.firstOrNull() as? View ?: return@observer
            if (button.id != buttonId) return@observer
            val page = extras.readClickPage(listener) ?: return@observer
            bind(page)
            translation(page)
        }))
        extraHooks.add(extras.observeTouch(runtime.hooks, observer(extraHooks) { _, call ->
            val view = call.arguments[0] as? View ?: return@observer
            when ((call.arguments[1] as? MotionEvent)?.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (call.result == true && belongsToLyrics(view)) interactions.press(view)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> interactions.release(view)
            }
        }))
    }

    fun singGlow(badge: View, visible: Boolean) {
        if (closed) return
        runCatching {
            if (!visible || (badge.isShown && belongsToLyrics(badge) && current.get()?.let(::active) == true))
                interactions.singGlow(badge, visible)
        }.onFailure { runtime.log("唱歌标识无法更新播放控件计时", it) }
    }

    fun holdQualityMenu(anchor: View, overlay: View) {
        if (closed || !anchor.isShown || !overlay.isAttachedToWindow) return
        runCatching {
            if (!belongsToLyrics(anchor)) return
            val page = current.get() ?: return
            if (active(page)) interactions.qualityMenu(overlay)
        }.onFailure { runtime.log("音质菜单无法暂停歌词页播放控件计时", it) }
    }

    private fun active(page: Any): Boolean = pageTarget.isPageActive(page)

    private fun belongsToLyrics(view: View): Boolean {
        // The setting can be switched on while the fragment is already resumed.
        val root = current.get()?.let { pageTarget.getPageView(it) }
        var parent: View? = view
        while (parent != null) {
            if (parent === root) return true
            if (fragmentTag != 0) {
                val page = parent.getTag(fragmentTag)
                if (page != null && pageTarget.isPageInstance(page) && pageTarget.getPageView(page) === parent) {
                    bind(page)
                    return true
                }
            }
            parent = parent.parent as? View
        }
        return false
    }

    private fun translation(page: Any) {
        // Both native and tcrrry use the page's PopupWindow. The plugin can replace its
        // content or animate dismissal. Watch the actual window, not an inner menu row.
        val window = pageTarget.getPopupWindow(page)
        val root = window?.takeIf { it.isShowing }?.contentView?.rootView
        interactions.translation(root)
        if (root != null && !root.isAttachedToWindow) {
            main.post {
                if (!closed && !root.isAttachedToWindow && !window.isShowing) interactions.release(root)
            }
        }
    }

    private fun resetTimer(resume: Boolean) {
        val page = current.get() ?: return
        runCatching {
            pageTarget.invokeCancel(page)
            if (resume && active(page)) pageTarget.invokeStart(page)
        }.onFailure { runtime.log("无法更新歌词页播放控件计时", it) }
    }

    private fun bind(page: Any) {
        if (current.get() === page) return
        interactions.clear(false)
        current = WeakReference(page)
    }

    private fun forget(page: Any) {
        if (current.get() !== page) return
        interactions.clear(false)
        current.clear()
    }

    override fun onViewAttachedToWindow(view: View) = Unit
    override fun onViewDetachedFromWindow(view: View) {
        if (!closed) interactions.release(view)
    }

    override fun close() {
        closed = true
        try {
            try { extraHooks.close() } finally { hooks.close() }
        } finally {
            main.post {
                interactions.clear(true)
                current.clear()
            }
        }
    }
}
