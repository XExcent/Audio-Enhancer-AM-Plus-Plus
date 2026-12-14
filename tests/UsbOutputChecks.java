package com.excent.audioenhancer;

import android.media.AudioFormat;
import dev.amenhancer.plugin.api.PluginChain;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/** JVM checks for UsbPcmConverter bit-exact float-to-integer alignment and buffer semantics. */
public final class UsbOutputChecks {
    private static final double APPLE_FLOAT_RESAMPLE_SCALE = 4.656612875245797E-10d;
    private static int count;

    private static void check(boolean passed, String name) {
        if (!passed) throw new AssertionError(name);
        count++;
    }

    private static int readSignedLe24(ByteBuffer buf, int byteOffset) {
        int b0 = buf.get(byteOffset) & 0xFF;
        int b1 = buf.get(byteOffset + 1) & 0xFF;
        int b2 = buf.get(byteOffset + 2);
        return b0 | (b1 << 8) | (b2 << 16);
    }

    private static class WriteChain implements PluginChain {
        final Object[] args;
        int calls;
        WriteChain(Object... args) { this.args = args; }
        @Override public java.lang.reflect.Executable getExecutable() { throw new AssertionError(); }
        @Override public Object getThisObject() { throw new AssertionError(); }
        @Override public Object getArg(int index) { return args[index]; }
        @Override public Object[] getArgs() { return args.clone(); }
        @Override public Object proceed() throws Throwable { return proceed(args); }
        @Override public Object proceed(Object[] next) throws Throwable {
            if (++calls != 1) throw new AssertionError("Repeated write");
            return write(next);
        }
        Object write(Object[] next) throws Throwable { return next[1]; }
    }

    private static void checkWriteInterceptor() throws Throwable {
        UsbWriteInterceptor usb = new UsbWriteInterceptor(UsbPcmConverter.Mode.FLOAT_TO_PCM_24_PACKED);
        ByteBuffer src = ByteBuffer.allocateDirect(16).order(ByteOrder.LITTLE_ENDIAN);
        src.putFloat(4, 0.5f).position(4);
        WriteChain timestamped = new WriteChain(src, 12, 1, 123L) {
            @Override Object write(Object[] next) throws Throwable {
                check(next != args && next[0] != src && next[1].equals(9), "converted argument copy");
                check(next[2].equals(1) && next[3].equals(123L), "mode and timestamp preserved");
                check(readSignedLe24((ByteBuffer) next[0], 0) == 4194304, "starts at original position");
                WriteChain nested = new WriteChain(next[0], next[1], next[2]) {
                    @Override Object write(Object[] inner) {
                        check(inner == args, "nested write delegates without converting twice");
                        return 6;
                    }
                };
                return usb.intercept(nested);
            }
        };
        check(usb.intercept(timestamped).equals(8) && timestamped.calls == 1, "one partial downstream write");
        check(src.position() == 12 && timestamped.args[1].equals(12), "advance only consumed input");

        Throwable failure = new IllegalStateException("simulated device failure");
        WriteChain failing = new WriteChain(src, 4, 0) {
            @Override Object write(Object[] next) throws Throwable { throw failure; }
        };
        try {
            usb.intercept(failing);
            throw new AssertionError("Expected downstream failure");
        } catch (Throwable thrown) {
            check(thrown == failure && failing.calls == 1 && src.position() == 12, "propagate original error once");
        }
        for (int status : new int[]{0, -6}) {
            WriteChain stopped = new WriteChain(src, 4, 0) {
                @Override Object write(Object[] next) {
                    check(next[1].equals(3), "conversion guard reset after failure");
                    return status;
                }
            };
            check(usb.intercept(stopped).equals(status) && src.position() == 12, "non-positive writes do not advance");
        }
        check(usb.intercept(new WriteChain(src, 4, 0)).equals(4) && !src.hasRemaining(), "write resumes normally");
    }

