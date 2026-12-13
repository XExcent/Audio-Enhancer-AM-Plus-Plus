package com.excent.audioenhancer

import com.excent.audioenhancer.atmos.AtmosCredentials
import com.excent.audioenhancer.atmos.HostClock
import com.excent.audioenhancer.atmos.HostDexIndex
import com.excent.audioenhancer.atmos.HostState
import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginHook
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import dev.amenhancer.plugin.api.PluginRegistration
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Collections
import com.excent.audioenhancer.atmos.VolumeDispatch
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hook side of the Atmos takeover, adapted to Apple Music 7.1.0-beta (1629).
 *
 * Player: `com.apple.android.music.playback.player.ExoMediaPlayer`. Its listener
 * callbacks `onPlayerStateChanged(boolean,int)` (:1874), `onPositionDiscontinuity(int)`
 * (:1921), `onSeekProcessed()` (:1937) and `onIsPlayingChanged(boolean)` (:2477) are
 * observed only to learn the player instance and to wake the controller. State is read
 * with the public `getCurrentItem()` (:1105), `getCurrentPosition()` (:1152),
 * `getVolume()` (:1343), `getNextItemIndex()` (:1191) and `getQueueItemAtIndex(int)`
 * (:1248); the adam id comes from the named interfaces `playback.model.PlayerQueueItem`
 * (`getItem()`) and `playback.model.PlayerMediaItem` (`getReportingAdamId()`).
 *
 * Muting: every volume change of this app reaches an audio renderer as
 * `handleMessage(2, Float)` (`C.MSG_SET_VOLUME`; sent by `ExoMediaPlayer.setVolume` :2431
 * and by `PlayerAudioFadeControl` :281-1013). The renderers are found by shape in the
 * host's DEX: subclasses of `com.google.android.exoplayer2.BaseRenderer` that implement
 * `com.google.android.exoplayer2.util.MediaClock`. In 1629 those are
 * `audio.MediaCodecAudioRenderer`, its subclass `SVMediaCodecAudioRenderer` and
 * `SVAudioRendererV2` (`SimpleDecoderAudioRenderer` is abstract there); none of them is
 * named in code. The lookups are the tested ones of `atmos.HostDexIndex`.
 *
 * Threads: the controller thread calls `getCurrentPosition` and `setVolume` of the
 * player directly. That is safe in 1629 because its bundled ExoPlayer has no thread
 * verification on them (`ExoPlayerImpl.getCurrentPosition` reads `playbackInfo`,
 * `createMessage` builds a `PlayerMessage`); a build that adds the check throws
 * `IllegalStateException`, which every call here catches, so the takeover stays off.
 * While muted the Float is replaced by 0, so the host keeps playing silently and keeps
 * its cover, lyrics, progress and notification.
 *
 * Restoring: each renderer gets back the last volume the host sent it, then the player is
 * asked to send its own volume again. A zero seen while muted is not remembered, because
 * `SVAudioRendererV2` re-sends its pending volume (our zero) when the input format
 * changes. A watchdog thread that outlives the plugin session gives the sound back if
 * the controller stops renewing the mute lease.
 *
 * Credentials come from the dependency facade, located by shape as the class with the
 * most zero-argument accessors returning `*StoreInterface` types (1629: `lfk`, reached
 * through the only public static no-argument method returning it, `fa2.p()`). The
 * developer token is `EncryptedKeyStoreInterface.getKey("jwt")`, as the host's token
 * provider reads it (1629, `vkl` :145); the media user token is
 * `MediaApiRepositoryHolder…getMusicUserToken()` or, the way the same provider does it
 * (`vkl.e` :256), the unexpired `media-user-token` cookie of the account.
 * `MediaPlayerContext.getDeveloperToken()` / `getMusicUserToken()` are of no use: in 1629
 * `AppMediaPlayerContext` returns "" from both (:141, :188).
 */
