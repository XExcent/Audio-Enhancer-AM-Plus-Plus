package com.excent.audioenhancer;

import com.excent.audioenhancer.UsbAudioDescriptorParser.FeatureUnitInfo;

/** One selected playback terminal. Only verified attenuation can replace the digital gain. */
final class UsbHardwareVolume {
    interface Control {
        int transfer(boolean read, int request, int value, int index, byte[] payload);
    }

    private static final int VOLUME = 2 << 8;
    private final Control control;
    private final boolean uac2;
    private final int index, first, last;
    private int min, max, step;
    private boolean failed;
    private Integer applied;
    private float residual = 1f;

    float residualGain() { return residual; }

    UsbHardwareVolume(FeatureUnitInfo fu, int version, Control control) {
        this.control = control;
        this.uac2 = version == 2;
        index = fu.unitId << 8 | fu.controlInterface;
        first = fu.hasMasterVolume ? 0 : 1;
        last = fu.hasMasterVolume ? 0 : fu.channels;
        failed = !fu.supportsVolume() || last < first;
    }

    private static int signed(byte[] b, int offset) {
        return (short) ((b[offset] & 255) | (b[offset + 1] << 8));
    }

    private boolean loadRange(int channel) {
        int value = VOLUME | channel;
        int lo, hi, res;
        if (uac2) {
            byte[] range = new byte[8];
            if (control.transfer(true, 2, value, index, range) != 8 || signed(range, 0) != 1) return false;
            lo = signed(range, 2);
            hi = signed(range, 4);
            res = signed(range, 6);
        } else {
            byte[] pair = new byte[2];
            if (control.transfer(true, 0x82, value, index, pair) != 2) return false;
            lo = signed(pair, 0);
            if (control.transfer(true, 0x83, value, index, pair) != 2) return false;
            hi = signed(pair, 0);
            if (control.transfer(true, 0x84, value, index, pair) != 2) return false;
            res = signed(pair, 0);
        }
        hi = Math.min(hi, 0);
        if (lo >= hi || res <= 0 || res > hi - lo) return false;
        if (channel != first) return lo == min && hi == max && res == step;
        min = lo;
        max = hi;
        step = res;
        return true;
    }

    private boolean setAndVerify(int channel, int raw) {
        int value = VOLUME | channel;
        byte[] pair = {(byte) raw, (byte) (raw >> 8)};
        if (control.transfer(false, 1, value, index, pair) != 2) return false;
        byte[] check = new byte[2];
        return control.transfer(true, uac2 ? 1 : 0x81, value, index, check) == 2
                && signed(check, 0) == raw;
    }

    /** No master unmute commands: system mute is an immediate digital zero, not a DAC override. */
    String apply(float ratio) {
        if (failed || !(ratio > 0 && ratio <= 1)) return null;
        // Latch any I/O failure (including a partial channel write) to software for this stream.
        failed = true;
        if (step == 0) {
            for (int ch = first; ch <= last; ch++) {
                if (!loadRange(ch)) return null;
            }
        }
        // Same squared taper as software; round down to a supported step, never boost.
        int target = (int) Math.floor(40.0 * Math.log10(ratio) * 256);
        // Below the DAC floor use its quietest verified setting plus only the
        // missing digital attenuation. This is not an I/O failure or a permanent
        // mode switch. The next in-range step can return to pure hardware.
        int raw = min + (Math.max(min, Math.min(max, target)) - min) / step * step;
        if (raw == Short.MIN_VALUE) return null;
        if (applied == null || raw != applied) {
            for (int ch = first; ch <= last; ch++) {
                if (!setAndVerify(ch, raw)) return null;
            }
            applied = raw;
        }
        residual = target >= min ? 1f
                : (float) Math.min(1.0, ratio * ratio / Math.pow(10.0, raw / (256.0 * 20)));
        failed = false;
        return UsbAudioDescriptorParser.UsbVolumeMath.uacRawToDbString(raw);
    }
}
