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
import java.util.function.Predicate;

/**
 * One process-local authority for ownership of media AudioTracks across native,
 * system-mixer and plugin-exclusive output. USB transport receipts and physical
 * attachment identity remain the device controller's responsibility.
 *
 * Creation/play/release observation stays installed from plugin load. No PCM
 * hook runs in ordinary native playback unless a revoked ticket still needs its
 * guard. Transition-created tracks never inherit an earlier or a later grant.
 * An observed old track cannot cease blocking a transition just by being paused,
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
    private record Creation(long generation, Mode mode, boolean admissible) {}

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
    private volatile Predicate<AudioTrack> controlled = t -> false;
    private UsbAudioDeviceController physical;
    private Mode actual = Mode.NATIVE, desired = Mode.NATIVE;
    private Phase phase = Phase.STABLE;
    private long generation;
    private int creating, calls;
    private boolean installed, gateInstalled, callbackRegistered, closeRequested;
    private boolean lostObservation;
    private String failure;

    AudioRouteAuthority(PluginContext runtime) {
        this.runtime = runtime;
        lifetime = new HookGroup(runtime);
        gate = new HookGroup(runtime);
        manager = (AudioManager) runtime.getApplication().getSystemService(Context.AUDIO_SERVICE);
    }

    synchronized void setListener(Runnable next, Predicate<AudioTrack> managedTrack,
                                  UsbAudioDeviceController deviceAuthority) {
        onChange = next;
        controlled = managedTrack == null ? t -> false : managedTrack;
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
        if (phase != Phase.STABLE && desired == target && phase != Phase.FAILED) return generation;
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
    synchronized long generation() { return generation; }
    synchronized boolean hasUnconfirmedHooks() {
        return gate.closeUnconfirmed() || lifetime.closeUnconfirmed();
    }

    synchronized boolean canPrepare(long token) {
        return token == generation && (phase == Phase.QUIESCING || phase == Phase.STARTING)
                && creating == 0 && calls == 0
                && (desired == Mode.NATIVE && actual == Mode.NATIVE || !hasUnretiredOwners());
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

    // In addition to exact observed track receipts, consult Android actual active
    // playback at a grant boundary. This covers a track created before plugin load,
    // not as a DAC identity or the sole proof of safe release. All later play/write
    // on an unknown track are blocked; callbacks wake a waiting transition.
    boolean platformIdle() {
        try {
            if (manager == null) return false;
            List<AudioPlaybackConfiguration> configs = manager.getActivePlaybackConfigurations();
            return configs != null && configs.isEmpty();
        } catch (RuntimeException | LinkageError error) {
            runtime.log("USB 无法确认原生播放已静止", error);
            return false;
        }
    }

    boolean commit(long token) {
        Mode target;
        synchronized (this) {
            if (!canPrepare(token) || phase != Phase.STARTING) return false;
            target = desired;
        }
        // Never call Binder while holding the gate lock.
        if (target != Mode.NATIVE && !platformIdle()) return false;
        synchronized (this) {
            if (!canPrepare(token) || phase != Phase.STARTING || desired != target) return false;
            actual = target;
            phase = Phase.STABLE;
            failure = null;
            lostObservation = false; // public idle + closed admission, not GC alone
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
        if (phase == Phase.STABLE) return null;
        if (phase == Phase.CLOSED) return "USB 路由已关闭";
        if (lostObservation) return "早期音轨生命周期不完整，等待原生输出静止；请停止播放后重新播放或重启 Apple Music";
        return "正在等待旧音轨确认释放；若未切换，请停止播放并重新播放或重启 Apple Music";
    }

    synchronized void beginCreation() {
        creating++;
        creations.get().push(new Creation(generation, actual, phase == Phase.STABLE
                && (!closeRequested || actual == Mode.NATIVE)));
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
                    Ticket ticket = new Ticket(track, creation.generation(), creation.mode(), !eligible,
                            eligible && creation.mode() == Mode.NATIVE);
                    if (creation.mode() == Mode.NATIVE) ticket.kind = Kind.PLATFORM;
                    tickets.add(ticket);
                    if (gateInstalled) guarded.put(track, ticket);
                } else {
                    existing.initializedObserved |= platformInitialized(track);
                    // Outer Builder observation may finish after a mode change,
                    // but it refers to the nested constructor's exact ticket.
                    // Revoke admission only; never overwrite owner/in-flight/
                    // release facts (including an already reserved raw lease).
                    if (!eligible) existing.blocked = true;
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

    private Ticket enter(AudioTrack track) {
        // Resolve managed ownership before authority lock (child maps have own locks).
        boolean managed;
        try { managed = controlled.test(track); } catch (RuntimeException | LinkageError error) { managed = false; }
        synchronized (this) {
            Ticket ticket = find(track);
            if (ticket == null) {
                if (!isMedia(track)) return null;
                // Unknown pre-load AudioTrack can be observed as a normal route
                // only while normal native output is actually stable. Else deny
                // its future writes/play; never pretend it belongs to a new grant.
                boolean canObserve = phase == Phase.STABLE && actual == Mode.NATIVE;
                ticket = new Ticket(track, generation, Mode.NATIVE, !canObserve, canObserve);
                ticket.kind = Kind.PLATFORM;
                tickets.add(ticket);
                if (gateInstalled) guarded.put(track, ticket);
            }
            if (ticket.blocked || ticket.released || phase == Phase.CLOSED) return DENIED;
            // Quiescing may finish a *previously owned* route, never admit
            // a dormant preloaded USB ticket for the first time. Otherwise it
            // starts a new owner while retirement is already pending.
            if (phase != Phase.STABLE && (!ticket.mayOwnPcm || ticket.generation >= generation)) return DENIED;
            if (ticket.mode == Mode.EXCLUSIVE) {
                Kind next = managed ? Kind.CONTROLLED : Kind.PLATFORM;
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
            ticket.mayOwnPcm = true;
            ticket.inFlight++;
            calls++;
            return ticket;
        }
    }

    private Object operate(PluginChain chain, boolean play) throws Throwable {
        AudioTrack track = (AudioTrack) chain.getThisObject();
        Ticket ticket = enter(track);
        if (ticket == DENIED) {
            if (play) return null;
            return AudioTrack.ERROR_DEAD_OBJECT;
        }
        if (ticket == null) return chain.proceed();
        try { return chain.proceed(); }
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
        synchronized (this) {
            if (!platformReleased(track)) return;
            Ticket ticket = find(track);
            if (ticket == null || !ticket.initializedObserved) return;
            ticket.released = true;
            if (ticket.inFlight == 0) remove(ticket);
            detachGateIfIdle();
        }
        changed();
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

    private void changed() {
        Runnable cb;
        synchronized (this) {
            cb = phase == Phase.STABLE || phase == Phase.CLOSED ? null : onChange;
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