internal class AtmosHostBridge(
    private val runtime: PluginContext,
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    private val onEvent: () -> Unit,
    private val onLeaseLost: () -> Unit,
) : AutoCloseable {
    /** Held while hooks are installed or released, so a close from another thread cannot leave half of them. */
    private val lock = Any()
    private val registrations = ArrayList<PluginRegistration>()
    private val rendererTypes = ArrayList<Class<*>>()
    private val volumeMethods = HashMap<Class<*>, Method>()
    private val seen: MutableMap<Any, Boolean> = Collections.synchronizedMap(WeakHashMap())
    private val intended: MutableMap<Any, Float> = Collections.synchronizedMap(WeakHashMap())

    private val injected = VolumeDispatch()

    private var index: HostDexIndex? = null
    private var currentItem: Method? = null
    private var currentPosition: Method? = null
    private var readVolume: Method? = null
    private var pokeVolume: Method? = null
    private var nextIndex: Method? = null
    private var itemAtIndex: Method? = null
    private var rendererField: java.lang.reflect.Field? = null
    private var itemGetter: Method? = null
    private var adamId: Method? = null

    @Volatile
    private var player = WeakReference<Any>(null)

    @Volatile
    private var ready = false

    @Volatile
    private var closed = false

    @Volatile
    var muted: Boolean = false
        private set

    @Volatile
    private var leaseUntil: Long = 0

    @Volatile
    private var credentialsAt: Long = 0

    @Volatile
    private var credentials: AtmosCredentials? = null

    private val watchdog = AtomicBoolean()

    /** An observer that never throws: an exception escaping a hook callback would end the plugin session. */
    private abstract class SafeObserver : PluginObserver {
        final override fun after(call: PluginObservation) {
            try {
                seen(call)
            } catch (_: Throwable) {
                // The host must not notice this module.
            }
        }

        protected abstract fun seen(call: PluginObservation)
    }

    private val rememberPlayer = object : SafeObserver() {
        override fun seen(call: PluginObservation) {
            call.receiver?.let { player = WeakReference(it) }
        }
    }

    private val playerEvent = object : PluginObserver {
        override fun after(call: PluginObservation) {
            try {
                call.receiver?.let { player = WeakReference(it) }
                onEvent()
            } catch (failure: Throwable) {
                log("Atmos 宿主事件通知失败", failure)
            }
        }
    }

    private val rememberRenderer = object : SafeObserver() {
        override fun seen(call: PluginObservation) {
            call.receiver?.let { seen[it] = true }
        }
    }

    private val volumeHook = object : PluginHook {
        override fun before(call: PluginCall) {
            try {
                val args = call.arguments
                if (args.size < 2 || args[0] != MSG_SET_VOLUME) return
                val value = args[1] as? Float ?: return
                val renderer = call.receiver ?: return
                if (injected.owns(renderer)) return
                seen[renderer] = true
                if (!muted || value != 0f) intended[renderer] = value
                if (muted) args[1] = 0f
            } catch (failure: Throwable) {
                log("Atmos 音量改写失败", failure)
            }
        }
    }

    /** Resolves the hook targets and installs the hooks. Background thread; false when the host does not match. */
    fun prepare(): Boolean {
        if (ready) return true
        if (closed || runtime.hostVersionCode != HOST_VERSION) return false
        return try {
            val loader = runtime.hostClassLoader
            val playerType = loader.loadClass(PLAYER)
            currentItem = playerType.getMethod("getCurrentItem")
            currentPosition = playerType.getMethod("getCurrentPosition")
            readVolume = playerType.getMethod("getVolume")
            pokeVolume = playerType.getMethod("setVolume", java.lang.Float.TYPE)
            nextIndex = playerType.getMethod("getNextItemIndex")
            itemAtIndex = playerType.getMethod("getQueueItemAtIndex", Integer.TYPE)
            rendererField = playerType.declaredFields.firstOrNull { it.type == loader.loadClass(RENDERER_ARRAY) }
                ?.apply { isAccessible = true }
            itemGetter = loader.loadClass(QUEUE_ITEM).getMethod("getItem")
            adamId = loader.loadClass(MEDIA_ITEM).getMethod("getReportingAdamId")

            val dex = HostDexIndex.fromApks(apkPaths())
            synchronized(lock) {
                if (closed) return false
                index = dex
                if (!installVolumeHooks(loader, dex)) return false

                // The player is learned from any of these; the callbacks also wake the controller.
                observe(playerType, "getCurrentPosition", rememberPlayer)
                for (name in listOf("onPlayerStateChanged", "onPositionDiscontinuity", "onSeekProcessed", "onIsPlayingChanged")) {
                    observe(playerType, name, playerEvent)
                }
                for (constructor in playerType.declaredConstructors) {
                    registrations += runtime.hooks.observe(constructor, rememberPlayer)
                }
                ready = true
            }
            true
        } catch (failure: Throwable) {
            log("Atmos 宿主接管初始化失败", failure)
            synchronized(lock) { releaseHooks() }
            false
        }
    }

    private fun observe(owner: Class<*>, name: String, observer: PluginObserver) {
        val method = owner.declaredMethods.filter { it.name == name }.toList()
        for (target in method) registrations += runtime.hooks.observe(target, observer)
    }

    private fun installVolumeHooks(loader: ClassLoader, dex: HostDexIndex): Boolean {
        if (dex.clazz(BASE_RENDERER) == null || dex.clazz(MEDIA_CLOCK) == null) return false
        for (type in dex.audioRenderers(BASE_RENDERER, MEDIA_CLOCK)) {
            val clazz = runCatching { loader.loadClass(type.name) }.getOrNull() ?: continue
            rendererTypes += clazz
            // A subclass that only inherits handleMessage is covered through its superclass's hook.
            val declared = type.messageHandler ?: continue
            val method = clazz.getDeclaredMethod(declared.name, Integer.TYPE, Any::class.java).apply { isAccessible = true }
            registrations += runtime.hooks.hook(method, false, volumeHook)
            volumeMethods[clazz] = method
            for (constructor in clazz.declaredConstructors) registrations += runtime.hooks.observe(constructor, rememberRenderer)
        }
        return rendererTypes.isNotEmpty()
    }

    /** The player instance whose events drive the takeover, or null while none is known. Any thread. */
    fun player(): Any? = player.get()

    /** Current player state sampled into [clock], or null while no player instance is known. */
    fun sample(clock: HostClock, nowNanos: Long): HostState? {
        val instance = player.get() ?: return null
        val readPosition = currentPosition ?: return null
        return try {
            readRenderers(instance)
            val position = readPosition.invoke(instance) as? Long ?: -1L
            clock.sample(position, nowNanos)
            val item = currentItem?.invoke(instance)
            val next = (nextIndex?.invoke(instance) as? Int)?.takeIf { it >= 0 }?.let { at ->
                itemAtIndex?.invoke(instance, at)?.let(::trackIdOf)
            }
            HostState(trackIdOf(item), position, clock.advancing, (readVolume?.invoke(instance) as? Float) ?: 1f, next)
        } catch (failure: Throwable) {
            log("Atmos 读取播放状态失败", failure)
            null
        }
    }

    /** Adam id of a queue item, or null for anything this module cannot resolve (radio, uploads, nothing). */
    private fun trackIdOf(item: Any?): String? {
        if (item == null) return null
        val media = itemGetter?.invoke(item) ?: return null
        val id = adamId?.invoke(media) as? Long ?: return null
        return id.takeIf { it > 0 }?.toString()
    }

    private fun readRenderers(instance: Any) {
        val field = rendererField ?: return
        val renderers = field.get(instance) as? Array<*> ?: return
        for (renderer in renderers) if (renderer != null && isAudioRenderer(renderer)) seen[renderer] = true
    }

    private fun isAudioRenderer(instance: Any): Boolean = rendererTypes.any { it.isInstance(instance) }

    private fun liveRenderers(): List<Any> {
        player.get()?.let(::readRenderers)
        return synchronized(seen) { seen.keys.toList() }.filter(::isAudioRenderer)
    }

    /**
     * Silences every audio renderer of the host. Returns false, without muting anything,
     * when no renderer is known, so the caller keeps native playback.
     */
    @Synchronized
    fun mute(): Boolean {
        val targets = liveRenderers()
        if (targets.isEmpty() || closed) return false
        // Muted first, so that a host volume message racing this call is rewritten too.
        muted = true
        var applied = 0
        for (renderer in targets) if (inject(renderer, 0f)) applied++
        if (applied == 0) {
            // Nothing was silenced: the caller must keep native playback.
            muted = false
            return false
        }
        renew()
        ensureWatchdog()
        return true
    }

    /** Extends the mute lease; the watchdog restores the volume when this stops being called. */
    fun renew() {
        if (muted) leaseUntil = System.nanoTime() + LEASE_NANOS
    }

    /** Gives the host its sound back. Safe to call from any thread, any number of times. */
    @Synchronized
    fun unmute() {
        if (!muted) return
        muted = false
        val instance = player.get()
        val fallback = runCatching { (readVolume?.invoke(instance) as? Float) ?: 1f }.getOrDefault(1f)
        for (renderer in liveRenderers()) {
            // A user mute during takeover wins over the last non-zero renderer message.
            inject(renderer, if (fallback == 0f) 0f else intended[renderer] ?: fallback)
        }
        // setVolume returns early while a cross-fade runs; the second call catches the end of it.
        poke()
        runCatching { later(POKE_DELAY_MS) { if (!muted && !closed) poke() } }
    }

    private fun poke() {
        val instance = player.get() ?: return
        try {
            val volume = readVolume?.invoke(instance) as? Float ?: return
            pokeVolume?.invoke(instance, volume)
        } catch (failure: Throwable) {
            log("Atmos 恢复宿主音量失败", failure)
        }
    }

    /** Sends a volume to one renderer; false when it has no handler or refused the message. */
    private fun inject(renderer: Any, value: Float): Boolean {
        var type: Class<*>? = renderer.javaClass
        var method: Method? = null
        while (type != null && method == null) {
            method = volumeMethods[type]
            type = type.superclass
        }
        val target = method ?: return false
        return try {
            injected.send(renderer) { target.invoke(renderer, MSG_SET_VOLUME, value) }
            true
        } catch (failure: Throwable) {
            // A renderer that is being released has no sink yet; its next volume message sets it.
            if (value != 0f) log("Atmos 下发渲染器音量失败", failure)
            false
        }
    }

    /** The two tokens AMDL sends, or null when the host is signed out or its stores are unavailable. */
    fun credentials(): AtmosCredentials? {
        val now = System.nanoTime()
        val cached = credentials
        val ttl = if (cached == null) SIGNED_OUT_NANOS else CREDENTIALS_NANOS
        if (now - credentialsAt < ttl) return cached
        return try {
            readCredentials().also {
                credentials = it
                credentialsAt = now
            }
        } catch (failure: Throwable) {
            log("Atmos 读取播放凭据失败", failure)
            // Ask again later, not on every tick: a host whose stores are missing logs each attempt.
            credentialsAt = now
            null
        }
    }

    private fun readCredentials(): AtmosCredentials? {
        val loader = runtime.hostClassLoader
        val dex = index ?: return null
        val facade = dex.findStoreFacade() ?: return null
        val factory = dex.staticFactories(facade.name).firstOrNull() ?: return null
        val access = loader.loadClass(facade.name)
        val instance = access.getDeclaredMethod(factory.second.name).apply { isAccessible = true }.invoke(null) ?: return null
        val keyStore = accessor(loader, dex, facade, instance, KEY_STORE) ?: return null
        val developer = loader.loadClass(KEY_STORE).getMethod("getKey", String::class.java)
            .invoke(keyStore, DEVELOPER_TOKEN_KEY) as? String
        var media = mediaTokenFromRepository(loader)
        if (media.isNullOrBlank()) {
            // The host's own token provider (1629, vkl.e :256): the account's cookie, unless it expired.
            val account = accessor(loader, dex, facade, instance, ACCOUNT_STORE) ?: return null
            val dsid = loader.loadClass(ACCOUNT_STORE).getMethod("dsid").invoke(account) as? Long ?: return null
            val cookies = accessor(loader, dex, facade, instance, COOKIE_STORE) ?: return null
            val cookieType = loader.loadClass(COOKIE)
            val cookie = loader.loadClass(COOKIE_STORE).getMethod("findCookieByName", String::class.java, java.lang.Long.TYPE)
                .invoke(cookies, MEDIA_USER_COOKIE, dsid) ?: return null
            media = if (cookieType.getMethod("expired").invoke(cookie) == false) {
                cookieType.getMethod("getValue").invoke(cookie) as? String
            } else null
        }
        return AtmosCredentials(developer.orEmpty(), media.orEmpty()).takeIf { it.isComplete }
    }

    /** `MediaApiRepositoryHolder.INSTANCE.getMediaApiSharedPreferences…().getMusicUserToken()`; the accessor's suffix is build-specific. */
    private fun mediaTokenFromRepository(loader: ClassLoader): String? = runCatching {
        val companion = loader.loadClass(REPOSITORY_HOLDER).getField("INSTANCE").get(null) ?: return null
        val preferences = companion.javaClass.methods
            .firstOrNull { it.name.startsWith(REPOSITORY_ACCESSOR_PREFIX) && it.parameterCount == 0 }?.invoke(companion)
            ?: return null
        preferences.javaClass.methods.firstOrNull { it.name == "getMusicUserToken" && it.parameterCount == 0 }
            ?.invoke(preferences) as? String
    }.getOrNull()

    private fun accessor(loader: ClassLoader, dex: HostDexIndex, facade: com.excent.audioenhancer.atmos.HostClass, instance: Any, type: String): Any? {
        val method = dex.accessors(facade, type).firstOrNull() ?: return null
        return loader.loadClass(facade.name).getDeclaredMethod(method.name).apply { isAccessible = true }.invoke(instance)
    }

    private fun apkPaths(): List<File> {
        val info = runtime.application.applicationInfo ?: return emptyList()
        return (listOfNotNull(info.sourceDir) + info.splitSourceDirs.orEmpty()).map(::File)
    }

    /**
     * Daemon thread independent of the plugin's executors: if the controller stops renewing
     * the lease (killed session, stuck thread), the host gets its sound back by itself.
     */
    private fun ensureWatchdog() {
        if (closed || watchdog.getAndSet(true)) return
        Thread({
            while (true) {
                try {
                    Thread.sleep(WATCHDOG_PERIOD_MS)
                    if (!muted) {
                        if (closed) return@Thread
                    } else if (System.nanoTime() > leaseUntil) {
                        unmute()
                        onLeaseLost()
                    }
                } catch (_: InterruptedException) {
                    return@Thread
                } catch (failure: Throwable) {
                    log("Atmos 静音看门狗异常", failure)
                }
            }
        }, "AM++_AtmosWatchdog").apply {
            isDaemon = true
            start()
        }
    }

    /** Callers hold [lock]. */
    private fun releaseHooks() {
        ready = false
        for (registration in registrations.reversed()) runCatching { registration.close() }
        registrations.clear()
    }

    private fun log(message: String, failure: Throwable) {
        runCatching { runtime.log(message, failure) }
    }

    /** Gives the host its sound back and takes the hooks out. Never waits; any thread, any number of times. */
    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { unmute() }
            releaseHooks()
        }
    }

    companion object {
        const val HOST_VERSION = 1629L
        private const val PLAYER = "com.apple.android.music.playback.player.ExoMediaPlayer"
        private const val QUEUE_ITEM = "com.apple.android.music.playback.model.PlayerQueueItem"
        private const val MEDIA_ITEM = "com.apple.android.music.playback.model.PlayerMediaItem"
        private const val RENDERER_ARRAY = "com.google.android.exoplayer2.Renderer[]"
        private const val BASE_RENDERER = "com.google.android.exoplayer2.BaseRenderer"
        private const val MEDIA_CLOCK = "com.google.android.exoplayer2.util.MediaClock"
        private const val KEY_STORE = "com.apple.android.music.storeapi.stores.interfaces.EncryptedKeyStoreInterface"
        private const val COOKIE_STORE = "com.apple.android.music.storeapi.stores.interfaces.CookieStoreInterface"
        private const val ACCOUNT_STORE = "com.apple.android.music.storeapi.stores.interfaces.AccountStoreInterface"
        private const val COOKIE = "com.apple.android.music.storeapi.model.Cookie"
        private const val REPOSITORY_HOLDER = "com.apple.android.music.mediaapi.repository.MediaApiRepositoryHolder"
        private const val REPOSITORY_ACCESSOR_PREFIX = "getMediaApiSharedPreferences"

        /** `C.MSG_SET_VOLUME`. */
        private const val MSG_SET_VOLUME = 2
        private const val DEVELOPER_TOKEN_KEY = "jwt"
        private const val MEDIA_USER_COOKIE = "media-user-token"
        private const val LEASE_NANOS = 3_000_000_000L
        private const val WATCHDOG_PERIOD_MS = 400L
        private const val POKE_DELAY_MS = 1500L
        private const val CREDENTIALS_NANOS = 30L * 60 * 1_000_000_000L
        /** A signed-out host is asked again sooner: the user may sign in while it plays. */
        private const val SIGNED_OUT_NANOS = 60L * 1_000_000_000L
    }
}
