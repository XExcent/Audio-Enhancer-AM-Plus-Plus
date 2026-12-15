package com.excent.audioenhancer;

/**
 * One immutable format contract and one sticky, per-track downgrade. A successful
 * configuration is NOT evidence that a hardware-controlled stream is playing.
 */
final class UsbPurePath {
    static final int EXO_PACKED = 0x20000000;
    static final int ANDROID_PACKED = 21; // AudioFormat.ENCODING_PCM_24BIT_PACKED (API 31)
    static final int FRAME = 6;
    static final String DISCONNECTED = "USB 连接已中断，请重新播放";
    static final String UNSUPPORTED = "需要双声道 24 位 ALAC";
    static final String NO_DAC = "未找到已授权、匹配采样率和有效位宽且有硬件音量的 DAC";
    static final String SOFTWARE = "使用了软件音量或静音，本音轨不再标记为纯直出";
    static final String WAITING = "等待 DAC 硬件音量确认";

    final int rate, deviceId;
    private volatile String rejected;

    UsbPurePath(int rate, int deviceId) {
        this.rate = rate;
        this.deviceId = deviceId;
    }

    static boolean suitable(UsbAudioDescriptorParser.StreamingAltSetting alt) {
        if (alt == null || alt.channels != 2 || alt.bitResolution < 24
                || alt.bitResolution > alt.subslotBytes * 8 || alt.subslotBytes > 4
                || (alt.bitResolution != 24 && alt.bitResolution != 32)) return false;
        UsbAudioDescriptorParser.FeatureUnitInfo unit = alt.featureUnit;
        return unit != null && (unit.hasMasterVolume || (unit.hasPerChannelVolume && unit.channels == 2));
    }

    static String checkSource(String mime, int channels, int rate, int frameSize,
                              int delay, int padding, boolean normalized, float gain) {
        if (!"audio/alac".equals(mime) || channels != 2 || rate <= 0 || rate > 384000
                || frameSize != FRAME) return UNSUPPORTED;
        if (delay > 0 || padding > 0) return "需要保留原生首尾裁剪";
        if (normalized || gain != 1f) return "已启用音量平衡或播放器增益";
        return null;
    }

    boolean matches(int id, int hz, int channels, int bits, int encoding) {
        return id == deviceId && hz == rate && channels == 2 && (bits == 24 || bits == 32)
                && encoding == ANDROID_PACKED;
    }

    /** Never boost, undo a mute or relabel already scaled frames on a later gain change. */
    boolean reject(String reason) {
        if (rejected != null) return false;
        rejected = reason;
        return true;
    }

    boolean playerGain(float left, float right) {
        return (left != 1f || right != 1f) && reject("播放器调整过增益，本音轨不再标记为纯直出");
    }

    boolean hardware(boolean verified, float softwareGain) {
        return (!verified || softwareGain != 1f) && reject(SOFTWARE);
    }

    String reason() { return rejected; }

    String status(boolean playing, boolean verified, boolean transferred, boolean enabledNext) {
        String next = enabledNext ? "" : "；下一音轨关闭";
        String loss = rejected;
        if (loss != null) return "未生效：" + loss + next;
        if (!playing) return "播放已暂停" + next;
        if (!verified) return WAITING + next;
        if (!transferred) return "等待 USB 首包传输完成" + next;
        return "纯解码直出中 · ALAC → PCM 24 位 · 硬件音量" + next;
    }
}
