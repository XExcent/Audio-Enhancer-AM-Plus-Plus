package com.excent.audioenhancer;

import org.francasio.sing.audio.PcmOutput;
import org.francasio.sing.audio.VrChunking;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.*;

/**
 * Pure-JVM verification suite for AM++ Sing vocal separation integration:
 * stem mixing math, multi-format PCM round-trips, VR chunking, Xiaomi 17 / SoC detection,
 * backend fallback planning, model catalog & SHA-256 integrity, config backward compatibility,
 * clock sync, and Dolby Atmos temporary stereo switching & restoration.
 */
public final class SingChecks {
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

    public static void main(String[] args) throws Exception {
        testStemMixerMath();
        testPcmRoundTrips();
        testVrChunking();
        testDeviceProfiles();
        testBackendFallbackPlanner();
        testModelCatalogAndIntegrity();
        testConfigAndSettingsCompatibility();
        testClockSync();
        testDolbyAtmosTemporarySwitchLifecycle();
        testExoPlayerVocalsProcessorSelfHealing();
        testSingProxyAudioProcessor();
        testConfigurationProcessorInjection();
        testLosslessFloatConfigurationExtraction();
        testRuntimeArtifactDigests();
        testSingBadgeAvoidanceModes();
        testModelCatalogUiMetadata();
        System.out.println(checks + " Sing integration checks passed");
    }

    private static void testStemMixerMath() {
        float mix = 0.80f;
        float vocal = 0.30f;
        float inst = 0.50f;

        // Vocal-output model: exact original when vocal=1, inst=1
        checkNear(SingStemMixer.blendSample(mix, vocal, false, false, 0f, 1f, 1f), mix, 1e-6f, "vocal model unity mix");
        // Pure karaoke (vocal=0, inst=1)
        checkNear(SingStemMixer.blendSample(mix, vocal, false, false, 0f, 0f, 1f), inst, 1e-6f, "vocal model pure karaoke");
        // Pure acapella (vocal=1, inst=0)
        checkNear(SingStemMixer.blendSample(mix, vocal, false, false, 0f, 1f, 0f), vocal, 1e-6f, "vocal model pure acapella");
        // Silence (vocal=0, inst=0)
        checkNear(SingStemMixer.blendSample(mix, vocal, false, false, 0f, 0f, 0f), 0f, 1e-6f, "vocal model silence");
        // Arbitrary independent vocal + accompaniment volumes
        checkNear(SingStemMixer.blendSample(mix, vocal, false, false, 0f, 0.25f, 0.80f), 0.80f * inst + 0.25f * vocal, 1e-6f, "vocal model independent ratio");

        // Instrumental-output model (e.g., Kim Inst)
        checkNear(SingStemMixer.blendSample(mix, inst, true, false, 0f, 1f, 1f), mix, 1e-6f, "inst model unity mix");
        checkNear(SingStemMixer.blendSample(mix, inst, true, false, 0f, 0f, 1f), inst, 1e-6f, "inst model pure karaoke");
        checkNear(SingStemMixer.blendSample(mix, inst, true, false, 0f, 1f, 0f), vocal, 1e-6f, "inst model pure acapella");
        checkNear(SingStemMixer.blendSample(mix, inst, true, false, 0f, 0.5f, 0.6f), 0.6f * inst + 0.5f * vocal, 1e-6f, "inst model independent ratio");

        // Preserve Side: center lead vocal is 0.20f, side backing vocal 0.10f stays inside inst (0.60f)
        checkNear(SingStemMixer.blendSample(mix, vocal, false, true, 0.20f, 0f, 1f), 0.60f, 1e-6f, "preserve side keeps backing vocals");
        checkNear(SingStemMixer.blendSample(mix, vocal, false, true, 0.20f, 1f, 0f), 0.20f, 1e-6f, "preserve side solo isolates lead");

        // Two-way native slider mapping
        SingStemMixer.DualGains g0 = SingStemMixer.mapNativeSlider(0.0f, true, 0.7f);
        checkNear(g0.getVocalGain(), 0.0f, 1e-6f, "two-way 0.0 vocal");
        checkNear(g0.getAccompanimentGain(), 1.0f, 1e-6f, "two-way 0.0 inst");

        SingStemMixer.DualGains g25 = SingStemMixer.mapNativeSlider(0.25f, true, 0.7f);
        checkNear(g25.getVocalGain(), 0.5f, 1e-6f, "two-way 0.25 vocal");
        checkNear(g25.getAccompanimentGain(), 1.0f, 1e-6f, "two-way 0.25 inst");

        SingStemMixer.DualGains g50 = SingStemMixer.mapNativeSlider(0.5f, true, 0.7f);
        checkNear(g50.getVocalGain(), 1.0f, 1e-6f, "two-way 0.5 vocal");
        checkNear(g50.getAccompanimentGain(), 1.0f, 1e-6f, "two-way 0.5 inst");

        SingStemMixer.DualGains g100 = SingStemMixer.mapNativeSlider(1.0f, true, 0.7f);
        checkNear(g100.getVocalGain(), 1.0f, 1e-6f, "two-way 1.0 vocal");
        checkNear(g100.getAccompanimentGain(), 0.0f, 1e-6f, "two-way 1.0 inst");

        // Standard native slider preserves independent accompaniment gain
        SingStemMixer.DualGains std = SingStemMixer.mapNativeSlider(0.35f, false, 0.72f);
        checkNear(std.getVocalGain(), 0.35f, 1e-6f, "standard slider vocal");
        checkNear(std.getAccompanimentGain(), 0.72f, 1e-6f, "standard slider preserves accompaniment");

        // NaN / Inf safety
        checkNear(SingStemMixer.clampSample(Float.NaN, 0.42f), 0.42f, 1e-6f, "NaN fallback");
        checkNear(SingStemMixer.clampSample(Float.POSITIVE_INFINITY, -0.5f), -0.5f, 1e-6f, "Inf fallback");
        checkNear(SingStemMixer.clampSample(2.5f, 0f), 1.0f, 1e-6f, "clamp upper");
        checkNear(SingStemMixer.clampSample(-2.5f, 0f), -1.0f, 1e-6f, "clamp lower");
    }

