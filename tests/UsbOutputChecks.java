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
        check(view.following && view.verified && view.value == 1 && view.max == 15
                        && media.value == 1 && media.writes == 1,
                "new exact writable DAC starts at first nonzero step, not stale 13/15");
        check(view.matches(volume.update(media, null, 0, () -> true)) && media.writes == 1,
                "startup sync echo/poll never writes or raises");
        var first = view;
        media.value = 2;
        view = volume.update(media, null, 0, () -> true,
                new UsbVolume.Step(first, 1, 2, time.get()));
        check(view.value == 2 && view.verified && media.writes == 1, "stable key +1 restores exact linked level");
        time.addAndGet(50_000_000L);
        media.value = 3;
        var suppressed = new UsbVolume.Step(view, 2, 3, time.get());
        view = volume.update(media, null, 0, () -> true, suppressed);
        check(view.value == 2, "rate limit cannot stack fast untrusted increases");
        time.addAndGet(150_000_000L);
        view = volume.update(media, null, 0, () -> true, suppressed);
        check(view.value == 2, "duplicate step debt is not replayed");
        media.value = 4;
        view = volume.update(media, null, 0, () -> true,
                new UsbVolume.Step(view, 3, 4, time.get()));
        check(view.value == 3 && !view.verified && media.writes == 1,
                "fresh next key adds one local step, never snaps to skipped absolute index");
        for (int i = 5; i <= 7; i++) {
            time.addAndGet(120_000_000L);
            media.value = i;
            int prior = view.value;
            view = volume.update(media, null, 0, () -> true,
                    new UsbVolume.Step(view, i - 1, i, time.get()));
            check(view.value == prior + 1 && media.writes == 1, "normal continuous keys each step once");
        }
        int chosen = view.value;
        media.value = 15;
        view = volume.update(media, null, 0, () -> true,
                new UsbVolume.Step(view, 7, 15, time.get()));
        check(view.value == chosen, "raw 7→15 jump never authorizes absolute gain");
        time.addAndGet(200_000_000L);
        view = volume.update(media, null, 0, () -> true,
                new UsbVolume.Step(view, 7, 15, time.get()));
        check(view.value == chosen, "repeating a numeric jump cannot amplify");
        media.value = 14;
        view = volume.update(media, null, 0, () -> true);
        check(view.value == chosen - 1, "passive downward change applies immediately");
        media.value = 15;
        view = volume.update(media, null, 0, () -> true);
        check(view.value == chosen - 1, "passive read cannot raise at all");
        view = volume.update(media, view, 9, () -> true);
        check(view.value == 9 && view.verified && media.value == 9 && media.writes == 2,
                "explicit exact USB slider sets actual index once");
        int oldWrites = media.writes;
        var previousTrack = view;
        volume.beginTrack(10);
        view = volume.update(media, previousTrack, 15, () -> true);
        check(view.value == 9 && media.writes == oldWrites && view.token != previousTrack.token,
                "same actual output lease retains level across tracks/seek and rejects old slider token");
        check(volume.update(media, null, 0, () -> true).matches(view), "ordinary pause/resume poll does not reset");
        media.mute = true;
        view = volume.update(media, null, 0, () -> true);
        check(view.muted && view.ratio() == 0, "system mute with nonzero index wins");
        volume.beginTrack(10);
        view = volume.update(media, null, 0, () -> true);
        check(view.muted, "same connection next track retains mute");
        media.mute = false;
        view = volume.update(media, null, 0, () -> true);
        check(view.muted, "unmute read alone is not an authorization to increase");
        view = volume.update(media, view, 4, () -> true);
        check(view.verified && view.value == 4 && media.writes == oldWrites + 1,
                "explicit unmute confirmed by same USB route");
        var retiredView = view;
        volume.beginTrack(11);
        view = volume.update(media, retiredView, 15, () -> true);
        check(view.value == 1 && view.token != retiredView.token && media.value == 1,
                "true new direct lease starts at first step and rejects retired gesture");
        check(volume.update(media, view, 12, () -> false) == null, "retired physical owner cannot update");
        boolean[] live = {true};
        int beforeDetachWrites = media.writes;
        media.onRead = () -> live[0] = false;
        check(volume.update(media, view, 12, () -> live[0]) == null && media.writes == beforeDetachWrites,
                "detach during read cancels explicit gesture before write");
        media.onRead = () -> {};

        // Preserve original same-ID/path-replaced and delayed 3→15 failure conditions.
        view = volume.update(media, null, 0, () -> true);
        view = volume.update(media, view, 3, () -> true);
        var aView = view;
        media.route++; media.value = 3;
        view = volume.update(media, null, 0, () -> true);
        check(view.value <= 1 && view.token != aView.token, "new media route resets before authorizing keys");
        media.value = 15;
        time.addAndGet(200_000_000L);
        view = volume.update(media, null, 0, () -> true,
                new UsbVolume.Step(view, 3, 15, time.get()));
        check(view.value <= 1, "late A 3→15 numeric broadcast delivered on B never raises B");
        check(volume.update(media, aView, 15, () -> true).value <= 1, "old route explicit gesture refused");
        check(volume.update(media, null, 0, () -> true).value <= 1, "fixed high saved B volume cannot bypass step limit");
        media.value = 11;
        view = volume.update(media, null, 0, () -> true);
        check(view.muted, "relative system drop to below local first step mutes");
        media.value = 12;
        time.addAndGet(200_000_000L);
        view = volume.update(media, null, 0, () -> true,
                new UsbVolume.Step(view, 11, 12, time.get() - 500_000_000L));
        check(view.muted, "expired one-step receipt may not increase");
        media.value = 13;
        view = volume.update(media, null, 0, () -> true,
                new UsbVolume.Step(view, 12, 13, time.get() + 1));
        check(view.muted, "future/invalid step timestamp not accepted");

        // Stable observed non-USB route is a relative controller only. Do not
        // alter an unrelated speaker/other media volume when DAC is selected.
        media = new MediaVolume();
        media.writable = false; media.value = 13;
        volume = new UsbVolume(time::get);
        view = volume.update(media, null, 0, () -> true);
        check(view.following && !view.verified && view.value == 1 && media.writes == 0 && media.value == 13,
                "relative mode starts one step without modifying unrelated speaker");
        media.value = 14; time.addAndGet(200_000_000L);
        view = volume.update(media, null, 0, () -> true, new UsbVolume.Step(view, 13, 14, time.get()));
        check(view.value == 2 && media.value == 14 && media.writes == 0, "relative key moves actual USB by one");
        media.value = 13;
        view = volume.update(media, null, 0, () -> true, new UsbVolume.Step(view, 14, 13, time.get()));
        check(view.value == 1, "relative decrease subtracts one, not speaker absolute level");
        view = volume.update(media, view, 7, () -> true);
        check(view.value == 7 && media.writes == 0 && media.value == 13,
                "explicit relative DAC slider never writes speaker");
        media.mute = true;
        view = volume.update(media, null, 0, () -> true);
        check(view.muted && media.writes == 0, "mute timely without writing unrelated output");
        volume.beginTrack(1);
        view = volume.update(media, null, 0, () -> true);
        check(view.muted, "a new lease still honors actual current system mute");
        media.mute = false;
        view = volume.update(media, null, 0, () -> true);
        check(view.muted, "passive unmute on the same lease cannot lift level");
        view = volume.update(media, view, 4, () -> true);
        check(view.value == 4 && media.writes == 0, "explicit USB unmute through relative slider");
        var oldLocal = view;
        media.route++;
        view = volume.update(media, oldLocal, 15, () -> true);
        check(view.value <= 1, "old local gesture cannot increase new route");

        // First step preserves current zero and fails closed on invalid/unknown source.
        for (int problem = 0; problem < 6; problem++) {
            media = new MediaVolume();
            media.value = 13;
            volume = new UsbVolume(time::get);
            if (problem == 0) media.route = 0;
            if (problem == 1) media.value = media.max;
            if (problem == 2) media.max = 0;
            if (problem == 3) media.readError = true;
            if (problem == 4) media.min = 2;
            if (problem == 5) media.value = -1;
            view = volume.update(media, null, 0, () -> true);
            check(view.ratio() <= 1f/15 && (problem == 1 ? view.verified && media.value == 1 : !view.following),
                    "invalid/unknown or high startup never inherits high setting");
            int target = problem == 1 ? 4 : 23;
            view = volume.update(media, view, target, () -> true);
            check(problem == 1 ? view.verified && view.value == 4 && media.writes == 2
                    : Math.abs(view.ratio() - .23f) < .0001f && media.writes == 0,
                    "explicit slider remains usable on unconfirmed media route");
        }
        for (int coarse : new int[]{1, 2, 4}) {
            media = new MediaVolume(); media.max = media.value = coarse;
            volume = new UsbVolume(time::get);
            view = volume.update(media, null, 0, () -> true);
            check(!view.following && view.value == 1 && view.max == 100 && media.writes == 0,
                    "coarse system scale cannot turn first nonzero into high/full gain");
        }
        media = new MediaVolume(); media.route = 0; media.value = 13;
        volume = new UsbVolume(time::get);
        view = volume.update(media, null, 0, () -> true);
        check(view.muted && !view.following && media.writes == 0,
                "unconfirmed initial media route remains quiet; no old saved gain");
        volume.observeMediaEpoch(40);
        view = volume.update(media, view, 8, () -> true);
        check(view.value == 8 && !view.muted && media.writes == 0, "current local explicit slider unlocks unknown route");
        var unknownOld = view;
        volume.observeMediaEpoch(41);
        view = volume.update(media, unknownOld, 100, () -> true);
        check(view.muted && view.token != unknownOld.token && media.writes == 0,
                "observed unknown→unknown route invalidates old local gesture and remutes");
        media.route = 1; media.writable = false;
        volume.beginTrack(37, false);
        view = volume.update(media, null, 0, () -> true);
        check(view.value == 1 && view.following,
                "new actual lease with verified unmuted route need not inherit an inferred safety-zero preference");
        media = new MediaVolume(); media.value = 13;
        volume = new UsbVolume(time::get); volume.beginTrack(12, true);
        view = volume.update(media, null, 0, () -> true);
        check(view.muted && media.writes == 0, "new exact attachment respects current committed user mute");
        view = volume.update(media, view, 1, () -> true);
        check(view.value == 1 && view.verified && media.value == 1, "explicit user action can unlock");
        media = new MediaVolume(); media.readError = true;
        volume = new UsbVolume(time::get);
        view = volume.update(media, null, 0, () -> true);
        check(view.muted && media.writes == 0, "unreadable initial mute state cannot be overridden");
        // User approved one deferred quiet→first-step initialization if the
        // original zero was only a missing-proof guard (never an actual mute).
        media = new MediaVolume(); media.route = 0; media.value = 13;
        volume = new UsbVolume(time::get);
        view = volume.update(media, null, 0, () -> true);
        check(view.muted && media.writes == 0, "initial unresolved proof awaits at zero");
        media.route = 1;
        volume.observeMediaEpoch(100);
        view = volume.update(media, null, 0, () -> true);
        check(view.value == 1 && view.verified && media.value == 1 && media.writes == 1,
                "first verified unmuted snapshot spends deferred first-step once, not old 13/15");
        media.value = 13;
        view = volume.update(media, null, 0, () -> true);
        check(view.value == 1 && media.writes == 1, "no second first-step write or absolute adoption");
        media.route = 0;
        volume.observeMediaEpoch(101);
        view = volume.update(media, null, 0, () -> true);
        check(view.muted, "established lease route loss is quiet");
        media.route = 1;
        volume.observeMediaEpoch(102);
        view = volume.update(media, null, 0, () -> true);
        check(view.muted && media.writes == 1, "established lease cannot spend deferred-first budget again");
        media = new MediaVolume(); media.route = 0; media.value = 13;
        volume = new UsbVolume(time::get); volume.beginTrack(13,true);
        view = volume.update(media, null, 0, () -> true);
        media.route = 1;
        view = volume.update(media, null, 0, () -> true);
        check(view.muted && media.writes == 0, "explicit committed mute cannot be mistaken for pending-first");
        media = new MediaVolume(); media.readError = true;
        volume = new UsbVolume(time::get);
        view = volume.update(media, null, 0, () -> true);
        media.readError = false; media.mute = true;
        view = volume.update(media, null, 0, () -> true);
        media.mute = false;
        view = volume.update(media, null, 0, () -> true);
        check(view.muted && media.writes == 0, "actual mute before first proof ends pending, passive unmute no auto");
        media = new MediaVolume(); media.route = 0;
        volume = new UsbVolume(time::get);
        view = volume.update(media, null, 0, () -> true);
        view = volume.update(media, view, 0, () -> true);
        media.route = 1;
        view = volume.update(media, null, 0, () -> true);
        check(view.muted && media.writes == 0, "explicit zero while unresolved ends pending-first");
        media = new MediaVolume(); media.route = 0; media.value = 13;
        volume = new UsbVolume(time::get);
        view = volume.update(media, null, 0, () -> true);
        var pendingMuteOrigin = view;
        media.route = 1;
        view = volume.update(media, pendingMuteOrigin, 0, () -> true);
        check(view.muted && view.token == pendingMuteOrigin.token && view.max == pendingMuteOrigin.max
                        && media.writes == 0,
                "current explicit zero wins concurrent first proof, preserves commit receipt");
        view = volume.update(media, null, 0, () -> true);
        check(view.muted && media.writes == 0, "subsequent route reconciliation never lifts the user zero");
        media = new MediaVolume(); media.route = 0;
        volume = new UsbVolume(time::get);
        view = volume.update(media, null, 0, () -> true);
        media.mute = true;
        check(volume.tailCeiling(media.read()) == 0, "already silent pending tail observes actual mute");
        media.mute = false; media.route = 1;
        volume.beginTrack(Long.MIN_VALUE, false);
        view = volume.update(media, null, 0, () -> true);
        check(view.muted && media.writes == 0, "actual tail mute ends pending-first in same lease");

        media = new MediaVolume(); media.route = 0;
        volume = new UsbVolume(time::get);
        view = volume.update(media, null, 0, () -> true);
        view = volume.update(media, view, 25, () -> true);
        media.route = 1;
        view = volume.update(media, null, 0, () -> true);
        check(view.value <= 1 && media.writes == 0, "explicit local unlock ends pending; later route only reconciles down");
        for (boolean refusal : new boolean[]{true, false}) {
            media = new MediaVolume();
            media.value = 1;
            volume = new UsbVolume(time::get);
            view = volume.update(media, null, 0, () -> true);
            media.refuse = refusal;
            media.swapOnWrite = !refusal;
            view = volume.update(media, view, 12, () -> true);
            check(!view.verified && view.ratio() <= 1f/15,
                    "denied write or changed route cannot covertly raise");
            volume.update(media, null, 0, () -> true);
            check(media.writes == 1, "failed exact route write not retried by background hint");
        }
        media = new MediaVolume();
        media.value = 1; volume = new UsbVolume(time::get);
        view = volume.update(media, null, 0, () -> true);
        media.ignore = true;
        view = volume.update(media, view, 11, () -> true);
        check(!view.verified && view.value == 1, "ignored readback holds established safe level");
        view = volume.update(media, view, 6, () -> true);
        check(view.value == 6 && media.writes == 1 && !view.verified,
                "subsequent explicit local choice usable after unverified write");
        media.readError = true;
        view = volume.update(media, view, 99, () -> true);
        check(view.ratio() <= .01f, "failed current route read invalidates prior slider");

        // P1-3: Delayed echo tests on UsbVolume (upward echo, downward echo, unseen 2->1 echo,
        // real key press before echo, local slider before echo, route change, explicit >60% after echo).
        // 1. Upward capped restore 8 -> 9 delayed echo + real 9 -> 10 after echo
        media = new MediaVolume();
        media.value = 8;
        media.ignore = true;
        UsbVolume echoVol = new UsbVolume(time::get,
                (m, known, muted) -> new com.excent.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.RestoreDecision(
                        9, m, false, true, false, true));
        echoVol.beginTrack(50);
        view = echoVol.update(media, null, 0, () -> true);
        check(view.value == 9 && !view.verified && media.value == 8, "P1-3 unit: restore 9 with delayed readback 8");
        time.addAndGet(200_000_000L);
        media.value = 9;
        var echoStep = new UsbVolume.Step(view, 8, 9, time.get());
        view = echoVol.update(media, null, 0, () -> true, echoStep);
        check(view.value == 9 && view.verified && !echoStep.confirmed,
                "P1-3 unit: delayed 8->9 echo absorbed baseline-only, step NOT confirmed");
        time.addAndGet(200_000_000L);
        media.value = 10;
        var realUp = new UsbVolume.Step(view, 9, 10, time.get());
        view = echoVol.update(media, null, 0, () -> true, realUp);
        check(view.value == 10 && realUp.confirmed,
                "P1-3 unit: real user 9->10 after echo exceeds 60% cap and confirms");

        // 2. Downward restore 10 -> 9 delayed echo must NOT double-subtract to 8 or confirm
        media = new MediaVolume();
        media.value = 10;
        media.ignore = true;
        echoVol.beginTrack(51);
        view = echoVol.update(media, null, 0, () -> true);
        check(view.value == 9 && !view.verified && media.value == 10, "P1-3 unit: downward restore 10->9 delayed");
        time.addAndGet(200_000_000L);
        media.value = 9;
        var downEcho = new UsbVolume.Step(view, 10, 9, time.get());
        view = echoVol.update(media, null, 0, () -> true, downEcho);
        check(view.value == 9 && view.verified && !downEcho.confirmed,
                "P1-3 unit: downward 10->9 echo does not drop DAC to 8 or confirm");
        time.addAndGet(200_000_000L);
        media.value = 8;
        var realDown = new UsbVolume.Step(view, 9, 8, time.get());
        view = echoVol.update(media, null, 0, () -> true, realDown);
        check(view.value == 8 && realDown.confirmed, "P1-3 unit: real 9->8 after downward echo attenuates & confirms");

        // 3. Unseen DAC 2 -> 1 delayed echo must NOT mute DAC to 0
        media = new MediaVolume();
        media.value = 2;
        media.ignore = true;
        UsbVolume unseenEcho = new UsbVolume(time::get);
        unseenEcho.beginTrack(52);
        view = unseenEcho.update(media, null, 0, () -> true);
        check(view.value == 1 && !view.verified, "P1-3 unit: unseen 2->1 delayed");
        time.addAndGet(200_000_000L);
        media.value = 1;
        var unseenStep = new UsbVolume.Step(view, 2, 1, time.get());
        view = unseenEcho.update(media, null, 0, () -> true, unseenStep);
        check(view.value == 1 && !view.muted && view.verified && !unseenStep.confirmed,
                "P1-3 unit: unseen 2->1 delayed echo keeps 1/15 without muting or committing");

        // 4. Real user Volume DOWN before upward echo arrives (8 -> 7) attenuates & confirms;
        //    and local slider 9 -> 2 before 8 -> 9 echo keeps 2!
        media = new MediaVolume();
        media.value = 8;
        media.ignore = true;
        echoVol.beginTrack(53);
        view = echoVol.update(media, null, 0, () -> true);
        view = echoVol.update(media, view, 2, () -> true);
        check(view.value == 2, "P1-3 unit: local slider lowered to 2 while writeSuppressed");
        time.addAndGet(200_000_000L);
        media.value = 9;
        var lateAfterSlider = new UsbVolume.Step(view, 8, 9, time.get());
        view = echoVol.update(media, null, 0, () -> true, lateAfterSlider);
        check(view.value == 2 && !lateAfterSlider.confirmed,
                "P1-3 unit: delayed 8->9 echo after local slider 2 keeps DAC at 2");
        echoVol.beginTrack(54);
        media.value = 8;
        view = echoVol.update(media, null, 0, () -> true);
        time.addAndGet(200_000_000L);
        media.value = 7;
        var downBeforeEcho = new UsbVolume.Step(view, 8, 7, time.get());
        view = echoVol.update(media, null, 0, () -> true, downBeforeEcho);
        check(view.value == 8 && downBeforeEcho.confirmed,
                "P1-3 unit: real Volume DOWN 8->7 before upward echo attenuates 9->8 and confirms");

        // Tail only decreases even if read-only route no longer permits writes.
        media = new MediaVolume();
        media.value = 1;
        volume = new UsbVolume(time::get);
        view = volume.update(media, null, 0, () -> true);
        view = volume.update(media, view, 6, () -> true);
        media.writable = false;
        media.value = 2;
        check(volume.tailCeiling(media.read()) == 2, "same physical tail route still decreases");
        volume.retainTailAttenuation(view.attenuated(2), media.read());
        check(volume.tailCeiling(media.read()) == 2, "committed tail baseline not attenuated twice");
        media.value = 8;
        check(volume.tailCeiling(media.read()) == 2, "tail ceiling cannot increase");
        media.value = 2; media.writable = true;
        volume.beginTrack(Long.MIN_VALUE, false);
        view = volume.update(media, null, 0, () -> true);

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

        // Independent USB volume mode must stay immune to unrelated Android system media-route churn.
        UsbVolume.SystemVolume indepSys = new UsbVolume.SystemVolume() {
            @Override public UsbVolume.Reading read() { return UsbVolume.Reading.independent(); }
            @Override public void write(int idx, java.util.function.BooleanSupplier cur) {
                throw new AssertionError("independent mode must never write system AudioManager");
            }
        };
        UsbVolume indepRouteVol = new UsbVolume(time::get);
        indepRouteVol.beginTrack(900L);
        indepRouteVol.observeMediaEpoch(1L);
        var indepView = indepRouteVol.update(indepSys, null, 0, () -> true);
        check(indepView.value == 1 && indepView.max == 100 && !indepView.following, "independent unseen starts at 1%");
        indepView = indepRouteVol.update(indepSys, indepView, 40, () -> true);
        check(indepView.value == 40, "independent set to 40%");
        indepRouteVol.observeMediaEpoch(2L);
        indepView = indepRouteVol.update(indepSys, indepView, 39, () -> true);
        check(indepView.value == 39, "route epoch churn does not drop independent drag to 1%");
        indepRouteVol.observeMediaEpoch(3L);
        indepView = indepRouteVol.update(indepSys, indepView, 0, () -> true);
        check(indepView.value == 0 && indepView.muted, "route epoch churn does not block independent mute");
        indepView = indepRouteVol.update(indepSys, indepView, 40, () -> true);
        indepRouteVol.observeMediaEpoch(4L);
        indepView = indepRouteVol.update(indepSys, null, 0, () -> true);
        check(indepView.value == 40 && !indepView.muted, "route epoch churn + poll keeps independent 40%");
        // Switching from independent back to an unknown linked route still fails closed safely.
        UsbVolume.SystemVolume unknownLinked = new UsbVolume.SystemVolume() {
            @Override public UsbVolume.Reading read() { return new UsbVolume.Reading(null, null, 0, 15, 10, false, false); }
            @Override public void write(int idx, java.util.function.BooleanSupplier cur) {}
        };
        indepView = indepRouteVol.update(unknownLinked, indepView, 40, () -> true);
        check(indepView.value == 0 && indepView.muted, "leaving independent for unknown linked route fails closed");
        check(view.value == 2, "same lease successor keeps actual successful tail attenuation");
        volume.beginTrack(Long.MIN_VALUE, true);
        view = volume.update(media, null, 0, () -> true);
        check(view.muted, "same lease also honors actual committed explicit tail mute");
        media.route++;
        check(volume.tailCeiling(media.read()) == Integer.MAX_VALUE, "unrelated tail route never retargets");
        media.mute = true;
        check(volume.tailCeiling(media.read()) == 0, "tail mute immediate");
        check(UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) != null
                && UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_USB_HEADSET) != null,
                "single local media route may be observed as relative control");
        check(UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) == null
                && UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_REMOTE_SUBMIX) == null
                && UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_UNKNOWN) == null,
                "exclude remote, Bluetooth and unknown routes");

        // Independent mode (systemVolumeLink=false): never stuck in provisional mute, restores remembered level locally.
        UsbVolume.SystemVolume independentSystem = new UsbVolume.SystemVolume() {
            @Override public UsbVolume.Reading read() { return UsbVolume.Reading.independent(); }
            @Override public void write(int index, java.util.function.BooleanSupplier current) {
                throw new AssertionError("independent mode must never write system volume");
            }
        };
        UsbVolume indep = new UsbVolume(time::get);
        indep.beginTrack(70);
        UsbVolume.View iv = indep.update(independentSystem, null, 0, () -> true);
        check(iv.value == 1 && iv.max == 100 && !iv.following && !iv.verified && !iv.muted,
                "independent unseen DAC starts at safe 1% without blocking in pendingFirstProof");
        iv = indep.update(independentSystem, iv, 42, () -> true);
        check(iv.value == 42 && iv.max == 100 && !iv.following && !iv.muted,
                "independent slider updates local USB volume cleanly");

        // 150-step OEM fine-volume scale (e.g. HyperOS/MIUI/Samsung): single key press steps by 10, large jump blocked.
        MediaVolume fine = new MediaVolume();
        fine.max = 150;
        fine.value = 10;
        UsbVolume fineVol = new UsbVolume(time::get);
        fineVol.beginTrack(71);
        UsbVolume.View fv = fineVol.update(fine, null, 0, () -> true);
        check(fv.value == 1 && fv.max == 150 && fine.value == 1, "fine-volume unseen starts at 1/150");
        time.addAndGet(200_000_000L);
        fine.value = 11;
        var fineStep = new UsbVolume.Step(fv, 1, 11, time.get());
        fv = fineVol.update(fine, null, 0, () -> true, fineStep);
        check(fineStep.confirmed && fv.value == 11, "150-step OEM single key press (+10) raises DAC volume cleanly");
        time.addAndGet(200_000_000L);
        fine.value = 150;
        var blastStep = new UsbVolume.Step(fv, 11, 150, time.get());
        fv = fineVol.update(fine, null, 0, () -> true, blastStep);
        check(!blastStep.confirmed && fv.value == 11, "150-step large route jump (+139) remains blocked");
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

        var stepLane = new java.util.concurrent.ScheduledThreadPoolExecutor(1);
        var trace = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var mailbox = new UsbVolumeUpdates(stepLane, (origin, index, step) ->
                trace.add(origin != null ? "drag:" + index : step != null ? "step:" + step.current : "poll"));
        var ms = java.util.concurrent.TimeUnit.MILLISECONDS;
        try {
            var gate1 = new java.util.concurrent.CountDownLatch(1);
            stepLane.execute(() -> { try { gate1.await(); } catch (InterruptedException ignored) {} });
            for (int i = 2; i <= 15; i++)
                mailbox.step(new UsbVolume.Step(view, i - 1, i, System.nanoTime()));
            gate1.countDown();
            stepLane.schedule(() -> {}, 40, ms).get(3000, ms);
            check(trace.equals(List.of("step:15")), "raw burst coalesced, never replayed as many key commands");
            var gate2 = new java.util.concurrent.CountDownLatch(1);
            stepLane.execute(() -> { try { gate2.await(); } catch (InterruptedException ignored) {} });
            mailbox.step(new UsbVolume.Step(view, 1, 2, System.nanoTime()));
            mailbox.gesture(view, 0);
            mailbox.step(new UsbVolume.Step(view, 2, 3, System.nanoTime()));
            mailbox.gesture(view, 4);
            mailbox.step(new UsbVolume.Step(view, 3, 4, System.nanoTime()));
            gate2.countDown();
            stepLane.schedule(() -> {}, 40, ms).get(3000, ms);
            check(trace.equals(List.of("step:15", "drag:0", "drag:4")),
                    "explicit mute/slider supersede queued raw events and prevent feedback replay");
            var gate3 = new java.util.concurrent.CountDownLatch(1);
            stepLane.execute(() -> { try { gate3.await(); } catch (InterruptedException ignored) {} });
            mailbox.step(new UsbVolume.Step(view, 4, 5, System.nanoTime()));
            mailbox.invalidateStep();
            gate3.countDown();
            stepLane.schedule(() -> {}, 40, ms).get(3000, ms);
            check(trace.equals(List.of("step:15", "drag:0", "drag:4", "poll")),
                    "route/mute invalidation discards pending numeric authorization");
        } finally {
            stepLane.shutdownNow();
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
        check(def.systemVolumeLink && def.capRememberedDacVolume, "system volume link & 60% cap default true");
        UsbExclusiveConfig linkOff = def.withSystemVolumeLink(false).withCapRememberedDacVolume(false);
        UsbExclusiveConfig linkReload = UsbExclusiveConfig.decode(linkOff.encode());
        check(linkReload.equals(linkOff) && !linkReload.systemVolumeLink && !linkReload.capRememberedDacVolume,
                "systemVolumeLink & capRememberedDacVolume round-trip");
        UsbExclusiveConfig partialCapOff = def.withCapRememberedDacVolume(false);
        check(UsbExclusiveConfig.decode(partialCapOff.encode()).equals(partialCapOff)
                        && !partialCapOff.equals(def),
                "capRememberedDacVolume independent toggle round-trip");
        UsbExclusiveConfig legacyMemOff = UsbExclusiveConfig.decode(
                "rememberDacVolume=false\nsystemVolumeLink=bogus\ncapRememberedDacVolume=invalid\n"
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        check(legacyMemOff.systemVolumeLink && legacyMemOff.capRememberedDacVolume
                        && !new String(legacyMemOff.encode(), java.nio.charset.StandardCharsets.US_ASCII).contains("rememberDacVolume"),
                "retired rememberDacVolume ignored & corrupt flags fail safe to defaults");
        check(UsbExclusiveConfig.updateToast(def, def.withSystemVolumeLink(false)).contains("联动"),
                "toast reflects systemVolumeLink change");
        check(UsbExclusiveConfig.updateToast(def, def.withCapRememberedDacVolume(false)).contains("上限保护"),
                "toast reflects capRememberedDacVolume change");
    }

    private static void checkUsbVolumeMemoryRestore() {
        var time = new java.util.concurrent.atomic.AtomicLong(1_000_000_000L);
        var memory = new UsbDacVolumeMemoryStateMachine();
        DacIdentity dac = DacIdentity.of(0x18D1, 0x5026, "PIXEL-DAC-1", "Google", "USB-C Audio");
        check(dac != null && dac.storageKey().startsWith("sn:"), "identified DAC key");
        check(memory.recordUserCommittedVolume(dac, CommitSource.EXPLICIT_SLIDER, true, true, 13, 15, false, 100L),
                "remember 13/15 for DAC");

        // 1. Writable route with 60% cap enabled: restores 9/15 and syncs system volume; saved 13/15 stays unpolluted
        MediaVolume media = new MediaVolume();
        media.value = 15;
        UsbVolume vol = new UsbVolume(time::get,
                (max, known, muted) -> memory.resolveInitialLevel(dac, max, known, muted, true, true));
        vol.beginTrack(1);
        UsbVolume.View view = vol.update(media, null, 0, () -> true);
        check(view.value == 9 && view.max == 15 && view.following && view.verified
                        && media.value == 9 && media.writes == 1,
                "writable route restores 60%-capped 9/15 and syncs system volume");
        check(memory.lookup(dac).value() == 13, "capped restore does not overwrite saved 13/15");

        // 2. Writable route with 60% cap disabled and system lower than restored: restores 13/15
        media = new MediaVolume();
        media.value = 3;
        vol = new UsbVolume(time::get,
                (max, known, muted) -> memory.resolveInitialLevel(dac, max, known, muted, true, false));
        vol.beginTrack(2);
        view = vol.update(media, null, 0, () -> true);
        check(view.value == 13 && view.verified && media.value == 13 && media.writes == 1,
                "writable route restores uncapped 13/15 even when system started lower");

        // 3. Writable route refuses or ignores write: still applies restored level locally with writeSuppressed=true
        for (boolean refuse : new boolean[]{true, false}) {
            media = new MediaVolume();
            media.value = 15;
            media.refuse = refuse;
            media.ignore = !refuse;
            vol = new UsbVolume(time::get,
                    (max, known, muted) -> memory.resolveInitialLevel(dac, max, known, muted, true, true));
            vol.beginTrack(3);
            view = vol.update(media, null, 0, () -> true);
            check(view.value == 9 && view.following && !view.verified && media.writes == 1 && media.value == 15,
                    "refused/ignored restore write keeps capped 9/15 locally without raising above restored");
        }

        // 4. Writable route swaps during restore write: drops safely <= 1
        media = new MediaVolume();
        media.value = 15;
        media.swapOnWrite = true;
        vol = new UsbVolume(time::get,
                (max, known, muted) -> memory.resolveInitialLevel(dac, max, known, muted, true, false));
        vol.beginTrack(4);
        view = vol.update(media, null, 0, () -> true);
        check(view.value <= 1, "route swap during restore write drops safely <= 1");

        // 5. Non-writable relative route: restores locally without writing system volume
        media = new MediaVolume();
        media.writable = false;
        media.value = 15;
        vol = new UsbVolume(time::get,
                (max, known, muted) -> memory.resolveInitialLevel(dac, max, known, muted, true, true));
        vol.beginTrack(5);
        view = vol.update(media, null, 0, () -> true);
        check(view.value == 9 && view.following && !view.verified && media.writes == 0 && media.value == 15,
                "non-writable route restores 9/15 locally without touching speaker");

        // 6. Unknown initial route -> provisional 0 -> first verified unmuted route restores remembered level
        media = new MediaVolume();
        media.route = 0;
        media.value = 14;
        vol = new UsbVolume(time::get,
                (max, known, muted) -> memory.resolveInitialLevel(dac, max, known, muted, true, true));
        vol.beginTrack(6);
        view = vol.update(media, null, 0, () -> true);
        check(view.muted && media.writes == 0, "unknown route stays provisionally muted before first proof");
        media.route = 1;
        view = vol.update(media, null, 0, () -> true);
        check(view.value == 9 && view.verified && media.value == 9 && media.writes == 1,
                "first verified unmuted route resolves remembered 9/15");

        // 7. Remembered explicit mute stays muted even if system volume is high
        check(memory.recordUserCommittedVolume(dac, CommitSource.EXPLICIT_TAIL_MUTE, true, true, 0, 15, true, 200L),
                "remember explicit mute");
        media = new MediaVolume();
        media.value = 12;
        vol = new UsbVolume(time::get,
                (max, known, muted) -> memory.resolveInitialLevel(dac, max, known, muted, true, true));
        vol.beginTrack(7);
        view = vol.update(media, null, 0, () -> true);
        check(view.muted && view.value == 0 && media.writes == 0,
                "remembered muted DAC starts muted without writing system volume");

        // 8. Issue #2: explicit non-zero user drag while route recovers concurrently beats 9/15 auto-restore
        check(memory.recordUserCommittedVolume(dac, CommitSource.EXPLICIT_SLIDER, true, true, 12, 15, false, 300L),
                "save 12/15 before concurrent drag/route recovery race");
        media = new MediaVolume();
        media.route = 0;
        media.value = 15;
        vol = new UsbVolume(time::get,
                (max, known, muted) -> memory.resolveInitialLevel(dac, max, known, muted, true, true));
        vol.beginTrack(8);
        UsbVolume.View provisional = vol.update(media, null, 0, () -> true);
        check(provisional.muted && provisional.max == 100, "starts provisional unknown-route silent");
        // Route becomes readable right as user's 10% drag is processed
        media.route = 1;
        UsbVolume.View afterDrag = vol.update(media, provisional, 10, () -> true);
        check(afterDrag.token == provisional.token && afterDrag.max == 100 && afterDrag.value == 10
                        && !afterDrag.muted && media.writes == 0,
                "explicit non-zero 10% drag supersedes deferred 9/15 auto-restore and keeps commit receipt");
        UsbVolume.View afterPoll = vol.update(media, null, 0, () -> true);
        check(afterPoll.max == 15 && afterPoll.value == 1 && media.writes == 0,
                "subsequent route reconciliation maps 10% drag safely down to 1/15, never 9/15");
        // Compare against Order A (drag first, route recovers later): identical final 1/15!
        media = new MediaVolume();
        media.route = 0;
        media.value = 15;
        vol = new UsbVolume(time::get,
                (max, known, muted) -> memory.resolveInitialLevel(dac, max, known, muted, true, true));
        vol.beginTrack(9);
        provisional = vol.update(media, null, 0, () -> true);
        UsbVolume.View dragBeforeRoute = vol.update(media, provisional, 10, () -> true);
        check(dragBeforeRoute.value == 10 && dragBeforeRoute.max == 100, "drag before route recovery applies 10%");
        media.route = 1;
        UsbVolume.View orderAFinal = vol.update(media, null, 0, () -> true);
        check(orderAFinal.max == 15 && orderAFinal.value == 1, "drag-then-route and concurrent drag converge to 1/15");

        // 9. Issue #1: serial-less DAC+ (12/15) must never leak volume to distinct serial-less DAC
        DacIdentity dacPlus = DacIdentity.of(0x1234, 0x5678, null, "Acme", "DAC+");
        DacIdentity dacPlain = DacIdentity.of(0x1234, 0x5678, null, "Acme", "DAC");
        check(memory.recordUserCommittedVolume(dacPlus, CommitSource.EXPLICIT_SLIDER, true, true, 12, 15, false, 400L),
                "remember 12/15 for DAC+");
        check(memory.resolveInitialLevel(dacPlain, 15, true, false, true, true).level() == 1
                        && memory.resolveInitialLevel(dacPlain, 15, true, false, true, false).level() == 1,
                "first plug of DAC gets 1/15 regardless of 60% cap when DAC+ saved 12/15");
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
        SignalPathSnapshot exact16 = UsbSignalPathPolicy.evaluate(new InputFacts(
                true, true, true, false, false, false, false, null,
                true, true, true, "CX31993 DAC", false, null, false, null, 0, false, false,
                true, false, true, true, true, true, false, false,
                44100, 2, UsbSignalPathPolicy.PCM_16BIT,
                44100, 16, 2, 2, "active_alt_get_cur_verified",
                true, false, true, true, false, 8, 1f, 1f, 0, 120, 120));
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
