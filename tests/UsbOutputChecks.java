package com.excent.audioenhancer;

import android.media.AudioFormat;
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
        check(!UsbOutput34.canDetachConverters(false, 1, 0), "closing during construction keeps write hooks");
        check(!UsbOutput34.canDetachConverters(false, 0, 1), "live converted track retains converter on close");
        check(UsbOutput34.canDetachConverters(false, 0, 0), "last release removes conversion hooks");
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

        checkUsbVolume();
        checkLiveVolume();
        checkExclusiveConfig();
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
        check(UsbAudioDeviceController.softwareVolume(0, 15) == 0, "mute fallback");
        check(UsbAudioDeviceController.softwareVolume(1, 0) == 0, "unknown volume range");
        check(UsbAudioDeviceController.softwareVolume(5, 10) == .25f, "software gain follows volume");
        check(UsbAudioDeviceController.softwareVolume(20, 15) == 1f, "gain bounded");
    }


    private static final class MediaVolume implements UsbVolume.SystemVolume {
        int value = 5, max = 15, min, writes;
        long route = 1;
        boolean mute, refuse, readError, ignore, swapOnWrite;
        Runnable onRead = () -> {};
        @Override public UsbVolume.Reading read() {
            onRead.run();
            if (readError) throw new SecurityException();
            return new UsbVolume.Reading(route, "扬声器", min, max, value, mute);
        }
        @Override public void write(int index, java.util.function.BooleanSupplier current) {
            check(current.getAsBoolean(), "only write during current exclusive playback");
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
        MediaVolume media = new MediaVolume();
        UsbVolume volume = new UsbVolume();
        UsbVolume.View view = volume.update(media, null, 0, () -> true);
        check(view.following && !view.verified && view.value == 5 && view.max == 15
                && media.writes == 0, "open follows but does not write or claim two-way sync");
        check(view.matches(volume.update(media, null, 0, () -> true)), "unchanged poll = no I/O update");
        media.value = 7;
        view = volume.update(media, null, 0, () -> true);
        check(view.value == 7 && media.writes == 0, "key or system slider is authoritative");
        view = volume.update(media, view, 9, () -> true);
        check(view.verified && media.writes == 1 && view.value == 9 && media.value == 9,
                "one explicit slider write confirmed by readback");
        volume.update(media, null, 0, () -> true);
        volume.update(media, view, 9, () -> true);
        check(media.writes == 1, "neither hint nor duplicate gesture echoes to Android");
        media.mute = true;
        view = volume.update(media, null, 0, () -> true);
        check(view.muted && view.value == 0 && view.ratio() == 0f, "mute with unchanged underlying index");
        media.mute = false;
        view = volume.update(media, null, 0, () -> true);
        check(!view.muted && view.value == 9, "unmute with unchanged index");
        view = volume.update(media, view, 0, () -> true);
        check(view.verified && view.muted && media.value == 0, "slider to zero");
        view = volume.update(media, view, 4, () -> true);
        check(view.verified && !view.muted && media.value == 4, "user can unmute through media slider");
        volume.newSession();
        view = volume.update(media, view, 14, () -> true);
        check(media.writes == 3 && media.value == 4 && view.value == 4, "late gesture after pause/reopen ignored");
        check(volume.update(media, view, 12, () -> false) == null && media.writes == 3,
                "retired stream cannot write");
        boolean[] live = {true};
        media.onRead = () -> live[0] = false;
        check(volume.update(media, view, 12, () -> live[0]) == null && media.writes == 3,
                "unplug during Android read cancels pending command");
        media.onRead = () -> {};
        media.route++;
        media.value = 15;
        view = volume.update(media, view, 12, () -> true);
        check(media.writes == 3 && !view.following && view.ratio() <= 4f / 15,
                "new route cannot inherit a write or jump to maximum");
        view = volume.update(media, null, 0, () -> true);
        check(!view.following && view.ratio() < 1f, "repeated fixed maximum does not bypass guard");
        media.value = 3;
        view = volume.update(media, null, 0, () -> true);
        check(view.following && view.value == 3 && !view.verified, "new route can establish a safe level");
        media.ignore = true;
        view = volume.update(media, view, 11, () -> true);
        check(!view.following && !view.verified && view.ratio() <= .2f, "silent write denial holds safe level");
        view = volume.update(media, view, 31, () -> true);
        media.value = 11;
        media.mute = true;
        view = volume.update(media, null, 0, () -> true);
        check(!view.following && view.value == 31 && view.ratio() == .31f && media.writes == 4,
                "late echo/mute cannot overwrite an explicit local choice");
        volume.newSession();
        view = volume.update(media, null, 0, () -> true);
        check(view.value == 31 && !view.following, "same DAC retains local choice across tracks");
        view = volume.update(media, view, 0, () -> true);
        check(view.ratio() == 0 && view.muted && media.writes == 4, "local mute does not write Android");
        view = volume.update(media, view, 16, () -> true);
        check(view.ratio() == .16f && !view.muted && media.writes == 4, "local unmute is independent");

        media = new MediaVolume();
        volume = new UsbVolume();
        media.value = 0;
        view = volume.update(media, null, 0, () -> true);
        media.value = media.max;
        view = volume.update(media, null, 0, () -> true);
        check(!view.following && view.ratio() < 1f, "unmute cannot jump to an unproven full-scale level");
        media.value = 0;
        view = volume.update(media, null, 0, () -> true);
        view = volume.update(media, view, media.max, () -> true);
        check(view.following && view.verified && view.ratio() == 1f && media.writes == 1,
                "an explicit max gesture with confirmed readback is distinguishable from a stale max");

        for (int problem = 0; problem < 6; problem++) {
            media = new MediaVolume();
            volume = new UsbVolume();
            if (problem == 0) media.route = 0;
            if (problem == 1) media.value = media.max;
            if (problem == 2) media.max = 0;
            if (problem == 3) media.readError = true;
            if (problem == 4) media.min = 2;
            if (problem == 5) media.value = -1;
            view = volume.update(media, null, 0, () -> true);
            check(!view.following && view.ratio() <= .2f && view.max == 100,
                    "unknown, invalid, fixed or unconfirmed maximum starts conservatively " + problem);
            view = volume.update(media, view, 23, () -> true);
            check(view.ratio() == .23f && media.writes == 0, "fallback still adjustable " + problem);
        }
        volume = new UsbVolume();
        media = new MediaVolume();
        media.route = 0;
        media.mute = true;
        view = volume.update(media, null, 0, () -> true);
        check(view.muted && view.ratio() == 0f, "honor initial mute even when not linked");
        view = volume.update(media, view, 12, () -> true);
        check(!view.muted && view.ratio() == .12f && media.writes == 0, "explicit override of fixed silent route");
        for (boolean refusal : new boolean[]{true, false}) {
            media = new MediaVolume();
            volume = new UsbVolume();
            view = volume.update(media, null, 0, () -> true);
            media.refuse = refusal;
            media.swapOnWrite = !refusal;
            view = volume.update(media, view, 3, () -> true);
            check(!view.following && !view.verified && view.ratio() <= .2f,
                    "denial or changed route fails closed");
            volume.update(media, null, 0, () -> true);
            check(media.writes == 1, "no background retries");
        }
        check(UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) != null
                && UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_USB_HEADSET) != null,
                "single local media route may be labeled");
        check(UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) == null
                && UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_REMOTE_SUBMIX) == null
                && UsbMediaVolume.localTarget(android.media.AudioDeviceInfo.TYPE_UNKNOWN) == null,
                "exclude remote, Bluetooth and unknown routes");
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
    }
}
