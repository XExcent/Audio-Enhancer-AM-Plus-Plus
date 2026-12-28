package com.excent.audioenhancer;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import dev.amenhancer.plugin.api.*;

import java.lang.ref.WeakReference;
import java.lang.reflect.Executable;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One process-local authority for ownership of media AudioTracks across native,
 * system-mixer and plugin-exclusive output. USB transport receipts and physical
 * attachment identity remain the device controller's responsibility.
 *
 * Creation/play/release observation stays installed from plugin load. No PCM
 * hook runs in ordinary native playback unless a revoked ticket still needs its
 * guard. A track created wholly inside one direct handoff can join only that
 * exact grant, through a checked USB session. A previous owner cannot cease
 * blocking a transition just by being paused,
 * stopped, forgotten by GC, or getting a normal void return from a Hook.
 */
final class AudioRouteAuthority implements AutoCloseable {
    enum Mode { NATIVE, SYSTEM_MIXER, EXCLUSIVE }
    private enum Kind { UNDECIDED, PLATFORM, CONTROLLED }
    enum Phase { STABLE, QUIESCING, STARTING, FAILED, CLOSED }

    private static final class Ticket {
        final WeakReference<AudioTrack> track;
        final long generation;
        final Mode mode;
        boolean blocked, released;
        boolean initializedObserved; // monotonic observation across nested construction
        boolean mayOwnPcm;
        boolean lateOwner;
        volatile UsbExclusiveOutput.PendingTrack pending;
        Kind kind = Kind.UNDECIDED;
        // The exact logical ticket also holds the atomic physical-platform
        // reservation when an EXCLUSIVE-generation track passes through.
        UsbAudioDeviceController rawPlatformLease;
        int inFlight;
        Ticket(AudioTrack t, long generation, Mode mode, boolean blocked, boolean mayOwnPcm) {
            this.track = new WeakReference<>(t); this.generation = generation;
            this.mode = mode; this.blocked = blocked; this.mayOwnPcm = mayOwnPcm;
            this.initializedObserved = platformInitialized(t);
        }
        // Revocation protects future operations; it is not a release receipt.
        // In-flight operations and physical reservations keep their ownership
        // independently of the logical grant's eligibility.
        boolean ownsResources() {
            return inFlight != 0 || !released && (mayOwnPcm || rawPlatformLease != null);
        }
    }
    private record Creation(long generation, Mode mode, boolean admissible, boolean pendingDirect) {}

