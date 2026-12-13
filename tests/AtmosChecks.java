package com.excent.audioenhancer;

import com.excent.audioenhancer.atmos.AmdlBridge;
import com.excent.audioenhancer.atmos.AmdlNative;
import com.excent.audioenhancer.atmos.AppleMusicAtmosClient;
import com.excent.audioenhancer.atmos.AtmosAwait;
import com.excent.audioenhancer.atmos.AtmosChunk;
import com.excent.audioenhancer.atmos.AtmosCursor;
import com.excent.audioenhancer.atmos.AtmosHttpStream;
import com.excent.audioenhancer.atmos.AtmosSource;
import com.excent.audioenhancer.atmos.AtmosSourceKt;
import com.excent.audioenhancer.atmos.AtmosStreamDecryptor;
import com.excent.audioenhancer.atmos.AtmosTrackStream;
import com.excent.audioenhancer.atmos.DecryptedSamples;
import com.excent.audioenhancer.atmos.BufferingStreamDecryptor;
import com.excent.audioenhancer.atmos.AtmosConfig;
import com.excent.audioenhancer.atmos.AtmosConfigStore;
import com.excent.audioenhancer.atmos.AtmosClockCorrector;
import com.excent.audioenhancer.atmos.AtmosCredentials;
import com.excent.audioenhancer.atmos.AtmosEndpoints;
import com.excent.audioenhancer.atmos.AtmosFollower;
import com.excent.audioenhancer.atmos.PlaybackOutput;
import dev.amenhancer.plugin.api.PluginCall;
import com.excent.audioenhancer.atmos.SourceShort;
import com.excent.audioenhancer.atmos.StreamAudio;
import com.excent.audioenhancer.atmos.SeekableAudio;
import com.excent.audioenhancer.atmos.PlaybackProgress;
import com.excent.audioenhancer.atmos.IndependentPlayback;
import com.excent.audioenhancer.atmos.PlaybackSafety;
import com.excent.audioenhancer.atmos.VolumeDispatch;
import com.excent.audioenhancer.atmos.AtmosHrtf;
import com.excent.audioenhancer.atmos.AtmosHttp;
import com.excent.audioenhancer.atmos.AtmosPrefetch;
import com.excent.audioenhancer.atmos.AtmosNativeException;
import com.excent.audioenhancer.atmos.AtmosRenderMode;
import com.excent.audioenhancer.atmos.AtmosRingBuffer;
import com.excent.audioenhancer.atmos.AtmosTrack;
import com.excent.audioenhancer.atmos.AtmosTrackCache;
import com.excent.audioenhancer.atmos.AtmosUnavailableException;
import com.excent.audioenhancer.atmos.HlsParser;
import com.excent.audioenhancer.atmos.HostClass;
import com.excent.audioenhancer.atmos.HostClock;
import com.excent.audioenhancer.atmos.HostDexIndex;
import com.excent.audioenhancer.atmos.HostMethod;
import com.excent.audioenhancer.atmos.HostState;
import com.excent.audioenhancer.atmos.LicenseExchange;
import com.excent.audioenhancer.atmos.MiniJson;
import com.excent.audioenhancer.atmos.MiniJsonKt;
import com.excent.audioenhancer.atmos.OpenJocDecoder;
import com.excent.audioenhancer.atmos.OpenJocException;
import com.excent.audioenhancer.atmos.OpenJocFrame;
import com.excent.audioenhancer.atmos.OpenJocOutputInfo;
import com.excent.audioenhancer.atmos.OpenJocRenderConfig;
import com.excent.audioenhancer.atmos.PcmShaper;
import com.excent.audioenhancer.atmos.ResolvedAtmos;
import com.excent.audioenhancer.atmos.TakeoverAction;
import com.excent.audioenhancer.atmos.TakeoverMachine;
import com.excent.audioenhancer.atmos.WidevineKey;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import kotlin.Pair;
import kotlin.Unit;
import kotlin.jvm.functions.Function0;
import kotlin.jvm.functions.Function1;
import kotlin.jvm.functions.Function2;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import com.excent.audioenhancer.atmos.AtmosPipeline;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Pure-JVM verification suite for the AM++ Atmos module (software E-AC-3 JOC decode + binaural render).
 *
 * Always runs the Android-free parts: JSON/HLS parsing, decrypted-track indexing and its
 * "is this really E-AC-3" check, limiter math, clock follower, ring buffer, config persistence,
 * ELF load-ability rules, the complete Apple Music asset -> license -> decrypt request flow
 * against a local HTTP server (with the encrypted asset cache), and the host-independent half
 * of the playback takeover: structural DEX lookups against a miniature host, the takeover
 * state machine, the clock follower and the asset cache (tests/fixtures/hostdex).
 *
 * When a native library directory is passed as args[0], the desktop builds of libopenjoc_jni and
 * libamdl_jni are loaded and exercised with the public OpenJOC fixtures (args[1] = directory holding
 * joc.lifecycle.ec3, timestamps.ec3 and sine-1000hz-48k-3frames.ec3) and a synthetic Widevine-encrypted
 * fragmented MP4 built here.
 */
