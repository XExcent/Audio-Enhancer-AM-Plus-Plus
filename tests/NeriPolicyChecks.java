package com.excent.audioenhancer;

import android.media.AudioFormat;
import moe.ouom.neriplayer.core.player.usb.transport.UsbExclusiveIoGate;

public final class NeriPolicyChecks {
    private static int checks;
    private static void check(boolean ok, String text) {
        if (!ok) throw new AssertionError(text);
        checks++;
    }

    private static void checkFormats() {
        int[] encodings = {
            AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_24BIT_PACKED,
            AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT
        };
        for (int rate : new int[]{44100, 48000, 88200, 96000, 176400, 192000}) {
            for (int channels : new int[]{1, 2}) {
                for (int i = 0; i < encodings.length; i++) {
                    int enc = encodings[i];
                    int bits = new int[]{16, 24, 32, 24}[i];
                    int width = new int[]{2, 3, 4, 4}[i];
                    var candidates = NeriPolicy.candidates(rate, channels, enc, 0);
                    check(!candidates.isEmpty(), "at least one output candidate: " + rate + "/" + enc);
                    for (var candidate : candidates) {
                        check(candidate.getSampleRate() == rate && candidate.getChannelCount() == channels,
                                "no rate or channel conversion");
                        check(candidate.getBitDepth() >= bits && candidate.getSubslotBytes() * 8 >= candidate.getBitDepth(),
                                "no unsupported narrowing or invalid container");
                        check(candidate.getInputFrameBytes() == channels * width && candidate.getNativeEncoding() == enc,
                                "input contract describes original PCM, not candidate format");
                    }
                }
            }
        }
        var packed = NeriPolicy.candidates(96000, 2, AudioFormat.ENCODING_PCM_24BIT_PACKED, 0);
        check(packed.stream().anyMatch(c -> c.getBitDepth() == 24 && c.getSubslotBytes() == 3)
                && packed.stream().anyMatch(c -> c.getBitDepth() == 24 && c.getSubslotBytes() == 4)
                && packed.stream().anyMatch(c -> c.getBitDepth() == 32 && c.getSubslotBytes() == 4),
                "standard packed AudioTrack keeps packed, padded and wider USB candidates");
        int s32 = AudioFormat.ENCODING_PCM_32BIT;
        check(NeriPolicy.candidates(176400, 2, s32, 0).stream().allMatch(c -> c.getBitDepth() == 32),
                "unknown PCM32 precision never presumed 24-bit");
        check(NeriPolicy.candidates(176400, 2, s32, 24).stream().anyMatch(c -> c.getBitDepth() == 24),
                "known 24-in-32 precision can select 24-bit output");
        check(NeriPolicy.candidates(0, 2, s32, 0).isEmpty(), "reject unknown playback rate");
        check(NeriPolicy.candidates(48000, 0, s32, 0).isEmpty(), "reject missing channel format");
        check(NeriPolicy.candidates(48000, 2, AudioFormat.ENCODING_AC3, 0).isEmpty(), "never route compressed frames as PCM");
    }

