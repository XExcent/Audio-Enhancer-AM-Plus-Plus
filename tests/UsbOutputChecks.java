package com.excent.audioenhancer;

import android.media.AudioFormat;
import dev.amenhancer.plugin.api.PluginChain;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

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

        System.out.println(count + " USB PCM converter checks passed");
    }
}