    private static void checkBuilderInterceptor() throws Throwable {
        int[] size = {16};
        Object track = new Object();
        WriteChain success = new WriteChain() {
            @Override Object write(Object[] args) {
                check(size[0] == 24, "conversion active during build");
                return track;
            }
        };
        Object result = UsbOutput34.buildConverted(success, () -> size[0] = 24, () -> size[0] = 16,
                (value, failure) -> check(value == track && failure == null, "only completed track registered"));
        check(result == track && success.calls == 1 && size[0] == 16, "successful build restores reusable builder");

        RuntimeException error = new IllegalStateException("simulated host rejection");
        for (boolean rejectSetter : new boolean[]{false, true}) {
            WriteChain failure = new WriteChain() {
                @Override Object write(Object[] args) { throw error; }
            };
            int[] completed = {0};
            try {
                UsbOutput34.buildConverted(failure, () -> {
                    size[0] = 24;
                    if (rejectSetter) throw error;
                }, () -> size[0] = 16, (value, cause) -> {
                    check(value == null && cause == error, "failed build never registers a track");
                    completed[0]++;
                    throw new IllegalArgumentException("cleanup failure");
                });
                throw new AssertionError("lost builder failure");
            } catch (IllegalStateException actual) {
                check(actual == error && size[0] == 16, "original failure and builder state preserved");
                check(completed[0] == 1 && failure.calls == (rejectSetter ? 0 : 1), "single creation cleanup");
            }
        }
    }

