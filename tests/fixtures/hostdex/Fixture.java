package fixture;

/**
 * Shapes the Atmos module looks up in the host's DEX (tests/AtmosChecks.java, testHostDex),
 * in miniature: audio renderers by supertype, sinks by interface, a dependency facade by
 * its accessors and the static method that hands it out. Compiled to classes.dex with
 *
 *   javac --release 8 -d out Fixture.java && d8 --output out out/fixture/*.class
 */
public final class Fixture {
    private Fixture() {}

    public interface MediaClock {
        long getPositionMs();
    }

    public interface AudioSink {
        void setVolume(float volume);

        void play();
    }

    /** An interface extending another: implementers of the child count for the parent. */
    public interface ExtendedSink extends AudioSink {
        void flush();
    }

    public static class BaseRenderer {
        public void handleMessage(int type, Object payload) {}
    }

    public static class MediaCodecAudioRenderer extends BaseRenderer implements MediaClock {
        @Override
        public void handleMessage(int type, Object payload) {}

        @Override
        public long getPositionMs() {
            return 0L;
        }

        private float volume;

        public static final int MSG_SET_VOLUME = 2;

        MediaCodecAudioRenderer(int index) {}
    }

    /** Inherits handleMessage: the hook on the superclass covers it. */
    public static class SubRenderer extends MediaCodecAudioRenderer {
        SubRenderer(int index) {
            super(index);
        }
    }

    public static class SVAudioRendererV2 extends BaseRenderer implements MediaClock {
        public void handleMessage(int type, Object payload) {}

        public long getPositionMs() {
            return 0L;
        }
    }

    public static class VideoRenderer extends BaseRenderer {}

    /** A clock that is not a renderer. */
    public static class StandaloneClock implements MediaClock {
        public long getPositionMs() {
            return 0L;
        }
    }

    public static class DefaultAudioSink implements AudioSink {
        public void setVolume(float volume) {}

        public void play() {}
    }

    public static class ForwardingAudioSink implements AudioSink, Runnable {
        public void setVolume(float volume) {}

        public void play() {}

        public void run() {}
    }

    public static class ExtendedSinkImpl implements ExtendedSink {
        public void setVolume(float volume) {}

        public void play() {}

        public void flush() {}
    }

    public interface AccountStoreInterface {
        long dsid();
    }

    public interface CookieStoreInterface {
        String getCookieForUser(String name, long dsid);
    }

    public interface DeviceStoreInterface {
        String name();
    }

    public interface EncryptedKeyStoreInterface {
        String getKey(String name);
    }

    /** The facade: four store accessors and one more. */
    public static class Facade {
        public AccountStoreInterface a() {
            return null;
        }

        public CookieStoreInterface d() {
            return null;
        }

        public DeviceStoreInterface e() {
            return null;
        }

        public EncryptedKeyStoreInterface f() {
            return null;
        }

        public String j() {
            return null;
        }

        private static Facade self() {
            return null;
        }

        public Facade(int argument) {}
    }

    /** Two store accessors are not enough to be the facade. */
    public static class Decoy {
        public AccountStoreInterface a() {
            return null;
        }

        public CookieStoreInterface d() {
            return null;
        }
    }

    public static class Factory {
        public static Facade p() {
            return null;
        }

        public static Facade q(int argument) {
            return null;
        }

        public static Object other() {
            return null;
        }
    }
}