    private final PluginContext runtime;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AudioManager manager;
    private final HookGroup lifetime, gate;
    private final ArrayList<Ticket> tickets = new ArrayList<>();
    // Only populated when the write gate is installed. Native-mode observations
    // have weak references so this feature does not prevent host GC/finalization.
    private final IdentityHashMap<AudioTrack, Ticket> guarded = new IdentityHashMap<>();
    private final ThreadLocal<ArrayDeque<Creation>> creations = ThreadLocal.withInitial(ArrayDeque::new);
    private final AtomicBoolean updatePosted = new AtomicBoolean();
    private final AudioManager.AudioPlaybackCallback playback = new AudioManager.AudioPlaybackCallback() {
        @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) { changed(); }
    };
    private Runnable onChange;
    private volatile UsbExclusiveOutput exclusive;
    private UsbAudioDeviceController physical;
    private Mode actual = Mode.NATIVE, desired = Mode.NATIVE;
    private Phase phase = Phase.STABLE;
    private long generation;
    private int creating, calls;
    private boolean installed, gateInstalled, callbackRegistered, closeRequested;
    private boolean lostObservation;
    private int lateOwners;
    private volatile String platformWait;
    private String failure;

    AudioRouteAuthority(PluginContext runtime) {
        this.runtime = runtime;
        lifetime = new HookGroup(runtime);
        gate = new HookGroup(runtime);
        manager = (AudioManager) runtime.getApplication().getSystemService(Context.AUDIO_SERVICE);
    }

    synchronized void setListener(Runnable next, UsbExclusiveOutput direct,
                                  UsbAudioDeviceController deviceAuthority) {
        onChange = next;
        exclusive = direct;
        physical = deviceAuthority;
    }

    synchronized void install() {
        if (installed) return;
        lifetime.requireInstallAllowed();
        if (closeRequested) throw new IllegalStateException("USB 路由观察器已关闭");
        try {
            PluginHooks hooks = runtime.getHooks();
            PluginObserver create = new PluginObserver() {
                @Override public void before(PluginObservation call) { beginCreation(); }
                @Override public void after(PluginObservation call) {
                    Object made = call.getResult() instanceof AudioTrack ? call.getResult() : call.getReceiver();
                    finishCreation(made instanceof AudioTrack ? (AudioTrack) made : null, call.getThrowable());
                }
            };
            lifetime.add(hooks.observe(AudioTrack.class.getDeclaredConstructor(AudioAttributes.class,
                    android.media.AudioFormat.class, int.class, int.class, int.class),
                    PluginHooks.PRIORITY_HIGHEST, create));
            lifetime.add(hooks.observe(AudioTrack.Builder.class.getDeclaredMethod("build"),
                    PluginHooks.PRIORITY_HIGHEST, create));
            lifetime.add(hooks.intercept(AudioTrack.class.getDeclaredMethod("play"),
                    PluginHooks.PRIORITY_HIGHEST, false, chain -> operate(chain, true)));
            lifetime.add(hooks.intercept(AudioTrack.class.getDeclaredMethod("release"),
                    PluginHooks.PRIORITY_HIGHEST, false, chain -> {
                        AudioTrack track = (AudioTrack) chain.getThisObject();
                        Object result = chain.proceed();
                        if (platformReleased(track)) confirmedRelease(track);
                        return result;
                    }));
            if (manager == null) throw new IllegalStateException("AudioManager unavailable");
            manager.registerAudioPlaybackCallback(playback, main);
            callbackRegistered = true;
            installed = true;
            failure = null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            try { lifetime.close(); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
            installed = false;
            failure = "未能安装连续音轨生命周期监听，USB 接管未启动";
            throw new IllegalStateException(failure, e);
        }
    }

    // Install only while USB mode/transition exists. Normal native audio writes
    // are unhooked. Keep this ahead of converters/direct writes.
    private synchronized void installGate() {
        if (gate.closeUnconfirmed()) throw new IllegalStateException("音轨写入监听卸载未确认，请重启 Apple Music");
        if (gateInstalled) return;
        gate.requireInstallAllowed();
        try {
            PluginHooks hooks = runtime.getHooks();
            // Preserve controls for a new sink constructed while the old one
            // drains, before the exclusive engine's own hooks are installed.
            for (String name : new String[]{"pause", "stop", "flush", "setVolume", "setStereoVolume"}) {
                Class<?>[] params = name.equals("setVolume") ? new Class<?>[]{float.class}
                        : name.equals("setStereoVolume") ? new Class<?>[]{float.class, float.class}
                        : new Class<?>[0];
                gate.add(hooks.intercept(AudioTrack.class.getDeclaredMethod(name, params),
                        PluginHooks.PRIORITY_HIGHEST, false, chain -> {
                            UsbExclusiveOutput.PendingTrack pending;
                            synchronized (AudioRouteAuthority.this) {
                                Ticket t = find((AudioTrack) chain.getThisObject());
                                pending = t != null ? t.pending : null;
                            }
                            if (pending != null && pending.control(name, chain)) return null;
                            return chain.proceed();
                        }));
            }
            gate.add(hooks.intercept(AudioTrack.class.getDeclaredMethod("write", ByteBuffer.class,
                    int.class, int.class), PluginHooks.PRIORITY_HIGHEST, false, c -> operate(c, false)));
            gate.add(hooks.intercept(AudioTrack.class.getDeclaredMethod("write", ByteBuffer.class,
                    int.class, int.class, long.class), PluginHooks.PRIORITY_HIGHEST, false, c -> operate(c, false)));
            for (Class<?> type : new Class<?>[]{byte[].class, short[].class, float[].class}) {
                if (type != float[].class) gate.add(hooks.intercept(
                        AudioTrack.class.getDeclaredMethod("write", type, int.class, int.class),
                        PluginHooks.PRIORITY_HIGHEST, false, c -> operate(c, false)));
                gate.add(hooks.intercept(AudioTrack.class.getDeclaredMethod("write", type, int.class, int.class, int.class),
                        PluginHooks.PRIORITY_HIGHEST, false, c -> operate(c, false)));
            }
            gateInstalled = true;
            for (Ticket ticket : tickets) {
                AudioTrack track = ticket.track.get();
                if (track != null) guarded.put(track, ticket);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            try { gate.close(); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
            // Unknown deregistration can leave an interceptor alive. Preserve
            // ticket ownership and forbid another USB installation; native
            // steady-state operations can still traverse any remaining gate.
            gateInstalled = gate.closeUnconfirmed();
            if (gateInstalled) for (Ticket ticket : tickets) {
                AudioTrack track = ticket.track.get();
                if (track != null) guarded.put(track, ticket);
            }
            throw new IllegalStateException("USB 写入准入监听未能安装", e);
        }
    }

    synchronized long request(Mode target) {
        if (phase == Phase.CLOSED || closeRequested) throw new IllegalStateException("USB 路由已关闭");
        if (phase == Phase.STABLE && target == actual) return generation;
        if (!installed) install();
        // Before revoking admission, ensure writes cannot escape between mode hooks.
        installGate();
        // Native writes before play can fill a stopped AudioTrack, but cannot
        // render without play(). Seal those objects behind the gate. If a
        // play escaped observation, conservatively retain the actual owner.
        if (actual == Mode.NATIVE) for (Ticket t : tickets) {
            AudioTrack track = t.track.get();
            if (t.mode == Mode.NATIVE && !t.mayOwnPcm && !t.blocked && !t.released
                    && track != null && alreadyStarted(track)) t.mayOwnPcm = true;
        }
        if (phase != Phase.STABLE && desired == target && phase != Phase.FAILED) return generation;
        platformWait = null;
        desired = target;
        phase = Phase.QUIESCING;
        failure = null;
        return ++generation;
    }

    synchronized void fail(long token, String message) {
        if (token == generation && phase != Phase.CLOSED) { phase = Phase.FAILED; failure = message; }
    }

    synchronized Mode mode() { return actual; }
    synchronized Mode desired() { return desired; }
    synchronized Phase phase() { return phase; }
    synchronized boolean awaitingLateRelease() { return phase == Phase.STABLE && lateOwners != 0; }
    synchronized long generation() { return generation; }
    synchronized boolean hasUnconfirmedHooks() {
        return gate.closeUnconfirmed() || lifetime.closeUnconfirmed();
    }

    synchronized boolean canPrepare(long token) {
        return token == generation && (phase == Phase.QUIESCING || phase == Phase.STARTING)
                && creating == 0 && calls == 0
                && (desired == Mode.NATIVE && actual == Mode.NATIVE || !hasUnretiredOwners());
    }

    // Once the common gate is installed a never-admitted USB deck needs only
    // its revocation, not a permanent child session. Freeze identities before
    // inspecting the engine so the two monitors are never held together.
    synchronized List<AudioTrack> sealDormantTracks(long token) {
        if (!gateInstalled || generation != token || phase != Phase.QUIESCING) return java.util.Collections.emptyList();
        List<AudioTrack> sealed = new ArrayList<>();
        for (Ticket ticket : tickets) {
            if (ticket.mode != Mode.EXCLUSIVE || ticket.released || ticket.ownsResources()) continue;
            AudioTrack track = ticket.track.get();
            if (track == null) continue;
            ticket.blocked = true;
            sealed.add(track);
        }
        return sealed;
    }

    synchronized boolean beginSetup(long token) {
        if (!canPrepare(token)) return false;
        if (phase == Phase.STARTING) return true;
        // Old preloaded tracks with no possible PCM still get a dormant lease,
        // never a new grant based on their earlier creation. A cancelled enable
        // returning to native may keep genuinely original native owners.
        if (!(desired == Mode.NATIVE && actual == Mode.NATIVE))
            for (Ticket t : tickets) if (!t.mayOwnPcm && !t.released) t.blocked = true;
        phase = Phase.STARTING;
        return true;
    }

    // AudioManager reports device-wide playback. Its public rows have no
    // usable process identity. A valid row alone is not a lease on this app's
    // USB transport. Require a quiet media boundary if local observation was
    // lost. Exact tracks, including late discoveries, still need release.
    boolean platformReady() {
        boolean requireQuiet;
        synchronized (this) {
            requireQuiet = lostObservation || desired == Mode.SYSTEM_MIXER;
        }
        String wait = null;
        try {
            List<AudioPlaybackConfiguration> configs = manager.getActivePlaybackConfigurations();
            if (configs == null) throw new IllegalStateException("Missing playback snapshot");
            for (AudioPlaybackConfiguration config : configs) {
                if (config == null || config.getAudioAttributes() == null) {
                    wait = "系统返回的播放状态不完整，正在自动复查";
                    break;
                }
                int usage = config.getAudioAttributes().getUsage();
                if (requireQuiet && (usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_UNKNOWN)) {
                    wait = "正在等待系统媒体播放停止，请暂停其他播放器";
                    break;
                }
            }
        } catch (RuntimeException | LinkageError error) {
            wait = "无法读取系统播放状态，正在自动复查";
            if (!wait.equals(platformWait)) runtime.log("USB 无法查询系统播放状态", error);
        }
        platformWait = wait;
        return wait == null;
    }

    boolean commit(long token) {
        Mode target;
        synchronized (this) {
            if (!canPrepare(token) || phase != Phase.STARTING) return false;
            target = desired;
        }
        // Never call Binder while holding the gate lock.
        if (target != Mode.NATIVE && !platformReady()) return false;
        synchronized (this) {
            if (!canPrepare(token) || phase != Phase.STARTING || desired != target) return false;
            actual = target;
            if (target == Mode.EXCLUSIVE) for (Ticket t : tickets) {
                if (t.pending != null && t.generation == token && !t.ownsResources() && !t.released)
                    t.blocked = false;
            }
            phase = Phase.STABLE;
            failure = null;
            if (target != Mode.NATIVE) lostObservation = false;
            platformWait = null;
            detachGateIfIdle();
            return true;
        }
    }

    private boolean hasUnretiredOwners() {
        // Do not drop a lost native reference as a release receipt. The active
        // playback check in commit plus gating of future unknown operations is
        // the independent proof required for a mode that claims USB.
        for (int i = tickets.size() - 1; i >= 0; i--) {
            Ticket t = tickets.get(i);
            if (t.track.get() == null && t.inFlight == 0) {
                // Never discard a physical lease just because a weak Java
                // reference disappeared. Native-only lost observations have
                // the independent platform-idle + admission gate boundary.
                if (t.rawPlatformLease != null) return true;
                if (t.ownsResources()) lostObservation = true;
                tickets.remove(i);
            } else if (t.ownsResources()) return true;
        }
        return false;
    }

    synchronized String notice() {
        if (failure != null) return failure;
        if (awaitingLateRelease()) return "发现启动前的旧音轨，正在自动复查释放状态";
        if (phase == Phase.STABLE) return null;
        if (phase == Phase.CLOSED) return "USB 路由已关闭";
        if (creating != 0) return "等待播放器完成音轨创建，正在自动复查";
        if (calls != 0) return "等待播放器完成音频写入，正在自动复查";
        for (Ticket t : tickets) {
            if (t.ownsResources()) return "Apple Music 仍持有旧音轨，正在自动复查。可停止播放后重新选歌";
        }
        if (platformWait != null) return platformWait;
        return "正在切换音频输出";
    }

    synchronized void beginCreation() {
        creating++;
        boolean pending = desired == Mode.EXCLUSIVE && exclusive != null && !closeRequested
                && (phase == Phase.QUIESCING || phase == Phase.STARTING);
        creations.get().push(new Creation(generation, pending ? Mode.EXCLUSIVE : actual,
                phase == Phase.STABLE && (!closeRequested || actual == Mode.NATIVE), pending));
    }

    void finishCreation(AudioTrack track, Throwable error) {
        boolean media = error == null && isMedia(track);
        synchronized (this) {
            ArrayDeque<Creation> list = creations.get();
            Creation creation = list.poll();
            if (list.isEmpty()) creations.remove();
            if (creation == null) return;
            creating--;
            if (media && !platformReleased(track)) {
                boolean eligible = creation.admissible() && creation.generation() == generation
                        && phase == Phase.STABLE && (!closeRequested || actual == Mode.NATIVE);
                boolean pending = creation.pendingDirect() && creation.generation() == generation
                        && desired == Mode.EXCLUSIVE && !closeRequested;
                Ticket existing = find(track);
                if (existing == null) {
                    if (!gateInstalled) {
                        tickets.removeIf(t -> {
                            if (t.track.get() != null) return false;
                            if (t.rawPlatformLease != null || t.inFlight != 0) return false;
                            if (t.ownsResources()) lostObservation = true;
                            return true;
                        });
                    }
                    // A newly constructed track has no playback authority until
                    // play (or an observed write). Never reopen its old buffer
                    // under a later USB generation.
                    Ticket ticket = new Ticket(track, creation.generation(), creation.mode(), !eligible,
                            eligible && creation.mode() == Mode.NATIVE && alreadyStarted(track));
                    if (pending && ticket.initializedObserved && !alreadyStarted(track))
                        ticket.pending = new UsbExclusiveOutput.PendingTrack();
                    if (creation.mode() == Mode.NATIVE) ticket.kind = Kind.PLATFORM;
                    tickets.add(ticket);
                    if (gateInstalled) guarded.put(track, ticket);
                } else {
                    existing.initializedObserved |= platformInitialized(track);
                    // Outer Builder observation may finish after a mode change,
                    // but it refers to the nested constructor's exact ticket.
                    // Revoke admission only; never overwrite owner/in-flight/
                    // release facts (including an already reserved raw lease).
                    if (!eligible) {
                        existing.blocked = true;
                        if (!pending || existing.generation != creation.generation()) existing.pending = null;
                    }
                }
            }
            detachGateIfIdle();
        }
        changed();
    }

    private Ticket find(AudioTrack track) {
        if (gateInstalled) {
            Ticket t = guarded.get(track);
            if (t != null) return t;
        }
        for (Ticket t : tickets) if (t.track.get() == track) return t;
        return null;
    }

    static boolean platformInitialized(AudioTrack track) {
        if (track == null) return false;
        try {
            int state = track.getState();
            return state == AudioTrack.STATE_INITIALIZED || state == AudioTrack.STATE_NO_STATIC_DATA;
        } catch (RuntimeException | LinkageError unavailable) { return false; }
    }

    private static boolean isMedia(AudioTrack track) {
        if (track == null) return false;
        try { return track.getAudioAttributes().getUsage() == AudioAttributes.USAGE_MEDIA; }
        catch (RuntimeException | LinkageError error) { return true; } // unknown must not fail open
    }

    private static boolean alreadyStarted(AudioTrack track) {
        try { return track.getPlayState() != AudioTrack.PLAYSTATE_STOPPED; }
        catch (RuntimeException | LinkageError unavailable) { return true; }
    }

    static boolean platformReleased(AudioTrack track) {
        if (track == null) return false;
        try { return track.getState() == AudioTrack.STATE_UNINITIALIZED; }
        catch (RuntimeException | LinkageError unavailable) { return false; }
    }

    // Shared concrete release receipt for the two engines. Called only *after*
    // the downstream release path; it needn't have executed the actual method.
    static boolean flushReceipt(int beforeHead, int afterHead, boolean emptyBefore,
                                int beforeState, int afterState, boolean initialized) {
        if (!initialized || beforeState != afterState
                || (beforeState != AudioTrack.PLAYSTATE_PAUSED && beforeState != AudioTrack.PLAYSTATE_STOPPED))
            return false;
        return emptyBefore || beforeHead != 0 && afterHead == 0;
    }

    /** Non-null ticket reserves an operation; null means bypass (non-media); DENIED is explicit. */
    private static final Ticket DENIED = new Ticket(null, -1, Mode.NATIVE, true, false);
    private static final Ticket LATE_OWNER = new Ticket(null, -1, Mode.NATIVE, true, false);

    private Ticket enter(AudioTrack track, boolean play) {
        // Resolve managed ownership before authority lock (child maps have own locks).
        boolean managed;
        UsbExclusiveOutput direct = exclusive;
        try { managed = direct != null && direct.managesTrack(track); }
        catch (RuntimeException | LinkageError error) { return DENIED; }
        synchronized (this) {
            Ticket ticket = find(track);
            if (ticket == null) {
                if (!isMedia(track)) return null;
                // Unknown pre-load AudioTrack can be observed as a normal route
                // only while normal native output is actually stable. Else deny
                // its future writes/play; never pretend it belongs to a new grant.
                boolean canObserve = phase == Phase.STABLE && actual == Mode.NATIVE;
                // An invalid play after release must keep the platform's native
                // error semantics, without manufacturing a new owner. Check
                // again below in case release raced the state observation.
                if (platformReleased(track)) return canObserve ? null : DENIED;
                // A pre-install track seen playing is concrete local evidence,
                // unlike the anonymous device list. Block it and retain its
                // ownership until the exact release is observed.
                boolean priorOwner = canObserve || alreadyStarted(track);
                ticket = new Ticket(track, generation, Mode.NATIVE, !canObserve, priorOwner);
                if (!ticket.initializedObserved && platformReleased(track)) return canObserve ? null : DENIED;
                ticket.kind = Kind.PLATFORM;
                tickets.add(ticket);
                if (gateInstalled) guarded.put(track, ticket);
                if (priorOwner && !canObserve && phase == Phase.STABLE) {
                    ticket.lateOwner = true;
                    lateOwners++;
                    return LATE_OWNER;
                }
            }
            if (ticket.blocked || ticket.released || phase == Phase.CLOSED) {
                if (play && ticket.pending != null && ticket.generation == generation && !ticket.released
                        && (phase == Phase.QUIESCING || phase == Phase.STARTING))
                    ticket.pending.play = true;
                return DENIED;
            }
            // Quiescing may finish a *previously owned* route, never admit
            // a dormant preloaded USB ticket for the first time. Otherwise it
            // starts a new owner while retirement is already pending.
            if (phase != Phase.STABLE && (!ticket.mayOwnPcm || ticket.generation >= generation)) return DENIED;
            if (ticket.mode == Mode.EXCLUSIVE) {
                if (ticket.pending != null && (ticket.inFlight != 0 || generation != ticket.generation))
                    return DENIED;
                Kind next = managed || ticket.pending != null ? Kind.CONTROLLED : Kind.PLATFORM;
                if (ticket.kind != Kind.UNDECIDED && ticket.kind != next) return DENIED;
                for (Ticket other : tickets) {
                    if (other == ticket || !other.ownsResources()) continue;
                    if (other.kind != Kind.UNDECIDED && other.kind != next) return DENIED;
                }
                if (next == Kind.PLATFORM && ticket.rawPlatformLease == null) {
                    // Lock order: route ticket -> physical ownership. No native
                    // allocation/open, callback or Binder under this operation.
                    // Native/parked/closing/unsafe ownership and this raw
                    // platform reservation are mutually exclusive under the
                    // same stateLock that reserves every direct lease.
                    if (physical == null || !physical.reserveRawPlatform(ticket)) return DENIED;
                    ticket.rawPlatformLease = physical;
                }
                ticket.kind = next;
            } else ticket.kind = Kind.PLATFORM;
            // The grant belongs to this ticket, never to its contents or name.
            if (ticket.pending == null) ticket.mayOwnPcm = true;
            ticket.inFlight++;
            calls++;
            return ticket;
        }
    }

    private Object operate(PluginChain chain, boolean play) throws Throwable {
        AudioTrack track = (AudioTrack) chain.getThisObject();
        Ticket ticket = enter(track, play);
        if (ticket == LATE_OWNER || ticket == DENIED) {
            if (ticket == LATE_OWNER) changed();
            if (play) return null;
            return AudioTrack.ERROR_DEAD_OBJECT;
        }
        if (ticket == null) return chain.proceed();
        try {
            UsbExclusiveOutput.PendingTrack pending = ticket.pending;
            if (pending != null) {
                // Reserve the operation first, then enter the child without
                // holding the authority lock. Never fall through to Android
                // if the original format or current DAC cannot be confirmed.
                UsbExclusiveOutput direct = exclusive;
                boolean attached = direct != null && direct.attachPendingTrack(track, pending);
                synchronized (this) {
                    if (!attached || ticket.pending != pending || ticket.released || ticket.blocked
                            || phase != Phase.STABLE || generation != ticket.generation) {
                        if (play) return null;
                        return AudioTrack.ERROR_DEAD_OBJECT;
                    }
                    ticket.pending = null;
                    ticket.mayOwnPcm = true;
                }
            }
            return chain.proceed();
        }
        finally {
            boolean wake;
            synchronized (this) {
                ticket.inFlight--; calls--;
                if (ticket.inFlight == 0 && ticket.released) remove(ticket);
                wake = phase != Phase.STABLE && calls == 0;
                if (wake || closeRequested) detachGateIfIdle();
            }
            if (wake) changed();
        }
    }

    void confirmedRelease(AudioTrack track) {
        boolean late;
        synchronized (this) {
            if (!platformReleased(track)) return;
            Ticket ticket = find(track);
            if (ticket == null || !ticket.initializedObserved) return;
            late = ticket.lateOwner;
            ticket.released = true;
            if (ticket.inFlight == 0) remove(ticket);
            detachGateIfIdle();
        }
        changed(late);
    }

    // An earlier Hook may have intercepted before our observer was entered.
    // At actual transition events, re-read exact track state; only an observed
    // initialized object now UNINITIALIZED with no operation outstanding is a
    // recovered receipt. Do not scan from ordinary native writes.
    synchronized void reconcileReleased() {
        for (int i = tickets.size() - 1; i >= 0; i--) {
            Ticket t = tickets.get(i);
            AudioTrack track = t.track.get();
            if (t.initializedObserved && t.inFlight == 0 && platformReleased(track)) {
                t.released = true;
                remove(t);
            }
        }
        detachGateIfIdle();
    }

    synchronized void restoreNativeAfterFailedSetup(long token) {
        if (token == generation && phase == Phase.FAILED && (actual == Mode.NATIVE
                || creating == 0 && calls == 0 && !hasUnretiredOwners())) {
            actual = Mode.NATIVE;
            phase = Phase.STABLE;
            detachGateIfIdle();
        }
    }

    private void remove(Ticket ticket) {
        if (ticket.lateOwner) lateOwners--;
        if (ticket.rawPlatformLease != null) {
            // Only called when the initialized platform track has a verified
            // release AND its in-flight play/write reservations have completed.
            ticket.rawPlatformLease.releaseRawPlatform(ticket);
            ticket.rawPlatformLease = null;
        }
        tickets.remove(ticket);
        AudioTrack t = ticket.track.get();
        if (t != null) guarded.remove(t);
    }

    private void detachGateIfIdle() {
        if (gateInstalled && phase == Phase.STABLE && actual == Mode.NATIVE && calls == 0 && creating == 0) {
            boolean remaining = false;
            for (int i = tickets.size() - 1; i >= 0; i--) {
                Ticket t = tickets.get(i);
                if (t.blocked && (!t.released || t.ownsResources())) {
                    if (!t.ownsResources()) {
                        // A dormant/revoked ticket never admitted play or PCM.
                        // Keep it identifiable while live, but do not itself
                        // prevent an abandoned host object from finalizing.
                        AudioTrack track = t.track.get();
                        if (track == null) { tickets.remove(i); continue; }
                        guarded.remove(track);
                    }
                    remaining = true;
                }
            }
            if (remaining) return;
            if (gate.closeUnconfirmed()) {
                failure = "USB 写入监听卸载未确认，请重启 Apple Music";
                return; // never retry an unconfirmed deregistration
            }
            try { gate.close(); }
            catch (RuntimeException error) {
                failure = "USB 写入监听卸载未确认，请重启 Apple Music";
                runtime.log("USB write guard cleanup failed", error);
                return;
            }
            gateInstalled = false;
            guarded.clear();
        }
        if (closeRequested && phase == Phase.STABLE && actual == Mode.NATIVE && !gateInstalled) finishClose();
    }

    private void changed() { changed(false); }

    private void changed(boolean refreshStatus) {
        Runnable cb;
        synchronized (this) {
            cb = phase == Phase.CLOSED || phase == Phase.STABLE && lateOwners == 0 && !refreshStatus
                    ? null : onChange;
        }
        if (cb == null || !updatePosted.compareAndSet(false, true)) return;
        main.post(() -> {
            updatePosted.set(false);
            Runnable current;
            synchronized (AudioRouteAuthority.this) { current = onChange; }
            if (current != null) current.run();
        });
    }

    private void finishClose() {
        if (gate.closeUnconfirmed() || lifetime.closeUnconfirmed()) {
            failure = "USB 生命周期监听卸载未确认，请重启 Apple Music";
            return;
        }
        if (callbackRegistered) {
            callbackRegistered = false;
            try { manager.unregisterAudioPlaybackCallback(playback); }
            catch (RuntimeException | LinkageError e) { runtime.log("USB playback callback cleanup failed", e); }
        }
        try { lifetime.close(); }
        catch (RuntimeException e) {
            // Remaining native play hooks must continue as normal native, not
            // observe CLOSED and erroneously suppress further play. No USB
            // installation can occur after closeRequested.
            failure = "USB 生命周期监听卸载未确认，请重启 Apple Music";
            runtime.log("USB lifetime cleanup failed", e);
            return;
        }
        phase = Phase.CLOSED;
        installed = false;
        tickets.clear();
        guarded.clear();
        main.removeCallbacksAndMessages(null);
    }

    @Override public synchronized void close() {
        closeRequested = true;
        detachGateIfIdle(); // never erase revoked live owners during an unresolved transition
    }
}