    private static void testPcmRoundTrips() {
        float[] src = new float[]{-0.95f, -0.5f, 0.0f, 0.25f, 0.75f, 0.99f};
        int[] encodings = new int[]{
            PcmOutput.ENCODING_PCM_16BIT,
            PcmOutput.ENCODING_PCM_24BIT,
            PcmOutput.ENCODING_PCM_32BIT,
            PcmOutput.ENCODING_PCM_FLOAT
        };
        float[] tolerances = new float[]{1e-4f, 1e-6f, 1e-6f, 1e-7f};
        for (int idx = 0; idx < encodings.length; idx++) {
            int enc = encodings[idx];
            int bps = PcmOutput.bytesPerSample(enc);
            check(PcmOutput.isSupportedEncoding(enc), "encoding supported: " + enc);
            ByteBuffer buf = ByteBuffer.allocate(src.length * bps).order(ByteOrder.LITTLE_ENDIAN);
            PcmOutput.write(buf, src, src.length, enc);
            buf.flip();
            float[] dst = new float[src.length];
            PcmOutput.readToFloat(buf, dst, src.length, enc);
            for (int i = 0; i < src.length; i++) {
                checkNear(dst[i], src[i], tolerances[idx], "PCM round-trip enc=" + enc + " idx=" + i);
            }
        }
        check(!PcmOutput.isSupportedEncoding(999), "unknown encoding rejected");
    }

    private static void testVrChunking() {
        check(VrChunking.validSamples(512) == 255 * 512, "VR validSamples default");
        check(VrChunking.hopSamples(512) == 255 * 512 - 4096, "VR hopSamples default");
        checkNear(VrChunking.crossfadeWeight(0, 4096), 0.0f, 1e-6f, "VR fade start");
        checkNear(VrChunking.crossfadeWeight(2048, 4096), 0.5f, 1e-6f, "VR fade mid");
        checkNear(VrChunking.crossfadeWeight(4096, 4096), 1.0f, 1e-6f, "VR fade end");
        float prev = 0f;
        for (int i = 1; i <= 4096; i += 256) {
            float cur = VrChunking.crossfadeWeight(i, 4096);
            check(cur >= prev, "VR fade monotonic at " + i);
            prev = cur;
        }
    }

    private static void testDeviceProfiles() {
        // Xiaomi 17 / HyperOS 4 (Snapdragon 8 Elite Gen 5 SM8850 -> Hexagon V81 FP16)
        SingDeviceProfile xiaomi17 = SingDeviceProfile.classify(
            "SM8850", "Qualcomm", "kaanapali", "qcom", "", "", List.of("arm64-v8a", "armeabi-v7a"), 8);
        check(xiaomi17.isQualcomm(), "Xiaomi 17 is Qualcomm");
        check("V81".equals(xiaomi17.getHexagonArch()), "Xiaomi 17 Hexagon V81");
        check(xiaomi17.getSupportsQnnHtp(), "Xiaomi 17 supports QNN HTP");
        check(xiaomi17.getSupportsHtpFp16(), "Xiaomi 17 supports HTP FP16");
        check("fp16".equals(xiaomi17.getRecommendedOnnxPrecision()), "Xiaomi 17 recommends fp16");

        // Fallback via /sys/devices/soc0/soc_id = 660
        SingDeviceProfile bySocId = SingDeviceProfile.classify(
            "", "", "", "", "", "660", List.of("arm64-v8a"), 8);
        check("V81".equals(bySocId.getHexagonArch()) && bySocId.getSupportsHtpFp16(), "soc_id 660 -> V81 FP16");

        // Older Snapdragon 8 Gen 1 (SM8450 -> V69, QDQ16 only)
        SingDeviceProfile sd8g1 = SingDeviceProfile.classify(
            "SM8450", "Qualcomm", "taro", "qcom", "", "", List.of("arm64-v8a"), 8);
        check("V69".equals(sd8g1.getHexagonArch()), "SM8450 -> V69");
        check(sd8g1.getSupportsQnnHtp() && !sd8g1.getSupportsHtpFp16(), "SM8450 QNN INT16 only");
        check("qdq16".equals(sd8g1.getRecommendedOnnxPrecision()), "SM8450 recommends qdq16");

        // Non-Qualcomm MediaTek Dimensity -> CPU/GPU fallback
        SingDeviceProfile mtk = SingDeviceProfile.classify(
            "MT6991", "Mediatek", "k6991", "mt6991", "", "", List.of("arm64-v8a"), 8);
        check(!mtk.isQualcomm() && !mtk.getSupportsQnnHtp(), "MediaTek skips QNN HTP");
        check("fp32".equals(mtk.getRecommendedOnnxPrecision()), "MediaTek ONNX recommends fp32");
    }