    public static void main(String[] args) throws Throwable {
        checkBuilderInterceptor();
        checkWriteInterceptor();
        // 1. Format selection and priority
        check(UsbPcmConverter.selectConversion(AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_16BIT)
                == UsbPcmConverter.Mode.NONE, "16->16 NONE");
        check(UsbPcmConverter.selectConversion(AudioFormat.ENCODING_PCM_24BIT_PACKED, AudioFormat.ENCODING_PCM_24BIT_PACKED)
                == UsbPcmConverter.Mode.NONE, "24->24 NONE");
        check(UsbPcmConverter.selectConversion(AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_32BIT)
                == UsbPcmConverter.Mode.NONE, "32->32 NONE");
        check(UsbPcmConverter.selectConversion(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_FLOAT)
                == UsbPcmConverter.Mode.NONE, "float->float NONE");
        check(UsbPcmConverter.selectConversion(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT)
                == UsbPcmConverter.Mode.FLOAT_TO_PCM_32, "float->32");
        check(UsbPcmConverter.selectConversion(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_24BIT_PACKED)
                == UsbPcmConverter.Mode.FLOAT_TO_PCM_24_PACKED, "float->24");
        check(UsbPcmConverter.selectConversion(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT) == null,
                "float->16 disallowed");
        check(UsbPcmConverter.selectConversion(AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_24BIT_PACKED) == null,
                "32->24 disallowed");
        check(UsbPcmConverter.selectConversion(AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_32BIT) == null,
                "16->32 disallowed");
        check(UsbPcmConverter.selectConversion(AudioFormat.ENCODING_AC3, AudioFormat.ENCODING_AC3) == null,
                "non-linear encoding rejected");
        check(UsbPcmConverter.selectConversion(AudioFormat.ENCODING_INVALID, AudioFormat.ENCODING_INVALID) == null,
                "invalid encoding rejected");

        int pExact = UsbPcmConverter.conversionPriority(AudioFormat.ENCODING_PCM_24BIT_PACKED, AudioFormat.ENCODING_PCM_24BIT_PACKED);
        int p32 = UsbPcmConverter.conversionPriority(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT);
        int p24 = UsbPcmConverter.conversionPriority(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_24BIT_PACKED);
        int pBad = UsbPcmConverter.conversionPriority(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT);
        check(pExact >= 0 && pExact < p32 && p32 < p24 && pBad < 0, "conversionPriority ordering");

        check(UsbPcmConverter.isLinearPcm(AudioFormat.ENCODING_PCM_16BIT), "16-bit is linear PCM");
        check(UsbPcmConverter.isLinearPcm(AudioFormat.ENCODING_PCM_FLOAT), "float is linear PCM");
        check(!UsbPcmConverter.isLinearPcm(AudioFormat.ENCODING_AC3), "AC3 is not linear PCM");
        check("24-bit PCM".equals(UsbPcmConverter.encodingLabel(AudioFormat.ENCODING_PCM_24BIT_PACKED)), "label 24-bit");
        check("32-bit PCM".equals(UsbPcmConverter.encodingLabel(AudioFormat.ENCODING_PCM_32BIT)), "label 32-bit");
        check("Float PCM".equals(UsbPcmConverter.encodingLabel(AudioFormat.ENCODING_PCM_FLOAT)), "label float");
        check("encoding#999".equals(UsbPcmConverter.encodingLabel(999)), "unknown label");

        // 2. Boundary & NaN/Inf clamping
        check(UsbPcmConverter.floatToSigned24(0.0f) == 0, "+0.0 -> 0 (24)");
        check(UsbPcmConverter.floatToSigned24(-0.0f) == 0, "-0.0 -> 0 (24)");
        check(UsbPcmConverter.floatToSigned24(Float.NaN) == 0, "NaN -> 0 (24)");
        check(UsbPcmConverter.floatToSigned24(-1.0f) == -8388608, "-1.0 -> MIN_24");
        check(UsbPcmConverter.floatToSigned24(-1.5f) == -8388608, "-1.5 -> clamped MIN_24");
        check(UsbPcmConverter.floatToSigned24(Float.NEGATIVE_INFINITY) == -8388608, "-Inf -> MIN_24");
        check(UsbPcmConverter.floatToSigned24(1.0f) == 8388607, "1.0 -> MAX_24");
        check(UsbPcmConverter.floatToSigned24(1.5f) == 8388607, "1.5 -> clamped MAX_24");
        check(UsbPcmConverter.floatToSigned24(Float.POSITIVE_INFINITY) == 8388607, "+Inf -> MAX_24");

        check(UsbPcmConverter.floatToSigned32(Float.NaN) == 0, "NaN -> 0 (32)");
        check(UsbPcmConverter.floatToSigned32(-1.0f) == Integer.MIN_VALUE, "-1.0 -> MIN_32");
        check(UsbPcmConverter.floatToSigned32(Float.NEGATIVE_INFINITY) == Integer.MIN_VALUE, "-Inf -> MIN_32");
        check(UsbPcmConverter.floatToSigned32(1.0f) == Integer.MAX_VALUE, "1.0 -> MAX_32");
        check(UsbPcmConverter.floatToSigned32(Float.POSITIVE_INFINITY) == Integer.MAX_VALUE, "+Inf -> MAX_32");

        // 3. Exact round-trip against Apple Music FloatResamplingAudioProcessor
        int errs24 = 0;
        int errs32 = 0;
        for (int s = -8388608; s <= 8388607; s++) {
            if (s > -8388000 && s < -1000 && (s % 19 != 0)) continue;
            if (s > 1000 && s < 8388000 && (s % 19 != 0)) continue;
            float encoded = (float) (((double) (s << 8)) * APPLE_FLOAT_RESAMPLE_SCALE);
            if (UsbPcmConverter.floatToSigned24(encoded) != s) errs24++;
            if ((UsbPcmConverter.floatToSigned32(encoded) >> 8) != s) errs32++;
        }
        check(errs24 == 0, "0 LSB error float->24 across 24-bit domain");
        check(errs32 == 0, "0 LSB error float->32 top 24 bits across 24-bit domain");

        // 4. Buffer sizing & frame alignment
        check(UsbPcmConverter.targetBufferSize(UsbPcmConverter.Mode.FLOAT_TO_PCM_24_PACKED, 1024, 2, 0) == 768,
                "targetBufferSize 1024 float -> 768 24-bit stereo");
        check(UsbPcmConverter.targetBufferSize(UsbPcmConverter.Mode.FLOAT_TO_PCM_24_PACKED, 512, 2, 1000) == 1002,
                "targetBufferSize aligns minBufferBytes up to 6-byte stereo frame");
        check(UsbPcmConverter.targetBufferSize(UsbPcmConverter.Mode.FLOAT_TO_PCM_32, 4096, 2, 2048) == 4096,
                "targetBufferSize 32-bit keeps 4-byte frame sizing");
        check(UsbPcmConverter.targetBufferSize(UsbPcmConverter.Mode.NONE, 4096, 2, 6000) == 6000,
                "targetBufferSize NONE returns max(source, min)");

        // 5. Non-mutating ByteBuffer conversion in both byte orders & non-zero offset + buffer reuse
        int[] samples = {-8388608, -123456, 0, 7654321, 8388607};
        for (ByteOrder order : new ByteOrder[]{ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            ByteBuffer src = ByteBuffer.allocate(32).order(order);
            src.putFloat(0.25f); // padding at offset 0..3
            for (int s : samples) {
                src.putFloat((float) (((double) (s << 8)) * APPLE_FLOAT_RESAMPLE_SCALE));
            }
            src.putFloat(-0.25f); // trailing byte range outside sizeInBytes
            src.position(4);
            src.limit(28); // 24 bytes remaining, only read 16 bytes (first 4 samples)

            ByteBuffer out24 = UsbPcmConverter.convert(UsbPcmConverter.Mode.FLOAT_TO_PCM_24_PACKED, src, 16, null);
            check(src.position() == 4 && src.limit() == 28 && src.order() == order,
                    "src unchanged after 24-bit convert (" + order + ")");
            check(out24.position() == 0 && out24.remaining() == 12 && out24.order() == ByteOrder.LITTLE_ENDIAN,
                    "24-bit dst bounds and LE order (" + order + ")");
            for (int i = 0; i < 4; i++) {
                check(readSignedLe24(out24, i * 3) == samples[i], "24-bit sample[" + i + "] exact (" + order + ")");
            }

            ByteBuffer reused = ByteBuffer.allocateDirect(64);
            ByteBuffer out32 = UsbPcmConverter.convert(UsbPcmConverter.Mode.FLOAT_TO_PCM_32, src, 20, reused);
            check(out32 == reused, "reused direct dst buffer without reallocation");
            check(src.position() == 4 && src.limit() == 28 && src.order() == order,
                    "src unchanged after 32-bit convert (" + order + ")");
            check(out32.position() == 0 && out32.remaining() == 20 && out32.order() == ByteOrder.LITTLE_ENDIAN,
                    "32-bit dst bounds and LE order (" + order + ")");
            for (int i = 0; i < 5; i++) {
                check((out32.getInt(i * 4) >> 8) == samples[i], "32-bit sample[" + i + "] exact (" + order + ")");
            }
        }

        // 6. Partial writes and negative AudioTrack error passthrough
        check(UsbPcmConverter.consumedInputBytes(UsbPcmConverter.Mode.FLOAT_TO_PCM_24_PACKED, 300, 400) == 400,
                "full write consumedInputBytes");
        check(UsbPcmConverter.consumedInputBytes(UsbPcmConverter.Mode.FLOAT_TO_PCM_24_PACKED, 150, 400) == 200,
                "partial write consumedInputBytes");
        check(UsbPcmConverter.consumedInputBytes(UsbPcmConverter.Mode.FLOAT_TO_PCM_24_PACKED, 999, 402) == 400,
                "clamped to aligned input bytes");
        check(UsbPcmConverter.consumedInputBytes(UsbPcmConverter.Mode.FLOAT_TO_PCM_24_PACKED, 0, 400) == 0,
                "zero write -> 0 consumed");
        check(UsbPcmConverter.consumedInputBytes(UsbPcmConverter.Mode.FLOAT_TO_PCM_24_PACKED, -6, 400) == -6,
                "negative AudioTrack error passthrough");

        checkUac2DescriptorParser();
        checkUac1DescriptorParser();
        checkMalformedDescriptors();
        checkVolumeMath();
        checkExclusiveConfig();
        checkExclusiveTransport();

        System.out.println(count + " USB output checks passed");
    }

    private static void desc(ByteArrayOutputStream out, int... bytes) {
        out.write(bytes.length + 1);
        for (int b : bytes) out.write(b & 0xFF);
    }

    private static void checkUac2DescriptorParser() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // Config descriptor (9 bytes)
        desc(out, 0x02, 0x00, 0x00, 0x03, 0x01, 0x00, 0x80, 50);
        // AudioControl IF 0, Alt 0, UAC2 (protocol=0x20)
        desc(out, 0x04, 0, 0, 0, 0x01, 0x01, 0x20, 0);
        // AC HEADER UAC2 bcdADC=0x0200
        desc(out, 0x24, 0x01, 0x00, 0x02, 0x02, 0x40, 0x00, 0x00);
        // CLOCK_SOURCE ID 10, bmAttributes=0x03 (internal programmable)
        desc(out, 0x24, 0x0A, 10, 0x03, 0x03, 0, 0);
        // CLOCK_SELECTOR ID 11 -> input pin 1 = ClockSource 10
        desc(out, 0x24, 0x0B, 11, 1, 10, 0x03, 0);
        // Playback INPUT_TERMINAL ID 1, USB Streaming (0x0101), bCSourceID=11, 2 ch
        desc(out, 0x24, 0x02, 1, 0x01, 0x01, 0, 11, 2, 3, 0, 0, 0, 0, 0, 0, 0);
        // Playback FEATURE_UNIT ID 2, bSourceID=1, master mute RW(0x03) + master vol RW(0x0C) = 0x0F
        desc(out, 0x24, 0x06, 2, 1, 0x0F, 0x00, 0x00, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        // Playback OUTPUT_TERMINAL ID 3, Headphones (0x0302), bSourceID=2, bCSourceID=11
        desc(out, 0x24, 0x03, 3, 0x02, 0x03, 0, 2, 11, 0, 0, 0);
        // Capture INPUT_TERMINAL ID 4, Microphone (0x0201), 1 ch
        desc(out, 0x24, 0x02, 4, 0x01, 0x02, 0, 10, 1, 1, 0, 0, 0, 0, 0, 0, 0);
        // Capture FEATURE_UNIT ID 5, bSourceID=4, vol RW (must NOT be selected for playback!)
        desc(out, 0x24, 0x06, 5, 4, 0x0F, 0x00, 0x00, 0x00, 0, 0, 0, 0, 0);
        // Capture OUTPUT_TERMINAL ID 6, USB Streaming (0x0101), bSourceID=5
        desc(out, 0x24, 0x03, 6, 0x01, 0x01, 0, 5, 10, 0, 0, 0);

        // AS IF 1 Alt 0 (zero-bandwidth idle)
        desc(out, 0x04, 1, 0, 0, 0x01, 0x02, 0x20, 0);
        // AS IF 1 Alt 1: stereo 24-bit packed, Async OUT EP 0x01 + FB IN EP 0x81
        desc(out, 0x04, 1, 1, 2, 0x01, 0x02, 0x20, 0);
        desc(out, 0x24, 0x01, 1, 0, 1, 0x01, 0, 0, 0, 2, 3, 0, 0, 0, 0);
        desc(out, 0x24, 0x02, 1, 3, 24);
        desc(out, 0x05, 0x01, 0x05, 0x00, 0x01, 1); // async OUT maxPkt=256
        desc(out, 0x05, 0x81, 0x11, 0x04, 0x00, 4); // feedback IN maxPkt=4
        // AS IF 1 Alt 2: stereo 32-bit, Async HS mult (0x0840 -> 64 * 2 = 128)
        desc(out, 0x04, 1, 2, 2, 0x01, 0x02, 0x20, 0);
        desc(out, 0x24, 0x01, 1, 0, 1, 0x01, 0, 0, 0, 2, 3, 0, 0, 0, 0);
        desc(out, 0x24, 0x02, 1, 4, 32);
        desc(out, 0x05, 0x01, 0x05, 0x40, 0x08, 1); // HS 2x64=128
        desc(out, 0x05, 0x81, 0x11, 0x04, 0x00, 4);
        // Capture AS IF 2 Alt 1: IN endpoint linked to Terminal 6 (must be skipped!)
        desc(out, 0x04, 2, 1, 1, 0x01, 0x02, 0x20, 0);
        desc(out, 0x24, 0x01, 6, 0, 1, 0x01, 0, 0, 0, 1, 1, 0, 0, 0, 0);
        desc(out, 0x24, 0x02, 1, 2, 16);
        desc(out, 0x05, 0x82, 0x05, 0x64, 0x00, 1);

        UsbAudioDescriptorParser.DeviceProfile p = UsbAudioDescriptorParser.parse(out.toByteArray());
        check(p != null && p.uacVersion == 2 && p.controlInterface == 0, "UAC2 parsed header");
        check(p.playbackAlts.size() == 2, "UAC2 captures skipped, 2 playback alts found");
        check(p.featureUnit != null && p.featureUnit.unitId == 2 && p.featureUnit.hasMasterMute
                && p.featureUnit.hasMasterVolume, "UAC2 playback FeatureUnit selected over capture FU");
        UsbAudioDescriptorParser.StreamingAltSetting alt1 = p.playbackAlts.get(0);
        UsbAudioDescriptorParser.StreamingAltSetting alt2 = p.playbackAlts.get(1);
        check(alt1.subslotBytes == 3 && alt1.bitResolution == 24 && alt1.outEndpointAddress == 0x01
                && alt1.feedbackEndpointAddress == 0x81 && alt1.feedbackMaxPacketSize == 4
                && alt1.syncType == UsbAudioDescriptorParser.SYNC_ASYNC
                && alt1.clock != null && alt1.clock.clockId == 10 && alt1.clock.selectorId == 11,
                "UAC2 alt1 endpoints and ClockSelector->ClockSource");
        check(alt2.subslotBytes == 4 && alt2.bitResolution == 32 && alt2.maxPacketSize == 128,
                "UAC2 alt2 High-Speed packet multiplier");

        // GET_RANGE: wNumSubRanges=2 -> [44100..44100 step 0], [48000..192000 step 48000]
        byte[] range = new byte[2 + 24];
        range[0] = 2;
        ByteBuffer.wrap(range).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(2, 44100).putInt(6, 44100).putInt(10, 0)
                .putInt(14, 48000).putInt(18, 192000).putInt(22, 48000);
        List<Integer> rates = UsbAudioDescriptorParser.parseUac2ClockRange(range);
        check(rates.equals(List.of(44100, 48000, 96000, 192000)), "parseUac2ClockRange rates");

        UsbAudioDescriptorParser.StreamingAltSetting pick24 =
                UsbAudioDescriptorParser.selectBestAltSetting(p, rates, 96000, 2, 24);
        UsbAudioDescriptorParser.StreamingAltSetting pick32 =
                UsbAudioDescriptorParser.selectBestAltSetting(p, rates, 96000, 2, 32);
        check(pick24 == alt1, "24-bit source picks 24-bit alt1");
        check(pick32 == alt2, "32-bit source picks 32-bit alt2");
        check(UsbAudioDescriptorParser.selectBestAltSetting(p, rates, 384000, 2, 24) == null,
                "unsupported sample rate returns null");
        check(UsbAudioDescriptorParser.selectBestAltSetting(p, rates, 96000, 6, 24) == null,
                "unsupported channel count returns null");
    }

    private static void checkUac1DescriptorParser() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        desc(out, 0x02, 0x00, 0x00, 0x02, 0x01, 0x00, 0x80, 50);
        desc(out, 0x04, 0, 0, 0, 0x01, 0x01, 0x00, 0);
        desc(out, 0x24, 0x01, 0x00, 0x01, 0x30, 0x00, 0x01, 0x01); // UAC 1.0
        desc(out, 0x24, 0x02, 1, 0x01, 0x01, 0, 2, 3, 0, 0, 0);
        desc(out, 0x24, 0x06, 2, 1, 1, 0x03, 0x00, 0x00, 0); // master Mute+Volume (bControlSize=1)
        desc(out, 0x24, 0x03, 3, 0x02, 0x03, 0, 2, 0);

        desc(out, 0x04, 1, 1, 2, 0x01, 0x02, 0x00, 0);
        desc(out, 0x24, 0x01, 1, 1, 1, 0); // wFormatTag = 1 (PCM)
        // FORMAT_TYPE I: 2ch, subframe=3, bits=24, bSamFreqType=2 (44100, 96000)
        desc(out, 0x24, 0x02, 1, 2, 3, 24, 2,
                0x44, 0xAC, 0x00,
                0x00, 0x77, 0x01);
        desc(out, 0x05, 0x02, 0x05, 0x48, 0x02, 1, 0, 0x82); // 584B, bSynchAddress=0x82
        desc(out, 0x25, 0x01, 0x01, 0, 0, 0); // SamplingFreqControl=1
        desc(out, 0x05, 0x82, 0x11, 0x03, 0x00, 1, 0, 0); // FB IN EP 0x82, 3 bytes

        UsbAudioDescriptorParser.DeviceProfile p = UsbAudioDescriptorParser.parse(out.toByteArray());
        check(p != null && p.uacVersion == 1 && p.playbackAlts.size() == 1, "UAC1 parsed");
        check(p.featureUnit != null && p.featureUnit.unitId == 2 && p.featureUnit.hasMasterVolume,
                "UAC1 FeatureUnit parsed");
        UsbAudioDescriptorParser.StreamingAltSetting alt = p.playbackAlts.get(0);
        check(alt.uac1SamplingFreqControl && alt.feedbackEndpointAddress == 0x82
                && alt.discreteRates.equals(List.of(44100, 96000)), "UAC1 discrete rates & EP");
        check(UsbAudioDescriptorParser.selectBestAltSetting(p, null, 96000, 2, 24) == alt, "UAC1 accepts 96kHz");
        check(UsbAudioDescriptorParser.selectBestAltSetting(p, null, 48000, 2, 24) == null, "UAC1 rejects unlisted 48kHz");
    }