    private static void checkReport() {
        String valid = "reportVersion=2 feedbackMode=Disabled feedbackState=Disabled "
                + "recommendedAction=None actionOwner=None nativeStreamGeneration=2 candidateId=2 recoveryEpoch=0 actionGeneration=2 actionId=0 "
                + "transportRunning=true feedbackReady=true realPcmReleased=true canAcceptPcm=true "
                + "playbackReady=true feedbackReusable=true terminalFailure=false actionLatched=false "
                + "transportFailed=false deviceOnline=true running=true playerUnderrunBytes=17 "
                + "sampleRate=176400 negotiatedRate=176400 channels=2 bits=24 subslotBytes=4";
        var snapshot = NeriPolicy.parseReport(valid);
        check(snapshot.getValid() && snapshot.getCanAcceptPcm() && snapshot.getPlaybackReady()
                && snapshot.getRunning() && snapshot.getUnderrunBytes() == 17, "complete coherent report");
        check(snapshot.getSampleRate() == 176400 && snapshot.getNegotiatedRate() == 176400
                && snapshot.getChannelCount() == 2 && snapshot.getBitDepth() == 24 && snapshot.getSubslotBytes() == 4,
                "reported source rate and verified transport tuple stay distinct");
        check(snapshot.getDroppedBytes() == -1L && snapshot.droppedFrames(8) == -1L,
                "missing playerDroppedBytes fails closed instead of assuming zero");
        var zeroDrop = NeriPolicy.parseReport(valid + " playerDroppedBytes=0");
        check(zeroDrop.getDroppedBytes() == 0L && zeroDrop.droppedFrames(8) == 0L,
                "explicit zero dropped bytes decodes to 0 frames");
        var fortyFour = NeriPolicy.parseReport(valid + " playerDroppedBytes=352");
        check(fortyFour.getDroppedBytes() == 352L && fortyFour.droppedFrames(8) == 44L
                && fortyFour.droppedFrames(4) == -1L && fortyFour.droppedFrames(0) == -1L,
                "dropped bytes convert using verified output frame width and reject mismatches");
        var misaligned = NeriPolicy.parseReport(valid + " playerDroppedBytes=353");
        check(misaligned.droppedFrames(8) == -1L, "misaligned playerDroppedBytes fails closed");
        var detached = NeriPolicy.parseReport(valid.replace("deviceOnline=true", "deviceOnline=false"));
        check(!detached.getCanAcceptPcm(), "device loss cannot admit writes even with stale readiness");
        String fbFailed = "reportVersion=2 feedbackMode=explicit feedbackEndpoint=0x84 feedbackState=Failed "
                + "feedbackClockFailure=holdover_timeout feedbackTimeouts=1 feedbackHoldoverCount=1 "
                + "feedbackHoldoverTotalMs=532 feedbackLastAgeMs=532 feedbackTransferErrors=2 feedbackPacketErrors=3 "
                + "feedbackInFlight=0 recommendedAction=FRESH_OPEN actionOwner=Kotlin actionLatched=true "
                + "nativeStreamGeneration=2 candidateId=2 recoveryEpoch=1 actionGeneration=2 actionId=7 "
                + "transportRunning=false feedbackReady=false realPcmReleased=true canAcceptPcm=false "
                + "playbackReady=false feedbackReusable=false terminalFailure=true transportFailed=true "
                + "deviceOnline=true running=false completedTransfers=3680 inFlight=0 isoPacketErrors=6 "
                + "isoPacketErrorScore=4 playerDroppedBytes=136 playerUnderrunBytes=0 "
                + "errorCode=FeedbackLost lastError=explicit_feedback_failed "
                + "sampleRate=44100 negotiatedRate=44100 channels=2 bits=16 subslotBytes=2";
        var fbReport = NeriPolicy.parseReport(fbFailed);
        check(NeriPolicy.parseReport(valid + " aeLostFrames=13").getLostMusicFrames() == 13
                && NeriPolicy.parseReport(valid).getLostMusicFrames() == 0
                && NeriPolicy.parseReport("aeLostFrames=2").getLostMusicFrames() == 0,
                "music loss requires a valid native report");
        String timing = "aeUsb=win:64x16,batch:1,adpf:1/2,cbUs:12000,fatal:8/1/17/100";
        var timed = NeriPolicy.parseReport(fbFailed + " " + timing);
        check(timed.getValid() && NeriPolicy.recoverySummary("FreshOpen", timed, 0, 0, 0).contains(timing),
                "timing survives terminal report in plugin-only diagnostics");
        String history = timing + ",shape:1/2/1/0,out:" + "0/8000/12/16/0/1/3/24/0/ff|".repeat(12)
                + ",in:-1000/1000/4/0/1/4/0";
        var traced = NeriPolicy.parseReport(fbFailed + " " + history);
        String tracedLine = NeriPolicy.recoverySummary("FreshOpen", traced, 0, 0, 0);
        check(traced.getValid() && tracedLine.contains(history) && tracedLine.length() < 4096,
                "both IN and OUT histories reach the recovery log");
        String summary = NeriPolicy.recoverySummary("FreshOpen", fbReport, 15944L, 1310720L, 1294742L);
        check(fbReport.getValid() && summary.contains("action=FreshOpen")
                && summary.contains("err=FeedbackLost/explicit_feedback_failed")
                && summary.contains("fb=Failed/HoldoverTimeout(to=1 ho=1/532ms age=532ms txErr=2 pktErr=3 inF=0)")
                && summary.contains("isoErr=6 score=4")
                && summary.contains("frames=q:15944/acc:1310720/head:1294742/dropB:136/urB:0"),
                "recovery diagnostic summary captures native failure fields: " + summary);
        for (String invalid : new String[]{
            "", "running=false transportFailed=true lastError=jni_bridge_failure",
            valid.replace("actionGeneration=2", "actionGeneration=3"),
            valid + " negotiatedRate=192000",
            valid.replace("actionOwner=None", "actionOwner=Kotlin"),
            valid.replace("feedbackReady=true", "feedbackReady=false"),
            valid.replace("terminalFailure=false", "terminalFailure=true"),
            valid.replace("transportFailed=false", "transportFailed=true")
        }) {
            var rejected = NeriPolicy.parseReport(invalid);
            check(!rejected.getValid() && rejected.getTransportFailed() && !rejected.getCanAcceptPcm(),
                    "invalid/stale/contradictory report never admits PCM: " + rejected.getError());
        }
    }