    private static void testBackendFallbackPlanner() {
        SingCatalogSnapshot cat = SingModelCatalog.builtInCatalog();
        SingModelEntry mdx = cat.findModel("uvr_mdxnet_1");
        SingModelEntry vinet = cat.findModel("apple_sing");
        check(mdx != null && vinet != null, "catalog contains uvr_mdxnet_1 and apple_sing");

        SingDeviceProfile xiaomi17 = SingDeviceProfile.classify("SM8850", "Qualcomm", "kaanapali", "qcom", "", "", List.of("arm64-v8a"), 8);
        SingDeviceProfile mtk = SingDeviceProfile.classify("MT6991", "Mediatek", "", "", "", "", List.of("arm64-v8a"), 8);

        SingModelVersion mdxFp16 = SingModelCatalog.selectRecommendedVersion(mdx, xiaomi17, SingConfig.HardwareTarget.AUTO);
        check("UVR_MDXNET_1_9703_fp16.onnx".equals(mdxFp16.getFileName()), "Xiaomi 17 AUTO picks ONNX FP16");

        List<SingBackendPlanner.ProviderAttempt> qnnChain =
            SingBackendPlanner.planFallbackChain(SingConfig.HardwareTarget.AUTO, mdxFp16, xiaomi17);
        check(qnnChain.get(0) == SingBackendPlanner.ProviderAttempt.QNN_HTP_STRICT, "QNN strict first");
        check(qnnChain.get(1) == SingBackendPlanner.ProviderAttempt.QNN_HTP_PARTITIONED, "QNN partitioned second");
        check(qnnChain.contains(SingBackendPlanner.ProviderAttempt.ORT_NNAPI), "NNAPI fallback included");
        check(qnnChain.get(qnnChain.size() - 1) == SingBackendPlanner.ProviderAttempt.ORT_CPU, "CPU fallback guaranteed last");

        // Non-Qualcomm AUTO prefers MNN FP16 (GPU OpenCL/Vulkan -> CPU)
        SingModelVersion mtkRec = SingModelCatalog.selectRecommendedVersion(mdx, mtk, SingConfig.HardwareTarget.AUTO);
        check("UVR_MDXNET_1_9703_fp16.mnn".equals(mtkRec.getFileName()), "Non-Qualcomm AUTO picks MNN FP16");
        List<SingBackendPlanner.ProviderAttempt> mnnChain =
            SingBackendPlanner.planFallbackChain(SingConfig.HardwareTarget.GPU, mtkRec, mtk);
        check(mnnChain.get(0) == SingBackendPlanner.ProviderAttempt.MNN_GPU, "MNN GPU first");
        check(mnnChain.get(mnnChain.size() - 1) == SingBackendPlanner.ProviderAttempt.MNN_CPU, "MNN CPU fallback last");

        // Non-Qualcomm ONNX FP32 skips QNN completely and uses XNNPACK -> CPU
        SingModelVersion mdxFp32 = mdx.getVersions().stream().filter(v -> v.getFileName().equals("UVR_MDXNET_1_9703.onnx")).findFirst().orElseThrow();
        List<SingBackendPlanner.ProviderAttempt> cpuChain =
            SingBackendPlanner.planFallbackChain(SingConfig.HardwareTarget.AUTO, mdxFp32, mtk);
        check(!cpuChain.contains(SingBackendPlanner.ProviderAttempt.QNN_HTP_STRICT), "Non-Qualcomm skips QNN");
        check(cpuChain.contains(SingBackendPlanner.ProviderAttempt.ORT_XNNPACK), "FP32 includes XNNPACK");

        // Vi-NNet uses Native NEON engine
        SingModelVersion vinetVer = vinet.getVersions().get(0);
        List<SingBackendPlanner.ProviderAttempt> nativeChain =
            SingBackendPlanner.planFallbackChain(SingConfig.HardwareTarget.AUTO, vinetVer, xiaomi17);
        check(nativeChain.size() == 1 && nativeChain.get(0) == SingBackendPlanner.ProviderAttempt.NATIVE_VINET, "Vi-NNet uses Native engine");
    }