public final class AtmosChecks {
    private static int checks = 0;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError("FAILED: " + message);
        checks++;
    }

    private static void checkNear(float actual, float expected, float eps, String message) {
        if (Math.abs(actual - expected) > eps) {
            throw new AssertionError("FAILED: " + message + " (expected=" + expected + ", actual=" + actual + ")");
        }
        checks++;
    }

    private static void checkEquals(long actual, long expected, String message) {
        if (actual != expected) {
            throw new AssertionError("FAILED: " + message + " (expected=" + expected + ", actual=" + actual + ")");
        }
        checks++;
    }

    public static void main(String[] args) throws Exception {
        // The JDK's HttpURLConnection silently drops the Origin/Referrer headers AMDL sends; Android's
        // implementation does not restrict them. Lift the restriction before the first connection.
        System.setProperty("sun.net.http.allowRestrictedHeaders", "true");
        if (args.length > 0 && args[0].equals("--openjoc")) {
            testPcmShaper();
            testClockCorrector();
            testRingBuffer();
            testConfigPersistence();
            testElfRules();
            testHostPolicies();
            testTakeover();
            if (args.length >= 3) {
                for (String lib : new String[]{"openjoc_capi", "openjoc_jni"}) {
                    System.load(new File(args[1], System.mapLibraryName(lib)).getAbsolutePath());
                }
                testOpenJocNative(args[2]);
                testPipeline(args[2]);
                testIndependentPlayback(args[2]);
                testStreamPlayback(args[2]);
                testBoundEngine(args[2]);
                if (args.length == 4) testRuntime(new File(args[3]));
            }
            System.out.println(checks + " OpenJOC checks passed");
            return;
        }
        testMiniJson();
        testHlsParser();
        testTrackIndexing();
        testPcmShaper();
        testClockCorrector();
        testRingBuffer();
        testConfigPersistence();
        testElfRules();
        testHttpAndClientFlow();
        testHostPolicies();
        testTakeover();

        boolean nativeRun = args.length > 0 && !args[0].equals("-");
        if (nativeRun) {
            String sampleDir = args.length > 1 && !args[1].isEmpty() ? args[1] : args[0];
            System.load(new File(args[0], isWindows() ? "openjoc_capi.dll" : "libopenjoc_capi.so").getAbsolutePath());
            System.load(new File(args[0], isWindows() ? "openjoc_jni.dll" : "libopenjoc_jni.so").getAbsolutePath());
            System.load(new File(args[0], isWindows() ? "amdl_jni.dll" : "libamdl_jni.so").getAbsolutePath());
            testOpenJocNative(sampleDir);
            testAmdlNative(sampleDir);
            testAmdlStreamNative(sampleDir);
            testClientStreaming(true);
            if (args.length > 2) testRuntime(new File(args[2]));
        } else {
            System.out.println("  (native OpenJOC / AMDL libraries not supplied: JNI checks skipped)");
        }
        System.out.println(checks + " Atmos checks passed" + (nativeRun ? " (including native OpenJOC + AMDL)" : "") + ".");
    }

    private static boolean isWindows() {
        return System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
    }

    // ---------------------------------------------------------------- JSON

    private static void testMiniJson() {
        Object root = MiniJson.INSTANCE.parse(
            "{\"a\":1,\"b\":[true,false,null,-2.5e2,\"x\\n\\u0041\\f\\\"\",{\"c\":\"}\"}],\"d\":{\"e\":\"\\t\"},\"f\":0.5}");
        check(MiniJsonKt.atPath(root, "a").equals(1.0), "json integer is a number");
        check(MiniJsonKt.atPath(root, "b", "0").equals(Boolean.TRUE), "json true");
        check(MiniJsonKt.atPath(root, "b", "1").equals(Boolean.FALSE), "json false");
        check(MiniJsonKt.atPath(root, "b", "2") == null, "json null");
        check(MiniJsonKt.atPath(root, "b", "3").equals(-250.0), "json exponent number");
        check("x\nA\f\"".equals(MiniJsonKt.atPath(root, "b", "4")), "json escapes incl. unicode and form feed");
        check("}".equals(MiniJsonKt.atPath(root, "b", "5", "c")), "json nested object in array");
        check("\t".equals(MiniJsonKt.atPath(root, "d", "e")), "json nested object");
        check(MiniJsonKt.atPath(root, "f").equals(0.5), "json fraction");
        check(MiniJsonKt.atPath(root, "nope") == null, "missing key is null");
        check(MiniJsonKt.atPath(root, "a", "b") == null, "walking through a scalar is null");
        check(MiniJsonKt.atPath(root, "b", "99") == null, "array index out of range is null");
        check("s".equals(MiniJsonKt.asString("s")) && MiniJsonKt.asString(1.0) == null, "asString only maps strings");
        check(MiniJson.INSTANCE.parse("  [ ] ").equals(Collections.emptyList()), "json empty array");
        check(MiniJson.INSTANCE.parse("{}").equals(Collections.emptyMap()), "json empty object");
        for (String bad : new String[]{"{\"a\":1} x", "[1,", "{\"a\" 1}", "tru", "{a:1}", "nul", "", "\"unterminated"}) {
            try {
                MiniJson.INSTANCE.parse(bad);
                throw new AssertionError("FAILED: malformed JSON accepted: " + bad);
            } catch (IllegalArgumentException expected) {
                check(true, "malformed JSON rejected: " + bad);
            }
        }
    }

    // ---------------------------------------------------------------- HLS

    private static final String PLACEHOLDER_KEY = "URI=\"data:text/plain;base64,AAAAOHBzc2gAAAAA7e+LqXnWSs6jyCfc1R0h7QAAABgSEAAAAAAAAAAAczEvZTEgICBI88aJmwY=\"";
    private static final String WIDEVINE_KEYFORMAT = "KEYFORMAT=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\"";

    private static void testHlsParser() {
        HlsParser parser = HlsParser.INSTANCE;
        check("https://a.example/x/128_443_128_P28_default.m3u8".equals(
                parser.defaultAssetUrl("https://a.example/x/128_443_128_P28_192_960_0_0_1.m3u8")),
            "asset URL is rewritten to the _default rendition");
        check("https://a.example/x/256_443_128.m3u8".equals(parser.defaultAssetUrl("https://a.example/x/256_443_128.m3u8")),
            "asset URL without a stream token is left alone");
        check("https://a.example/x/a_P32_abc/P30_default.m3u8".equals(parser.defaultAssetUrl("https://a.example/x/a_P32_abc/P30_1_2.m3u8")),
            "only the last path element is rewritten");

        List<String> master = parser.lines(String.join("\n",
            "#EXTM3U\n",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio-stereo-256\",NAME=\"Apple Music\",DEFAULT=YES,URI=\"4/9/a/256_443_128.m3u8\"\n",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio-atmos-990\",NAME=\"Dolby Atmos\",DEFAULT=NO,URI=\"6/4/a/990_443_128.m3u8\"\n",
            "#EXT-X-STREAM-INF:BANDWIDTH=2680000,CODECS=\"ec-3,mp4a.40.2\",AUDIO=\"audio-atmos-990\",CLOSED-CAPTIONS=NONE\n",
            "   \n",
            "7/3/aa/bb/128_443_128_P28_192_960_0_0_1.m3u8\n",
            "#EXT-X-STREAM-INF:BANDWIDTH=301000,CODECS=\"mp4a.40.2\",AUDIO=\"audio-stereo-256\"\n",
            "4/9/a/256_443_128.m3u8"));
        check(master.size() == 7, "blank lines are dropped");
        check("7/3/aa/bb/128_443_128_P28_192_960_0_0_1.m3u8".equals(parser.atmosVariantUri(master)),
            "Atmos variant is the URI line after the atmos audio group");
        check(parser.atmosVariantUri(parser.lines("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO=\"audio-stereo-256\"\na.m3u8")) == null,
            "no Atmos rendition is reported as null");
        check(parser.atmosVariantUri(parser.lines("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO=\"audio-atmos-x\"\n# comment\nb/c.m3u8"))
            .equals("b/c.m3u8"), "comment lines between the stream inf and its URI are skipped");
        check(parser.resolve("https://a.example/7/3/aa/bb/m.m3u8", "128.m3u8").equals("https://a.example/7/3/aa/bb/128.m3u8")
            && parser.resolve("https://a.example/7/3/aa/bb/m.m3u8", "../128.m3u8").equals("https://a.example/7/3/aa/128.m3u8"),
            "relative playlist URIs are resolved against the master playlist");
        check(parser.resolve("https://a.example/7/3/aa/bb/m.m3u8", "https://b.example/v.m3u8")
            .equals("https://b.example/v.m3u8"), "absolute playlist URI is kept");
        check(parser.resolve("https://a.example/7/3/aa/bb/m.m3u8", "/root.m3u8")
            .equals("https://a.example/root.m3u8"), "root-relative playlist URI is resolved");

        String realPssh = "data:text/plain;base64," + Base64.getEncoder().encodeToString("widevine-pssh-for-test".getBytes(StandardCharsets.UTF_8));
        List<String> variant = parser.lines(String.join("\n",
            "#EXTM3U\n",
            "#EXT-X-VERSION:6\n",
            "#EXT-X-TARGETDURATION:240\n",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"skd://mk/32/abc\",IV=0x1234\n",
            "#EXT-X-KEY:METHOD=SAMPLE-AES,KEYFORMAT=\"com.apple.streamingkeydelivery\",URI=\"skd://mk/64/abc\"\n",
            "#EXT-X-KEY:METHOD=SAMPLE-AES," + WIDEVINE_KEYFORMAT + "," + PLACEHOLDER_KEY + "\n",
            "#EXT-X-KEY:METHOD=SAMPLE-AES," + WIDEVINE_KEYFORMAT + ",KEYFORMATVERSIONS=\"1\",URI=\"" + realPssh + "\"\n",
            "#EXT-X-MAP:URI=\"9/5/aa/990_443_128_990_128_8000_8000_0_0_1.m4a\",BYTERANGE=\"9900@0\"\n",
            "#EXTINF:32.0,\n",
            "9/5/aa/0000.m4a\n"));
        WidevineKey key = parser.widevineKey(variant);
        check(key != null, "widevine key line is found");
        check(Arrays.equals(key.getPssh(), "widevine-pssh-for-test".getBytes(StandardCharsets.UTF_8)), "PSSH is the base64 payload of the data URI");
        check(realPssh.equals(key.getUri()), "key URI is returned verbatim (it is sent in the license request)");
        check(parser.widevineKey(parser.lines("#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES," + WIDEVINE_KEYFORMAT + "," + PLACEHOLDER_KEY)) == null,
            "the placeholder PSSH carries no key and is skipped");
        check(parser.widevineKey(parser.lines("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"skd://x\"")) == null,
            "FairPlay-only playlists have no Widevine key");
        check(parser.initSegmentUri(variant).equals("9/5/aa/990_443_128_990_128_8000_8000_0_0_1.m4a"), "EXT-X-MAP asset URI is parsed");
        check(parser.initSegmentUri(parser.lines("#EXTM3U\n#EXTINF:1,\na.m4a")) == null, "missing EXT-X-MAP is null");
    }

    // ---------------------------------------------------------------- decrypted track

    /** fscod 0 (48 kHz) E-AC-3 sync headers for [count] frames of [frameBytes] bytes. */
    private static byte[] ec3Frames(int frameBytes, int count) {
        int value = frameBytes / 2 - 1;
        byte[] out = new byte[frameBytes * count];
        for (int index = 0; index < count; index++) {
            int start = index * frameBytes;
            out[start] = 0x0B;
            out[start + 1] = 0x77;
            out[start + 2] = (byte) ((value >>> 8) & 0x0F);
            out[start + 3] = (byte) value;
        }
        return out;
    }

    private static void testTrackIndexing() {
        // 3072 bytes = 768 kbps (768 kbit/s x 32 ms = 24576 bit): one sample per sync frame,
        // as Apple's Atmos assets are muxed.
        AtmosTrack track = new AtmosTrack(ec3Frames(3072, 5), new int[]{3072, 3072, 3072, 3072, 3072});
        check(track.getSyncFrameCount() == 5L, "one sync frame per sample at 768 kbps");
        check(track.getDurationSamples() == 5L * 1536, "duration in 1/48000 samples");
        check(track.getDurationMs() == 160L, "duration in ms (5 x 32 ms)");
        check(track.getLooksLikeEc3(), "decrypted track is recognised as E-AC-3");
        checkNear(track.getValidFrameRatio(), 1f, 0f, "all samples valid");
        check(track.frameIndexForSample(0) == 0 && track.frameIndexForSample(1535) == 0, "first sample covers grid frame 0");
        check(track.frameIndexForSample(1536) == 1 && track.frameIndexForSample(3071) == 1, "second sample covers grid frame 1");
        check(track.frameIndexForSample(7680 - 1) == 4 && track.frameIndexForSample(999999) == 4, "end of track clamps to the last sample");
        check(track.frameIndexForSample(-5) == 0, "negative positions clamp to the first sample");
        check(track.samplePts(3) == 3L * 1536, "sample PTS is its grid frame times 1536");
        check(track.getFrameOffsets()[4] == 4L * 3072, "sample offsets are cumulative");

        // Several frames inside one sample.
        AtmosTrack packed = new AtmosTrack(ec3Frames(8192, 5), new int[]{8192, 16384, 8192, 8192});
        check(packed.getSyncFrameCount() == 5L && packed.getFrameCount() == 4, "multi-frame samples are split by the header size");
        check(packed.frameIndexForSample(1535) == 0 && packed.frameIndexForSample(1536) == 1 && packed.frameIndexForSample(4607) == 1,
            "grid frames inside a multi-frame sample resolve to that sample");
        check(packed.samplePts(2) == 3L * 1536, "PTS of the sample after a two-frame sample");

        // fscod 0b11 (sample_rate_code present) shifts the framesize field.
        int value = 3072 / 2 - 1;
        byte[] shifted = ec3Frames(3072, 2);
        for (int frame = 0; frame < 2; frame++) {
            int start = frame * 3072;
            shifted[start + 2] = (byte) (0x30 | ((value >>> 10) & 0x03));
            shifted[start + 3] = (byte) ((value >>> 2) & 0xFF);
            shifted[start + 4] = (byte) (((value & 0x03) << 6) | 0x3F);
        }
        check(new AtmosTrack(shifted, new int[]{3072, 3072}).getLooksLikeEc3(), "fscod 0b11 header layout is parsed");

        // The public OpenJOC fixture uses 4096-byte frames (0b 77 07 ff).
        byte[] fixtureHeader = {0x0B, 0x77, 0x07, (byte) 0xFF, 0x3F, (byte) 0x87};
        AtmosTrack fourK = new AtmosTrack(concat(fixtureHeader, new byte[4096 - 6], fixtureHeader, new byte[4096 - 6]), new int[]{4096, 4096});
        check(fourK.getLooksLikeEc3() && fourK.getSyncFrameCount() == 2L, "4096-byte frames of the public fixture are recognised");

        // AES-CTR is unauthenticated: a wrong key gives plausible-length garbage, never an error.
        byte[] garbage = new byte[3072 * 4];
        new Random(7).nextBytes(garbage);
        AtmosTrack wrongKey = new AtmosTrack(garbage, new int[]{3072, 3072, 3072, 3072});
        check(!wrongKey.getLooksLikeEc3() && wrongKey.getValidFrameRatio() == 0f, "garbage payload is not mistaken for E-AC-3");
        check(wrongKey.getSyncFrameCount() == 4L, "unparseable samples still count as one frame each");
        // Mostly valid with a few damaged samples: still accepted, but not when a fifth is broken.
        byte[] damaged = ec3Frames(3072, 20);
        damaged[5 * 3072] = 0;
        check(new AtmosTrack(damaged, sizes(3072, 20)).getLooksLikeEc3(), "a single damaged sample does not reject the track");
        damaged[6 * 3072] = 0;
        damaged[6 * 3072] = 0;
        check(new AtmosTrack(damaged, sizes(3072, 20)).getValidFrameRatio() == 0.9f
            && !new AtmosTrack(damaged, sizes(3072, 20)).getLooksLikeEc3(), "two damaged samples out of twenty already fall below the 95% rule");
        check(new AtmosTrack(concat(damaged, ec3Frames(3072, 20)), sizes(3072, 40)).getLooksLikeEc3(),
            "the same two damaged samples are tolerated in a longer track");

        AtmosTrack empty = new AtmosTrack(new byte[0], new int[0]);
        check(empty.getFrameCount() == 0 && empty.frameIndexForSample(0) == -1 && !empty.getLooksLikeEc3(), "empty track is inert");
        try {
            new AtmosTrack(new byte[10], new int[]{6, 6});
            throw new AssertionError("FAILED: size table mismatch accepted");
        } catch (IllegalArgumentException expected) {
            check(true, "size table must match the payload length");
        }
        try {
            new AtmosTrack(new byte[0], new int[]{-1});
            throw new AssertionError("FAILED: negative sample size accepted");
        } catch (IllegalArgumentException expected) {
            check(true, "negative sample sizes are rejected");
        }
    }

    private static int[] sizes(int size, int count) {
        int[] sizes = new int[count];
        Arrays.fill(sizes, size);
        return sizes;
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part, 0, part.length);
        return out.toByteArray();
    }

    // ---------------------------------------------------------------- limiter

    private static void testPcmShaper() {
        float knee = PcmShaper.KNEE;
        checkNear(PcmShaper.KNEE, (float) Math.pow(10, -1.0 / 20), 1e-6f, "knee sits at -1 dBFS");
        PcmShaper unity = new PcmShaper(1f, knee);
        check(unity.shape(0.5f) == 0.5f && unity.shape(-0.5f) == -0.5f, "samples below the knee are untouched");
        checkNear(unity.shape(knee), knee, 0f, "the knee itself is untouched");
        float above = unity.shape(0.95f);
        check(above > knee && above < 0.95f, "samples above the knee are compressed");
        check(unity.shape(4f) <= 1f && unity.shape(4f) > 0.999f, "very loud samples saturate at, and never exceed, 1.0");
        checkNear(unity.shape(-4f), -unity.shape(4f), 0f, "limiter is symmetric");
        check(unity.shape(0.97f) > unity.shape(0.95f) && unity.shape(0.95f) > knee, "limiter stays monotonic");
        check(unity.shape(Float.NaN) == 0f, "NaN never reaches the output");
        check(unity.shape(Float.POSITIVE_INFINITY) <= 1f && unity.shape(Float.NEGATIVE_INFINITY) >= -1f, "infinite input is contained");

        PcmShaper boosted = new PcmShaper(PcmShaper.Companion.dbToGain(6f), knee);
        checkNear(boosted.getGain(), 1.9952623f, 1e-5f, "+6 dB gain");
        float[] buffer = {0.25f, -0.25f, 0.5f};
        boosted.process(buffer, 0, 3);
        checkNear(buffer[0], 0.25f * 1.9952623f, 1e-6f, "gain is applied in place");
        checkNear(buffer[2], boosted.shape(0.5f * 1.9952623f), 1e-6f, "clipped output is limited");
        check(boosted.getPeak() > knee && boosted.getPeak() < 1f, "peak tracks the limited magnitude");
        boosted.resetPeak();
        check(boosted.getPeak() == 0f, "peak resets");
        // OpenJOC's LFE-inclusive binaural render peaks above 4.0 on the public fixture; it must come out below 1.0.
        float[] loud = new float[4800];
        Arrays.fill(loud, 4.6284513f);
        unity.process(loud, 0, loud.length);
        check(loud[0] <= 1f && loud[0] >= 0.999f, "over-full-scale input is limited to at most 1.0");

        checkNear(PcmShaper.Companion.clampGainDb(99f), 6f, 0f, "gain is clamped to +6 dB");
        checkNear(PcmShaper.Companion.clampGainDb(-99f), -24f, 0f, "gain is clamped to -24 dB");
        check(PcmShaper.Companion.clampGainDb(Float.NaN) == 0f, "NaN gain becomes 0 dB");
    }

    // ---------------------------------------------------------------- clock follower

    private static void testClockCorrector() {
        AtmosClockCorrector corrector = new AtmosClockCorrector();
        check(corrector.update(0, 1536) == 0f, "no drift, no slip");
        check(corrector.update(15, 1536) == 0f, "drift inside the soft threshold is ignored");
        check(!corrector.getNeedsResync(), "small drift never asks for a reseek");
        float late = corrector.update(60, 1536);
        check(late > 0f, "positive drift (ours ahead) drops frames");
        check(corrector.update(-60, 1536) < 0f, "negative drift (ours behind) repeats frames");
        checkNear(corrector.update(-60, 1536), -late, 0f, "slip is symmetric");
        check(corrector.update(60, 4800) > late, "more input frames slip proportionally more");
        check(corrector.update(60, 0) == 0f, "no input frames, no slip");
        check(corrector.update(200, 1536) > 0f && corrector.getNeedsResync(), "drift beyond the hard threshold asks for a reseek");
        check(corrector.getLastDriftMs() == 200L, "last drift is exposed");
        float maxSlip = corrector.update(121, 48000);
        check(maxSlip > 0f && maxSlip <= AtmosClockCorrector.MAX_SLIP_PER_SECOND + 0.01f, "slip is capped at the configured rate per second");
        corrector.reset();
        check(!corrector.getNeedsResync() && corrector.getLastDriftMs() == 0L, "reset clears state");

        AtmosClockCorrector follower = new AtmosClockCorrector();
        int dropped = 0;
        int repeats = 0;
        int maxPerBlock = 0;
        // 60 ms ahead for one second of audio: 240 x (41/100) frames per second = about 3 sample frames per 32 ms block.
        for (int block = 0; block < 32; block++) {
            int slip = follower.takeSlip(follower.update(60, 1536));
            maxPerBlock = Math.max(maxPerBlock, Math.abs(slip));
            dropped += Math.max(slip, 0);
            repeats += Math.max(-slip, 0);
        }
        check(dropped >= 99 && dropped <= 102 && maxPerBlock <= 4,
            "a 60 ms drift is corrected at about 100 sample frames per second (dropped=" + dropped + ", max per block=" + maxPerBlock + ")");
        check(repeats == 0, "one-directional drift never repeats frames");
        AtmosClockCorrector behind = new AtmosClockCorrector();
        int repeated = 0;
        for (int block = 0; block < 32; block++) repeated += Math.max(-behind.takeSlip(behind.update(-60, 1536)), 0);
        check(repeated == dropped, "a negative drift repeats as many frames as a positive one drops");
        // Sub-frame slips are accumulated across blocks, never lost.
        AtmosClockCorrector slow = new AtmosClockCorrector();
        int slowDropped = 0;
        for (int block = 0; block < 4800; block++) slowDropped += slow.takeSlip(slow.update(21, 16));
        check(slowDropped >= 7 && slowDropped <= 8, "a 21 ms drift slips 240 x (2/100) frames per second (dropped=" + slowDropped + ")");
        AtmosClockCorrector jitter = new AtmosClockCorrector();
        check(jitter.update(19, 1536) == 0f && jitter.update(21, 1536) > 0f, "the soft threshold is inclusive at 20 ms");
    }

    // ---------------------------------------------------------------- ring buffer

    private static void testRingBuffer() {
        AtmosRingBuffer ring = new AtmosRingBuffer(8, 2);
        float[] scratch = new float[64];
        for (int index = 0; index < scratch.length; index++) scratch[index] = index;
        check(ring.write(FloatBuffer.wrap(scratch, 0, 20), 10) == 8, "writes are capped at the free space");
        check(ring.getStoredFrames() == 8L && ring.getFreeFrames() == 0L, "stored/free accounting");
        float[] out = new float[16];
        check(ring.read(out, 0, 5) == 5, "reads return what is stored");
        for (int frame = 0; frame < 5; frame++) {
            checkNear(out[frame * 2], frame * 2, 0f, "interleaved sample order is preserved (L)");
            checkNear(out[frame * 2 + 1], frame * 2 + 1, 0f, "interleaved sample order is preserved (R)");
        }
        check(ring.getReadIndex() == 5L && ring.getFreeFrames() == 5L, "read index advances");
        check(ring.write(FloatBuffer.wrap(scratch, 16, 10), 5) == 5, "free space is writable again");
        // The ring now holds frames 5..7 (end of the first write) then 8..12, which wrapped onto slots 0..4.
        Arrays.fill(out, 0f);
        check(ring.read(out, 0, 12) == 8, "wrap-around read returns all stored frames");
        float[] expected = {10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25};
        for (int index = 0; index < 16; index++) checkNear(out[index], expected[index], 0f, "wrap-around keeps sample order");
        check(ring.getStoredFrames() == 0L && ring.read(out, 0, 4) == 0, "empty ring reads nothing");
        ring.write(FloatBuffer.wrap(scratch, 0, 12), 6);
        ring.skip(4);
        check(ring.getStoredFrames() == 2L, "skip drops frames");
        ring.skip(10);
        check(ring.getStoredFrames() == 0L, "skip is bounded by the stored amount");
        ring.write(FloatBuffer.wrap(scratch, 0, 6), 3);
        ring.clear();
        check(ring.getStoredFrames() == 0L && ring.getReadIndex() == 0L, "clear resets the indices");
        check(ring.write(FloatBuffer.wrap(scratch, 0, 20), 10) == 8 && ring.getCapacityFrames() == 8, "ring is reusable after clear");
    }

    // ---------------------------------------------------------------- settings

    private static void testConfigPersistence() throws Exception {
        check(AtmosConfig.decode(new byte[0]).equals(new AtmosConfig()), "empty config decodes to defaults");
        AtmosConfig defaults = new AtmosConfig();
        check(defaults.getRenderMode() == AtmosRenderMode.BINAURAL && defaults.getHrtf() == AtmosHrtf.SADIE_D1_KU100,
            "defaults: binaural, SADIE D1");
        check(!defaults.getLfeDualMono() && defaults.getOutputGainDb() == 0f, "defaults: LFE excluded, 0 dB");
        check(defaults.getHeadphonesOnly(), "speaker playback requires opt-in");
        OpenJocRenderConfig render = defaults.toRenderConfig();
        check(render.getRenderMode() == OpenJocDecoder.RENDER_BINAURAL && render.getHrtfPreset() == OpenJocDecoder.HRTF_SADIE_D1_KU100,
            "render config: binaural / D1");
        check(render.getDialnormMode() == OpenJocDecoder.DIALNORM_DEFAULT && render.getDownmix() == OpenJocDecoder.DOWNMIX_AUTO
            && render.getValidationProfile() == OpenJocDecoder.VALIDATION_AUTO && render.getVirtualLayout() == null,
            "render config leaves OpenJOC defaults in place");

        AtmosConfig custom = new AtmosConfig(AtmosRenderMode.STEREO, AtmosHrtf.SADIE_D2_KEMAR, true, 99f, false, false, AtmosConfig.DEFAULT_CACHE_MB);
        AtmosConfig sanitized = custom.sanitized();
        check(sanitized.getOutputGainDb() == 6f, "gain is sanitized to the allowed range");
        check(!sanitized.toRenderConfig().getLfeDualMono(), "stereo ignores stored binaural LFE preference");
        AtmosConfig round = AtmosConfig.decode(sanitized.encode());
        check(round.equals(sanitized), "config survives an encode/decode round trip");
        check(round.toRenderConfig().getRenderMode() == OpenJocDecoder.RENDER_STEREO
            && round.toRenderConfig().getHrtfPreset() == OpenJocDecoder.HRTF_SADIE_D2_KEMAR, "custom render config round trip");

        AtmosConfig junk = AtmosConfig.decode("renderMode=8D\nhrtf=zz\nlfeDualMono=true\noutputGainDb=abc\nmediaUserToken=m\n".getBytes(StandardCharsets.UTF_8));
        check(junk.getRenderMode() == AtmosRenderMode.BINAURAL && junk.getHrtf() == AtmosHrtf.SADIE_D1_KU100, "unknown enum keys fall back");
        check(junk.getLfeDualMono() && junk.getOutputGainDb() == 0f && !new String(junk.encode(), StandardCharsets.UTF_8).contains("mediaUserToken"), "junk values are tolerated");
        AtmosConfig stereo = AtmosConfig.decode("renderMode=STEREO\nhrtf=D2\nlfeDualMono=false\noutputGainDb=-3.5\n".getBytes(StandardCharsets.UTF_8));
        check(stereo.getRenderMode() == AtmosRenderMode.STEREO && stereo.getHrtf() == AtmosHrtf.SADIE_D2_KEMAR && stereo.getOutputGainDb() == -3.5f,
            "keys map back to their enums");

        File directory = Files.createTempDirectory("atmos-config-check").toFile();
        try {
            AtmosConfigStore store = new AtmosConfigStore(directory);
            check(store.read().equals(new AtmosConfig()), "missing settings file reads as defaults");
            store.write(custom);
            AtmosConfig read = new AtmosConfigStore(directory).read();
            check(read.equals(sanitized) && read.getOutputGainDb() == 6f, "settings are persisted and sanitized on write");
            check(new File(directory, "atmos-v1.properties").isFile() && !new File(directory, "atmos-v1.properties.tmp").exists(),
                "settings file name and atomic write without leftover temp file");
            store.write(new AtmosConfig());
            check(store.read().equals(new AtmosConfig()), "settings can be overwritten with defaults");
        } finally {
            deleteRecursively(directory);
        }
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursively(child);
        file.delete();
    }

    // ---------------------------------------------------------------- ELF rules

    private static byte[] elfImage(int type, int machine, long[] aligns, int phnum, long phoff, boolean includeLoad) {
        int headers = 64 + 56 * Math.max(phnum, 2);
        ByteBuffer image = ByteBuffer.allocate(headers + 64).order(ByteOrder.LITTLE_ENDIAN);
        image.put(0, (byte) 0x7F);
        image.put(1, (byte) 'E');
        image.put(2, (byte) 'L');
        image.put(3, (byte) 'F');
        image.put(4, (byte) 2);
        image.put(5, (byte) 1);
        image.putShort(16, (short) type);
        image.putShort(18, (short) machine);
        image.putLong(32, phoff);
        image.putShort(54, (short) 56);
        image.putShort(56, (short) phnum);
        for (int index = 0; index < Math.max(phnum, 0); index++) {
            int base = 64 + 56 * index;
            image.putInt(base, index == 0 ? (includeLoad ? 1 : 4) : 4);
            image.putLong(base + 48, aligns[Math.min(index, aligns.length - 1)]);
        }
        return image.array();
    }

    private static String elfVerdict(byte[] image) {
        return AtmosElf.INSTANCE.verify(image.length, (offset, length) -> Arrays.copyOfRange(image, offset.intValue(), Math.toIntExact(offset + length)));
    }

    private static void testElfRules() throws Exception {
        check(elfVerdict(elfImage(3, 183, new long[]{0x4000, 0x10000}, 2, 64, true)) == null,
            "arm64 shared object with 16 KiB alignment passes");
        check(elfVerdict(elfImage(3, 183, new long[]{0x1000}, 2, 64, true)).contains("16 KiB"), "4 KiB alignment is rejected");
        ByteBuffer twoLoads = ByteBuffer.wrap(elfImage(3, 183, new long[]{0x8000, 0x1000}, 3, 64, true)).order(ByteOrder.LITTLE_ENDIAN);
        twoLoads.putInt(64 + 56, 1);
        check(elfVerdict(twoLoads.array()).contains("16 KiB"), "one misaligned PT_LOAD segment rejects the whole image");
        check(elfVerdict(elfImage(3, 62, new long[]{0x4000}, 2, 64, true)).contains("arm64"), "x86-64 images are rejected");
        check(elfVerdict(elfImage(2, 183, new long[]{0x4000}, 2, 64, true)) != null, "executables are rejected");
        check(elfVerdict(elfImage(3, 183, new long[]{0x4000}, 2, 64, false)) != null, "an image without PT_LOAD segments is rejected");
        check(elfVerdict(elfImage(3, 183, new long[]{0x4000}, 0, 64, true)) != null, "an image without a program header table is rejected");
        check(AtmosElf.INSTANCE.verify(10, (offset, length) -> new byte[0]) != null, "truncated files are rejected");
        check(elfVerdict(elfImage(3, 183, new long[]{0x4000}, 2, 1 << 20, true)) != null, "a program header table beyond the file is rejected");
        ByteBuffer bigEndian = ByteBuffer.wrap(elfImage(3, 183, new long[]{0x4000}, 2, 64, true));
        bigEndian.put(5, (byte) 2);
        check(elfVerdict(bigEndian.array()) != null, "big-endian images are rejected");
        check(AtmosElf.REQUIRED_PAGE_ALIGN == 16384L, "required alignment is 16 KiB");

        File directory = Files.createTempDirectory("atmos-elf-check").toFile();
        try {
            File library = new File(directory, "lib.so");
            Files.write(library.toPath(), elfImage(3, 183, new long[]{0x4000}, 2, 64, true));
            check(AtmosElf.INSTANCE.verify(library) == null, "file overload accepts the good image");
            Files.write(library.toPath(), elfImage(3, 183, new long[]{0x1000}, 2, 64, true));
            check(AtmosElf.INSTANCE.verify(library) != null, "file overload rejects the 4 KiB image");
        } finally {
            deleteRecursively(directory);
        }
    }

    // ---------------------------------------------------------------- HTTP + client flow

    private static final String DEV_TOKEN = "dev-token-for-checks";
    private static final String MUT_TOKEN = "mut-for-checks";
    private static final byte[] LICENSE = "widevine-license-blob".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TRACK_BYTES = new byte[4096];

    private static final class Recording implements HttpHandler {
        final List<String> requests = Collections.synchronizedList(new ArrayList<>());
        volatile String failure;
        volatile String masterMode = "atmos";
        volatile int assetsCode = 200;
        volatile int licenseCode = 200;
        volatile boolean variantHasKey = true;
        volatile boolean redirectAssets;
        volatile String base;
        volatile boolean garbageAsset;

        /** URI of the asset in the variant playlist when set; relative to the playlist otherwise. */
        volatile String songUri;

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            try {
                String path = exchange.getRequestURI().toString();
                byte[] body = readAll(exchange.getRequestBody());
                requests.add(exchange.getRequestMethod() + " " + path + " | " + exchange.getRequestHeaders().getFirst("Authorization")
                    + " | " + exchange.getRequestHeaders().getFirst("Cookie") + " | " + exchange.getRequestHeaders().getFirst("Origin")
                    + " | " + exchange.getRequestHeaders().getFirst("Referer") + " | " + exchange.getRequestHeaders().getFirst("User-Agent")
                    + " | " + new String(body, StandardCharsets.UTF_8));
                byte[] response;
                int code = 200;
                if (path.startsWith("/v1/play/assets")) {
                    code = assetsCode;
                    String asset = base + "/aa/bb/123_443_128_P28_192_960_0_0_1.m3u8";
                    response = ("{\"results\":{\"assets\":[{\"url\":\"" + (redirectAssets ? base + "/redirect/x.m3u8" : asset) + "\"}]}}")
                        .getBytes(StandardCharsets.UTF_8);
                } else if (path.equals("/redirect/x.m3u8")) {
                    // Only the asset entry redirects. AMDL resolves playlist-relative URIs against the
                    // pre-redirect URL, so the derived variant/asset paths under /redirect/ must be served.
                    exchange.getResponseHeaders().set("Location", base + "/aa/bb/123_443_128_P28_default.m3u8");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                    return;
                } else if (path.contains("_P28_default.m3u8")) {
                    response = ("#EXTM3U\n"
                        + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio-stereo-256\",NAME=\"Apple Music\",URI=\"stereo.m3u8\"\n"
                        + ("atmos".equals(masterMode)
                            ? "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio-atmos-990\",NAME=\"Dolby Atmos\",URI=\"9/5/aa/990.m3u8\"\n"
                              + "#EXT-X-STREAM-INF:BANDWIDTH=768000,CODECS=\"ec-3\",AUDIO=\"audio-atmos-990\"\n"
                              + "9/5/aa/128_443_128_P28_192_960_0_0_1.m3u8\n"
                              + "#EXT-X-STREAM-INF:BANDWIDTH=256000,CODECS=\"mp4a.40.2\",AUDIO=\"audio-stereo-256\"\n"
                              + "stereo.m3u8\n"
                            : "#EXT-X-STREAM-INF:BANDWIDTH=256000,CODECS=\"mp4a.40.2\",AUDIO=\"audio-stereo-256\"\nstereo.m3u8\n"))
                        .getBytes(StandardCharsets.UTF_8);
                } else if (path.contains("/9/5/aa/128_443_128_P28_192_960_0_0_1.m3u8")) {
                    response = ("#EXTM3U\n"
                        + "#EXT-X-KEY:METHOD=SAMPLE-AES,KEYFORMAT=\"com.apple.streamingkeydelivery\",URI=\"skd://mk/64/abc\"\n"
                        + "#EXT-X-KEY:METHOD=SAMPLE-AES," + WIDEVINE_KEYFORMAT + "," + PLACEHOLDER_KEY + "\n"
                        + (variantHasKey ? "#EXT-X-KEY:METHOD=SAMPLE-AES," + WIDEVINE_KEYFORMAT + ",URI=\"data:text/plain;base64,"
                            + Base64.getEncoder().encodeToString("widevine-pssh-for-checks".getBytes(StandardCharsets.UTF_8)) + "\"\n" : "")
                        + "#EXT-X-MAP:URI=\"" + (songUri == null ? "9/5/aa/song.m4a" : songUri) + "\",BYTERANGE=\"9900@0\"\n"
                        + "#EXTINF:32.0,\n9/5/aa/0000.m4a\n").getBytes(StandardCharsets.UTF_8);
                } else if (path.contains("/acquireWebPlaybackLicense")) {
                    code = licenseCode;
                    response = ("{\"license\":\"" + Base64.getEncoder().encodeToString(LICENSE) + "\",\"status\":0}").getBytes(StandardCharsets.UTF_8);
                } else if (path.endsWith("/song.m4a")) {
                    response = garbageAsset ? new byte[]{9, 9, 9} : TRACK_BYTES;
                } else {
                    code = 404;
                    response = "not found".getBytes(StandardCharsets.UTF_8);
                }
                if (code >= 400) response = "{\"error\":\"denied\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/plain");
                exchange.sendResponseHeaders(code, response.length);
                exchange.getResponseBody().write(response);
            } catch (RuntimeException failure) {
                this.failure = failure.toString();
                throw failure;
            } finally {
                exchange.close();
            }
        }
    }

    private static byte[] readAll(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) >= 0) out.write(buffer, 0, read);
        return out.toByteArray();
    }

    private static Function0<Boolean> neverCancelled() {
        return new Function0<Boolean>() {
            @Override public Boolean invoke() {
                return false;
            }
        };
    }

    private static AppleMusicAtmosClient client(Recording recording, AtmosEndpoints endpoints, byte[] key, LicenseExchange exchange) {
        Function2<byte[], byte[], AtmosTrack> whole = new Function2<byte[], byte[], AtmosTrack>() {
            @Override public AtmosTrack invoke(byte[] contentKey, byte[] encrypted) {
                if (!Arrays.equals(contentKey, key)) throw new AssertionError("FAILED: decryptor did not receive the license content key");
                if (!Arrays.equals(encrypted, TRACK_BYTES)) throw new AssertionError("FAILED: decryptor did not receive the asset bytes");
                return new AtmosTrack(ec3Frames(3072, 1), new int[]{3072});
            }
        };
        return new AppleMusicAtmosClient(
            new AtmosCredentials(DEV_TOKEN, MUT_TOKEN), "AMPlusPlus-Atmos-Check/1",
            new AtmosHttp(3000, 3000, 1024L * 1024L, neverCancelled()),
            endpoints, exchange, whole, null,
            contentKey -> new BufferingStreamDecryptor(contentKey, whole));
    }

    private static LicenseExchange recordingExchange(byte[] contentKey, List<String> seen) {
        return new LicenseExchange() {
            @Override public byte[] contentKey(WidevineKey key, String trackId, Function1<? super byte[], byte[]> post) {
                seen.add("pssh=" + new String(key.getPssh(), StandardCharsets.UTF_8) + " uri=" + key.getUri() + " track=" + trackId);
                byte[] license = post.invoke("challenge-bytes".getBytes(StandardCharsets.UTF_8));
                seen.add("license=" + new String(license, StandardCharsets.UTF_8));
                return contentKey.clone();
            }
        };
    }

    private static Unit stage(String ignored) {
        return Unit.INSTANCE;
    }

    private static void testHttpAndClientFlow() throws Exception {
        Recording recording = new Recording();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", recording);
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            recording.base = base;
            AtmosEndpoints endpoints = new AtmosEndpoints(base + "/v1/play/assets", base + "/WebObjects/MZPlay.woa/wa/acquireWebPlaybackLicense",
                "https://music.apple.com");
            byte[] contentKey = new byte[16];
            new Random(3).nextBytes(contentKey);
            List<String> seen = new ArrayList<>();

            List<String> stages = new ArrayList<>();
            Function1<String, Unit> collectStages = stage -> {
                stages.add(stage);
                return Unit.INSTANCE;
            };
            ResolvedAtmos resolved = client(recording, endpoints, contentKey, recordingExchange(contentKey, seen)).resolve("1445085603", collectStages);
            check(resolved.getTrackId().equals("1445085603") && resolved.getTrack().getLooksLikeEc3(), "resolved track carries the decrypted E-AC-3");
            check(stages.equals(Arrays.asList("解析资产", "读取主播放列表", "读取音轨列表", "申请许可", "下载并解密")), "progress stages: " + stages);
            check(resolved.getStages().equals(stages), "stages are reported on the result");
            List<String> requests = recording.requests;
            check(requests.size() == 5, "exactly five requests for a full resolve: " + requests.size());
            for (String request : requests) {
                check(request.contains("| Bearer " + DEV_TOKEN + " | media-user-token=" + MUT_TOKEN + " | https://music.apple.com | https://music.apple.com/ | AMPlusPlus-Atmos-Check/1 | "),
                    "every request carries the AMDL headers and the host user agent: " + request);
            }
            check(requests.get(0).startsWith("GET /v1/play/assets?id=1445085603&kind=song&includeLicenseUrls=true&hlsEncryption=CBC&hlsProfile=enhancedHls |"),
                "play assets request is the AMDL one");
            check(requests.get(1).startsWith("GET /aa/bb/123_443_128_P28_default.m3u8 |"), "asset URL was rewritten to the _default rendition");
            check(requests.get(2).startsWith("GET /aa/bb/9/5/aa/128_443_128_P28_192_960_0_0_1.m3u8 |"),
                "Atmos variant playlist is fetched, not the stereo one (resolved against the master's directory)");
            // The asset is requested before the licence round trip, so it downloads while the licence is in flight.
            check(requests.get(3).startsWith("GET /aa/bb/9/5/aa/song.m4a |"), "asset is the EXT-X-MAP URI resolved against the master playlist, requested before the licence");
            check(requests.get(4).startsWith("POST /WebObjects/MZPlay.woa/wa/acquireWebPlaybackLicense |"), "license endpoint is the Apple web playback one");
            Object licenseBody = MiniJson.INSTANCE.parse(requests.get(4).substring(requests.get(4).lastIndexOf("| ") + 2));
            check(Arrays.equals(Base64.getDecoder().decode((String) MiniJsonKt.atPath(licenseBody, "challenge")),
                "challenge-bytes".getBytes(StandardCharsets.UTF_8)), "license request carries the base64 challenge");
            check("com.widevine.alpha".equals(MiniJsonKt.atPath(licenseBody, "key-system")), "license request names Widevine");
            check(MiniJsonKt.asString(MiniJsonKt.atPath(licenseBody, "uri")).startsWith("data:text/plain;base64,d2lkZXZpbmUtcHNzaC1mb3ItY2hlY2tz"),
                "license request carries the PSSH data URI from the playlist");
            check("1445085603".equals(MiniJsonKt.atPath(licenseBody, "adamId")), "license request carries the track id");
            check(MiniJsonKt.atPath(licenseBody, "user-initiated").equals(Boolean.TRUE), "license request is user-initiated");
            check(seen.size() == 2 && seen.get(0).startsWith("pssh=widevine-pssh-for-checks uri=data:text/plain;base64,")
                && seen.get(0).endsWith("track=1445085603") && seen.get(1).equals("license=widevine-license-blob"),
                "license exchange got PSSH, URI, track id and the decoded license");

            // Redirect on the asset URL is followed.
            recording.requests.clear();
            recording.redirectAssets = true;
            ResolvedAtmos viaRedirect = client(recording, endpoints, contentKey, recordingExchange(contentKey, new ArrayList<>())).resolve("1", AtmosChecks::stage);
            check(viaRedirect.getTrack() != null && recording.requests.size() == 6, "redirects are followed (6 requests)");
            recording.redirectAssets = false;

            // No Atmos rendition: a normal fallback, and no license is ever requested.
            recording.requests.clear();
            recording.masterMode = "stereo";
            try {
                client(recording, endpoints, contentKey, recordingExchange(contentKey, new ArrayList<>())).resolve("2", AtmosChecks::stage);
                throw new AssertionError("FAILED: missing Atmos rendition was not reported");
            } catch (AtmosUnavailableException expected) {
                check(expected.getMessage().contains("杜比全景声"), "missing rendition is reported as unavailable");
            }
            check(recording.requests.size() == 2, "no license or asset request without an Atmos rendition");
            recording.masterMode = "atmos";

            // Expired tokens: an error, not "no Atmos".
            recording.requests.clear();
            recording.assetsCode = 401;
            try {
                client(recording, endpoints, contentKey, recordingExchange(contentKey, new ArrayList<>())).resolve("3", AtmosChecks::stage);
                throw new AssertionError("FAILED: HTTP 401 was not reported");
            } catch (IOException expected) {
                check(!(expected instanceof AtmosUnavailableException) && expected.getMessage().contains("401") && expected.getMessage().contains("denied"),
                    "authorization failure is an IOException naming the status and body");
            }
            check(recording.requests.size() == 1, "nothing else is requested when the asset lookup fails");
            recording.assetsCode = 200;

            // License server failure surfaces the status.
            recording.requests.clear();
            recording.licenseCode = 500;
            try {
                client(recording, endpoints, contentKey, recordingExchange(contentKey, new ArrayList<>())).resolve("4", AtmosChecks::stage);
                throw new AssertionError("FAILED: license failure was not reported");
            } catch (IOException expected) {
                check(!(expected instanceof AtmosUnavailableException) && expected.getMessage().contains("500"), "license failure is reported");
            }
            recording.licenseCode = 200;
            recording.requests.clear();

            // Playlist without a usable Widevine key.
            recording.variantHasKey = false;
            try {
                client(recording, endpoints, contentKey, recordingExchange(contentKey, new ArrayList<>())).resolve("5", AtmosChecks::stage);
                throw new AssertionError("FAILED: missing Widevine key was not reported");
            } catch (IOException expected) {
                check(!(expected instanceof AtmosUnavailableException), "missing Widevine key is an error, not an absence of Atmos");
            }
            check(recording.requests.size() == 3, "no license request without a Widevine key");
            recording.variantHasKey = true;

            // A decryptor failure must not be reported as "no Atmos".
            Function2<byte[], byte[], AtmosTrack> broken = new Function2<byte[], byte[], AtmosTrack>() {
                @Override public AtmosTrack invoke(byte[] contentKey, byte[] encrypted) {
                    throw new java.io.UncheckedIOException(new AtmosNativeException("解密失败: bad sample table"));
                }
            };
            AppleMusicAtmosClient failing = new AppleMusicAtmosClient(new AtmosCredentials(DEV_TOKEN, MUT_TOKEN), null,
            new AtmosHttp(3000, 3000, 1024L * 1024L, neverCancelled()), endpoints, recordingExchange(contentKey, new ArrayList<>()),
            broken, null,
            licenseKey -> new BufferingStreamDecryptor(licenseKey, broken));
            try {
                failing.resolve("6", AtmosChecks::stage);
                throw new AssertionError("FAILED: decrypt failure was not reported");
            } catch (java.io.UncheckedIOException expected) {
                check(expected.getCause() instanceof AtmosNativeException && !(expected.getCause() instanceof AtmosUnavailableException),
                    "decrypt failure propagates instead of being reported as missing Atmos");
            }
            try {
                client(recording, endpoints, contentKey, recordingExchange(contentKey, new ArrayList<>())).resolve("12a", AtmosChecks::stage);
                throw new AssertionError("FAILED: non-numeric track id accepted");
            } catch (IllegalArgumentException expected) {
                check(true, "track ids must be numeric");
            }
            check(recording.failure == null, "no server-side test failure");
        } finally {
            server.stop(0);
        }

        // Cancellation is honoured before any connection is made.
        try {
            new AtmosHttp(3000, 3000, 1024L, () -> Boolean.TRUE).get("http://127.0.0.1:9/never", Collections.emptyMap());
            throw new AssertionError("FAILED: cancelled request went out");
        } catch (IOException expected) {
            check(expected.getMessage().contains("取消"), "cancellation raises IOException");
        }
        AtmosHttp tooSmall = new AtmosHttp(3000, 3000, 1024L, neverCancelled());
        try {
            tooSmall.get("http://127.0.0.1:9/never", Collections.emptyMap());
            throw new AssertionError("FAILED: refused connection accepted");
        } catch (IOException expected) {
            check(true, "connection failures raise IOException");
        }
        HttpServer big = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        big.createContext("/", exchange -> {
            byte[] body = new byte[64 * 1024];
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        big.start();
        try {
            tooSmall.get("http://127.0.0.1:" + big.getAddress().getPort() + "/big", Collections.emptyMap());
            throw new AssertionError("FAILED: oversized response accepted");
        } catch (IOException expected) {
            check(expected.getMessage().contains("上限"), "responses beyond maxBytes are refused");
        } finally {
            big.stop(0);
        }
    }

    // ---------------------------------------------------------------- host-side pure policy

    private static void testHostPolicies() {
        for (int type : new int[]{3, 4, 8, 22, 23, 26}) {
            check(AtmosHeadphonePolicy.INSTANCE.accepts(type), "supported headphone type " + type);
        }
        for (int type : new int[]{0, 1, 2, 9, 11, 12, 27}) {
            check(!AtmosHeadphonePolicy.INSTANCE.accepts(type), "no implicit headphone routing for " + type);
        }
        check(!AtmosHeadphonePolicy.INSTANCE.accepts(-1), "unknown route fails closed");
        try {
            AtmosConfig speaker = AtmosConfig.decode("headphonesOnly=false".getBytes(StandardCharsets.UTF_8));
            check(!AtmosConfig.decode(speaker.encode()).getHeadphonesOnly(), "explicit speaker opt-in persists");
        } catch (IOException ex) {
            throw new AssertionError(ex);
        }
    }

    private static void testIndependentPlayback(String samples) throws Exception {
        byte[] data = readSample(samples, "joc.lifecycle.ec3");
        class LocalFile extends ByteArrayInputStream implements SeekableAudio {
            LocalFile() { super(data); }
            public long getDurationMs() { return 4096; }
            public long seekToMs(long ms) {
                pos = (int)(ms / 32) * AU;
                return ms / 32 * 32;
            }
        }
        class Device implements PlaybackOutput {
            boolean paused;
            long played, written;
            int flushes;
            public void pause() { paused = true; }
            public void resume() { paused = false; }
            public void flush() { played = written = 0; flushes++; }
            public long mediaFrames() { return played; }
            public void write(float[] samples, int count) {
                if (paused) throw new AssertionError("wrote while paused");
                played = written; // leave one block in flight
                written += count;
            }
            public boolean drained() { played = written; return true; }
        }
        Device device = new Device();
        AtomicBoolean cancel = new AtomicBoolean();
        List<PlaybackProgress> events = new ArrayList<>();
        IndependentPlayback[] player = new IndependentPlayback[1];
        player[0] = new IndependentPlayback(cancel, progress -> {
            events.add(progress);
            if (events.size() == 1) player[0].setPaused(true);
            if (events.size() == 2) { player[0].seek(87); player[0].seek(2081); }
            if (events.size() == 3) player[0].setPaused(false);
        });
        long end = player[0].play(new AtmosConfig(), new LocalFile(), device);
        check(events.get(0).getPositionUs() == 0 && !events.get(0).getPaused(), "zero heard before device consumes first write");
        check(events.get(1).getPaused() && events.get(1).getPositionUs() == 0, "pause freezes clock");
        check(events.get(2).getPositionMs() == 2080 && events.get(2).getPaused() && device.flushes == 1,
                "latest seek wins, actual sample time anchors paused output");
        check(!events.get(3).getPaused() && events.get(3).getPositionMs() == 2080, "resume has no clock jump");
        check(end == 4101 && events.get(events.size()-1).getEnded()
                && events.stream().filter(PlaybackProgress::getEnded).count() == 1, "end only after PCM tail drains");
        cancel.set(true);
        events.clear();
        player[0].play(new AtmosConfig(), new LocalFile(), device);
        check(events.isEmpty(), "cancel does not advance queue");

        // Run the same hook callbacks with the real desktop decoder and a one-block delayed sink.
        var registry = new NowPlayingChecks.Registry();
        var owner = new NowPlayingChecks.Owner();
        var original = owner.player.media2Player;
        original.position = 512;
        original.length = 4096;
        var stop = new AtomicBoolean();
        try (var bridge = new NowPlayingBridge(registry, NowPlayingChecks.hostLoader())) {
            bridge.install();
            registry.call(owner, "getCurrentPosition");
            var linked = new IndependentPlayback(stop, progress -> {
                if (progress.getPaused() || progress.getEnded()) return;
                try {
                    long heardMs = (Long)registry.call(owner, "getCurrentPosition").getResult();
                    long lyricUs = (Long)registry.call(original.player, "getCurrentPositionExact").getResult();
                    if (heardMs != progress.getPositionMs() || lyricUs != progress.getPositionUs())
                        throw new AssertionError("UI and lyric clocks diverged");
                    events.add(progress);
                } catch (Exception e) { throw new AssertionError(e); }
            });
            bridge.bind(bridge.capture(), 4096, linked, stop, () -> stop.set(true), gain -> kotlin.Unit.INSTANCE);
            linked.play(new AtmosConfig(), new LocalFile(), new Device());
            check(events.size() > 20 && events.get(0).getPositionMs() == 512 &&
                    events.get(events.size()-1).getPositionMs() > 3900, "native UI advances from consumed local PCM with original paused");
            bridge.finish(linked, true, false);
            check(original.lastSeek == 4096 && owner.plays == 1, "local JOC tail handed back exactly once");
        }
    }

    private static void testPipeline(String samples) throws Exception {
        byte[] data = readSample(samples, "joc.lifecycle.ec3");
        for (int size : new int[]{997, 8192}) {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            ByteBuffer bytes = ByteBuffer.allocate(1536 * 8).order(ByteOrder.LITTLE_ENDIAN);
            AtomicBoolean cancel = new AtomicBoolean();
            InputStream source = new ByteArrayInputStream(data) {
                @Override public int read(byte[] b, int off, int len) {
                    return super.read(b, off, Math.min(size, len));
                }
            };
            long frames = new AtmosPipeline(new AtmosConfig()).render(source, cancel, (pcm, count) -> {
                bytes.clear();
                for (int i = 0; i < count * 2; i++) bytes.putFloat(pcm[i]);
                hash.update(bytes.flip());
            });
            String digest = java.util.HexFormat.of().formatHex(hash.digest());
            System.out.println("  [pipeline] " + frames + " frames, sha256=" + digest);
            check(frames == 196863, "prebuffer and final drain preserve the tail");
            check(digest.equals(REFERENCE_PCM_SHA256), "full pipeline PCM matches reference");
        }
        AtomicBoolean stop = new AtomicBoolean();
        long count = new AtmosPipeline(new AtmosConfig()).render(new ByteArrayInputStream(data), stop,
            (pcm, n) -> stop.set(true));
        check(count == 1536, "cancellation does not drain stale frames");
        AtmosConfig loud = AtmosConfig.decode("lfeDualMono=true\noutputGainDb=6".getBytes(StandardCharsets.UTF_8));
        float[] peak = {0f};
        count = new AtmosPipeline(loud).render(new ByteArrayInputStream(data, 0, 8 * AU), new AtomicBoolean(),
            (pcm, n) -> {
                for (int i = 0; i < n * 2; i++) peak[0] = Math.max(peak[0], Math.abs(pcm[i]));
            });
        check(count == 8 * 1536 + 255 && peak[0] > 0.95f && peak[0] <= 1f, "short LFE render is limited");
        try {
            byte[] plain = readSample(samples, "sine-1000hz-48k-3frames.ec3");
            new AtmosPipeline(new AtmosConfig()).render(new ByteArrayInputStream(plain), new AtomicBoolean(),
                (pcm, n) -> { throw new AssertionError("unexpected plain EC3 output"); });
            throw new AssertionError("expected plain EC3 rejection");
        } catch (OpenJocException expected) {
            check(expected.getMessage().contains("NOT_JOC"), "plain E-AC-3 never reaches sink");
        }
    }

    // ---------------------------------------------------------------- takeover (pure JVM)

    private static final TakeoverAction MUTE = TakeoverAction.Mute.INSTANCE;
    private static final TakeoverAction PAUSE = TakeoverAction.Pause.INSTANCE;
    private static final TakeoverAction RESUME = TakeoverAction.Resume.INSTANCE;

    /** The host-independent half of the playback takeover; no Android class is touched. */
    private static void testTakeover() throws Exception {
        testHostDex();
        testTakeoverMachine();
        testAudioOutputPolicy();
        testTakeoverSettings();
        testStreamAudio();
        testAtmosTrackStream();
        testAtmosCursor();
        testTakeoverMachineStreams();
        testFollowerAndClock();
        testTrackCache();
        testCacheWriter();
        testClientCache();
        testClientStreaming(false);
        testPrefetch();
    }

    /**
     * The track after the one playing, received ahead of time: kept while it is wanted and
     * handed over as it is, with all that arrived. The controller only opens and closes
     * around it, so what is decided here is what happens on the device.
     */
    private static void testPrefetch() {
        System.out.println("  [takeover] the next track, received ahead of time");
        AtmosPrefetch slot = new AtmosPrefetch();
        check(!slot.receiving("1") && slot.getStream() == null && slot.release("1") == null && slot.release() == null
                && slot.unwanted("1", "2") == null,
            "nothing is received ahead of time at first");

        // Half received while its turn has not come: wanted while its track is next, while its
        // track has just come up, and while the host is not known; nowhere else.
        AtmosTrackStream next = new AtmosTrackStream("2");
        receive(next, 30);
        check(slot.keep("2", next) == null && slot.getStream() == next && slot.receiving("2") && !slot.receiving("3"),
            "a stream received ahead of time is kept for its own track");
        check(slot.release("3") == null && slot.getStream() == next, "a request for another track leaves it where it is");
        check(slot.unwanted("1", "2") == null && slot.unwanted("2", "3") == null && slot.unwanted(null, "2") == null
                && slot.unwanted(null, null) == null && slot.getStream() == next,
            "it stays while its track is next, while its track has just come up, and while the host is not known");
        check(slot.unwanted("1", "3") == next && slot.getStream() == null && !slot.receiving("2"),
            "and is let go of once its track is neither playing nor next");
        next.close();

        // The hand-over: the very stream, with everything that arrived, and nothing left behind.
        AtmosTrackStream part = new AtmosTrackStream("4");
        byte[] arrived = ec3Frames(3072, 50);
        part.append(arrived, 0, sizes(3072, 40), 40);
        slot.keep("4", part);
        long opening = System.nanoTime();
        AtmosTrackStream handed = slot.release("4");
        check(handed == part && handed.getFrameCount() == 40 && !handed.getComplete() && System.nanoTime() - opening < 20_000_000L,
            "its track's request is handed the very stream, with what arrived, at once: " + handed);
        check(Arrays.equals(sample(handed, 0), Arrays.copyOfRange(arrived, 0, 3072))
                && Arrays.equals(sample(handed, 39), Arrays.copyOfRange(arrived, 39 * 3072, 40 * 3072)),
            "every sample that arrived is there, intact");
        check(slot.getStream() == null && slot.release("4") == null && !slot.receiving("4") && slot.unwanted("4", "5") == null,
            "and nothing of it stays behind");
        part.append(arrived, 40 * 3072, sizes(3072, 10), 10);
        check(part.getFrameCount() == 50 && Arrays.equals(sample(part, 49), Arrays.copyOfRange(arrived, 49 * 3072, 50 * 3072)),
            "the receiver goes on appending to it after the hand-over");
        part.close();

        // Arrived whole while it waited: the cache has its asset, so nothing is needed from it
        // and nothing is started again.
        AtmosTrackStream whole = new AtmosTrackStream("5");
        receive(whole, 5);
        whole.finish();
        slot.keep("5", whole);
        check(!slot.receiving("5") && slot.unwanted("1", "5") == whole && slot.getStream() == null,
            "a stream that arrived whole is let go of at once");
        whole.close();

        // Failed or closed while it waited: handed over to be dropped, and never kept.
        AtmosTrackStream broken = new AtmosTrackStream("6");
        receive(broken, 3);
        broken.fail(new IOException("线路中断"));
        slot.keep("6", broken);
        check(!slot.receiving("6") && slot.release("6") == broken && slot.release("6") == null,
            "one that failed is handed over to be dropped by whoever asks for its track");
        broken.close();
        AtmosTrackStream shut = new AtmosTrackStream("7");
        receive(shut, 3);
        slot.keep("7", shut);
        shut.close();
        check(!slot.receiving("7") && slot.unwanted("1", "7") == shut && slot.getStream() == null, "one that was closed while it waited is let go of");
        AtmosTrackStream absent = new AtmosTrackStream("8");
        absent.fail(new AtmosUnavailableException("曲目没有杜比全景声版本"));
        slot.keep("8", absent);
        check(slot.unwanted("1", "8") == absent && slot.getStream() == null, "and so is one whose track has no Atmos rendition");

        // Another track is next now: the first one is handed back to be closed.
        AtmosTrackStream first = new AtmosTrackStream("9");
        receive(first, 2);
        AtmosTrackStream second = new AtmosTrackStream("10");
        slot.keep("9", first);
        check(slot.keep("10", second) == first && slot.getStream() == second && slot.receiving("10"), "receiving another track hands the first one back");
        check(slot.keep("10", second) == null && slot.getStream() == second, "keeping the same stream again replaces nothing");
        check(slot.release() == second && slot.getStream() == null && !slot.receiving("10"), "and all of it is let go of at once when asked");
        first.close();
        second.close();
        try {
            slot.keep("11", new AtmosTrackStream("12"));
            throw new AssertionError("FAILED: a stream was kept under another track's id");
        } catch (IllegalArgumentException expected) {
            check(slot.getStream() == null, "a stream is kept under its own track id only");
        }
    }

    private static String fixture(String name) {
        return System.getProperty("atmos.fixtures", "tests/fixtures") + "/" + name;
    }

    private static List<String> sorted(List<String> values) {
        ArrayList<String> copy = new ArrayList<>(values);
        Collections.sort(copy);
        return copy;
    }

    private static List<String> names(List<HostClass> types) {
        ArrayList<String> out = new ArrayList<>();
        for (HostClass type : types) out.add(type.getName());
        return out;
    }

    private static HostMethod method(HostClass type, String name) {
        for (HostMethod member : type.getMethods()) {
            if (member.getName().equals(name) && !member.isConstructor()) return member;
        }
        return null;
    }

    private static void testHostDex() throws Exception {
        System.out.println("  [takeover] structural DEX lookups");
        Path dex = Paths.get(fixture("hostdex/classes.dex"));
        check(Files.isRegularFile(dex), "host DEX fixture is present (" + dex.toAbsolutePath() + ")");
        byte[] image = Files.readAllBytes(dex);
        HostDexIndex index = HostDexIndex.Companion.read(List.of(image));
        String root = "fixture.Fixture$";
        int classes = index.getClassCount();
        check(classes == 20, "every class of the fixture is indexed: " + classes);
        check(sorted(names(index.implementationsOf(root + "AudioSink"))).equals(sorted(List.of(
                root + "ExtendedSink", root + "ExtendedSinkImpl", root + "DefaultAudioSink", root + "ForwardingAudioSink"))),
            "sinks are found through the interface, including an interface extending it");
        check(sorted(names(index.hookableImplementationsOf(root + "AudioSink"))).equals(sorted(List.of(
                root + "DefaultAudioSink", root + "ForwardingAudioSink", root + "ExtendedSinkImpl"))), "interfaces are not hookable");
        check(index.clazz(root + "AudioSink").isAbstract() && index.clazz(root + "ExtendedSink").isAbstract()
                && !index.clazz(root + "DefaultAudioSink").isAbstract(), "interfaces are marked abstract");

        List<String> renderers = new ArrayList<>();
        List<String> hooked = new ArrayList<>();
        for (HostClass type : index.audioRenderers(root + "BaseRenderer", root + "MediaClock")) {
            renderers.add(type.getName());
            if (type.getMessageHandler() != null) hooked.add(type.getName());
        }
        check(!names(index.subclassesOf(root + "BaseRenderer")).contains(root + "StandaloneClock"),
            "a clock outside the renderer hierarchy is not a renderer");
        check(sorted(renderers).equals(sorted(List.of(root + "MediaCodecAudioRenderer", root + "SubRenderer", root + "SVAudioRendererV2"))),
            "audio renderers are BaseRenderer subclasses that are a MediaClock, not the video renderer: " + renderers);
        check(sorted(hooked).equals(sorted(List.of(root + "MediaCodecAudioRenderer", root + "SVAudioRendererV2"))),
            "handleMessage is hooked where it is declared (public, non-static, int + Object); a subclass is covered through its superclass");
        check(index.clazz(root + "BaseRenderer").getMessageHandler() != null
                && index.clazz(root + "SubRenderer").getMessageHandler() == null
                && index.clazz(root + "SVAudioRendererV2").getMessageHandler().getReturnType().equals("V"),
            "a renderer that only inherits handleMessage has no handler of its own");

        HostClass codec = index.clazz(root + "MediaCodecAudioRenderer");
        HostMethod handle = method(codec, "handleMessage");
        check(handle.isPublic() && !handle.isStatic() && !handle.isConstructor() && handle.getReturnType().equals("V")
                && handle.getParameterTypes().equals(List.of("I", "java.lang.Object")), "method shape: " + handle.getName());
        check(method(index.clazz(root + "CookieStoreInterface"), "getCookieForUser").getParameterTypes()
                .equals(List.of("java.lang.String", "J")), "parameters keep primitive descriptors and JVM type names");
        List<HostMethod> constructors = new ArrayList<>();
        for (HostMethod member : codec.getMethods()) if (member.isConstructor()) constructors.add(member);
        check(constructors.size() == 1 && !constructors.get(0).isPublic() && !constructors.get(0).isStatic(),
            "constructors are recognised, with their access");
        check(method(codec, "MSG_SET_VOLUME") == null && method(codec, "volume") == null, "fields are not methods");
        HostClass facade = index.clazz(root + "Facade");
        check(method(facade, "self").isStatic() && !method(facade, "self").isPublic() && !method(facade, "j").isStatic()
                && method(facade, "j").getReturnType().equals("java.lang.String") && method(facade, "a").getParameterTypes().isEmpty(),
            "static, public and return types are read");
        check(index.findStoreFacade().getName().equals(root + "Facade"),
            "the facade is the class with the most store accessors; a two-accessor decoy loses");
        List<Pair<HostClass, HostMethod>> factories = index.staticFactories(root + "Facade");
        check(factories.size() == 1 && factories.get(0).getFirst().getName().equals(root + "Factory")
                && factories.get(0).getSecond().getName().equals("p"),
            "the public static no-argument method returning the facade is unique: " + factories.size());
        List<HostMethod> keyStore = index.accessors(index.clazz(root + "Facade"), root + "EncryptedKeyStoreInterface");
        check(keyStore.size() == 1 && keyStore.get(0).getName().equals("f"), "the accessor of a store interface is found by return type");
        check(HostDexIndex.Companion.read(List.of(new byte[300])).getClassCount() == 0, "an image that is not DEX is skipped");
        check(HostDexIndex.Companion.read(List.of(image, image)).getClassCount() == classes, "duplicate class definitions are merged");
        check(HostDexIndex.Companion.fromApks(List.of(new File("missing-" + System.nanoTime() + ".apk"))).getClassCount() == 0,
            "a missing APK is skipped");
    }

    private static HostState host(String trackId, long positionMs, boolean advancing) {
        return new HostState(trackId, positionMs, advancing, 0.8f, null);
    }

    private static AtmosTrack dummyTrack() {
        return new AtmosTrack(new byte[4096], new int[]{4096});
    }

    private static TakeoverAction.Resolve lastResolve(List<TakeoverAction> log) {
        for (int index = log.size() - 1; index >= 0; index--) {
            if (log.get(index) instanceof TakeoverAction.Resolve) return (TakeoverAction.Resolve) log.get(index);
        }
        return null;
    }

    /** Brings [machine] from idle to active for [trackId] and checks every step on the way. */
    private static int activate(TakeoverMachine machine, List<TakeoverAction> log, String trackId) {
        log.clear();
        machine.tick(true, null, host(trackId, 30_000, true));
        TakeoverAction.Resolve resolve = lastResolve(log);
        check(log.size() == 1 && resolve != null && resolve.getTrackId().equals(trackId)
                && machine.getPhase() == TakeoverMachine.Phase.RESOLVING, "a playing track is resolved: " + log);
        int generation = resolve.getGeneration();
        log.clear();
        machine.tick(true, null, host(trackId, 30_200, true));
        check(log.isEmpty(), "nothing happens while the track loads");
        machine.resolved(generation, dummyTrack(), null);
        log.clear();
        machine.tick(true, null, host(trackId, 30_400, true));
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Start
                && ((TakeoverAction.Start) log.get(0)).getPositionMs() == 30_400
                && machine.getPhase() == TakeoverMachine.Phase.STARTING, "a decrypted track starts at the host position: " + log);
        log.clear();
        machine.tick(true, null, host(trackId, 30_600, true));
        check(log.isEmpty(), "the start is not repeated while the engine comes up");
        machine.started(true, null);
        check(log.size() == 1 && log.get(0) == MUTE && machine.getPhase() == TakeoverMachine.Phase.ACTIVE,
            "the host is muted once the engine is up: " + log);
        log.clear();
        return generation;
    }

    private static void testAudioOutputPolicy() throws Exception {
        AtmosFollower follower = new AtmosFollower(AtmosFollower.RESYNC_SAMPLES, AtmosFollower.HOLD_SAMPLES);
        long written = 6144, played = 0;
        for (int ms = 0; ms < 60000; ms += 5) {
            long remaining = PlaybackSafety.queued(written, played);
            if (remaining <= 0 || remaining > AtmosFollower.HOLD_SAMPLES + 1536)
                throw new AssertionError("output starvation or overflow at " + ms);
            if (follower.next(played, remaining, ms * 48L) == AtmosFollower.Step.RENDER) written += 1536;
            played += 240;
        }
        check(written > 2880000 && written - played < 10000, "60 s of bounded playback with cumulative writes");
        check(PlaybackSafety.queued(9216, 9216) == 0 && PlaybackSafety.queued(2, 3) == 0, "drained output");
        check(PlaybackSafety.route(true, false, null, true) == PlaybackSafety.Route.PRELOAD, "preload needs no route");
        check(PlaybackSafety.route(true, true, null, false) == PlaybackSafety.Route.WAIT, "wait while muted");
        check(PlaybackSafety.route(true, true, null, true) == PlaybackSafety.Route.REJECT, "route timeout");
        check(PlaybackSafety.route(true, true, false, false) == PlaybackSafety.Route.REJECT, "speaker blocked");
        check(PlaybackSafety.route(true, true, true, true) == PlaybackSafety.Route.ALLOW, "confirmed headphones");
        check(PlaybackSafety.route(false, true, null, true) == PlaybackSafety.Route.ALLOW, "unrestricted output");

        VolumeDispatch dispatch = new VolumeDispatch();
        Object a = new Object(), b = new Object();
        AtomicBoolean foreign = new AtomicBoolean();
        try {
            dispatch.send(a, () -> {
                check(dispatch.owns(a) && !dispatch.owns(b), "renderer identity independent of Float boxing");
                Thread other = new Thread(() -> foreign.set(dispatch.owns(a)));
                other.start();
                try { other.join(); } catch (InterruptedException e) { throw new AssertionError(e); }
                dispatch.send(b, () -> check(dispatch.owns(b), "nested dispatch"));
                check(dispatch.owns(a), "nested dispatch restored");
                throw new IllegalStateException();
            });
        } catch (IllegalStateException expected) {}
        check(!dispatch.owns(a) && !foreign.get(), "foreign and exceptional callbacks are not injected");

        PlaybackSession.Snapshot snap = new PlaybackSession.Snapshot(1, 1, null, List.of(Mode.HIGH),
                java.util.Map.of(), PlaybackSession.ControlMode.AUTOMATIC, true, Mode.HIGH, null,
                false, false, null, null, false, null, null);
        Settings.Route stereo = Settings.defaults().effective(Settings.Scene.WIFI).toggle(Mode.HIGH, true);
        Settings.Route both = stereo.toggle(Mode.ATMOS, true);
        check(StreamSelection.softwareAtmosBlock(snap, null) == null, "quality feature off");
        check(StreamSelection.softwareAtmosBlock(snap, stereo) != null, "disabled Atmos");
        check(StreamSelection.softwareAtmosBlock(snap, both) != null, "higher-ranked available stereo");
        check(StreamSelection.softwareAtmosBlock(snap, both.move(1,0)) == null, "Atmos first");
        for (PlaybackSession.ControlMode mode : List.of(PlaybackSession.ControlMode.MANUAL,
                PlaybackSession.ControlMode.NATIVE_BYPASS, PlaybackSession.ControlMode.NATIVE)) {
            PlaybackSession.Snapshot blocked = new PlaybackSession.Snapshot(1, 1, null, List.of(Mode.HIGH),
                    java.util.Map.of(), mode, false, null, Mode.HIGH, false, false, null, null, false,
                    null, null, mode == PlaybackSession.ControlMode.NATIVE);
            check(StreamSelection.softwareAtmosBlock(blocked, both.move(1,0)) != null, "manual, bypass or Sing: " + mode);
        }
        MenuPlaybackSnapshot nativeView = MenuPlaybackSnapshot.Companion.empty();
        MenuPlaybackSnapshot display = MenuIntegration.displayFormat(nativeView, true);
        check(display.renderedFormat.tier == MenuQualityTier.ATMOS && display.renderedFormat.sampleRateHz == 48000,
                "badge reports software renderer");
        check(MenuIntegration.displayFormat(nativeView, false) == nativeView && !nativeView.renderedFormat.active,
                "no stale software badge");
    }

    private static void testTakeoverMachine() {
        System.out.println("  [takeover] state machine");
        List<TakeoverAction> log = new ArrayList<>();
        TakeoverMachine machine = new TakeoverMachine(actions -> {
            log.addAll(actions);
            return Unit.INSTANCE;
        });
        machine.tick(false, "强开杜比已关闭", host("1", 0, true));
        check(log.isEmpty() && machine.getPhase() == TakeoverMachine.Phase.IDLE && machine.getStatus().equals("强开杜比已关闭"),
            "switched off: the host is left alone and the reason is shown");
        machine.tick(true, null, host(null, -1, false));
        check(log.isEmpty() && machine.getStatus().equals("等待播放"), "nothing to do while the host plays nothing readable");

        // No Atmos rendition: one attempt per track, then the host keeps it.
        machine.tick(true, null, host("1", 1000, true));
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Resolve
                && ((TakeoverAction.Resolve) log.get(0)).getGeneration() == 1, "the first track is resolved");
        machine.resolved(0, dummyTrack(), null);
        check(machine.getPhase() == TakeoverMachine.Phase.RESOLVING, "the result of an earlier request is ignored");
        machine.resolved(1, null, new AtmosUnavailableException("曲目没有杜比全景声版本"));
        check(machine.getPhase() == TakeoverMachine.Phase.IDLE && machine.getStatus().contains("杜比全景声"),
            "a track without Atmos falls back and the reason is shown");
        log.clear();
        for (int step = 0; step < 5; step++) machine.tick(true, null, host("1", 1000 + step * 200, true));
        check(log.isEmpty() && machine.getStatus().contains("杜比全景声"), "a track that fell back is not resolved again");
        machine.resolved(1, dummyTrack(), null);
        check(machine.getPhase() == TakeoverMachine.Phase.IDLE, "a late result of a fallen-back track is ignored");

        // An engine that cannot start is remembered the same way.
        machine.tick(true, null, host("2", 0, true));
        int second = lastResolve(log).getGeneration();
        machine.resolved(second, dummyTrack(), null);
        log.clear();
        machine.tick(true, null, host("2", 200, true));
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Start, "the second track starts");
        log.clear();
        machine.started(false, "音频引擎启动失败");
        check(log.isEmpty() && machine.getPhase() == TakeoverMachine.Phase.IDLE && machine.getStatus().equals("音频引擎启动失败"),
            "a failed start falls back with its reason");
        log.clear();
        machine.tick(true, null, host("2", 400, true));
        check(log.isEmpty(), "a track whose engine failed is not retried");

        // Headphones removed in the middle of a takeover: the host gets its sound back at once.
        int generation = activate(machine, log, "3");
        check(generation == 3, "generations count up: " + generation);
        machine.tick(true, null, host("3", 31_000, true));
        check(log.size() == 2 && log.get(0) == RESUME && ((TakeoverAction.SetVolume) log.get(1)).getVolume() == 0.8f,
            "while playing, the engine follows the host volume");
        log.clear();
        machine.tick(true, null, host("3", 31_000, false));
        check(log.size() == 2 && log.get(0) == PAUSE, "host paused: the engine pauses and the host stays muted");
        log.clear();
        machine.tick(false, "请先连接耳机", host("3", 31_000, false));
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Stop
                && "请先连接耳机".equals(((TakeoverAction.Stop) log.get(0)).getReason())
                && machine.getPhase() == TakeoverMachine.Phase.IDLE,
            "headphones removed: the engine stops and the reason is kept: " + log);

        // The same track is taken over again once the blocker is gone.
        activate(machine, log, "3");
        machine.tick(true, null, host(null, -1, false));
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Stop, "host stopped: the engine stops");

        // Track change while active: release, then resolve the new track in the same step.
        activate(machine, log, "3");
        log.clear();
        machine.tick(true, null, host("4", 0, true));
        check(log.size() == 2 && log.get(0) instanceof TakeoverAction.Stop && log.get(1) instanceof TakeoverAction.Resolve
                && ((TakeoverAction.Resolve) log.get(1)).getTrackId().equals("4"),
            "a new track is resolved only after the old one is released: " + log);

        // The render thread died: release and remember.
        machine.resolved(lastResolve(log).getGeneration(), dummyTrack(), null);
        machine.tick(true, null, host("4", 200, true));
        machine.started(true, null);
        log.clear();
        machine.engineStopped("解码失败", true);
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Stop
                && machine.getPhase() == TakeoverMachine.Phase.IDLE && machine.getStatus().equals("解码失败"),
            "an engine failure releases the host and is shown");
        log.clear();
        machine.tick(true, null, host("4", 400, true));
        check(log.isEmpty(), "a track whose renderer died is not retried");

        // Headphones pulled out: the engine ends, but the track is not to blame.
        activate(machine, log, "7");
        log.clear();
        machine.engineStopped("当前输出未路由到耳机", false);
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Stop
                && machine.getPhase() == TakeoverMachine.Phase.IDLE && machine.getStatus().equals("当前输出未路由到耳机"),
            "a listener-caused failure releases the host and is shown");
        machine.tick(true, null, host("7", 400, true));
        check(log.size() == 2 && log.get(1) instanceof TakeoverAction.Resolve,
            "and the same track is taken over again once the cause is gone");
        check(machine.shutdown().size() == 1, "the walk on from there is released too");

        // Prefetch: once per track, never for a track that fell back.
        activate(machine, log, "5");
        machine.tick(true, null, new HostState("5", 1000, true, 1f, "6"));
        check(log.size() == 3 && log.get(2) instanceof TakeoverAction.Prefetch
                && ((TakeoverAction.Prefetch) log.get(2)).getTrackId().equals("6"), "the next track is prefetched once: " + log);
        log.clear();
        machine.tick(true, null, new HostState("5", 1200, true, 1f, "6"));
        check(log.size() == 2 && log.get(1) instanceof TakeoverAction.SetVolume, "but only once");
        log.clear();
        machine.tick(true, null, new HostState("5", 1400, true, 1f, "2"));
        check(log.size() == 2, "and never for a track that fell back");

        List<TakeoverAction> shutdown = machine.shutdown();
        check(shutdown.size() == 1 && shutdown.get(0) instanceof TakeoverAction.Stop
                && machine.getPhase() == TakeoverMachine.Phase.IDLE, "shutdown releases the host");
        check(machine.shutdown().isEmpty(), "shutdown is idempotent");
        log.clear();

        // An engine that played the item to its end hands the host back there, at the host's own
        // length. The item is left to the host's end-of-item handling until the host plays it again.
        machine.engineFinished(200_000L);
        check(log.isEmpty() && machine.getPhase() == TakeoverMachine.Phase.IDLE, "a finished report outside a takeover changes nothing");
        activate(machine, log, "8");
        log.clear();
        machine.engineFinished(200_000L);
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Stop && machine.getPhase() == TakeoverMachine.Phase.IDLE,
            "a track played to its end releases the host and is no failure");
        log.clear();
        machine.tick(true, null, host("8", 30_000, false));
        check(log.isEmpty(), "the item is left alone while the hand-back is on its way");
        // The hand-back lands on the end; the player stops there and may report the item at zero.
        machine.tick(true, null, host("8", 200_000, true));
        check(log.isEmpty(), "and is not mistaken for playing again as the host arrives at the end");
        machine.tick(true, null, host("8", 200_000, false));
        check(log.isEmpty() && machine.getStatus().equals("本曲已播放完毕"), "the ended item is not taken over again while the host is at its end");
        machine.tick(true, null, host("8", -1, false));
        machine.tick(true, null, host("8", 0, false));
        check(log.isEmpty(), "nor while the host sits stopped, at the end or at zero");
        machine.tick(true, null, host("8", 100_000, false));
        check(log.isEmpty(), "nor where a drag back left it paused");
        machine.tick(true, null, host("8", 100_400, true));
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Resolve && machine.getPhase() == TakeoverMachine.Phase.RESOLVING,
            "an item that plays again, after a drag back, is taken over again");
        machine.resolved(((TakeoverAction.Resolve) log.get(0)).getGeneration(), null, new IOException("结束"));
        machine.engineFinished(200_000L);
        check(machine.getPhase() == TakeoverMachine.Phase.IDLE && machine.getStatus().equals("结束"), "and a finished report outside a takeover changes nothing");

        // The player that stopped at the end reports the item at zero; a repeat starts from there too.
        TakeoverMachine replayed = new TakeoverMachine(actions -> { log.addAll(actions); return Unit.INSTANCE; });
        activate(replayed, log, "9");
        log.clear();
        replayed.engineFinished(180_000L);
        log.clear();
        replayed.tick(true, null, host("9", 0, false));
        check(log.isEmpty(), "an item reported at zero once it stopped is not taken for starting over");
        replayed.tick(true, null, host("9", 3000, true));
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Resolve && replayed.getPhase() == TakeoverMachine.Phase.RESOLVING,
            "an item that starts over, as on repeat, is taken over again");

        // The length was not read: nothing says where the item ended, so it is never guessed.
        TakeoverMachine blind = new TakeoverMachine(actions -> { log.addAll(actions); return Unit.INSTANCE; });
        activate(blind, log, "10");
        blind.engineFinished(-1L);
        log.clear();
        blind.tick(true, null, host("10", 3000, true));
        check(log.isEmpty(), "an item whose end is unknown is not taken over again on a guess");

        check(machine.shutdown().isEmpty(), "nothing is left to release after the walk on from an ended item");
        check(machine.shutdown().isEmpty(), "shutdown is idempotent");

        // Random walk: whatever the order of events, the host is muted exactly while the engine is
        // active, and the engine is only ever asked to pause, resume or change volume while muted.
        List<TakeoverAction> all = new ArrayList<>();
        TakeoverMachine walker = new TakeoverMachine(actions -> {
            all.addAll(actions);
            return Unit.INSTANCE;
        });
        Random random = new Random(20261213L);
        boolean muted = false;
        String current = "1";
        int takeovers = 0;
        int violations = 0;
        for (int step = 0; step < 4000; step++) {
            int before = all.size();
            boolean enabled = random.nextInt(8) != 0;
            switch (random.nextInt(10)) {
                case 0, 1, 2, 3, 4 -> {
                    if (random.nextInt(6) == 0) current = String.valueOf(random.nextInt(1000));
                    walker.tick(enabled, enabled ? null : "强开杜比已关闭", host(current, random.nextInt(200_000), random.nextBoolean()));
                }
                case 5, 6 -> {
                    TakeoverAction.Resolve pending = lastResolve(all);
                    if (pending != null) {
                        walker.resolved(pending.getGeneration(), random.nextBoolean() ? dummyTrack() : null,
                            random.nextBoolean() ? null : new IOException("网络失败"));
                    }
                }
                case 7, 8 -> walker.started(random.nextInt(4) != 0, "音频引擎启动失败");
                default -> walker.engineStopped("解码失败", true);
            }
            for (TakeoverAction action : all.subList(before, all.size())) {
                if (action == MUTE) muted = true;
                if (action instanceof TakeoverAction.Stop) muted = false;
                if (action instanceof TakeoverAction.Start) takeovers++;
                if ((action == PAUSE || action == RESUME || action instanceof TakeoverAction.SetVolume)
                        && walker.getPhase() != TakeoverMachine.Phase.ACTIVE) violations++;
            }
            if (muted != (walker.getPhase() == TakeoverMachine.Phase.ACTIVE)) violations++;
        }
        List<TakeoverAction> end = walker.shutdown();
        // Shutdown releases the host (Stop), cancels a pending request (CancelResolve) or has
        // nothing left to do; whichever it is, the host is not left muted.
        check(end.size() <= 1 && (!muted || end.size() == 1 && end.get(0) instanceof TakeoverAction.Stop),
            "the walk ends with the host released: " + end);
        check(violations == 0, "muted exactly while active through 4000 random steps: " + violations);
        check(takeovers > 20, "the walk exercised real takeovers: " + takeovers);
    }

    private static void testTakeoverSettings() throws IOException {
        AtmosConfig defaults = AtmosConfig.Companion.decode("takeover=unknown\ncacheLimitMb=nope\n".getBytes(StandardCharsets.UTF_8));
        check(!defaults.getTakeover() && defaults.getCacheLimitMb() == AtmosConfig.DEFAULT_CACHE_MB,
            "takeover is off until the user turns it on; an unreadable cache ceiling falls back to the default");
        AtmosConfig custom = AtmosConfig.Companion.decode("takeover=true\ncacheLimitMb=1024\n".getBytes(StandardCharsets.UTF_8));
        check(custom.getTakeover() && custom.getCacheLimitMb() == 1024
                && custom.getCacheLimitBytes() == 1024L * 1024L * 1024L, "takeover and the cache ceiling persist");
        check(AtmosConfig.Companion.decode(custom.encode()).getTakeover(), "a written configuration reads back");
        check(AtmosConfig.Companion.decode("cacheLimitMb=1\n".getBytes(StandardCharsets.UTF_8)).getCacheLimitMb() == AtmosConfig.MIN_CACHE_MB
                && AtmosConfig.Companion.decode("cacheLimitMb=999999\n".getBytes(StandardCharsets.UTF_8)).getCacheLimitMb() == AtmosConfig.MAX_CACHE_MB,
            "the cache ceiling is clamped to its bounds");
    }

    private static void testFollowerAndClock() {
        System.out.println("  [takeover] clock follower");
        AtmosFollower follower = new AtmosFollower(AtmosFollower.RESYNC_SAMPLES, AtmosFollower.HOLD_SAMPLES);
        check(follower.next(1000, 0, 1000) == AtmosFollower.Step.RENDER, "in step with the host: keep rendering");
        check(follower.next(1000, AtmosFollower.HOLD_SAMPLES + 1, 1000) == AtmosFollower.Step.HOLD,
            "too much queued: wait for the host clock");
        check(follower.next(1000, AtmosFollower.HOLD_SAMPLES - 1, 1000) == AtmosFollower.Step.RENDER, "inside the queue band: render");
        check(follower.next(0, 0, AtmosFollower.RESYNC_SAMPLES) == AtmosFollower.Step.RESYNC,
            "behind the host by the threshold: re-anchor");
        check(follower.next(AtmosFollower.RESYNC_SAMPLES, 0, 0) == AtmosFollower.Step.RESYNC,
            "ahead of the host (seek back): re-anchor");
        check(follower.next(0, 0, AtmosFollower.RESYNC_SAMPLES - 1) == AtmosFollower.Step.RENDER, "inside the drift band: no jump");

        // A minute of playback on a shared hardware clock: the renderer is eight times faster than
        // real time, a 60 ms scheduler stall hits every seven seconds, and the host seeks twice.
        final long block = OpenJocDecoder.SAMPLES_PER_FRAME;
        long host = 0, audible = 0, queued = block * 3;
        double progress = 0;
        int jumps = 0, dry = 0, sinceJump = 1000;
        for (int ms = 0; ms < 60_000; ms++) {
            long heard = Math.min(queued, 48);
            queued -= heard;
            audible += heard;
            host += 48;
            if (ms == 20_000) host += 5L * 48_000;            // seek forward
            if (ms == 40_000) host -= 30L * 48_000;           // seek back
            AtmosFollower.Step step = follower.next(audible, queued, host);
            if (step == AtmosFollower.Step.RESYNC) {
                jumps++;
                audible = host;                                // the engine flushes and re-anchors
                queued = 0;
                progress = 0;
                sinceJump = 0;
            }
            if (step == AtmosFollower.Step.RENDER && ms % 7000 >= 60) {
                progress += block / 8.0;
                if (progress >= block) {
                    progress -= block;
                    queued += block;
                }
            }
            if (queued == 0 && sinceJump > 40) dry++;
            sinceJump++;
        }
        check(jumps == 2, "only the two seeks re-anchor: jumps=" + jumps);
        check(dry == 0, "the output never runs dry, stalls included: dry=" + dry);
        check(Math.abs(audible - host) < AtmosFollower.RESYNC_SAMPLES,
            "the listener stays within the drift band: off by " + (audible - host) + " samples");

        HostClock clock = new HostClock();
        check(!clock.getAdvancing() && clock.positionAt(0) == -1, "no position before the first report");
        clock.sample(10_000, 1_000_000_000L);
        check(clock.positionAt(2_000_000_000L) == 10_000 && !clock.getAdvancing(),
            "a single report holds still until progress is seen");
        clock.sample(10_200, 1_200_000_000L);
        check(clock.getAdvancing() && clock.positionAt(1_200_000_000L) == 10_200
                && clock.positionAt(1_400_000_000L) == 10_400, "advancing: the position is extrapolated between reports");
        clock.sample(10_200, 1_400_000_000L);
        check(!clock.getAdvancing() && clock.positionAt(9_000_000_000L) == 10_200, "paused: the position freezes");
        clock.sample(10_500, 1_600_000_000L);
        check(clock.getAdvancing(), "resumed from the frozen position");
        clock.reset();
        check(!clock.getAdvancing() && clock.positionAt(1_600_000_000L) == -1, "reset clears the clock");
        clock.sample(-1, 1_800_000_000L);
        check(clock.positionAt(1_800_000_000L) == -1, "a report without a position clears the clock");
    }

    private static void testTrackCache() throws IOException {
        System.out.println("  [takeover] encrypted asset cache");
        File directory = Files.createTempDirectory("atmos-track-cache").toFile();
        try {
            long[] ceiling = {1024};
            AtmosTrackCache cache = new AtmosTrackCache(directory, () -> ceiling[0]);
            check(cache.get("1") == null && cache.sizeBytes() == 0, "the cache starts empty");
            long stamp = 1_700_000_000_000L;
            for (String id : new String[]{"1", "2", "3"}) {
                cache.put(id, new byte[]{1, 2, 3, 4});
                check(new File(directory, "track-" + id + ".enc").setLastModified(stamp), "timestamp of " + id);
                stamp += 60_000;
            }
            check(Arrays.equals(cache.get("1"), new byte[]{1, 2, 3, 4}) && cache.sizeBytes() == 12,
                "a stored asset comes back unchanged");
            // "1" was just read: it counts as more recently used than "2" and "3".
            check(new File(directory, "track-1.enc").setLastModified(stamp + 30_000), "timestamp of the recent read");
            ceiling[0] = 8;
            cache.put("4", new byte[]{5, 6, 7, 8});
            check(cache.get("2") == null && cache.get("3") == null && Arrays.equals(cache.get("1"), new byte[]{1, 2, 3, 4})
                    && cache.get("4") != null && cache.sizeBytes() == 8,
                "past the ceiling the least recently used assets go first (8 bytes left: " + cache.sizeBytes() + ")");
            ceiling[0] = 1024;
            cache.remove("4");
            check(cache.get("4") == null && cache.sizeBytes() == 4, "an asset can be dropped on its own");
            cache.put("5", new byte[9]);
            check(cache.get("5").length == 9 && cache.sizeBytes() == 13, "larger assets are stored");
            try {
                cache.put("x", new byte[1]);
                throw new AssertionError("FAILED: a non-numeric track id was cached");
            } catch (IllegalArgumentException expected) {
                check(true, "only numeric track ids name cache entries");
            }
            cache.clear();
            check(cache.sizeBytes() == 0 && cache.get("1") == null && directory.listFiles().length == 0,
                "clearing removes every asset: " + cache.sizeBytes() + " bytes, " + List.of(directory.list()));
        } finally {
            deleteRecursively(directory);
        }
    }

    private static void testClientCache() throws Exception {
        System.out.println("  [client] cached assets");
        Recording recording = new Recording();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", recording);
        server.start();
        File cacheDirectory = Files.createTempDirectory("atmos-asset-cache").toFile();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            recording.base = base;
            AtmosEndpoints endpoints = new AtmosEndpoints(base + "/v1/play/assets",
                base + "/WebObjects/MZPlay.woa/wa/acquireWebPlaybackLicense", "https://music.apple.com");
            byte[] key = new byte[16];
            AtmosTrackCache cache = new AtmosTrackCache(cacheDirectory, () -> 1024L * 1024L);
            Function2<byte[], byte[], AtmosTrack> lenient = new Function2<byte[], byte[], AtmosTrack>() {
                @Override public AtmosTrack invoke(byte[] contentKey, byte[] encrypted) {
                    if (!Arrays.equals(contentKey, key)) throw new AssertionError("FAILED: decryptor did not receive the license content key");
                    // Anything but the fixture asset decrypts to garbage, the way a wrong key would.
                    return Arrays.equals(encrypted, TRACK_BYTES) ? new AtmosTrack(ec3Frames(3072, 1), new int[]{3072})
                        : new AtmosTrack(new byte[4096], new int[]{4096});
                }
            };
            AppleMusicAtmosClient client = new AppleMusicAtmosClient(new AtmosCredentials(DEV_TOKEN, MUT_TOKEN),
                "AMPlusPlus-Atmos-Check/1", new AtmosHttp(3000, 3000, 1024L * 1024L, neverCancelled()), endpoints,
                recordingExchange(key, new ArrayList<>()), lenient, cache,
                contentKey -> new BufferingStreamDecryptor(contentKey, lenient));

            check(client.resolve("7", AtmosChecks::stage).getTrack().getLooksLikeEc3(), "first playback resolves");
            check(recording.requests.size() == 5 && Arrays.equals(cache.get("7"), TRACK_BYTES),
                "the first playback downloads the asset and caches the ciphertext: " + cache.sizeBytes() + " bytes");
            recording.requests.clear();
            check(client.resolve("7", AtmosChecks::stage).getTrack().getLooksLikeEc3(), "second playback resolves");
            check(recording.requests.size() == 4 && recording.requests.get(3).startsWith("POST ")
                    && recording.requests.stream().noneMatch(request -> request.startsWith("GET /aa/bb/9/5/aa/song.m4a")),
                "a cached playback skips the download but still asks for the licence: " + recording.requests.size() + " requests");

            // A damaged cache entry plus garbage on the wire.
            recording.garbageAsset = true;
            Files.write(new File(cacheDirectory, "track-7.enc").toPath(), new byte[]{1, 2, 3});
            recording.requests.clear();
            try {
                client.resolve("7", AtmosChecks::stage);
                throw new AssertionError("FAILED: an asset that does not decrypt to E-AC-3 was accepted");
            } catch (IOException expected) {
                check(expected.getMessage().contains("E-AC-3"), "garbage is refused with a readable reason: " + expected.getMessage());
            }
            check(recording.requests.size() == 5 && cache.get("7") == null,
                "a damaged cache entry is dropped and downloaded again, and garbage is not cached");
            recording.garbageAsset = false;
            recording.requests.clear();
            check(client.resolve("7", AtmosChecks::stage).getTrack().getLooksLikeEc3() && recording.requests.size() == 5
                    && Arrays.equals(cache.get("7"), TRACK_BYTES), "the next playback downloads the good asset again");

            // The track after the one playing is received like the one playing, never as a whole
            // first: samples come out while it arrives, licence included, and the asset is cached
            // once it is whole.
            recording.requests.clear();
            AtmosTrackStream ahead = client.open("8", AtmosChecks::stage);
            ahead.awaitEnd();
            check(ahead.getFailure() == null && ahead.getComplete() && ahead.getFrameCount() == 1 && ahead.getLooksLikeEc3()
                    && recording.requests.size() == 5 && recording.requests.stream().anyMatch(request -> request.startsWith("POST "))
                    && Arrays.equals(cache.get("8"), TRACK_BYTES),
                "the next track is received like the one playing, and its asset is cached once whole: " + recording.requests.size() + " requests");
            ahead.close();
            check(cache.has("8") && !cache.has("9") && cache.get("9") == null, "whether an asset is cached is told without reading it");
            recording.masterMode = "stereo";
            AtmosTrackStream plain = client.open("9", AtmosChecks::stage);
            plain.awaitEnd();
            check(plain.getFailure() instanceof AtmosUnavailableException && plain.getFrameCount() == 0 && !cache.has("9"),
                "a track without an Atmos rendition fails while it is received and caches nothing: " + plain.getFailure());
            plain.close();
        } finally {
            server.stop(0);
            deleteRecursively(cacheDirectory);
        }
    }

    private static List<String> installed(File base) throws IOException {
        ArrayList<String> names = new ArrayList<>();
        try (var files = Files.walk(base.toPath())) {
            for (Path path : files.filter(Files::isRegularFile).toList()) names.add(path.getFileName().toString());
        }
        Collections.sort(names);
        return names;
    }

    private static File installedLibrary(File base, String name) throws IOException {
        try (var files = Files.walk(base.toPath())) {
            return files.filter(Files::isRegularFile).filter(path -> path.getFileName().toString().equals(name)).findFirst().orElseThrow()
                .toFile();
        }
    }

    private static String packText(ZipFile pack, String name) throws IOException {
        try (InputStream input = pack.getInputStream(pack.getEntry(name))) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void testRuntime(File zip) throws Exception {
        File directory = Files.createTempDirectory("atmos-install").toFile();
        try {
            AtmosRuntimeManager manager = new AtmosRuntimeManager(directory);
            check(!manager.isInstalled(), "runtime starts absent");
            check(zip.length() == AtmosRuntimeManager.RUNTIME_SIZE_BYTES,
                "the pack has the pinned size (" + zip.length() + " B)");
            try (ZipFile pack = new ZipFile(zip)) {
                ArrayList<String> entries = new ArrayList<>();
                for (ZipEntry entry : Collections.list(pack.entries())) entries.add(entry.getName());
                Collections.sort(entries);
                check(entries.equals(List.of("arm64-v8a/" + AtmosRuntimeManager.AMDL_LIBRARY,
                        "arm64-v8a/" + AtmosRuntimeManager.OPENJOC_LIBRARY, "licenses/AMDL/LICENSE",
                        "licenses/OpenJOC/LICENSE", "licenses/OpenJOC/THIRD_PARTY_NOTICES.md", "manifest.json")),
                    "the pack holds both libraries with their licence texts: " + entries);
                check(packText(pack, "licenses/AMDL/LICENSE").contains("GNU GENERAL PUBLIC LICENSE")
                        && packText(pack, "licenses/OpenJOC/LICENSE").contains("Apache License"),
                    "the GPL-3.0 and Apache-2.0 texts travel inside the pack");
                Object manifest = MiniJson.INSTANCE.parse(packText(pack, "manifest.json"));
                check(AtmosRuntimeManager.AMDL_SHA256.equals(MiniJsonKt.atPath(manifest, "libraries",
                        "arm64-v8a/" + AtmosRuntimeManager.AMDL_LIBRARY, "sha256"))
                        && AtmosRuntimeManager.OPENJOC_SHA256.equals(MiniJsonKt.atPath(manifest, "libraries",
                        "arm64-v8a/" + AtmosRuntimeManager.OPENJOC_LIBRARY, "sha256")),
                    "the manifest's digests are the ones the manager pins");
            }
            try (InputStream input = Files.newInputStream(zip.toPath())) {
                manager.install(input, new AtomicBoolean(), percent -> Unit.INSTANCE);
            }
            check(manager.isInstalled(), "verified arm64 runtime installed");
            check(installed(directory).equals(List.of(AtmosRuntimeManager.AMDL_LIBRARY, AtmosRuntimeManager.OPENJOC_LIBRARY)),
                "both libraries are installed and nothing else is left behind: " + installed(directory));

            byte[] corrupt = Files.readAllBytes(zip.toPath());
            corrupt[500] ^= 1;
            try {
                manager.install(new ByteArrayInputStream(corrupt), new AtomicBoolean(), percent -> Unit.INSTANCE);
                throw new AssertionError("corrupt archive accepted");
            } catch (IllegalStateException expected) {
                check(manager.isInstalled(), "corrupt replacement preserves working copy");
            }
            AtomicBoolean cancel = new AtomicBoolean();
            try (InputStream input = Files.newInputStream(zip.toPath())) {
                manager.install(input, cancel, percent -> {
                    cancel.set(true);
                    return Unit.INSTANCE;
                });
                throw new AssertionError("installation continued after cancellation");
            } catch (IllegalStateException expected) {
                check(manager.isInstalled(), "cancelled replacement preserves working copy");
            }

            // Each library on its own: damaged on disk, rejected, repaired by the pack. The installed
            // copy is read-only, so the replacement has to deal with it (Windows will not move over it).
            for (String name : new String[]{AtmosRuntimeManager.AMDL_LIBRARY, AtmosRuntimeManager.OPENJOC_LIBRARY}) {
                File lib = installedLibrary(directory, name);
                check(!lib.canWrite(), name + ": an installed library is read-only");
                lib.setWritable(true);
                Files.write(lib.toPath(), new byte[]{1});
                check(!manager.isInstalled(), name + ": a damaged cached library is rejected");
                try (InputStream input = Files.newInputStream(zip.toPath())) {
                    manager.install(input, new AtomicBoolean(), percent -> Unit.INSTANCE);
                }
                check(manager.isInstalled(), name + ": installing the pack again repairs the damage");
                check(!lib.canWrite() && lib.canExecute(), name + ": the repaired copy is read-only and executable again");
            }
            check(installed(directory).size() == 2, "no leftover archives or staging files: " + installed(directory));
        } finally {
            for (String name : installed(directory)) installedLibrary(directory, name).setWritable(true);
            deleteRecursively(directory);
        }
    }

    // ---------------------------------------------------------------- native: OpenJOC

    private static final int AU = 4096;
    private static final String REFERENCE_PCM_SHA256 = "b04364a4036920b09e52492dc4d6edf2f181a839871129ba592eb875b641eb6d";

    private static final class DecodeStats {
        long frames;
        long samples;
        long firstPts = Long.MIN_VALUE;
        long lastPts = Long.MIN_VALUE;
        boolean monotonic = true;
        long untimed;
        int sampleRate;
        int channels;
        float peak;
        int nonFinite;
        final MessageDigest digest;

        DecodeStats() throws Exception {
            digest = MessageDigest.getInstance("SHA-256");
        }

        private String hash;

        String hash() {
            if (hash != null) return hash;
            StringBuilder text = new StringBuilder();
            for (byte b : digest.digest()) text.append(String.format(Locale.ROOT, "%02x", b));
            return hash = text.toString();
        }
    }

    private static ByteBuffer direct(byte[] data, int offset, int length) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(length);
        buffer.put(data, offset, length);
        buffer.flip();
        return buffer;
    }

    private static ByteBuffer frameBuffer() {
        return ByteBuffer.allocateDirect(1536 * 16 * 4).order(ByteOrder.nativeOrder());
    }

    private static void pull(OpenJocDecoder decoder, ByteBuffer out, DecodeStats stats) {
        OpenJocFrame frame;
        while ((frame = decoder.receiveFrame(out)) != null) {
            int floats = frame.getSampleCount() * frame.getChannelCount();
            out.position(0);
            out.limit(floats * 4);
            stats.digest.update(out);
            out.position(0);
            FloatBuffer floatsBuffer = out.asFloatBuffer();
            float framePeak = 0;
            for (int index = 0; index < floats; index++) {
                float value = floatsBuffer.get(index);
                if (Float.isNaN(value) || Float.isInfinite(value)) stats.nonFinite++;
                else framePeak = Math.max(framePeak, Math.abs(value));
            }
            out.clear();
            long pts = frame.getPtsSamples();
            if (pts == OpenJocDecoder.NO_PTS) {
                stats.untimed++;
            } else {
                if (stats.frames == 0) stats.firstPts = pts;
                else if (pts <= stats.lastPts) stats.monotonic = false;
                stats.lastPts = pts;
            }
            stats.frames++;
            stats.samples += frame.getSampleCount();
            stats.sampleRate = frame.getSampleRate();
            stats.channels = frame.getChannelCount();
            stats.peak = Math.max(stats.peak, framePeak);
        }
    }

    /** Feeds [data] in chunks of [chunkSize]; the first chunk carries [firstPts]. */
    private static DecodeStats decode(byte[] data, int chunkSize, long firstPts, OpenJocRenderConfig config, boolean drain) throws Exception {
        DecodeStats stats = new DecodeStats();
        OpenJocDecoder decoder = OpenJocDecoder.Companion.create(config);
        try {
            ByteBuffer out = frameBuffer();
            int offset = 0;
            while (offset < data.length) {
                int length = Math.min(chunkSize, data.length - offset);
                decoder.sendChunk(direct(data, offset, length), offset == 0 ? firstPts : OpenJocDecoder.NO_PTS, 0);
                pull(decoder, out, stats);
                offset += length;
            }
            if (drain) drain(decoder, out, stats);
        } finally {
            decoder.close();
        }
        return stats;
    }

    /** The end-of-stream loop the playback pipeline uses: drain until OpenJOC reports the tail is out. */
    private static void drain(OpenJocDecoder decoder, ByteBuffer out, DecodeStats stats) {
        for (int round = 0; round < 64 && decoder.drain(); round++) {
            long before = stats.frames;
            pull(decoder, out, stats);
            if (stats.frames == before) break;
        }
    }

    private static byte[] readSample(String sampleDir, String name) throws IOException {
        return Files.readAllBytes(new File(sampleDir, name).toPath());
    }

    private static String sha256Hex(byte[] data) throws Exception {
        StringBuilder text = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) text.append(String.format(Locale.ROOT, "%02x", b));
        return text.toString();
    }

    private static OpenJocRenderConfig render(int mode, int hrtf, boolean lfeDualMono) {
        return new OpenJocRenderConfig(mode, hrtf, lfeDualMono, OpenJocDecoder.DIALNORM_DEFAULT, OpenJocDecoder.DOWNMIX_AUTO,
            OpenJocDecoder.VALIDATION_AUTO, null);
    }

    private static void testOpenJocNative(String sampleDir) throws Exception {
        System.out.println("  [native] OpenJOC JNI bridge");
        Pair<Integer, Integer> abi = OpenJocDecoder.Companion.abiVersion();
        check(abi.getFirst() == 1 && abi.getSecond() == 7, "OpenJOC ABI is 1.7 (got " + abi.getFirst() + "." + abi.getSecond() + ")");
        byte[] life = readSample(sampleDir, "joc.lifecycle.ec3");
        check(life.length == 128 * AU && life[0] == 0x0B && life[1] == 0x77, "joc.lifecycle.ec3 is the 128-access-unit public fixture");
        AtmosTrack lifeTrack = new AtmosTrack(life, sizes(AU, 128));
        check(lifeTrack.getLooksLikeEc3() && lifeTrack.getSyncFrameCount() == 128L && lifeTrack.getDurationMs() == 4096L,
            "public fixture indexes as 128 sync frames = 4096 ms");

        // Reference decode: bit-exact against the PCM hash recorded with OpenJOC's published 0.21.0 library.
        DecodeStats reference = decode(life, AU, 0L, render(OpenJocDecoder.RENDER_BINAURAL, OpenJocDecoder.HRTF_SADIE_D1_KU100, false), true);
        check(reference.hash().equals(REFERENCE_PCM_SHA256), "binaural PCM matches the published reference hash " + reference.hash());
        check(reference.frames == 129L && reference.samples == 128L * 1536 + 255, "128 frames plus the 255-sample binaural tail (samples=" + reference.samples + ")");
        check(reference.firstPts == 0L && reference.lastPts == 128L * 1536, "frame PTS covers the whole stream (first=" + reference.firstPts + ", last=" + reference.lastPts + ")");
        check(reference.monotonic && reference.untimed == 0, "PTS is strictly increasing and always set when the first chunk is timestamped");
        check(reference.sampleRate == 48000 && reference.channels == 2 && reference.nonFinite == 0, "48 kHz stereo float, all finite");
        check(reference.peak > 0.001f && reference.peak < 1f, "output has signal and stays below full scale (peak " + reference.peak + ")");
        System.out.println("  [native] reference PCM sha256=" + reference.hash());

        // Chunk size must not matter (the pipeline feeds arbitrary byte counts, often not frame aligned).
        for (int chunk : new int[]{1, 3, 997, AU, 8192, 24576, 65536, life.length}) {
            DecodeStats stats = decode(life, chunk, 0L, render(OpenJocDecoder.RENDER_BINAURAL, OpenJocDecoder.HRTF_SADIE_D1_KU100, false), true);
            check(stats.hash().equals(REFERENCE_PCM_SHA256) && stats.frames == 129L, "chunk size " + chunk + " produces identical PCM");
        }
        DecodeStats untimed = decode(life, AU, OpenJocDecoder.NO_PTS, render(OpenJocDecoder.RENDER_BINAURAL, OpenJocDecoder.HRTF_SADIE_D1_KU100, false), true);
        check(untimed.hash().equals(REFERENCE_PCM_SHA256) && untimed.untimed == 129L, "untimed input yields the same PCM with no PTS");
        DecodeStats anchored = decode(life, AU, 100L * 1536, render(OpenJocDecoder.RENDER_BINAURAL, OpenJocDecoder.HRTF_SADIE_D1_KU100, false), true);
        check(anchored.firstPts == 100L * 1536 && anchored.lastPts == 228L * 1536, "the first chunk's PTS anchors the stream");

        // Prefixes of the stream decode to the expected number of frames (pipeline start/stop mid-track).
        check(decode(Arrays.copyOf(life, AU), AU, 0L, render(2, 0, false), true).frames == 2L, "one access unit yields one frame plus the tail");
        check(decode(Arrays.copyOf(life, 40 * AU), 997, 0L, render(2, 0, false), true).samples == 40L * 1536 + 255, "40 access units yield 40 frames plus the tail");
        DecodeStats noDrain = decode(Arrays.copyOf(life, 40 * AU), AU, 0L, render(2, 0, false), false);
        check(noDrain.frames == 38L, "without drain the two-frame lookahead stays in the decoder");

        // Render targets.
        byte[] head = Arrays.copyOf(life, 8 * AU);
        DecodeStats stereo = decode(head, 997, 0L, render(OpenJocDecoder.RENDER_STEREO, 0, false), true);
        check(stereo.channels == 2 && stereo.sampleRate == 48000 && stereo.nonFinite == 0 && stereo.frames == 9L
            && !stereo.hash().equals(reference.hash()), "stereo downmix renders 48 kHz stereo and differs from binaural");
        DecodeStats kemar = decode(head, 997, 0L, render(OpenJocDecoder.RENDER_BINAURAL, OpenJocDecoder.HRTF_SADIE_D2_KEMAR, false), true);
        check(kemar.channels == 2 && kemar.nonFinite == 0 && !kemar.hash().equals(stereo.hash())
            && !kemar.hash().equals(decode(head, 997, 0L, render(OpenJocDecoder.RENDER_BINAURAL, 0, false), true).hash()),
            "SADIE D2 / KEMAR renders differently from both D1 and the stereo downmix");
        DecodeStats withLfe = decode(head, 997, 0L, render(OpenJocDecoder.RENDER_BINAURAL, 0, true), true);
        check(withLfe.channels == 2 && withLfe.nonFinite == 0 && withLfe.frames == 9L && withLfe.peak > 1f,
            "LFE dual-mono render is accepted and can exceed full scale (peak " + withLfe.peak + "): the limiter is mandatory");

        // Failures are exceptions, never crashes.
        OpenJocRenderConfig binaural = render(2, 0, false);
        byte[] sine = readSample(sampleDir, "sine-1000hz-48k-3frames.ec3");
        try {
            decode(sine, AU, 0L, binaural, true);
            throw new AssertionError("FAILED: plain E-AC-3 was accepted");
        } catch (OpenJocException expected) {
            check(expected.getMessage().contains("NOT_JOC"), "plain E-AC-3 is refused as NOT_JOC: " + expected.getMessage());
        }
        byte[] garbage = new byte[100_000];
        new Random(11).nextBytes(garbage);
        for (byte[] bad : new byte[][]{garbage, new byte[8192], "this is not audio at all".getBytes(StandardCharsets.UTF_8)}) {
            try {
                decode(bad, 3001, 0L, binaural, true);
                throw new AssertionError("FAILED: garbage was accepted");
            } catch (OpenJocException expected) {
                check(true, "garbage is refused: " + expected.getMessage());
            }
        }
        try {
            OpenJocDecoder.Companion.create(new OpenJocRenderConfig(77, 5, false, 0, 0, 0, null));
            throw new AssertionError("FAILED: invalid render configuration accepted");
        } catch (OpenJocException expected) {
            check(true, "invalid render configuration is refused with OpenJocException");
        }
        // A truncated last access unit: whole frames are delivered, the broken tail is reported at drain.
        try {
            decode(Arrays.copyOf(life, 10 * AU + 1000), AU, 0L, binaural, true);
            throw new AssertionError("FAILED: truncated stream ended silently");
        } catch (OpenJocException expected) {
            check(true, "truncated stream reports a decode error at end of input");
        }
        check(decode(Arrays.copyOf(life, 10 * AU + 1000), AU, 0L, binaural, false).frames == 9L,
            "partial next header unlocks a ninth frame before drain detects truncation");

        // Stream contract, in the order the pipeline uses it.
        OpenJocDecoder decoder = OpenJocDecoder.Companion.create(binaural);
        ByteBuffer out = frameBuffer();
        try {
            byte[] fixture = readSample(sampleDir, "timestamps.ec3");
            check(fixture.length == 3 * AU && sha256Hex(fixture).equals("0b624254ea4511f3d2b13d6d3222e4be9f423553d6588420e16c32b83f6cad16"),
                "timestamps.ec3 is the upstream timestamp fixture");
            check(!decoder.sendChunk(direct(fixture, 0, AU), 0L, 0), "first timestamped access unit needs more input");
            check(decoder.receiveFrame(out) == null, "nothing is released yet");
            check(!decoder.sendChunk(direct(fixture, AU, AU), OpenJocDecoder.NO_PTS, 0), "second access unit is still buffered");
            check(decoder.receiveFrame(out) == null, "two-frame lookahead keeps the first frame");
            check(decoder.sendChunk(direct(fixture, 2 * AU, AU), OpenJocDecoder.NO_PTS, 0), "third access unit releases a frame");
            OpenJocFrame first = decoder.receiveFrame(out);
            check(first != null && first.getPtsSamples() == 0L && first.getSampleCount() == 1536 && first.getChannelCount() == 2,
                "released frame is access unit 0 at PTS 0");
            check(decoder.receiveFrame(out) == null, "only one frame is pending");
            OpenJocOutputInfo info = decoder.outputInfo();
            check(info != null && info.getSampleRate() == 48000 && info.getChannelCount() == 2 && info.getLatencySamples() > 0,
                "output info reports 48 kHz / 2 ch and the render latency (" + (info == null ? -1 : info.getLatencySamples()) + " samples)");
            check(decoder.drain(), "drain reports pending tail frames");
            DecodeStats tail = new DecodeStats();
            pull(decoder, out, tail);
            check(tail.frames == 3L && tail.firstPts == 1536L && tail.lastPts == 4608L && tail.samples == 1536L * 2 + 255,
                "drain releases access units 1, 2 and the 255-sample tail");
            check(!decoder.drain(), "a second drain reports end of stream");
            check(decoder.inspectionJson() != null && !decoder.inspectionJson().isEmpty(), "live inspection JSON is available after decoding");
            String descriptor = decoder.configDescriptor();
            check(descriptor != null && descriptor.contains("render_mode=binaural") && descriptor.contains("SADIE_II_D1_KU100"),
                "config descriptor names the effective render mode and HRTF");
            try {
                decoder.sendChunk(direct(fixture, 0, AU), 0L, 0);
                throw new AssertionError("FAILED: input accepted after drain");
            } catch (OpenJocException expected) {
                check(true, "input after drain is refused until reset");
            }

            // Seek: reset, then a timestamped chunk that starts on a frame boundary.
            decoder.reset();
            check(decoder.sendChunk(direct(life, 60 * AU, 4 * AU), 60L * 1536, 0), "seek target releases frames");
            OpenJocFrame afterSeek = decoder.receiveFrame(out);
            OpenJocFrame afterSeek2 = decoder.receiveFrame(out);
            check(afterSeek != null && afterSeek.getPtsSamples() == 60L * 1536 && afterSeek2 != null && afterSeek2.getPtsSamples() == 61L * 1536,
                "frames after a seek carry the new anchor PTS");
            check(decoder.receiveFrame(out) == null, "two-frame lookahead after a seek");

            // Untimed start: a later timestamp cannot be attached without a reset, and the failure is contained.
            decoder.reset();
            decoder.sendChunk(direct(life, 0, 6 * AU), OpenJocDecoder.NO_PTS, 0);
            DecodeStats untimedStart = new DecodeStats();
            pull(decoder, out, untimedStart);
            check(untimedStart.untimed == 4L, "untimed start yields untimed frames only");
            try {
                decoder.sendChunk(direct(life, 6 * AU, 3 * AU), 6L * 1536, 0);
                pull(decoder, out, new DecodeStats());
                throw new AssertionError("FAILED: timestamp after an untimed start was accepted");
            } catch (OpenJocException expected) {
                check(expected.getMessage().contains("timestamp"), "late timestamp is refused: " + expected.getMessage());
            }
            try {
                decoder.sendChunk(direct(life, 9 * AU, AU), OpenJocDecoder.NO_PTS, 0);
                throw new AssertionError("FAILED: input accepted while in the error state");
            } catch (OpenJocException expected) {
                check(true, "the failure persists until reset");
            }
            decoder.reset();
            check(decoder.sendChunk(direct(life, 10 * AU, 3 * AU), 10L * 1536, 0), "decoder is usable again after reset");
            OpenJocFrame recovered = decoder.receiveFrame(out);
            check(recovered != null && recovered.getPtsSamples() == 10L * 1536, "recovered stream is anchored at the new PTS");

            // A chunk that fills only part of a larger buffer (the pipeline's staging buffer).
            decoder.reset();
            ByteBuffer staging = ByteBuffer.allocateDirect(6 * AU);
            staging.position(2 * AU);
            staging.put(life, 20 * AU, 3 * AU);
            staging.limit(5 * AU);
            staging.position(2 * AU);
            check(decoder.sendChunk(staging, 20L * 1536, 0), "a view inside a larger buffer is accepted");
            OpenJocFrame sliced = decoder.receiveFrame(out);
            check(sliced != null && sliced.getPtsSamples() == 20L * 1536, "the sliced chunk decodes as the same bytes");
            check(!decoder.sendChunk(ByteBuffer.allocateDirect(0), OpenJocDecoder.NO_PTS, 0), "an empty chunk is a no-op");
        } finally {
            decoder.close();
            decoder.close();
        }
        try {
            decoder.sendChunk(direct(life, 0, AU), 0L, 0);
            throw new AssertionError("FAILED: closed decoder accepted input");
        } catch (IllegalStateException expected) {
            check(true, "a closed decoder refuses further input");
        }
        OpenJocDecoder heapGuard = OpenJocDecoder.Companion.create(binaural);
        try {
            heapGuard.sendChunk(ByteBuffer.wrap(new byte[16]), 0L, 0);
            throw new AssertionError("FAILED: heap ByteBuffer accepted");
        } catch (IllegalArgumentException expected) {
            check(true, "non-direct buffers are rejected before reaching native code");
        } finally {
            heapGuard.close();
        }

        // The output queue only holds the frames of one send: pushing without receiving drops frames,
        // so the pipeline must pull after every chunk. Decoding in feed->pull order is lossless (checked above).
        OpenJocDecoder pushy = OpenJocDecoder.Companion.create(binaural);
        try {
            for (int index = 0; index < 64; index++) pushy.sendChunk(direct(life, index * AU, AU), index == 0 ? 0L : OpenJocDecoder.NO_PTS, 0);
            check(pushy.receiveFrame(out) != null, "pushing without pulling does not crash the decoder");
        } finally {
            pushy.close();
        }
        // A seek executed without reset (splicing two distant places) must not crash either.
        byte[] splice = concat(Arrays.copyOf(life, 3 * AU), Arrays.copyOfRange(life, 60 * AU, 66 * AU));
        DecodeStats spliced = decode(splice, AU, 0L, binaural, true);
        check(spliced.monotonic, "spliced input keeps PTS monotonic or fails cleanly");
    }

    // ---------------------------------------------------------------- native: AMDL bridge

    private static final byte[] SONG_KEY = {0x32, (byte) 0xB8, (byte) 0xAD, (byte) 0xE1, 0x76, (byte) 0x9E, 0x26, (byte) 0xB1,
        (byte) 0xFF, (byte) 0xB8, (byte) 0x98, 0x63, 0x52, 0x79, 0x3F, (byte) 0xC6};
    private static final byte[] WIDEVINE_KEY = "content-key-tick".getBytes(StandardCharsets.UTF_8);

    private static byte[] be32(long value) {
        return new byte[]{(byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value};
    }

    private static byte[] be16(int value) {
        return new byte[]{(byte) (value >>> 8), (byte) value};
    }

    private static byte[] box(String type, byte[]... payload) {
        return concat(be32(8 + length(payload)), type.getBytes(StandardCharsets.US_ASCII), concat(payload));
    }

    private static byte[] full(String type, int version, int flags, byte[]... payload) {
        return box(type, concat(new byte[]{(byte) version, (byte) (flags >>> 16), (byte) (flags >>> 8), (byte) flags}, concat(payload)));
    }

    private static int length(byte[]... parts) {
        int total = 0;
        for (byte[] part : parts) total += part.length;
        return total;
    }

    /** Shapes of the `tenc` box the asset fixture can declare. */
    private enum TencLayout {
        /** ISO/IEC 23001-7 §7.2: a constant IV follows the per-sample IV size directly. */
        STANDARD,
        /** The shape upstream AMDL reads: 16 more bytes sit between the IV size and a constant IV. */
        UPSTREAM,
    }

    /**
     * One protected sample description entry; AMDL decrypts description 1 with the built-in song
     * key, 2 with the Widevine key. [ivSize] 0 declares [constantIv] instead of per-sample IVs.
     */
    private static byte[] sampleEntry(String scheme, int tencVersion, int ivSize, TencLayout layout, byte[] constantIv) {
        // reserved, the version 1 pattern byte (reserved for version 0), reserved, per-sample IV size
        byte[] body = concat(new byte[1], new byte[1], new byte[1], new byte[]{(byte) ivSize});
        if (layout == TencLayout.UPSTREAM) body = concat(body, new byte[16]);
        if (ivSize == 0) body = concat(body, new byte[]{(byte) constantIv.length}, constantIv);
        byte[] sinf = box("sinf", box("frma", "ec-3".getBytes(StandardCharsets.US_ASCII)),
            full("schm", 0, 0, scheme.getBytes(StandardCharsets.US_ASCII), be32(0x00010000)), box("schi", full("tenc", tencVersion, 0, body)));
        byte[] audioEntry = concat(new byte[8], be16(0), be16(0), be32(0), be16(2), be16(16), be16(0), be16(0), be32(48000L << 16));
        return box("enca", audioEntry, sinf);
    }

    private static byte[] moov(byte[]... entries) {
        byte[] tkhd = full("tkhd", 0, 7, be32(0), be32(0), be32(1), be32(0), be32(0), new byte[8], be16(0), be16(0), be16(0x0100), be16(0),
            new byte[36], be32(0), be32(0));
        byte[] hdlr = full("hdlr", 0, 0, be32(0), "soun".getBytes(StandardCharsets.US_ASCII), new byte[12], new byte[]{0});
        byte[] stsd = full("stsd", 0, 0, be32(entries.length), concat(entries));
        byte[] trak = box("trak", tkhd, box("mdia", hdlr, box("minf", box("stbl", stsd))));
        byte[] trex = full("trex", 0, 0, be32(1), be32(1), be32(33), be32(0), be32(0));
        return box("moov", full("mvhd", 0, 0, be32(0), be32(0), be32(48000), be32(0), be32(0x00010000), be16(0x0100), be16(0), be32(0), be32(0x00010000),
            new byte[36], new byte[24]), trak, box("mvex", trex));
    }

    /** One moof + mdat pair whose samples all use [descriptionIndex] (1-based, as in tfhd). */
    private static byte[] fragment(int sequence, int descriptionIndex, byte[][] samples, byte[][] ivs, int[][] subsamples) {
        byte[][] trunSizes = new byte[samples.length][];
        byte[][] sencEntries = new byte[samples.length][];
        for (int index = 0; index < samples.length; index++) {
            trunSizes[index] = be32(samples[index].length);
            sencEntries[index] = subsamples == null ? ivs[index]
                : concat(ivs[index], be16(1), be16(subsamples[index][0]), be32(subsamples[index][1]));
        }
        byte[] tfhd = full("tfhd", 0, 0x020002, be32(1), be32(descriptionIndex));
        byte[] senc = full("senc", 0, subsamples == null ? 0 : 2, be32(samples.length), concat(sencEntries));
        int trunLength = 8 + 4 + 4 + 4 + 4 * samples.length;
        int moofSize = 8 + 16 + 8 + tfhd.length + trunLength + senc.length;
        byte[] trun = full("trun", 0, 0x000201, be32(samples.length), be32(moofSize + 8), concat(trunSizes));
        byte[] moof = box("moof", full("mfhd", 0, 0, be32(sequence)), box("traf", tfhd, trun, senc));
        if (moof.length != moofSize) throw new IllegalStateException("fragment size bookkeeping: " + moof.length + " vs " + moofSize);
        return concat(moof, box("mdat", concat(samples)));
    }

    /** AES-CTR keystream of [length] bytes for the 128-bit big-endian counter [counter]. */
    private static byte[] keystream(byte[] key, byte[] counter, int length) throws Exception {
        Cipher aes = Cipher.getInstance("AES/ECB/NoPadding");
        aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
        byte[] out = new byte[length];
        for (int done = 0; done < length; done += 16) {
            byte[] block = aes.doFinal(counter);
            System.arraycopy(block, 0, out, done, Math.min(16, length - done));
            for (int index = 15; index >= 0; index--) {
                counter[index] = (byte) (counter[index] + 1);
                if (counter[index] != 0) break;
            }
        }
        return out;
    }

    /**
     * CBC-encrypts the 16-byte aligned part of a range in place, the way `cbcs` without a pattern
     * protects audio; a trailing partial block stays clear.
     */
    private static void cbcEncrypt(byte[] key, byte[] iv, byte[] data, int from, int length) throws Exception {
        int aligned = length & ~15;
        if (aligned == 0) return;
        Cipher aes = Cipher.getInstance("AES/CBC/NoPadding");
        aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        aes.doFinal(data, from, aligned, data, from);
    }

    private static void xor(byte[] data, int offset, byte[] stream) {
        for (int index = 0; index < stream.length; index++) data[offset + index] ^= stream[index];
    }

    /** Bits that select the protection shape of an asset built by [encryptedAsset]. */
    private static final int V_IV8 = 1, V_SUBSAMPLES = 2, V_TENC_V0 = 4, V_UPSTREAM_TENC = 8, V_CONSTANT_IV = 16, V_CBCS = 32;

    private static String variantName(int variant) {
        int ivSize = (variant & V_CONSTANT_IV) != 0 ? 0 : (variant & V_IV8) != 0 ? 8 : 16;
        return ((variant & V_CBCS) != 0 ? "cbcs" : "cenc") + " iv" + (ivSize == 0 ? " constant" : ivSize)
            + ", tenc v" + ((variant & V_TENC_V0) != 0 ? 0 : 1) + ((variant & V_UPSTREAM_TENC) != 0 ? " upstream shape" : "")
            + ((variant & V_SUBSAMPLES) != 0 && (variant & V_CBCS) == 0 ? ", sub-samples" : "")
            + ((variant & 3) == 3 ? ", song-key sample" : "") + " (variant " + variant + ")";
    }

    /**
     * Splits [plain] into samples of [sizes] (cycling), encrypts them and packs them into a
     * fragmented MP4. Samples belong to description 2 (Widevine content key); in every fourth
     * variant the sample at index 7 gets its own description-1 fragment (AMDL's built-in song
     * key). [variant] selects the protection shape by bit, see the V_ constants: whole-sample or
     * clear/encrypted sub-sample encryption, 8- or 16-byte or constant IVs, tenc version 0 or 1
     * in the standard or the upstream shape, and `cenc` (AES-CTR) or `cbcs` (AES-CBC).
     */
    private static byte[] encryptedAsset(byte[] plain, int[] sizes, int variant) throws Exception {
        int ivSize = (variant & V_CONSTANT_IV) != 0 ? 0 : (variant & V_IV8) != 0 ? 8 : 16;
        int tencVersion = (variant & V_TENC_V0) != 0 ? 0 : 1;
        TencLayout layout = (variant & V_UPSTREAM_TENC) != 0 ? TencLayout.UPSTREAM : TencLayout.STANDARD;
        boolean cbcs = (variant & V_CBCS) != 0;
        boolean subsamples = (variant & V_SUBSAMPLES) != 0 && !cbcs;
        int songSampleAt = (variant & 3) == 3 ? 7 : -1;
        byte[] constantIv = new byte[(variant & 1) == 0 ? 16 : 8];
        new Random(0x5EEDL + variant).nextBytes(constantIv);
        int[] planned = sampleSizes(plain.length, sizes);
        List<byte[]> clearSamples = new ArrayList<>();
        for (int offset = 0, index = 0; index < planned.length; offset += planned[index], index++) {
            clearSamples.add(Arrays.copyOfRange(plain, offset, offset + planned[index]));
        }
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        file.write(box("ftyp", "isom".getBytes(StandardCharsets.US_ASCII), be32(0x200), "isomiso6mp41".getBytes(StandardCharsets.US_ASCII)));
        byte[] entry = sampleEntry(cbcs ? "cbcs" : "cenc", tencVersion, ivSize, layout, constantIv);
        file.write(moov(entry, entry));
        int sequence = 1;
        for (int first = 0; first < clearSamples.size(); ) {
            int descriptionIndex = first == songSampleAt ? 1 : 2;
            // The description-1 sample sits alone in its fragment; description-2 fragments hold up to five.
            int count = descriptionIndex == 1 ? 1 : 0;
            while (first + count < clearSamples.size() && count < 5 && first + count != songSampleAt) count++;
            if (count == 0) throw new IllegalStateException("fragment bookkeeping: empty fragment");
            byte[] key = descriptionIndex == 1 ? SONG_KEY : WIDEVINE_KEY;
            byte[][] samples = new byte[count][];
            byte[][] ivs = new byte[count][];
            int[][] pairs = subsamples ? new int[count][] : null;
            for (int index = 0; index < count; index++) {
                byte[] clear = clearSamples.get(first + index);
                byte[] counter = new byte[16];
                if (ivSize == 0) {
                    System.arraycopy(constantIv, 0, counter, 0, constantIv.length);
                } else {
                    counter[0] = (byte) sequence;
                    counter[1] = (byte) (index * 3);
                    counter[6] = 0x5A;
                    counter[7] = (byte) (sequence * 31);
                    if (ivSize == 16) counter[15] = (byte) (index * 13);
                }
                byte[] encrypted = clear.clone();
                int clearBytes = subsamples ? Math.min(16, clear.length - 1) : 0;
                // keystream() advances the counter it is given; the senc box needs the IV encryption started from.
                byte[] iv = counter.clone();
                if (cbcs) cbcEncrypt(key, counter, encrypted, clearBytes, clear.length - clearBytes);
                else xor(encrypted, clearBytes, keystream(key, counter, clear.length - clearBytes));
                samples[index] = encrypted;
                ivs[index] = ivSize == 0 ? new byte[0] : Arrays.copyOf(iv, ivSize);
                if (subsamples) pairs[index] = new int[]{clearBytes, clear.length - clearBytes};
            }
            file.write(fragment(sequence, descriptionIndex, samples, ivs, pairs));
            sequence++;
            first += count;
        }
        return file.toByteArray();
    }

    /** Sample sizes of an asset of [total] bytes: [sizes] cycling, the last one truncated. */
    private static int[] sampleSizes(int total, int[] sizes) {
        ArrayList<Integer> plan = new ArrayList<>();
        for (int index = 0, offset = 0; offset < total; index++) {
            int size = Math.min(sizes[index % sizes.length], total - offset);
            plan.add(size);
            offset += size;
        }
        return plan.stream().mapToInt(Integer::intValue).toArray();
    }

    /** Empty when equal, otherwise where [actual] and [expected] part. */
    private static String mismatch(byte[] actual, byte[] expected) {
        if (Arrays.equals(actual, expected)) return "";
        int at = 0;
        while (at < Math.min(actual.length, expected.length) && actual[at] == expected[at]) at++;
        return " (" + actual.length + " vs " + expected.length + " bytes, first difference at " + at + ")";
    }

    private static int commonPrefix(byte[] a, byte[] b) {
        int limit = Math.min(a.length, b.length), index = 0;
        while (index < limit && a[index] == b[index]) index++;
        return index;
    }

    private static boolean contains(byte[] haystack, byte[] needle) {
        outer:
        for (int start = 0; start + needle.length <= haystack.length; start++) {
            for (int at = 0; at < needle.length; at++) {
                if (haystack[start + at] != needle[at]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static void testAmdlNative(String sampleDir) throws Exception {
        System.out.println("  [native] AMDL bridge");
        byte[] pssh = Base64.getDecoder().decode("AAAAOHBzc2gAAAAA7e+LqXnWSs6jyCfc1R0h7QAAABgSEAAAAAAAAAAAczEvZTEgICBI88aJmwY=");
        long cdm = AmdlBridge.INSTANCE.createCdm();
        check(cdm != 0L, "Widevine CDM is created from the embedded device");
        try {
            Pair<byte[], Long> request = AmdlBridge.INSTANCE.licenseChallenge(cdm, pssh);
            byte[] challenge = request.getFirst();
            check(challenge.length > 256, "a license challenge is built (" + challenge.length + " bytes)");
            check(AmdlNative.nativeLastError() == null, "a successful call leaves the native error slot empty");
            // The request body embeds the PSSH data verbatim (widevine 0.1.0 cdm.rs:
            // pssh_data.push(init_data)), measured: a challenge carries the data section that
            // follows the 32-byte version-0 box header of the PSSH it was built for, and not that
            // of another PSSH. Its total length is not fixed: the random key_control_nonce
            // (cdm.rs:315) is a 1..5 byte varint, and the PSS signature differs every time.
            byte[] otherPssh = Base64.getDecoder().decode(
                "AAAAOHBzc2gAAAAA7e+LqXnWSs6jyCfc1R0h7QAAABgSEDIAAAAAAAAAczEvZTEgICBI88aJmwY=");
            byte[] psshData = Arrays.copyOfRange(pssh, 32, pssh.length);
            byte[] otherData = Arrays.copyOfRange(otherPssh, 32, otherPssh.length);
            check(pssh.length == 56 && psshData.length == 24 && !Arrays.equals(psshData, otherData),
                "the fixture PSSHes are version-0 boxes with different data sections");
            Pair<byte[], Long> other = AmdlBridge.INSTANCE.licenseChallenge(cdm, otherPssh);
            Pair<byte[], Long> again = AmdlBridge.INSTANCE.licenseChallenge(cdm, pssh);
            try {
                check(contains(challenge, psshData) && !contains(challenge, otherData)
                        && contains(other.getFirst(), otherData) && !contains(other.getFirst(), psshData),
                    "the challenge is bound to the PSSH it was built for");
                check(contains(again.getFirst(), psshData) && Math.abs(again.getFirst().length - challenge.length) <= 4,
                    "the same PSSH yields the same request body (" + challenge.length + " vs "
                        + again.getFirst().length + " bytes)");
            } finally {
                AmdlBridge.INSTANCE.releaseLicenseRequest(other.getSecond());
                AmdlBridge.INSTANCE.releaseLicenseRequest(again.getSecond());
                check(AmdlNative.nativeGetChallenge(other.getSecond()) == null && AmdlNative.nativeLastError() != null,
                    "a released handle reports an error instead of touching freed memory");
            }
            try {
                AmdlBridge.INSTANCE.licenseChallenge(cdm, new byte[0]);
                throw new AssertionError("FAILED: an empty PSSH was accepted");
            } catch (IllegalArgumentException expected) {
                check(true, "an empty PSSH is rejected before the native call");
            }
            try {
                AmdlBridge.INSTANCE.licenseChallenge(cdm, "not a pssh".getBytes(StandardCharsets.US_ASCII));
                throw new AssertionError("FAILED: an invalid PSSH was accepted");
            } catch (AtmosNativeException expected) {
                check(true, "an invalid PSSH is refused: " + expected.getMessage());
            }
            try {
                AmdlBridge.INSTANCE.contentKey(request.getSecond(), new byte[0]);
                throw new AssertionError("FAILED: an empty license yielded a key");
            } catch (IllegalArgumentException expected) {
                check(true, "an empty license is rejected before the native call");
            }
            try {
                AmdlBridge.INSTANCE.contentKey(request.getSecond(), "not a license".getBytes(StandardCharsets.UTF_8));
                throw new AssertionError("FAILED: garbage license yielded a key");
            } catch (AtmosNativeException expected) {
                check(true, "a garbage license is refused: " + expected.getMessage());
            }
            AmdlBridge.INSTANCE.releaseLicenseRequest(request.getSecond());
        } finally {
            AmdlBridge.INSTANCE.releaseCdm(cdm);
        }
        // Native handles are table ids: a stale or repeated release is refused, never a crash.
        AmdlBridge.INSTANCE.releaseCdm(cdm);
        AmdlBridge.INSTANCE.releaseLicenseRequest(0L);
        try {
            AmdlBridge.INSTANCE.licenseChallenge(cdm, pssh);
            throw new AssertionError("FAILED: a released CDM was reused");
        } catch (AtmosNativeException expected) {
            check(true, "a released CDM reports an error instead of touching freed memory");
        }
        try {
            AmdlBridge.INSTANCE.decryptTrack(new byte[16], new byte[64]);
            throw new AssertionError("FAILED: garbage asset decrypted");
        } catch (AtmosNativeException expected) {
            // nativeLastError yields its reason once; the exception already carries it.
            check(expected.getMessage().contains("moov box not found"),
                "the native reason stays readable for diagnostics: " + expected.getMessage());
        }
        try {
            AmdlBridge.INSTANCE.decryptTrack(new byte[16], "ftypmoov".getBytes(StandardCharsets.US_ASCII));
            throw new AssertionError("FAILED: asset without samples decrypted");
        } catch (AtmosNativeException expected) {
            check(true, "an asset without audio samples is refused: " + expected.getMessage());
        }

        byte[] plain = readSample(sampleDir, "joc.lifecycle.ec3");
        check(plain.length == 128 * AU, "the lifecycle fixture is 128 whole E-AC-3 sync frames");
        int[] mixed = {AU, 8192, 5000, AU};
        int[] planned = sampleSizes(plain.length, mixed);
        check(planned.length == 98 && planned[planned.length - 1] == 6976, "the mixed-size plan ends on a truncated sample");
        for (int variant = 0; variant < 64; variant++) {
            byte[] asset = encryptedAsset(plain, mixed, variant);
            byte[] key = WIDEVINE_KEY.clone();
            AtmosTrack track = AmdlBridge.INSTANCE.decryptTrack(key, asset);
            boolean keyWiped = true;
            for (byte b : key) keyWiped &= b == 0;
            check(keyWiped, variantName(variant) + ": the content key is wiped after use");
            check(Arrays.equals(track.getPayload(), plain),
                variantName(variant) + ": decrypted payload equals the plaintext" + mismatch(track.getPayload(), plain));
            check(Arrays.equals(track.getFrameSizes(), planned), variantName(variant) + ": every MP4 sample is reported with its size");
        }
        // Frame-aligned samples are what Apple's muxer produces and what the engine seeks with.
        AtmosTrack aligned = AmdlBridge.INSTANCE.decryptTrack(WIDEVINE_KEY.clone(), encryptedAsset(plain, new int[]{AU}, 0));
        check(aligned.getFrameCount() == 128 && aligned.getSyncFrameCount() == 128 && aligned.getLooksLikeEc3()
                && aligned.getDurationMs() == 4096L && aligned.getValidFrameRatio() == 1f,
            "frame-aligned samples are indexed on the 1536-sample grid (" + aligned + ")");
        check(aligned.frameIndexForSample(60L * 1536) == 60 && aligned.samplePts(60) == 60L * 1536
                && aligned.frameIndexForSample(60L * 1536 + 1535) == 60 && aligned.frameIndexForSample(-5) == 0
                && aligned.frameIndexForSample(127L * 1536) == 127 && aligned.frameIndexForSample(Long.MAX_VALUE / 4) == 127
                && aligned.frameIndexForSample(128L * 1536) == 127,
            "sample lookup maps positions onto the sync frame carrying them");
        byte[] wrong = new byte[16];
        new Random(9).nextBytes(wrong);
        AtmosTrack wrongKey = AmdlBridge.INSTANCE.decryptTrack(wrong, encryptedAsset(plain, new int[]{AU}, 0));
        check(!wrongKey.getLooksLikeEc3() && !Arrays.equals(wrongKey.getPayload(), plain),
            "a wrong content key yields garbage that the E-AC-3 check rejects (AES-CTR cannot fail by itself)");

        // End to end: licence-style decrypt, then software-render the decrypted JOC to the reference PCM.
        AtmosTrack endToEnd = AmdlBridge.INSTANCE.decryptTrack(WIDEVINE_KEY.clone(), encryptedAsset(plain, new int[]{AU}, 0));
        DecodeStats stats = decode(endToEnd.getPayload(), 997, endToEnd.samplePts(0), render(OpenJocDecoder.RENDER_BINAURAL, 0, false), true);
        check(stats.hash().equals(REFERENCE_PCM_SHA256), "decrypted asset renders to the reference PCM");
        int seekTo = endToEnd.frameIndexForSample(60L * 1536);
        byte[] fromSeek = Arrays.copyOfRange(endToEnd.getPayload(), (int) endToEnd.getFrameOffsets()[seekTo], endToEnd.getPayload().length);
        OpenJocDecoder decoder = OpenJocDecoder.Companion.create(render(OpenJocDecoder.RENDER_BINAURAL, 0, false));
        try {
            ByteBuffer out = frameBuffer();
            check(decoder.sendChunk(direct(fromSeek, 0, fromSeek.length), endToEnd.samplePts(seekTo), 0), "seeking into the decrypted asset releases frames");
            OpenJocFrame frame = decoder.receiveFrame(out);
            check(frame != null && frame.getPtsSamples() == 60L * 1536, "the seek position maps onto the 1536-sample grid");
        } finally {
            decoder.close();
        }
    }
    // ---------------------------------------------------------------- native: streaming decryption

    /** How the fragments of an asset built by [streamAsset] are laid out. */
    private enum Layout {
        /** What Apple's muxer is assumed to produce: a few samples per fragment. */
        FIVE_A_FRAGMENT,
        ONE_A_FRAGMENT,
        /** The whole song in one `moof` + `mdat`: no fragment is whole before the end. */
        SINGLE_FRAGMENT,
        /** `tfhd` carries an absolute `base-data-offset`. */
        BASE_DATA_OFFSET,
        /** A `free` box sits between each `moof` and its `mdat`. */
        FREE_BEFORE_MDAT,
        /** Every `mdat` has a 64-bit size header. */
        LARGE_MDAT,
        /** The last `mdat` has no size and runs to the end of the asset. */
        MDAT_TO_END,
        /** `free` and `skip` boxes are scattered between the others. */
        ODD_BOXES,
    }

    private static byte[] be64(long value) {
        byte[] out = new byte[8];
        for (int index = 0; index < 8; index++) out[index] = (byte) (value >>> (56 - 8 * index));
        return out;
    }

    /**
     * The samples of [plain], protected with [variant]'s shape as [encryptedAsset] does but
     * always with the Widevine key, and laid out as [layout] says.
     */
    private static byte[] streamAsset(byte[] plain, int[] sizes, int variant, Layout layout) throws Exception {
        int ivSize = (variant & V_CONSTANT_IV) != 0 ? 0 : (variant & V_IV8) != 0 ? 8 : 16;
        int tencVersion = (variant & V_TENC_V0) != 0 ? 0 : 1;
        TencLayout shape = (variant & V_UPSTREAM_TENC) != 0 ? TencLayout.UPSTREAM : TencLayout.STANDARD;
        boolean cbcs = (variant & V_CBCS) != 0;
        boolean subsamples = (variant & V_SUBSAMPLES) != 0 && !cbcs;
        byte[] constantIv = new byte[(variant & 1) == 0 ? 16 : 8];
        new Random(0x5EEDL + variant).nextBytes(constantIv);
        int[] planned = sampleSizes(plain.length, sizes);
        List<byte[]> samples = new ArrayList<>();
        for (int offset = 0, index = 0; index < planned.length; offset += planned[index], index++) {
            samples.add(Arrays.copyOfRange(plain, offset, offset + planned[index]));
        }
        int perFragment = layout == Layout.ONE_A_FRAGMENT ? 1
            : layout == Layout.FIVE_A_FRAGMENT ? 5 : samples.size();

        ByteArrayOutputStream file = new ByteArrayOutputStream();
        if (layout == Layout.ODD_BOXES) file.write(box("free", new byte[37]));
        file.write(box("ftyp", "isom".getBytes(StandardCharsets.US_ASCII), be32(0x200), "isomiso6mp41".getBytes(StandardCharsets.US_ASCII)));
        byte[] entry = sampleEntry(cbcs ? "cbcs" : "cenc", tencVersion, ivSize, shape, constantIv);
        file.write(moov(entry, entry));
        if (layout == Layout.ODD_BOXES) file.write(box("skip", new byte[13]));
        for (int first = 0, sequence = 1; first < samples.size(); sequence++) {
            int count = Math.min(perFragment, samples.size() - first);
            int total = 0;
            byte[][] encrypted = new byte[count][];
            byte[][] entries = new byte[count][];
            byte[][] lengths = new byte[count][];
            for (int index = 0; index < count; index++) {
                byte[] sample = samples.get(first + index);
                byte[] counter = new byte[16];
                if (ivSize == 0) {
                    System.arraycopy(constantIv, 0, counter, 0, constantIv.length);
                } else {
                    counter[0] = (byte) sequence;
                    counter[1] = (byte) (index * 3);
                    counter[6] = 0x5A;
                    counter[7] = (byte) (sequence * 31);
                    if (ivSize == 16) counter[15] = (byte) (index * 13);
                }
                byte[] guarded = sample.clone();
                int clearBytes = subsamples ? Math.min(16, sample.length - 1) : 0;
                byte[] iv = counter.clone();
                if (cbcs) cbcEncrypt(WIDEVINE_KEY, counter, guarded, clearBytes, sample.length - clearBytes);
                else xor(guarded, clearBytes, keystream(WIDEVINE_KEY, counter, sample.length - clearBytes));
                byte[] ivEntry = ivSize == 0 ? new byte[0] : Arrays.copyOf(iv, ivSize);
                encrypted[index] = guarded;
                total += guarded.length;
                entries[index] = subsamples ? concat(ivEntry, be16(1), be16(clearBytes), be32(sample.length - clearBytes)) : ivEntry;
                lengths[index] = be32(guarded.length);
            }
            int moofAt = file.size();
            boolean based = layout == Layout.BASE_DATA_OFFSET;
            // track id, then the optional fields in their fixed order: base data offset, description index.
            byte[] tfhd = full("tfhd", 0, based ? 0x020003 : 0x020002, be32(1), based ? be64(moofAt) : new byte[0], be32(2));
            byte[] senc = full("senc", 0, subsamples ? 2 : 0, be32(count), concat(entries));
            byte[] gap = layout == Layout.FREE_BEFORE_MDAT ? box("free", new byte[29]) : new byte[0];
            int header = layout == Layout.LARGE_MDAT ? 16 : 8;
            int moofSize = 8 + 16 + 8 + tfhd.length + (8 + 4 + 4 + 4 + 4 * count) + senc.length;
            // The data offset counts from the `moof`: past it, the gap and the `mdat` header.
            byte[] trun = full("trun", 0, 0x000201, be32(count), be32(moofSize + gap.length + header), concat(lengths));
            byte[] moof = box("moof", full("mfhd", 0, 0, be32(sequence)), box("traf", tfhd, trun, senc));
            if (moof.length != moofSize) throw new IllegalStateException("fragment size bookkeeping: " + moof.length + " vs " + moofSize);
            file.write(moof);
            file.write(gap);
            if (layout == Layout.MDAT_TO_END && first + count == samples.size()) {
                file.write(concat(be32(0), "mdat".getBytes(StandardCharsets.US_ASCII)));
                for (byte[] sample : encrypted) file.write(sample);
            } else if (layout == Layout.LARGE_MDAT) {
                file.write(concat(be32(1), "mdat".getBytes(StandardCharsets.US_ASCII), be64(16L + total)));
                for (byte[] sample : encrypted) file.write(sample);
            } else {
                file.write(box("mdat", concat(encrypted)));
            }
            if (layout == Layout.ODD_BOXES) file.write(box("free", new byte[5]));
            first += count;
        }
        return file.toByteArray();
    }

    /** Offset of the first byte of data in the first `mdat` of [asset]. */
    private static int firstMdatData(byte[] asset) {
        int at = 0;
        while (at + 8 <= asset.length) {
            long size = ((asset[at] & 255L) << 24) | ((asset[at + 1] & 255L) << 16) | ((asset[at + 2] & 255L) << 8) | (asset[at + 3] & 255L);
            int header = 8;
            if (size == 1) {
                header = 16;
                size = 0;
                for (int index = 0; index < 8; index++) size = (size << 8) | (asset[at + 8 + index] & 255L);
            } else if (size == 0) {
                size = asset.length - at;
            }
            if (asset[at + 4] == 'm' && asset[at + 5] == 'd' && asset[at + 6] == 'a' && asset[at + 7] == 't') return at + header;
            at += (int) size;
        }
        throw new IllegalStateException("no mdat in the asset");
    }

    /** What a stream decryptor handed over, and how early the first sample came. */
    private static final class Streamed {
        final ByteArrayOutputStream payload = new ByteArrayOutputStream();
        final List<Integer> sizes = new ArrayList<>();
        int batches;

        /** Bytes fed when the first sample became available, or -1. */
        int firstAt = -1;

        byte[] bytes() {
            return payload.toByteArray();
        }

        int[] sizeTable() {
            return sizes.stream().mapToInt(Integer::intValue).toArray();
        }
    }

    private static void take(AtmosStreamDecryptor stream, Streamed out, int fed) {
        DecryptedSamples batch = stream.take();
        int bytes = 0;
        for (int size : batch.getSizes()) bytes += size;
        if (bytes != batch.getPayload().length) throw new AssertionError("FAILED: a batch's bytes are exactly its samples");
        if (batch.getCount() == 0) return;
        out.payload.write(batch.getPayload(), 0, bytes);
        for (int size : batch.getSizes()) out.sizes.add(size);
        out.batches++;
        if (out.firstAt < 0) out.firstAt = fed;
    }

    /**
     * Feeds [asset] to a native stream decryptor [chunk] bytes at a time (0: irregular chunks
     * from a fixed seed), taking what it decrypted after every feed, and finishes it.
     */
    private static Streamed streamDecrypt(byte[] contentKey, byte[] asset, int chunk) throws AtmosNativeException {
        Streamed out = new Streamed();
        Random random = new Random(0x5EEDL);
        try (AtmosStreamDecryptor stream = AmdlBridge.INSTANCE.openStream(contentKey)) {
            int at = 0;
            while (at < asset.length) {
                int size = Math.min(chunk == 0 ? 1 + random.nextInt(5000) : chunk, asset.length - at);
                stream.feed(asset, at, size);
                at += size;
                take(stream, out, at);
            }
            stream.finish();
            take(stream, out, at);
            take(stream, out, at);
        }
        return out;
    }

    /** Feeds [asset] to a native stream decryptor and finishes it; the failure message, or null when none. */
    private static String streamFailure(byte[] contentKey, byte[] asset) {
        try (AtmosStreamDecryptor stream = AmdlBridge.INSTANCE.openStream(contentKey)) {
            int at = 0;
            while (at < asset.length) {
                int size = Math.min(8192, asset.length - at);
                stream.feed(asset, at, size);
                at += size;
                stream.take();
            }
            stream.finish();
            stream.take();
            return null;
        } catch (Exception expected) {
            return expected.getMessage();
        }
    }

    private static void testAmdlStreamNative(String sampleDir) throws Exception {
        System.out.println("  [native] streaming decryption");
        byte[] plain = readSample(sampleDir, "joc.lifecycle.ec3");
        int[] mixed = {AU, 8192, 5000, AU};
        int[] planned = sampleSizes(plain.length, mixed);

        // Every protection shape, fed in irregular chunks: exactly what the whole-file path decrypts.
        for (int variant = 0; variant < 64; variant++) {
            byte[] asset = encryptedAsset(plain, mixed, variant);
            Streamed streamed = streamDecrypt(WIDEVINE_KEY.clone(), asset, 0);
            AtmosTrack whole = AmdlBridge.INSTANCE.decryptTrack(WIDEVINE_KEY.clone(), asset);
            check(streamed.batches > 1 && Arrays.equals(streamed.bytes(), whole.getPayload())
                    && Arrays.equals(streamed.sizeTable(), whole.getFrameSizes()),
                variantName(variant) + ": the stream decrypts exactly what the whole file does" + mismatch(streamed.bytes(), whole.getPayload()));
            check(streamed.firstAt < asset.length / 2, variantName(variant) + ": samples come out long before the whole asset is fed ("
                + streamed.firstAt + " of " + asset.length + " bytes)");
        }

        // Fragment layouts: whatever the muxer does, a sample is out once its bytes are in.
        byte[] head = Arrays.copyOf(plain, 6 * AU);
        int[] headSizes = sampleSizes(head.length, mixed);
        for (Layout layout : Layout.values()) {
            for (int variant : new int[]{0, 1, 10, 21, 42, 63}) {
                byte[] asset = streamAsset(plain, mixed, variant, layout);
                AtmosTrack whole;
                try {
                    whole = AmdlBridge.INSTANCE.decryptTrack(WIDEVINE_KEY.clone(), asset);
                } catch (AtmosNativeException failure) {
                    throw new AssertionError("FAILED: " + layout + " " + variantName(variant) + " does not decrypt whole: " + failure.getMessage(), failure);
                }
                check(Arrays.equals(whole.getPayload(), plain) && Arrays.equals(whole.getFrameSizes(), planned),
                    layout + " " + variantName(variant) + ": the asset decrypts whole");
                for (int chunk : new int[]{7, 4096, 100_000}) {
                    Streamed streamed = streamDecrypt(WIDEVINE_KEY.clone(), asset, chunk);
                    check(Arrays.equals(streamed.bytes(), plain) && Arrays.equals(streamed.sizeTable(), planned),
                        layout + " " + variantName(variant) + " in " + chunk + "-byte chunks: the stream equals the plaintext"
                            + mismatch(streamed.bytes(), plain));
                }
                // One byte at a time: the first sample is released by its last byte, not by its fragment.
                // A box that runs to the end of the asset has no size before the end, so that one waits.
                byte[] small = streamAsset(head, mixed, variant, layout);
                Streamed trickled = streamDecrypt(WIDEVINE_KEY.clone(), small, 1);
                int expected = layout == Layout.MDAT_TO_END ? small.length : firstMdatData(small) + headSizes[0];
                check(Arrays.equals(trickled.bytes(), head) && trickled.firstAt == expected,
                    layout + " " + variantName(variant) + " byte by byte: the first sample arrives with its last byte ("
                        + trickled.firstAt + ", expected " + expected + ")");
            }
        }

        // What arrives while the host already plays is what OpenJOC renders.
        Streamed live = streamDecrypt(WIDEVINE_KEY.clone(), streamAsset(plain, new int[]{AU}, 3, Layout.SINGLE_FRAGMENT), 64 * 1024);
        DecodeStats stats = decode(live.bytes(), 997, 0, render(OpenJocDecoder.RENDER_BINAURAL, 0, false), true);
        check(stats.hash().equals(REFERENCE_PCM_SHA256), "an asset decrypted sample by sample renders to the reference PCM");

        // Refusals, each with a reason the plugin log can show.
        byte[] asset = streamAsset(plain, mixed, 0, Layout.FIVE_A_FRAGMENT);
        String cut = streamFailure(WIDEVINE_KEY.clone(), Arrays.copyOf(asset, asset.length - 9));
        check(cut != null && cut.contains("不完整"), "an asset cut short inside a fragment is refused: " + cut);
        String beheaded = streamFailure(WIDEVINE_KEY.clone(), Arrays.copyOf(asset, 40));
        check(beheaded != null, "an asset cut short inside its header is refused: " + beheaded);
        String junk = streamFailure(WIDEVINE_KEY.clone(), concat(be32(5), "moov".getBytes(StandardCharsets.US_ASCII)));
        check(junk != null && junk.contains("decrypt"), "a broken box layout is refused with the native reason: " + junk);
        byte[] noInit = concat(box("moof", full("mfhd", 0, 0, be32(1))), box("mdat", new byte[64]));
        check(streamFailure(WIDEVINE_KEY.clone(), noInit) != null, "a fragment without an init segment is refused");
        // Trailing bytes are read as the whole-file path reads them: a size that is no box is refused,
        // while fewer than eight bytes, or a box that runs to the end of the asset, are accepted.
        String trailing = streamFailure(WIDEVINE_KEY.clone(), concat(asset, be32(4), "junk".getBytes(StandardCharsets.US_ASCII)));
        check(trailing != null, "trailing bytes that are not a box are refused: " + trailing);
        check(streamFailure(WIDEVINE_KEY.clone(), concat(asset, new byte[5])) == null
                && streamFailure(WIDEVINE_KEY.clone(), concat(asset, new byte[20])) == null,
            "a short tail, or a box that runs to the end of the asset, is accepted like the whole-file path accepts it");

        byte[] key = WIDEVINE_KEY.clone();
        AmdlBridge.INSTANCE.openStream(key).close();
        boolean wiped = true;
        for (byte b : key) wiped &= b == 0;
        check(wiped, "opening a stream wipes the key it was given");
        try (AtmosStreamDecryptor stream = AmdlBridge.INSTANCE.openStream(WIDEVINE_KEY.clone())) {
            check(stream.take().getCount() == 0, "nothing is taken from a fresh decryptor");
            stream.feed(asset, 0, 0);
            check(stream.take().getCount() == 0, "an empty chunk changes nothing");
            stream.feed(asset, 0, asset.length);
            stream.take();
            stream.finish();
            stream.take();
            check(stream.take().getCount() == 0, "nothing is left after the end");
            try {
                stream.feed(asset, 0, 1);
                throw new AssertionError("FAILED: a finished stream accepted data");
            } catch (Exception expected) {
                check(expected instanceof AtmosNativeException && expected.getMessage().contains("end"),
                    "data after the end is refused: " + expected.getMessage());
            }
            try {
                stream.feed(new byte[10], 4, 7);
                throw new AssertionError("FAILED: a chunk outside its array was accepted");
            } catch (Exception expected) {
                check(expected instanceof AtmosNativeException, "a chunk outside its array is refused: " + expected.getMessage());
            }
        }
        AtmosStreamDecryptor released = AmdlBridge.INSTANCE.openStream(WIDEVINE_KEY.clone());
        released.close();
        try {
            released.feed(asset, 0, 1);
            throw new AssertionError("FAILED: a released stream accepted data");
        } catch (IllegalStateException expected) {
            check(true, "a released decryptor refuses to work");
        }
        check(AmdlNative.nativeFeedTrackStream(424242L, new byte[8], 0, 8) == -1 && AmdlNative.nativeLastError() != null,
            "a stale native handle reports an error instead of touching freed memory");

        // A wrong key yields garbage, never an error: the E-AC-3 check on the stream is what refuses it.
        byte[] wrong = new byte[16];
        new Random(9).nextBytes(wrong);
        Streamed miskeyed = streamDecrypt(wrong, asset, 64 * 1024);
        AtmosTrackStream sink = new AtmosTrackStream("1");
        sink.append(miskeyed.bytes(), 0, miskeyed.sizeTable(), miskeyed.sizes.size());
        check(!sink.getLooksLikeEc3() && !Arrays.equals(miskeyed.bytes(), plain), "a wrong key yields a stream that is not E-AC-3");
        sink.close();
    }
    // ---------------------------------------------------------------- streaming (pure JVM)

    /**
     * Streams the asset from a socket of its own, in pieces with a pause after each, the
     * way a slower line delivers it. It can answer with an error, stop for good, or announce
     * a wrong length, and it reports when the module hangs up on it.
     */
    private static final class Trickle {
        final byte[] asset;
        final int piece;
        final long pauseMs;
        final ServerSocket socket;
        volatile int code = 200;

        /** Added to the announced length. */
        volatile int extraLength;

        /** Stops the transfer for good once seen. */
        volatile boolean abort;

        volatile int sent;
        volatile boolean finished;
        volatile boolean disconnected;
        final CountDownLatch firstPiece = new CountDownLatch(1);

        Trickle(byte[] asset, int piece, long pauseMs) throws IOException {
            this.asset = asset;
            this.piece = piece;
            this.pauseMs = pauseMs;
            socket = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
            Thread worker = new Thread(this::serve, "atmos-trickle");
            worker.setDaemon(true);
            worker.start();
        }

        /** Where the variant playlist sends the asset. */
        String uri() {
            return "http://127.0.0.1:" + socket.getLocalPort() + "/song.m4a";
        }

        void close() throws IOException {
            socket.close();
        }

        private void serve() {
            // Every request gets the whole answer, then its socket is closed.
            while (!socket.isClosed()) {
                try (Socket peer = socket.accept()) {
                    answer(peer);
                } catch (IOException failed) {
                    // A client that went away does not end the server; closing it does.
                    if (socket.isClosed()) return;
                }
            }
        }

        private void answer(Socket peer) throws IOException {
            InputStream in = peer.getInputStream();
            // A GET has no body: the request ends at the empty line.
            StringBuilder head = new StringBuilder();
            while (!head.toString().endsWith("\r\n\r\n") && head.length() < 65536) {
                int next = in.read();
                if (next < 0) return;
                head.append((char) next);
            }
            OutputStream out = peer.getOutputStream();
            int announced = code == 200 ? asset.length + extraLength : 0;
            out.write(("HTTP/1.1 " + code + (code == 200 ? " OK" : " Error") + "\r\nContent-Type: audio/mp4\r\nContent-Length: " + announced
                + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            if (code != 200) {
                finished = true;
                return;
            }
            try {
                for (int at = 0; at < asset.length; at += piece) {
                    if (abort) return;
                    int size = Math.min(piece, asset.length - at);
                    out.write(asset, at, size);
                    out.flush();
                    sent = at + size;
                    firstPiece.countDown();
                    if (pauseMs > 0) Thread.sleep(pauseMs);
                }
                finished = true;
            } catch (IOException gone) {
                // The module hung up: its end of the socket is closed, so a write fails.
                disconnected = true;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** A stream decryptor for checks without the native one: every [frame] bytes fed are one sample, passed on as they are. */
    private static final class SlicingDecryptor implements AtmosStreamDecryptor {
        private final int frame;
        private final boolean garble;
        private final ByteArrayOutputStream held = new ByteArrayOutputStream();

        SlicingDecryptor(int frame, boolean garble) {
            this.frame = frame;
            this.garble = garble;
        }

        @Override
        public void feed(byte[] data, int offset, int length) {
            held.write(data, offset, length);
        }

        @Override
        public void finish() {}

        @Override
        public DecryptedSamples take() {
            byte[] bytes = held.toByteArray();
            held.reset();
            int count = bytes.length / frame;
            if (bytes.length % frame != 0) held.write(bytes, count * frame, bytes.length % frame);
            if (count == 0) return DecryptedSamples.Companion.getEMPTY();
            int[] sizes = new int[count];
            Arrays.fill(sizes, frame);
            if (garble) for (int index = 0; index < count * frame; index++) bytes[index] ^= (byte) 0xA5;
            return new DecryptedSamples(Arrays.copyOf(bytes, count * frame), sizes);
        }

        @Override
        public void close() {}
    }

    /** Sample [index] of [source]. */
    private static byte[] sample(AtmosSource source, int index) {
        ByteBuffer one = ByteBuffer.allocate(1 << 16);
        return Arrays.copyOf(one.array(), source.copyFrame(index, one));
    }

    /** The samples of [source], concatenated. */
    private static byte[] samples(AtmosSource source) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int index = 0; index < source.getFrameCount(); index++) {
            byte[] bytes = sample(source, index);
            out.write(bytes, 0, bytes.length);
        }
        return out.toByteArray();
    }

    /** Lets [count] more samples arrive at [stream], one 32 ms sync frame each. */
    private static void receive(AtmosTrackStream stream, int count) {
        if (count > 0 && stream != null && !stream.getComplete()) stream.append(ec3Frames(3072, count), 0, sizes(3072, count), count);
    }

    private static void testAtmosTrackStream() throws Exception {
        System.out.println("  [stream] track source");
        byte[] frames = ec3Frames(3072, 8);
        AtmosTrackStream stream = new AtmosTrackStream("5");
        check(stream.getFrameCount() == 0 && !stream.getComplete() && stream.getFailure() == null && !stream.getLooksLikeEc3()
                && stream.getDurationMs() == 0 && stream.getTrackId().equals("5") && stream.frameIndexForSample(0) == -1,
            "a fresh stream is empty and open: " + stream);
        check(stream.awaitFrame(0, 0) == AtmosAwait.PENDING, "nothing can be read from a fresh stream");

        // Three samples whose bytes sit at an offset inside a larger array.
        byte[] carrier = new byte[3072 * 3 + 100];
        System.arraycopy(frames, 0, carrier, 50, 3072 * 3);
        stream.append(carrier, 50, new int[]{3072, 3072, 3072}, 3);
        check(stream.getFrameCount() == 3 && stream.getDurationSamples() == 3 * 1536 && stream.getDurationMs() == 96
                && stream.getLooksLikeEc3() && !stream.getComplete(),
            "three samples are in and the stream stays open: " + stream);
        check(stream.samplePts(0) == 0 && stream.samplePts(1) == 1536 && stream.samplePts(2) == 3072, "each sample is one 1536-sample sync frame");
        check(stream.frameIndexForSample(0) == 0 && stream.frameIndexForSample(1535) == 0 && stream.frameIndexForSample(1536) == 1
                && stream.frameIndexForSample(3200) == 2 && stream.frameIndexForSample(1_000_000) == 2,
            "positions map onto the samples received so far");
        check(Arrays.equals(sample(stream, 1), Arrays.copyOfRange(frames, 3072, 6144)), "a sample is copied byte for byte");
        check(stream.awaitFrame(2, 0) == AtmosAwait.READY && stream.awaitFrame(3, 0) == AtmosAwait.PENDING && stream.awaitFrame(300, 0) == AtmosAwait.PENDING,
            "what has arrived is ready at once; the rest is pending");
        check(AtmosSourceKt.runsDry(stream, 0), "a host at 0 ms is already within a quarter second of 96 ms of audio");

        // Growing past the first allocation keeps every earlier sample.
        byte[] many = ec3Frames(3072, 3000);
        for (int round = 0; round < 3; round++) stream.append(many, 0, sizes(3072, 3000), 3000);
        check(stream.getFrameCount() == 9003 && stream.getDurationMs() == 9003L * 32 && stream.getLooksLikeEc3(), "9003 samples after growing: " + stream);
        check(Arrays.equals(sample(stream, 0), Arrays.copyOfRange(frames, 0, 3072))
                && Arrays.equals(sample(stream, 4096), Arrays.copyOfRange(many, 1093 * 3072, 1094 * 3072))
                && Arrays.equals(sample(stream, 9002), Arrays.copyOfRange(many, 2999 * 3072, 3000 * 3072))
                && stream.samplePts(9002) == 9002L * 1536 && stream.frameIndexForSample(9002L * 1536) == 9002,
            "the samples before and after a growth are intact");
        check(!AtmosSourceKt.runsDry(stream, 200_000) && !AtmosSourceKt.runsDry(stream, 287_846) && AtmosSourceKt.runsDry(stream, 287_847),
            "the host runs dry from 250 ms before the last sample arrived");

        stream.finish();
        check(stream.getComplete() && stream.getFailure() == null && stream.awaitFrame(9003, 1000) == AtmosAwait.ENDED,
            "a finished stream ends a wait at once");
        check(!AtmosSourceKt.runsDry(stream, 10_000_000), "a complete source never runs dry");
        try {
            stream.append(frames, 0, new int[]{3072}, 1);
            throw new AssertionError("FAILED: a finished stream accepted data");
        } catch (IllegalStateException expected) {
            check(true, "a finished stream accepts no more data");
        }
        stream.close();
        check(stream.getFrameCount() == 0 && stream.getCancelled().get() && stream.awaitFrame(0, 0) == AtmosAwait.ENDED, "a closed stream holds nothing");

        AtmosTrackStream negative = new AtmosTrackStream("1");
        try {
            negative.append(frames, 0, new int[]{3072, -1}, 2);
            throw new AssertionError("FAILED: a negative sample size was accepted");
        } catch (IllegalArgumentException expected) {
            check(negative.getFrameCount() == 0 && negative.getDurationMs() == 0, "a negative sample size is refused before anything changes");
        }
        negative.close();

        AtmosTrackStream broken = new AtmosTrackStream("2");
        broken.append(frames, 0, new int[]{3072}, 1);
        broken.fail(new IOException("线路中断"));
        check(broken.getComplete() && "线路中断".equals(broken.getFailure().getMessage()) && broken.awaitFrame(0, 0) == AtmosAwait.READY
                && broken.awaitFrame(1, 0) == AtmosAwait.FAILED,
            "a failed stream keeps what arrived and says why the rest is missing");
        broken.fail(new IOException("后来才失败"));
        broken.finish();
        check("线路中断".equals(broken.getFailure().getMessage()) && broken.getFrameCount() == 1, "the first failure is the one reported");
        broken.close();

        AtmosTrackStream garbage = new AtmosTrackStream("3");
        byte[] noise = new byte[3072 * 4];
        new Random(4).nextBytes(noise);
        garbage.append(noise, 0, sizes(3072, 4), 4);
        check(!garbage.getLooksLikeEc3() && garbage.getFrameCount() == 4 && garbage.getDurationMs() == 128,
            "garbage does not pass for E-AC-3; its samples still count as one frame each");
        garbage.close();

        // A reader waits for the receiver, and gives up after its timeout.
        AtmosTrackStream slow = new AtmosTrackStream("4");
        long started = System.nanoTime();
        check(slow.awaitFrame(0, 60) == AtmosAwait.PENDING && System.nanoTime() - started >= 40_000_000L, "a wait times out without data");
        Thread feeder = new Thread(() -> {
            try {
                Thread.sleep(150);
            } catch (InterruptedException ignored) {
                return;
            }
            slow.append(frames, 0, sizes(3072, 8), 8);
        });
        feeder.start();
        started = System.nanoTime();
        check(slow.awaitFrame(7, 5000) == AtmosAwait.READY && System.nanoTime() - started >= 100_000_000L,
            "a reader is woken when the sample it waits for arrives");
        feeder.join();
        slow.close();

        // An interrupted reader leaves with "pending"; the engine then sees its stop flag.
        AtmosTrackStream quiet = new AtmosTrackStream("6");
        AtomicBoolean outcome = new AtomicBoolean();
        AtomicBoolean flag = new AtomicBoolean();
        Thread reader = new Thread(() -> {
            outcome.set(quiet.awaitFrame(0, 10_000) == AtmosAwait.PENDING);
            flag.set(Thread.currentThread().isInterrupted());
        });
        reader.start();
        Thread.sleep(80);
        reader.interrupt();
        reader.join(5000);
        check(!reader.isAlive() && outcome.get() && flag.get(), "an interrupted wait returns pending and keeps the interrupt flag");
        quiet.close();

        // awaitEnd blocks until the stream is complete.
        AtmosTrackStream awaited = new AtmosTrackStream("7");
        awaited.append(frames, 0, sizes(3072, 2), 2);
        Thread endWaiter = new Thread(awaited::awaitEnd);
        endWaiter.start();
        Thread.sleep(50);
        check(endWaiter.isAlive(), "awaitEnd blocks while the stream is open");
        awaited.fail(new IOException("等不到"));
        endWaiter.join(5000);
        check(!endWaiter.isAlive() && "等不到".equals(awaited.getFailure().getMessage()), "and returns once the stream has failed");
        awaited.close();

        // A reader follows a receiver that appends one sample at a time.
        AtmosTrackStream racing = new AtmosTrackStream("8");
        byte[] expected = ec3Frames(3072, 1200);
        AtomicBoolean same = new AtomicBoolean(true);
        Thread follower = new Thread(() -> {
            int seen = 0;
            while (seen < 1200) {
                if (racing.awaitFrame(seen, 2000) != AtmosAwait.READY) {
                    same.set(false);
                    return;
                }
                if (!Arrays.equals(sample(racing, seen), Arrays.copyOfRange(expected, seen * 3072, seen * 3072 + 3072))) same.set(false);
                seen++;
            }
        });
        follower.start();
        for (int index = 0; index < 1200; index++) racing.append(expected, index * 3072, new int[]{3072}, 1);
        follower.join(10_000);
        check(!follower.isAlive() && same.get() && racing.getFrameCount() == 1200, "a reader sees every sample a receiver appends, intact and in order");
        racing.close();
    }

    private static void testAtmosCursor() {
        System.out.println("  [stream] cursor");
        byte[] frames = ec3Frames(3072, 4);
        ByteBuffer dst = ByteBuffer.allocateDirect(4096);
        List<Long> stamps = new ArrayList<>();
        Function2<ByteBuffer, Long, Unit> send = (data, at) -> {
            stamps.add(at);
            data.clear();
            return Unit.INSTANCE;
        };

        AtmosCursor cursor = new AtmosCursor(new AtmosTrack(frames, sizes(3072, 4)));
        check(cursor.seek(4000) && cursor.getIndex() == 2, "a complete track is seeked anywhere, onto the frame that carries the position");
        check(cursor.feed(dst, 0, send) == AtmosChunk.SAMPLE && stamps.get(stamps.size() - 1) == 3072L, "the first sample after a seek carries its PTS");
        check(cursor.feed(dst, 0, send) == AtmosChunk.SAMPLE && stamps.get(stamps.size() - 1) == OpenJocDecoder.NO_PTS
                && cursor.feed(dst, 0, send) == AtmosChunk.ENDED, "the next one does not, and the track ends after its last sample");
        check(cursor.seek(-9) && cursor.getIndex() == 0 && cursor.getPts() == 0, "a position before the start is clamped onto the first frame");

        AtmosTrackStream stream = new AtmosTrackStream("1");
        AtmosCursor live = new AtmosCursor(stream);
        check(!live.seek(0), "a stream that has received nothing cannot be seeked");
        stream.append(frames, 0, sizes(3072, 2), 2);
        check(live.seek(1536) && live.getIndex() == 1 && !live.seek(3200), "a stream is seeked only as far as it has arrived");
        live.seek(0);
        check(live.feed(dst, 0, send) == AtmosChunk.SAMPLE && live.feed(dst, 0, send) == AtmosChunk.SAMPLE, "the samples that arrived are read");
        long started = System.nanoTime();
        check(live.feed(dst, 30, send) == AtmosChunk.PENDING && System.nanoTime() - started >= 20_000_000L,
            "reading past what has arrived waits for the timeout and reports pending");
        check(live.feed(dst, 0, send) == AtmosChunk.PENDING, "and does not move past the sample it is waiting for");
        stream.append(frames, 2 * 3072, sizes(3072, 2), 2);
        check(live.feed(dst, 0, send) == AtmosChunk.SAMPLE, "a sample that arrived meanwhile is read");
        stream.finish();
        check(live.feed(dst, 1000, send) == AtmosChunk.SAMPLE && live.feed(dst, 1000, send) == AtmosChunk.ENDED, "a finished stream ends without waiting");
        stream.close();

        AtmosTrackStream failed = new AtmosTrackStream("2");
        failed.append(frames, 0, sizes(3072, 1), 1);
        AtmosCursor broken = new AtmosCursor(failed);
        check(broken.feed(dst, 0, send) == AtmosChunk.SAMPLE, "the first sample of a stream that is about to fail is read");
        failed.fail(new IOException("线路中断"));
        try {
            broken.feed(dst, 1000, send);
            throw new AssertionError("FAILED: a failed stream was read");
        } catch (Exception expected) {
            // Kotlin does not declare the checked exception of a failed read.
            check(expected instanceof IOException && expected.getMessage().contains("线路中断"),
                "reading a failed stream fails with its reason: " + expected);
        }
        failed.close();
    }

    /** Receives enough of [stream] for the host at [positionMs] and brings [machine] to active. */
    private static void activate(TakeoverMachine machine, List<TakeoverAction> log, AtmosTrackStream stream, long positionMs) {
        int needed = (int) ((positionMs + machine.getLeadMs() + 31) / 32);
        receive(stream, needed - stream.getFrameCount());
        log.clear();
        machine.tick(true, null, host(stream.getTrackId(), positionMs, true));
        // After a yield the machine asks for the track again; the controller hands back the stream it kept.
        if (!log.isEmpty() && log.get(0) instanceof TakeoverAction.Resolve) {
            machine.resolved(((TakeoverAction.Resolve) log.get(0)).getGeneration(), stream, null);
            log.clear();
            machine.tick(true, null, host(stream.getTrackId(), positionMs, true));
        }
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Start && ((TakeoverAction.Start) log.get(0)).getTrack() == stream,
            "a stream that covers the host position starts the engine: " + log);
        machine.started(true, null);
        log.clear();
    }

    private static void testTakeoverMachineStreams() {
        System.out.println("  [takeover] state machine with a stream");
        List<TakeoverAction> log = new ArrayList<>();
        TakeoverMachine machine = new TakeoverMachine(actions -> {
            log.addAll(actions);
            return Unit.INSTANCE;
        });
        long lead = TakeoverMachine.START_LEAD_MS;

        // Nothing received yet: the machine waits and says how much is in.
        AtmosTrackStream stream = new AtmosTrackStream("1");
        machine.tick(true, null, host("1", 10_000, true));
        machine.resolved(lastResolve(log).getGeneration(), stream, null);
        log.clear();
        machine.tick(true, null, host("1", 10_200, true));
        check(log.isEmpty() && machine.getPhase() == TakeoverMachine.Phase.RESOLVING && machine.getStatus().startsWith(TakeoverMachine.RECEIVING),
            "a stream that has received nothing is waited for: " + machine.getStatus());
        check(machine.getStatus().contains("已接收 0 秒"), "the wait says how much has arrived: " + machine.getStatus());

        // The engine starts once the stream covers the host position with the lead to spare, not before.
        receive(stream, 387);
        machine.tick(true, null, host("1", 10_400, true));
        check(log.isEmpty() && machine.getStatus().contains("已接收 12 秒"), "not yet, the lead is not in hand: " + machine.getStatus());
        receive(stream, 1);
        machine.tick(true, null, host("1", 10_400, true));
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Start && ((TakeoverAction.Start) log.get(0)).getTrack() == stream
                && ((TakeoverAction.Start) log.get(0)).getPositionMs() == 10_400,
            "the stream starts the engine once it holds the lead: " + log);
        machine.started(true, null);
        log.clear();

        // The host outgrew what has arrived: the engine steps aside, nothing is blamed, the data is kept.
        machine.engineYielded(false);
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Stop && ((TakeoverAction.Stop) log.get(0)).getKeepData()
                && TakeoverMachine.RECEIVING.equals(((TakeoverAction.Stop) log.get(0)).getReason())
                && machine.getPhase() == TakeoverMachine.Phase.IDLE && machine.getLeadMs() == lead,
            "a yield releases the host, keeps the data and leaves the lead alone: " + log);
        log.clear();
        machine.tick(true, null, host("1", 60_000, true));
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Resolve && ((TakeoverAction.Resolve) log.get(0)).getTrackId().equals("1"),
            "the same track is resolved again at once: " + log);
        machine.resolved(lastResolve(log).getGeneration(), stream, null);
        log.clear();
        machine.tick(true, null, host("1", 60_200, true));
        check(log.isEmpty() && machine.getPhase() == TakeoverMachine.Phase.RESOLVING, "and it waits for the new host position to be received");

        // A download that could not keep up: each yield doubles the lead, up to a ceiling.
        for (int expected = 2; expected <= 8; expected *= 2) {
            activate(machine, log, stream, 12_000);
            machine.engineYielded(true);
            check(machine.getLeadMs() == expected * lead, "a yield of a slow download raises the lead to " + expected + "x");
        }
        activate(machine, log, stream, 12_000);
        machine.engineYielded(true);
        check(machine.getLeadMs() == TakeoverMachine.MAX_LEAD_MS, "the lead stops at its ceiling: " + machine.getLeadMs());

        // Another track starts from the plain lead.
        activate(machine, log, stream, 12_000);
        log.clear();
        machine.tick(true, null, host("2", 0, true));
        check(log.size() == 2 && log.get(0) instanceof TakeoverAction.Stop && !((TakeoverAction.Stop) log.get(0)).getKeepData()
                && log.get(1) instanceof TakeoverAction.Resolve && machine.getLeadMs() == lead,
            "a new track releases the old one and starts from the plain lead: " + log);

        // The engine could not start at the host position: back to waiting, nothing failed.
        AtmosTrackStream late = new AtmosTrackStream("2");
        receive(late, 63);
        machine.resolved(lastResolve(log).getGeneration(), late, null);
        log.clear();
        machine.tick(true, null, host("2", 0, true));
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Start, "two seconds of audio cover the start of the track: " + log);
        log.clear();
        machine.startDeferred();
        check(log.isEmpty() && machine.getPhase() == TakeoverMachine.Phase.RESOLVING && machine.getStatus().equals(TakeoverMachine.RECEIVING),
            "a start the stream was not ready for is put back to waiting");
        machine.tick(true, null, host("2", 400, true));
        check(log.isEmpty(), "the host has moved past what has arrived, so it keeps waiting: " + machine.getStatus());
        receive(late, 100);
        machine.tick(true, null, host("2", 400, true));
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Start && ((TakeoverAction.Start) log.get(0)).getPositionMs() == 400,
            "and starts once the stream covers the host again: " + log);
        machine.started(true, null);
        machine.startDeferred();
        check(machine.getPhase() == TakeoverMachine.Phase.ACTIVE, "a deferred start is ignored once the engine runs");
        log.clear();
        late.close();

        // A stream that fails while it is waited for gives the track up with its reason.
        AtmosTrackStream dying = new AtmosTrackStream("3");
        machine.tick(true, null, host("3", 0, true));
        machine.resolved(lastResolve(log).getGeneration(), dying, null);
        dying.fail(new IOException("下载音轨失败 (HTTP 403)"));
        log.clear();
        machine.tick(true, null, host("3", 0, true));
        check(log.isEmpty() && machine.getPhase() == TakeoverMachine.Phase.IDLE && machine.getStatus().contains("403"),
            "a failed stream gives the track up with its reason: " + machine.getStatus());
        machine.tick(true, null, host("3", 200, true));
        check(log.isEmpty(), "and the track is not resolved again");

        // Leaving while waiting for data releases the stream like an engine.
        AtmosTrackStream waiting = new AtmosTrackStream("4");
        machine.tick(true, null, host("4", 0, true));
        machine.resolved(lastResolve(log).getGeneration(), waiting, null);
        log.clear();
        machine.tick(true, null, host("4", 200, true));
        machine.tick(false, "请先连接耳机", host("4", 200, false));
        check(log.size() == 1 && log.get(0) instanceof TakeoverAction.Stop && !((TakeoverAction.Stop) log.get(0)).getKeepData()
                && "请先连接耳机".equals(((TakeoverAction.Stop) log.get(0)).getReason()),
            "switched off while waiting for data: the stream is released: " + log);
        machine.tick(true, null, host("4", 200, true));
        machine.resolved(lastResolve(log).getGeneration(), waiting, null);
        List<TakeoverAction> released = machine.shutdown();
        check(released.size() == 1 && released.get(0) instanceof TakeoverAction.Stop, "shutdown while waiting for data releases the stream too");
        waiting.close();

        // Random walk over streams: whatever the order of events, the host is muted exactly while the
        // engine is active, a yield is never held against the track, and nothing is asked of an engine
        // that is not there.
        List<TakeoverAction> all = new ArrayList<>();
        TakeoverMachine walker = new TakeoverMachine(actions -> {
            all.addAll(actions);
            return Unit.INSTANCE;
        });
        Random random = new Random(20261214L);
        AtmosTrackStream source = null;
        boolean muted = false;
        String current = "1";
        int violations = 0;
        int yields = 0;
        int starts = 0;
        int streamStarts = 0;
        for (int step = 0; step < 20000; step++) {
            int before = all.size();
            boolean enabled = random.nextInt(10) != 0;
            switch (random.nextInt(18)) {
                case 0, 1, 2, 3, 4 -> {
                    if (random.nextInt(7) == 0) current = String.valueOf(random.nextInt(200));
                    walker.tick(enabled, enabled ? null : "强开杜比已关闭",
                        host(current, random.nextBoolean() ? random.nextInt(300_000) : random.nextInt(6000), random.nextBoolean()));
                }
                case 5, 6 -> {
                    TakeoverAction.Resolve pending = lastResolve(all);
                    if (pending != null) {
                        int roll = random.nextInt(5);
                        if (roll == 0) walker.resolved(pending.getGeneration(), null, new IOException("网络失败"));
                        else if (roll == 1) walker.resolved(pending.getGeneration(), dummyTrack(), null);
                        else {
                            source = new AtmosTrackStream(pending.getTrackId());
                            walker.resolved(pending.getGeneration(), source, null);
                        }
                    }
                }
                case 7, 8, 9, 10 -> receive(source, random.nextInt(40));
                case 11 -> {
                    if (source != null) {
                        if (random.nextBoolean()) source.fail(new IOException("线路中断"));
                        else source.finish();
                    }
                }
                case 12, 13 -> walker.started(random.nextInt(5) != 0, "音频引擎启动失败");
                case 14, 15, 16 -> walker.engineYielded(random.nextBoolean());
                default -> {
                    walker.startDeferred();
                    walker.engineStopped("解码失败", true);
                }
            }
            for (TakeoverAction action : all.subList(before, all.size())) {
                if (action == MUTE) muted = true;
                if (action instanceof TakeoverAction.Stop) muted = false;
                if (action instanceof TakeoverAction.Start start) {
                    starts++;
                    if (start.getTrack() instanceof AtmosTrackStream) streamStarts++;
                }
                if (action instanceof TakeoverAction.Stop stop && stop.getKeepData()) {
                    yields++;
                    if (!TakeoverMachine.RECEIVING.equals(stop.getReason())) violations++;
                }
                if ((action == PAUSE || action == RESUME || action instanceof TakeoverAction.SetVolume)
                        && walker.getPhase() != TakeoverMachine.Phase.ACTIVE) violations++;
            }
            if (muted != (walker.getPhase() == TakeoverMachine.Phase.ACTIVE)) violations++;
        }
        List<TakeoverAction> end = walker.shutdown();
        check(end.size() <= 1 && (!muted || end.size() == 1 && end.get(0) instanceof TakeoverAction.Stop), "the walk ends with the host released: " + end);
        check(violations == 0, "muted exactly while active through 20000 steps over streams: " + violations);
        check(starts > 40 && streamStarts > 15 && yields > 12,
            "the walk exercised starts (" + starts + ", " + streamStarts + " of them on streams) and yields (" + yields + ")");
    }

    private static void testCacheWriter() throws IOException {
        System.out.println("  [stream] cache writer");
        File directory = Files.createTempDirectory("atmos-cache-writer").toFile();
        try {
            AtmosTrackCache cache = new AtmosTrackCache(directory, () -> 1024L * 1024L);
            AtmosTrackCache.Writer dropped = cache.writer("1");
            dropped.write(new byte[5000], 0, 5000);
            dropped.close();
            check(cache.get("1") == null && directory.listFiles().length == 0, "a writer that is only closed leaves no trace");

            AtmosTrackCache.Writer kept = cache.writer("1");
            kept.write(new byte[3000], 0, 3000);
            kept.write(new byte[3000], 1000, 2000);
            kept.commit();
            kept.close();
            byte[] cached = cache.get("1");
            check(cached != null && cached.length == 5000 && cache.sizeBytes() == 5000, "a committed writer caches exactly what was written");

            AtmosTrackCache.Writer replaced = cache.writer("1");
            replaced.write(new byte[10], 0, 10);
            replaced.commit();
            check(cache.get("1").length == 10 && directory.listFiles().length == 1, "a later download replaces the cached asset");

            AtmosTrackCache.Writer partial = cache.writer("2");
            partial.write(new byte[64], 0, 64);
            check(cache.get("2") == null && cache.sizeBytes() == 10, "a download in progress is not an asset yet");
            cache.clear();
            check(cache.get("1") == null && cache.sizeBytes() == 0, "clearing removes every finished asset");
            // A part still open for writing can only go once its writer is done with it.
            partial.commit();
            partial.close();
            check(cache.sizeBytes() == 0, "an in-flight commit cannot undo clear");
            check(directory.listFiles().length == 0, "and the download that was cleared leaves nothing behind once it ends: " + List.of(directory.list()));

            File orphan = new File(directory, "track-999999.part");
            Files.write(orphan.toPath(), new byte[32]);
            check(orphan.setLastModified(System.currentTimeMillis() - 7_200_000L), "the part of a download a former process dropped is aged");
            AtmosTrackCache.Writer next = cache.writer("3");
            next.write(new byte[8], 0, 8);
            check(!orphan.exists() && directory.listFiles().length == 1, "and is discarded by the next download, which starts a part of its own");
            next.close();
            check(directory.listFiles().length == 0, "an uncommitted download leaves nothing behind");
        } finally {
            deleteRecursively(directory);
        }
    }

    /**
     * The client against a server that sends the asset in pieces: samples come out while
     * the asset is still on the wire, the ciphertext is cached once it is whole, and a
     * download that is cancelled, cut short or wrong ends without a trace.
     */
    private static void testClientStreaming(boolean nativeRun) throws Exception {
        System.out.println("  [client] streaming asset" + (nativeRun ? " with the native decryptor" : ""));
        Recording recording = new Recording();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", recording);
        server.start();
        File cacheDirectory = Files.createTempDirectory("atmos-stream-cache").toFile();
        // The asset itself comes from slow servers of their own; the rest from the one above.
        List<Trickle> trickles = new ArrayList<>();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            recording.base = base;
            AtmosEndpoints endpoints = new AtmosEndpoints(base + "/v1/play/assets",
                base + "/WebObjects/MZPlay.woa/wa/acquireWebPlaybackLicense", "https://music.apple.com");
            byte[] key = WIDEVINE_KEY.clone();
            AtmosTrackCache cache = new AtmosTrackCache(cacheDirectory, () -> 8L * 1024L * 1024L);

            // 180 samples (540 KB) in 45 pieces of four, a pause after each. Past the 512 KB from
            // which the JDK drops a partly read response at once instead of draining it for reuse.
            byte[] clear = ec3Frames(3072, 180);
            byte[] asset;
            Function2<byte[], byte[], AtmosTrack> whole;
            Function1<byte[], AtmosStreamDecryptor> streams;
            if (nativeRun) {
                asset = streamAsset(clear, new int[]{3072}, 0, Layout.FIVE_A_FRAGMENT);
                whole = (contentKey, encrypted) -> {
                    try {
                        return AmdlBridge.INSTANCE.decryptTrack(contentKey, encrypted);
                    } catch (AtmosNativeException failure) {
                        throw new IllegalStateException(failure);
                    }
                };
                streams = contentKey -> {
                    try {
                        return AmdlBridge.INSTANCE.openStream(contentKey);
                    } catch (AtmosNativeException failure) {
                        throw new IllegalStateException(failure);
                    }
                };
            } else {
                asset = clear;
                whole = (contentKey, encrypted) -> new AtmosTrack(encrypted, sizes(3072, encrypted.length / 3072));
                streams = contentKey -> new SlicingDecryptor(3072, false);
            }
            AppleMusicAtmosClient[] client = new AppleMusicAtmosClient[1];
            client[0] = new AppleMusicAtmosClient(new AtmosCredentials(DEV_TOKEN, MUT_TOKEN), null,
                new AtmosHttp(3000, 3000, 1024L * 1024L, neverCancelled()), endpoints, recordingExchange(key, new ArrayList<>()),
                whole, cache, streams);

            // Samples while the asset is still on the wire.
            Trickle trickle = new Trickle(asset, 4 * 3072, 20);
            recording.songUri = trickle.uri();
            trickles.add(trickle);
            List<String> stages = Collections.synchronizedList(new ArrayList<>());
            long started = System.nanoTime();
            AtmosTrackStream stream = client[0].open("11", stage -> {
                stages.add(stage);
                return Unit.INSTANCE;
            });
            check(trickle.firstPiece.await(5, TimeUnit.SECONDS), "the asset request reaches the server");
            for (int poll = 0; poll < 400 && stream.getFrameCount() == 0; poll++) Thread.sleep(5);
            long firstSampleMs = (System.nanoTime() - started) / 1_000_000L;
            check(stream.getFrameCount() > 0 && !stream.getComplete() && !trickle.finished,
                "samples are out while the asset is still being received (" + stream + ", server at " + trickle.sent + " of " + asset.length + ")");
            stream.awaitEnd();
            long wholeMs = (System.nanoTime() - started) / 1_000_000L;
            // The server marks the transfer complete after its last pause.
            for (int poll = 0; poll < 400 && !trickle.finished; poll++) Thread.sleep(5);
            check(stream.getFailure() == null && stream.getComplete() && stream.getFrameCount() == 180 && Arrays.equals(samples(stream), clear),
                "the whole asset arrives intact: " + stream);
            check(firstSampleMs < wholeMs / 2, "the first sample came well before the whole asset (" + firstSampleMs + " ms of " + wholeMs + " ms)");
            check(stages.equals(List.of("解析资产", "读取主播放列表", "读取音轨列表", "申请许可", "下载并解密")), "the stages are reported from the receiving thread: " + stages);
            check(trickle.finished && Arrays.equals(cache.get("11"), asset) && cacheDirectory.listFiles().length == 1,
                "a download that ran to its end caches the ciphertext and leaves no part behind: " + List.of(cacheDirectory.list()));
            stream.close();

            // The next playback reads the cache: no asset request at all.
            recording.requests.clear();
            ResolvedAtmos cached = client[0].resolve("11", AtmosChecks::stage);
            check(cached.getTrack().getFrameCount() == 180 && cached.getTrack().getComplete() && Arrays.equals(samples(cached.getTrack()), clear)
                    && recording.requests.size() == 4 && recording.requests.get(3).startsWith("POST "),
                "a cached playback decrypts the whole asset and only asks for the licence: " + recording.requests.size() + " requests");

            // Stopped halfway: the server sees the module let go, and nothing stays behind.
            Trickle cancelled = new Trickle(asset, 4 * 3072, 20);
            recording.songUri = cancelled.uri();
            trickles.add(cancelled);
            AtmosTrackStream stopped = client[0].open("12", AtmosChecks::stage);
            check(cancelled.firstPiece.await(5, TimeUnit.SECONDS), "the cancelled download starts");
            for (int poll = 0; poll < 400 && cancelled.sent < 6 * 3072; poll++) Thread.sleep(5);
            int arrived = stopped.getFrameCount();
            stopped.close();
            for (int poll = 0; poll < 400 && !cancelled.disconnected; poll++) Thread.sleep(5);
            check(cancelled.disconnected && !cancelled.finished && stopped.getFrameCount() == 0 && stopped.getCancelled().get(),
                "closing a stream ends the transfer on the server and drops what had arrived (" + arrived + " samples; server disconnected=" + cancelled.disconnected
                + " finished=" + cancelled.finished + " at " + cancelled.sent + " of " + asset.length + ")");
            for (int poll = 0; poll < 400 && cacheDirectory.listFiles().length != 1; poll++) Thread.sleep(5);
            check(cache.get("12") == null && cacheDirectory.listFiles().length == 1, "a cancelled download caches nothing: " + List.of(cacheDirectory.list()));

            // The server gives up halfway.
            Trickle broken = new Trickle(asset, 4 * 3072, 20);
            recording.songUri = broken.uri();
            trickles.add(broken);
            AtmosTrackStream cut = client[0].open("13", AtmosChecks::stage);
            check(broken.firstPiece.await(5, TimeUnit.SECONDS), "the download that will be cut starts");
            for (int poll = 0; poll < 400 && broken.sent < 6 * 3072; poll++) Thread.sleep(5);
            broken.abort = true;
            cut.awaitEnd();
            check(cut.getFailure() != null && cut.getComplete() && cut.getFrameCount() < 180 && cut.getFrameCount() > 0,
                "a transfer that stops halfway fails the stream and keeps what arrived: " + cut.getFailure());
            for (int poll = 0; poll < 400 && cacheDirectory.listFiles().length != 1; poll++) Thread.sleep(5);
            check(!broken.finished && cache.get("13") == null && cacheDirectory.listFiles().length == 1,
                "a download that was cut short caches nothing: " + cut.getFailure());

            // A length that does not match.
            Trickle lying = new Trickle(asset, 4 * 3072, 10);
            lying.extraLength = 1000;
            recording.songUri = lying.uri();
            trickles.add(lying);
            AtmosTrackStream shorted = client[0].open("14", AtmosChecks::stage);
            shorted.awaitEnd();
            check(shorted.getFailure() != null && shorted.getFailure().getMessage().contains("不完整") && cache.get("14") == null,
                "an asset shorter than announced is refused: " + shorted.getFailure());

            // An error status.
            Trickle refusing = new Trickle(asset, 4 * 3072, 0);
            refusing.code = 503;
            recording.songUri = refusing.uri();
            trickles.add(refusing);
            AtmosTrackStream refused = client[0].open("15", AtmosChecks::stage);
            refused.awaitEnd();
            check(refused.getFailure() != null && refused.getFailure().getMessage().contains("503") && refused.getFrameCount() == 0
                    && cache.get("15") == null,
                "an error status fails the stream with its code: " + refused.getFailure());

            // The track after the one playing: received while the listener is still on the one
            // before, handed over as it is once it comes up, and the receiver goes on with it.
            // Nothing of it is waited for as a whole, and nothing is asked for again.
            Trickle following = new Trickle(asset, 4 * 3072, 20);
            recording.songUri = following.uri();
            trickles.add(following);
            AtmosPrefetch ahead = new AtmosPrefetch();
            ahead.keep("17", client[0].open("17", AtmosChecks::stage));
            check(following.firstPiece.await(5, TimeUnit.SECONDS) && ahead.receiving("17") && ahead.unwanted("1", "17") == null,
                "the next track is received while its own turn has not come");
            for (int poll = 0; poll < 400 && ahead.getStream().getFrameCount() < 60; poll++) Thread.sleep(5);
            int before = ahead.getStream().getFrameCount();
            recording.requests.clear();
            long handover = System.nanoTime();
            AtmosTrackStream handed = ahead.release("17");
            check(handed != null && handed.getFrameCount() == before && !handed.getComplete() && !following.finished
                    && System.nanoTime() - handover < 50_000_000L && recording.requests.isEmpty(),
                "its takeover is handed what has arrived, at once and with no request: " + handed);
            check(Arrays.equals(samples(handed), Arrays.copyOf(clear, before * 3072)) && ahead.getStream() == null && !ahead.receiving("17"),
                "every sample that arrived is there, intact, and nothing stays behind");
            for (int poll = 0; poll < 400 && handed.getFrameCount() < before + 12; poll++) Thread.sleep(5);
            check(handed.getFrameCount() >= before + 12 && !handed.getComplete(), "and the receiver goes on with it where it was: " + handed);
            handed.close();
            check(handed.getCancelled().get() && handed.getFrameCount() == 0 && !cache.has("17"),
                "let go of before its end, it caches nothing and its samples are dropped");

            // A wrong key (a garbling decryptor without the native one): refused after the first second of audio.
            Function1<byte[], AtmosStreamDecryptor> wrong = nativeRun ? streams : contentKey -> new SlicingDecryptor(3072, true);
            client[0] = new AppleMusicAtmosClient(new AtmosCredentials(DEV_TOKEN, MUT_TOKEN), null,
                new AtmosHttp(3000, 3000, 1024L * 1024L, neverCancelled()), endpoints,
                recordingExchange(nativeRun ? new byte[16] : key, new ArrayList<>()), whole, cache, wrong);
            Trickle slow = new Trickle(asset, 4 * 3072, 20);
            recording.songUri = slow.uri();
            trickles.add(slow);
            AtmosTrackStream miskeyed = client[0].open("16", AtmosChecks::stage);
            miskeyed.awaitEnd();
            check(miskeyed.getFailure() != null && miskeyed.getFailure().getMessage().contains("E-AC-3") && !miskeyed.getLooksLikeEc3()
                    && miskeyed.getFrameCount() >= 32 && miskeyed.getFrameCount() < 180,
                "a wrong key is refused after the first second of audio, long before the end: " + miskeyed.getFrameCount() + " samples, " + miskeyed.getFailure());
            check(!slow.finished && cache.get("16") == null, "and nothing of it is cached: " + slow.sent + " of " + asset.length + " sent");
            for (int poll = 0; poll < 400 && cacheDirectory.listFiles().length != 1; poll++) Thread.sleep(5);
            check(cacheDirectory.listFiles().length == 1, "the cache holds the one asset that ran to its end: " + List.of(cacheDirectory.list()));
            check(recording.failure == null, "no server-side test failure");
        } finally {
            server.stop(0);
            for (Trickle one : trickles) one.close();
            deleteRecursively(cacheDirectory);
        }
    }
    /** The samples of a source from a position on, as the independent engine reads them. */
    private static void testStreamAudio() throws Exception {
        System.out.println("  [stream] byte stream of a source");
        byte[] frames = ec3Frames(3072, 60);
        byte[] buffer = new byte[8192];
        AtomicInteger pulses = new AtomicInteger();
        AtomicBoolean cancel = new AtomicBoolean();
        // The listener plays on from 64 ms in real time and never past what has arrived.
        AtomicLong[] begun = {new AtomicLong(System.nanoTime())};
        AtmosTrackStream[] live = {new AtmosTrackStream("9")};
        Function0<Long> heard = () -> Math.min(64 + (System.nanoTime() - begun[0].get()) / 1_000_000L, live[0].getDurationMs() - 1);
        StreamAudio audio = new StreamAudio(live[0], cancel, heard, () -> { pulses.incrementAndGet(); return Unit.INSTANCE; });

        check(audio.getArriving() && audio.getDurationMs() == 0 && audio.read(buffer, 0, 8) == -1 && audio.read(buffer, 0, 0) == 0,
            "an unpositioned stream is empty");
        try {
            audio.seekToMs(0);
            throw new AssertionError("FAILED: an empty stream was positioned");
        } catch (Exception expected) {
            // Kotlin declares no checked exception here.
            check(expected instanceof SourceShort && !((SourceShort) expected).getSlow(),
                "a stream that has received nothing has no position to go to: " + expected);
        }

        live[0].append(frames, 0, sizes(3072, 20), 20);
        check(audio.seekToMs(64) == 64 && audio.seekToMs(70) == 64 && audio.seekToMs(-5) == 0 && audio.seekToMs(384) == 384
                && audio.getDurationMs() == 640,
            "a position starts on the sample that carries it and reports that sample's time");
        try {
            audio.seekToMs(391);
            throw new AssertionError("FAILED: a seek into the playback margin was accepted");
        } catch (Exception expected) {
            check(expected instanceof SourceShort && !((SourceShort) expected).getSlow(),
                "a position within a quarter second of what has arrived is refused at once: " + expected);
        }

        // What has arrived is read in full and byte for byte; then the reader waits while the
        // listener still has audio, and only gives up once they are within the margin.
        audio.seekToMs(64);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        begun[0].set(System.nanoTime());
        try {
            int read;
            while ((read = audio.read(buffer, 0, buffer.length)) >= 0) out.write(buffer, 0, read);
            throw new AssertionError("FAILED: an open stream ended");
        } catch (Exception fell) {
            long waited = (System.nanoTime() - begun[0].get()) / 1_000_000L;
            check(fell instanceof SourceShort && ((SourceShort) fell).getSlow() && waited >= 300,
                "a stream with nothing more gives up once the listener nears its edge: " + fell + " after " + waited);
        }
        check(Arrays.equals(out.toByteArray(), Arrays.copyOfRange(frames, 2 * 3072, 20 * 3072)) && pulses.get() > 0,
            "every sample that arrived is read intact from the position asked for");

        // Data that arrives while the reader waits is read on, and a finished stream ends.
        live[0] = new AtmosTrackStream("10");
        audio = new StreamAudio(live[0], cancel, heard, () -> { pulses.incrementAndGet(); return Unit.INSTANCE; });
        live[0].append(frames, 0, sizes(3072, 20), 20);
        audio.seekToMs(0);
        begun[0].set(System.nanoTime());
        Thread feeder = new Thread(() -> {
            try {
                Thread.sleep(150);
            } catch (InterruptedException ignored) {
                return;
            }
            live[0].append(frames, 20 * 3072, sizes(3072, 40), 40);
            live[0].finish();
        });
        feeder.start();
        out = new ByteArrayOutputStream();
        int read;
        while ((read = audio.read(buffer, 0, buffer.length)) >= 0) out.write(buffer, 0, read);
        feeder.join();
        check(Arrays.equals(out.toByteArray(), frames), "a reader waiting for data reads on once it arrives, to the end of the track");

        // A stream that fails while the reader waits fails the read with its reason.
        live[0] = new AtmosTrackStream("11");
        audio = new StreamAudio(live[0], cancel, heard, () -> { pulses.incrementAndGet(); return Unit.INSTANCE; });
        live[0].append(frames, 0, sizes(3072, 20), 20);
        audio.seekToMs(0);
        begun[0].set(System.nanoTime());
        Thread breaker = new Thread(() -> {
            try {
                Thread.sleep(150);
            } catch (InterruptedException ignored) {
                return;
            }
            live[0].fail(new IOException("线路中断"));
        });
        breaker.start();
        try {
            while (audio.read(buffer, 0, buffer.length) >= 0) { /* until it fails */ }
            throw new AssertionError("FAILED: a failed stream was read to its end");
        } catch (Exception expected) {
            check(expected instanceof IOException && "线路中断".equals(expected.getMessage()),
                "a stream that fails under a waiting reader fails the read: " + expected);
        }
        breaker.join();

        // Cancelling the engine ends a waiting read at once.
        live[0] = new AtmosTrackStream("12");
        audio = new StreamAudio(live[0], cancel, heard, () -> { pulses.incrementAndGet(); return Unit.INSTANCE; });
        live[0].append(frames, 0, sizes(3072, 20), 20);
        audio.seekToMs(0);
        begun[0].set(System.nanoTime());
        Thread stopper = new Thread(() -> {
            try {
                Thread.sleep(150);
            } catch (InterruptedException ignored) {
                return;
            }
            cancel.set(true);
        });
        stopper.start();
        long started = System.nanoTime();
        while (audio.read(buffer, 0, buffer.length) >= 0) { /* until cancelled */ }
        check(System.nanoTime() - started < 1_000_000_000L, "a cancelled reader leaves its wait promptly");
        stopper.join();
        live[0].close();
    }
    // ------------------------------------------------ independent takeover (needs the desktop decoder)

    /** Plays what it is given in real time: [mediaFrames] is where a listener would be. */
    private static final class Speaker implements BoundOutput {
        private long written, played, since = System.nanoTime(), starved;
        private boolean paused = true;
        boolean closed;
        float volume = 1f;

        private synchronized void tick() {
            long now = System.nanoTime();
            if (!paused) {
                long target = played + (now - since) * 48000 / 1_000_000_000L;
                // Nothing written that far: the listener has silence, as with a real output that ran dry.
                if (target > written) {
                    starved += (target - written) * 1_000_000_000L / 48000;
                    target = written;
                }
                played = target;
            }
            since = now;
        }

        /** Nanoseconds the listener had nothing to hear while the output was playing. */
        synchronized long starvedNs() { tick(); return starved; }

        @Override public synchronized void write(float[] samples, int count) { written += count; }
        @Override public synchronized long mediaFrames() { tick(); return played; }
        @Override public synchronized void pause() { tick(); paused = true; }
        @Override public synchronized void resume() { tick(); paused = false; }
        @Override public synchronized void flush() { played = written = 0; }
        @Override public synchronized boolean drained() { tick(); return played >= written; }
        @Override public synchronized void setVolume(float level) { volume = level; }
        @Override public synchronized void close() { closed = true; paused = true; }
        synchronized boolean paused() { return paused; }
    }

    /** The PCM of the pipeline over [input]. */
    private static float[] pcm(InputStream input) {
        float[][] out = {new float[1536 * 2 * 64]};
        int[] count = {0};
        new AtmosPipeline(new AtmosConfig()).render(input, new AtomicBoolean(), (pcm, n) -> {
            int need = count[0] + n * 2;
            if (need > out[0].length) out[0] = Arrays.copyOf(out[0], Math.max(need, out[0].length * 2));
            System.arraycopy(pcm, 0, out[0], count[0], n * 2);
            count[0] = need;
        });
        return Arrays.copyOf(out[0], count[0]);
    }

    /** How well [part] agrees with [full] when its first frame is the one at [offset] frames. */
    private static double agrees(float[] full, int offset, float[] part) {
        double product = 0, left = 0, right = 0;
        for (int i = 4 * 1536; i < 16 * 1536; i++) {
            float x = full[(offset + i) * 2] + full[(offset + i) * 2 + 1];
            float y = part[i * 2] + part[i * 2 + 1];
            product += (double) x * y;
            left += (double) x * x;
            right += (double) y * y;
        }
        return product / Math.sqrt(left * right + 1e-12);
    }

    /** Waits for [condition], looking ten times a second. */
    private static boolean within(long timeoutMs, java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) return false;
            Thread.sleep(10);
        }
        return true;
    }

    /** The independent engine on a source that is still arriving. */
    private static void testStreamPlayback(String samples) throws Exception {
        System.out.println("  [bound] engine on an arriving stream");
        byte[] data = readSample(samples, "joc.lifecycle.ec3");
        int frames = data.length / AU;

        // The engine counts consumed frames from the first sample it was given. That is the
        // timeline of the track only if a decoder started mid-stream has no hidden delay.
        float[] full = pcm(new ByteArrayInputStream(data));
        int at = 40;
        float[] part = pcm(new ByteArrayInputStream(data, at * AU, data.length - at * AU));
        double best = -1;
        int lag = 99;
        for (int candidate = -4; candidate <= 12; candidate++) {
            double agreement = agrees(full, (at + candidate) * 1536, part);
            if (agreement > best) { best = agreement; lag = candidate; }
        }
        check(lag == 0 && best > 0.999, "a decoder started mid-stream is on the timeline of the whole decode: lag " + lag + ", " + best);

        AtmosTrackStream stream = new AtmosTrackStream("20");
        stream.append(data, 0, sizes(AU, 64), 64);
        Speaker speaker = new Speaker();
        AtomicBoolean cancel = new AtomicBoolean();
        List<PlaybackProgress> events = Collections.synchronizedList(new ArrayList<>());
        IndependentPlayback[] player = new IndependentPlayback[1];
        player[0] = new IndependentPlayback(cancel, events::add);
        // Asked for a position before playing, the way the page asks on a handover.
        player[0].seek(3000);
        player[0].play(new AtmosConfig(), new StreamAudio(stream, cancel, () -> player[0].getHeardPositionUs() / 1000, () -> Unit.INSTANCE), speaker, AtmosPipeline.STREAM_HELD_FRAMES);
        check(player[0].getShortAtMs() == 3000 && !player[0].getShortSlow() && player[0].getHeardPositionUs() == 3_000_000L
                && speaker.paused() && player[0].getPositionUs() == 3_000_000L,
            "a position past what has arrived is handed back at once, for the position asked");

        // The line cannot keep up: the listener is left with a quarter second of what arrived.
        stream = new AtmosTrackStream("21");
        stream.append(data, 0, sizes(AU, 48), 48);
        speaker = new Speaker();
        cancel = new AtomicBoolean();
        events.clear();
        player[0] = new IndependentPlayback(cancel, events::add);
        player[0].seek(0);
        long end = player[0].play(new AtmosConfig(), new StreamAudio(stream, cancel, () -> player[0].getHeardPositionUs() / 1000, () -> Unit.INSTANCE), speaker, AtmosPipeline.STREAM_HELD_FRAMES);
        check(player[0].getShortSlow() && player[0].getShortAtMs() >= 1536 - 250 - 100 && player[0].getShortAtMs() <= 1536 - 250 + 64
                && speaker.paused() && !events.get(events.size() - 1).getEnded() && end <= 1536 - 250 + 64,
            "a stream that runs out is handed back where the listener is, not where the decoder stopped: " + player[0].getShortAtMs());
        // All that arrived reached the output: nothing decoded was held back for a moment that never came.
        check(speaker.starvedNs() < 100_000_000L, "the listener hears what arrived up to the hand-back: " + speaker.starvedNs() / 1_000_000L + " ms of silence");

        // The rest arrives while the listener still has audio: nothing is handed back.
        stream = new AtmosTrackStream("22");
        stream.append(data, 0, sizes(AU, 48), 48);
        speaker = new Speaker();
        cancel = new AtomicBoolean();
        events.clear();
        player[0] = new IndependentPlayback(cancel, events::add);
        player[0].seek(0);
        AtmosTrackStream fed = stream;
        Thread feeder = new Thread(() -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException ignored) {
                return;
            }
            fed.append(data, 48 * AU, sizes(AU, frames - 48), frames - 48);
            fed.finish();
        });
        feeder.start();
        end = player[0].play(new AtmosConfig(), new StreamAudio(stream, cancel, () -> player[0].getHeardPositionUs() / 1000, () -> Unit.INSTANCE), speaker, AtmosPipeline.STREAM_HELD_FRAMES);
        feeder.join();
        check(player[0].getShortAtMs() == -1 && end >= frames * 32 - 40 && events.get(events.size() - 1).getEnded()
                && events.stream().filter(PlaybackProgress::getEnded).count() == 1,
            "a stream that catches up plays to its end: " + end + " ms of " + frames * 32);
        check(speaker.starvedNs() < 100_000_000L, "and a stall the output rides out is not heard: " + speaker.starvedNs() / 1_000_000L + " ms of silence");
        stream.close();
    }

    /** A host as NowPlayingChecks fakes it, with the engine that takes it over. */
    private static final class Rig implements AutoCloseable {
        final NowPlayingChecks.Registry hooks = new NowPlayingChecks.Registry();
        final NowPlayingChecks.Owner owner = new NowPlayingChecks.Owner();
        final NowPlayingChecks.Forward forward = owner.player;
        final NowPlayingChecks.Original original = forward.media2Player;
        final NowPlayingBridge link = new NowPlayingBridge(hooks, NowPlayingChecks.hostLoader());
        final java.util.concurrent.LinkedBlockingQueue<String> events = new java.util.concurrent.LinkedBlockingQueue<>();
        final AtomicReference<Function0<Unit>> route = new AtomicReference<>();
        final AtomicReference<Speaker> sound = new AtomicReference<>();
        BoundEngine engine;

        Rig(long lengthMs) throws Exception {
            original.length = lengthMs;
            link.install();
        }

        BoundEngine start(AtmosSource track, long atMs) {
            Speaker speaker = new Speaker();
            sound.set(speaker);
            BoundEngine next = new BoundEngine(new AtmosConfig(), track, atMs, (cancel, lost) -> {
                route.set(lost);
                return speaker;
            }, link, link.locate(original), original, new BoundEngine.Listener() {
                @Override public void bound(BoundEngine engine) { events.add("bound"); }
                @Override public void pending(BoundEngine engine) { events.add("pending"); }
                @Override public void refused(BoundEngine engine, String reason) { events.add("refused " + reason); }
                @Override public void failed(BoundEngine engine, String reason) { events.add("failed " + reason); }
                @Override public void finished(BoundEngine engine, long lengthMs) { events.add("finished " + lengthMs); }
                @Override public void yielded(BoundEngine engine, boolean slow) { events.add("short " + slow); }
                @Override public void ended(BoundEngine engine, String reason, boolean interrupted) { events.add("ended " + interrupted + " " + reason); }
                @Override public void dropped(BoundEngine engine) { events.add("dropped"); }
            });
            engine = next;
            next.start();
            return next;
        }

        /** The next report of the engine; it is on its own thread, so this waits for it. */
        String next() throws Exception {
            String event = events.poll(15, java.util.concurrent.TimeUnit.SECONDS);
            check(event != null, "the engine reports what became of it");
            return event;
        }

        /** What the native page reads from its controller. */
        Object ui(String method, Object... args) {
            try {
                return hooks.call(owner, method, args).getResult();
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        }

        /** A control of the native page, which reaches the player the page commands. */
        PluginCall control(String method, Object... args) {
            try {
                return hooks.call(forward, method, args);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        }

        long position() {
            return (Long) ui("getCurrentPosition");
        }

        /** No report is left, and none comes. */
        void quiet() throws Exception {
            String late = events.poll(400, java.util.concurrent.TimeUnit.MILLISECONDS);
            check(late == null, "a stopped engine reports nothing: " + late);
        }

        @Override public void close() {
            if (engine != null) engine.stop();
            link.close();
        }
    }

    /** The online takeover end to end: the engine takes the native page over and hands it back on every way out. */
    private static void testBoundEngine(String samples) throws Exception {
        System.out.println("  [bound] takeover through the native page");
        byte[] data = readSample(samples, "joc.lifecycle.ec3");
        int frames = data.length / AU;
        AtmosTrack whole = new AtmosTrack(data, sizes(AU, frames));
        long length = frames * 32L;
        float volume = 0.6f;

        // A whole track: the page is the engine's, then the host ends the item itself.
        try (Rig rig = new Rig(length)) {
            rig.original.position = 1000;
            rig.start(whole, 1000);
            check(rig.next().equals("bound") && rig.original.pauses == 1 && rig.owner.updates > 0, "the host is paused once real audio is in hand");
            long shown = rig.position();
            check(shown >= 990 && shown < 1400 && (Long) rig.ui("getDuration") == length && (Integer) rig.ui("getPlaybackState") == 1,
                "the page reads the engine, at the song's own length: " + shown);
            Thread.sleep(300);
            long later = rig.position();
            long lyric = (Long) rig.hooks.call(rig.original.player, "getCurrentPositionExact").getResult();
            check(later > shown + 150 && Math.abs(lyric / 1000 - later) <= 1 && rig.sound.get().volume == volume,
                "page and lyric clocks advance with the engine, at the volume of the host");
            rig.control("pause");
            // The page shows the pause at once; the engine applies it within one block of audio.
            check(within(700, () -> (Integer) rig.ui("getPlaybackState") == 2 && rig.sound.get().paused()), "the page pauses the engine");
            long held = rig.position();
            Thread.sleep(200);
            check(rig.position() == held && (Float) rig.ui("getPlaybackRate") == 0f, "and its clock stops: " + held + " then " + rig.position());
            rig.control("play");
            check(within(700, () -> (Integer) rig.ui("getPlaybackState") == 1), "the page plays the engine on");
            rig.control("seekToPosition", 2500L);
            check(within(1500, () -> rig.position() >= 2496 && rig.position() < 2600), "and scrubs it: " + rig.position());
            check(rig.next().equals("finished " + length) && rig.engine.getFinished() && rig.engine.getLengthMs() == length,
                "the track plays to its end, at the length the host reports: " + rig.engine.getLengthMs());
            check(within(3000, () -> rig.original.lastSeek == length), "the host is taken to the end of the item: " + rig.original.lastSeek);
            check(rig.owner.plays == 1 && rig.sound.get().closed && !rig.engine.getHolding()
                    && !rig.hooks.call(rig.owner, "getCurrentPosition").isOutcomeChanged(), "and its own end-of-item handling takes over");
            rig.quiet();
        }

        // A scrub past what has arrived: the host plays on from the position asked.
        try (Rig rig = new Rig(length)) {
            AtmosTrackStream stream = new AtmosTrackStream("30");
            stream.append(data, 0, sizes(AU, 64), 64);
            rig.original.position = 500;
            rig.start(stream, 500);
            check(rig.next().equals("bound") && within(1000, () -> rig.position() > 500), "taken over from what has arrived");
            rig.control("seekToPosition", 3000L);
            String event = rig.next();
            check(event.equals("short false") && rig.engine.getTransport().getShortAtMs() == 3000,
                "a scrub past what has arrived steps aside for the position asked: " + event);
            check(within(3000, () -> rig.original.lastSeek == 3000) && rig.owner.plays == 1,
                "the host plays on from there natively: " + rig.original.lastSeek);
            check(!stream.getCancelled().get() && stream.getFrameCount() == 64, "the stream keeps what it has for the takeover that follows");
            rig.quiet();
        }

        // The line cannot keep up: the host plays on from where the listener is.
        try (Rig rig = new Rig(length)) {
            AtmosTrackStream stream = new AtmosTrackStream("31");
            stream.append(data, 0, sizes(AU, 48), 48);
            rig.original.position = 100;
            rig.start(stream, 100);
            rig.next();
            String event = rig.next();
            long heard = rig.engine.getTransport().getShortAtMs();
            check(event.equals("short true") && heard >= 1536 - 250 - 150 && heard <= 1536 - 250 + 64,
                "a stream that runs out steps aside from where the listener is: " + event + " at " + heard);
            long where = heard;
            check(within(3000, () -> rig.original.lastSeek == where) && rig.owner.plays == 1, "the host plays on from there: " + rig.original.lastSeek);
            check(rig.sound.get().starvedNs() < 100_000_000L,
                "and nothing that arrived was held back from the listener: " + rig.sound.get().starvedNs() / 1_000_000L + " ms of silence");
            rig.quiet();
        }

        // The stream fails under the engine: the host gets its position back and the track counts as failed.
        try (Rig rig = new Rig(length)) {
            AtmosTrackStream stream = new AtmosTrackStream("32");
            stream.append(data, 0, sizes(AU, 64), 64);
            rig.original.position = 0;
            rig.start(stream, 0);
            check(rig.next().equals("bound"), "taken over before the line fails");
            check(within(1500, () -> rig.position() > 350), "playing before the line fails");
            long heard = rig.position();
            stream.fail(new IOException("线路中断"));
            String event = rig.next();
            check(event.equals("ended false 线路中断"), "the failure reaches the controller with its reason: " + event);
            check(within(3000, () -> rig.original.lastSeek >= heard - 64 && rig.original.lastSeek <= heard + 400) && rig.owner.plays == 1,
                "the host plays on from about where the listener was: " + rig.original.lastSeek + " after " + heard);
            rig.quiet();
        }

        // The controller steps back: the host is handed back without waiting for the engine.
        try (Rig rig = new Rig(length)) {
            rig.start(whole, 0);
            rig.next();
            check(within(1500, () -> rig.position() > 350), "playing before the controller steps back");
            long heard = rig.position();
            rig.link.finishLater(rig.engine.getTransport(), false, false);
            rig.engine.stop();
            check(within(3000, () -> rig.original.lastSeek >= heard - 64 && rig.original.lastSeek <= heard + 200) && rig.owner.plays == 1,
                "the host plays on from where the listener was: " + rig.original.lastSeek + " after " + heard);
            rig.quiet();
        }

        // The host skips by itself: the binding is dropped, and nothing is done to the old item.
        try (Rig rig = new Rig(length)) {
            rig.start(whole, 0);
            rig.next();
            check(within(1500, () -> rig.position() > 350), "playing before the host skips");
            check(!rig.control("changePlaybackIndexBy", 1).isOutcomeChanged() && rig.next().equals("dropped")
                    && rig.owner.plays == 1 && rig.original.lastSeek == -1 && !rig.engine.getHolding(),
                "the skip is the host's own and the engine is gone");
            rig.quiet();
        }

        // The route is lost: the host is handed back paused, never restarted.
        try (Rig rig = new Rig(length)) {
            rig.start(whole, 0);
            rig.next();
            check(within(1500, () -> rig.position() > 350), "playing before the route is lost");
            long heard = rig.position();
            rig.route.get().invoke();
            check(rig.next().equals("ended true 音频输出已断开") && rig.sound.get().paused(),
                "the engine goes quiet at once and says why");
            check(within(3000, () -> rig.original.lastSeek >= heard - 64 && rig.original.lastSeek <= heard + 200) && rig.owner.pauses == 1
                    && rig.owner.plays == 0, "the host is left paused where the listener was: " + rig.original.lastSeek);
            rig.quiet();
        }

        // A host that was paused is taken over paused, and plays on the page's play.
        try (Rig rig = new Rig(length)) {
            rig.original.state = 2;
            rig.original.position = 700;
            rig.start(whole, 700);
            rig.next();
            check(rig.original.pauses == 0 && rig.sound.get().paused() && (Integer) rig.ui("getPlaybackState") == 2
                    && rig.position() >= 668 && rig.position() <= 704,
                "a paused host is taken over paused, without being paused again: " + rig.position());
            Thread.sleep(150);
            rig.control("play");
            check(within(1500, () -> rig.position() > 750) && !rig.sound.get().paused(), "the page's play starts the engine");
            rig.engine.stop();
            rig.link.finishLater(rig.engine.getTransport(), false, false);
            rig.quiet();
        }

        // The host moved past what the stream has received: wait for the data, touch nothing.
        try (Rig rig = new Rig(length)) {
            AtmosTrackStream stream = new AtmosTrackStream("33");
            stream.append(data, 0, sizes(AU, 40), 40);
            rig.original.position = 1100;
            rig.start(stream, 1100);
            check(rig.next().equals("pending") && rig.original.pauses == 0 && rig.sound.get().closed,
                "a prime that runs short of the stream waits for the data: nothing is touched");
            AtmosTrackStream later = new AtmosTrackStream("34");
            later.append(data, 0, sizes(AU, 64), 64);
            rig.original.position = 1900;
            rig.start(later, 1500);
            check(rig.next().equals("pending") && rig.original.pauses == 0,
                "a host that moved past the stream while the engine decoded is left alone");
        }

        // What the host or the track refuse: the host is never touched.
        try (Rig rig = new Rig(length)) {
            rig.original.seekable = false;
            rig.start(whole, 0);
            check(rig.next().startsWith("refused ") && rig.original.pauses == 0, "an item the host cannot seek is refused");
            rig.original.seekable = true;
            byte[] noise = new byte[AU * 32];
            new Random(9).nextBytes(noise);
            rig.start(new AtmosTrack(noise, sizes(AU, 32)), 0);
            String event = rig.next();
            check(event.startsWith("failed ") && rig.original.pauses == 0 && rig.owner.plays == 0 && rig.sound.get().closed,
                "a stream that does not decode fails before the host is paused: " + event);
        }
    }
}
