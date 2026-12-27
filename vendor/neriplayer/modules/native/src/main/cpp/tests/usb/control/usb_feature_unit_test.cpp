#include "usb/control/usb_feature_unit.h"

#include <cassert>
#include <cstdint>

namespace {

using neri::usb::control::hardwareVolumeForFraction;
using neri::usb::control::muteRestoreValue;
using neri::usb::control::quantizeVolumeToResolution;

void restoresUnmutedOriginalAfterVolumeMute() {
    // 原本未静音：音量键拉到 0 补上的静音必须在关闭时撤销
    assert(muteRestoreValue(true, 0) == 0);
}

void restoresMutedOriginal() {
    assert(muteRestoreValue(true, 1) == 1);
    assert(muteRestoreValue(true, 0xFF) == 1);
}

void restoresUnknownOriginalAsUnmuted() {
    assert(muteRestoreValue(false, 1) == 0);
    assert(muteRestoreValue(false, 0) == 0);
}

void quantizesHardwareVolumeToDeviceSteps() {
    // -127.5 dB 起步、1 dB 一档：0 dB 不在步进上
    constexpr int16_t minimum = -127 * 256 - 128;
    constexpr int16_t maximum = 6 * 256;
    constexpr uint16_t resolution = 256;
    // 取不高于 0 dB 的那一档，比特完美时不放大
    assert(hardwareVolumeForFraction(1.0f, minimum, maximum, resolution) == -128);
    // 一半音量是 -12.04 dB，落到 -12.5 dB
    assert(hardwareVolumeForFraction(0.5f, minimum, maximum, resolution) == -12 * 256 - 128);
    assert(hardwareVolumeForFraction(0.0f, minimum, maximum, resolution) == minimum);
    for (int percent = 1; percent < 100; ++percent) {
        const float fraction = static_cast<float>(percent) / 100.0f;
        const int value = hardwareVolumeForFraction(fraction, minimum, maximum, resolution);
        assert((value - minimum) % resolution == 0);
        assert(value <= hardwareVolumeForFraction(fraction, minimum, maximum));
    }
}

void keepsRequestedVolumeWithoutUsableResolution() {
    assert(quantizeVolumeToResolution(-3083, -12800, 0, 1) == -3083);
    assert(quantizeVolumeToResolution(-3083, -12800, 0, 0) == -3083);
    assert(quantizeVolumeToResolution(-3083, -12800, 0, 20000) == -3083);
    assert(quantizeVolumeToResolution(-3083, -32768, 32767, 0x8000) == -3083);
    assert(quantizeVolumeToResolution(100, -12800, 0, 256) == 0);
    assert(quantizeVolumeToResolution(-20000, -12800, 0, 256) == -12800);
}

} // namespace

static void provesStreamingRoute() {
    using neri::usb::control::provenPlaybackVolumeControls;
    // UAC1 input terminal 1, two channels, feature unit 2, physical output 3.
    uint8_t descriptors[] = {
        12,0x24,2,1,1,1,0,2,3,0,0,0,
        10,0x24,6,2,1,1,0,2,0,0,
        9,0x24,3,3,1,3,0,2,0
    };
    auto proof = [&](int link=1, int channels=2) {
        return provenPlaybackVolumeControls(descriptors,sizeof descriptors,1,link,channels);
    };
    assert(proof().empty()); // left only: original AE false positive
    descriptors[20]=2; // all per-channel controls
    assert(proof().size()==2);
    assert(proof(4).empty() && proof(1,1).empty());
    descriptors[18]=2; // master
    assert(proof().size()==1 && proof()[0].channel==0);
    descriptors[29]=1; // physical output bypasses feature unit
    assert(proof().empty());
    descriptors[29]=2;
    descriptors[16]=9; // dangling source
    assert(proof().empty());
    descriptors[16]=1;
    // A second physical output, potentially bypassing the selected attenuation.
    uint8_t branched[sizeof descriptors+9];
    for (size_t i=0;i<sizeof descriptors;++i) branched[i]=descriptors[i];
    const uint8_t second[]={9,0x24,3,4,1,3,0,1,0};
    for (size_t i=0;i<sizeof second;++i) branched[sizeof descriptors+i]=second[i];
    assert(provenPlaybackVolumeControls(branched,sizeof branched,1,1,2).empty());
}

static void rejectsMalformedFeatureSlots() {
    using neri::usb::control::provenPlaybackVolumeControls;
    const uint8_t shortUac1[] = {
        12,0x24,2,1,1,1,0,2,3,0,0,0,
        10,0x24,6,2,1,2,2,0,0,0, // 3-byte payload, two-byte slot
        9,0x24,3,3,1,3,0,2,0
    };
    assert(provenPlaybackVolumeControls(shortUac1,sizeof shortUac1,1,1,2).empty());
    uint8_t onlyMasterUac1[] = {
        12,0x24,2,1,1,1,0,2,3,0,0,0,
        8,0x24,6,2,1,1,2,0, // lacks both channel slots
        9,0x24,3,3,1,3,0,2,0
    };
    assert(provenPlaybackVolumeControls(onlyMasterUac1,sizeof onlyMasterUac1,1,1,2).empty());
    onlyMasterUac1[17]=0;
    assert(provenPlaybackVolumeControls(onlyMasterUac1,sizeof onlyMasterUac1,1,1,2).empty());
    const uint8_t shortUac2[] = {
        17,0x24,2,1,1,1,0,10,2,3,0,0,0,0,0,0,0,
        11,0x24,6,2,1,12,0,0,0,0,0, // malformed 5-byte payload
        12,0x24,3,3,1,3,0,2,10,0,0,0
    };
    assert(provenPlaybackVolumeControls(shortUac2,sizeof shortUac2,2,1,2).empty());
    const uint8_t validUac2[] = {
        17,0x24,2,1,1,1,0,10,2,3,0,0,0,0,0,0,0,
        18,0x24,6,2,1,12,0,0,0,0,0,0,0,0,0,0,0,0,
        12,0x24,3,3,1,3,0,2,10,0,0,0
    };
    const auto master = provenPlaybackVolumeControls(validUac2,sizeof validUac2,2,1,2);
    assert(master.size()==1 && master[0].channel==0);
}

int main() {
    provesStreamingRoute();
    rejectsMalformedFeatureSlots();
    restoresUnmutedOriginalAfterVolumeMute();
    restoresMutedOriginal();
    restoresUnknownOriginalAsUnmuted();
    quantizesHardwareVolumeToDeviceSteps();
    keepsRequestedVolumeWithoutUsableResolution();
    return 0;
}
