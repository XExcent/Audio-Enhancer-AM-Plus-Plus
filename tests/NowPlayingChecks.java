package com.excent.audioenhancer;

import android.os.Handler;
import android.os.Looper;
import com.excent.audioenhancer.atmos.IndependentPlayback;
import dev.amenhancer.plugin.api.*;
import java.lang.reflect.Executable;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import kotlin.Unit;

/** Exercise the actual 1629 hook callbacks with an in-memory controller and a synchronous handler. */
public final class NowPlayingChecks {
    public interface Player {
        int getPlaybackState();
        long getDuration();
        long getCurrentPosition();
        float getVolume();
        boolean canSeek();
        void pause();
        void seekToPosition(long ms);
    }
    public static class Clock {
        public long getCurrentPositionExact() { return 7L; }
    }
    public static class Original implements Player {
        final Clock player = new Clock();
        // ExoMediaPlayer.addListener (:951): the controller registers here through ForwardingMediaPlayer.addListener (:592).
        final java.util.Set<Object> listeners = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        boolean seekable = true;
        int state = 1, pauses;
        long position = 2000, lastSeek = -1, length = 150000L;
        public int getPlaybackState() { return state; }
        public long getDuration() { return length; }
        public long getCurrentPosition() { return position; }
        public float getVolume() { return 0.6f; }
        public boolean canSeek() { return seekable; }
        public void pause() { state = 2; pauses++; }
        public void seekToPosition(long ms) { position = lastSeek = ms; }
    }
    public static class Song {
        public String getTitle() { return "Local recording"; }
        public int getType() { return 1; }
    }
    public static class Item {
        long id = 56;
        public long getPlaybackQueueId() { return id; }
        public Song getItem() { return new Song(); }
    }
    public static class Forward extends Original {
        final Original media2Player = new Original();
        final AtomicBoolean media3Active = new AtomicBoolean();
        final Item item = new Item();
        public Item getCurrentItem() { return item; }
        public int getPlaybackState() { return media2Player.state; }
        public void play() {}
        public void pause() {}
        public void seekToPosition(long position) {}
        public void setVolume(float level) {}
        public void changePlaybackIndexBy(int delta) {}
        public void setPlaybackIndex(int index) {}
        public boolean setPlaybackIndexFromQueueId(long id) { return true; }
        public void onMedia2CurrentItemChanged(long id) {}
        public void stop() {}
        public void release() {}
        public void prepare() {}
        private void beginHandoff(long id) {}
    }
    public static class Owner {
        final Forward player = new Forward();
        final Handler controllerHandler = new Handler(Looper.getMainLooper());
        { player.media2Player.listeners.add(this); }
        int plays, pauses, changes, updates;
        public long getCurrentPosition() { return -1; }
        public long getDuration() { return 0; }
        public Item getCurrentItem() { return player.item; }
        public long getBufferedPosition() { return 0; }
        public float getPlaybackRate() { return 0; }
        public int getPlaybackState() { return 0; }
        public boolean canSeek() { return false; }
        public boolean isBuffering() { return true; }
        public void play() { plays++; }
        public void pause() { pauses++; }
        public void seekToPosition(long ms) {}
        public void onPlaybackStateChanged(Player p, int from, int to) { changes++; }
        public void onPlaybackStateUpdated(Player p) { updates++; }
    }
    static final class Registry implements PluginHooks {
        final Map<Executable,PluginHook> hooks = new HashMap<>();
        public PluginRegistration hook(Executable target, boolean exclusive, PluginHook hook) {
            if (hooks.put(target, hook) != null) throw new AssertionError("duplicate hook " + target);
            return () -> hooks.remove(target);
        }
        public PluginRegistration observe(Executable method, PluginObserver observer) { throw new AssertionError(); }
        PluginCall call(Object owner, String method, Object... args) throws Exception {
            var target = hooks.keySet().stream().filter(m -> m.getName().equals(method)
                    && m.getDeclaringClass() == owner.getClass()).findFirst().orElseThrow();
            var call = new PluginCall(target, owner, args, null, null);
            hooks.get(target).before(call);
            return call;
        }
    }
    static int checks;
    static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }
    static void rejects(Runnable action) {
        try { action.run(); } catch (IllegalStateException expected) { checks++; return; }
        throw new AssertionError("unsafe handoff was not rejected");
    }
    /** The test-only Handler shim can hold or refuse posted work; tests compile against the real class. */
    static void shim(String field, boolean value) throws Exception {
        android.os.Handler.class.getField(field).setBoolean(null, value);
    }

    static int drain() throws Exception {
        return (Integer) android.os.Handler.class.getMethod("drain").invoke(null);
    }

    static ClassLoader hostLoader() {
        return new ClassLoader(NowPlayingChecks.class.getClassLoader()) {
            @Override public Class<?> loadClass(String name) throws ClassNotFoundException {
                return switch(name.substring(name.lastIndexOf('.')+1)) {
                    case "LocalMediaPlayerController" -> Owner.class;
                    case "ForwardingMediaPlayer" -> Forward.class;
                    case "MediaPlayer" -> Player.class;
                    case "ExoMediaPlayer" -> Original.class;
                    case "PlayerQueueItem" -> Item.class;
                    case "PlayerMediaItem" -> Song.class;
                    default -> super.loadClass(name);
                };
            }
        };
    }

    public static void main(String[] args) throws Exception {
        var loader = hostLoader();
        var hooks = new Registry();
        var owner = new Owner();
        var f = owner.player;
        var original = f.media2Player;
        var cancelled = new AtomicBoolean();
        var player = new IndependentPlayback(cancelled, progress -> {});
        var stops = new AtomicInteger();
        float[] volume = {0};
        kotlin.jvm.functions.Function1<Float,Unit> gain = n -> { volume[0]=n; return Unit.INSTANCE; };
        try (var link = new NowPlayingBridge(hooks,loader)) {
            link.install();
            rejects(link::capture);
            check(!hooks.call(owner,"getCurrentPosition").isOutcomeChanged(), "no changes before binding");
            var song = link.capture();
            check(song.getQueueId() == 56 && song.getTitle().equals("Local recording"), "queue identity");
            Runnable bind = () -> link.bind(song, 150000L, player, cancelled, stops::incrementAndGet, gain);
            f.media3Active.set(true); rejects(bind); f.media3Active.set(false);
            f.item.id++; rejects(bind); f.item.id--;
            rejects(() -> link.bind(song, 120000L, player, cancelled, stops::incrementAndGet, gain));
            cancelled.set(true); rejects(bind); cancelled.set(false);
            check(original.pauses == 0, "unsupported/changed/cancelled item leaves original running");
            bind.run();
            check(original.pauses == 1 && volume[0] == 0.6f, "native suspension with original gain");
            check(hooks.call(owner,"onPlaybackStateChanged",original,1,2).isOutcomeChanged(), "underlying pause ignored");
            check(!hooks.call(owner,"onPlaybackStateChanged",f,1,2).isOutcomeChanged(), "local state notification passes");
            check(hooks.call(owner,"getCurrentPosition").getResult().equals(2000L), "handoff position");
            check(hooks.call(owner,"getPlaybackState").getResult().equals(1), "playing state");
            check(hooks.call(owner,"getDuration").getResult().equals(150000L), "duration");
            check(hooks.call(f,"pause").isOutcomeChanged() && owner.changes == 1, "pause consumed once");
            hooks.call(f,"pause");
            check(owner.changes == 1 && hooks.call(owner,"getPlaybackRate").getResult().equals(0f), "idempotent pause");
            check(hooks.call(f,"seekToPosition", 32000L).isOutcomeChanged(), "native scrub");
            check(hooks.call(original.player,"getCurrentPositionExact").getResult().equals(32000000L), "lyric time in us");
            check(!hooks.call(new Clock(),"getCurrentPositionExact").isOutcomeChanged(), "unrelated clock untouched");
            check(!hooks.call(new Owner(),"getPlaybackState").isOutcomeChanged(), "unrelated controller untouched");
            hooks.call(owner,"getPlaybackState");
            hooks.call(f,"setVolume",0.25f);
            check(volume[0] == 0.25f, "volume forwarded");
            link.finish(player, false, false);
            check(original.lastSeek == 32000 && owner.plays == 0 && owner.pauses == 1, "return paused");
            check(!hooks.call(owner,"getCurrentPosition").isOutcomeChanged(), "native position restored");
            bind.run();
            hooks.call(f,"play");
            check(hooks.call(f,"getPlaybackState").getResult().equals(1), "focus path sees playing");
            hooks.call(f,"seekToPosition", 40000L);
            link.finish(player, false, false);
            check(original.lastSeek == 40000 && owner.plays == 1, "resume from local playhead");
            bind.run();
            hooks.call(f,"play");
            link.finish(player, true, false);
            check(original.lastSeek == 150000 && owner.plays == 2, "native end of window");
            original.position=1000;
            bind.run();
            hooks.call(f,"play");
            link.finish(player, false, true);
            check(owner.plays == 2 && owner.pauses == 2, "route loss cannot restart audio");
            bind.run();
            check(!hooks.call(f,"changePlaybackIndexBy",1).isOutcomeChanged(), "native skip is not swallowed");
            check(stops.get() == 1, "skip stops only this binding");
            original.lastSeek = -1;
            link.finish(player,false,false);
            check(original.lastSeek == -1, "late finish never seeks new item");
            bind.run();
            f.item.id++;
            hooks.call(f,"onMedia2CurrentItemChanged",f.item.id);
            check(stops.get() == 2, "foreign queue item invalidates binding");
            check(!hooks.call(f,"play").isOutcomeChanged(), "native play restored");
            f.item.id--;
            bind.run();
            hooks.call(owner,"onPlaybackStateChanged",original,2,1);
            check(stops.get() == 3, "unexpected original restart releases local file");

            // ---- the online takeover: the controller is found from the original player itself
            var take = new IndependentPlayback(new AtomicBoolean(), progress -> {});
            check(link.locate(new Original()) == null, "a player nothing plays through has no controller");
            var stranger = new Owner();
            original.listeners.add(stranger);
            var current = link.locate(original);
            original.listeners.remove(stranger);
            check(song != null && current.getController() == owner && current.getPlayer() == f && current.getQueueId() == 56
                    && "Local recording".equals(current.getTitle()),
                "the controller is found among the listeners of the player: only the one forwarding to it");
            // Whether the stream covers the host is answered on the player, once its position is known.
            var denied = new java.util.concurrent.atomic.AtomicReference<Object>();
            // Pausing for the engine leaves the fake paused; the real host plays again after a hand-back.
            boolean[] hostPaused = {false};
            Runnable takeOver = () -> {
                original.state = hostPaused[0] ? 2 : 1;
                try {
                    link.bindTakeover(current, original, at -> denied.get() == null, take, cancelled, stops::incrementAndGet, gain);
                } catch (PositionNotReceived refused) { denied.set(refused); }
            };
            original.position = 2000;
            int pauses0 = original.pauses, plays0 = owner.plays, hostPauses0 = owner.pauses, updates0 = owner.updates;
            denied.set(Boolean.TRUE);
            takeOver.run();
            check(denied.get() instanceof PositionNotReceived && original.pauses == pauses0
                    && !hooks.call(owner,"getCurrentPosition").isOutcomeChanged(), "a stream short of the host position leaves the host untouched");
            denied.set(null);
            original.seekable = false;
            rejects(takeOver);
            check(original.pauses == pauses0, "an item the host cannot seek is refused untouched");
            original.seekable = true;
            takeOver.run();
            check(original.pauses == pauses0 + 1 && hooks.call(owner,"getDuration").getResult().equals(150000L)
                    && hooks.call(owner,"getCurrentPosition").getResult().equals(2000L),
                "the host is paused once the stream covers its position; the page keeps the song's own length");
            check(link.lengthOf(take) == 150000L && link.lengthOf(new IndependentPlayback(new AtomicBoolean(), progress -> {})) == -1L,
                "the host's own length of the item is known for the engine that is bound, and for no other");
            hooks.call(f,"setVolume",0.15f);
            check(volume[0] == 0.15f, "the page volume reaches the engine");
            hooks.call(f,"seekToPosition", 60000L);
            check(hooks.call(owner,"getCurrentPosition").getResult().equals(60000L) && owner.updates > updates0, "the native page scrubs the engine");
            link.finishLater(take, false, false);
            check(original.lastSeek == 60000 && owner.plays == plays0 + 1 && owner.pauses == hostPauses0,
                "a step back returns the host where the page last asked, playing on");
            link.finishLater(take, false, false);
            link.finish(take, true, false);
            check(original.lastSeek == 60000 && owner.plays == plays0 + 1 && !hooks.call(owner,"getCurrentPosition").isOutcomeChanged(),
                "and only once, whoever comes second");
            check(link.lengthOf(take) == -1L, "and nothing is known of a binding that was released");

            hostPaused[0] = true;
            takeOver.run();
            check(original.pauses == pauses0 + 1 && hooks.call(owner,"getPlaybackState").getResult().equals(2)
                    && hooks.call(owner,"getPlaybackRate").getResult().equals(0f), "a host that was paused is taken over paused");
            link.finishLater(take, false, false);
            check(owner.pauses == hostPauses0 + 1 && owner.plays == plays0 + 1, "and is left paused where the engine was");
            hostPaused[0] = false;

            takeOver.run();
            hooks.call(f,"seekToPosition", 70000L);
            link.finish(take, true, false);
            check(original.lastSeek == 70000 && owner.plays == plays0 + 2, "audio that ends short of the item leaves the rest to the host");
            takeOver.run();
            hooks.call(f,"seekToPosition", 149500L);
            link.finish(take, true, false);
            check(original.lastSeek == 150000 && owner.plays == plays0 + 3, "audio that ends with the item lets the host end it");

            original.position = 2000;
            original.lastSeek = -1;
            int stops0 = stops.get();
            takeOver.run();
            check(!hooks.call(f,"changePlaybackIndexBy",1).isOutcomeChanged() && stops.get() == stops0 + 1 && original.lastSeek == -1,
                "a skip the host performs itself drops the takeover without touching the old item");
            link.finishLater(take, false, false);
            check(original.lastSeek == -1 && owner.plays == plays0 + 4, "nothing is handed back for a binding the host dropped");

            // A caller that must not block queues the hand-back; it runs once the player gets to it.
            original.position = 3000;
            takeOver.run();
            shim("inline", false);
            try {
                hooks.call(f,"seekToPosition", 45000L);
                long started = System.nanoTime();
                link.finishLater(take, false, false);
                check(System.nanoTime() - started < 500_000_000L && original.lastSeek == -1, "the controller does not wait for the player's handler");
                check(drain() == 1 && original.lastSeek == 45000 && owner.plays == plays0 + 5, "the hand-back runs once the player gets to it");
            } finally { shim("inline", true); }

            // Nothing will run for the player again: the binding is dropped and only the
            // controller's own message, which it enqueues itself, is left to resume the song.
            original.position = 3000;
            takeOver.run();
            original.lastSeek = -1;
            shim("refuse", true);
            try {
                link.finishLater(take, false, false);
                check(!hooks.call(owner,"getCurrentPosition").isOutcomeChanged() && owner.plays == plays0 + 6,
                    "a player that takes no more work still gets the song back by message");
            } finally { shim("refuse", false); }

            // Closing the module with a song taken over resumes it; only a local audition is left paused.
            var other = new Owner();
            var otherOriginal = other.player.media2Player;
            try (var second = new NowPlayingBridge(new Registry(), NowPlayingChecks.hostLoader())) {
                second.install();
                var transport = new IndependentPlayback(new AtomicBoolean(), progress -> {});
                otherOriginal.position = 8000;
                check(second.bindTakeover(second.locate(otherOriginal), otherOriginal, at -> true, transport,
                        new AtomicBoolean(), () -> {}, n -> Unit.INSTANCE), "a playing host reports that it was playing");
                check(otherOriginal.pauses == 1, "the second host is taken over");
                shim("inline", false);
                second.close();
                drain();
                shim("inline", true);
                check(otherOriginal.lastSeek == 8000 && other.plays == 1 && other.pauses == 0,
                    "closing the module with a song taken over resumes it where the engine was");
            }
            bind.run();
            hooks.call(f,"seekToPosition", 16000L);
        }
        check(original.lastSeek == 16000L, "module teardown restores paused position");
        check(hooks.hooks.isEmpty(), "all registrations released");
        System.out.println(checks + " now-playing bridge checks passed");
    }
}