    private static void checkOpenRateStatus() {
        final int hz = 176400;
        final String range = "sample_rate_negotiation_failed:uac2_sample_rate_unsupported_by_range";
        final String otherWidth = "no_compatible_usb_audio_format:uac1={non_uac2_protocol} "
                + "uac2={iface=1/alt=1:subslot_mismatch_4}";
        var listed = new NeriPolicy.OpenRateEvidence(hz);
        listed.observe(range);
        check(listed.status(false).contains("候选时钟不支持 176400 Hz")
                && listed.status(false).contains("上报范围不含此档"),
                "only explicit UAC2 clock-range exclusion is reported as unsupported");
        listed.observe(otherWidth);
        check(listed.status(true).contains("上报范围不含此档")
                && listed.status(true).contains("其他尝试未能确认")
                && listed.status(true).contains("等待确认系统 USB 路由"),
                "a later candidate failure cannot erase earlier evidence or claim fallback");
        check(NeriPolicy.allowsAlternativeOutputRetry(range)
                && NeriPolicy.allowsAlternativeOutputRetry(otherWidth),
                "native format retries and verified system USB fallback stay independent of display");

        var uac1 = new NeriPolicy.OpenRateEvidence(hz);
        uac1.observe("no_compatible_usb_audio_format:uac1={iface=1/alt=0:descriptor_missing;"
                + "iface=1/alt=2:sample_rate_mismatch_44100,48000,96000,192000} "
                + "uac2={iface=1/alt=2:non_uac2_protocol_0}");
        check(uac1.status(false).contains("候选 UAC1 格式未声明支持 176400 Hz"),
                "discrete UAC1 candidate descriptor evidence has a scoped status");

        var uac1Continuous = new NeriPolicy.OpenRateEvidence(hz);
        uac1Continuous.observe("no_compatible_usb_audio_format:uac1={"
                + "iface=1/alt=2:sample_rate_mismatch_44100..96000} uac2={none}");
        check(uac1Continuous.status(false).contains("候选 UAC1 格式未声明支持 176400 Hz"),
                "continuous UAC1 candidate descriptor evidence works");
        for (String reason : new String[]{
                "sample_rate_negotiation_failed:uac2_sample_rate_range_parse_failed:sample_rate_range_body_truncated",
                "sample_rate_negotiation_failed:uac2_sample_rate_range_parse_failed:sample_rate_range_empty",
                "sample_rate_negotiation_failed:uac2_sample_rate_range_failed:LIBUSB_ERROR_TIMEOUT",
                "sample_rate_negotiation_failed:uac2_sample_rate_set_cur_failed:LIBUSB_ERROR_PIPE",
                "uac2_active_alt_rate_mismatch:192000",
                "sample_rate_negotiation_failed:uac2_read_only_sample_rate_mismatch_requested=176400/actual=192000",
                "claim_audio_function_failed:LIBUSB_ERROR_NO_DEVICE",
                "not_the_native_contract:" + range,
                "no_compatible_usb_audio_format:uac1={iface=1/alt=2:sample_rate_mismatch_176400} uac2={none}",
                "no_compatible_usb_audio_format:uac1={none} uac2={iface=1/alt=2:sample_rate_mismatch_44100}",
                otherWidth
        }) {
            var unknown = new NeriPolicy.OpenRateEvidence(hz);
            unknown.observe(reason);
            check(unknown.status(false).equals("USB 独占未能确认 DAC 的 176400 Hz 格式"),
                    "no unsupported claim from unknown evidence: " + reason);
        }
        var fresh = new NeriPolicy.OpenRateEvidence(192000);
        fresh.observe(otherWidth);
        check(fresh.status(false).contains("192000 Hz") && !fresh.status(false).contains("不支持"),
                "new track starts without any prior candidate evidence");
    }

    private static void checkPreroll() {
        int rate = 176400;
        long capacity = 21168; // 120 ms ring capacity, less than the preferred preroll.
        check(!NeriPolicy.shouldStart(0, rate, capacity, true), "never start an empty track");
        check(!NeriPolicy.shouldStart(1, rate, capacity, false), "ordinary start honors preroll");
        check(NeriPolicy.shouldStart(1, rate, capacity, true), "explicit short-track start prevents tail deadlock");
        check(NeriPolicy.shouldStart(capacity, rate, capacity, false), "do not wait for more frames than fit");
    }

    private static void checkGate() {
        var gate = new UsbExclusiveIoGate();
        check(!gate.tryEnterWrite() && gate.awaitDrained(10), "never accepts pre-open writes");
        gate.open();
        check(gate.tryEnterWrite() && gate.tryEnterWrite(), "open admits concurrent renderer writes");
        gate.close();
        check(!gate.tryEnterWrite() && !gate.awaitDrained(10), "closing rejects new writes, bounded wait");
        gate.exitWrite();
        check(!gate.awaitDrained(10), "does not tear down remaining writer");
        gate.exitWrite();
        check(gate.awaitDrained(10), "closed generation drained");
        gate.open();
        check(gate.tryEnterWrite(), "fresh generation accepts writes");
        gate.exitWrite();
        gate.close();
        check(gate.awaitDrained(10), "idle close cannot block");
    }

    public static void main(String[] args) {
        checkFormats();
        checkReport();
        checkGate();
        checkOpenRateStatus();
        checkPreroll();
        System.out.println(checks + " NeriPlayer output policy, report and I/O gate checks passed");
    }
}