    private static void checkMalformedDescriptors() {
        check(UsbAudioDescriptorParser.parse(null) == null, "null descriptor -> null");
        check(UsbAudioDescriptorParser.parse(new byte[0]) == null, "empty descriptor -> null");
        check(UsbAudioDescriptorParser.parse(new byte[]{0, 0, 0, 0}) == null, "0-len guard avoids loop");
        check(UsbAudioDescriptorParser.parse(new byte[]{9, 4, 0}) == null, "truncated descriptor -> null");
        check(UsbAudioDescriptorParser.parseUac2ClockRange(new byte[]{1, 0, 4}).isEmpty(), "truncated range safe");
    }

    private static void checkVolumeMath() {
        check(UsbAudioDescriptorParser.UsbVolumeMath.volumeRatioToUacRaw(0.0f, -15360, 0, 256)
                == UsbAudioDescriptorParser.UsbVolumeMath.RAW_MUTE, "zero ratio -> MUTE");
        check(UsbAudioDescriptorParser.UsbVolumeMath.volumeRatioToUacRaw(Float.NaN, -15360, 0, 256)
                == UsbAudioDescriptorParser.UsbVolumeMath.RAW_MUTE, "NaN ratio -> MUTE");
        check(UsbAudioDescriptorParser.UsbVolumeMath.volumeRatioToUacRaw(1.0f, -15360, 0, 256) == 0,
                "1.0 ratio -> maxRaw");
        int half = UsbAudioDescriptorParser.UsbVolumeMath.volumeRatioToUacRaw(0.5f, -15360, 0, 256);
        check(half == -3072, "0.5 ratio -> -12.0 dB quantized to 256 step");
        check("-12.0 dB".equals(UsbAudioDescriptorParser.UsbVolumeMath.uacRawToDbString(half)), "dB formatting");
        check("静音".equals(UsbAudioDescriptorParser.UsbVolumeMath.uacRawToDbString(
                UsbAudioDescriptorParser.UsbVolumeMath.RAW_MUTE)), "mute formatting");
    }

