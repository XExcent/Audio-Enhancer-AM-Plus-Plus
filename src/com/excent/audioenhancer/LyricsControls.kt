package com.excent.audioenhancer

import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.PopupWindow
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import java.lang.ref.WeakReference
import java.lang.reflect.Method

/** Only the last interaction to finish can restart the host timer. */
internal class LyricsInteractions<T : Any>(
    private val pause: () -> Unit,
    private val restart: () -> Unit,
    private val watch: (T) -> Unit,
    private val unwatch: (T) -> Unit,
) {
    private var menu: T? = null
    private var slider: T? = null
    private var quality: T? = null
    private var glow: T? = null
    val held: Boolean get() = menu != null || slider != null || quality != null || glow != null

    fun singGlow(badge: T, visible: Boolean) {
        if (!visible) {
            if (glow === badge) release(badge)
            return
        }
        if (glow === badge) return
        glow?.let(unwatch)
        glow = badge
        watch(badge)
        pause()
    }

    // One token for the entire overlay, not its transient rows or child panels.
    fun qualityMenu(overlay: T) {
        if (quality === overlay) return
        quality?.let(unwatch)
        quality = overlay
        watch(overlay)
        pause()
    }

    fun clearExtras() {
        menu?.let(::release)
        slider?.let(::release)
    }

    fun timerStarted() {
        if (held) pause()
    }

    fun translation(window: T?) {
        if (window != null && menu === window) return
        menu?.let(unwatch)
        menu = window
        window?.let(watch)
        if (held) pause() else restart()
    }

    fun press(control: T) {
        if (slider === control) return
        slider?.let(unwatch)
        slider = control
        watch(control)
        pause()
    }

    fun release(view: T) {
        if (view !== slider && view !== menu && view !== quality && view !== glow) return
        if (view === glow) glow = null
        if (view === quality) quality = null
        if (view === slider) slider = null
        if (view === menu) menu = null
        unwatch(view)
        if (!held) restart()
    }

    fun clear(resume: Boolean) {
        if (!held) return
        menu?.let(unwatch)
        slider?.let(unwatch)
        quality?.let(unwatch)
        glow?.let(unwatch)
        glow = null
        quality = null
        menu = null
        slider = null
        if (resume) restart()
    }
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
    private val loader = runtime.hostClassLoader
    private val pageClass = loader.loadClass(HostResolver.LYRICS_PAGE)
    private val timerOwner = checkNotNull(pageClass.superclass)
    private val start = timerOwner.getDeclaredMethod(checkNotNull(targets.start)).apply { isAccessible = true }
    private val cancel = timerOwner.getDeclaredMethod(checkNotNull(targets.cancel)).apply { isAccessible = true }
    // Optional extras must not be a prerequisite for a quality menu to keep controls up.
    private val popup by lazy {
        pageClass.declaredFields.single { PopupWindow::class.java.isAssignableFrom(it.type) }
            .apply { isAccessible = true }
    }
    private val isResumed = pageClass.getMethod("isResumed")
    private val isHidden = pageClass.getMethod("isHidden")
    private val getView = pageClass.getMethod("getView")
    private val buttonId = id("translations_button")
    private val fragmentTag = id("fragment_container_view_tag")
    private fun id(name: String) = runtime.application.resources.getIdentifier(name, "id", runtime.hostPackageName)

    init {
        check(targets.timerId != 0 && id("message_start_player_controls_fade_timer") == targets.timerId)
        check(start != cancel && start.returnType == Void.TYPE && cancel.returnType == Void.TYPE)
    }

    @Volatile private var closed = false
    private var current = WeakReference<Any>(null)
    private val interactions = LyricsInteractions<View>(
        pause = { resetTimer(false) },
        restart = { resetTimer(true) },
        watch = { it.addOnAttachStateChangeListener(this) },
        unwatch = { it.removeOnAttachStateChangeListener(this) },
    )

    private fun after(method: Method, group: HookGroup = hooks, action: (Any, PluginObservation) -> Unit) {
        group.add(runtime.hooks.observe(method, object : PluginObserver {
            override fun after(call: PluginObservation) {
                if (closed || call.throwable != null || Looper.myLooper() != main.looper) return
                if (group === extraHooks && !extrasEnabled) return
                val receiver = call.receiver ?: return
                runCatching { action(receiver, call) }.onFailure {
                    runtime.log("歌词页播放控件交互处理失败", it)
                }
            }
        }))
    }

    private fun register() {
        hooks.requireInstallAllowed()
        after(pageClass.getDeclaredMethod("onResume")) { page, _ ->
            bind(page)
            if (extrasEnabled && (popup.get(page) as? PopupWindow)?.isShowing == true) translation(page)
        }
        after(pageClass.getDeclaredMethod("onHiddenChanged", Boolean::class.javaPrimitiveType)) { page, call ->
            if (call.arguments[0] == true) forget(page) else bind(page)
        }
        for (name in listOf("onPause", "onDestroyView")) {
            after(pageClass.getDeclaredMethod(name)) { page, _ -> forget(page) }
        }
        // Playback events can arm the timer again even while the menu is still on screen.
        after(start) { page, _ ->
            if (!pageClass.isInstance(page)) return@after
            if (current.get() == null) bind(page)
            if (current.get() === page) interactions.timerStarted()
        }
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
        val clickClass = loader.loadClass(checkNotNull(targets.click))
        val touchClass = loader.loadClass(checkNotNull(targets.touch))
        val clickPage = clickClass.declaredFields.single { it.type == pageClass }.apply { isAccessible = true }
        popup // Validate the host field before registering observers.
        after(clickClass.getDeclaredMethod("onClick", View::class.java), extraHooks) { listener, call ->
            val button = call.arguments.firstOrNull() as? View ?: return@after
            if (button.id != buttonId) return@after
            val page = clickPage.get(listener) ?: return@after
            bind(page)
            translation(page)
        }
        after(touchClass.getDeclaredMethod("onTouch", View::class.java, MotionEvent::class.java), extraHooks) { _, call ->
            val view = call.arguments[0] as? View ?: return@after
            when ((call.arguments[1] as? MotionEvent)?.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (call.result == true && belongsToLyrics(view)) interactions.press(view)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> interactions.release(view)
            }
        }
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

    private fun active(page: Any): Boolean =
        isResumed.invoke(page) == true && isHidden.invoke(page) == false &&
            (getView.invoke(page) as? View)?.isShown == true

    private fun belongsToLyrics(view: View): Boolean {
        // The setting can be switched on while the fragment is already resumed.
        val root = current.get()?.let { getView.invoke(it) }
        var parent: View? = view
        while (parent != null) {
            if (parent === root) return true
            if (fragmentTag != 0) {
                val page = parent.getTag(fragmentTag)
                if (page != null && pageClass.isInstance(page) && getView.invoke(page) === parent) {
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
        val window = popup.get(page) as? PopupWindow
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
            cancel.invoke(page)
            if (resume && active(page)) start.invoke(page)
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