    private static void testModelCatalogAndIntegrity() throws Exception {
        SingCatalogSnapshot cat = SingModelCatalog.builtInCatalog();
        check(cat.getVersion() == 3, "built-in catalog version 3");
        check(cat.getModels().size() == 6, "built-in catalog has 6 models");
        int totalVersions = 0;
        for (SingModelEntry m : cat.getModels()) {
            for (SingModelVersion v : m.getVersions()) {
                totalVersions++;
                check(v.getSizeBytes() > 0L, "positive size for " + v.getFileName());
                check(v.getSha256().length() == 64, "64-hex SHA-256 for " + v.getFileName());
            }
        }
        check(totalVersions == 23, "all 23 upstream model variants have SHA-256 and sizes");
        check(cat.findModel("apple_sing") != null, "apple_sing retained per user requirement");

        // Test remote catalog v4 + LFS tree parsing
        String sampleLfs = "[{\"path\":\"demo.onnx\",\"lfs\":{\"oid\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"size\":1234}}]";
        Map<String, kotlin.Pair<Long, String>> lfsMap = SingModelCatalog.parseLfsTreeJson(sampleLfs);
        check(lfsMap.containsKey("demo.onnx") && lfsMap.get("demo.onnx").getFirst() == 1234L, "LFS JSON parsed");

        String sampleCat = "{\"version\":4,\"models\":[{\"id\":\"demo\",\"name\":\"Demo\",\"versions\":[{\"precision\":\"fp16\",\"file\":\"demo.onnx\",\"format\":\"onnx\"}]}]}";
        SingCatalogSnapshot parsed = SingModelCatalog.parseCatalogJson(sampleCat, lfsMap);
        check(parsed.getVersion() == 4 && parsed.findModel("demo") != null, "remote catalog v4 parsed");
        check(parsed.findVersion("demo", "demo.onnx").getSizeBytes() == 1234L, "remote catalog merges LFS size");

        // Test integrity checks: MISSING, SIZE_MISMATCH, CORRUPTED, READY
        File tmpDir = Files.createTempDirectory("sing-models-test").toFile();
        try {
            SingModelManager mgr = new SingModelManager(tmpDir);
            byte[] payload = "sing-model-integrity-test-bytes".getBytes("UTF-8");
            File target = new File(mgr.getModelsDir(), "test.onnx");
            mgr.getModelsDir().mkdirs();
            Files.write(target.toPath(), payload);
            String sha = SingModelCatalog.computeSha256(target);
            SingModelVersion goodVer = new SingModelVersion("fp16", "test.onnx", "onnx", payload.length, sha, "test", "http://invalid");
            SingModelVersion badSizeVer = new SingModelVersion("fp16", "test.onnx", "onnx", payload.length + 10, sha, "test", "http://invalid");
            SingModelVersion badHashVer = new SingModelVersion("fp16", "test.onnx", "onnx", payload.length, "0".repeat(64), "test", "http://invalid");
            SingModelVersion missingVer = new SingModelVersion("fp16", "missing.onnx", "onnx", 100L, sha, "test", "http://invalid");

            check(mgr.checkIntegrity(missingVer) == SingModelIntegrity.MISSING, "missing detected");
            check(mgr.checkIntegrity(badSizeVer) == SingModelIntegrity.SIZE_MISMATCH, "size mismatch detected");
            check(mgr.checkIntegrity(badHashVer) == SingModelIntegrity.CORRUPTED, "corrupted SHA-256 detected");
            check(mgr.checkIntegrity(goodVer) == SingModelIntegrity.READY, "valid SHA-256 ready");
            check(mgr.deleteModel(goodVer) && !target.exists(), "model deletion works");
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testConfigAndSettingsCompatibility() throws Exception {
        // Default Settings has SING = OFF
        Settings def = Settings.defaults();
        check(!def.checked(Settings.Feature.SING), "SING defaults OFF");

        // Legacy modules-v2 payload without SING key must decode cleanly with SING = false
        String legacyProps = "version=2\nQUALITY=true\nUSB=false\nMENU=true\nTOAST=false\n"
            + "CELLULAR=2:HI_RES,LOSSLESS,HIGH,EFFICIENT,ATMOS\n"
            + "WIFI=3:ATMOS,HI_RES,LOSSLESS,HIGH,EFFICIENT\n"
            + "DOWNLOAD=0:HI_RES,LOSSLESS,HIGH,EFFICIENT,ATMOS\n"
            + "cellularSame=false\ndownloadSame=false\n";
        Settings decodedLegacy = Settings.decode(legacyProps.getBytes("UTF-8"));
        check(decodedLegacy.checked(Settings.Feature.QUALITY), "legacy QUALITY preserved");
        check(decodedLegacy.checked(Settings.Feature.MENU), "legacy MENU preserved");
        check(!decodedLegacy.checked(Settings.Feature.SING), "legacy config keeps SING OFF");

        // SingConfigStore round-trip + sanitization
        File tmpDir = Files.createTempDirectory("sing-cfg-test").toFile();
        try {
            SingConfigStore store = new SingConfigStore(tmpDir);
            SingConfig initial = store.read();
            check(initial.getSelectedModelId().isEmpty(), "initial model empty (no forced download)");
            check(initial.getHardwareTarget() == SingConfig.HardwareTarget.AUTO, "initial target AUTO");

            SingConfig custom = new SingConfig(
                "uvr_mdxnet_1", "UVR_MDXNET_1_9703_fp16.onnx",
                SingConfig.HardwareTarget.NPU, 99, 1.5f, -0.2f,
                true, true, true, false, false, true, 3
            );
            store.write(custom);
            SingConfig readBack = store.read();
            check("uvr_mdxnet_1".equals(readBack.getSelectedModelId()), "model persisted");
            check(readBack.getHardwareTarget() == SingConfig.HardwareTarget.NPU, "target persisted");
            check(readBack.getCpuThreads() == SingConfig.MAX_CPU_THREADS, "threads clamped");
            checkNear(readBack.getVocalVolume(), 1.0f, 1e-6f, "vocal clamped upper");
            checkNear(readBack.getAccompanimentVolume(), 0.0f, 1e-6f, "inst clamped lower");
            check(readBack.getPreserveSide() && readBack.getTwoWaySlider(), "flags persisted");

            // Legacy sing-v1.properties containing removed autoSwitchAtmosToStereo key decodes cleanly
            String legacySing = "version=1\nselectedModelId=uvr_mdxnet_1\nautoSwitchAtmosToStereo=false\n";
            SingConfig decodedLegacySing = SingConfig.decode(legacySing.getBytes("UTF-8"));
            check("uvr_mdxnet_1".equals(decodedLegacySing.getSelectedModelId()), "legacy autoSwitchAtmosToStereo ignored safely");
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testClockSync() {
        SingClockSync.reset();
        check(SingClockSync.adjustPositionUs(5_000_000L) == 5_000_000L, "clock unchanged at rest");
        SingClockSync.INSTANCE.setBuffering(true);
        SingClockSync.INSTANCE.setBufferingOffsetUs(400_000L);
        SingClockSync.INSTANCE.setLatencyOffsetUs(100_000L);
        check(SingClockSync.adjustPositionUs(5_000_000L) == 4_500_000L, "clock subtracts buffering + latency");
        check(SingClockSync.adjustPositionUs(200_000L) == 0L, "clock never goes negative");
        SingClockSync.reset();
        check(SingClockSync.adjustPositionUs(5_000_000L) == 5_000_000L, "clock reset restores raw position");
    }

    private static void testDolbyAtmosTemporarySwitchLifecycle() {
        PlaybackSession session = new PlaybackSession();
        // Only SING guard active (QUALITY=false, MENU=false) -> active=true, automatic=false, interactive=false
        session.setConfiguration(true, false, false);
        session.setHostSwitchAvailability(true, null);

        PlaybackSession.Item songA = new PlaybackSession.Item(101L, "store-A", "Atmos Song A", "Artist", 1, 0, false);
        PlaybackSession.FormatInfo atmosFmt = new PlaybackSession.FormatInfo(Mode.ATMOS, "audio/eac3-joc", "ec+3", 48000, 0, 768000, 6);
        PlaybackSession.FormatInfo losslessFmt = new PlaybackSession.FormatInfo(Mode.LOSSLESS, "audio/alac", "alac", 48000, 24, 1500000, 2);
        Map<Mode, PlaybackSession.FormatInfo> bothFormats = new EnumMap<>(Mode.class);
        bothFormats.put(Mode.ATMOS, atmosFmt);
        bothFormats.put(Mode.LOSSLESS, losslessFmt);

        // 1. Before Sing is started, Dolby Atmos plays natively untouched!
        PlaybackSession.SelectionPlan planInitial = session.planSelection(songA, 101L, 1L);
        check(!planInitial.excludeAtmos, "Atmos NOT excluded before Sing starts");
        session.onSelectionCompleted(planInitial, songA, 101L, 1L,
            List.of(Mode.LOSSLESS, Mode.ATMOS), bothFormats,
            PlaybackSession.ControlMode.NATIVE, false, null, atmosFmt, null);
        session.onAudioInputFormatChanged(101L, atmosFmt);
        check(session.snapshot().isPlayingDolby(), "Song A currently playing Dolby Atmos");
        check(!session.snapshot().singStereoOnly, "singStereoOnly false when Sing is OFF");

        // 2. Start Sing -> temporarily switch Dolby Atmos to stereo (LOSSLESS)
        PlaybackSession.ReloadRequest startReq = session.requestSingStereoMode(true, null);
        check(startReq.needsHostReload, "Atmos -> Stereo requires host reload");
        check(startReq.result.status == PlaybackSession.SwitchResult.Status.APPLIED, "Atmos -> Stereo accepted");
        check(session.isSingStereoOnly(), "singStereoOnly active");

        // During reload, planSelection must exclude Atmos and prefer LOSSLESS stereo
        PlaybackSession.SelectionPlan planReload = session.planSelection(songA, 101L, 2L);
        check(planReload.excludeAtmos, "reload plan excludes Atmos");
        check(planReload.singPreferredStereo == Mode.LOSSLESS, "reload plan targets LOSSLESS stereo");
        session.onSelectionCompleted(planReload, songA, 101L, 2L,
            List.of(Mode.LOSSLESS, Mode.ATMOS), bothFormats,
            PlaybackSession.ControlMode.NATIVE, false, null, losslessFmt, "人声分离临时立体声");
        session.onAudioInputFormatChanged(101L, losslessFmt);
        check(!session.snapshot().isPlayingDolby(), "Song A now playing stereo");
        check(session.snapshot().singStereoOnly, "singStereoOnly remains true");

        // 3. Stop Sing -> restores Dolby Atmos via host reload
        PlaybackSession.ReloadRequest stopReq = session.requestSingStereoMode(false, null);
        check(stopReq.needsHostReload, "stopping Sing restores Atmos via host reload");
        check(stopReq.result.status == PlaybackSession.SwitchResult.Status.APPLIED, "restore Atmos accepted");
        check(!session.isSingStereoOnly(), "singStereoOnly cleared on stop");
        PlaybackSession.SelectionPlan planRestored = session.planSelection(songA, 101L, 3L);
        check(!planRestored.excludeAtmos, "restored plan allows Atmos again");
        session.onSelectionCompleted(planRestored, songA, 101L, 3L,
            List.of(Mode.LOSSLESS, Mode.ATMOS), bothFormats,
            PlaybackSession.ControlMode.NATIVE, false, null, atmosFmt, null);
        session.onAudioInputFormatChanged(101L, atmosFmt);
        check(session.snapshot().isPlayingDolby(), "Song A restored to Dolby Atmos");

        // 4. Reload failure while switching Atmos -> Stereo must roll back safely
        PlaybackSession.ReloadRequest failReq = session.requestSingStereoMode(true, null);
        check(failReq.needsHostReload && session.isSingStereoOnly(), "second switch started");
        PlaybackSession.SwitchResult failed = session.failReload(failReq, "simulated host failure");
        check(!failed.isAccepted(), "failReload returns failure status");
        check(!session.isSingStereoOnly(), "failReload rolls back singStereoOnly");
        check(!session.snapshot().switching, "failReload clears switching flag");

        // 5. Atmos-only track (NO stereo candidate) -> cleanly refused, never silently runs on Atmos
        PlaybackSession.Item atmosOnlySong = new PlaybackSession.Item(102L, "store-B", "Atmos Only", "Artist", 1, 0, false);
        Map<Mode, PlaybackSession.FormatInfo> atmosOnlyMap = new EnumMap<>(Mode.class);
        atmosOnlyMap.put(Mode.ATMOS, atmosFmt);
        session.onPlaybackPositionEvent(102L, atmosOnlySong, 0, false);
        PlaybackSession.SelectionPlan planOnly = session.planSelection(atmosOnlySong, 102L, 4L);
        session.onSelectionCompleted(planOnly, atmosOnlySong, 102L, 4L,
            List.of(Mode.ATMOS), atmosOnlyMap,
            PlaybackSession.ControlMode.NATIVE, false, null, atmosFmt, null);
        session.onAudioInputFormatChanged(102L, atmosFmt);
        PlaybackSession.ReloadRequest refused = session.requestSingStereoMode(true, null);
        check(!refused.needsHostReload, "Atmos-only refusal does not reload");
        check(refused.result.status == PlaybackSession.SwitchResult.Status.MODE_UNAVAILABLE, "Atmos-only returns MODE_UNAVAILABLE");
        check(!session.isSingStereoOnly(), "Atmos-only keeps singStereoOnly false");

        // 6. Stereo track -> NO_OP fast path (no reload glitch), cross-track enforcement on next Atmos song, then restore on stop!
        PlaybackSession.Item stereoSong = new PlaybackSession.Item(103L, "store-C", "Stereo Song", "Artist", 1, 0, false);
        Map<Mode, PlaybackSession.FormatInfo> stereoMap = new EnumMap<>(Mode.class);
        stereoMap.put(Mode.LOSSLESS, losslessFmt);
        session.onPlaybackPositionEvent(103L, stereoSong, 0, false);
        PlaybackSession.SelectionPlan planStereo = session.planSelection(stereoSong, 103L, 5L);
        session.onSelectionCompleted(planStereo, stereoSong, 103L, 5L,
            List.of(Mode.LOSSLESS), stereoMap,
            PlaybackSession.ControlMode.NATIVE, false, null, losslessFmt, null);
        session.onAudioInputFormatChanged(103L, losslessFmt);

        PlaybackSession.ReloadRequest stereoStart = session.requestSingStereoMode(true, null);
        check(!stereoStart.needsHostReload, "already-stereo track needs no reload");
        check(stereoStart.result.status == PlaybackSession.SwitchResult.Status.NO_OP, "already-stereo returns NO_OP");
        check(session.isSingStereoOnly(), "singStereoOnly armed for subsequent tracks");

        // Next song (Song D, supports Atmos + Lossless) preloaded while Sing stays ON
        PlaybackSession.Item songD = new PlaybackSession.Item(104L, "store-D", "Next Atmos Song", "Artist", 1, 0, false);
        PlaybackSession.SelectionPlan preloadD = session.planSelection(songD, 104L, 6L);
        check(preloadD.excludeAtmos, "next track preloaded while Sing active excludes Atmos");
        session.onSelectionCompleted(preloadD, songD, 104L, 6L,
            List.of(Mode.LOSSLESS, Mode.ATMOS), bothFormats,
            PlaybackSession.ControlMode.NATIVE, false, null, losslessFmt, null);
        session.onPlaybackPositionEvent(104L, songD, 0, false);
        // Stopping Sing on Song D must restore Dolby Atmos on Song D!
        PlaybackSession.ReloadRequest stopOnD = session.requestSingStereoMode(false, null);
        check(stopOnD.needsHostReload, "stopping Sing on cross-track Song D restores Atmos");
        check(!session.isSingStereoOnly(), "singStereoOnly cleared after Song D stop");
    }

    static final class FakeVocalsProcessor {}
    static final class FakeSVAudioRendererV2 {
        FakeVocalsProcessor vocals;
    }
    static final class FakeExoPlayerDirect {
        FakeVocalsProcessor vocalsAudioProcessor;
    }
    static final class FakeExoPlayerWithRenderer {
        Object[] renderers;
    }

    private static void testExoPlayerVocalsProcessorSelfHealing() {
        FakeVocalsProcessor created = new FakeVocalsProcessor();

        // 1. Direct field null -> injected with created instance
        FakeExoPlayerDirect p1 = new FakeExoPlayerDirect();
        boolean ok1 = SingPipelineHooks.ensureVocalsProcessorOnHost(p1, FakeVocalsProcessor.class, () -> created);
        check(ok1 && p1.vocalsAudioProcessor == created, "null direct VocalsAudioProcessor field self-healed");

        // 2. Direct field null and supplier returns null -> returns false so hook short-circuits instead of NPE
        FakeExoPlayerDirect p2 = new FakeExoPlayerDirect();
        boolean ok2 = SingPipelineHooks.ensureVocalsProcessorOnHost(p2, FakeVocalsProcessor.class, () -> null);
        check(!ok2 && p2.vocalsAudioProcessor == null, "uninjectable null field signals short-circuit guard");

        // 3. Renderer array holding SVAudioRendererV2 with null vocals field -> injected cleanly
        FakeSVAudioRendererV2 renderer = new FakeSVAudioRendererV2();
        FakeExoPlayerWithRenderer p3 = new FakeExoPlayerWithRenderer();
        p3.renderers = new Object[]{renderer};
        boolean ok3 = SingPipelineHooks.ensureVocalsProcessorOnHost(p3, FakeVocalsProcessor.class, () -> created);
        check(ok3 && renderer.vocals == created, "nested SVAudioRendererV2 null vocals field self-healed");
    }

    public static final class FakeAudioFormat {
        public static final FakeAudioFormat NOT_SET = new FakeAudioFormat(-1, -1, -1);
        public final int sampleRate;
        public final int channelCount;
        public final int encoding;

        public FakeAudioFormat(int sampleRate, int channelCount, int encoding) {
            this.sampleRate = sampleRate;
            this.channelCount = channelCount;
            this.encoding = encoding;
        }
    }

    public interface FakeExoAudioProcessor {
        FakeAudioFormat configure(FakeAudioFormat inputAudioFormat);
        boolean isActive();
        void queueInput(ByteBuffer inputBuffer);
        void queueEndOfStream();
        ByteBuffer getOutput();
        boolean isEnded();
        void flush();
        void reset();
    }

    static final class FakeSinkConfiguration {
        FakeExoAudioProcessor[] availableAudioProcessors;
    }

    private static void testSingProxyAudioProcessor() {
        SingAudioProcessor core = new SingAudioProcessor();
        final boolean[] nativeVocalsActive = new boolean[]{false};
        SingProxyAudioProcessor holder = new SingProxyAudioProcessor(
            core,
            FakeExoAudioProcessor.class,
            FakeAudioFormat.class,
            () -> nativeVocalsActive[0]
        );
        FakeExoAudioProcessor proxy = (FakeExoAudioProcessor) holder.getProxyInstance();

        // 1. Multichannel (Atmos 6ch) rejected -> returns NOT_SET and stays inactive
        FakeAudioFormat atmos6ch = new FakeAudioFormat(48000, 6, PcmOutput.ENCODING_PCM_16BIT);
        check(proxy.configure(atmos6ch) == FakeAudioFormat.NOT_SET, "proxy rejects 6ch Atmos format");
        core.setEnabled(true);
        check(!proxy.isActive(), "proxy stays inactive for multichannel format");

        // 2. Stereo 44.1kHz 16-bit accepted -> active when Sing enabled and native vocals absent
        FakeAudioFormat stereo = new FakeAudioFormat(44100, 2, PcmOutput.ENCODING_PCM_16BIT);
        check(proxy.configure(stereo) == stereo, "proxy accepts stereo PCM format");
        check(proxy.isActive(), "proxy active when Sing enabled and native VocalsAudioProcessor absent");

        // 3. Yields cleanly when native VocalsAudioProcessor is active (zero double processing)
        nativeVocalsActive[0] = true;
        check(!proxy.isActive(), "proxy yields automatically when native VocalsAudioProcessor active");
        nativeVocalsActive[0] = false;
        check(proxy.isActive(), "proxy resumes when native VocalsAudioProcessor inactive");

        // 4. Passthrough bytes preserved verbatim when Sing is OFF (or no backend attached)
        core.setEnabled(false);
        check(!proxy.isActive(), "proxy inactive when Sing disabled");
        ByteBuffer input = ByteBuffer.allocateDirect(8).order(ByteOrder.LITTLE_ENDIAN);
        input.putShort((short) 1234).putShort((short) -5678).putShort((short) 42).putShort((short) -99);
        input.flip();
        proxy.queueInput(input);
        ByteBuffer out = proxy.getOutput();
        check(out.remaining() == 8, "passthrough output preserves byte count");
        out.order(ByteOrder.LITTLE_ENDIAN);
        check(out.getShort() == 1234 && out.getShort() == -5678, "passthrough output preserves exact PCM samples");

        // 5. EOS / isEnded / flush / reset lifecycle
        proxy.queueEndOfStream();
        check(proxy.isEnded(), "proxy reports ended after EOS with drained output");
        proxy.flush();
        check(!proxy.isEnded(), "flush clears ended state");
        proxy.reset();
        check(!holder.isConfiguredStereo(), "reset clears configured stereo state");
    }

    private static void testConfigurationProcessorInjection() {
        SingAudioProcessor core = new SingAudioProcessor();
        SingProxyAudioProcessor holder = new SingProxyAudioProcessor(
            core,
            FakeExoAudioProcessor.class,
            FakeAudioFormat.class,
            () -> false
        );
        FakeExoAudioProcessor proxy = (FakeExoAudioProcessor) holder.getProxyInstance();

        FakeSinkConfiguration cfg = new FakeSinkConfiguration();
        cfg.availableAudioProcessors = new FakeExoAudioProcessor[0];

        boolean first = SingPipelineHooks.appendProcessorToConfigObject(cfg, FakeExoAudioProcessor.class, proxy);
        check(first && cfg.availableAudioProcessors.length == 1 && cfg.availableAudioProcessors[0] == proxy,
            "proxy injected into live DefaultAudioSink$Configuration array");

        // Idempotent second call must not duplicate
        boolean second = SingPipelineHooks.appendProcessorToConfigObject(cfg, FakeExoAudioProcessor.class, proxy);
        check(second && cfg.availableAudioProcessors.length == 1,
            "repeated Configuration injection does not duplicate proxy");
    }

    static final class FakeInputFormat24 {
        int sampleRate = 48000;
        int channelCount = 2;
        int pcmEncoding = PcmOutput.ENCODING_PCM_24BIT;
    }

    static final class FakeLosslessFloatConfiguration {
        FakeInputFormat24 inputFormat = new FakeInputFormat24();
        int inputSampleRate = 48000;
        int inputPcmFrameSize = 6; // 2ch * 3 bytes (24-bit)
        int outputSampleRate = 48000;
        int outputEncoding = PcmOutput.ENCODING_PCM_FLOAT;
        int outputPcmFrameSize = 8; // 2ch * 4 bytes (float32 after FloatResamplingAudioProcessor)
    }

    private static void testLosslessFloatConfigurationExtraction() {
        FakeLosslessFloatConfiguration cfg = new FakeLosslessFloatConfiguration();
        int[] spec = SingPipelineHooks.extractFormatSpecFromConfiguration(cfg);
        check(spec != null, "24-bit Lossless float-resampled Configuration resolved non-null");
        check(spec[0] == 48000, "resolved outputSampleRate == 48000");
        check(spec[1] == 2, "resolved stereo channelCount == 2 (not inputPcmFrameSize/4 == 1)");
        check(spec[2] == PcmOutput.ENCODING_PCM_FLOAT,
            "resolved post-resampler outputEncoding == ENCODING_PCM_FLOAT (not raw 24-bit)");
    }

    private static void testRuntimeArtifactDigests() {
        List<SingRuntimeManager.RemoteArtifact> artifacts = new ArrayList<>();
        artifacts.addAll(SingRuntimeManager.Companion.getUPSTREAM_APK_BY_ABI().values());
        artifacts.add(SingRuntimeManager.Companion.getORT_QNN_AAR());
        artifacts.add(SingRuntimeManager.Companion.getORT_STD_AAR());
        artifacts.add(SingRuntimeManager.Companion.getQNN_RUNTIME_AAR());
        for (SingRuntimeManager.RemoteArtifact art : artifacts) {
            int expectedLen = "SHA-256".equals(art.getDigestAlgo()) ? 64 : 40;
            String d = art.getExpectedDigest();
            check(d.length() == expectedLen && d.matches("[0-9a-f]+"),
                "valid " + art.getDigestAlgo() + " digest length (" + expectedLen + ") for " + art.getId());
        }
    }

    private static void testSingBadgeAvoidanceModes() throws Exception {
        MenuRenderedFormat lossless = new MenuRenderedFormat(
            MenuQualityTier.LOSSLESS, "audio/alac", 44100, 16, 0, null, null, null, 1L, true
        );
        MenuRenderedFormat high = new MenuRenderedFormat(
            MenuQualityTier.HIGH, "audio/mp4a-latm", 44100, 0, 256000, null, null, null, 1L, true
        );
        MenuConfig extOn = new MenuConfig(true, true, true, false, false, false);
        MenuConfig extOff = new MenuConfig(false, false, false, false, false, false);

        // Both extended-badge ON and OFF must enter SING_AVOIDANCE when Sing is active
        check(PlayerBadgePolicy.INSTANCE.resolveVisualMode(extOn, lossless, true) == PlayerBadgeVisualMode.SING_AVOIDANCE,
            "extended badge ON + Lossless yields to SING_AVOIDANCE when Sing active");
        check(PlayerBadgePolicy.INSTANCE.resolveVisualMode(extOn, high, true) == PlayerBadgeVisualMode.SING_AVOIDANCE,
            "extended badge ON + High Quality yields to SING_AVOIDANCE when Sing active");
        check(PlayerBadgePolicy.INSTANCE.resolveVisualMode(extOff, lossless, true) == PlayerBadgeVisualMode.SING_AVOIDANCE,
            "extended badge OFF + Lossless yields to SING_AVOIDANCE when Sing active");
        check(PlayerBadgePolicy.INSTANCE.resolveVisualMode(extOff, high, true) == PlayerBadgeVisualMode.SING_AVOIDANCE,
            "extended badge OFF + High Quality yields to SING_AVOIDANCE when Sing active");

        // When Sing turns OFF, exact normal badge modes restore for BOTH settings
        check(PlayerBadgePolicy.INSTANCE.resolveVisualMode(extOn, lossless, false) == PlayerBadgeVisualMode.PRESERVE_LOSSLESS,
            "extended badge ON + Lossless restores PRESERVE_LOSSLESS when Sing stops");
        check(PlayerBadgePolicy.INSTANCE.resolveVisualMode(extOn, high, false) == PlayerBadgeVisualMode.EXTENDED_HIGH_QUALITY,
            "extended badge ON + High Quality restores EXTENDED_HIGH_QUALITY when Sing stops");
        check(PlayerBadgePolicy.INSTANCE.resolveVisualMode(extOff, lossless, false) == PlayerBadgeVisualMode.NATIVE_UNMODIFIED,
            "extended badge OFF restores NATIVE_UNMODIFIED when Sing stops");

        // SingBadgeState listener & binder ownership coordination
        SingBadgeState.resetImmediate();
        int[] notifications = new int[]{0};
        try (AutoCloseable sub = SingBadgeState.addListener(() -> notifications[0]++)) {
            SingBadgeState.setActive(true);
            check(SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive() && notifications[0] == 1,
                "SingBadgeState notifies listeners on false -> true");
            check(SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.FADE_OUT,
                "SingBadgeState enters FADE_OUT when Sing turns ON");
            SingBadgeState.setActive(true);
            check(notifications[0] == 1, "SingBadgeState suppresses duplicate notifications");
            SingBadgeState.setActive(false);
            check(!SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive() && notifications[0] == 2,
                "SingBadgeState notifies listeners on true -> false");
            check(SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.RESTORE_IMMEDIATE,
                "setActive(false) performs immediate restore");
        }

        // Upstream Sing timing state machine: 250ms fade-out, 3500ms post-disable hold, 300ms fade-in,
        // seek/skip immediate restore during hold, re-enable cancelling cooldown.
        check(SingBadgeState.FADE_OUT_DURATION_MS == 250L, "fade-out duration matches upstream 250ms");
        check(SingBadgeState.DISABLE_COOLDOWN_MS == 3500L, "post-disable hold matches upstream 3500ms");
        check(SingBadgeState.FADE_IN_DURATION_MS == 300L, "fade-in duration matches upstream 300ms");

        final Runnable[] scheduledTask = new Runnable[]{null};
        final long[] scheduledDelay = new long[]{-1L};
        final int[] cancelledCount = new int[]{0};
        SingBadgeState.setTimerSchedulerForTests((delayMs, task) -> {
            scheduledDelay[0] = delayMs;
            scheduledTask[0] = task;
            return () -> {
                cancelledCount[0]++;
                if (scheduledTask[0] == task) {
                    scheduledTask[0] = null;
                }
            };
        });
        try {
            SingBadgeState.resetImmediate();
            // 1. Sing ON -> FADE_OUT, seek while Sing ON does NOT prematurely restore
            SingBadgeState.onSingModeChanged(true);
            check(SingBadgeState.INSTANCE.isSingEnabled(), "Sing enabled flag set");
            check(SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(), "badge suppressed while Sing ON");
            check(SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.FADE_OUT, "transition is FADE_OUT");
            SingBadgeState.onPlaybackSeekOrSkip();
            check(SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(), "seek while Sing ON keeps badge suppressed");

            // 2. Sing OFF -> stays suppressed for 3500ms (HOLD_HIDDEN) while Apple Music shows "Sing Off"
            SingBadgeState.onSingModeChanged(false);
            check(!SingBadgeState.INSTANCE.isSingEnabled(), "Sing enabled flag cleared on OFF");
            check(SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(), "badge stays hidden during 3.5s cooldown");
            check(SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.HOLD_HIDDEN, "transition is HOLD_HIDDEN");
            check(scheduledDelay[0] == 3500L && scheduledTask[0] != null, "3500ms cooldown timer scheduled");

            // 3. Cooldown elapses -> smoothly transitions to FADE_IN
            Runnable pending = scheduledTask[0];
            scheduledTask[0] = null;
            pending.run();
            check(!SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(), "badge restored after 3.5s cooldown");
            check(SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.FADE_IN, "transition is FADE_IN");

            // 4. Sing ON -> OFF -> Seek/Skip during cooldown immediately cancels timer & restores
            SingBadgeState.onSingModeChanged(true);
            SingBadgeState.onSingModeChanged(false);
            check(SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive() && scheduledTask[0] != null,
                "cooldown armed before seek/skip");
            int cancelsBefore = cancelledCount[0];
            SingBadgeState.onPlaybackSeekOrSkip();
            check(!SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(), "seek/skip during cooldown restores badge immediately");
            check(SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.RESTORE_IMMEDIATE,
                "seek/skip uses RESTORE_IMMEDIATE");
            check(cancelledCount[0] == cancelsBefore + 1 && scheduledTask[0] == null,
                "seek/skip cancels pending 3.5s cooldown timer");

            // 5. Sing ON -> OFF -> ON before 3.5s cancels timer & stays smoothly suppressed
            SingBadgeState.onSingModeChanged(true);
            SingBadgeState.onSingModeChanged(false);
            int cancelsBeforeReenable = cancelledCount[0];
            SingBadgeState.onSingModeChanged(true);
            check(SingBadgeState.INSTANCE.isSingEnabled() && SingBadgeState.INSTANCE.isSingBadgeAvoidanceActive(),
                "re-enabling during cooldown keeps Sing & avoidance active");
            check(cancelledCount[0] == cancelsBeforeReenable + 1 && scheduledTask[0] == null,
                "re-enabling cancels pending 3.5s cooldown timer");
            check(SingBadgeState.INSTANCE.getLastTransition() == SingBadgeTransition.FADE_OUT,
                "re-enabling emits FADE_OUT");
        } finally {
            SingBadgeState.setTimerSchedulerForTests(null);
            SingBadgeState.resetImmediate();
        }

        check(!SingBadgeState.getHasActiveBadgeBinder(), "no active badge binder initially");
        Object fakeView = new Object();
        try (AutoCloseable own = SingBadgeState.registerBadgeBinder()) {
            check(SingBadgeState.getHasActiveBadgeBinder(), "badge binder ownership registered");
            SingBadgeState.markManagedView(fakeView);
            check(SingBadgeState.isManagedView(fakeView), "managed view marked");
            SingBadgeState.unmarkManagedView(fakeView);
            check(!SingBadgeState.isManagedView(fakeView), "managed view unmarked");
        }
        check(!SingBadgeState.getHasActiveBadgeBinder(), "badge binder ownership released cleanly");
    }

    private static void testModelCatalogUiMetadata() {
        SingCatalogSnapshot cat = SingModelCatalog.builtInCatalog();
        SingModelEntry mdx = cat.findModel("uvr_mdxnet_1");
        SingModelEntry vr = cat.findModel("vr_3b_44100");
        SingModelEntry vinet = cat.findModel("apple_sing");
        check(mdx != null && mdx.isDefaultModel(), "uvr_mdxnet_1 marked as default recommended model");
        check("MDX-NET".equals(mdx.getFamilyName()) && "vocal".equals(mdx.getTargetStemKey()),
            "uvr_mdxnet_1 family & stem metadata");
        check(vr != null && "VR 3-Band".equals(vr.getFamilyName()), "vr_3b_44100 family metadata");
        check(vinet != null && vinet.isViNNetModel() && "Vi-NNet".equals(vinet.getFamilyName()),
            "apple_sing Vi-NNet family metadata");
        SingModelVersion fp16Onnx = cat.findVersion("uvr_mdxnet_1", "UVR_MDXNET_1_9703_fp16.onnx");
        SingModelVersion qdqOnnx = cat.findVersion("uvr_mdxnet_1", "UVR_MDXNET_1_9703_qdq16.onnx");
        SingModelVersion fp16Mnn = cat.findVersion("uvr_mdxnet_1", "UVR_MDXNET_1_9703_fp16.mnn");
        SingModelVersion vinetVer = cat.findVersion("apple_sing", "vi_nnet_fp32.vinet");
        check(fp16Onnx != null && "onnx".equals(fp16Onnx.getEngineKey()) && "ONNX FP16".equals(fp16Onnx.getShortDisplayTitle()),
            "ONNX FP16 version display metadata");
        check(qdqOnnx != null && "ONNX INT16 QDQ".equals(qdqOnnx.getShortDisplayTitle()),
            "ONNX QDQ16 version display metadata");
        check(fp16Mnn != null && "mnn".equals(fp16Mnn.getEngineKey()) && "MNN".equals(fp16Mnn.getEngineBadge()),
            "MNN FP16 version display metadata");
        check(vinetVer != null && "native".equals(vinetVer.getEngineKey()) && "Native".equals(vinetVer.getEngineBadge()),
            "Vi-NNet Native version display metadata");
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursively(c);
        }
        f.delete();
    }
}
