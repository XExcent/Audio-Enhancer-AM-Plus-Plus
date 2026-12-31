package com.excent.audioenhancer;

import android.media.AudioFormat;
import com.excent.audioenhancer.usb.UsbDacVolumeStore;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.CommitSource;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.DacIdentity;
import com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.RememberedVolume;
import com.excent.audioenhancer.usb.model.UsbSignalPathPolicy;
import com.excent.audioenhancer.usb.model.UsbSignalPathPolicy.InputFacts;
import com.excent.audioenhancer.usb.model.UsbSignalPathPolicy.SignalPathSnapshot;
import com.excent.audioenhancer.usb.model.UsbSignalPathPolicy.Stage;
import dev.amenhancer.plugin.api.PluginChain;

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
        UsbWriteInterceptor usb = new UsbWriteInterceptor(UsbPcmConverter.Mode.FLOAT_TO_PCM_24_PACKED, 1);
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

        UsbWriteInterceptor stereo = new UsbWriteInterceptor(UsbPcmConverter.Mode.FLOAT_TO_PCM_24_PACKED, 2);
        ByteBuffer nativePcm = ByteBuffer.allocateDirect(24).order(ByteOrder.nativeOrder());
        nativePcm.putFloat(0, -0.1f).putFloat(4, 0.125f);
        ByteBuffer view = nativePcm.duplicate(); // Identical PCM bytes, default view order.
        WriteChain partial = new WriteChain(view, 17, 1) {
            @Override Object write(Object[] next) {
                check(next[1].equals(12), "write submits only whole stereo frames");
                ByteBuffer out = (ByteBuffer) next[0];
                check(readSignedLe24(out, 0) == UsbPcmConverter.floatToSigned24(-0.1f),
                        "native-endian negative sample through default-order view");
                check(readSignedLe24(out, 3) == UsbPcmConverter.floatToSigned24(.125f),
                        "native-endian right channel preserved");
                return 6;
            }
        };
        check(stereo.intercept(partial).equals(8) && view.position() == 8,
                "partial writes report whole consumed stereo input frames");
        WriteChain undersized = new WriteChain(view, 4, 0);
        check(stereo.intercept(undersized).equals(-2) && undersized.calls == 0,
                "less than one frame is rejected before writing");
        WriteChain wrongArray = new WriteChain(new byte[8], 0, 8);
        check(stereo.intercept(wrongArray).equals(-2) && wrongArray.calls == 0,
                "converted integer track never forwards raw float array");
        WriteChain impossible = new WriteChain(view, 8, 1) {
            @Override Object write(Object[] next) { return 3; } // half a stereo packed frame
        };
        check(stereo.intercept(impossible).equals(-6) && view.position() == 8,
                "misaligned positive result retires converter without advancing ambiguous input");
        WriteChain late = new WriteChain(view, 8, 1);
        check(stereo.intercept(late).equals(-6) && late.calls == 0,
                "after impossible result no duplicate write can occur");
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
        check(!UsbOutput34.canDetachConverters(false, 1, 0), "closing during construction keeps write hooks");
        check(!UsbOutput34.canDetachConverters(false, 0, 1), "live converted track retains converter on close");
        check(UsbOutput34.canDetachConverters(false, 0, 0), "last release removes conversion hooks");
        check(!UsbOutput34.canReleaseOutput(false, 1, 0), "pending creation keeps system output lease");
        check(!UsbOutput34.canReleaseOutput(false, 0, 1), "paused/queued old system track retains lease");
        check(!UsbOutput34.canReleaseOutput(true, 0, 0), "enabled system output still admits tracks");
        check(UsbOutput34.canReleaseOutput(false, 0, 0), "only disabled and fully released system output is idle");
        check(UsbOutput34.confirmsSingleRoute(7, 7), "actual single USB route matches requested id");
        check(!UsbOutput34.confirmsSingleRoute(7, 7, 9), "mirrored output cannot claim exact single route");
        check(!UsbOutput34.confirmsSingleRoute(7) && !UsbOutput34.confirmsSingleRoute(7, 9),
                "unknown/wrong route does not confirm match");
        var detected = new UsbOutput.Status(true, "DAC");
        var ready = new UsbOutput.Status(true, "DAC", null, true);
        check(!detected.active && ready.active && !detected.equals(ready), "route readiness separate from device presence");
        check(UsbExclusiveOutput.fidelityLabel(true, true).contains("空间渲染 PCM")
                && !UsbExclusiveOutput.fidelityLabel(true, true).contains("USB 段逐比特"), "SE PCM is processed");
        check(UsbExclusiveOutput.fidelityLabel(false, true).contains("USB 段逐比特"), "USB label restored");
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
        check(UsbPcmConverter.floatToSigned24(Float.NEGATIVE_INFINITY) == 0, "-Inf -> zero invalid sample");
        check(UsbPcmConverter.floatToSigned24(1.0f) == 8388607, "1.0 -> MAX_24");
        check(UsbPcmConverter.floatToSigned24(1.5f) == 8388607, "1.5 -> clamped MAX_24");
        check(UsbPcmConverter.floatToSigned24(Float.POSITIVE_INFINITY) == 0, "+Inf -> zero invalid sample");

        check(UsbPcmConverter.floatToSigned32(Float.NaN) == 0, "NaN -> 0 (32)");
        check(UsbPcmConverter.floatToSigned32(-1.0f) == Integer.MIN_VALUE, "-1.0 -> MIN_32");
        check(UsbPcmConverter.floatToSigned32(Float.NEGATIVE_INFINITY) == 0, "-Inf -> zero invalid sample");
        check(UsbPcmConverter.floatToSigned32(1.0f) == Integer.MAX_VALUE, "1.0 -> MAX_32");
        check(UsbPcmConverter.floatToSigned32(Float.POSITIVE_INFINITY) == 0, "+Inf -> zero invalid sample");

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

        // 5. Same native PCM bytes with both Java view orders & non-zero offset + buffer reuse.
        // A duplicate/read-only/slice does not change PCM bytes, even when it resets view metadata.
        int[] samples = {-8388608, -123456, 0, 7654321, 8388607};
        for (ByteOrder order : new ByteOrder[]{ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            ByteBuffer src = ByteBuffer.allocate(32).order(ByteOrder.nativeOrder());
            src.putFloat(0.25f); // padding at offset 0..3
            for (int s : samples) {
                src.putFloat((float) (((double) (s << 8)) * APPLE_FLOAT_RESAMPLE_SCALE));
            }
            src.putFloat(-0.25f); // trailing byte range outside sizeInBytes
            src.order(order); // Metadata only; byte representation stays native.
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

        ByteBuffer sample = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder());
        sample.putFloat(0, -0.1f).putFloat(4, 0.001f);
        for (ByteBuffer pcmView : new ByteBuffer[]{sample.duplicate(), sample.asReadOnlyBuffer(), sample.slice()}) {
            ByteBuffer aligned = UsbPcmConverter.convert(UsbPcmConverter.Mode.FLOAT_TO_PCM_32, pcmView, 8, null);
            check(aligned.getInt(0) == -214748368 && aligned.getInt(4) == UsbPcmConverter.floatToSigned32(0.001f),
                    "unchanged native bytes with view metadata never become full-scale");
            check(pcmView.position() == 0 && pcmView.limit() == 8,
                    "conversion does not change caller view bounds");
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

        checkUsbVolume();
        checkUsbVolumeMemoryRestore();
        checkLiveVolume();
        checkExclusiveConfig();
        checkDacVolumeStore();
        checkSignalPathPolicy();
        checkExclusiveTransport();

        System.out.println(count + " USB output checks passed");
    }

    private static void checkExclusiveTransport() {
        for (int encoding : new int[]{2, 4, 21, 22}) {
            var deck = new UsbExclusiveOutput.VirtualSession(48000, 2, encoding, 16384);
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
        var a = new UsbExclusiveOutput.VirtualSession(44100, 2, 2, 8192);
        var b = new UsbExclusiveOutput.VirtualSession(96000, 2, 4, 32768);
        ByteBuffer large = ByteBuffer.allocate(9000);
        check(a.stageBeforePlay(large, 9000) == 8192, "prefill bounded by AudioTrack capacity");
        check(a.stageBeforePlay(large, 808) == 0 && large.position() == 8192, "backpressure leaves remaining bytes");
        check(b.stageBeforePlay(large, 17) == 16, "other deck stages complete frames independently");
        check(b.takePrefill().remaining() == 16 && a.takePrefill().remaining() == 8192, "no cross-deck flush");
        a.retired = true;
        check(a.stageBeforePlay(large, 4) == -6, "released track cannot reacquire DAC");
        check(UsbAudioDeviceController.verifiedRate(2, "active_alt_get_cur_verified"),
                "UAC2 needs matching active-alt readback");
        check(!UsbAudioDeviceController.verifiedRate(2, "set_cur_verified"),
                "pre-alt UAC2 success is not proof of actual playback clock");
        check(!UsbAudioDeviceController.verifiedRate(2, null)
                && !UsbAudioDeviceController.verifiedRate(2, "set_cur_only_unverified"),
                "missing or unverified UAC2 clock never accepted");
        check(UsbAudioDeviceController.verifiedRate(1, "fixed_descriptor_no_control")
                && UsbAudioDeviceController.verifiedRate(1, "set_cur_verified_after_settle"),
                "UAC1 retains fixed rate and exact control-readback paths");
        check(!UsbAudioDeviceController.verifiedRate(3, "active_alt_get_cur_verified"),
                "do not infer UAC3 support from a clock label");
        check(UsbAudioDeviceController.emptyEpoch(0, 0, 0, 0), "empty startup may fall back to software gain");
        check(UsbAudioDeviceController.emptyEpoch(1000, 400, 600, 0), "reopened handle counts epoch base once");
        check(!UsbAudioDeviceController.emptyEpoch(1000, 0, 400, 0), "unconfirmed bytes prevent gain restoration");
        check(!UsbAudioDeviceController.emptyEpoch(1000, 0, 1000, 1), "even a single replay frame prevents restoration");
        check(!UsbAudioDeviceController.emptyEpoch(1000, 0, 1000, -1), "failed queue readback is not empty");
        check(!UsbAudioDeviceController.emptyEpoch(1000, 400, 1000, 0), "stale completed counter fails closed");
        check(com.excent.audioenhancer.usb.model.UsbVolumeSafetyStateMachine.emptyEpoch(67_584, 0, 67_540, 44, 0),
                "verified dropped frames plus completed frames equal empty epoch");
        check(com.excent.audioenhancer.usb.model.UsbVolumeSafetyStateMachine.emptyEpoch(1000, 400, 556, 44, 0),
                "reopened handle empty epoch counts base, completed and dropped frames");
        check(!com.excent.audioenhancer.usb.model.UsbVolumeSafetyStateMachine.emptyEpoch(67_584, 0, 67_539, 44, 0),
                "even one unaccounted frame prevents gain restoration");
        check(!com.excent.audioenhancer.usb.model.UsbVolumeSafetyStateMachine.emptyEpoch(67_584, 0, 67_540, 44, 1),
                "queued frame with dropped history still prevents gain restoration");
        check(!com.excent.audioenhancer.usb.model.UsbVolumeSafetyStateMachine.emptyEpoch(67_584, 0, 67_540, -1, 0),
                "unverified negative dropped frame count fails closed");
        check(!com.excent.audioenhancer.usb.model.UsbVolumeSafetyStateMachine.emptyEpoch(Long.MAX_VALUE, 0, Long.MAX_VALUE, 1, 0),
                "dropped frame accounting never overflows");
        check(com.excent.audioenhancer.usb.model.UsbFrameAccounting.verifiedDroppedFrames(true, 352, 8, 2, 4) == 44L
                && com.excent.audioenhancer.usb.model.UsbFrameAccounting.verifiedDroppedFrames(true, 353, 8, 2, 4) == -1L
                && com.excent.audioenhancer.usb.model.UsbFrameAccounting.verifiedDroppedFrames(false, 352, 8, 2, 4) == -1L
                && com.excent.audioenhancer.usb.model.UsbFrameAccounting.verifiedDroppedFrames(true, 352, 4, 2, 4) == -1L,
                "verifiedDroppedFrames enforces validity, alignment, and channel width");
        check(UsbAudioDeviceController.softwareVolume(0, 15) == 0, "mute fallback");
        check(UsbAudioDeviceController.softwareVolume(1, 0) == 0, "unknown volume range");
        check(UsbAudioDeviceController.softwareVolume(5, 10) == .25f, "software gain follows volume");
        check(UsbAudioDeviceController.softwareVolume(20, 15) == 1f, "gain bounded");
    }


    private static final class MediaVolume implements UsbVolume.SystemVolume {
        int value = 5, max = 15, min, writes;
        long route = 1;
        boolean mute, refuse, readError, ignore, swapOnWrite, writable = true;
        Runnable onRead = () -> {};
        @Override public UsbVolume.Reading read() {
            onRead.run();
            if (readError) throw new SecurityException();
            return new UsbVolume.Reading(route == 0 ? null : Long.valueOf(route), writable ? "USB" : "扬声器", min, max, value, mute, writable);
        }
        @Override public void write(int index, java.util.function.BooleanSupplier current) {
            check(current.getAsBoolean() && writable, "only write an exact current writable USB route");
            writes++;
            if (refuse) throw new SecurityException();
            if (swapOnWrite) route++;
            if (!ignore) {
                value = index;
                mute = index == 0;
            }
        }
    }

    private static void checkUsbVolume() {
        var time = new java.util.concurrent.atomic.AtomicLong(1_000_000_000L);
        MediaVolume media = new MediaVolume();
        media.value = 13;
        UsbVolume volume = new UsbVolume(time::get);
        volume.beginTrack(10);
        UsbVolume.View view = volume.update(media, null, 0, () -> true);
        check(view.following && view.verified && view.value == 13 && view.max == 15
                        && media.value == 13 && media.writes == 0,
                "direct bidirectional linkage adopts current STREAM_MUSIC level 13/15 without startup clamp");
        check(view.matches(volume.update(media, null, 0, () -> true)) && media.writes == 0,
                "unchanged poll never writes");

        // Passive background poll & multi-step jumps work identically UP and DOWN (no step receipt required).
        media.value = 15;
        view = volume.update(media, null, 0, () -> true);
        check(view.value == 15 && view.verified && !view.muted, "background poll raises to 15/15");
        media.value = 4;
        view = volume.update(media, null, 0, () -> true);
        check(view.value == 4 && view.verified, "background poll lowers to 4/15");

        // Background drop to 0 (mute) and recovery back up from 0 (0 -> 1 and 0 -> 12) never gets stuck.
        media.value = 0;
        media.mute = true;
        view = volume.update(media, null, 0, () -> true);
        check(view.value == 0 && view.muted && view.ratio() == 0f, "background drop to 0 mutes cleanly");
        media.value = 1;
        media.mute = false;
        view = volume.update(media, null, 0, () -> true);
        check(view.value == 1 && !view.muted && view.verified && view.ratio() > 0f,
                "background 0 -> 1 unmutes cleanly without step receipt");
        media.value = 0;
        view = volume.update(media, null, 0, () -> true);
        check(view.value == 0 && view.muted, "index 0 mutes even without separate streamMute flag");
        media.value = 12;
        view = volume.update(media, null, 0, () -> true);
        check(view.value == 12 && !view.muted && view.verified, "background 0 -> 12 multi-step jump recovers cleanly");

        // Bidirectional AE UI slider drag writes directly to SystemVolume and updates DAC.
        view = volume.update(media, view, 9, () -> true);
        check(view.value == 9 && view.verified && media.value == 9 && media.writes == 1,
                "explicit slider writes STREAM_MUSIC to 9/15 once");
        view = volume.update(media, view, 0, () -> true);
        check(view.value == 0 && view.muted && media.value == 0 && media.writes == 2,
                "explicit slider 0 mutes STREAM_MUSIC");
        view = volume.update(media, view, 6, () -> true);
        check(view.value == 6 && !view.muted && view.verified && media.value == 6 && media.writes == 3,
                "explicit slider 0 -> 6 unmutes STREAM_MUSIC");

        // Same lease track switch preserves level, rotates gesture token, and rejects stale slider token.
        int oldWrites = media.writes;
        var previousTrack = view;
        volume.beginTrack(10);
        view = volume.update(media, previousTrack, 15, () -> true);
        check(view.value == 6 && media.writes == oldWrites && view.token != previousTrack.token,
                "same lease retains level across tracks and rejects stale slider token");

        // System mute flag with nonzero index mutes; clearing mute flag restores nonzero index directly.
        media.mute = true;
        view = volume.update(media, null, 0, () -> true);
        check(view.muted && view.value == 0 && view.ratio() == 0f, "system mute flag mutes output");
        media.mute = false;
        view = volume.update(media, null, 0, () -> true);
        check(!view.muted && view.value == 6 && view.verified, "clearing system mute flag restores 6/15 directly");

        // Detach during read cancels explicit gesture before writing Android AudioManager.
        check(volume.update(media, view, 12, () -> false) == null, "retired physical owner cannot update");
        boolean[] live = {true};
        int beforeDetachWrites = media.writes;
        media.onRead = () -> live[0] = false;
        check(volume.update(media, view, 12, () -> live[0]) == null && media.writes == beforeDetachWrites,
                "detach during read cancels explicit gesture before write");
        media.onRead = () -> {};

        // Route change rotates gesture token, rejects stale gesture, and adopts new route's absolute level.
        var oldRouteView = view;
        media.route++;
        media.value = 11;
        view = volume.update(media, oldRouteView, 15, () -> true);
        check(view.value == 11 && view.token != oldRouteView.token && media.writes == beforeDetachWrites,
                "route switch adopts new route's 11/15 and rejects pre-switch slider gesture");

        // Async delayed readback (< 250 ms) holds requested target without bouncing, then settles on echo.
        media = new MediaVolume();
        media.value = 5;
        media.ignore = true;
        UsbVolume asyncVol = new UsbVolume(time::get);
        asyncVol.beginTrack(50);
        view = asyncVol.update(media, null, 0, () -> true);
        check(view.value == 5 && view.verified, "async test initial 5/15");
        view = asyncVol.update(media, view, 10, () -> true);
        check(view.value == 10 && !view.verified && media.writes == 1,
                "delayed readback holds slider target 10/15 immediately");
        time.addAndGet(50_000_000L);
        view = asyncVol.update(media, null, 0, () -> true);
        check(view.value == 10 && !view.verified, "poll inside 250 ms settle window does not bounce back to 5/15");
        time.addAndGet(50_000_000L);
        media.value = 10;
        view = asyncVol.update(media, null, 0, () -> true);
        check(view.value == 10 && view.verified, "delayed AudioService commit at 10/15 marks verified");

        // DND SecurityException refusal keeps user's slider choice locally, then resumes tracking on external key press.
        media = new MediaVolume();
        media.value = 4;
        media.refuse = true;
        UsbVolume dndVol = new UsbVolume(time::get);
        dndVol.beginTrack(51);
        view = dndVol.update(media, null, 0, () -> true);
        view = dndVol.update(media, view, 11, () -> true);
        check(view.value == 11 && !view.verified && media.writes == 1,
                "DND SecurityException applies user slider 11/15 locally");
        view = dndVol.update(media, null, 0, () -> true);
        check(view.value == 11, "unchanged poll under DND keeps user's 11/15");
        media.value = 7;
        view = dndVol.update(media, null, 0, () -> true);
        check(view.value == 7 && view.verified, "subsequent hardware volume key press 7/15 resumes 1:1 tracking");

        // Draining tail ceiling only attenuates or mutes, never amplifies retiring track.
        media = new MediaVolume();
        media.value = 6;
        volume = new UsbVolume(time::get);
        volume.beginTrack(60);
        view = volume.update(media, null, 0, () -> true);
        check(view.value == 6, "tail baseline 6/15");
        media.writable = false;
        media.value = 2;
        check(volume.tailCeiling(media.read()) == 2, "same physical tail route attenuates to 2/15");
        volume.retainTailAttenuation(view.attenuated(2), media.read());
        check(volume.tailCeiling(media.read()) == 2, "retained tail attenuation is idempotent");
        media.value = 10;
        check(volume.tailCeiling(media.read()) == 2, "tail ceiling never amplifies above retained 2/15");
        media.mute = true;
        check(volume.tailCeiling(media.read()) == 0, "tail mute applies immediately");

        // API 26 FileInputStream ALSA /proc usbbus probe (no Path.of / Files.readString).
        try {
            var tmpBus = java.nio.file.Files.createTempFile("ae-usbbus-", ".txt");
            try {
                java.nio.file.Files.writeString(tmpBus, "001/007\n", java.nio.charset.StandardCharsets.US_ASCII);
                check(Boolean.TRUE.equals(com.excent.audioenhancer.usb.UsbBroadcastHelper.probeAlsaUsbBusMatch(
                        1, "/dev/bus/usb/001/007", tmpBus.toString())), "API-26 usbbus probe matches");
                check(Boolean.FALSE.equals(com.excent.audioenhancer.usb.UsbBroadcastHelper.probeAlsaUsbBusMatch(
                        1, "/dev/bus/usb/001/008", tmpBus.toString())), "API-26 usbbus probe rejects mismatch");
                check(com.excent.audioenhancer.usb.UsbBroadcastHelper.probeAlsaUsbBusMatch(
                        1, "/dev/bus/usb/001/007", tmpBus + ".missing") == null, "missing usbbus returns null");
            } finally {
                java.nio.file.Files.deleteIfExists(tmpBus);
            }
        } catch (java.io.IOException ioe) {
            throw new AssertionError("temp usbbus probe setup failed", ioe);
        }

        // Independent mode (systemVolumeLink=false): unseen starts at 20% (v1.5.5 SAFE_START), immune to route churn,
        // and toggling Linked <-> Independent preserves listening percentage smoothly.
        UsbVolume.SystemVolume indepSys = new UsbVolume.SystemVolume() {
            @Override public UsbVolume.Reading read() { return UsbVolume.Reading.independent(); }
            @Override public void write(int idx, java.util.function.BooleanSupplier cur) {
                throw new AssertionError("independent mode must never write system AudioManager");
            }
        };
        UsbVolume indep = new UsbVolume(time::get);
        indep.beginTrack(900L);
        var indepView = indep.update(indepSys, null, 0, () -> true);
        check(indepView.value == 20 && indepView.max == 100 && !indepView.following && !indepView.muted,
                "independent unseen DAC starts at 20% (v1.5.5 default)");
        indepView = indep.update(indepSys, indepView, 40, () -> true);
        check(indepView.value == 40, "independent slider set to 40%");
        indepView = indep.update(indepSys, indepView, 0, () -> true);
        check(indepView.value == 0 && indepView.muted, "independent slider mutes to 0%");
        indepView = indep.update(indepSys, indepView, 42, () -> true);
        check(indepView.value == 42 && !indepView.muted, "independent slider recovers from 0% to 42%");
        // Live toggle from Linked (6/15 = 40%) -> Independent keeps 40% seamlessly; back to Linked adopts STREAM_MUSIC!
        MediaVolume linkedMedia = new MediaVolume();
        linkedMedia.value = 6;
        UsbVolume toggleVol = new UsbVolume(time::get);
        toggleVol.beginTrack(901L);
        var tv = toggleVol.update(linkedMedia, null, 0, () -> true);
        check(tv.following && tv.value == 6 && tv.max == 15, "linked at 6/15");
        tv = toggleVol.update(indepSys, null, 0, () -> true);
        check(!tv.following && tv.value == 40 && tv.max == 100, "live unlink preserves 40% listening ratio");
        linkedMedia.value = 11;
        tv = toggleVol.update(linkedMedia, null, 0, () -> true);
        check(tv.following && tv.value == 11 && tv.max == 15, "re-enabling link adopts current STREAM_MUSIC 11/15");

        check(UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) != null
                && UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET) != null
                && UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_USB_HEADSET) != null,
                "local speaker, wired, and USB media routes are valid linkage targets");
        check(UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) == null
                && UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_REMOTE_SUBMIX) == null
                && UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_UNKNOWN) == null,
                "exclude remote, Bluetooth and unknown routes");

        // 150-step OEM fine-volume scale (e.g. Xiaomi HyperOS / Samsung): full bidirectional & large jump support.
        MediaVolume fine = new MediaVolume();
        fine.max = 150;
        fine.value = 80;
        UsbVolume fineVol = new UsbVolume(time::get);
        fineVol.beginTrack(71);
        UsbVolume.View fv = fineVol.update(fine, null, 0, () -> true);
        check(fv.value == 80 && fv.max == 150 && fv.verified, "150-step scale starts directly at 80/150");
        fine.value = 0;
        fv = fineVol.update(fine, null, 0, () -> true);
        check(fv.value == 0 && fv.muted, "150-step background mute to 0/150");
        fine.value = 135;
        fv = fineVol.update(fine, null, 0, () -> true);
        check(fv.value == 135 && !fv.muted && fv.verified, "150-step background jump 0 -> 135 succeeds");
    }

    private static void checkLiveVolume() throws Exception {
        check(!UsbAudioDeviceController.needsVolumePause(true, true, true, true, .4f),
                "live verified hardware step does not restart isochronous transfers");
        check(!UsbAudioDeviceController.needsVolumePause(true, false, false, false, .4f),
                "software step does not pause");
        check(!UsbAudioDeviceController.needsVolumePause(true, true, true, true, 0f),
                "mute never waits for cancellation");
        check(UsbAudioDeviceController.needsVolumePause(true, true, false, true, .4f)
                        && UsbAudioDeviceController.needsVolumePause(true, false, true, false, .4f),
                "hardware ownership transitions remain serialized and guarded");
        check(UsbAudioDeviceController.hardwareResidual(.5f, .1f) == 1f,
                "digital unity when the DAC covers requested gain");
        check(Math.abs(UsbAudioDeviceController.hardwareResidual(.1f, .1f) - .1f) < 1e-6f,
                "-20 dB DAC floor plus -20 dB digital achieves -40 dB");
        check(UsbAudioDeviceController.hardwareResidual(.1f, 0f) == 0f
                        && UsbAudioDeviceController.hardwareResidual(Float.NaN, .1f) == 0f,
                "invalid floor or level fails muted");
        float last = 0f;
        for (int i = 0; i <= 100; ++i) {
            float ratio = i / 100f;
            float effective = Math.max(.1f, ratio * ratio) *
                    UsbAudioDeviceController.hardwareResidual(ratio, .1f);
            check(effective >= last && Math.abs(effective - ratio * ratio) < 1e-6f,
                    "monotonic across DAC floor " + i);
            last = effective;
        }
        var lane = new java.util.concurrent.ScheduledThreadPoolExecutor(1);
        var collected = new java.util.concurrent.CopyOnWriteArrayList<Integer>();
        var gate = new java.util.concurrent.CountDownLatch(1);
        var media = new MediaVolume();
        var view = new UsbVolume().update(media, null, 0, () -> true);
        var updates = new UsbVolumeUpdates(lane, (origin, index) -> collected.add(origin == view ? index : -1));
        try {
            // Occupy the lane rather than relying on fast execution of the test runner.
            lane.execute(() -> {
                try { gate.await(); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            });
            for (int i = 1; i <= 15; i++) updates.gesture(view, i);
            updates.hint();
            updates.gesture(view, 0);
            updates.gesture(view, 8);
            updates.hint();
            updates.gesture(view, 4);
            gate.countDown();
            var ms = java.util.concurrent.TimeUnit.MILLISECONDS;
            lane.schedule(() -> {}, 30, ms).get(3000, ms);
            check(collected.equals(List.of(0, 4)), "mute precedes final slider intent; no stale burst or hint echo");
            updates.hint();
            lane.schedule(() -> {}, 30, ms).get(3000, ms);
            check(collected.equals(List.of(0, 4, -1)), "standalone hint is never a system write");
            updates.gesture(view, 7);
            updates.cancel();
            lane.schedule(() -> {}, 30, ms).get(3000, ms);
            check(collected.equals(List.of(0, 4, -1)), "retired stream drops pending gesture");
        } finally {
            gate.countDown();
            lane.shutdownNow();
        }
    }

    private static void checkExclusiveConfig() throws IOException {
        UsbExclusiveConfig def = UsbExclusiveConfig.defaults();
        check(def.hardwareVolume && def.bufferDurationMs == 120, "exclusive config defaults");
        check(new UsbExclusiveConfig(false, 5).bufferDurationMs == UsbExclusiveConfig.MIN_BUFFER_MS, "min buffer clamp");
        check(new UsbExclusiveConfig(false, 9999).bufferDurationMs == UsbExclusiveConfig.MAX_BUFFER_MS, "max buffer clamp");
        UsbExclusiveConfig roundTrip = UsbExclusiveConfig.decode(new UsbExclusiveConfig(false, 200).encode());
        check(!roundTrip.hardwareVolume && roundTrip.bufferDurationMs == 200, "exclusive config round-trip");
        byte[] old = "pureDecoder=true\nhardwareVolume=false\nbufferDurationMs=200\n"
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        UsbExclusiveConfig migrated = UsbExclusiveConfig.decode(old);
        check(migrated.equals(roundTrip) && migrated.hashCode() == roundTrip.hashCode(),
                "legacy experimental setting cannot affect persisted volume and buffer size");
        check(!new String(migrated.encode(), java.nio.charset.StandardCharsets.US_ASCII).contains("pureDecoder"),
                "retired experiment not written back");
        check(migrated.withHardwareVolume(true).withBufferDurationMs(120).equals(def),
                "active settings copy independently of retired flags");
        check(UsbExclusiveConfig.decode(new byte[0]).equals(def), "empty config falls back to defaults");
        var block = UsbExclusiveConfig.SpatialAudioPolicy.BLOCK_SPATIAL;
        var system = UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK;
        check(migrated.spatialAudioPolicy == block && def.spatialAudioPolicy == block, "USB spatial defaults blocked");
        var allow = migrated.withSpatialAudioPolicy(system);
        check(UsbExclusiveConfig.decode(allow.encode()).equals(allow) && !allow.equals(migrated),
                "USB system fallback round-trip");
        check(allow.withHardwareVolume(true).withBufferDurationMs(180).spatialAudioPolicy == system,
                "volume and buffer settings preserve route policy");
        check(UsbExclusiveConfig.decode("spatialAudioPolicy=INVALID".getBytes()).spatialAudioPolicy == block,
                "invalid policy fails closed");
        check(def.systemVolumeLink, "system volume link defaults true");
        UsbExclusiveConfig linkOff = def.withSystemVolumeLink(false);
        UsbExclusiveConfig linkReload = UsbExclusiveConfig.decode(linkOff.encode());
        check(linkReload.equals(linkOff) && !linkReload.systemVolumeLink, "systemVolumeLink round-trip");
        UsbExclusiveConfig legacyMemOff = UsbExclusiveConfig.decode(
                "rememberDacVolume=false\nsystemVolumeLink=bogus\ncapRememberedDacVolume=true\n"
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        String encodedLegacy = new String(legacyMemOff.encode(), java.nio.charset.StandardCharsets.US_ASCII);
        check(legacyMemOff.systemVolumeLink
                        && !encodedLegacy.contains("rememberDacVolume")
                        && !encodedLegacy.contains("capRememberedDacVolume"),
                "retired rememberDacVolume and capRememberedDacVolume ignored & not written back");
        check(UsbExclusiveConfig.updateToast(def, def.withSystemVolumeLink(false)).contains("联动"),
                "toast reflects systemVolumeLink change");
    }

    private static void checkUsbVolumeMemoryRestore() throws IOException {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("ae-indep-vol-mem-");
        try {
            var coord = new com.excent.audioenhancer.usb.UsbDacVolumeCoordinator(dir.toFile(), true, false, () -> 100L);
            DacIdentity dac = DacIdentity.of(0x18D1, 0x5026, "PIXEL-DAC-1", "Google", "USB-C Audio");
            check(dac != null && dac.storageKey().startsWith("sn:"), "identified DAC key");

            UsbVolume.SystemVolume indepSys = new UsbVolume.SystemVolume() {
                @Override public UsbVolume.Reading read() { return UsbVolume.Reading.independent(); }
                @Override public void write(int idx, java.util.function.BooleanSupplier cur) {
                    throw new AssertionError("independent mode never writes AudioManager");
                }
            };

            // 1. Unseen DAC in independent mode starts at 20%, whereas linked mode always follows STREAM_MUSIC 1:1.
            UsbVolume unseen = new UsbVolume(coord, dac);
            unseen.beginTrack(1L);
            var iv = unseen.update(indepSys, null, 0, () -> true);
            check(iv.value == 20 && iv.max == 100 && !iv.following, "unseen independent DAC starts at 20%");

            // 2. Saved 85% restores uncapped (no 60% cap) in independent mode, while linked mode still follows STREAM_MUSIC!
            check(coord.recordCommittedVolume(dac, CommitSource.EXPLICIT_SLIDER, coord.epoch(), 85, 100, false, null),
                    "remember 85% for DAC");
            UsbVolume restoredIndep = new UsbVolume(coord, dac);
            restoredIndep.beginTrack(2L);
            iv = restoredIndep.update(indepSys, null, 0, () -> true);
            check(iv.value == 85 && iv.max == 100 && !iv.following && !iv.muted,
                    "independent mode restores full uncapped 85%");
            MediaVolume media = new MediaVolume();
            media.value = 5;
            UsbVolume linked = new UsbVolume(coord, dac);
            linked.beginTrack(3L);
            var lv = linked.update(media, null, 0, () -> true);
            check(lv.value == 5 && lv.max == 15 && lv.following && lv.verified && media.writes == 0,
                    "linked mode follows STREAM_MUSIC 5/15 directly without overwriting from DAC memory");

            // 3. Remembered explicit 0% mute restores muted in independent mode.
            check(coord.recordCommittedVolume(dac, CommitSource.EXPLICIT_TAIL_MUTE, coord.epoch(), 0, 100, true, null),
                    "remember explicit 0% mute");
            UsbVolume mutedIndep = new UsbVolume(coord, dac);
            mutedIndep.beginTrack(4L);
            iv = mutedIndep.update(indepSys, null, 0, () -> true);
            check(iv.value == 0 && iv.muted && !iv.following, "remembered muted DAC starts at 0% in independent mode");

            // 4. Serial-less DAC+ (85%) must never leak volume to distinct serial-less DAC in independent mode.
            DacIdentity dacPlus = DacIdentity.of(0x1234, 0x5678, null, "Acme", "DAC+");
            DacIdentity dacPlain = DacIdentity.of(0x1234, 0x5678, null, "Acme", "DAC");
            check(coord.recordCommittedVolume(dacPlus, CommitSource.EXPLICIT_SLIDER, coord.epoch(), 85, 100, false, null),
                    "remember 85% for DAC+");
            UsbVolume plainIndep = new UsbVolume(coord, dacPlain);
            plainIndep.beginTrack(5L);
            check(plainIndep.update(indepSys, null, 0, () -> true).value == 20,
                    "distinct serial-less DAC starts at unseen 20%, never inherits DAC+'s 85%");
        } finally {
            java.nio.file.Files.deleteIfExists(dir.resolve(UsbDacVolumeStore.FILENAME));
            java.nio.file.Files.deleteIfExists(dir.resolve(UsbDacVolumeStore.FILENAME + ".tmp"));
            java.nio.file.Files.deleteIfExists(dir);
        }
    }

    private static void checkDacVolumeStore() throws IOException {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("ae-dac-vol-store-");
        try {
            UsbDacVolumeStore store = new UsbDacVolumeStore(dir.toFile());
            check(store.load().isEmpty() && store.count() == 0, "empty store loads empty");
            UsbDacVolumeMemoryStateMachine mem = new UsbDacVolumeMemoryStateMachine();
            DacIdentity a = DacIdentity.of(0x1111, 0x2222, "SER-A", "MfgA", "Dongle A");
            DacIdentity b = DacIdentity.of(0x3333, 0x4444, null, "MfgB", "Dongle B");
            mem.recordUserCommittedVolume(a, CommitSource.EXPLICIT_SLIDER, true, true, 10, 15, false, 1000L);
            mem.recordUserCommittedVolume(b, CommitSource.EXPLICIT_TAIL_MUTE, true, true, 0, 100, true, 2000L);
            store.save(mem.snapshot());

            UsbDacVolumeStore reloadedStore = new UsbDacVolumeStore(dir.toFile());
            java.util.Map<String, RememberedVolume> reloaded = reloadedStore.load();
            check(reloaded.size() == 2
                            && reloaded.get(a.storageKey()).value() == 10
                            && reloaded.get(a.storageKey()).max() == 15
                            && !reloaded.get(a.storageKey()).muted()
                            && reloaded.get(b.storageKey()).value() == 0
                            && reloaded.get(b.storageKey()).muted(),
                    "atomic store persists and reloads multiple DACs accurately");
            var raw = new java.util.Properties();
            raw.load(new java.io.ByteArrayInputStream(UsbDacVolumeStore.encode(mem.snapshot())));
            raw.setProperty("dac.0.muted", "invalid");
            var broken = new java.io.ByteArrayOutputStream();
            raw.store(broken, null);
            check(!UsbDacVolumeStore.decode(broken.toByteArray()).containsKey(a.storageKey()),
                    "malformed mute receipt never restores a positive gain");
            raw.setProperty("version", "2");
            broken.reset();
            raw.store(broken, null);
            check(UsbDacVolumeStore.decode(broken.toByteArray()).isEmpty(), "unknown memory format fails closed");
            check(reloadedStore.clear() == 2 && reloadedStore.count() == 0 && reloadedStore.load().isEmpty(),
                    "clear deletes persisted DAC volumes and returns cleared count");
            check(reloadedStore.clear() == 0, "second clear returns 0");

            // Issue #1: legacy ambiguous id: key on disk is ignored while sn: key survives decode
            var legacyProps = new java.util.Properties();
            legacyProps.setProperty("version", "1");
            legacyProps.setProperty("count", "2");
            legacyProps.setProperty("dac.0.key", "id:1234:5678:Acme:DAC");
            legacyProps.setProperty("dac.0.value", "12");
            legacyProps.setProperty("dac.0.max", "15");
            legacyProps.setProperty("dac.0.muted", "false");
            legacyProps.setProperty("dac.0.updatedAtMs", "100");
            legacyProps.setProperty("dac.0.displayName", "DAC+");
            legacyProps.setProperty("dac.1.key", a.storageKey());
            legacyProps.setProperty("dac.1.value", "8");
            legacyProps.setProperty("dac.1.max", "15");
            legacyProps.setProperty("dac.1.muted", "false");
            legacyProps.setProperty("dac.1.updatedAtMs", "200");
            legacyProps.setProperty("dac.1.displayName", "Dongle A");
            var legacyBytes = new java.io.ByteArrayOutputStream();
            legacyProps.store(legacyBytes, null);
            var decodedLegacy = UsbDacVolumeStore.decode(legacyBytes.toByteArray());
            check(decodedLegacy.size() == 1 && decodedLegacy.containsKey(a.storageKey()),
                    "store decode rejects ambiguous legacy id: records while keeping sn: records");

            // Issue #7a: failed mute write after saved 12/15 purges stale 12/15 so restart cannot restore 9/15
            var coord = new com.excent.audioenhancer.usb.UsbDacVolumeCoordinator(dir.toFile(), true, true, () -> 500L);
            check(coord.recordCommittedVolume(a, CommitSource.EXPLICIT_SLIDER, coord.epoch(), 12, 15, false, null),
                    "initial 12/15 save succeeds");
            java.nio.file.Path blocker = dir.resolve(UsbDacVolumeStore.FILENAME + ".tmp");
            java.nio.file.Files.createDirectory(blocker);
            boolean[] sawError = {false};
            boolean muteSaved = coord.recordCommittedVolume(
                    a, CommitSource.EXPLICIT_SLIDER, coord.epoch(), 0, 15, true, e -> sawError[0] = true);
            check(!muteSaved && sawError[0], "blocked temp file causes mute save to fail cleanly");
            var restarted = new com.excent.audioenhancer.usb.UsbDacVolumeCoordinator(dir.toFile(), true, true, () -> 600L);
            check(coord.rememberedCount() == 0 && restarted.rememberedCount() == 0
                            && restarted.resolveInitialLevel(a, 15, true, false).level() == 1,
                    "failed mute write fail-safe purges stale 12/15 so restart starts at 1/15 instead of 9/15");
            java.nio.file.Files.deleteIfExists(blocker);

            // Issue #7b: failed clearAll keeps in-memory count accurate so UI Clear button stays enabled for retry
            check(restarted.recordCommittedVolume(a, CommitSource.EXPLICIT_SLIDER, restarted.epoch(), 10, 15, false, null),
                    "save 10/15 before clear failure check");
            // Replace properties file with a non-empty directory to make deleteIfExists fail deterministically
            java.nio.file.Path storeFile = dir.resolve(UsbDacVolumeStore.FILENAME);
            byte[] savedBytes = java.nio.file.Files.readAllBytes(storeFile);
            java.nio.file.Files.delete(storeFile);
            java.nio.file.Files.createDirectory(storeFile);
            java.nio.file.Path inner = storeFile.resolve("lock");
            java.nio.file.Files.writeString(inner, "x");
            // Load a coordinator with memory holding 1 entry when store.clear() throws DirectoryNotEmptyException
            var failCoord = new com.excent.audioenhancer.usb.UsbDacVolumeCoordinator(dir.toFile(), true, true, () -> 700L);
            java.nio.file.Files.delete(inner);
            java.nio.file.Files.delete(storeFile);
            java.nio.file.Files.write(storeFile, savedBytes);
            failCoord = new com.excent.audioenhancer.usb.UsbDacVolumeCoordinator(dir.toFile(), true, true, () -> 700L);
            check(failCoord.rememberedCount() == 1, "loaded 1 entry from disk");
            // Now swap storeFile with non-empty dir so clear() fails; verify memory count matches disk state on reload
            java.nio.file.Files.delete(storeFile);
            java.nio.file.Files.createDirectory(storeFile);
            java.nio.file.Files.writeString(inner, "x");
            boolean[] clearErr = {false};
            int cleared = failCoord.clearAll(e -> clearErr[0] = true);
            check(cleared == -1 && clearErr[0], "clearAll reports -1 on disk delete failure");
            java.nio.file.Files.delete(inner);
            java.nio.file.Files.delete(storeFile);

            // Also verify when file STILL exists on disk (e.g. read-only / locked) clearAll failure retains memory count!
            // Simulate via a store where main file is still readable after a synthetic failure on a custom dir:
            java.nio.file.Files.write(storeFile, savedBytes);
            var intact = new com.excent.audioenhancer.usb.UsbDacVolumeCoordinator(dir.toFile(), true, true, () -> 800L);
            check(intact.rememberedCount() == 1, "intact coordinator has 1 entry");
            // Simulate failed raising write on existing 10/15: memory stays at 10/15 (never diverges from disk)
            java.nio.file.Files.createDirectory(blocker);
            boolean raiseSaved = intact.recordCommittedVolume(
                    a, CommitSource.EXPLICIT_SLIDER, intact.epoch(), 14, 15, false, null);
            check(!raiseSaved && intact.rememberedCount() == 1
                            && intact.resolveInitialLevel(a, 15, true, false).level() == 9,
                    "failed higher save rolls back cleanly to existing on-disk 10/15");
            java.nio.file.Files.deleteIfExists(blocker);
            check(intact.clearAll(null) == 1 && intact.rememberedCount() == 0, "retry clear succeeds cleanly");

            // Issue #2: A fails mute write while B is already muted -> B MUST NOT be wiped on disk or restart!
            var multi = new com.excent.audioenhancer.usb.UsbDacVolumeCoordinator(dir.toFile(), true, true, () -> 900L);
            check(multi.recordCommittedVolume(a, CommitSource.EXPLICIT_SLIDER, multi.epoch(), 12, 15, false, null)
                            && multi.recordCommittedVolume(b, CommitSource.EXPLICIT_SLIDER, multi.epoch(), 0, 15, true, null),
                    "save A=12/15 and B=muted");
            java.nio.file.Files.createDirectory(blocker);
            boolean aMuteFailed = !multi.recordCommittedVolume(a, CommitSource.EXPLICIT_SLIDER, multi.epoch(), 0, 15, true, null);
            check(aMuteFailed && java.nio.file.Files.exists(storeFile),
                    "Issue #2: failed mute save for A must not delete shared store containing B");
            check(multi.resolveInitialLevel(a, 15, true, false).level() == 1
                            && multi.resolveInitialLevel(b, 15, true, false).level() == 0
                            && multi.resolveInitialLevel(b, 15, true, false).restoredMuted(),
                    "Issue #2: in-memory A blocked at 1/15 while B stays muted 0/15");
            var restartAfterAOnly = new com.excent.audioenhancer.usb.UsbDacVolumeCoordinator(dir.toFile(), true, true, () -> 950L);
            check(restartAfterAOnly.resolveInitialLevel(b, 15, true, false).level() == 0
                            && restartAfterAOnly.resolveInitialLevel(b, 15, true, false).restoredMuted(),
                    "Issue #2: restart preserves B's muted 0/15 record untouched");

            // Issue #3: Storage recovers after A's failed write/delete; B saves 5/15 -> tombstoned A is stripped!
            java.nio.file.Files.deleteIfExists(blocker);
            check(multi.recordCommittedVolume(b, CommitSource.EXPLICIT_SLIDER, multi.epoch(), 5, 15, false, null),
                    "Issue #3: B saves 5/15 after storage recovers");
            var restartAfterB = new com.excent.audioenhancer.usb.UsbDacVolumeCoordinator(dir.toFile(), true, true, () -> 1000L);
            check(restartAfterB.resolveInitialLevel(a, 15, true, false).level() == 1
                            && restartAfterB.resolveInitialLevel(b, 15, true, false).level() == 5,
                    "Issue #3: after restart tombstoned A stays 1/15 (never 9/15) while B restores 5/15");

            // Issue #7 (new #4): Startup read failure -> file recovers -> B saves 5/15 -> A's mute preserved!
            check(restartAfterB.clearAll(null) >= 0, "clean store for startup read-failure test");
            check(restartAfterB.recordCommittedVolume(a, CommitSource.EXPLICIT_SLIDER, restartAfterB.epoch(), 0, 15, true, null),
                    "persist A=muted on disk");
            byte[] aMutedBytes = java.nio.file.Files.readAllBytes(storeFile);
            java.nio.file.Files.delete(storeFile);
            java.nio.file.Files.createDirectory(storeFile); // Makes loadResult() return LoadStatus.FAILED
            var badStart = new com.excent.audioenhancer.usb.UsbDacVolumeCoordinator(dir.toFile(), true, true, () -> 1100L);
            // While still unreadable, saving B must fail instead of overwriting!
            boolean[] unreadableErr = {false};
            check(!badStart.recordCommittedVolume(b, CommitSource.EXPLICIT_SLIDER, badStart.epoch(), 5, 15, false,
                            e -> unreadableErr[0] = true) && unreadableErr[0],
                    "Issue #7: saving B while store is unreadable refuses blind overwrite");
            // Now disk recovers with A=muted intact
            java.nio.file.Files.delete(storeFile);
            java.nio.file.Files.write(storeFile, aMutedBytes);
            check(badStart.recordCommittedVolume(b, CommitSource.EXPLICIT_SLIDER, badStart.epoch(), 5, 15, false, null),
                    "Issue #7: once readable, saving B merges existing A=muted instead of wiping it");
            var restartAfterRecovery = new com.excent.audioenhancer.usb.UsbDacVolumeCoordinator(dir.toFile(), true, true, () -> 1200L);
            check(restartAfterRecovery.resolveInitialLevel(a, 15, true, false).level() == 0
                            && restartAfterRecovery.resolveInitialLevel(a, 15, true, false).restoredMuted()
                            && restartAfterRecovery.resolveInitialLevel(b, 15, true, false).level() == 5,
                    "Issue #7: after restart A's mute is preserved alongside B=5/15");

            // Review P2-4: Unreadable store during cold start -> manual non-zero low (2/15) must block
            // restoring louder disk record (12/15 -> 9/15), preserve lower/muted disk values, handle
            // cross-scale, multi-device, clearAll, rememberEnabled=false, and re-write failure on flush!
            check(restartAfterRecovery.clearAll(null) >= 0, "P2-4: clean store");
            DacIdentity c = DacIdentity.of(0x5555, 0x6666, "SN-C", "Vendor", "DAC C");
            DacIdentity d = DacIdentity.of(0x7777, 0x8888, "SN-D", "Vendor", "DAC D");
            check(restartAfterRecovery.recordCommittedVolume(a, CommitSource.EXPLICIT_SLIDER, restartAfterRecovery.epoch(), 12, 15, false, null)
                            && restartAfterRecovery.recordCommittedVolume(b, CommitSource.EXPLICIT_SLIDER, restartAfterRecovery.epoch(), 1, 15, false, null)
                            && restartAfterRecovery.recordCommittedVolume(c, CommitSource.EXPLICIT_SLIDER, restartAfterRecovery.epoch(), 0, 15, true, null)
                            && restartAfterRecovery.recordCommittedVolume(d, CommitSource.EXPLICIT_SLIDER, restartAfterRecovery.epoch(), 10, 15, false, null),
                    "P2-4: seed A=12/15, B=1/15, C=muted, D=10/15");
            byte[] p24Bytes = java.nio.file.Files.readAllBytes(storeFile);
            java.nio.file.Files.delete(storeFile);
            java.nio.file.Files.createDirectory(storeFile); // Unreadable!
            var coldP24 = new com.excent.audioenhancer.usb.UsbDacVolumeCoordinator(dir.toFile(), true, true, () -> 1300L);
            check(!coldP24.recordCommittedVolume(a, CommitSource.EXPLICIT_SLIDER, coldP24.epoch(), 2, 15, false, null),
                    "P2-4: A=2/15 fails during unreadable store");
            check(!coldP24.recordCommittedVolume(b, CommitSource.EXPLICIT_SLIDER, coldP24.epoch(), 5, 15, false, null),
                    "P2-4: B=5/15 fails during unreadable store (disk actually has lower 1/15)");
            check(!coldP24.recordCommittedVolume(c, CommitSource.EXPLICIT_SLIDER, coldP24.epoch(), 3, 15, false, null),
                    "P2-4: C=3/15 fails during unreadable store (disk actually has muted 0/15)");
            // Recover disk readable, BUT block temp file so flush re-write ALSO fails!
            java.nio.file.Files.delete(storeFile);
            java.nio.file.Files.write(storeFile, p24Bytes);
            java.nio.file.Files.createDirectory(blocker);
            check(coldP24.resolveInitialLevel(a, 15, true, false).level() == 1,
                    "P2-4: A blocked at 1/15 (never 9/15) even when flush re-write fails");
            check(coldP24.resolveInitialLevel(b, 15, true, false).level() == 1
                            && coldP24.resolveInitialLevel(b, 15, true, false).restoredFromMemory(),
                    "P2-4: lower disk B=1/15 preserved");
            check(coldP24.resolveInitialLevel(c, 15, true, false).level() == 0
                            && coldP24.resolveInitialLevel(c, 15, true, false).restoredMuted(),
                    "P2-4: muted disk C=0/15 preserved");
            check(coldP24.resolveInitialLevel(d, 15, true, false).level() == 9,
                    "P2-4: unrelated D=10/15 (capped 9/15) untouched");
            // Unblock flush -> next resolve flushes stale A from disk permanently!
            java.nio.file.Files.deleteIfExists(blocker);
            check(coldP24.resolveInitialLevel(a, 15, true, false).level() == 1,
                    "P2-4: flush succeeds and A stays 1/15");
            var afterFlushRestart = new com.excent.audioenhancer.usb.UsbDacVolumeCoordinator(dir.toFile(), true, true, () -> 1400L);
            check(afterFlushRestart.resolveInitialLevel(a, 15, true, false).level() == 1
                            && afterFlushRestart.resolveInitialLevel(b, 15, true, false).level() == 1
                            && afterFlushRestart.resolveInitialLevel(c, 15, true, false).restoredMuted()
                            && afterFlushRestart.resolveInitialLevel(d, 15, true, false).level() == 9,
                    "P2-4: after restart stale A=12/15 is gone while B, C, D remain intact");
            // Cross-scale check: disk has A=12/15 (0.80), unreadable outage sets A=3/25 (0.12) -> blocked on 25-step scale!
            java.nio.file.Files.write(storeFile, p24Bytes);
            java.nio.file.Files.delete(storeFile);
            java.nio.file.Files.createDirectory(storeFile);
            var crossP24 = new com.excent.audioenhancer.usb.UsbDacVolumeCoordinator(dir.toFile(), true, true, () -> 1500L);
            check(!crossP24.recordCommittedVolume(a, CommitSource.EXPLICIT_SLIDER, crossP24.epoch(), 3, 25, false, null),
                    "P2-4 cross-scale: A=3/25 fails during outage");
            java.nio.file.Files.delete(storeFile);
            java.nio.file.Files.write(storeFile, p24Bytes);
            check(crossP24.resolveInitialLevel(a, 25, true, false).level() == 1,
                    "P2-4 cross-scale: normalized 3/25 < 12/15 blocks restoring 15/25");
            // Disable rememberEnabled -> returns 1/15; clearAll -> clears everything cleanly
            crossP24.updatePolicy(false, true);
            check(crossP24.resolveInitialLevel(d, 15, true, false).level() == 1,
                    "P2-4: rememberEnabled=false never restores");
            crossP24.updatePolicy(true, true);
            check(crossP24.clearAll(null) >= 0 && crossP24.rememberedCount() == 0,
                    "P2-4: clearAll cleans store");

            // U1: serial-less DAC with missing/blank/placeholder manufacturer or product must NOT alias!
            check(DacIdentity.of(0x1234, 0x5678, null, null, null) == null
                            && DacIdentity.of(0x1234, 0x5678, null, "Acme", null) == null
                            && DacIdentity.of(0x1234, 0x5678, null, null, "DAC") == null
                            && DacIdentity.of(0x1234, 0x5678, null, "unknown", "DAC") == null
                            && DacIdentity.of(0x1234, 0x5678, null, "Acme", "N/A") == null,
                    "U1: incomplete or placeholder serial-less descriptors return null DacIdentity");
            // Legacy ambiguous id2:: / half-empty id2 records already on disk are quarantined on decode!
            var ambigProps = new java.util.Properties();
            ambigProps.setProperty("version", "1");
            ambigProps.setProperty("count", "4");
            ambigProps.setProperty("dac.0.key", "id2:1234:5678::");
            ambigProps.setProperty("dac.0.value", "12"); ambigProps.setProperty("dac.0.max", "15"); ambigProps.setProperty("dac.0.muted", "false");
            ambigProps.setProperty("dac.1.key", "id2:1234:5678:Acme:");
            ambigProps.setProperty("dac.1.value", "12"); ambigProps.setProperty("dac.1.max", "15"); ambigProps.setProperty("dac.1.muted", "false");
            ambigProps.setProperty("dac.2.key", "id2:1234:5678:unknown:DAC");
            ambigProps.setProperty("dac.2.value", "12"); ambigProps.setProperty("dac.2.max", "15"); ambigProps.setProperty("dac.2.muted", "false");
            ambigProps.setProperty("dac.3.key", a.storageKey());
            ambigProps.setProperty("dac.3.value", "7"); ambigProps.setProperty("dac.3.max", "15"); ambigProps.setProperty("dac.3.muted", "false");
            var ambigOut = new java.io.ByteArrayOutputStream();
            ambigProps.store(ambigOut, null);
            var ambigDecoded = UsbDacVolumeStore.decode(ambigOut.toByteArray());
            check(ambigDecoded.size() == 1 && ambigDecoded.containsKey(a.storageKey()),
                    "U1: ambiguous/incomplete id2 keys on disk are rejected while valid sn key survives");

            // U4: loadResult() distinguishes MISSING (NoSuchFileException only) from FAILED (dir/empty/unknown version)
            check(store.loadResult().status() == com.excent.audioenhancer.usb.model.UsbDacVolumeSyncStateMachine.LoadStatus.MISSING,
                    "U4: genuinely absent store file reports MISSING");
            java.nio.file.Files.write(storeFile, new byte[0]);
            check(store.loadResult().status() == com.excent.audioenhancer.usb.model.UsbDacVolumeSyncStateMachine.LoadStatus.FAILED,
                    "U4: empty/truncated store file reports FAILED");
            java.nio.file.Files.writeString(storeFile, "version=2\ncount=1\n");
            check(store.loadResult().status() == com.excent.audioenhancer.usb.model.UsbDacVolumeSyncStateMachine.LoadStatus.FAILED,
                    "U4: unknown store format version reports FAILED so older plugin refuses overwrite");
            java.nio.file.Files.deleteIfExists(storeFile);

            UsbDacVolumeStore nullStore = new UsbDacVolumeStore(null);
            nullStore.save(mem.snapshot());
            check(nullStore.load().isEmpty() && nullStore.clear() == 0, "null directory store is safe no-op");
        } finally {
            java.nio.file.Files.deleteIfExists(dir.resolve(UsbDacVolumeStore.FILENAME));
            java.nio.file.Files.deleteIfExists(dir.resolve(UsbDacVolumeStore.FILENAME + ".tmp"));
            java.nio.file.Files.deleteIfExists(dir);
        }
    }

    private static void checkSignalPathPolicy() {
        // 1. Same-format integer copy vs. lossless integer container widening + UAC2 GET_CUR vs UAC1 fixed descriptor
        InputFacts live16 = new InputFacts(
                true, true, true, false, false, false, false, null,
                true, true, true, "CX31993 DAC", false, null, false, null, 0, false, false,
                true, false, true, true, true, true, false, false,
                44100, 2, UsbSignalPathPolicy.PCM_16BIT,
                44100, 16, 2, 2, "active_alt_get_cur_verified",
                true, false, true, true, false, 8, 1f, 1f, 0, 120, 120);
        SignalPathSnapshot exact16 = UsbSignalPathPolicy.evaluate(live16);
        var interrupted = UsbSignalPathPolicy.evaluatePresentation(live16, false, true);
        check(interrupted.signalPath().liveTransfer() && !interrupted.signalPath().bitExactSegment()
                && interrupted.signalPath().processingLine().contains("丢帧")
                && !interrupted.message().contains("USB 段逐比特"), "first missing frame breaks exactness");
        check(exact16.stage() == Stage.TRANSFERRING && exact16.liveTransfer() && exact16.bitExactSegment(),
                "SignalPath 1a: 44.1/16 same-format integer exact");
        check(exact16.headerBadge().equals("已在传输 · 44.1 kHz")
                        && exact16.inputPcmLine().contains("宿主 AudioTrack")
                        && exact16.dacNegotiationLine().contains("UAC 2（GET_CUR 已核实）")
                        && exact16.processingLine().contains("USB 段整数直通")
                        && exact16.processingLine().contains("接管前未核实"),
                "SignalPath 1a wording: " + exact16);

        SignalPathSnapshot widened24 = UsbSignalPathPolicy.evaluate(new InputFacts(
                true, true, true, false, false, false, false, null,
                true, true, true, "FiiO KA13", false, null, false, null, 0, false, false,
                true, false, true, true, true, true, false, false,
                96000, 2, UsbSignalPathPolicy.PCM_24BIT_PACKED,
                96000, 24, 4, 2, "active_alt_get_cur_verified",
                true, false, true, true, false, 8, 1f, 1f, 0, 120, 120));
        check(widened24.bitExactSegment()
                        && widened24.dacNegotiationLine().contains("24 位有效 / 32 位容器")
                        && widened24.processingLine().contains("样本值保留，容器改变（24 位 → 32 位容器）")
                        && !widened24.processingLine().contains("逐字节一样"),
                "SignalPath 1b: lossless integer container widening distinguished from byte-identical copy");

        SignalPathSnapshot uac1Fixed = UsbSignalPathPolicy.evaluate(new InputFacts(
                true, true, true, false, false, false, false, null,
                true, true, true, "UAC1 Dongle", false, null, false, null, 0, false, false,
                true, false, true, true, true, true, false, false,
                48000, 2, UsbSignalPathPolicy.PCM_16BIT,
                48000, 16, 2, 1, "fixed_descriptor_no_control",
                true, false, true, true, false, 8, 1f, 1f, 0, 120, 120));
        check(uac1Fixed.dacNegotiationLine().contains("UAC 1（固定描述符档位）")
                        && !uac1Fixed.dacNegotiationLine().contains("GET_CUR")
                        && !uac1Fixed.dacNegotiationLine().contains("设备回读"),
                "SignalPath 1c: UAC1 fixed descriptor never mislabeled as clock readback");

        // 2. Float -> integer at same sample rate must NEVER light bitExactSegment
        SignalPathSnapshot floatStream = UsbSignalPathPolicy.evaluate(new InputFacts(
                true, true, true, false, false, false, false, null,
                true, true, true, "CX31993 DAC", false, null, false, null, 0, false, false,
                true, false, true, true, true, true, false, false,
                96000, 2, UsbSignalPathPolicy.PCM_FLOAT,
                96000, 24, 4, 2, "active_alt_get_cur_verified",
                false, true, true, true, false, 8, 1f, 1f, 0, 120, 120));
        check(floatStream.liveTransfer() && !floatStream.bitExactSegment()
                        && floatStream.inputPcmLine().contains("Float（宿主 AudioTrack）")
                        && floatStream.processingLine().contains("Float → 整数，USB 段非逐比特"),
                "SignalPath 2: Float -> int never claims bit-exact");

        // 3. Volume paths & historical processing preservation
        SignalPathSnapshot swAtten = UsbSignalPathPolicy.evaluate(new InputFacts(
                true, true, true, false, false, false, false, null,
                true, true, true, "DAC", false, null, false, null, 0, false, false,
                true, false, true, true, true, true, false, false,
                48000, 2, UsbSignalPathPolicy.PCM_16BIT,
                48000, 16, 2, 2, "active_alt_get_cur_verified",
                false, true, false, true, false, 8, 0.5f, 1f, 0, 120, 120));
        check(!swAtten.bitExactSegment() && swAtten.volumePathLine().equals("软件音量（已衰减）"),
                "SignalPath 3a: software attenuation marked non-exact");

        SignalPathSnapshot swUnityAfterHist = UsbSignalPathPolicy.evaluate(new InputFacts(
                true, true, true, false, false, false, false, null,
                true, true, true, "DAC", false, null, false, null, 0, false, false,
                true, false, true, true, true, true, false, false,
                48000, 2, UsbSignalPathPolicy.PCM_16BIT,
                48000, 16, 2, 2, "active_alt_get_cur_verified",
                true, true, false, true, false, 15, 1f, 1f, 0, 120, 120));
        check(!swUnityAfterHist.bitExactSegment()
                        && swUnityAfterHist.volumePathLine().equals("软件音量（100%，未衰减）")
                        && swUnityAfterHist.processingLine().contains("本会话曾有数字处理"),
                "SignalPath 3b: returning to 100% does not erase prior session digital processing");

        SignalPathSnapshot hwPlusSw = UsbSignalPathPolicy.evaluate(new InputFacts(
                true, true, true, false, false, false, false, null,
                true, true, true, "DAC", false, null, false, null, 0, false, false,
                true, false, true, true, true, true, false, false,
                48000, 2, UsbSignalPathPolicy.PCM_16BIT,
                48000, 16, 2, 2, "active_alt_get_cur_verified",
                false, true, true, true, false, 2, 0.7f, 0.8f, 3, 2500, 120));
        check(!hwPlusSw.bitExactSegment()
                        && hwPlusSw.volumePathLine().contains("硬件音量 + 软件衰减")
                        && hwPlusSw.volumePathLine().contains("含宿主音轨衰减")
                        && hwPlusSw.transportLine().contains("本会话欠载 3 次")
                        && hwPlusSw.transportLine().contains("后台缓冲目标 2500 ms"),
                "SignalPath 3c: hybrid hardware+software+track attenuation + underrun/buffer target");

        SignalPathSnapshot spatial = UsbSignalPathPolicy.evaluate(new InputFacts(
                true, true, true, false, false, false, false, null,
                true, true, true, "DAC", false, null, true, null, 0, false, false,
                true, false, true, true, true, true, false, false,
                48000, 2, UsbSignalPathPolicy.PCM_16BIT,
                48000, 16, 2, 2, "active_alt_get_cur_verified",
                true, false, true, true, false, 10, 1f, 1f, 0, 120, 120));
        check(!spatial.bitExactSegment() && spatial.processingLine().contains("SpatialEnhancer 空间渲染 PCM"),
                "SignalPath 3d: spatial rendering never claims bit-exact");

        SignalPathSnapshot intConvertNoAtten = UsbSignalPathPolicy.evaluate(new InputFacts(
                true, true, true, false, false, false, false, null,
                true, true, true, "DAC", false, null, false, null, 0, false, false,
                true, false, true, true, true, true, false, false,
                48000, 2, UsbSignalPathPolicy.PCM_32BIT,
                48000, 24, 3, 2, "active_alt_get_cur_verified",
                false, true, true, true, false, 10, 1f, 1f, 0, 120, 120));
        check(!intConvertNoAtten.bitExactSegment()
                        && intConvertNoAtten.processingLine().contains("整数格式转换")
                        && !intConvertNoAtten.processingLine().contains("数字增益衰减"),
                "SignalPath 3e: non-attenuated integer narrowing does not falsely blame digital gain attenuation");

        // 4. 176.4 kHz explicit range rejection vs. unknown negotiation failure vs. post-open runtime stop
        SignalPathSnapshot rejected176 = UsbSignalPathPolicy.evaluate(InputFacts.nonLive(
                true, true, true, false, false, false, false, null,
                true, true, true, "CX31993", false, null,
                "DAC 候选时钟不支持 176400 Hz（上报范围不含此档），等待确认系统 USB 路由", 176400, true, true));
        check(rejected176.stage() == Stage.FALLBACK
                        && rejected176.headerBadge().equals("未启用 · 等待确认系统 USB 路由")
                        && rejected176.inputPcmLine().contains("176.4 kHz")
                        && rejected176.dacNegotiationLine().equals(UsbSignalPathPolicy.UNCONFIRMED)
                        && rejected176.detailNote().contains("上报范围不含此档"),
                "SignalPath 4a: 176.4 kHz rejected shows request/evidence and leaves DAC output unconfirmed");

        SignalPathSnapshot unknownFail = UsbSignalPathPolicy.evaluate(InputFacts.nonLive(
                true, true, true, false, false, false, false, null,
                true, true, true, "CX31993", false, null,
                "USB 独占未能确认 DAC 的 176400 Hz 格式", 176400, false, true));
        check(unknownFail.stage() == Stage.FALLBACK
                        && unknownFail.headerBadge().equals("格式协商未通过")
                        && !unknownFail.headerBadge().equals(rejected176.headerBadge())
                        && unknownFail.dacNegotiationLine().equals(UsbSignalPathPolicy.UNCONFIRMED),
                "SignalPath 4b: unverified negotiation failure distinguished from waiting-for-system-USB fallback");

        SignalPathSnapshot runtimeStop = UsbSignalPathPolicy.evaluate(InputFacts.nonLive(
                true, true, true, false, false, false, false, null,
                true, true, true, "CX31993", false, null,
                "USB 写入或增益控制失败，已停止", 96000, false, false));
        check(runtimeStop.stage() == Stage.FALLBACK
                        && runtimeStop.headerBadge().equals("输出已停止")
                        && runtimeStop.inputPcmLine().equals(UsbSignalPathPolicy.UNCONFIRMED)
                        && runtimeStop.dacNegotiationLine().equals(UsbSignalPathPolicy.UNCONFIRMED)
                        && runtimeStop.detailNote().contains("USB 写入或增益控制失败"),
                "SignalPath 4c: post-open runtime stop never mislabeled as format negotiation failure");

        // 5. Pause / unplug / route handoff never carry stale state; case-insensitive privacy redaction; Status.equals coalescing
        SignalPathSnapshot handoff = UsbSignalPathPolicy.withRouteNotice(exact16, "正在等待原 USB 独占会话结束", false);
        check(handoff.stage() == Stage.HANDOFF && !handoff.liveTransfer() && !handoff.bitExactSegment()
                        && handoff.dacNegotiationLine().equals(UsbSignalPathPolicy.UNCONFIRMED)
                        && handoff.inputPcmLine().equals(UsbSignalPathPolicy.UNCONFIRMED),
                "SignalPath 5a: route handoff override clears stale live stream data");

        var presRedacted = UsbSignalPathPolicy.evaluatePresentation(InputFacts.nonLive(
                true, true, true, false, false, false, false, null,
                true, true, true, "CX31993 /DEV/BUS/USB/001/042 Serial=ABC123", false, null,
                null, 0, false, false), false);
        SignalPathSnapshot redacted = presRedacted.signalPath();
        check(!redacted.deviceLine().toLowerCase(java.util.Locale.ROOT).contains("/dev/bus/usb/")
                        && !redacted.deviceLine().toLowerCase(java.util.Locale.ROOT).contains("serial=")
                        && !presRedacted.message().toLowerCase(java.util.Locale.ROOT).contains("/dev/bus/usb/")
                        && !presRedacted.message().toLowerCase(java.util.Locale.ROOT).contains("serial="),
                "SignalPath 5b: bus path and serial stripped case-insensitively from snapshot and status message");

        check(UsbSignalPathPolicy.hookFailedSnapshot().stage() == Stage.HOOK_FAILED
                        && UsbSignalPathPolicy.hookFailedSnapshot().headerBadge().equals("监听未启用"),
                "SignalPath 5c: hookFailedSnapshot produces truthful HOOK_FAILED badge");

        var stA = new UsbOutput.Status(true, "same", null, true, exact16);
        var stB = new UsbOutput.Status(true, "same", null, true, floatStream);
        check(!stA.equals(stB) && stA.equals(new UsbOutput.Status(true, "same", null, true, exact16)),
                "SignalPath 5d: UsbOutput.Status equality tracks SignalPathSnapshot changes");
    }
}