    private static void checkExclusiveTransport() {
        for (int encoding : new int[]{2, 4, 21, 22}) {
            var deck = new UsbExclusiveOutput.VirtualSession(48000, 2, encoding);
            int bytes = deck.frameBytes * 7;
            ByteBuffer original = ByteBuffer.allocateDirect(bytes + 5).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < original.capacity(); ++i) original.put((byte) (i * 31 + 7));
            original.flip().position(3).limit(bytes + 3);
            ByteBuffer view = original.slice().asReadOnlyBuffer();
            check(view.order() == ByteOrder.BIG_ENDIAN, "view reset byte order");
            check(deck.copyPcmBytes(view, bytes).equals(original), "raw PCM preserved for " + encoding);
            check(view.position() == 0, "copy did not consume source");
            check(deck.stageBeforePlay(view, bytes) == bytes && !view.hasRemaining(), "prefill consumed once");
            check(deck.takePrefill().equals(original), "prefill preserved channel and byte order");
            check(deck.takePrefill() == null, "prefill not replayed");
        }
        var a = new UsbExclusiveOutput.VirtualSession(44100, 2, 2);
        var b = new UsbExclusiveOutput.VirtualSession(96000, 2, 4);
        ByteBuffer large = ByteBuffer.allocate(9000);
        check(a.stageBeforePlay(large, 9000) == 8192, "prefill bounded by native capacity");
        check(a.stageBeforePlay(large, 808) == 0 && large.position() == 8192, "backpressure leaves remaining bytes");
        check(b.stageBeforePlay(large, 17) == 16, "other deck stages complete frames independently");
        check(b.takePrefill().remaining() == 16 && a.takePrefill().remaining() == 8192, "no cross-deck flush");
        a.retired = true;
        check(a.stageBeforePlay(large, 4) == -6, "released track cannot reacquire DAC");
        byte[] rate = {(byte)0x80, (byte)0xbb, 0};
        check(UsbAudioDeviceController.matchesRate(rate, 3, 48000), "UAC1 readback");
        check(!UsbAudioDeviceController.matchesRate(rate, 2, 48000), "reject short rate transfer");
        check(!UsbAudioDeviceController.matchesRate(rate, 3, 44100), "reject mismatched rate");
        check(UsbAudioDeviceController.matchesRate(new byte[]{0, 119, 1, 0}, 4, 96000), "UAC2 readback");
        check(UsbAudioDeviceController.softwareVolume(0, 15) == 0, "mute fallback");
        check(UsbAudioDeviceController.softwareVolume(1, 0) == 0, "unknown volume range");
        check(UsbAudioDeviceController.softwareVolume(5, 10) == .25f, "software gain follows volume");
        check(UsbAudioDeviceController.softwareVolume(20, 15) == 1f, "gain bounded");
    }

    private static void checkExclusiveConfig() throws IOException {
        UsbExclusiveConfig def = UsbExclusiveConfig.defaults();
        check(def.hardwareVolume && def.bufferDurationMs == 120, "exclusive config defaults");
        check(new UsbExclusiveConfig(false, 5).bufferDurationMs == UsbExclusiveConfig.MIN_BUFFER_MS, "min buffer clamp");
        check(new UsbExclusiveConfig(false, 9999).bufferDurationMs == UsbExclusiveConfig.MAX_BUFFER_MS, "max buffer clamp");
        UsbExclusiveConfig roundTrip = UsbExclusiveConfig.decode(new UsbExclusiveConfig(false, 200).encode());
        check(!roundTrip.hardwareVolume && roundTrip.bufferDurationMs == 200, "exclusive config round-trip");
        check(UsbExclusiveConfig.decode(new byte[0]).equals(def), "empty config falls back to defaults");
    }
}
